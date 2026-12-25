package edu.abc.berkeley;

import java.awt.GraphicsEnvironment;
import java.awt.Window;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntConsumer;
import java.util.function.IntPredicate;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import ij.CompositeImage;
import ij.IJ;
import ij.ImagePlus;
import ij.ImageStack;
import ij.Prefs;
import ij.WindowManager;
import ij.io.FileInfo;
import ij.plugin.frame.ContrastAdjuster;

/**
 * Opens a folder's TIFFs and Zarrs several at a time, ahead of the folder
 * opener, which takes them in order. A small file read alone keeps few cores
 * busy: most of its time goes to starting the read (opening the file, waking
 * the threads) and building its image, which files read at once overlap.
 * <p>
 * Each reader's native reads get an equal share of the cores, files are read
 * at most a window ahead of the opener (see {@link #take}), and they show no progress of their own
 * (the opener counts files as it takes them). A file opens to the same image
 * whichever thread opens it, and the opener takes them in its own order, so
 * the folder opens exactly as it does one file at a time. A file that cannot
 * be opened throws when the opener takes it, as it would have then.
 * <p>
 * The files of a text list ({@link #startList}) are read the same way. Their
 * images stay open, each by itself, and may be of any size. So are files
 * dropped on the window together ({@link #startDropped}), whose opener takes
 * them as they are read ({@link #next}).
 * <p>
 * Where memory runs short, reading ahead takes none from the next image: a
 * file that did not fit beside those read ahead is opened again without them
 * (see {@link #take}).
 */
public final class FolderPrefetch implements AutoCloseable {

	/**
	 * For tests and benchmarks: how many files to read at once, instead of the
	 * number chosen from their size (1: none ahead).
	 */
	public static final String READERS_PROPERTY = "pfv.folderReaders";

	/** How many of a folder's entries are looked up at once: each waits for a round trip on network storage. */
	static final int LOOKUPS = 16;
	/** The most the images read ahead may hold together, beside an eighth of the heap. */
	private static final long MOST_AHEAD = 4L << 30;

	/**
	 * A list of files of up to {@link #SMALL} begins with this many opened one
	 * after another: in a Java just started nothing is loaded or compiled yet,
	 * and eight readers at that together took the first list, of 20 small
	 * files, 1.4 times as long as one after another; after two files it is as
	 * fast, and 500 files open sooner too.
	 */
	private static final int ALONE = 2;
	/**
	 * A folder of files of up to 1 MB gets at most one reader for this many
	 * of its files, but never fewer than the few it begins with: in a Java
	 * just started, 48 readers for the last 44 of 60 files took 15 ms longer
	 * than the first 8 going on.
	 */
	private static final int FILES_EACH = 8;
	private static final long SMALL = 16L << 20;

	/**
	 * Pixels of a plane from which a reader draws it for the window of a
	 * dropped image: smaller ones are drawn in no time, unless their channels
	 * are shown together.
	 */
	private static final long DRAWN = 1L << 20;

	/** The files, in the order they are taken. */
	private final String[] paths;
	private final boolean[] ours;
	/** A TIFF of them that the opener has described, or null. */
	private final TiffImage described;
	/** What {@link FolderPlanes} knows of the files, once it does, or null: they need not be described again. */
	volatile FolderPlanes known;
	/** The files of a text list, or dropped ones, not of a folder. */
	private final boolean list;
	/** Files dropped together: they may be taken in any order (see {@link #next}). */
	private final boolean dropped;
	/** The files are read, but no image is made of them (see {@link #rehearse}). */
	private final boolean rehearsal;
	/** The Log's lines from opening each file, until it is taken. */
	private final List<List<String>> lines;
	/** The last image fit in memory (while they do not, none is read ahead). */
	private boolean roomy = true;
	/** Of dropped files, one there was no memory for at all: its planes' size, and what ImageJ's images held then (see isFull). */
	private volatile long fullPlane = Long.MAX_VALUE, fullHeld = 0;
	/** None is read ahead of the files before this one: memory ran short a moment ago. */
	private int alone = 0;
	/** The bytes of the TIFFs opened here (0: a Zarr folder). */
	private final long[] stored;
	private final ThreadPoolExecutor pool;
	private final List<Reading> pending;
	/** Every reader thread made. */
	private final List<Reader> threads = new ArrayList<Reader>();
	/** Files read ahead whatever they hold: two for each of the few readers. */
	private final int sure;
	private final int cores;
	/** The files' typical size, and the most heap there is. */
	private final long size, maxHeap;
	/** What the images read ahead may hold together, for the files past the sure ones. */
	private final long budget;
	/** Past this much heap in images, only the sure files are read ahead (3/4 of it). */
	private final long nearlyFull;
	/** The heap of the images ImageJ has open and of those taken (for dropped files also of those being opened as it began). */
	private long held;
	/** The most heap an image of this folder takes, as far as known (0: none known yet). */
	private volatile long imageHeap;
	/** Files read at once, and how many of them at first and once the heap is nearly full. */
	final int readers, few;
	private final boolean macDisk;
	/** The threads of a dropped file's read outside the readers (every core, or what OMP_NUM_THREADS says). */
	private final int everyCore;
	/** The cores of each reader. */
	private volatile int threadsEach;
	/** The files up to this one have been handed to the readers. */
	int submitted = 0;
	/** The files taken. */
	private int taken = 0;
	/** Of dropped files: which are taken, the first that is not, and since when (ns) the opener has been waiting for it (0: it has not). */
	private final boolean[] gone;
	private int first = 0;
	private long since = 0;
	/** Notified as a file is done. */
	private final Object arrival = new Object();
	/** The files whose reader was lost (see {@link Reading}). */
	int lost = 0;
	/** What the dropped files left to take hold, and of the images taken their files and their heap. */
	private long storedLeft, takenStored, takenHeap;
	/** Whether the files have been asked for their images' sizes (see keepRoom). */
	private boolean looked = false;
	/** Of dropped files: which are opened (guarded by itself, as are views, kept and keeps). */
	private final boolean[] isOpen;
	/** Of those: what ImageJ's copies for the screen take beyond one, once they are shown (see {@link HeapFit#moreScreen}). */
	private final long[] more;
	/** What those copies of the images open before, and of the dropped files' taken since, take in all. */
	private long copies;
	/**
	 * Of dropped files whose images do not all fit in memory: the heap each
	 * takes as a virtual stack, and what is kept for those not opened (and
	 * for what HeapFit does not count: see keepRoom). Null while they seem to
	 * fit.
	 */
	private long[] views = null;
	private HeapFit.Claim kept = null;
	private long keeps = 0;
	/** The planes such a stack may read at once. */
	private volatile int viewPlanes = HeapFit.VIEW_PLANES;

