package edu.abc.berkeley;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.PlatformManagedObject;
import java.lang.ref.Reference;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.SoftReference;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.RecursiveAction;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.IntFunction;
import java.util.function.Predicate;
import java.util.function.Supplier;

import ij.IJ;
import ij.ImagePlus;
import ij.ImageStack;
import ij.ParallelVirtualStack;
import ij.WindowManager;

/**
 * Whether an image's planes fit in Java's heap, and their allocation from all
 * cores in a way that does not run the heap dry for the rest of Fiji.
 * <p>
 * G1, Java's collector since Java 9 (a Fiji with Java 8 mostly runs Java 8's
 * default one, which does not), gives an array of more than half a
 * region (1 to 32 MB, set by the heap's size) whole regions of its own, and
 * packs smaller arrays into regions. Planes of 2048 x 2048 16-bit pixels (8 MB
 * and an array header) take 16 MB in 16 MB regions and 12 MB in 4 MB ones:
 * such an image of 8.4 GB needs 12.6 to 16.8 GB of heap.
 * <p>
 * An image fits when its planes, laid out so, and room to allocate and show
 * them fit beside what is known to be in the heap: the images being opened,
 * the images ImageJ has open (in windows, or a macro's in batch mode), and
 * the planes this plugin allocated that have not been collected (an image a
 * script keeps without showing it, the blocks of virtual stacks; or garbage,
 * such as an image closed since the last collection). When only the last
 * stand in the way, a collection tells. Nothing else can be known without one:
 * the heap's use counts garbage, and the heap pools' use after the last
 * collection is not updated by most of G1's (on Java 8 and 17 a young
 * collection does not update it for the old generation: it stayed 0 with 8 to
 * 17 GB of planes held, and after a mixed one it went on counting planes since
 * dropped).
 * <p>
 * So the allocation watches the heap too, and stops before it runs out: at a
 * margin that covers the planes being allocated at that moment and a reserve,
 * after a collection that tells garbage from what is alive. Then it drops
 * every plane and throws {@link DoesNotFit}, and the image opens as a virtual
 * stack.
 */
public final class HeapFit {

	/** G1's region size, or 0 for other collectors (whose arrays take their own size). */
	static final long REGION = region();
	/**
	 * The heap's maximum that the reserve and the margins are shares of, taken
	 * once: Java 8's default collector leaves a survivor space out of
	 * maxMemory() and resizes it, and the room an image needs would change
	 * between two looks.
	 */
	static final long MAX_HEAP = Runtime.getRuntime().maxMemory();
	/** The bytes of an array before its elements: 16 with compressed class pointers, else 24. */
	static final int HEADER = "true".equals(vmOption("UseCompressedClassPointers")) ? 16 : 24;
	/**
	 * Java 8's G1 counts an array of more than half a region by its size in
	 * the heap's use, not by the regions it takes (as Java 11 and later do).
	 */
	private static final boolean SIZES_ONLY = REGION > 0 && System.getProperty("java.specification.version", "").startsWith("1.");

	static {
		// Java loads its text formatter at its first use. The plugin's may be the
		// line that says memory ran short: where the heap is too full to load the
		// formatter, Java gives it up for good, and every String.format after that
		// fails with a NoClassDefFoundError. So it is loaded here, before an image is read
		// (if that fails, this class is not to be lost with it)
		try {
			size(1500000000L);
		}
		catch (OutOfMemoryError | LinkageError e) {
			// (the heap is full already)
		}
	}

	// For tests: the heap to decide by (negative: the JVM's maximum); the
	// plane allocation that fails, counted from 0 in the order they start,
	// once (negative: none); a list that is given every plane allocated; the
	// values a JVM flag is not let be set to; and how many of the plugin's
	// allocations were looked at one by one (guarded by HeapFit.class);
	// roomForTests is the heap's room that allocations find (negative: the real one)
	static volatile long heapForTests = -1;
	static volatile int failAtForTests = -1;
	static volatile long roomForTests = -1;
	static volatile List<WeakReference<Object>> allocatedForTests = null;
	static volatile Predicate<String> refusedForTests = null;
	static long lookedAtForTests = 0;
	/** For tests: the plugin's collections end as if their finally blocks did not run (see collector). */
	static volatile boolean finallySkippedForTests = false;

	/** The claims of images being opened, not given back yet (guarded by HeapFit.class). */
	private static final List<Claim> claims = new ArrayList<Claim>();
	/** The claim of the image the calling thread opens, which its allocation of planes takes over. */
	private static final ThreadLocal<Claim> CLAIM = new ThreadLocal<Claim>();
	/** Whether the user waits for the planes the calling thread reads (see {@link #promptly}), or null. */
	private static final ThreadLocal<Boolean> PROMPT = new ThreadLocal<Boolean>();
	/** The plugin's allocations of planes not collected yet (guarded by HeapFit.class). */
	private static final Set<Allocation> allocations = new HashSet<Allocation>();
	/**
	 * The sums of their need and unseen, so that a folder of many small files
	 * does not walk them all for each (guarded by HeapFit.class). They may
	 * still count planes collected a moment ago: see settle().
	 */
	private static long allocatedNeed = 0, allocatedUnseen = 0;
	/** Where the JVM puts the allocations whose planes it collected. */
	private static final ReferenceQueue<Object> COLLECTED = new ReferenceQueue<Object>();
	/**
	 * Memory held only softly, which the JVM frees before it lets any thread's
	 * allocation fail: an allocation of planes that finds it gone stops
	 * (guarded by HeapFit.class).
	 */
	private static SoftReference<byte[]> reserve = new SoftReference<byte[]>(null);

	private HeapFit() {}

	/**
	 * Thrown when the heap ran short while an image's planes were allocated;
	 * they have all been dropped. An OutOfMemoryError, so that the code that
	 * handles those (the virtual stack's block reads, ImageJ's commands)
	 * handles it too.
	 */
	static final class DoesNotFit extends OutOfMemoryError {
		private static final long serialVersionUID = 1L;

		DoesNotFit(String message) {
			super(message);
		}
	}

	/** Planes the plugin allocated, known by the first of them while it lives. */
	private static final class Allocation extends WeakReference<Object> {
		/** Their heap, and the part of it Java 8 leaves out of the heap's use. */
		final long need, unseen;

		Allocation(Object first, long need, long unseen) {
			super(first, COLLECTED);
			this.need = need;
			this.unseen = unseen;
		}
	}

