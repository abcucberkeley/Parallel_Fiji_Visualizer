package edu.abc.berkeley;

import static edu.abc.berkeley.ParallelReadNative.TIFF_BITS;
import static edu.abc.berkeley.ParallelReadNative.TIFF_COMPRESSION;
import static edu.abc.berkeley.ParallelReadNative.TIFF_DATA_OFFSET;
import static edu.abc.berkeley.ParallelReadNative.TIFF_DIRECTORIES;
import static edu.abc.berkeley.ParallelReadNative.TIFF_FIELDS;
import static edu.abc.berkeley.ParallelReadNative.TIFF_HEIGHT;
import static edu.abc.berkeley.ParallelReadNative.TIFF_IMAGEJ;
import static edu.abc.berkeley.ParallelReadNative.TIFF_PLANAR;
import static edu.abc.berkeley.ParallelReadNative.TIFF_SAMPLES;
import static edu.abc.berkeley.ParallelReadNative.TIFF_SAMPLE_FORMAT;
import static edu.abc.berkeley.ParallelReadNative.TIFF_SLICES;
import static edu.abc.berkeley.ParallelReadNative.TIFF_TILED;
import static edu.abc.berkeley.ParallelReadNative.TIFF_WIDTH;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.UnaryOperator;

/**
 * A TIFF file as ImageJ planes, read with cpp-tiff from one description of
 * the file (getTiffInfo). While the file stays as it was, the blocks of a
 * virtual stack ({@link #readBlock}) are read from where the directories were
 * found then, instead of walking them again for each. 8-bit color shows
 * as ImageJ RGB; other images with several samples per pixel (16-bit or
 * float color, for example) as one channel per sample, as ImageJ shows them.
 */
public final class TiffImage {

	public final String path;
	/** The file's name, for the window title. */
	public final String title;
	public final int width, height;
	/**
	 * The file's slices: its directories, or the images of an ImageJ stack
	 * that its file holds whole (see {@link #claimedSlices}).
	 */
	public final long slices;
	/**
	 * The slices the file claims: its directories, or an ImageJ stack's
	 * images= count. An ImageJ stack whose file ends early (an interrupted
	 * copy or save, a file still being written, or a crafted count) has fewer
	 * {@link #slices}, as ImageJ opens it.
	 */
	public final long claimedSlices;
	/** Bits and samples per pixel, and the sample format (1 = unsigned, 2 = signed, 3 = float). */
	public final int bits, samples, sampleFormat;
	private final long[] info;
	/** Reads a cold file ahead until the first read returns (see TiffReadAhead); null then, or if none. */
	private final AtomicReference<TiffReadAhead> readAhead = new AtomicReference<TiffReadAhead>();
	/** Whether a read of all planes follows the reads of a few (see Opening), for which the file goes on being read ahead. */
	volatile boolean wholeFollows;

	/**
	 * @throws RuntimeException when the file cannot be read as a TIFF
	 */
	public static TiffImage open(String path) {
		return open(path, null);
	}

	/**
	 * The same by known, what {@link #describe} said of the file a moment ago
	 * (or null): it is not described again, unless it may have changed since.
	 */
	static TiffImage open(String path, TiffImage known) {
		// A cold file is read into the page cache while its directories are
		// walked and its planes allocated, so that both find it there
		TiffReadAhead ahead = TiffReadAhead.arm(path);
		try {
			TiffImage tiff = known != null && known.isUnchanged() ? new TiffImage(known) : new TiffImage(path);
			if (ahead != null) {
				// An image whose planes do not fit in the heap opens as a virtual
				// stack (PRT decides by the same rule), which reads only what is shown
				if (HeapFit.fits(tiff.planes(), tiff.bytesPerPlane()) && ahead.described(tiff.planeBytes(), tiff.storedBytes())) tiff.readAhead.set(ahead);
				else ahead.close();
			}
			return tiff;
		}
		catch (RuntimeException | Error e) {
			if (ahead != null) ahead.close();
			throw e;
		}
	}

	/** The file as {@link #open} describes it, but nothing of it is read ahead: for planes read later ({@link #readBlock}). */
	static TiffImage describe(String path) {
		return new TiffImage(path);
	}