	/**
	 * How long, in ms, the opener of dropped files waits for the next one in
	 * their order before it takes a later one that is done: readers finish
	 * files begun together in any order.
	 */
	static volatile long patience = 50;

	/** How often, in ms, the opener waiting for a file looks whether its reader was lost. */
	static volatile long lookEvery = 1000;
	/**
	 * For tests: called by the reader of each file (its index) as it starts it.
	 * True: the reader goes on without the file; if it throws, the reader ends.
	 */
	static volatile IntPredicate losesForTests = null;
	/** For tests: called with each file's index as a reader opens it; what it throws fails the file. */
	static volatile IntConsumer readsForTests = null;
	/** For tests: whether a file (its path) counts as being on a Mac's disk, or null to ask the system. */
	static volatile Predicate<String> macDiskForTests = null;
	/** For tests: no reader thread can be made any more. */
	static volatile boolean noThreadsForTests = false;

	/**
	 * Asks for each of n entries, up to {@link #LOOKUPS} at a time on threads
	 * of its own and this one, and returns when all are done. What the first
	 * entry (in order) that fails throws is thrown, as one after another would.
	 */
	static void lookUp(int n, IntConsumer entry) {
		// Few entries are not worth a thread each
		lookUp(n, Math.min(LOOKUPS, n / 8), entry);
	}

	/** {@link #lookUp(int, IntConsumer)}, up to atOnce entries at a time. */
	static void lookUp(int n, int atOnce, IntConsumer entry) {
		final AtomicInteger next = new AtomicInteger();
		final Object lock = new Object();
		final int[] failedAt = { n };
		final Throwable[] failure = { null };
		final boolean[] asked = new boolean[n];
		Runnable work = () -> {
			for (int i; (i = next.getAndIncrement()) < n;) {
				try {
					entry.accept(i);
					asked[i] = true;
				}
				catch (RuntimeException | Error e) {
					next.set(n); // those before it are being asked for already
					synchronized (lock) {
						if (i < failedAt[0]) {
							failedAt[0] = i;
							failure[0] = e;
						}
					}
				}
			}
		};
		List<Thread> helpers = new ArrayList<Thread>();
		for (int k = 1; k < Math.min(atOnce, n); k++) {
			Thread t = new Thread(work, "PFV folder lookup " + k);
			t.setDaemon(true);
			try {
				t.start();
			}
			catch (OutOfMemoryError e) {
				break; // no more threads to be had: these do
			}
			helpers.add(t);
		}
		work.run();
		boolean interrupted = false;
		for (Thread t : helpers) {
			while (true) {
				try {
					t.join();
					break;
				}
				catch (InterruptedException e) {
					interrupted = true;
				}
			}
		}
		if (interrupted) Thread.currentThread().interrupt();
		// The entries of a helper that was lost while the heap was full (see
		// Reading) have no answer: without one, a folder's file would be left out
		for (int i = 0; i < failedAt[0]; i++)
			if (!asked[i]) entry.accept(i);
		if (failure[0] instanceof Error) throw (Error) failure[0];
		if (failure[0] != null) throw (RuntimeException) failure[0];
	}

	/**
	 * Reads ahead for the folder's files (in the order the opener takes them),
	 * or returns null when one at a time is as fast: for big files, or fewer
	 * than two the plugin opens itself. described is a TIFF of the folder the
	 * opener has described (it tells what an image holds), or null; listing,
	 * if not null, spares asking for the sizes of the files it knows.
	 */
	public static FolderPrefetch start(String directory, String[] files, TiffImage described, FolderListing listing) {
		return start(directory, files, described, listing, Runtime.getRuntime().availableProcessors(), Runtime.getRuntime().maxMemory());
	}

	static FolderPrefetch start(String directory, String[] files, TiffImage described, FolderListing listing, int cores, long maxHeap) {
		final String[] paths = new String[files.length];
		final boolean[] ours = new boolean[files.length], folder = new boolean[files.length];
		final long[] stored = new long[files.length];
		lookUp(files.length, i -> {
			paths[i] = directory + File.separator + files[i];
			long listed = listing == null ? -1 : listing.size(files[i]);
			if (listed >= 0) {
				ours[i] = PRT.isTiff(files[i]); // (a Zarr is a folder)
				stored[i] = listed;
				return;
			}
			File f = new File(paths[i]);
			ours[i] = !"RoiSet.zip".equals(files[i]) && (PRT.isTiff(files[i]) || ZarrMetadata.isZarr(f));
			if (ours[i] && !(folder[i] = f.isDirectory())) stored[i] = f.length();
		});
		return start(paths, ours, stored, folder, null, described, described != null ? Arrays.asList(files).indexOf(described.title) : -1, false, false, false, cores, maxHeap);
	}

	/**
	 * Reads a folder's files as {@link #start} and {@link #take} do, with two
	 * readers, but makes no images of them, as ImageJ would number those, and
	 * says nothing: so that what the first folder opened needs is loaded.
	 */
	static void rehearse(String directory, String[] files) {
		String[] paths = new String[files.length];
		boolean[] ours = new boolean[files.length];
		long[] stored = new long[files.length];
		for (int i = 0; i < files.length; i++) {
			paths[i] = directory + File.separator + files[i];
			ours[i] = true;
			stored[i] = new File(paths[i]).length();
		}
		try (FolderPrefetch p = start(paths, ours, stored, new boolean[files.length], null, null, -1, false, false, true, 4, Runtime.getRuntime().maxMemory())) {
			for (int i = 0; p != null && i < files.length; i++) p.take(i);
		}
	}

	/**
	 * Reads ahead for the TIFFs and Zarr folders of a text list (their paths,
	 * in the list's order), or returns null when one at a time is as fast (up
	 * to two files, or big ones) or needed: while ImageJ has a global
	 * calibration, an image of another one asks the user about it, and the
	 * answer counts for the images after it. Nor are they read ahead with
	 * ImageJ's inverting lookup table: show() inverts the table, and the
	 * calibration, which remembers whether it is inverted (for the optical
	 * density), may exist by then, as the image has been asked for its stack.
	 */
	static FolderPrefetch startList(String[] paths) {
		return startList(paths, Runtime.getRuntime().availableProcessors(), Runtime.getRuntime().maxMemory());
	}