	/**
	 * Counts an allocation. HeapFit.class held. The sums come first: should
	 * the heap be full and the set not grow, they are too high rather than too
	 * low, until settle() sums what is there.
	 */
	private static void add(Allocation a) {
		allocatedNeed += a.need;
		allocatedUnseen += a.unseen;
		allocations.add(a);
	}

	/** Counts an allocation no longer (again: nothing). HeapFit.class held. */
	private static void remove(Allocation a) {
		if (!allocations.remove(a)) return;
		allocatedNeed -= a.need;
		allocatedUnseen -= a.unseen;
	}

	/** Takes the allocations the JVM has said were collected off the sums. HeapFit.class held. */
	private static void drain() {
		for (Reference<?> r; (r = COLLECTED.poll()) != null;) remove((Allocation) r);
	}

	/**
	 * Sums the allocations not collected anew, by looking at each: after a
	 * collection the references are cleared at once, but a thread of the JVM's
	 * puts them in the queue some time later, and an image that fits would
	 * open as a virtual stack meanwhile.
	 */
	private static synchronized void settle() {
		drain();
		lookedAtForTests += allocations.size();
		long need = 0, unseen = 0;
		for (Iterator<Allocation> it = allocations.iterator(); it.hasNext();) {
			Allocation a = it.next();
			if (a.get() == null) it.remove();
			else {
				need += a.need;
				unseen += a.unseen;
			}
		}
		allocatedNeed = need;
		allocatedUnseen = unseen;
	}

	// --- Size ---

	/** The heap that planes of planeBytes each take in this JVM. */
	public static long needed(long planes, long planeBytes) {
		return needed(planes, planeBytes, REGION, HEADER);
	}

	/**
	 * The heap that planes of planeBytes each take, as arrays of header bytes
	 * before their elements, in G1 regions of region bytes (0: another
	 * collector). An array of more than half a region takes whole regions of
	 * its own (none of them shared), smaller ones their share of a region
	 * holding as many as fit.
	 */
	static long needed(long planes, long planeBytes, long region, int header) {
		if (planes <= 0) return 0;
		long array = (header + planeBytes + 7) & ~7L;
		if (region <= 0) return planes * array;
		if (2 * array > region) return planes * ((array + region - 1) / region) * region;
		long perRegion = region / array;
		return (planes * region + perRegion - 1) / perRegion;
	}

	/** The heap an image's planes take: none for a virtual stack's, which are read as they are shown. */
	static long heldBy(ImagePlus imp) {
		// (one still being read has claimed its heap; its stack would be waited for)
		if (Opening.isRead(imp)) return 0;
		try {
			int n = imp.getStackSize();
			if (n > 1 && imp.getStack().isVirtual()) return 0;
			return needed(n, (long) imp.getWidth() * imp.getHeight() * imp.getBytesPerPixel());
		}
		catch (RuntimeException e) {
			// (closed meanwhile, or another plugin's that fails: the image being opened has no part in it)
			return 0;
		}
	}

	/** The heap the images ImageJ has open take (in windows, or a macro's in batch mode). */
	static long held() {
		return held(images());
	}

	private static long held(List<ImagePlus> images) {
		long held = 0;
		for (ImagePlus imp : images) held += heldBy(imp);
		return held;
	}

	/**
	 * The images ImageJ has open. held and planesOf are given one and the
	 * same list: an image shown between two would be missing from the first
	 * and taken by the second for counted there.
	 */
	private static List<ImagePlus> images() {
		List<ImagePlus> images = new ArrayList<ImagePlus>();
		try {
			int[] ids = WindowManager.getIDList();
			if (ids == null) return images;
			for (int id : ids) {
				ImagePlus imp = WindowManager.getImage(id);
				if (imp != null) images.add(imp);
			}
		}
		catch (RuntimeException e) {
			// An image closed while the list was read: the rest stands
		}
		return images;
	}

	/**
	 * Of the plugin's allocations not collected yet, the heap of those whose
	 * first plane is not in imagePlanes (which held() counts); all of them
	 * when it is null. HeapFit.class held.
	 */
	private static long tracked(Map<Object, Boolean> imagePlanes) {
		drain();
		if (imagePlanes == null) return allocatedNeed;
		lookedAtForTests += allocations.size();
		long sum = 0;
		for (Allocation a : allocations) {
			Object first = a.get();
			if (first != null && !imagePlanes.containsKey(first)) sum += a.need;
		}
		return sum;
	}

	/** The first planes of the plugin's allocations that are planes of these images of ImageJ's. */
	private static Map<Object, Boolean> planesOf(List<ImagePlus> images) {
		Map<Object, Boolean> firsts = new IdentityHashMap<Object, Boolean>();
		synchronized (HeapFit.class) {
			lookedAtForTests += allocations.size();
			for (Allocation a : allocations) {
				Object first = a.get();
				if (first != null) firsts.put(first, Boolean.FALSE);
			}
		}
		for (ImagePlus imp : images) {
			try {
				if (Opening.isRead(imp)) continue;
				if (imp.getStackSize() > 1) {
					ImageStack stack = imp.getStack();
					if (stack.isVirtual()) continue;
					Object[] planes = stack.getImageArray();
					for (int i = 0, n = Math.min(planes.length, stack.getSize()); i < n; i++)
						if (firsts.containsKey(planes[i])) firsts.put(planes[i], Boolean.TRUE);
				}
				else if (imp.getProcessor() != null) {
					Object p = imp.getProcessor().getPixels();
					if (p != null && firsts.containsKey(p)) firsts.put(p, Boolean.TRUE);
				}
			}
			catch (RuntimeException e) {
				// closed meanwhile: its planes count
			}
		}
		firsts.values().removeIf(found -> !found);
		return firsts;
	}

	// --- Fit ---

	/**
	 * Whether planes of planeBytes each fit in the heap now (see the class
	 * comment), without a collection.
	 */
	static boolean fits(long planes, long planeBytes) {
		return decide(planes, planeBytes, 0, false, false) != null;
	}