	/** The file's state when it was opened; null if it could not be told. */
	private final List<Object> opened;
	/** Whether any change of the file since then shows in its state. */
	private final boolean settled;
	/** Whether it was described by what was known of the file. */
	private final boolean isKnown;

	/** For tests: how many files have been described. */
	static final AtomicInteger described = new AtomicInteger();

	private TiffImage(String path) {
		this(path, null);
	}

	/**
	 * The image of a plain file, for {@link #read(SmallTiff, String)} only: the
	 * file's state, by which a virtual stack's blocks are read, is not asked for.
	 */
	static TiffImage of(String path, SmallTiff plain) {
		return new TiffImage(path, plain.info());
	}

	/** By plain, what {@link SmallTiff} found, or by what cpp-tiff finds if it is null. */
	private TiffImage(String path, long[] plain) {
		isKnown = false;
		described.incrementAndGet();
		ParallelReadNative natives = new ParallelReadNative(); // (fails where they cannot be loaded, whatever the file)
		this.path = path;
		this.title = new File(path).getName();
		List<Object> before = plain != null ? null : state();
		this.opened = before;
		this.settled = settled(before);
		// (the places are not checked here, which would open every file of a
		// folder twice: most images are read whole, without them. The first
		// block read by them is, as each is, and if they do not hold, the
		// description made for the next one checks them itself)
		long[] file = plain != null ? plain : natives.getTiffInfoAndPlacesUnchecked(path);
		this.info = Arrays.copyOf(file, TIFF_FIELDS);
		keep(before, file, settled);
		long w = info[TIFF_WIDTH], h = info[TIFF_HEIGHT];
		if (w * h > Integer.MAX_VALUE - 8)
			throw new IllegalArgumentException(title + " is too large for ImageJ: its slices are " + w + " x " + h + " pixels");
		this.width = (int) w;
		this.height = (int) h;
		this.claimedSlices = info[TIFF_SLICES];
		this.bits = (int) info[TIFF_BITS];
		this.samples = (int) info[TIFF_SAMPLES];
		this.sampleFormat = (int) info[TIFF_SAMPLE_FORMAT];
		if (bits != 8 && bits != 16 && bits != 32 && bits != 64)
			throw new IllegalArgumentException(title + " has " + bits + "-bit samples, which the plugin cannot read");
		// (an ImageJ stack's images= count can be any number: one of 2^63 or
		// more arrives negative, and its product with the channels could wrap)
		if (claimedSlices < 1 || claimedSlices > Integer.MAX_VALUE / Math.max(1, channels()))
			throw new IllegalArgumentException(title + " has more planes than ImageJ can show (" + Long.toUnsignedString(claimedSlices) + " slices)");
		this.slices = heldSlices();
	}

	/** The file as is describes it, for a read of its own. */
	private TiffImage(TiffImage is) {
		isKnown = true;
		path = is.path;
		title = is.title;
		opened = is.opened;
		settled = is.settled;
		info = is.info;
		known = is.known;
		width = is.width;
		height = is.height;
		claimedSlices = is.claimedSlices;
		bits = is.bits;
		samples = is.samples;
		sampleFormat = is.sampleFormat;
		slices = is.slices;
	}

	/** Whether the file is the one described. */
	private boolean isUnchanged() {
		return settled && opened.equals(state());
	}

	/**
	 * Whether the file, just read by what was known of it, is another by now:
	 * a network client can answer for a file from what it remembers, until the
	 * file is opened. A file that is gone has been read.
	 */
	boolean wasAnother() {
		return isKnown && isAnother();
	}

	/** Whether the file's state is another by now than when it was opened; a file that is gone is as it was. */
	boolean isAnother() {
		List<Object> now = opened != null ? state() : null;
		return now != null && !opened.equals(now);
	}