	static FolderPrefetch startList(String[] paths, int cores, long maxHeap) {
		return start(paths, false, cores, maxHeap);
	}

	/**
	 * Reads ahead for TIFFs and Zarr folders dropped on the window together,
	 * whose opener asks {@link #next} for the file to take. Those it does not
	 * {@link #handles handle} are to be opened on a thread of their own each:
	 * big files, and ones much bigger than the others, which would keep a
	 * reader's few cores for long (see {@link #biggest}), and Zarrs whose
	 * metadata does not tell their size. Null when all are: also up to two
	 * files, and as for a list while ImageJ has a global calibration or
	 * inverts lookup tables.
	 */
	static FolderPrefetch startDropped(String[] paths) {
		return startDropped(paths, Runtime.getRuntime().availableProcessors(), Runtime.getRuntime().maxMemory());
	}

	static FolderPrefetch startDropped(String[] paths, int cores, long maxHeap) {
		FolderPrefetch p = start(paths, true, cores, maxHeap);
		if (p != null) p.keepRoom(Math.max(4, p.firstRatio()));
		return p;
	}

	/** How many times its file the first image takes, as compressed ones take more; 0 if it does not tell. */
	private double firstRatio() {
		int i = 0;
		while (!ours[i]) i++;
		long[] image = imageSize(i, true);
		return stored[i] > 0 ? (double) (HeapFit.needed(image[0], image[1]) + image[2]) / stored[i] : 0;
	}

	/**
	 * The planes of the image at index i, the bytes of each and, if screen,
	 * the heap of ImageJ's copies for the screen, and what they take beyond
	 * one; none of a file that cannot be opened, which says so when it is.
	 */
	private long[] imageSize(int i, boolean screen) {
		try {
			if (PRT.isTiff(paths[i])) {
				TiffImage t = TiffImage.open(paths[i]);
				return imageSize(t.planes(), t.bytesPerPlane(), t.displayBits(), (long) t.width * t.height, screen ? together(t) : 1);
			}
			ZarrImage z = ZarrImage.open(new File(paths[i]));
			// (as PRZ shows them)
			int together = z.channels() <= 7 ? (int) z.channels() : 1;
			return imageSize(z.depth() * z.channels() * z.frames(), z.width() * z.height() * (z.displayBits() / 8), z.displayBits(), z.width() * z.height(), together);
		}
		catch (RuntimeException | Error e) {
			return new long[4];
		}
	}

	private static long[] imageSize(long planes, long planeBytes, int bits, long pixels, int together) {
		long copies = HeapFit.screen(bits, pixels, together);
		return new long[] { planes, planeBytes, copies, copies - HeapFit.screen(bits, pixels) };
	}

	/** How many channels of a TIFF are shown together, as PRT opens it in memory: its samples, or what ImageJ's description says. */
	private static int together(TiffImage t) {
		int channels = t.channels();
		if (channels == 1 && t.planes() > 1) {
			FileInfo[] info;
			try {
				info = ImageJDescription.read(t.path, t.directories());
			}
			catch (RuntimeException | Error e) {
				return 1; // (a damaged one: PRT opens the file without it)
			}
			String text = info != null && info.length > 0 ? info[0].description : null;
			if (text == null || !text.contains("mode=composite")) return 1;
			Matcher m = CHANNELS.matcher(text);
			if (m.find()) channels = Integer.parseInt(m.group(1));
		}
		return channels <= CompositeImage.MAX_CHANNELS ? channels : 1;
	}

	/** The channels in ImageJ's description of a TIFF. */
	private static final Pattern CHANNELS = Pattern.compile("(?m)^channels=([0-9]{1,9})");

	/** For files each of which opens as an image of its own. */
	private static FolderPrefetch start(String[] paths, boolean dropped, int cores, long maxHeap) {
		if (paths.length < 3 || Prefs.useInvertingLut || ImagePlus.getStaticGlobalCalibration() != null) return null;
		final boolean[] ours = new boolean[paths.length], folder = new boolean[paths.length];
		final long[] stored = new long[paths.length];
		final boolean[] mac = new boolean[paths.length];
		lookUp(paths.length, i -> {
			File f = new File(paths[i]);
			ours[i] = true;
			if (!(folder[i] = f.isDirectory())) stored[i] = f.length();
			else if (dropped) {
				stored[i] = zarrBytes(f);
				ours[i] = stored[i] > 0 && !PRT.isTiff(paths[i]); // (open goes by the name, and would take it for a TIFF)
			}
			mac[i] = onMacDisk(paths[i]);
		});
		return start(paths, ours, stored, folder, mac, null, -1, true, dropped, false, cores, maxHeap);
	}

	/**
	 * stored are the files' sizes, of a folder (a Zarr) 0 or what its pixels take.
	 * described is the file at index at (-1: of none, and it tells nothing).
	 * mac tells which files are on a Mac's disk, where most of them must be
	 * for the list to count as there; null: the first file's folder tells.
	 */
	private static FolderPrefetch start(String[] paths, boolean[] ours, long[] stored, boolean[] folder, boolean[] mac, TiffImage described, int at,
		boolean list, boolean dropped, boolean rehearsal, int cores, long maxHeap)
	{
		int count = 0;
		for (boolean o : ours)
			if (o) count++;
		if (count < 2) return null;
		long size = typicalSize(paths, ours, stored, folder);
		// A TIFF much bigger than the typical file is read by the
		// opener itself, with every core, rather than by a reader given a few
		for (int i = 0; i < paths.length; i++) {
			if (ours[i] && stored[i] > biggest(size, dropped)) {
				ours[i] = false;
				count--;
			}
		}
		if (count < 2) return null;
		// (a file that is filtered out, or read by the opener, tells nothing)
		boolean tells = at >= 0 && ours[at];
		long imageBytes = tells ? described.planeBytes() : 0;
		long imageHeap = tells ? HeapFit.needed(described.planes(), described.bytesPerPlane()) : 0;
		int onMac = 0, first = -1;
		for (int i = 0; i < paths.length; i++) {
			if (!ours[i]) continue;
			if (first < 0) first = i;
			if (mac != null && mac[i]) onMac++;
		}
		boolean macDisk = mac != null ? 2 * onMac > count : onMacDisk(paths[first]);
		int few = fewReaders(size, cores, maxHeap), readers = readers(size, imageBytes, imageHeap, count, cores, maxHeap, macDisk && !list);
		if (!list && Math.max(size, imageBytes) <= 1L << 20) readers = Math.max(few, Math.min(readers, count / FILES_EACH));
		// (what a list's images hold shows later: see manyReaders. A short
		// list's few files share all the cores)
		if (list) few = Math.min(few, count);
		String forced = System.getProperty(READERS_PROPERTY);
		if (forced != null) {
			try {
				few = readers = Integer.parseInt(forced.trim());
			}
			catch (NumberFormatException e) {
				// ignored: the size decides
			}
		}
		if (readers <= 1) return null;
		// The opener's thread loads the natives, as its first read would: when
		// they cannot be loaded it reads the files itself and fails on the
		// first, with the loader's explanation, as it always has
		try {
			NativeLibraries.load();
		}
		catch (Throwable e) {
			return null;
		}
		return new FolderPrefetch(paths, ours, stored, described, list, dropped, rehearsal, size, imageHeap, readers, few, maxHeap, cores, macDisk);
	}

