package edu.abc.berkeley;

import java.io.File;
import java.util.Arrays;
import java.util.function.IntConsumer;

import ij.ImagePlus;
import ij.io.FileInfo;

/**
 * The TIFFs of a folder as the planes of one image, file after file, which a
 * virtual stack (ParallelVirtualStack) reads as they are shown: every plane of
 * every file, BigTIFFs included, through the plugin's reader. (ImageJ's own
 * virtual stacks read one plane at a time with ImageJ's reader, which knows no
 * BigTIFFs.) Only for files that are all TIFFs of one size and type: any other
 * folder opens without this.
 * <p>
 * Each file is described once, when the folder is opened. After that it is
 * open only while planes of it are read, however many files there are.
 */
public final class FolderPlanes {

	/** A file of the folder: an image whose planes are read a run at a time. */
	interface Source {
		int width();
		int height();
		/** The bits per pixel ImageJ shows. */
		int bits();
		long planes();
		long bytesPerPlane();

		/** Planes [first, last) as pixel arrays, those of the file as it is now. */
		Object[] read(int first, int last);

		/** The file as an image of its own, a virtual stack. */
		ImagePlus virtual();

		/** A line for the Log if it holds less than it claims, or null. */
		String isShort();
	}

	private static final class Tiff implements Source {
		private final TiffImage tiff;

		Tiff(TiffImage tiff) {
			this.tiff = tiff;
		}

		@Override
		public int width() {
			return tiff.width;
		}

		@Override
		public int height() {
			return tiff.height;
		}

		@Override
		public int bits() {
			return tiff.displayBits();
		}

		@Override
		public long planes() {
			return tiff.planes();
		}

		@Override
		public long bytesPerPlane() {
			return tiff.bytesPerPlane();
		}

		@Override
		public Object[] read(int first, int last) {
			return tiff.readBlock(first, last, null);
		}

		@Override
		public ImagePlus virtual() {
			return PRT.virtual(tiff);
		}

		@Override
		public String isShort() {
			return tiff.slices < tiff.claimedSlices ? PRT.endsEarly(tiff.title, tiff.slices, tiff.claimedSlices) : null;
		}
	}

	/** Files described at once: each waits for round trips on network storage. */
	private static final int DESCRIBED_AT_ONCE = 32;
	/** Files read at once, also on fewer cores: they wait for the storage most of the time. */
	private static final int READ_AT_ONCE = Math.max(8, Runtime.getRuntime().availableProcessors());

	/** The folder's name, for messages. */
	public final String title;
	/** With a separator at its end, as ImageJ writes it. */
	public final String directory;
	public final int width, height, bits, planes;
	/** ImageJ's dimensions: the files' planes one after another along z, unless their names tell channels and time points. */
	public final int channels, depth, frames;
	/** Whether the files' names tell channels and time points, and the files hold as many planes as these take. */
	public final boolean isHyperstack;
	private final Source[] files;
	private final String[] names;
	/** Each file's label in the stack. */
	private final String[] labels;
	/** The folder's plane (0-based) each file begins at, and at the end the number of planes. */
	private final int[] from;
	private ImagePlus first;

	private FolderPlanes(String directory, Source[] files, String[] names, String[] labels, int[] from, SeriesLayout layout, ImagePlus first) {
		this.title = new File(directory).getName();
		this.directory = directory.endsWith(File.separator) || directory.endsWith("/") ? directory : directory + File.separator;
		this.files = files;
		this.names = names;
		this.labels = labels;
		this.from = from;
		this.first = first;
		width = files[0].width();
		height = files[0].height();
		bits = files[0].bits();
		planes = from[files.length];
		int each = from[1];
		boolean uniform = true;
		for (int i = 0; i < files.length; i++) uniform &= from[i + 1] - from[i] == each;
		// (as the opener tells it of a folder in memory)
		isHyperstack = layout != null && uniform && planes == (long) layout.channels * layout.filesPerCell * each * layout.frames;
		channels = isHyperstack ? layout.channels : 1;
		frames = isHyperstack ? layout.frames : 1;
		depth = planes / channels / frames;
	}

	/**
	 * The files of the folder, in this order, or null if they are not such as
	 * can be shown so: not all TIFFs of one size whose planes ImageJ shows with
	 * bits bits, one that cannot be opened as one, a DICOM series, which ImageJ
	 * sorts by its tags, or a first file with an overlay (ImageJ's virtual
	 * stack shows each file's). described is one of them that has been
	 * described already, or null.
	 */
	public static FolderPlanes of(String directory, String[] names, String[] labels, TiffImage described, SeriesLayout layout, int bits) {
		if (names.length == 0) return null;
		for (String name : names)
			if (!PRT.isTiff(name)) return null;
		Source[] files = new Source[names.length];
		int[] from = new int[names.length + 1];
		ImagePlus first;
		try {
			inTurns(names.length, DESCRIBED_AT_ONCE, 1, i -> {
				String path = directory + File.separator + names[i];
				files[i] = new Tiff(described != null && described.path.equals(path) ? described : TiffImage.describe(path));
			});
			long planes = 0;
			for (int i = 0; i < files.length; i++) {
				if (files[i].width() != files[0].width() || files[i].height() != files[0].height() || files[i].bits() != bits) return null;
				planes += files[i].planes();
				if (planes > Integer.MAX_VALUE - 8) return null;
				from[i + 1] = (int) planes;
			}
			first = files[0].virtual();
		}
		catch (RuntimeException e) {
			return null; // (opened as without this, which says what is wrong)
		}
		FileInfo info = first.getOriginalFileInfo();
		if (String.valueOf(first.getProperty("Info")).contains("7FE0,0010") || info != null && info.overlay != null) return null;
		for (Source f : files) {
			String line = f.isShort();
			if (line != null) FolderPrefetch.log(line);
		}
		return new FolderPlanes(directory, files, names, labels, from, layout, first);
	}