	/**
	 * The slices the file holds whole. An ImageJ stack's lie one after another
	 * from its data offset, and those past the end of the file are dropped, as
	 * ImageJ drops them (FileOpener reads to the end of the file, and
	 * FileInfoVirtualStack counts the images the file holds); one that holds
	 * none is refused. Other files' slices are their directories, which
	 * cpp-tiff found; so are an ImageJ stack's when Java cannot tell the
	 * file's length, and a single plane's (the reads check where they are).
	 */
	private long heldSlices() {
		if (info[TIFF_IMAGEJ] == 0 || claimedSlices <= 1) return claimedSlices;
		long length = new File(path).length();
		if (length <= 0) return claimedSlices;
		// (-1 if the natives could not follow the first directory: then they
		// are counted from the start of the file, and the reads check the rest)
		long offset = Math.max(0, info[TIFF_DATA_OFFSET]);
		long slice = (long) width * height * samples * (bits / 8);
		if (slice <= 0) return claimedSlices;
		long held = offset <= length ? (length - offset) / slice : 0;
		if (held < 1)
			throw new IllegalArgumentException(title + " holds no whole slice of its " + claimedSlices + " (each " + slice + " bytes, from byte "
				+ offset + "), as the file is " + length + " bytes (is it damaged?)");
		return Math.min(held, claimedSlices);
	}

	/** The directories ImageJ reads to describe the file: an ImageJ stack's first tells it all, others' every one. */
	long directories() {
		return info[TIFF_IMAGEJ] != 0 ? 1 : slices;
	}

	/** 8-bit color, shown as ImageJ RGB. */
	public boolean isRgb() {
		return bits == 8 && (samples == 3 || samples == 4);
	}

	/** ImageJ channels per slice: one per sample, except for 8-bit color. */
	public int channels() {
		return isRgb() ? 1 : samples;
	}

	/** ImageJ planes: a slice's channels, then the next slice's. */
	public long planes() {
		return slices * channels();
	}

	/** ImageJ's bit depth: 24 for color, 32 for the types ImageJ shows as float. */
	public int displayBits() {
		return isRgb() ? 24 : bits <= 16 ? bits : 32;
	}

	/** Signed integers, which are read shifted into ImageJ's unsigned range. */
	public boolean isSigned() {
		return sampleFormat == 2 && bits <= 16;
	}

	/** The bytes of one of the image's planes: 4 per pixel for color, else a sample's, up to 4 (float). */
	long bytesPerPlane() {
		return (long) width * height * (isRgb() ? 4 : Math.min(bits, 32) / 8);
	}

	/** The bytes of the image's planes (whether they fit in the heap PRT decides by {@link HeapFit}). */
	long planeBytes() {
		return planes() * bytesPerPlane();
	}

	/**
	 * The bytes of the native buffer a whole read holds beside the planes (the
	 * read-ahead's guard counts them): none for an ImageJ stack whose planes
	 * take its samples as stored (read straight into them), at most a slab of
	 * 1 GiB of whole slices for other ImageJ stacks, and for the files
	 * cpp-tiff reads, a slab as reader_tiff.cpp's tiffSlabSlices cuts them:
	 * the whole image under 8 GiB, else one slab per 4 GiB of the image, at
	 * most 8 and at most one per MiB of a slice (but 2 in any case).
	 */
	long storedBytes() {
		long slice = (long) width * height * samples * (bits / 8), bytes = slices * slice;
		if (info[ParallelReadNative.TIFF_IMAGEJ] != 0) {
			boolean asStored = samples == 1 && (bits <= 16 ? sampleFormat != 2 : bits == 32 && sampleFormat == 3);
			return asStored ? 0 : Math.min(bytes, Math.max(1L << 30, slice));
		}
		long slabs = Math.min(Math.min(8, bytes / (4L << 30)), Math.max(2, slice >> 20));
		return slabs <= 1 ? bytes : (slices + slabs - 1) / slabs * slice;
	}

	/**
	 * ImageJ planes [first, last), as pixel arrays.
	 *
	 * @throws OutOfMemoryError (HeapFit.DoesNotFit) when the heap cannot hold
	 * them; the planes allocated by then have been dropped
	 */
	public Object[] read(long first, long last) {
		return read(first, last, info);
	}

	private Object[] read(long first, long last, long[] info) {
		TiffReadAhead ahead = readAhead.get();
		if (ahead != null) ahead.reading();
		try {
			int c = channels();
			long z0 = first / c, z1 = (last + c - 1) / c;
			Object[] planes = readSlices(z0, z1, info);
			int from = (int) (first - z0 * c);
			if (from == 0 && planes.length == last - first) return planes;
			return Arrays.copyOfRange(planes, from, from + (int) (last - first));
		}
		finally {
			// The file has been read, or cannot be; but not by a read of a few planes before the whole one
			if (ahead != null && !(wholeFollows && last - first < planes()) && readAhead.compareAndSet(ahead, null)) ahead.close();
		}
	}