	/**
	 * Whether path is on a disk of this Mac, and not on a network drive:
	 * disks share the upper byte of their device numbers with the system's,
	 * and what is no disk has another. (Java's file store would say so too,
	 * but it asks every mounted drive, and may wait for one whose server is
	 * gone.)
	 */
	static boolean onMacDisk(String path) {
		Predicate<String> test = macDiskForTests;
		if (test != null) return test.test(path);
		if (!System.getProperty("os.name", "").startsWith("Mac")) return false;
		try {
			return deviceType(path) == deviceType("/");
		}
		catch (IOException | RuntimeException e) {
			return false;
		}
	}

	private static long deviceType(String path) throws IOException {
		return ((Number) Files.getAttribute(Paths.get(path), "unix:dev")).longValue() >> 24 & 0xff;
	}

	/**
	 * As {@link #readers(long, long, long, int, int, long)}, but the few
	 * readers for files of up to 1 MB on a Mac's disk. Measured on 6 fast and
	 * 4 slow cores and the internal SSD (the files in a disk image, mounted
	 * anew for each first open): 10,000 files of 128 KB opened the first time
	 * in 4.5 s with 5 readers, 5.3 to 5.4 s with 6 to 64 and 4.7 s in 1.6.4.
	 * Of 8 MB, 300 files took 3.8 s with 5 readers and 1.6 s with 8.
	 */
	static int readers(long size, long imageBytes, long imageHeap, int files, int cores, long maxHeap, boolean macDisk) {
		if (macDisk && Math.max(size, imageBytes) <= 1L << 20) return fewReaders(size, cores, maxHeap);
		return readers(size, imageBytes, imageHeap, files, cores, maxHeap);
	}

	/**
	 * How many files to read at once, from their typical size, what an image
	 * holds and the heap it takes (0: not known) and their count. Small files wait for round trips
	 * to the storage more than for cores: up to 1 MB twice as many as cores,
	 * and 32 to 64 (a folder of few files gets fewer, see {@link
	 * #FILES_EACH}); up to 16 MB one per core, and 8 to 32 (on 24 cores and
	 * network storage, 10,000 files of 128 KB opened 1.6 to 4 times faster
	 * than in 1.6.4, 300 of 8 MB 1.1 to 1.4). Bigger files, compressed ones whose
	 * images are bigger included, go by {@link #fewReaders}; so does the
	 * memory: the images read ahead (two per reader) stay within 4 GiB and an
	 * eighth of the heap.
	 */
	static int readers(long size, long imageBytes, long imageHeap, int files, int cores, long maxHeap) {
		int few = fewReaders(size, cores, maxHeap);
		if (size <= 0) return few;
		long most = Math.max(size, imageBytes), readers;
		if (most <= 1L << 20) readers = Math.min(64, Math.max(32, 2 * cores));
		else if (most <= 16L << 20) readers = Math.min(32, Math.max(8, cores));
		else return few;
		readers = Math.min(readers, files);
		long heap = Math.max(most, imageHeap);
		readers = Math.min(readers, MOST_AHEAD / 2 / heap);
		readers = Math.min(readers, maxHeap / 16 / heap);
		return (int) Math.max(few, readers);
	}

	/**
	 * How many files of this size to read at once whatever their images hold:
	 * up to 8, or half the cores, while the files read ahead (two per reader)
	 * stay within 4 GiB and an eighth of the heap. Measured on 20- to 48-core
	 * nodes, 8 at once opened folders of 2 to 128 MB files 1.5 to 4 times
	 * faster than one at a time, 4 at once 512 MB files 1.3 to 1.7 times
	 * faster; 2 GB files gained little and more than 2 at once could be slower.
	 */
	static int fewReaders(long size, int cores, long maxHeap) {
		if (size <= 0) return 1;
		long readers = Math.min(8, cores / 2);
		readers = Math.min(readers, MOST_AHEAD / 2 / size);
		readers = Math.min(readers, maxHeap / 16 / size);
		return (int) Math.max(1, readers);
	}

	/**
	 * The biggest file that a reader with its share of the cores opens, beside
	 * files of this typical size. Of dropped files none above 256 MB: with a
	 * thread for each, all with every core, the last of 8 files of 128 or 250 MB
	 * came 4 to 10 % later, but that of 3 or 8 files of 512 MB no later.
	 */
	private static long biggest(long size, boolean dropped) {
		return Math.max(dropped ? Math.min(4 * size, 256L << 20) : 4 * size, 64L << 20);
	}

	/** The median size of the first 16 files the plugin opens (a Zarr's from its metadata). */
	private static long typicalSize(String[] paths, boolean[] ours, long[] stored, boolean[] folder) {
		List<Long> sizes = new ArrayList<Long>();
		for (int i = 0; i < paths.length && sizes.size() < 16; i++) {
			if (!ours[i]) continue;
			sizes.add(folder[i] ? zarrBytes(new File(paths[i])) : stored[i]);
		}
		if (sizes.isEmpty()) return 0;
		Long[] s = sizes.toArray(new Long[0]);
		Arrays.sort(s);
		return s[s.length / 2];
	}

	/** What the pixels of the Zarr array in the folder f take, or 0 if its metadata does not tell. */
	private static long zarrBytes(File f) {
		try {
			ZarrMetadata m = ZarrMetadata.read(f);
			return m != null ? m.bytes() : 0;
		}
		catch (IllegalArgumentException e) {
			return 0;
		}
	}

