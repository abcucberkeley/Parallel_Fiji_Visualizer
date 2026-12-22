package edu.abc.berkeley;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntConsumer;

import ij.ImagePlus;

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

	private final String directory;
	private final String[] files;
	private final boolean[] ours;
	/** The bytes of the TIFFs opened here (0: a Zarr folder). */
	private final long[] stored;
	private final ThreadPoolExecutor pool;
	private final List<Future<ImagePlus>> pending;
	/** Files read ahead whatever they hold: two for each of the few readers. */
	private final int sure;
	private final int cores;
	/** What the images read ahead may hold together, for the files past the sure ones. */
	private final long budget;
	/** Past this much heap in images, only the sure files are read ahead (3/4 of it). */
	private final long nearlyFull;
	/** The heap of the images ImageJ has open and of those taken. */
	private long held;
	/** The most heap an image of this folder takes, as far as known (0: none known yet). */
	private long imageHeap;
	/** Files read at once, and how many of them at first and once the heap is nearly full. */
	final int readers, few;
	/** The cores of each reader. */
	private volatile int threadsEach;
	/** The files up to this one have been handed to the readers. */
	int submitted = 0;
	/** The files taken. */
	private int taken = 0;

	/**
	 * The entries of a folder that are not subfolders, in their order; Zarr
	 * images are folders, told apart by their metadata.
	 */
	public static String[] withoutSubfolders(String directory, String[] names) {
		final boolean[] keep = new boolean[names.length];
		lookUp(names.length, i -> {
			File f = new File(directory, names[i]);
			keep[i] = !f.isDirectory() || ZarrMetadata.isImage(f);
		});
		List<String> kept = new ArrayList<String>(names.length);
		for (int i = 0; i < names.length; i++)
			if (keep[i]) kept.add(names[i]);
		return kept.size() < names.length ? kept.toArray(new String[0]) : names;
	}

	/**
	 * Asks for each of n entries, up to {@link #LOOKUPS} at a time on threads
	 * of its own and this one, and returns when all are done. What the first
	 * entry (in order) that fails throws is thrown, as one after another would.
	 */
	static void lookUp(int n, IntConsumer entry) {
		final AtomicInteger next = new AtomicInteger();
		final Object lock = new Object();
		final int[] failedAt = { n };
		final Throwable[] failure = { null };
		Runnable work = () -> {
			for (int i; (i = next.getAndIncrement()) < n;) {
				try {
					entry.accept(i);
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
		// Few entries are not worth a thread each
		for (int k = 1; k < Math.min(LOOKUPS, n / 8); k++) {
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
		if (failure[0] instanceof Error) throw (Error) failure[0];
		if (failure[0] != null) throw (RuntimeException) failure[0];
	}

	/**
	 * Reads ahead for the folder's files (in the order the opener takes them),
	 * or returns null when one at a time is as fast: for big files, or fewer
	 * than two the plugin opens itself. described is a TIFF of the folder the
	 * opener has described (it tells what an image holds), or null.
	 */
	public static FolderPrefetch start(String directory, String[] files, TiffImage described) {
		return start(directory, files, described, Runtime.getRuntime().availableProcessors(), Runtime.getRuntime().maxMemory());
	}

	static FolderPrefetch start(String directory, String[] files, TiffImage described, int cores, long maxHeap) {
		final boolean[] ours = new boolean[files.length];
		final long[] stored = new long[files.length];
		lookUp(files.length, i -> {
			File f = new File(directory + File.separator + files[i]);
			ours[i] = !"RoiSet.zip".equals(files[i]) && (PRT.isTiff(files[i]) || ZarrMetadata.isZarr(f));
			if (ours[i] && !f.isDirectory()) stored[i] = f.length();
		});
		int count = 0;
		for (boolean o : ours)
			if (o) count++;
		if (count < 2) return null;
		long size = typicalSize(directory, files, ours);
		// A TIFF much bigger than the folder's typical file is read by the
		// opener itself, with every core, rather than by a reader given a few
		long biggest = Math.max(4 * size, 64L << 20);
		for (int i = 0; i < files.length; i++) {
			if (ours[i] && stored[i] > biggest) {
				ours[i] = false;
				count--;
			}
		}
		if (count < 2) return null;
		// (a file that is filtered out, or read by the opener, tells nothing)
		int at = described != null ? Arrays.asList(files).indexOf(described.title) : -1;
		boolean tells = at >= 0 && ours[at];
		long imageBytes = tells ? described.planeBytes() : 0;
		long imageHeap = tells ? HeapFit.needed(described.planes(), described.bytesPerPlane()) : 0;
		int few = fewReaders(size, cores, maxHeap), readers = readers(size, imageBytes, imageHeap, count, cores, maxHeap);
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
		return new FolderPrefetch(directory, files, ours, stored, imageHeap, readers, few, maxHeap, cores);
	}

	/**
	 * How many files to read at once, from their typical size, what an image
	 * holds and the heap it takes (0: not known) and their count. Small files wait for round trips
	 * to the storage more than for cores: up to 1 MB twice as many as cores,
	 * and 32 to 64; up to 16 MB one per core, and 8 to 32 (on 24 cores and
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

	/** The median size of the first 16 files the plugin opens (a Zarr's from its metadata). */
	static long typicalSize(String directory, String[] files, boolean[] ours) {
		List<Long> sizes = new ArrayList<Long>();
		for (int i = 0; i < files.length && sizes.size() < 16; i++) {
			if (!ours[i]) continue;
			File f = new File(directory, files[i]);
			if (f.isDirectory()) {
				try {
					ZarrMetadata m = ZarrMetadata.read(f);
					sizes.add(m != null ? m.bytes() : 0L);
				}
				catch (IllegalArgumentException e) {
					sizes.add(0L);
				}
			}
			else sizes.add(f.length());
		}
		if (sizes.isEmpty()) return 0;
		Long[] s = sizes.toArray(new Long[0]);
		Arrays.sort(s);
		return s[s.length / 2];
	}

	private FolderPrefetch(String directory, String[] files, boolean[] ours, long[] stored, long imageHeap, int readers, int few,
		long maxHeap, int cores)
	{
		this.directory = directory;
		this.files = files;
		this.ours = ours;
		this.stored = stored;
		this.imageHeap = imageHeap;
		this.readers = readers;
		this.few = Math.min(few, readers);
		this.cores = cores;
		this.sure = 2 * this.few;
		this.budget = Math.min(MOST_AHEAD, maxHeap / 8);
		this.nearlyFull = maxHeap / 4 * 3;
		this.held = HeapFit.held();
		this.threadsEach = Math.max(1, cores / this.few);
		this.pending = new ArrayList<Future<ImagePlus>>(java.util.Collections.<Future<ImagePlus>>nCopies(files.length, null));
		final AtomicInteger n = new AtomicInteger();
		this.pool = new ThreadPoolExecutor(this.few, this.few, 0, TimeUnit.SECONDS, new LinkedBlockingQueue<Runnable>(), r -> {
			Thread t = new Thread(r, "PFV folder reader " + n.incrementAndGet());
			t.setDaemon(true);
			return t;
		});
	}

	/** Whether the file at index i is opened here (a TIFF or Zarr). */
	public boolean handles(int i) {
		return ours[i];
	}

	/**
	 * The file at index i, opened (waiting for it if need be); also hands the
	 * files after it to the readers, two per reader of the moment, and
	 * past the first few only while the images read ahead stay within the
	 * budget, each taken to need as much heap as the largest known (a compressed
	 * file does not tell), and the heap has room. Once it is nearly full,
	 * only the few readers go on: of a folder that does not fit, every file
	 * being read would have the whole heap collected, one after another.
	 *
	 * @throws RuntimeException or Error what opening the file threw
	 */
	public ImagePlus take(int i) {
		readAhead(i);
		Future<ImagePlus> f = pending.set(i, null);
		ImagePlus imp = f == null ? open(i) : opened(i, f);
		taken++;
		if (imp != null) {
			long heap = HeapFit.heldBy(imp);
			imageHeap = Math.max(imageHeap, heap);
			held += heap;
		}
		return imp;
	}

	/** Hands the readers the files from i on, as many as may be read ahead. */
	private void readAhead(int i) {
		if (held > nearlyFull) resize(few);
		else if (taken >= sure) resize(readers);
		int window = 2 * pool.getMaximumPoolSize();
		long ahead = 0;
		for (int j = i; j < submitted; j++)
			if (pending.get(j) != null) ahead += Math.max(stored[j], imageHeap);
		for (; submitted < files.length && submitted <= i + window; submitted++) {
			final int j = submitted;
			if (!ours[j]) continue;
			ahead += Math.max(stored[j], imageHeap);
			if (j > i + sure && (imageHeap == 0 || ahead > budget || held + ahead > nearlyFull)) return;
			pending.set(j, pool.submit(() -> read(j)));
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

	/** How many files are read at once now. */
	int readersNow() {
		return pool.getMaximumPoolSize();
	}

	/** What the reader of the file at index i opened. */
	private ImagePlus opened(int i, Future<ImagePlus> f) {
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
			throw new RuntimeException("Interrupted while opening " + files[i], e);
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
		ParallelReadNative.limitThreads(threadsEach);
		ImagePlus imp = open(i);
		// The opener asks each image for its stack, which finds the display
		// range of its current plane (a pass over it); asked here, the reader
		// makes that pass and the opener's one thread finds it done. The same
		// call on the same image, so the folder's display range is unchanged
		if (imp != null) imp.getStack();
		return imp;
	}

	/** Exactly how the folder opener opens a TIFF or Zarr. */
	private ImagePlus open(int i) {
		String path = directory + File.separator + files[i];
		if (PRT.isTiff(path)) return new PRT(path, false).getImp();
		return new PRZ(path, false).getImp();
	}

	/** Stops reading ahead: files being read are finished and dropped. */
	@Override
	public void close() {
		pool.shutdownNow();
		for (int i = 0; i < pending.size(); i++) {
			Future<ImagePlus> f = pending.get(i);
			if (f != null) f.cancel(false);
			pending.set(i, null);
		}
	}
}