	/**
	 * The one plane of a plain file ({@link #of}), read through file, with the
	 * progress bar.
	 *
	 * @throws IOException if it cannot be read so
	 */
	Object[] read(SmallTiff file, String what) throws IOException {
		ProgressEstimator progress = ProgressEstimator.begin("readTiff", planeBytes(), 1, what);
		try {
			long n = (long) width * height;
			Object[] planes = bits == 8 ? HeapFit.bytePlanes(1, n) : HeapFit.shortPlanes(1, n);
			boolean isRead = false;
			try {
				file.read(planes[0]);
				isRead = true;
			}
			finally {
				if (!isRead) HeapFit.forget(planes);
			}
			progress.finish();
			return planes;
		}
		finally {
			progress.abort();
		}
	}

	// --- A file that may change while it is open as a virtual stack ---

	/** The file as it was in a state (see {@link #state}): the description to read it by, with its directories' places if it has several. */
	private static final class Known {
		final List<Object> state;
		final long[] info;

		Known(List<Object> state, long[] info) {
			this.state = state;
			this.info = info;
		}
	}

	/** The file as last described, if a change since would show in its state; else null. */
	private volatile Known known;
	/** The last state {@link #settled} was asked of, and since when (System.nanoTime) it has been that. */
	private List<Object> seen;
	private long seenAt;

	/**
	 * A file changed again right after it was described may keep its times,
	 * whose steps are up to 2 s (FAT). So a state is only relied on once it has
	 * been seen for longer than that, or its times are so long past that the
	 * clock of a file server, which sets them, cannot be that far behind this
	 * computer's. Not final for tests.
	 */
	static long seenMillis = 3000, pastMillis = 60000;
	/** For tests: called with every state looked at, and gives the one to go by (as other file systems would tell it). */
	static volatile UnaryOperator<List<Object>> looked;

	/**
	 * What tells the file from the one of that name before a change of it: its
	 * size, times and file key; where the system has it (not Windows) also the
	 * time of its last change of any kind, which programs that set the other
	 * times back do not set (some network file systems, sshfs for one, give the
	 * time of change for it). Null if it cannot be told.
	 */
	static List<Object> state(String path) {
		try {
			Path p = Paths.get(path);
			if (p.getFileSystem().supportedFileAttributeViews().contains("unix")) {
				Map<String, Object> a = Files.readAttributes(p, "unix:size,lastModifiedTime,creationTime,fileKey,ctime");
				return Arrays.asList(a.get("size"), a.get("lastModifiedTime"), a.get("creationTime"), a.get("fileKey"), a.get("ctime"));
			}
			BasicFileAttributes a = Files.readAttributes(p, BasicFileAttributes.class);
			return Arrays.<Object>asList(a.size(), a.lastModifiedTime(), a.creationTime(), a.fileKey());
		}
		catch (IOException | RuntimeException e) {
			return null;
		}
	}

	private List<Object> state() {
		List<Object> state = state(path);
		UnaryOperator<List<Object>> as = looked;
		return as == null ? state : as.apply(state);
	}

	/** Whether any change of the file from now on will show in its state. */
	private synchronized boolean settled(List<Object> state) {
		// (some network file systems tell no time of change)
		if (state == null || ((FileTime) state.get(1)).toMillis() <= 0) return false;
		long now = System.nanoTime();
		if (!state.equals(seen)) {
			seen = state;
			seenAt = now;
		}
		if (now - seenAt >= seenMillis * 1000000) return true;
		long last = Long.MIN_VALUE;
		for (Object o : state) if (o instanceof FileTime) last = Math.max(last, ((FileTime) o).toMillis());
		return last <= System.currentTimeMillis() - pastMillis;
	}

	/**
	 * Keeps file, the description just made of the file, whose state before
	 * that, before, was settled or not. (Had the file changed meanwhile, its
	 * state would no longer be that one, and the description not be used.)
	 */
	private void keep(List<Object> before, long[] file, boolean settled) {
		// (a file of one directory, unless it is an ImageJ stack, is not looked at again)
		if (!settled || (info[TIFF_DIRECTORIES] <= 1 && info[TIFF_IMAGEJ] == 0)) {
			known = null;
			return;
		}
		long[] by = info;
		if (info[TIFF_DIRECTORIES] > 1 && file.length > TIFF_FIELDS) {
			// The image is read as when it was opened, by the places of now
			by = file.clone();
			System.arraycopy(info, 0, by, 0, TIFF_FIELDS);
		}
		known = new Known(before, by);
	}