	private FolderPrefetch(String[] paths, boolean[] ours, long[] stored, TiffImage described, boolean list, boolean dropped, boolean rehearsal, long size,
		long imageHeap, int readers, int few, long maxHeap, int cores, boolean macDisk)
	{
		this.paths = paths;
		this.ours = ours;
		this.described = described;
		this.list = list;
		this.dropped = dropped;
		this.gone = new boolean[paths.length];
		this.isOpen = new boolean[paths.length];
		this.more = new long[paths.length];
		this.copies = dropped ? HeapFit.screens() : 0;
		for (long bytes : stored) storedLeft += bytes;
		this.everyCore = dropped ? ParallelReadNative.threadLimit() : 0;
		this.rehearsal = rehearsal;
		this.lines = new ArrayList<List<String>>(java.util.Collections.<List<String>>nCopies(paths.length, null));
		this.stored = stored;
		this.size = size;
		this.maxHeap = maxHeap;
		this.imageHeap = imageHeap;
		this.readers = readers;
		this.macDisk = macDisk;
		this.few = Math.min(few, readers);
		this.cores = cores;
		this.sure = 2 * this.few;
		this.budget = Math.min(MOST_AHEAD, maxHeap / 8);
		this.nearlyFull = maxHeap / 4 * 3;
		this.held = dropped ? HeapFit.heap() - HeapFit.room() : HeapFit.held();
		this.threadsEach = Math.max(1, cores / this.few);
		this.pending = new ArrayList<Reading>(java.util.Collections.<Reading>nCopies(paths.length, null));
		final AtomicInteger n = new AtomicInteger();
		this.pool = new ThreadPoolExecutor(this.few, this.few, 0, TimeUnit.SECONDS, new LinkedBlockingQueue<Runnable>(), r -> {
			if (noThreadsForTests) return null;
			Reader t = new Reader(r, "PFV folder reader " + n.incrementAndGet());
			t.setDaemon(true);
			synchronized (threads) {
				threads.add(t);
			}
			return t;
		}) {
			@Override
			protected void afterExecute(Runnable file, Throwable e) {
				// (outside the file's own run(), whose end can be skipped: see Reading)
				((Reader) Thread.currentThread()).now = null;
			}
		};
	}

	/** Whether the file at index i is opened here (a TIFF or Zarr). */
	public boolean handles(int i) {
		return ours[i];
	}

	/** For tests: whether the files have been asked for their images' sizes. */
	boolean looked() {
		return looked;
	}

	/** The name of the file at index i. */
	String name(int i) {
		return new File(paths[i]).getName();
	}

	/** Whether the dropped file at index i is opened here and has not been taken. */
	boolean isLeft(int i) {
		return ours[i] && !gone[i];
	}

	/**
	 * The file at index i, opened (waiting for it if need be); also hands the
	 * files after it to the readers, two per reader of the moment, and
	 * past the first few only while the images read ahead stay within the
	 * budget, each taken to need as much heap as the largest known (a compressed
	 * file does not tell), and the heap has room. Once it is nearly full,
	 * only the few readers go on: of a folder that does not fit, every file
	 * being read would have the whole heap collected, one after another.
	 * <p>
	 * An image is what it would be with the files opened one at a time: one
	 * that did not fit in memory beside those read ahead is opened again
	 * without them. Of a list, any file may be taken, also one not read ahead
	 * for its size, and nothing is read ahead once the heap is nearly full.
	 *
	 * @throws RuntimeException or Error what opening the file threw
	 */
	public ImagePlus take(int i) {
		if (dropped) gone[i] = true;
		else readAhead(i);
		ImagePlus imp;
		try {
			imp = taken(i);
		}
		catch (OutOfMemoryError e) {
			if (dropped) full(i);
			throw e;
		}
		taken++;
		if (imp != null) {
			long heap = HeapFit.heldBy(imp);
			imageHeap = Math.max(imageHeap, heap);
			held += heap;
			if (dropped) copies += HeapFit.screen(imp);
			if (dropped && heap > 0 && stored[i] > 0) {
				takenStored += stored[i];
				takenHeap += heap + HeapFit.screen(imp);
			}
		}
		if (dropped) {
			storedLeft -= stored[i];
			if (takenStored > 0) keepRoom((double) takenHeap / takenStored);
		}
		return imp;
	}

	/**
	 * Of dropped files, looks whether the images left all fit in memory if
	 * they take ratio times their files. Where they may not, the files are
	 * asked for their images' sizes (once), and if those do not fit, enough
	 * heap is kept for each file not opened yet to open as a virtual stack at
	 * least. The first images, which stay open, would else fill the heap and
	 * leave the others not even a plane each. So as many open in memory as
	 * leave that room, and the others as virtual stacks. Room is kept too for
	 * ImageJ's copies of the shown planes, which many small images have many
	 * of, and the more the more channels are shown together. Images of a single plane take as much as virtual stacks: where there
	 * are no others, nothing is kept.
	 */
	private void keepRoom(double ratio) {
		if (looked || ratio * storedLeft <= HeapFit.heap() - held - copies) return;
		looked = true;
		final long[] planes = new long[paths.length], bytes = new long[paths.length], screen = new long[paths.length], beyond = new long[paths.length];
		lookUp(paths.length, i -> {
			if (gone[i]) return;
			long[] image = imageSize(i, true);
			planes[i] = image[0];
			bytes[i] = image[1];
			screen[i] = image[2];
			beyond[i] = image[3];
		});
		// (held, not what is held by now: files opened by themselves, being read
		// or read ahead are among those left)
		long room = HeapFit.heap() - held, screens = copies, images = 0, beside = 0;
		boolean stacks = false;
		for (int i = 0; i < paths.length; i++) {
			if (planes[i] <= 0) continue;
			stacks |= planes[i] > 1;
			images += HeapFit.needed(planes[i], bytes[i]);
			screens += screen[i];
			beside = Math.max(beside, HeapFit.headroom(planes[i], bytes[i]));
		}
		if (!stacks || images + screens + beside <= room + HeapFit.mayGrow()) return;
		// Blocks as long as leave a quarter of the room to images in memory
		// (beside what HeapFit does not count: those copies, for which a plane
		// each is kept, as ImageJ's windows take some heap too)
		long uncounted = HeapFit.young() + copies, most = 0;
		for (int i = 0; i < paths.length; i++) {
			uncounted += HeapFit.needed(Math.min(1, planes[i]), bytes[i]);
			most = Math.max(most, beyond[i]);
			// (a file read by itself says nothing here once it is opened)
			if (!ours[i]) uncounted += beyond[i];
		}
		// Channels shown together take more than that plane. Of images in memory
		// that is kept as each is opened (virtual stacks show one channel); of
		// those just being opened, one for each thread, nobody knows yet
		uncounted += most * Math.min(paths.length, readers + 1);
		room -= beside + uncounted;
		long[] each = new long[paths.length];
		int n = HeapFit.VIEW_PLANES;
		for (;; n /= 2) {
			long all = 0;
			for (int i = 0; i < paths.length; i++) all += each[i] = HeapFit.needed(Math.min(n, planes[i]), bytes[i]);
			if (n == 1 || all <= room / 4 * 3) break;
		}
		synchronized (isOpen) {
			viewPlanes = n;
			views = each;
			kept = HeapFit.keep();
			keeps = uncounted;
			for (int i = 0; i < paths.length; i++) {
				if (ours[i] && !isOpen[i]) keeps += each[i];
				else if (!gone[i]) keeps += more[i]; // (else among copies)
			}
			kept.hold(keeps);
		}
	}

