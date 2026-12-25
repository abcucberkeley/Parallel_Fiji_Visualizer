package edu.abc.berkeley;

import java.awt.image.ColorModel;
import java.awt.image.IndexColorModel;
import java.io.File;
import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.IntConsumer;
import java.util.function.Supplier;

import ij.IJ;
import ij.ImagePlus;
import ij.ImageStack;
import ij.LookUpTable;
import ij.VirtualStack;
import ij.io.FileInfo;
import ij.io.FileOpener;
import ij.io.Opener;
import ij.io.TiffDecoder;
import ij.plugin.ParallelFolderOpener;
import ij.process.ImageProcessor;

/**
 * The TIFFs and Zarrs of a folder as the planes of one image, file after file, which a
 * virtual stack (ParallelVirtualStack) reads as they are shown: every plane of
 * every file, BigTIFFs included, through the plugin's reader. (ImageJ's own
 * virtual stacks read one plane at a time with ImageJ's reader, which knows no
 * BigTIFFs.) Only for files that are all TIFFs or Zarrs of one size and type: any
 * other folder opens without this.
 * <p>
 * Each file is described once: when the folder is opened, or, in the place of
 * ImageJ's virtual stack (see {@link Tiff}), when it is first read. After that
 * it is open only while planes of it are read, however many files there are.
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

		/**
		 * Planes [first, last) as pixel arrays, those of the file as it is now.
		 * With asked, the plane is the one a user or a macro waits for, and this
		 * is the thread that does; without, null if only that thread may read it.
		 */
		Object[] read(int first, int last, boolean asked);

		/** The file as an image of its own, a virtual stack. */
		ImagePlus virtual();

		/** How many planes that follow each other are read as fast as one of them (see ZarrImage.planesPerChunk). */
		long planesPerChunk();

		/** What the planes are read from. */
		String path();

		/** A line for the Log if it holds less than it claims, or null. */
		String isShort();

		/** From now on changed() is to tell of a change. */
		void watch();

		/** What has changed of the file (for {@link TiffImage#logChanged}), or null. */
		String changed();
	}

	/**
	 * A TIFF. In ImageJ's virtual stack's place it is taken to be like the
	 * folder's first until it is first read, as that stack does, and is
	 * described only then: thousands of files on network storage take seconds
	 * to describe. One that is another is shown as that stack shows it.
	 */
	private static final class Tiff implements Source {
		private final String path;
		/** What tells the size, type and planes shown: its own description, or that of the folder's first file. */
		private final TiffImage like;
		/** The file's length when the folder was listed; -1 if it was described then. */
		private final long length;
		/** Its own description, or null until it is read, and of one that is another. */
		private volatile TiffImage own;
		/** Whether it is not like the first, but another image. */
		private volatile boolean another;
		/** Why it could not be described, or null. ImageJ may open it nevertheless. */
		private volatile RuntimeException failed;
		/** The label ImageJ's virtual stack gives the file's plane, once it has been read; null for the file's name. */
		private volatile String label;
		/** Whether its planes show what it states of itself (see {@link FolderPlanes#asImageJ}). */
		private volatile boolean isAsked;
		/** Whether that (range, colors and label) is known: once a plane has been read. */
		private volatile boolean isKnown;
		/** The display range that the file states, or null. */
		private volatile double[] range;
		/** The file's color table, once a plane has been read, and the first file's: the same one if their colors are. */
		private volatile ColorModel table, first;

		Tiff(TiffImage tiff) {
			this(tiff.path, tiff, -1);
			own = tiff;
		}

		Tiff(String path, TiffImage like, long length) {
			this.path = path;
			this.like = like;
			this.length = length;
		}

		/** Whether it is like the first; describes it, if that has not been done. */
		private synchronized boolean isLike() {
			if (own != null || another) return own != null;
			File f = new File(path);
			TiffImage tiff = null;
			RuntimeException why = null;
			try {
				tiff = TiffImage.describe(path);
			}
			catch (RuntimeException e) {
				why = e;
			}
			if (tiff != null && tiff.width == like.width && tiff.height == like.height && tiff.displayBits() == like.displayBits()) {
				own = tiff;
				String line = isShort();
				if (line != null) FolderPrefetch.logUnlocked(line);
				if (tiff.planes() > 1) FolderPrefetch.logUnlocked(tiff.title + ": only the first of its " + tiff.planes() + " planes is shown, as the folder's first file has one");
				return true;
			}
			if (!f.exists()) throw new IllegalStateException(TiffImage.gone(f.getName()), why);
			if (f.length() != length) throw hasChanged(f.getName());
			failed = why;
			another = why == null;
			return false;
		}

		/**
		 * The plane that ImageJ's virtual stack shows of another, on the thread
		 * that would have it from that stack: where ImageJ cannot open a file it
		 * ends the macro that runs, whoever's it is, or a dialog appears (its own,
		 * or Bio-Formats' in Fiji, as every command that ends sends errors back to
		 * dialogs). From a thread that reads ahead that would be for a file nobody
		 * asked for, and ImageJ would stand still for good if its event thread
		 * waited for that read.
		 */
		private Object[] asImageJ() {
			File f = new File(path);
			if (!f.exists()) throw new IllegalStateException(TiffImage.gone(f.getName()));
			RuntimeException why = failed;
			if (!imageJOpens(f)) throw why != null ? why : new IllegalStateException(f.getName() + " cannot be shown: it has another size or type than the folder's first file, and ImageJ, which would fit it to that, cannot open it");
			try {
				if (why != null) {
					// (ImageJ's stack shows what it cannot open as an empty plane, whoever asks)
					Opener opener = new Opener();
					opener.setSilentMode(true);
					IJ.redirectErrorMessages(true);
					ImagePlus imp = opener.openTempImage(f.getParent() + File.separator, f.getName());
					if (imp == null) throw why;
					another = true;
					failed = null;
				}
				VirtualStack stack = new VirtualStack(like.width, like.height, null, f.getParent());
				stack.setBitDepth(like.displayBits());
				stack.addSlice(f.getName());
				ImageProcessor ip = stack.getProcessor(1);
				label = stack.getSliceLabel(1);
				range = new double[] { ip.getMin(), ip.getMax() };
				setTable(ip.getColorModel());
				return new Object[] { ip.getPixels() };
			}
			finally {
				IJ.redirectErrorMessages(false);
			}
		}

		/** Whether ImageJ's Opener can open the file, asked without it: where it cannot, a dialog can stand on this thread, which holds the stack's lock. */
		private static boolean imageJOpens(File f) {
			int type = new Opener().getFileType(f.getPath());
			if (type != Opener.TIFF) return type != Opener.UNKNOWN && type != Opener.TEXT; // (both go to a plugin that may ask)
			try {
				return new TiffDecoder(f.getParent() + File.separator, f.getName()).getTiffInfo() != null;
			}
			catch (IOException | RuntimeException e) {
				return false;
			}
		}

		@Override
		public int width() {
			return like.width;
		}

		@Override
		public int height() {
			return like.height;
		}

		@Override
		public int bits() {
			return like.displayBits();
		}

		@Override
		public long planes() {
			return like.planes();
		}

		@Override
		public long bytesPerPlane() {
			return like.bytesPerPlane();
		}

		/** Notes what the file states of itself; info is ImageJ's description of it, or null. */
		private void state(FileInfo info, long planes) {
			setTable(info != null ? new FileOpener(null).createColorModel(info) : null);
			range = info != null ? PRT.displayRange(info) : null;
			String text = info == null ? null : info.info != null ? info.info : sliceLabel(info);
			if (planes > 1 || !ParallelFolderOpener.useInfo(text)) text = null;
			else if (info.info != null) text = text.startsWith("Label: ") ? text.substring(7) : new File(path).getName() + "\n" + text;
			label = text;
			isKnown = true;
		}

		private void setTable(ColorModel cm) {
			boolean same = cm instanceof IndexColorModel && first instanceof IndexColorModel;
			for (int i = 0; same && i < 256; i++) same = cm.getRGB(i) == first.getRGB(i);
			table = same ? first : cm;
		}

		/** The label that ImageJ gives the one plane of such a file, or null. */
		private static String sliceLabel(FileInfo info) {
			String[] p = info.properties, labels = info.sliceLabels;
			for (int i = 0; p != null && i < p.length - 1; i += 2) if ("Slice_Label".equals(p[i])) return p[i + 1];
			return labels != null && labels.length == 1 ? labels[0] : null;
		}

		/**
		 * The plane of a small, plain file that is like the first, and what it
		 * states of itself, from one open of it; else null. What other files
		 * state is read here too, once.
		 */
		private Object[] readStated() {
			boolean described = own != null;
			if (another || described && isKnown) return null;
			try (SmallTiff file = SmallTiff.open(path)) {
				if (!described && file != null && file.isPlain() && isLike(file.info())) {
					Object[] plane = file.readPlane();
					state(PRT.describe(path, 1, file), 1);
					return plane;
				}
				if (isLike()) state(PRT.describe(path, own.directories(), file), own.planes());
			}
			catch (IOException e) {
				// (read as any other, which says what is wrong with it)
			}
			return null;
		}

		/** Whether a plain file of this description is like the first. */
		private boolean isLike(long[] info) {
			return info[ParallelReadNative.TIFF_WIDTH] == like.width && info[ParallelReadNative.TIFF_HEIGHT] == like.height && info[ParallelReadNative.TIFF_BITS] == like.displayBits();
		}

		@Override
		public Object[] read(int first, int last, boolean asked) {
			Object[] plane = isAsked ? readStated() : null;
			if (plane != null) return plane;
			if (!isLike()) return asked ? asImageJ() : null;
			try {
				return own.readBlock(first, last, null);
			}
			catch (RuntimeException e) {
				File f = new File(path);
				// (its description, made only now, does not tell that it changed before)
				if (length >= 0 && f.exists() && f.length() != length) throw new IllegalStateException(own.title + " has changed since it was opened: open it again", e);
				throw e;
			}
		}

		@Override
		public ImagePlus virtual() {
			ImagePlus imp = PRT.virtual(own);
			state(imp.getOriginalFileInfo(), own.planes());
			return imp;
		}

		@Override
		public long planesPerChunk() {
			return 1;
		}

		@Override
		public String path() {
			return path;
		}

		@Override
		public String isShort() {
			TiffImage tiff = own;
			return tiff != null && tiff.slices < tiff.claimedSlices ? PRT.endsEarly(tiff.title, tiff.slices, tiff.claimedSlices) : null;
		}

		@Override
		public void watch() {
			// (its description knows the file's times)
		}

		@Override
		public String changed() {
			TiffImage tiff = own;
			return tiff != null && tiff.hasChanged() ? TiffImage.CHANGED : null;
		}
	}

	private static final class Zarr implements Source {
		private final File folder;
		private final ZarrImage zarr;
		private volatile List<Object> watched;

		Zarr(File folder) {
			this.folder = folder;
			this.zarr = ZarrImage.open(folder);
		}

		@Override
		public int width() {
			return (int) zarr.width();
		}

		@Override
		public int height() {
			return (int) zarr.height();
		}

		@Override
		public int bits() {
			return zarr.displayBits();
		}

		@Override
		public long planes() {
			return zarr.channels() * zarr.depth() * zarr.frames();
		}

		@Override
		public long bytesPerPlane() {
			return FolderPlanes.bytesPerPlane(zarr);
		}

		@Override
		public Object[] read(int first, int last, boolean asked) {
			return zarr.readPlanes(first, last);
		}

		@Override
		public ImagePlus virtual() {
			return PRZ.virtual(folder, zarr);
		}

		@Override
		public long planesPerChunk() {
			return zarr.planesPerChunk();
		}

		@Override
		public String path() {
			return zarr.path;
		}

		@Override
		public String isShort() {
			return null;
		}

		@Override
		public void watch() {
			watched = zarr.state();
		}

		@Override
		public String changed() {
			return ZarrImage.differ(watched, zarr.state()) ? ZarrImage.CHANGED : null;
		}
	}

	private static long bytesPerPlane(ZarrImage zarr) {
		return zarr.width() * zarr.height() * (zarr.displayBits() / 8);
	}

	/** The file or folder at path as such an image, or null if it is neither a TIFF nor a Zarr. */
	private static Source describe(String path, TiffImage described) {
		if (PRT.isTiff(path)) return new Tiff(described != null && described.path.equals(path) ? described : TiffImage.describe(path));
		File f = new File(path);
		return ZarrMetadata.isZarr(f) ? new Zarr(f) : null;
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
	/**
	 * Whether each plane has what its own file states of it: the display range, the
	 * colors, and in the label ImageJ's Info, as in ImageJ's virtual stack. Of a first
	 * file of several planes that stack reads the pixels only.
	 */
	private final boolean asImageJ;
	/** Whether they stand for a stack in memory, for which there is no room: that has one display range, the image's. */
	public final boolean forMemory;
	/** The planes of each file, or 0 if some hold more than others. */
	private final int each;
	/** Planes that lie in the same chunks, from each file's first plane on: a file's last ones may be fewer. */
	public final int planesPerChunk;
	private final Source[] files;
	private final String[] names;
	/** Each file's label in the stack. */
	private final String[] labels;
	/** The folder's plane (0-based) each file begins at, and at the end the number of planes. */
	private final int[] from;
	/** What the Log is to say of each file it was given, if anything. */
	private final String[] lines;
	private ImagePlus first;

	private FolderPlanes(String directory, Source[] files, String[] names, String[] labels, int[] from, String[] lines, SeriesLayout layout, ImagePlus first, boolean forMemory) {
		this.title = new File(directory).getName();
		this.directory = directory.endsWith(File.separator) || directory.endsWith("/") ? directory : directory + File.separator;
		this.files = files;
		this.names = names;
		this.labels = labels;
		this.from = from;
		this.lines = lines;
		this.first = first;
		width = files[0].width();
		height = files[0].height();
		bits = files[0].bits();
		planes = from[files.length];
		int each = from[1];
		boolean uniform = true;
		long chunk = files[0].planesPerChunk();
		for (int i = 0; i < files.length; i++) {
			uniform &= from[i + 1] - from[i] == each;
			if (files[i].planesPerChunk() != chunk) chunk = 1;
		}
		this.each = uniform ? each : 0;
		planesPerChunk = uniform ? (int) chunk : 1;
		this.forMemory = forMemory;
		asImageJ = !forMemory && from[1] == 1;
		if (asImageJ) {
			ColorModel table = files[0] instanceof Tiff ? ((Tiff) files[0]).table : null;
			for (Source f : files)
				if (f instanceof Tiff) {
					((Tiff) f).isAsked = true;
					((Tiff) f).first = table != null ? table : LookUpTable.createGrayscaleColorModel(false);
				}
		}
		// (as the opener tells it of a folder in memory)
		isHyperstack = layout != null && uniform && planes == (long) layout.channels * layout.filesPerCell * each * layout.frames;
		channels = isHyperstack ? layout.channels : 1;
		frames = isHyperstack ? layout.frames : 1;
		depth = planes / channels / frames;
	}

	/**
	 * The files of the folder, in this order, or null if they are not such as
	 * can be shown so: not all TIFFs or Zarrs of one size whose planes ImageJ shows with
	 * bits bits, one that cannot be opened as one, or a DICOM series, which
	 * ImageJ sorts by its tags. described is one of them that has been
	 * described already, or null. For a folder that would open into memory
	 * otherwise (inMemory), and one that holds Zarrs, of which ImageJ's virtual
	 * stack shows nothing, files of another size than the first are left out,
	 * with the line that the opener has for them (see say). Otherwise one whose
	 * first file has an overlay is not shown so either: ImageJ's virtual stack
	 * shows each file's.
	 */
	public static FolderPlanes of(String directory, String[] names, String[] labels, TiffImage described, SeriesLayout layout, int bits, boolean inMemory) {
		return of(directory, names, labels, described, layout, bits, inMemory, null);
	}

	/**
	 * The same, sooner, in the place of ImageJ's virtual stack: with listing,
	 * the folder's (or null), TIFFs too short for several planes are described
	 * only when they are read (see {@link Tiff}), if the first has one. (Of a
	 * first file of several ImageJ's stack shows every plane of each file,
	 * however many it has.)
	 */
	public static FolderPlanes of(String directory, String[] names, String[] labels, TiffImage described, SeriesLayout layout, int bits, boolean inMemory, FolderListing listing) {
		if (names.length == 0) return null;
		int other = firstOther(names);
		boolean zarrs = other < names.length;
		if (zarrs && !ZarrMetadata.isZarr(new File(directory, names[other]))) return null;
		final int count = names.length;
		Source[] all = new Source[count];
		boolean[] fits = new boolean[count];
		int[] from = new int[count + 1];
		ImagePlus first;
		int n = 0;
		try {
			all[0] = describe(directory + File.separator + names[0], described);
			final TiffImage like = listing != null && all[0] instanceof Tiff ? ((Tiff) all[0]).like : null;
			// (one long enough for a second plane may hold more, which are shown too if it is like the first otherwise)
			final long two = like != null && like.planes() == 1 && !zarrs ? 2L * like.width * like.height * like.samples * (like.bits / 8) : 0;
			inTurns(count - 1, DESCRIBED_AT_ONCE, 1, i -> {
				String path = directory + File.separator + names[i + 1];
				long length = two > 0 ? listing.size(names[i + 1]) : -1;
				all[i + 1] = length > 0 && length < two ? new Tiff(path, like, length) : describe(path, described);
			});
			for (Source f : all)
				if (f == null) return null;
			long planes = 0;
			for (int i = 0; i < count; i++) {
				fits[i] = all[i].width() == all[0].width() && all[i].height() == all[0].height();
				if (fits[i] ? all[i].bits() != bits : !inMemory && !zarrs) return null;
				if (!fits[i]) continue;
				planes += all[i].planes();
				if (planes > Integer.MAX_VALUE - 8) return null;
				from[++n] = (int) planes;
			}
			first = all[0].virtual();
		}
		catch (RuntimeException e) {
			return null; // (opened as without this, which says what is wrong)
		}
		FileInfo info = first.getOriginalFileInfo();
		if (String.valueOf(first.getProperty("Info")).contains("7FE0,0010")) return null;
		if (!inMemory && info != null && info.overlay != null) return null;
		Source[] files = new Source[n];
		String[] named = new String[n], called = new String[n], lines = new String[count];
		for (int i = 0, k = 0; i < count; i++) {
			if (fits[i]) {
				files[k] = all[i];
				named[k] = names[i];
				called[k++] = labels[i];
			}
			lines[i] = fits[i] ? all[i].isShort() : wrongSize(names[i], all[0].width(), all[0].height(), all[i].width(), all[i].height());
		}
		return new FolderPlanes(directory, files, named, called, Arrays.copyOf(from, n + 1), lines, layout, first, inMemory);
	}

	/** The first name that is not a TIFF's, which tells of thousands of files what the others are; names.length if there is none. */
	private static int firstOther(String[] names) {
		int i = 0;
		while (i < names.length && PRT.isTiff(names[i])) i++;
		return i;
	}

	/** Says in the Log that ImageJ's virtual stack, with which these files open, shows nothing of the Zarrs among them, if there are any. */
	public static void sayZarrsAreBlank(String directory, String[] names) {
		int other = firstOther(names);
		if (other < names.length && ZarrMetadata.isZarr(new File(directory, names[other])))
			FolderPrefetch.log(new File(directory).getName() + ": its Zarrs are shown blank. A virtual stack of Zarrs needs a folder of TIFFs and Zarrs of one type that can all be opened, shown at full size and as they are");
	}

	/** The Log's line for a file of the folder that is left out. */
	public static String wrongSize(String name, int width, int height, int itsWidth, int itsHeight) {
		return name + ": wrong size; " + width + "x" + height + " expected, " + itsWidth + "x" + itsHeight + " found";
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

	// --- Whether they fit in memory ---

	/**
	 * Whether that many files like the one described cannot be in memory
	 * together, whatever is collected (see {@link HeapFit#exceeds}): a guess,
	 * before all are described. The one described is the first the system
	 * lists, in no order. If it holds fewer planes than the others the guess
	 * can be too low: the folder is then read until memory runs short, and
	 * becomes a virtual stack there (see afterShortage). To know better, every
	 * file would have to be looked at, of the many folders that fit too.
	 */
	public static boolean exceedMemory(TiffImage described, int files) {
		return described != null && HeapFit.exceeds((long) files * described.planes(), described.bytesPerPlane());
	}

	/** The same of folders like the Zarr described. */
	public static boolean exceedMemory(ZarrImage described, int files) {
		return described != null && HeapFit.exceeds((long) files * described.channels() * described.depth() * described.frames(), bytesPerPlane(described));
	}

	/** The bytes of the planes of the TIFF or the Zarr described (the other is null). */
	static long bytes(TiffImage tiff, ZarrImage zarr) {
		if (tiff != null) return tiff.planes() * tiff.bytesPerPlane();
		return zarr != null ? zarr.channels() * zarr.depth() * zarr.frames() * bytesPerPlane(zarr) : 0;
	}

	/** Whether these planes cannot be in memory together, whatever is collected. */
	public boolean exceedMemory() {
		return HeapFit.exceeds(planes, bytesPerPlane());
	}

	long bytesPerPlane() {
		return files[0].bytesPerPlane();
	}

	/** Says in the Log which files, from this one on, end early or are left out. */
	public void say(int file) {
		for (int i = file; i < lines.length; i++)
			if (lines[i] != null) FolderPrefetch.log(lines[i]);
	}

	/** Says in the Log that the folder opens as a virtual stack, and why: it does not fit, or memory ran short while it was read. */
	public void sayVirtual(boolean ranShort) {
		FolderPrefetch.log(HeapFit.virtualMessage(title, planes, files[0].bytesPerPlane(), ranShort));
	}

	/**
	 * What describe gives once the heap has run short of the folder's planes,
	 * which stack holds as far as they were read, or null if that is all there
	 * is to show. The descriptions need a little memory too: if there is not
	 * even that, the stack gives up its last planes.
	 */
	public static FolderPlanes afterShortage(ImageStack stack, Supplier<FolderPlanes> describe) {
		for (int tries = 0; ; tries++) {
			HeapFit.collect();
			try {
				return describe.get();
			}
			catch (OutOfMemoryError e) {
				if (tries == 3 || stack == null) return null;
				for (int n = stack.getSize() / 8; n >= 0; n--) stack.deleteLastSlice();
			}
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

	/** The other way round: ImageJ's plane that shows the folder's plane p (both 0-based). */
	int place(int p) {
		int z = p % depth, c = p / depth % channels, t = p / depth / channels;
		return c + channels * (z + depth * t);
	}

	/** Whether file i has this name and holds so many planes. */
	boolean isFile(int i, String name, int planes) {
		return i < names.length && names[i].equals(name) && from[i + 1] - from[i] == planes;
	}

	/** What is known of file i, the TIFF at path, or null (of another, or where files of another size were left out before it). */
	TiffImage tiff(int i, String path) {
		return i < files.length && files[i] instanceof Tiff && files[i].path().equals(path) ? ((Tiff) files[i]).own : null;
	}

	/** The file that holds a plane of the folder. */
	private int fileOf(int plane) {
		int f = Arrays.binarySearch(from, plane);
		return f >= 0 ? f : -f - 2; // (every file holds a plane: no two begin at the same)
	}

	/** Throws if file i, as it was opened, is not the one described. (Of another size, it was left out, and the next has another name.) */
	void check(int i, String name, int planes, int bits) {
		if (!isFile(i, name, planes) || bits != this.bits) throw hasChanged(i < names.length ? names[i] : name);
	}

	private static IllegalStateException hasChanged(String name) {
		return new IllegalStateException(name + " has changed since the folder was opened (it has another size or type now): open it again");
	}

	/** Throws if fewer files than these were given: the next is not as it was described. */
	void checkAll(int given) {
		if (given < files.length) throw hasChanged(names[given]);
	}

	/** The name of the file that ImageJ's plane i (0-based) is in. */
	public String fileName(int i) {
		return names[fileOf(inOrder(i))];
	}

	/**
	 * The label of ImageJ's plane i (0-based): the file's, and in a file of
	 * several planes the plane's number; as ImageJ's virtual stack has it, with
	 * the file's Info once it has been read.
	 */
	public String label(int i) {
		int plane = inOrder(i), f = fileOf(plane);
		String own = asImageJ && files[f] instanceof Tiff ? ((Tiff) files[f]).label : null;
		if (own != null) return own;
		return from[f + 1] - from[f] == 1 ? labels[f] : labels[f] + ":" + (plane - from[f] + 1);
	}

	/** The display range that the file of ImageJ's plane i (0-based) states for it; null if it states none, or no plane of it has been read. */
	public double[] range(int i) {
		Source f = files[fileOf(inOrder(i))];
		return asImageJ && f instanceof Tiff ? ((Tiff) f).range : null;
	}

	/**
	 * The color table of the file of ImageJ's plane i (0-based), if it has
	 * other colors than the first file's; else null: the plane has the stack's,
	 * which are the first file's until the user picks others.
	 */
	public ColorModel colors(int i) {
		Source f = files[fileOf(inOrder(i))];
		return asImageJ && f instanceof Tiff && ((Tiff) f).table != ((Tiff) f).first ? ((Tiff) f).table : null;
	}

	/** The names of all the files. */
	public String[] fileNames() {
		return names.clone();
	}

	/** What they are read from: the files, and the arrays in the Zarr folders. */
	public String[] paths() {
		String[] paths = new String[files.length];
		for (int i = 0; i < paths.length; i++) paths[i] = files[i].path();
		return paths;
	}

	/**
	 * The planes along z to read together with plane z, about most of them, as
	 * { first, end }: whole files if several fit, else of one file whole
	 * chunks, or as much of the plane's chunk as most allows. The same for
	 * every plane of them, and longer ones are made of shorter ones, so that runs
	 * overlap little.
	 */
	public int[] runAround(int z, int most) {
		int from = 0, end = depth, by = most;
		if (each > most) {
			from = z / each * each;
			end = from + each;
			if (planesPerChunk <= most) by = Integer.highestOneBit(most / planesPerChunk) * planesPerChunk;
			else {
				from += (z - from) / planesPerChunk * planesPerChunk;
				end = Math.min(end, from + planesPerChunk);
			}
		}
		else if (each > 0) by = Integer.highestOneBit(most / each) * each;
		int first = from + (z - from) / by * by;
		return new int[] { first, Math.min(end, first + by) };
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
	 * side. With show, somebody waits for them, on this thread: the progress bar
	 * shows. Where a file cannot be read, its planes are null, and those of the
	 * others are there: ask for it alone. So it is with one that is not like the
	 * first, which is read for who waits for its one plane, and for no other.
	 * After a Zarr that cannot be read nothing read beside it is kept, as a
	 * chunk decoded at that moment can come out wrong without an error (see
	 * endRead in reader_zarr.cpp): once all those reads have ended, the files
	 * are read again, one after another.
	 *
	 * @throws RuntimeException naming the file, if one plane was asked for and cannot be read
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
			if (count == 1) read(runs[0], planes, show && n == 1);
			else {
				int atOnce = Math.min(count, READ_AT_ONCE);
				final AtomicBoolean again = new AtomicBoolean();
				inTurns(count, atOnce, Math.max(1, ParallelReadNative.threadLimit() / atOnce), i -> {
					if (!read(runs[i], planes, false) && files[runs[i].file] instanceof Zarr) again.set(true);
				});
				if (again.get()) {
					Arrays.fill(planes, null);
					for (int i = 0; i < count; i++) read(runs[i], planes, false);
				}
			}
			if (progress != null) progress.finish();
		}
		finally {
			if (progress != null) progress.abort();
		}
		return planes;
	}

	/** The files are read as a whole from now on, beside the planes read here (see EarlyFolder). */
	void besideWhole() {
		inTurns(files.length, DESCRIBED_AT_ONCE, 1, i -> files[i].watch());
	}

	/** Says in the Log that file i, some of whose planes were read here and the others with the whole file, has changed since it was described, if it has. */
	void sayIfChanged(int i) {
		String what = files[i].changed();
		if (what != null) TiffImage.logChanged(names[i], what);
	}

	/** For tests: told the file of every read that begins, by its number. */
	static volatile IntConsumer readsForTests = null;

	/** Whether the run could be read (see {@link Source#read} for asked). */
	private boolean read(Run run, Object[] planes, boolean asked) {
		String name = names[run.file];
		IntConsumer test = readsForTests;
		if (test != null) test.accept(run.file);
		Object[] read;
		try {
			read = files[run.file].read(run.first, run.first + run.planes, asked);
		}
		catch (RuntimeException e) {
			String m = String.valueOf(e.getMessage());
			// (one damaged file, or a missing one, is not to hide those read with it)
			if (planes.length > 1) return false;
			throw m.contains(name) ? e : new RuntimeException(name + ": " + m, e);
		}
		if (read == null) return false;
		for (int i = 0; i < read.length; i++) planes[run.to[i]] = read[i];
		return true;
	}
}