	/** The file as it is now if its directories' places can be relied on, described again when it has changed; else null. */
	private Known places() {
		List<Object> now = state();
		if (now == null) return null;
		Known k = known;
		if (k == null || !k.state.equals(now)) {
			if (!settled(now)) return null;
			try {
				keep(now, new ParallelReadNative().getTiffInfoAndPlaces(path), true);
			}
			catch (RuntimeException e) {
				return null; // (the read says what is wrong)
			}
			k = known;
		}
		return k == null || k.info.length == TIFF_FIELDS ? null : k;
	}

	/**
	 * {@link #read(long, long)} for a virtual stack, whose file may change
	 * between two reads and during one (saved over, replaced, cut short, still
	 * being written): the planes are those of the file as it is now. With
	 * what, it shows the progress bar.
	 *
	 * <p>What tells a change is the file's state before and after the read, and
	 * for a state that is out of date (a network client keeps it for a while; a
	 * Windows program's writes may show in the times only once it closes the
	 * file) the links of the directories, which the read by places looks at.
	 *
	 * @throws IllegalStateException if an ImageJ stack's file has become an
	 * image of another size, type or layout ({@link #checkUnchanged}); cpp-tiff
	 * compares each directory it reads itself, and fails
	 */
	public Object[] readBlock(long first, long last, String what) {
		Known k = info[TIFF_DIRECTORIES] > 1 ? places() : null;
		if (k != null) {
			try {
				Object[] planes = readBy(k.info, first, last, what);
				if (k.state.equals(state())) return planes;
			}
			catch (RuntimeException e) {
				// (read again below, which says what is wrong if anything still is)
			}
		}
		Object[] planes;
		try {
			planes = readBy(info, first, last, what);
		}
		catch (RuntimeException e) {
			throw whyNotRead(e);
		}
		// The file changed, if a walk reads what its places did not: it is
		// described again for the next read, whatever its state says. (Where
		// the walk fails too, these slices may be damaged in a file that is as
		// it was. If it did change, the next read by the places tells.)
		if (k != null) known = null;
		if (info[TIFF_IMAGEJ] != 0) checkUnchanged();
		return planes;
	}

	/** What to say of a block that could not be read (e): a file that is not the one opened any more need not be damaged. */
	private RuntimeException whyNotRead(RuntimeException e) {
		List<Object> now = state();
		if (now == null && !new File(path).exists()) return new IllegalStateException(gone(title), e);
		if (now == null || opened == null || now.equals(opened)) return e;
		return new IllegalStateException(title + " has changed since it was opened: open it again", e);
	}

	/** What is said of an image that was opened and is no longer there. */
	static String gone(String title) {
		return title + " cannot be read any more: since it was opened it was moved, renamed or deleted, or its disk cannot be reached";
	}

	private Object[] readBy(long[] info, long first, long last, String what) {
		return what == null ? read(first, last, info) : read(first, last, what, info);
	}

	/**
	 * Throws if the file, an ImageJ stack, has become an image of another
	 * size, type or layout: called after each read, before its planes are
	 * shown. Its slices are read from where the file says they start now, but
	 * in the size they had when it was opened, and would show scrambled. A file
	 * that only grows, or is cut short, passes: its slices are where they were,
	 * and a read past its end fails.
	 */
	private void checkUnchanged() {
		List<Object> now = state();
		Known k = known;
		if (k != null && k.state.equals(now)) return;
		boolean settled = settled(now);
		long[] file = new ParallelReadNative().getTiffInfo(path);
		// (a single plane stays where it is when others are added after it)
		boolean same = file[TIFF_IMAGEJ] != 0 || claimedSlices <= 1;
		for (int i : new int[] { TIFF_WIDTH, TIFF_HEIGHT, TIFF_BITS, TIFF_SAMPLES, TIFF_SAMPLE_FORMAT, TIFF_COMPRESSION, TIFF_PLANAR, TIFF_TILED })
			same &= file[i] == info[i];
		if (!same) throw new IllegalStateException(title + " has changed since it was opened (it has another size, type or layout now): open it again");
		keep(now, file, settled);
	}