	/**
	 * Notes that a dropped file is opened (or not any more), and holds what it
	 * takes of the heap itself, but for what ImageJ's copies for the screen
	 * will take beyond the plane kept for each file.
	 */
	private void opened(int i, boolean now, long beyond) {
		synchronized (isOpen) {
			// (one that failed in its reader may be opened again)
			long change = beyond - more[i];
			more[i] = beyond;
			if (views != null && isOpen[i] != now) change += now ? -views[i] : views[i];
			isOpen[i] = now;
			if (views == null || change == 0) return;
			keeps += change;
			kept.hold(keeps);
		}
	}

	/** Whether the dropped files' images do not all fit: some open as virtual stacks whatever the readers hold. */
	private boolean tight() {
		synchronized (isOpen) {
			return views != null;
		}
	}

	/**
	 * Notes that there was no memory for the file at index i at all, with
	 * nothing read ahead (unless other images were being opened).
	 */
	private void full(int i) {
		roomy = false;
		synchronized (isOpen) {
			if (HeapFit.claimed() != (kept == null ? 0 : keeps)) return;
		}
		long plane = imageSize(i, false)[1];
		if (plane <= 0) return; // (it cannot be told: every file would count as too big)
		fullHeld = HeapFit.held();
		fullPlane = plane;
	}

	/**
	 * Whether there is no memory for the file at index i, as there was none
	 * for one with planes as big and no image was closed since. Each try has
	 * the full heap collected several times, and Fiji stands still meanwhile.
	 */
	private boolean isFull(int i) {
		return fullPlane < Long.MAX_VALUE && HeapFit.held() >= fullHeld && imageSize(i, false)[1] >= fullPlane;
	}

	/**
	 * Of files dropped together, the one to take now: the first in their order
	 * that is left, or a later one that is done while that one is still being
	 * read. Hands files to the readers as {@link #take} does for others, and
	 * waits until there is a file to take. -1: none is left.
	 */
	int next() {
		while (first < paths.length && (gone[first] || !ours[first])) {
			first++;
			since = 0;
		}
		if (first == paths.length) return -1;
		readAhead(first);
		Reading f = pending.get(first);
		if (since == 0) since = System.nanoTime();
		synchronized (arrival) {
			while (f != null && !f.isDone() && !f.lost()) {
				long left = patience - (System.nanoTime() - since) / 1_000_000;
				if (left <= 0) {
					for (int j = first + 1; j < submitted; j++) {
						Reading later = pending.get(j);
						if (later != null && later.isDone()) return j;
					}
				}
				try {
					arrival.wait(left > 0 ? Math.min(left, lookEvery) : lookEvery);
				}
				catch (InterruptedException e) {
					Thread.currentThread().interrupt();
					return first;
				}
			}
		}
		return first; // (one that is not read ahead is opened as it is taken)
	}

	/** The file at index i, its Log lines shown now, in the files' order. */
	private ImagePlus taken(int i) {
		Reading f = pending.set(i, null);
		ImagePlus imp = null;
		boolean shortOfMemory = false;
		Throwable failure = null;
		try {
			imp = f != null ? opened(i, f) : keepingLines(i);
			shortOfMemory = isVirtual(imp) && !tight();
		}
		catch (OutOfMemoryError e) {
			shortOfMemory = true;
			failure = e;
		}
		catch (RuntimeException | Error e) {
			failure = e;
		}
		// What the readers have read or are reading took part of the memory. A
		// file that failed for want of it in a reader is opened again also if
		// that is nothing any more: it may have been when the file failed
		if (shortOfMemory && (dropAhead(i) || failure != null && f != null)) {
			imp = null;
			f = null;
			failure = null;
			alone = i + 1 + sure;
			lines.set(i, null);
			// (HeapFit counts what was dropped until it is collected, and keeps the heap for the image)
			HeapFit.collect();
			imp = open(i);
		}
		else {
			List<String> said = lines.set(i, null);
			if (said != null) for (String line : said) log(line);
			if (failure instanceof Error) throw (Error) failure;
			if (failure != null) throw (RuntimeException) failure;
		}
		roomy = !isVirtual(imp) || tight();
		return imp;
	}

	/** Whether the image opened as a virtual stack for want of memory. */
	private static boolean isVirtual(ImagePlus imp) {
		return imp != null && imp.getStack().isVirtual() && !Boolean.getBoolean("pfv.forceVirtual");
	}

	/**
	 * Drops the files read ahead of the one at index i, once those being read
	 * are done, to be read again later; false if none held memory beside it.
	 * (Of dropped files, some before it may still be read.)
	 */
	private boolean dropAhead(int i) {
		boolean any = false;
		for (int j = dropped ? first : i + 1; j < submitted; j++) {
			Reading f = pending.set(j, null);
			if (f == null) continue;
			any = true;
			if (!pool.remove(f)) arrives(f);
			if (dropped) opened(j, false, 0);
			lines.set(j, null);
		}
		submitted = Math.min(submitted, i + 1);
		return any;
	}