	/** Does entry for each of n, on up to atOnce threads (this one is one of them) whose native reads use threads threads each. */
	private static void inTurns(int n, int atOnce, int threads, IntConsumer entry) {
		int before = ParallelReadNative.threadLimit();
		try {
			FolderPrefetch.lookUp(n, atOnce, i -> {
				ParallelReadNative.limitThreads(threads);
				entry.accept(i);
			});
		}
		finally {
			ParallelReadNative.limitThreads(before);
		}
	}

	/**
	 * The first file as an image of its own (a virtual stack), which tells the
	 * folder's calibration, display range, colors and Info. Given once: it has
	 * planes in memory.
	 */
	public ImagePlus takeFirst() {
		ImagePlus imp = first;
		first = null;
		return imp;
	}

	// --- The planes ---

	/** The folder's plane, file after file, that ImageJ's plane i shows (in the order channel, z, time; both 0-based). */
	private int inOrder(int i) {
		int c = i % channels, z = i / channels % depth, t = i / channels / depth;
		return z + depth * (c + channels * t);
	}

	/** The file that holds a plane of the folder. */
	private int fileOf(int plane) {
		int f = Arrays.binarySearch(from, plane);
		return f >= 0 ? f : -f - 2; // (every file holds a plane: no two begin at the same)
	}

	/** The name of the file that ImageJ's plane i (0-based) is in. */
	public String fileName(int i) {
		return names[fileOf(inOrder(i))];
	}

	/** The label of ImageJ's plane i (0-based): the file's, and in a file of several planes the plane's number. */
	public String label(int i) {
		int plane = inOrder(i), f = fileOf(plane);
		return from[f + 1] - from[f] == 1 ? labels[f] : labels[f] + ":" + (plane - from[f] + 1);
	}

	/** The names of all the files. */
	public String[] fileNames() {
		return names.clone();
	}

	/** Planes of one file that follow each other, and the places they go to. */
	private static final class Run {
		final int file, first;
		int planes = 1;
		final int[] to;

		Run(int file, int first, int most, int to) {
			this.file = file;
			this.first = first;
			this.to = new int[most];
			this.to[0] = to;
		}
	}

	/**
	 * Planes [z0, z1) of channels [c0, c1) and time points [t0, t1), in
	 * ImageJ's order, as pixel arrays. The files they are in are read side by
	 * side. With show, the progress bar shows.
	 *
	 * @throws RuntimeException naming the file, if one cannot be read
	 * @throws OutOfMemoryError when the heap cannot hold them
	 */
	public Object[] read(int c0, int c1, int z0, int z1, int t0, int t1, boolean show) {
		final int n = (c1 - c0) * (z1 - z0) * (t1 - t0);
		final Object[] planes = new Object[n];
		final Run[] runs = new Run[n];
		int count = 0;
		// (by channel first: a channel's planes are the ones that follow each other in the files)
		for (int t = t0; t < t1; t++)
			for (int c = c0; c < c1; c++) {
				Run last = null;
				for (int z = z0; z < z1; z++) {
					int to = (c - c0) + (c1 - c0) * ((z - z0) + (z1 - z0) * (t - t0));
					int plane = inOrder(c + channels * (z + depth * t)), f = fileOf(plane);
					if (last != null && last.file == f) last.to[last.planes++] = to;
					else runs[count++] = last = new Run(f, plane - from[f], z1 - z, to);
				}
			}
		ProgressEstimator progress = show ? ProgressEstimator.begin("readFolder", n * files[0].bytesPerPlane(), n, "Reading " + title) : null;
		try {
			if (count == 1) read(runs[0], planes);
			else {
				int atOnce = Math.min(count, READ_AT_ONCE);
				inTurns(count, atOnce, Math.max(1, ParallelReadNative.threadLimit() / atOnce), i -> read(runs[i], planes));
			}
			if (progress != null) progress.finish();
		}
		finally {
			if (progress != null) progress.abort();
		}
		return planes;
	}

	private void read(Run run, Object[] planes) {
		String name = names[run.file];
		Object[] read;
		try {
			read = files[run.file].read(run.first, run.first + run.planes);
		}
		catch (RuntimeException e) {
			String m = String.valueOf(e.getMessage());
			throw m.contains(name) ? e : new RuntimeException(name + ": " + m, e);
		}
		for (int i = 0; i < read.length; i++) planes[run.to[i]] = read[i];
	}
}