	/**
	 * Every plane, as {@link #read(long, long, String)}, of an image that is
	 * shown before it is read (see Opening): its planes come from two reads,
	 * some long after others. If the file has changed since it was described, a
	 * line in the Log says so.
	 *
	 * @throws IllegalStateException if an ImageJ stack's file has become an
	 * image of another size, type or layout, as {@link #readBlock}
	 */
	Object[] readAll(String what) {
		Object[] planes = read(0, planes(), what);
		if (hasChanged()) {
			if (info[TIFF_IMAGEJ] != 0) checkUnchanged();
			logChanged(title, CHANGED);
		}
		return planes;
	}

	/** Whether the file has another size or time than when it was described. */
	boolean hasChanged() {
		return !sameTimes(opened, state());
	}

	static final String CHANGED = "its file changed";

	/** The Log's line for an image whose file changed (as what says) while it was read. The image is there: a Log that fails does not take it away. */
	static void logChanged(String name, String what) {
		try {
			FolderPrefetch.log(name + ": " + what + " while it was read, so some of its planes may be from before the change and others from after it; open it again");
		}
		catch (RuntimeException e) {
			e.printStackTrace();
		}
	}

	/**
	 * Whether a file has the size and the time of its last change of content
	 * that it had. (Not the other times: they change without the content, as
	 * when macOS notes on a file that it was dropped on a program.) True if
	 * either state could not be told: a file that is gone has been read.
	 */
	static boolean sameTimes(List<Object> before, List<Object> now) {
		return before == null || now == null || before.subList(0, 2).equals(now.subList(0, 2));
	}

	/** {@link #read(long, long)}, showing the progress bar labeled with what. */
	public Object[] read(long first, long last, String what) {
		return read(first, last, what, info);
	}

	private Object[] read(long first, long last, String what, long[] info) {
		int c = channels();
		long z = (last + c - 1) / c - first / c;
		ProgressEstimator progress = ProgressEstimator.begin("readTiff", z * width * height * samples * (bits / 8), z, what);
		try {
			Object[] planes = read(first, last, info);
			progress.finish();
			return planes;
		}
		finally {
			progress.abort();
		}
	}

	private Object[] readSlices(long z0, long z1, long[] info) {
		ParallelReadNative r = new ParallelReadNative();
		long n = (long) width * height, planes = (z1 - z0) * channels();
		if (isRgb()) return r.parallelReadTiffRGB8(path, info, z0, z1, HeapFit.intPlanes(planes, n));
		switch (bits) {
			case 8:
				// Signed bytes are shifted to 0-255; a calibration maps them back
				if (sampleFormat == 2) return r.parallelReadTiffINT8(path, info, z0, z1, HeapFit.bytePlanes(planes, n));
				return r.parallelReadTiffUINT8(path, info, z0, z1, HeapFit.bytePlanes(planes, n));
			case 16:
				if (sampleFormat == 2) return r.parallelReadTiffINT16(path, info, z0, z1, HeapFit.shortPlanes(planes, n));
				return r.parallelReadTiffUINT16(path, info, z0, z1, HeapFit.shortPlanes(planes, n));
			case 32:
				if (sampleFormat == 2) return r.parallelReadTiffINT32(path, info, z0, z1, HeapFit.floatPlanes(planes, n));
				if (sampleFormat == 1) return r.parallelReadTiffUINT32(path, info, z0, z1, HeapFit.floatPlanes(planes, n));
				return r.parallelReadTiffFLOAT(path, info, z0, z1, HeapFit.floatPlanes(planes, n));
			default:
				// ImageJ has no double or 64-bit integer type; all become float
				if (sampleFormat == 2) return r.parallelReadTiffINT64(path, info, z0, z1, HeapFit.floatPlanes(planes, n));
				if (sampleFormat == 1) return r.parallelReadTiffUINT64(path, info, z0, z1, HeapFit.floatPlanes(planes, n));
				return r.parallelReadTiffDOUBLE(path, info, z0, z1, HeapFit.floatPlanes(planes, n));
		}
	}
}