	/** Hands the readers the files from i on, as many as may be read ahead. */
	private void readAhead(int i) {
		if (!roomy || i < alone || list && !dropped && taken < ALONE && size <= SMALL) {
			submitted = Math.max(submitted, i + 1);
			return;
		}
		if (held > nearlyFull) resize(few);
		else if (taken >= sure) resize(manyReaders());
		int window = 2 * pool.getMaximumPoolSize();
		long ahead = 0;
		int waiting = 0;
		for (int j = i; j < submitted; j++) {
			if (pending.get(j) == null) continue;
			ahead += Math.max(stored[j], imageHeap);
			waiting++;
		}
		// (one dropped file that takes long does not hold up those after it)
		for (; submitted < paths.length && (dropped ? waiting <= window : submitted <= i + window); submitted++) {
			final int j = submitted;
			if (!ours[j] || gone[j]) continue;
			ahead += Math.max(stored[j], imageHeap);
			if (list && j > i && (ahead > budget || held + ahead > nearlyFull)) return;
			if (j > i + sure && (imageHeap == 0 || ahead > budget || held + ahead > nearlyFull)) return;
			Reading f = new Reading(j);
			pending.set(j, f);
			pool.execute(f);
			waiting++;
		}
	}

	/**
	 * From now on n files are read at once, each with its share of the cores.
	 * A folder begins with the few readers and gets the rest once they have
	 * read two files each: in a Java just started, ImageJ's search for each
	 * plane's display range is not compiled yet, and with every reader in it
	 * at once the first folder opened, of 25 small files, took up to twice
	 * as long.
	 */
	private void resize(int n) {
		int now = pool.getMaximumPoolSize();
		if (n == now) return;
		// (the pool takes no core size above its maximum; readers too many
		// end with the file they read)
		if (n > now) pool.setMaximumPoolSize(n);
		pool.setCorePoolSize(n);
		if (n < now) pool.setMaximumPoolSize(n);
		threadsEach = Math.max(1, cores / n);
	}

	/**
	 * The files read at once after the first ones. No file of a list was
	 * described, so there the images taken so far tell whether they are small.
	 */
	private int manyReaders() {
		return list ? Math.min(readers, Math.max(few, readers(size, imageHeap, imageHeap, paths.length, cores, maxHeap, macDisk))) : readers;
	}

	/** How many files are read at once now. */
	int readersNow() {
		return pool.getMaximumPoolSize();
	}

	/** A reader thread, and the file it is reading. */
	private static final class Reader extends Thread {
		/** The thread that made it, and starts it at once. */
		final Thread maker = Thread.currentThread();
		volatile Reading now;

		Reader(Runnable work, String name) {
			super(work, name);
		}

		/** Whether it reads files, or is about to be started by another thread. */
		boolean reads() {
			return getState() == State.NEW ? maker != Thread.currentThread() && maker.isAlive() : isAlive();
		}
	}

	/**
	 * A file handed to the readers. When the heap is full, Java can drop a
	 * method's frames without running its catch and finally blocks ("failed
	 * reallocation of scalar replaced objects"): a reader that loses its file's
	 * run() that way never says that it is done, and the opener would wait for
	 * ever. So each file knows its reader, and each reader its file.
	 */
	private final class Reading extends FutureTask<ImagePlus> {
		private final int index;
		private volatile Reader reader;

		Reading(int i) {
			super(() -> read(i));
			index = i;
		}

		@Override
		public void run() {
			Reader me = (Reader) Thread.currentThread();
			me.now = this;
			reader = me;
			IntPredicate loses = losesForTests;
			if (loses == null || !loses.test(index)) super.run();
		}

		@Override
		protected void done() {
			synchronized (arrival) {
				arrival.notifyAll();
			}
		}

		/**
		 * Whether the file can no longer be done: its reader has ended or left
		 * it, or none is left to start it. However long a file takes, it is not
		 * lost while its reader is at it. The order matters: a reader notes the
		 * file before itself, and leaves it once it is done, so a file that its
		 * reader has left and that is not done after that never will be.
		 */
		boolean lost() {
			Reader r = reader;
			if (r == null) {
				if (anyReads()) return false;
				r = reader; // (the last one may have started it before it ended)
			}
			return (r == null || r.now != this || !r.isAlive()) && !isDone();
		}
	}

	/** Whether a reader thread is left. */
	private boolean anyReads() {
		for (int seen = 0; ; seen++) {
			Reader r;
			synchronized (threads) {
				// (one that ends has its successor made first, which is then in the list)
				if (seen == threads.size()) return false;
				r = threads.get(seen);
			}
			if (r.reads()) return true;
		}
	}