	/**
	 * Whether planes of planeBytes each cannot be in the heap beside those of
	 * ImageJ's open images, whatever is collected: only what is certain counts
	 * (no headroom, nor planes that may be garbage). Images that do not fit
	 * need not exceed: they may run the heap out.
	 */
	static boolean exceeds(long planes, long planeBytes) {
		long free = heap() - needed(planes, planeBytes);
		// (an array that several images or slices show is there once)
		Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<Object, Boolean>());
		for (ImagePlus imp : images()) {
			if (free < 0) return true;
			try {
				if (Opening.isRead(imp)) {
					// (its planes are there or claimed; its stack would be waited for)
					free -= needed(imp.getStackSize(), (long) imp.getWidth() * imp.getHeight() * imp.getBytesPerPixel());
					continue;
				}
				ImageStack stack = imp.getStack();
				if (stack.isVirtual()) continue;
				long arrays = 0;
				for (int i = 1; i <= stack.getSize(); i++) {
					Object p = stack.getPixels(i);
					if (p != null && seen.add(p)) arrays++;
				}
				free -= needed(arrays, (long) stack.getWidth() * stack.getHeight() * imp.getBytesPerPixel());
			}
			catch (RuntimeException e) {
				// (closed meanwhile: it is not certain to stay)
			}
		}
		return free < 0;
	}

	/**
	 * The heap for an image's planes, claimed until it is released (other
	 * opens count it meanwhile; the calling thread's allocation of them takes
	 * it over), or null when they do not fit (see the class comment).
	 */
	static Claim claim(long planes, long planeBytes) {
		return claim(planes, planeBytes, 0);
	}

	/** The same, with so many bytes of the heap beside the planes. */
	static Claim claim(long planes, long planeBytes, long beside) {
		return decide(planes, planeBytes, beside, true, true);
	}

	/** {@link #claim}, but null too where only a collection could tell: for who asks again with one. */
	static Claim claimAtOnce(long planes, long planeBytes) {
		return decide(planes, planeBytes, 0, true, false);
	}

	/** A claim (an empty one unless claim) when the planes fit; with collect, a collection may tell. */
	private static Claim decide(long planes, long planeBytes, long beside, boolean claim, boolean collect) {
		long need = needed(planes, planeBytes) + beside, room = need + headroom(planes, planeBytes);
		// First with every plane the plugin allocated counted, then those of
		// ImageJ's images counted once, then after a collection. The arrays made
		// ahead for ImageJ's copies are in nobody's way: they go before the second
		for (int step = 0; step < (collect ? 3 : 2); step++) {
			if (step == 1) SparePlanes.drop();
			if (step == 2) collect();
			long spare = step == 0 ? SparePlanes.heap() : 0;
			List<ImagePlus> images = images();
			long held = held(images);
			Map<Object, Boolean> imagePlanes = step == 0 ? null : planesOf(images);
			images = null; // (a collection may follow)
			synchronized (HeapFit.class) {
				long free = heap() - held - claimed();
				if (room > free) return null;
				if (room <= free - tracked(imagePlanes) - spare) {
					Claim c = new Claim(claim ? need : 0);
					if (claim) {
						claims.add(c);
						CLAIM.set(c);
					}
					return c;
				}
			}
		}
		return null;
	}

	/** A claim of nothing yet, for {@link Claim#hold}: heap that the calling thread keeps for later images, until it releases it. */
	static Claim keep() {
		Claim c = new Claim(0);
		synchronized (HeapFit.class) {
			claims.add(c);
		}
		return c;
	}

	/** The heap neither ImageJ's open images nor those being opened take; garbage and what a script keeps count as free. */
	static long room() {
		long held = 0;
		// (one shown while it is read takes all of its planes, whatever is left of its claim)
		for (ImagePlus imp : images()) held += Opening.isRead(imp) ? Opening.unclaimed(imp) : heldBy(imp);
		return heap() - held - claimed();
	}

	/**
	 * The heap of the 8-bit copy of the shown plane that ImageJ draws an open
	 * image from: 8-bit and RGB planes are drawn as they are. held() leaves
	 * the copies out, and beside a big image they are nothing.
	 */
	static long screen(int bits, long pixels) {
		return bits == 16 || bits == 32 ? needed(1, pixels) : 0;
	}

	/**
	 * The same of an image so many of whose channels are shown together:
	 * ImageJ keeps such a copy of each, and the color plane it draws them into.
	 */
	static long screen(int bits, long pixels, int together) {
		return together > 1 ? together * screen(bits, pixels) + needed(1, 4 * pixels) : screen(bits, pixels);
	}

	/** Those copies of the images ImageJ has open. */
	static long screens() {
		long screens = 0;
		for (ImagePlus imp : images()) screens += screen(imp);
		return screens;
	}

	/** Those copies of one image, also of a virtual stack. */
	static long screen(ImagePlus imp) {
		return screen(imp.getBitDepth(), (long) imp.getWidth() * imp.getHeight(), imp.getDisplayMode() == IJ.COMPOSITE ? imp.getNChannels() : 1);
	}

	/** What those copies take beyond the one that most images have: 0 unless its channels are shown together. */
	static long moreScreen(ImagePlus imp) {
		return screen(imp) - screen(imp.getBitDepth(), (long) imp.getWidth() * imp.getHeight());
	}

	/**
	 * The part of the heap that Java 8's default collector gives to new
	 * objects only: images that stay open fill the rest, and then allocations
	 * fail with this much free. 0 for G1, whose parts change places.
	 */
	static long young() {
		long old = old();
		return old > 0 ? Math.max(0, MAX_HEAP - old) : 0;
	}

	/**
	 * How much more heap there will be once big images are in it: that
	 * collector sets a third of its part for new objects aside at first, which
	 * maxMemory() leaves out, and makes it an eighth or less of the part later.
	 */
	static long mayGrow() {
		long old = old();
		if (old <= 0) return 0;
		try {
			long all = Long.parseLong(vmOption("MaxHeapSize"));
			return Math.max(0, all - (all - old) / 8 - heap());
		}
		catch (NumberFormatException e) {
			return 0; // (not told)
		}
	}

	/** The most heap for objects that stay, where new ones have a part of their own; 0 for G1. */
	private static long old() {
		if (heapForTests >= 0 || REGION > 0) return 0;
		for (MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans())
			if (pool.getName().endsWith("Old Gen") || pool.getName().endsWith("Tenured Gen")) return pool.getUsage().getMax();
		return 0;
	}

	/** The planes of a virtual stack's block (free memory may lower it). */
	static final int VIEW_PLANES = ParallelVirtualStack.BLOCK_PLANES;
	/**
	 * The most planes a virtual stack made on this thread reads at once: the
	 * opener of many images that do not all fit leaves each its share.
	 */
	static final ThreadLocal<Integer> BLOCK_PLANES = ThreadLocal.withInitial(() -> VIEW_PLANES);

	/** See {@link #BLOCK_PLANES}. */
	public static int blockPlanes() {
		return BLOCK_PLANES.get();
	}

	/** Heap claimed for an image being opened. */
	static final class Claim {
		private long bytes;
		/** The thread that opens the image, and gives the claim back. */
		private final Thread opener = Thread.currentThread();

		private Claim(long bytes) {
			this.bytes = bytes;
		}

		/** What it claims now. */
		long bytes() {
			synchronized (HeapFit.class) {
				return bytes;
			}
		}

		/** Claims this much from now on. */
		void hold(long heap) {
			synchronized (HeapFit.class) {
				bytes = heap;
			}
		}

		/** Gives the heap back (again: nothing). */
		void release() {
			synchronized (HeapFit.class) {
				bytes = 0;
				claims.remove(this);
			}
			if (CLAIM.get() == this) CLAIM.remove();
		}
	}

	/**
	 * The heap claimed by images being opened. A claim whose thread has ended
	 * without giving it back (see collector) is dropped.
	 */
	static synchronized long claimed() {
		long sum = 0;
		for (Iterator<Claim> it = claims.iterator(); it.hasNext();) {
			Claim c = it.next();
			if (c.opener.isAlive()) sum += c.bytes;
			else it.remove();
		}
		return sum;
	}

	/** Counts planes the plugin allocated no longer: a few that are dropped at once, which are no image's, or whose heap is counted as an image's already. */
	public static synchronized void forget(Object[] planes) {
		for (Allocation a : allocations) {
			if (a.get() != planes[0]) continue;
			remove(a);
			return;
		}
	}

	/** The heap of the plugin's allocations not collected yet. */
	static synchronized long tracked() {
		return tracked(null);
	}

	/** What the lines of virtualMessage have in common. */
	static final String VIRTUAL = ": opened as a virtual stack, which reads its planes as they are shown: ";

	/**
	 * The line that tells the user an image opens as a virtual stack, and why:
	 * it does not fit (see the class comment), or the heap ran short while its
	 * planes were allocated.
	 */
	static String virtualMessage(String title, long planes, long planeBytes, boolean ranShort) {
		String virtual = title + VIRTUAL;
		if (ranShort) return virtual + "Fiji's memory ran short while its " + size(planes * planeBytes) + " were read";
		List<ImagePlus> images = images();
		long held = held(images), free;
		Map<Object, Boolean> imagePlanes = planesOf(images);
		synchronized (HeapFit.class) {
			free = Math.max(0, heap() - held - claimed() - tracked(imagePlanes));
		}
		return virtual + "its " + size(planes * planeBytes) + " need " + size(needed(planes, planeBytes) + headroom(planes, planeBytes))
			+ " of Fiji's memory, which has " + size(free) + " free";
	}

	/** Bytes as "8.4 GB", or "35 MB" under a GB. */
	private static String size(long bytes) {
		return bytes >= 1e9 ? String.format(Locale.ROOT, "%.1f GB", bytes / 1e9) : String.format(Locale.ROOT, "%.0f MB", bytes / 1e6);
	}

	/** An eighth of the heap: the most that planes kept beside an image's may take. */
	static long eighth() {
		return heap() / 8;
	}

	/** The most heap there is. */
	static long heap() {
		long h = heapForTests;
		return h >= 0 ? h : Runtime.getRuntime().maxMemory();
	}

	/**
	 * Room beside an image's planes: for the planes being allocated at once
	 * (where the allocation stops short of the heap's end), for ImageJ's
	 * screen and undo copies of a plane, and the reserve.
	 */
	static long headroom(long planes, long planeBytes) {
		return Allocator.of(planes, planeBytes).margin + 2 * needed(1, planeBytes);
	}

	/** The most heap that all arrays made ahead for ImageJ's copies may take together (settable for tests): a 16th of it, or 512 MB. */
	static volatile long spareLimit = Math.min(MAX_HEAP / 16, 512L << 20);

	/**
	 * How many of want arrays of planeBytes may be made before they are asked
	 * for (see SparePlanes): as many as take a quarter of the heap's room at
	 * most, garbage counted as in use, without the claims of images being
	 * opened and an eighth of the heap (a virtual stack reads ahead only while
	 * that is free), and no more than spareLimit.
	 */
	static int spare(int want, long planeBytes) {
		long array = (HEADER + planeBytes + 7) & ~7L, each = needed(1, planeBytes);
		Runtime rt = Runtime.getRuntime();
		double used = rt.totalMemory() - rt.freeMemory();
		// (Java 8 leaves out what the last region of an array has free: as if all in use were such planes)
		if (SIZES_ONLY && each > array) used *= (double) each / array;
		double room = heap() - used - claimed() - heap() / 8;
		return (int) Math.max(0, Math.min(want, Math.min(room / 4, spareLimit) / each));
	}

	/** Tens of MB: 32 MB, or a 64th of a small heap (at least 1 MB). */
	private static long reserveBytes() {
		return Math.max(1L << 20, Math.min(32L << 20, MAX_HEAP / 64));
	}

	// --- Collections ---

	/** Guards collector. */
	private static final Object RATIO = new Object();
	/**
	 * The thread that runs a Collector (the flag MaxHeapFreeRatio may
	 * not be the user's then), or null. With the heap full the JVM can end
	 * compiled methods without running their finally blocks
	 * ("OutOfMemoryError: failed reallocation of scalar replaced objects"), so
	 * it may never say that it is done; but it does nothing else, and has then
	 * ended.
	 */
	private static Thread collector = null;
	private static final String MAX_FREE = "MaxHeapFreeRatio";
	/**
	 * The user's value of the flag from before the plugin sets it until it is
	 * back: when it could not be set back, the next collection does it.
	 */
	private static volatile String notSetBack = null;
	/** Counts G1's full collections; null where System.gc() does not run one, or that cannot be told. */
	static final GarbageCollectorMXBean FULL = fullCollections();
	/** Where collections are not counted: when the last one that System.gc() returned from was asked for. */
	private static volatile long uncounted = System.nanoTime();
	/**
	 * How long a collection that the JVM does not run is asked for again, and
	 * the time between the tries; and how long a call waits at most, also for
	 * a System.gc() that does not return.
	 */
	private static final long ASK_NANOS = 250_000_000L, PARK_NANOS = 500_000L, WAIT_NANOS = 2_000_000_000L;
	/** For tests: called in place of System.gc(), or null. */
	static volatile Runnable gcForTests = null;

	/**
	 * A collection that leaves the heap its size. By its flag
	 * MaxHeapFreeRatio (70 by default) G1 would give most of a freed image's
	 * memory back to the system, only to grow the heap again, plane by plane
	 * and under one lock, for the image this collection is for. The flag is
	 * 100 meanwhile, and then what it was. A JVM that does not let it be set
	 * collects as it always does.
	 * <p>
	 * While a thread is in a JNI critical section, which another image's read
	 * is most of the time, System.gc() returns without having collected (Java
	 * 8 and 17), or not before a moment when none is (Java 21, where many
	 * readers' sections can overlap for long). A thread of its own calls it, again
	 * until the JVM has counted a full collection, for a quarter of a second,
	 * and the callers wait for the count, two seconds at most: what fits only
	 * after a collection then does not. Threads that ask at once share a
	 * collection: any that ran since a thread asked has seen its garbage.
	 * <p>
	 * Other collectors' collections are not counted, and the flag is not
	 * theirs. System.gc() is called once, on the thread of its own too: Java
	 * 21's parallel and serial collectors do not return either while critical
	 * sections overlap, and the caller may be ImageJ's event thread. A
	 * collector that runs beside the program (ZGC, or G1 with
	 * ExplicitGCInvokesConcurrent) can take longer than the two seconds on a
	 * large heap: what it has not collected by then does not fit yet, and may
	 * open as a virtual stack.
	 * <p>
	 * The arrays made ahead for ImageJ's copies (SparePlanes) are dropped first.
	 */
	public static void collect() {
		SparePlanes.drop();
		long asked = System.nanoTime(), before = FULL == null ? 0 : FULL.getCollectionCount();
		Thread mine = null;
		boolean interrupted = false, noThread = false;
		// Not a java.util.concurrent lock: waiting for one allocates, and the heap may be full
		synchronized (RATIO) {
			for (;;) {
				boolean collecting = collector != null && collector.isAlive();
				boolean ran = FULL == null ? uncounted - asked >= 0 : FULL.getCollectionCount() != before;
				long waited = System.nanoTime() - asked;
				// Its own thread has the flag to set back yet
				if (ran && !(collecting && collector == mine) || waited >= WAIT_NANOS) break;
				if (!collecting) {
					// (not counted: another caller's, asked for before, may have taken this long)
					if (FULL != null && waited >= ASK_NANOS) break;
					mine = startCollector();
					noThread = mine == null;
					if (noThread) break;
					collector = mine;
				}
				try {
					RATIO.wait(10);
				}
				catch (InterruptedException e) {
					interrupted = true;
				}
			}
		}
		if (noThread) System.gc();
		if (interrupted) Thread.currentThread().interrupt();
		settle();
	}

	/**
	 * Runs collectKeepingTheHeap once, or where collections are not counted,
	 * System.gc(). (Not a lambda: one first linked with the heap full fails for good.)
	 */
	private static final class Collector extends Thread {
		Collector() {
			super("PFV collection");
			setDaemon(true);
		}

		@Override
		public void run() {
			try {
				long now = System.nanoTime();
				if (FULL != null) collectKeepingTheHeap(now, FULL.getCollectionCount());
				else {
					gc();
					uncounted = now;
				}
			}
			catch (OutOfMemoryError e) {
				// the callers see whether a collection ran
			}
			finally {
				if (!finallySkippedForTests) {
					synchronized (RATIO) {
						if (collector == this) collector = null;
						RATIO.notifyAll();
					}
				}
			}
		}
	}

	/** System.gc(), or what a test runs in its place. */
	private static void gc() {
		Runnable test = gcForTests;
		if (test != null) test.run();
		else System.gc();
	}

	/** A Collector, started, or null when there is no thread to be had. RATIO held. */
	private static Thread startCollector() {
		try {
			Thread t = new Collector();
			t.start();
			return t;
		}
		catch (OutOfMemoryError | LinkageError e) {
			return null;
		}
	}

	/** Until a full collection has run (more than before are counted), or ASK_NANOS after asked. By the collecting thread only. */
	private static void collectKeepingTheHeap(long asked, long before) {
		String now = vmOption(MAX_FREE);
		// No longer 100: it has been set since by someone else, whose value stands
		if (now != null && !now.equals("100")) notSetBack = null;
		String max = notSetBack != null ? notSetBack : now;
		boolean change = max != null && !max.equals("100");
		try {
			if (change) {
				notSetBack = max;
				setVmOption(MAX_FREE, "100");
			}
			for (;;) {
				gc();
				if (FULL.getCollectionCount() != before || System.nanoTime() - asked > ASK_NANOS) break;
				LockSupport.parkNanos(PARK_NANOS);
			}
		}
		finally {
			// Whether it was set is read from the JVM: the call may fail after it did
			if (!finallySkippedForTests && (!change || max.equals(vmOption(MAX_FREE)) || setBack(max))) notSetBack = null;
		}
	}

	/**
	 * Gives the flag its value back. Setting it allocates a little, which can
	 * fail while the heap is full: it is tried for a second, and otherwise
	 * left to the next collection (false). By the collecting thread only.
	 */
	private static boolean setBack(String max) {
		long until = System.nanoTime() + 1_000_000_000L;
		while (!setVmOption(MAX_FREE, max)) {
			if (System.nanoTime() - until > 0) return false;
			LockSupport.parkNanos(10_000_000L);
		}
		return true;
	}

	// --- Allocation ---

	static byte[][] bytePlanes(long z, long n) {
		final int length = (int) n;
		return planes(z, n, byte[][]::new, i -> new byte[length]);
	}

	static short[][] shortPlanes(long z, long n) {
		final int length = (int) n;
		return planes(z, 2 * n, short[][]::new, i -> new short[length]);
	}

	static float[][] floatPlanes(long z, long n) {
		final int length = (int) n;
		return planes(z, 4 * n, float[][]::new, i -> new float[length]);
	}

	static int[][] intPlanes(long z, long n) {
		final int length = (int) n;
		return planes(z, 4 * n, int[][]::new, i -> new int[length]);
	}

	/**
	 * How planes are allocated: by how many cores at once, in runs of how
	 * many from a shared count, and how close to the heap's end the
	 * allocation may come (the planes all cores may be allocating, and the
	 * reserve). The cores are fewer where their planes at once would take
	 * more than a 16th of the heap.
	 */
	private static final class Allocator {
		final int workers, run;
		final long perPlane, margin;

		private Allocator(int workers, int run, long perPlane, long margin) {
			this.workers = workers;
			this.run = run;
			this.perPlane = perPlane;
			this.margin = margin;
		}

		static Allocator of(long planes, long planeBytes) {
			long array = (HEADER + planeBytes + 7) & ~7L;
			// a plane being allocated: whole regions, or its own size when it shares one
			long perPlane = REGION > 0 && 2 * array > REGION ? needed(1, planeBytes) : array;
			long budget = Math.max(perPlane, MAX_HEAP / 16);
			long n = Math.max(1, planes);
			int workers = (int) Math.max(1, Math.min(Math.min(n, ForkJoinPool.getCommonPoolParallelism() + 1), budget / perPlane));
			// Runs of small planes: few turns at the count
			int run = perPlane >= 1 << 20 ? 1 : (int) Math.max(1, Math.min(n / (workers * 16L), budget / workers / perPlane));
			return new Allocator(workers, run, perPlane, reserveBytes() + (long) workers * run * perPlane);
		}
	}

	/**
	 * z planes of planeBytes each, made by plane, in an array made by array,
	 * from all cores (the JVM zero-fills every new array on the allocating
	 * thread, which for a multi-gigabyte image takes longer than reading it).
	 * Nothing is thrown inside the pool's threads, which in Java 17 took them,
	 * and then Swing's and AWT's, down with the heap.
	 * <p>
	 * The cores look at the heap's use as they go (each time after half the
	 * planes that fit before a margin): once it comes within the margin of the
	 * heap's end (before each run then), a collection (two at most) tells
	 * garbage from what is alive, and the allocation goes on only if every
	 * plane left still fits before the margin. Each plane is made under a catch of
	 * OutOfMemoryError, and the reserve is looked at before each: a failure,
	 * or the reserve gone (the JVM freed it for a thread whose allocation would
	 * have failed), stops the others as well. When it stops, every plane made
	 * is dropped, for the next collection to give back to the rest of Fiji.
	 * <p>
	 * Planes that the thread's StopFlag leaves out are not made: their places
	 * are null (never the first's, by which the allocation is known).
	 * <p>
	 * In {@link #promptly} no collection is asked for: near the heap's end
	 * several planes do not fit, and a single one is made all the same.
	 *
	 * @throws DoesNotFit when the heap ran short, or the thread's StopFlag was
	 * raised: no plane is held any more
	 */
	static <T> T[] planes(long z, long planeBytes, IntFunction<T[]> array, IntFunction<T> plane) {
		final SoftReference<byte[]> canary;
		final T[] p;
		// What Java 8 leaves out of the heap's use for the plugin's planes allocated before
		final long[] unseenBefore = { 0 };
		try {
			canary = reserve();
			p = array.apply((int) z);
			unseenBefore[0] = unseen();
		}
		catch (OutOfMemoryError e) {
			throw new DoesNotFit("The heap is full: " + z + " planes cannot be allocated");
		}
		final int n = p.length;
		final Allocator how = Allocator.of(n, planeBytes);
		final int run = how.run;
		// What Java 8 leaves out of the heap's use for each plane of more than half a region
		final long unseenEach = SIZES_ONLY && how.perPlane > ((HEADER + planeBytes + 7) & ~7L) ? how.perPlane - ((HEADER + planeBytes + 7) & ~7L) : 0;
		final int failAt = failAtForTests;
		final List<WeakReference<Object>> track = allocatedForTests;
		final AtomicInteger next = new AtomicInteger(), started = new AtomicInteger();
		// The plane from which on the heap is looked at again (the look takes
		// the JVM's heap lock, which the allocations take too)
		final AtomicInteger lookAt = new AtomicInteger();
		final AtomicBoolean ranShort = new AtomicBoolean();
		final StopFlag stop = StopFlag.current();
		if (stop != null) stop.planes(p, false);
		final boolean prompt = isPrompt();
		final int[] collections = { 0 };
		final Object wall = new Object();
		Runnable work = () -> {
			while (!ranShort.get()) {
				if (stop != null && stop.isRaised()) {
					// (not ranShort(), which frees the reserve: other images' allocations would stop with it)
					ranShort.set(true);
					break;
				}
				int at = next.get();
				if (at >= n || at < 0) break;
				if (at >= lookAt.get()) {
					long want = Math.min(run, n - at) * how.perPlane;
					long room = room(unseenBefore[0] + unseenEach * at);
					if (prompt && n > 1 && room < how.margin + want) {
						// (not ranShort(), as above)
						ranShort.set(true);
						break;
					}
					if (!prompt && room < how.margin + want) {
						// Near the end of the heap: one core collects (twice at most)
						// and the others wait for what it finds
						boolean goOn = false;
						synchronized (wall) {
							if (!ranShort.get()) {
								at = Math.min(n, next.get());
								room = room(unseenBefore[0] + unseenEach * at);
								goOn = room >= how.margin + want - leftOut(stop, at, Math.min(n, at + run)) * how.perPlane;
								if (!goOn && collections[0] < 2) {
									collections[0]++;
									collect();
									unseenBefore[0] = unseen();
									at = Math.min(n, next.get());
									room = room(unseenBefore[0] + unseenEach * at);
									goOn = room >= how.margin + (n - at - leftOut(stop, at, n)) * how.perPlane;
								}
							}
						}
						if (!goOn) {
							// (stopped meanwhile: as above)
							if (stop != null && stop.isRaised()) ranShort.set(true);
							else ranShort(p, ranShort, canary);
							break;
						}
					}
					// Until the next look: half the planes that fit before the margin
					long ahead = Math.max(run, (room - how.margin) / how.perPlane / 2);
					int until = (int) Math.min(n, at + ahead);
					lookAt.accumulateAndGet(until, Math::max);
				}
				int i0 = next.getAndAdd(run);
				if (i0 >= n || i0 < 0) break;
				for (int i = i0, end = Math.min(n, i0 + run); i < end && !ranShort.get(); i++) {
					try {
						if (canary.get() == null) {
							ranShort(p, ranShort, canary);
							break;
						}
						if (stop != null && stop.leavesOut(i)) continue;
						if (failAt >= 0 && started.getAndIncrement() == failAt) {
							failAtForTests = -1;
							throw new OutOfMemoryError("failed for tests");
						}
						T t = plane.apply(i);
						if (track != null) track.add(new WeakReference<Object>(t));
						p[i] = t;
					}
					catch (OutOfMemoryError e) {
						// (in promptly not ranShort(), as above)
						if (prompt) ranShort.set(true);
						else ranShort(p, ranShort, canary);
					}
				}
			}
		};
		try {
			fromAllCores(how.workers, work, () -> ranShort(p, ranShort, canary));
			// With the heap full, Java can drop a core's work without running its
			// catch ("failed reallocation of scalar replaced objects"): its planes are missing
			for (int i = 0; i < n && !ranShort.get(); i++)
				if (p[i] == null && !(stop != null && stop.leavesOut(i))) {
					// (stopped meanwhile, so that nothing is left out any more: as above)
					if (stop != null && stop.isRaised()) ranShort.set(true);
					else ranShort(p, ranShort, canary);
				}
		}
		catch (OutOfMemoryError e) {
			ranShort(p, ranShort, canary);
		}
		if (ranShort.get()) {
			// Planes a core stored after another dropped them
			Arrays.fill(p, null);
			throw new DoesNotFit("The heap ran short while " + n + " planes were allocated; they have been dropped");
		}
		if (n > 0) {
			long need = needed(n, planeBytes);
			synchronized (HeapFit.class) {
				drain();
				add(new Allocation(p[0], need, unseenEach * n));
				// The image's claim, if this thread opens one, becomes these planes
				Claim c = CLAIM.get();
				if (c != null) c.bytes -= Math.min(c.bytes, need);
			}
		}
		if (stop != null) stop.planes(p, true);
		return p;
	}

	/**
	 * What read gives, for a user who waits for a plane while an image is being
	 * read. Its allocations ask for no collection: on Java 21 that waits until no
	 * native of the other read holds an array, for up to two seconds. Where the
	 * heap is short several planes do not fit, and a single one is allocated all
	 * the same: the image's claim has room for it, so only garbage is in its way,
	 * and of that the JVM frees enough by itself, in a tenth of a second: nearly
	 * always; if not, the caller collects and tries again.
	 */
	static <T> T promptly(Supplier<T> read) {
		PROMPT.set(true);
		try {
			return read.get();
		}
		finally {
			PROMPT.remove();
		}
	}

	/** Whether the calling thread is in {@link #promptly}. */
	public static boolean isPrompt() {
		return PROMPT.get() != null;
	}

	/** How many of the planes from (0-based) up to to the read leaves out. */
	private static int leftOut(StopFlag stop, int from, int to) {
		int left = 0;
		for (int i = from; stop != null && i < to; i++)
			if (stop.leavesOut(i)) left++;
		return left;
	}

	/** Work given to a thread of the common pool, which need never begin it. */
	static final class Helper extends RecursiveAction {
		private static final long serialVersionUID = 1L;
		/** The work, until a thread takes it to begin, or the caller to bar it (then nothing holds the image's planes for it). */
		private final transient AtomicReference<Runnable> work;
		private final transient Thread caller;
		/** Who began the work (set before it is taken) */
		transient volatile Thread by;
		private transient volatile Throwable failure;
		private volatile boolean done;

		Helper(Runnable work, Thread caller) {
			this.work = new AtomicReference<>(work);
			this.caller = caller;
		}

		@Override
		protected void compute() {
			by = Thread.currentThread();
			Runnable w = work.getAndSet(null);
			if (w == null) return;
			try {
				w.run();
			}
			catch (Throwable e) {
				failure = e;
			}
			done = true;
			LockSupport.unpark(caller);
		}

		/** Whether the work, which was begun, is over: also where its end was dropped with the heap full, which done does not tell. */
		boolean ended() {
			return done || isDone() || !by.isAlive();
		}

		/**
		 * Whether the thread that began the work has left it, also where Java
		 * dropped its end and the thread lives on (what it ran the helper from
		 * may catch the error: a task that joins others, or a thread that is
		 * not the pool's). Such a thread is not the plugin's and cannot note
		 * what it does next, as FolderPrefetch's readers do, but its stack
		 * tells: by is set inside compute, which is on it until the work is
		 * over. The stack is asked for at a safepoint: not at every look.
		 */
		boolean left() {
			if (!stacksLoaded && !(stacksLoaded = loadStacks())) return false; // at a later look
			StackTraceElement[] stack = by.getStackTrace();
			for (StackTraceElement e : stack)
				if (e.getMethodName().equals("compute") && e.getClassName().equals(Helper.class.getName())) return false;
			// (none is given of a thread that has ended, or that could not be asked)
			return stack.length > 0;
		}

		/**
		 * Waits until the work, which was begun, is over; returns whether the
		 * calling thread was interrupted meanwhile. The thread's stack is
		 * looked at after every so many ns.
		 */
		boolean await(long every) {
			boolean interrupted = false;
			long asked = System.nanoTime();
			for (;;) {
				try {
					if (ended()) return interrupted;
					LockSupport.parkNanos(LOOK_NANOS);
					// (an interrupted thread does not park)
					if (Thread.interrupted()) interrupted = true;
					if (System.nanoTime() - asked < every) continue;
					if (left()) return interrupted;
				}
				catch (OutOfMemoryError | LinkageError | SecurityException e) {
					// With the heap full any step can throw, one first run most of all. The helper may be writing yet: at a later look
				}
				asked = System.nanoTime();
			}
		}
	}

	/**
	 * Whether the common pool has threads at all (a JVM option can leave it
	 * none; getParallelism() says 1 then). Without any, a helper that lands on
	 * another thread's task would keep that thread from it for good.
	 */
	private static final boolean POOL = !ForkJoinPool.commonPool().toString().contains("parallelism = 0,");

	/** How long fromAllCores waits before it looks at the helpers again, unless one wakes it. */
	private static final long LOOK_NANOS = 10_000_000L;
	/** How long before it looks at the stack of a helper's thread, and between two such looks (settable for tests). */
	static volatile long stackNanos = 1_000_000_000L;
	/** Whether loadStacks has succeeded: tried when this class is first used, and before a look at a stack until it has. */
	private static volatile boolean stacksLoaded = loadStacks();
	static {
		// A wait's steps too can take memory when first run: run once here, for this thread, which is in no helper
		if (stacksLoaded) {
			try {
				Thread me = Thread.currentThread();
				Helper h = new Helper(null, me);
				h.by = me;
				LockSupport.unpark(me); // (so it does not park)
				if (h.await(0)) me.interrupt();
			}
			catch (OutOfMemoryError e) {
				// (then they are first run when needed)
			}
		}
	}

	/**
	 * Has Java load what it needs to give a thread's stack; returns whether it
	 * is loaded. Java 9 and later load a class of theirs for the first stack
	 * given; where that runs out of memory, no stack can be given again until
	 * Fiji is restarted, nor any exception's trace. So it is not tried unless
	 * there is room (another image may have filled the heap before the
	 * plugin's first).
	 */
	private static boolean loadStacks() {
		try {
			byte[] room = new byte[1 << 20];
			// (a new Throwable's would not do: it has none of Java's own methods on it)
			return room.length > 0 && Thread.currentThread().getStackTrace().length > 0;
		}
		catch (OutOfMemoryError | LinkageError | SecurityException e) {
			return false;
		}
	}

	/**
	 * Runs work, which shares out its planes itself, on this thread and on
	 * those of the common pool that come to it, workers in all at most, and
	 * returns once none runs it any more. When it fails, stop is run, which
	 * ends the others.
	 * <p>
	 * It never waits for work that no thread has begun, as a parallel stream
	 * does: the pool's threads may all be waiting for the caller, such as for
	 * a virtual stack that the caller reads a block of, when another plugin
	 * asks for its planes in a parallel stream (until 1.6.4 Fiji then hung).
	 * And it does not join the helpers, as a pool's thread that joins may run
	 * other tasks meanwhile, which could enter a stack it has locked.
	 */
	static void fromAllCores(int workers, Runnable work, Runnable stop) {
		if (workers <= 1 || !POOL) {
			work.run();
			return;
		}
		Helper[] helpers = new Helper[workers - 1];
		for (int i = 0; i < helpers.length; i++) helpers[i] = new Helper(work, Thread.currentThread());
		Throwable failure = null;
		try {
			try {
				for (Helper h : helpers) h.fork();
			}
			catch (RejectedExecutionException | OutOfMemoryError e) {
				// fewer helpers
			}
			work.run();
		}
		catch (Throwable e) {
			failure = e;
			stop.run();
		}
		// (the last forked is the first the pool can take back)
		for (int i = helpers.length - 1; i >= 0; i--) {
			if (helpers[i].work.getAndSet(null) == null) continue;
			helpers[i].tryUnfork();
			helpers[i] = null;
		}
		boolean interrupted = false;
		for (Helper h : helpers) {
			if (h == null) continue;
			if (h.await(stackNanos)) interrupted = true;
			if (failure == null) failure = h.failure;
		}
		if (interrupted) Thread.currentThread().interrupt();
		if (failure instanceof Error) throw (Error) failure;
		if (failure != null) throw (RuntimeException) failure;
	}

	/** The heap's room: its maximum less its use and less unseen, what Java 8 leaves out of the use. */
	private static long room(long unseen) {
		if (roomForTests >= 0) return roomForTests;
		Runtime rt = Runtime.getRuntime();
		return rt.maxMemory() - rt.totalMemory() + rt.freeMemory() - unseen;
	}

	/** Stops an allocation of planes: drops them, and frees the reserve for the rest of Fiji. */
	private static void ranShort(Object[] p, AtomicBoolean ranShort, SoftReference<byte[]> canary) {
		ranShort.set(true);
		canary.clear();
		Arrays.fill(p, null);
	}

	/** What Java 8 leaves out of the heap's use for the plugin's planes not collected yet. */
	private static synchronized long unseen() {
		drain();
		return allocatedUnseen;
	}

	/** The reserve, allocated anew if the JVM freed it (made a little short of whole regions). */
	private static synchronized SoftReference<byte[]> reserve() {
		if (reserve.get() == null) reserve = new SoftReference<byte[]>(new byte[(int) reserveBytes() - 64]);
		return reserve;
	}

	/** For tests: the reserve every allocation looks at, or null if one has freed it. */
	static synchronized Object reserveForTests() {
		return reserve.get();
	}

	// --- The JVM ---

	private static long region() {
		if (!"true".equals(vmOption("UseG1GC"))) return 0;
		try {
			return Long.parseLong(vmOption("G1HeapRegionSize"));
		}
		catch (NumberFormatException e) {
			return 0;
		}
	}

	private static GarbageCollectorMXBean fullCollections() {
		// System.gc() does nothing, or starts a concurrent collection and waits for it
		if (REGION == 0 || "true".equals(vmOption("DisableExplicitGC")) || "true".equals(vmOption("ExplicitGCInvokesConcurrent"))) return null;
		try {
			for (GarbageCollectorMXBean b : ManagementFactory.getGarbageCollectorMXBeans())
				if (b.getName().equals("G1 Old Generation") && b.getCollectionCount() >= 0) return b;
		}
		catch (RuntimeException | LinkageError e) {
			// not told: System.gc() is called once
		}
		return null;
	}

	/** A HotSpot flag's value, or null from JVMs that do not tell (or with the heap full). */
	static String vmOption(String name) {
		try {
			Class<?> bean = Class.forName("com.sun.management.HotSpotDiagnosticMXBean");
			Object diagnostic = ManagementFactory.getPlatformMXBean(bean.asSubclass(PlatformManagedObject.class));
			Object option = bean.getMethod("getVMOption", String.class).invoke(diagnostic, name);
			return (String) option.getClass().getMethod("getValue").invoke(option);
		}
		catch (ReflectiveOperationException | RuntimeException | LinkageError | OutOfMemoryError e) {
			return null;
		}
	}

	/** Sets a HotSpot flag that can be set while the JVM runs; false when it was not set. */
	private static boolean setVmOption(String name, String value) {
		Predicate<String> refused = refusedForTests;
		if (refused != null && refused.test(value)) return false;
		try {
			Class<?> bean = Class.forName("com.sun.management.HotSpotDiagnosticMXBean");
			Object diagnostic = ManagementFactory.getPlatformMXBean(bean.asSubclass(PlatformManagedObject.class));
			bean.getMethod("setVMOption", String.class, String.class).invoke(diagnostic, name, value);
			return true;
		}
		catch (ReflectiveOperationException | RuntimeException | LinkageError | OutOfMemoryError e) {
			return false;
		}
	}
}