	/** Waits until the file has been read, or has failed; false if its reader was lost. */
	private boolean arrives(Reading f) {
		while (true) {
			try {
				f.get(lookEvery, TimeUnit.MILLISECONDS);
				return true;
			}
			catch (ExecutionException e) {
				return true;
			}
			catch (TimeoutException e) {
				// (cancelled, so that it is not begun after all)
				if (f.lost() && f.cancel(false)) {
					lost++;
					return false;
				}
			}
			catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				return true;
			}
		}
	}

	/** What the reader of the file at index i opened; a file whose reader was lost is opened here. */
	private ImagePlus opened(int i, Reading f) {
		if (!arrives(f)) return keepingLines(i);
		try {
			return f.get();
		}
		catch (ExecutionException e) {
			Throwable cause = e.getCause();
			if (cause instanceof RuntimeException) throw (RuntimeException) cause;
			if (cause instanceof Error) throw (Error) cause;
			throw new RuntimeException(cause);
		}
		catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new RuntimeException("Interrupted while opening " + new File(paths[i]).getName(), e);
		}
	}

	/**
	 * Opens the file in a reader, quietly and with the reader's share of the
	 * cores. This is set up for each file rather than once per thread, so that
	 * whatever fails here fails the file, and the opener throws it when it
	 * takes the file (a reader thread that ended before its first file would
	 * leave the opener waiting for it).
	 */
	private ImagePlus read(int i) {
		ProgressEstimator.quietInThisThread();
		IntConsumer test = readsForTests;
		if (test != null) test.accept(i);
		ParallelReadNative.limitThreads(threadsEach);
		ImagePlus imp = keepingLines(i);
		// The opener asks each image for its stack, which finds the display
		// range of its current plane (a pass over it); asked here, the reader
		// makes that pass and the opener's one thread finds it done. The same
		// call on the same image, so the folder's display range is unchanged
		if (imp != null) imp.getStack();
		// A dropped image's window is made next. Drawing a big plane for it takes
		// longer than making it, so the reader does that too
		if (dropped && imp instanceof CompositeImage && isAdjusterOpen()) {
			synchronized (ADJUSTER) {
				draw(imp);
			}
		}
		else if (dropped) draw(imp);
		return imp;
	}

	private static void draw(ImagePlus imp) {
		if (imp instanceof DrawnComposite) ((DrawnComposite) imp).drawAhead();
		else if (imp.getWidth() * (long) imp.getHeight() >= DRAWN) imp.getImage();
	}

	/**
	 * Taken by a reader that draws a composite while ImageJ's window for
	 * brightness and contrast is open. The first drawing updates that window,
	 * which takes the selection off the current image for a moment: of two at
	 * once, the second found none and left the image without. Only readers
	 * take it, before all else, and nothing but the drop's opener waits for them.
	 */
	private static final Object ADJUSTER = new Object();

	private static boolean isAdjusterOpen() {
		for (Window w : WindowManager.getAllNonImageWindows()) if (w instanceof ContrastAdjuster) return true;
		return false;
	}

	/** Exactly how the folder opener opens a TIFF or Zarr. */
	private ImagePlus open(int i) {
		if (rehearsal) {
			WarmUp.read(paths[i]);
			return null;
		}
		if (!dropped) {
			if (!PRT.isTiff(paths[i])) return new PRZ(paths[i], false).getImp();
			FolderPlanes folder = known;
			TiffImage tiff = folder != null ? folder.tiff(i, paths[i]) : null;
			return (tiff != null ? PRT.open(paths[i], tiff) : PRT.openDescribed(paths[i], described)).getImp();
		}
		HeapFit.BLOCK_PLANES.set(viewPlanes);
		DROPPED.set(true);
		ImagePlus imp = null;
		try {
			if (isFull(i)) throw new HeapFit.DoesNotFit("The heap is full: no plane of the image fits");
			if (!PRT.isTiff(paths[i])) return imp = new PRZ(paths[i], false).getImp();
			// A compressed file's size does not tell how big its image is: a reader
			// opens one much bigger than those before it with every core, as if it
			// had been dropped alone
			return imp = PRT.open(paths[i], tiff -> {
				if (Thread.currentThread() instanceof Reader && tiff.planeBytes() > Math.max(biggest(size, dropped), imageHeap)) ParallelReadNative.limitThreads(everyCore);
			}).getImp();
		}
		finally {
			HeapFit.BLOCK_PLANES.remove();
			DROPPED.remove();
			opened(i, true, imp != null ? HeapFit.moreScreen(imp) : 0);
		}
	}

	/** Set while the thread opens a file dropped with others. */
	private static final ThreadLocal<Boolean> DROPPED = new ThreadLocal<Boolean>();

	static boolean opensDropped() {
		return DROPPED.get() != null;
	}

	/** The Log's lines of a file being opened on this thread, or null when they go to the Log at once. */
	private static final ThreadLocal<List<String>> LINES = new ThreadLocal<List<String>>();

	/** {@link #open}, its lines for the Log kept until the file is taken. */
	private ImagePlus keepingLines(int i) {
		List<String> said = new ArrayList<String>();
		LINES.set(said);
		try {
			return open(i);
		}
		finally {
			LINES.remove();
			lines.set(i, said);
		}
	}

	/**
	 * ImageJ numbers its images (ImagePlus.getID) by a count it changes without
	 * a lock: of images made by several threads at once, two could get the same
	 * number, and ImageJ then took one window for the other. So the readers
	 * and the folder opener make theirs in turn.
	 */
	private static final Object NUMBERS = new Object();

	/** new ImagePlus(title, stack), numbered in turn. */
	public static ImagePlus newImage(String title, ImageStack stack) {
		ImagePlus imp;
		synchronized (NUMBERS) {
			imp = new ImagePlus();
		}
		// (a virtual stack reads its first plane here)
		imp.setStack(title, stack);
		return imp;
	}

	/** The image that make makes of one it was given, a composite say, numbered in turn. */
	public static ImagePlus newImage(Supplier<ImagePlus> make) {
		synchronized (NUMBERS) {
			return make.get();
		}
	}

	/** Shows a line about the file the calling thread opens in ImageJ's Log: those of files read ahead in the files' order. */
	static void log(String line) {
		List<String> said = LINES.get(), virtual = VIRTUAL.get();
		if (said != null) said.add(line);
		else if (virtual != null && line.contains(HeapFit.VIRTUAL)) virtual.add(line);
		else IJ.log(line);
	}

	/** Says the lines of logUnlocked, in their order; ends when there are none for a second. */
	private static final ThreadPoolExecutor LOG = new ThreadPoolExecutor(1, 1, 1, TimeUnit.SECONDS, new LinkedBlockingQueue<Runnable>(), r -> {
		Thread t = new Thread(r, "PFV log");
		t.setDaemon(true);
		return t;
	});
	static {
		LOG.allowCoreThreadTimeOut(true);
	}

	/**
	 * log, for a thread that has an image's lock: on another, which has none. To
	 * make its Log window ImageJ waits for its list of windows, and a script's
	 * WindowManager.closeAllWindows() has that while it waits for the image's
	 * lock. And for each line it waits for its own lock, which another thread's
	 * IJ.log("\\Close") has while it waits for the event thread, where a step of
	 * the wheel comes to a file that is gone (see FailedStep). So the line is
	 * waited for, but not for good.
	 */
	static void logUnlocked(String line) {
		if (LINES.get() != null || VIRTUAL.get() != null || IJ.getInstance() == null || GraphicsEnvironment.isHeadless()) {
			log(line);
			return;
		}
		try {
			LOG.submit(() -> IJ.log(line)).get(1, TimeUnit.SECONDS);
		}
		catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
		catch (ExecutionException | TimeoutException e) {
			// (without it the plane is there all the same)
		}
	}

	/** The lines kept of files that the calling thread opened as virtual stacks, or null. */
	private static final ThreadLocal<List<String>> VIRTUAL = new ThreadLocal<List<String>>();

	/** Keeps the lines that files opened as virtual stacks until endVirtual: if the folder becomes one itself, its line tells it. */
	public static void keepVirtual() {
		VIRTUAL.set(new ArrayList<String>());
	}

	/** Says the lines kept, if say, and keeps no more. */
	public static void endVirtual(boolean say) {
		List<String> kept = VIRTUAL.get();
		VIRTUAL.remove();
		if (kept != null && say)
			for (String line : kept) IJ.log(line);
	}

	/** Stops reading ahead: files being read are finished and dropped. */
	@Override
	public void close() {
		pool.shutdownNow();
		synchronized (isOpen) {
			if (kept != null) kept.release();
		}
		for (int i = 0; i < pending.size(); i++) {
			Reading f = pending.get(i);
			if (f != null) f.cancel(false);
			pending.set(i, null);
		}
	}
}
