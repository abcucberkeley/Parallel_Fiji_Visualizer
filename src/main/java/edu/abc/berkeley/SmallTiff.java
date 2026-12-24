package edu.abc.berkeley;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * A TIFF opened once for all that is read of it: on Windows, and most on a
 * network drive, opening a small file takes longer than reading it, and it
 * was opened several times. ImageJ's description is read through it of any
 * file ({@link ImageJDescription}); the pixels only of a small, plain one: a
 * classic TIFF of one directory, whose one plane of 8- or 16-bit unsigned
 * samples lies uncompressed in one piece.
 * <p>
 * cpp-tiff reads every other file, and is the measure for these: what is not
 * certain to give the same image there is not plain, a file with a tag that
 * is not known here included.
 */
final class SmallTiff implements AutoCloseable {

	/** The largest file whose pixels are read here: by a thread that may use several, for which cpp-tiff uses more than one, and by any other. */
	static final long MOST_ALONE = 2L << 20, MOST = 16L << 20;
	/** The most entries of a plain file, and the longest description and list of strips. */
	private static final int MOST_ENTRIES = 100, MOST_VALUES = 1 << 16;
	/**
	 * What is read at once. A small piece stays in a core's cache until it is in
	 * the plane, but each read of a network drive waits: with 128 KB, which is
	 * what Linux reads ahead, the first open of files of 8 to 15 MB took up to
	 * 1.1 times as long as by cpp-tiff; with 512 KB it did not. On Windows more.
	 */
	private static final int PIECE = File.separatorChar == '\\' ? 1 << 20 : 1 << 19;
	/** Each thread's memory between the file and the plane. */
	private static final ThreadLocal<ByteBuffer> BUFFER = new ThreadLocal<ByteBuffer>();

	/** For tests: how many images have been read here. */
	static final AtomicInteger images = new AtomicInteger();
	/** For tests: every file is opened as one that is not plain. */
	static volatile boolean offForTests = false;
	/** For tests: told of each file opened, before it is looked at. */
	static volatile Consumer<SmallTiff> opensForTests = null;

	/** The file, for ImageJ's decoder. */
	final ImageJDescription.Blocks file;
	/** What getTiffInfo says of a plain file, or null. */
	private long[] info;
	private long pixelsAt;
	private ByteOrder order;

	private SmallTiff(ImageJDescription.Blocks file) {
		this.file = file;
	}

	/** The file, or null if Java cannot open it, or might open another one than the natives. */
	static SmallTiff open(String path) {
		if (offForTests || !isSamePath(path)) return null;
		ImageJDescription.Blocks file = null;
		SmallTiff opened = null;
		try {
			file = new ImageJDescription.Blocks(new File(path));
			file.keepOpen();
			SmallTiff t = new SmallTiff(file);
			Consumer<SmallTiff> test = opensForTests;
			if (test != null) test.accept(t);
			long length = file.length();
			if (length <= MOST_ALONE || length <= MOST && ParallelReadNative.threadLimit() == 1) t.look(length);
			// (the description of any other file is read as the file is after its pixels were)
			if (!t.isPlain()) file.forget();
			opened = t;
		}
		catch (IOException | RuntimeException e) {
			// cpp-tiff says what is wrong with it
		}
		finally {
			if (opened == null && file != null) file.closeFile();
		}
		return opened;
	}

	/**
	 * Whether Java and the natives take path for the same file: the natives
	 * open its UTF-8, but expand a ~ at its start; Java, but on Windows, its
	 * bytes in the system's encoding, with a ? for what that does not have.
	 */
	private static boolean isSamePath(String path) {
		if (path.startsWith("~") || path.endsWith("/")) return false; // (Java drops the last /)
		int k = 0;
		while (k < path.length() && path.charAt(k) < 128) k++;
		if (k == path.length()) return true;
		return StandardCharsets.UTF_8.newEncoder().canEncode(path)
			&& (File.separatorChar == '\\' || "UTF-8".equalsIgnoreCase(System.getProperty("sun.jnu.encoding")));
	}

	/** Whether the image can be read here ({@link #read}). */
	boolean isPlain() {
		return info != null;
	}

	/** What getTiffInfo says of the plain file (its rows per strip as the file has them: libtiff may cut a single strip). */
	long[] info() {
		return info;
	}

	@Override
	public void close() {
		file.closeFile();
	}

	/** The n bytes at at, or null if they are not in the file. */
	private ByteBuffer bytes(long at, int n, long length) throws IOException {
		if (at < 8 || at > length - n) return null;
		byte[] b = new byte[n];
		file.seek(at);
		for (int k = 0, got; k < n; k += got)
			if ((got = file.read(b, k, n - k)) < 0) return null;
		return ByteBuffer.wrap(b).order(order);
	}

	/** Notes the image of the file, of length bytes, if it is plain. */
	private void look(long length) throws IOException {
		int a = file.read(), b = file.read();
		if (length < 8 || a != b || a != 'I' && a != 'M') return;
		order = a == 'I' ? ByteOrder.LITTLE_ENDIAN : ByteOrder.BIG_ENDIAN;
		ByteBuffer d = ByteBuffer.allocate(6).order(order);
		for (int k = 0; k < 6; k++) d.put(k, (byte) file.read());
		if (d.getShort(0) != 42) return;
		long at = d.getInt(2) & 0xffffffffL;
		if ((d = bytes(at, 2, length)) == null) return;
		int entries = d.getShort(0) & 0xffff;
		if (entries == 0 || entries > MOST_ENTRIES || (d = bytes(at + 2, 12 * entries + 4, length)) == null) return;
		if (d.getInt(12 * entries) != 0) return; // another directory
		long width = 0, height = 0, rows = 0;
		int bits = 0, given = 0;
		long[] offsets = null, counts = null;
		for (int i = 0, last = 0; i < entries; i++) {
			int e = 12 * i, tag = d.getShort(e) & 0xffff, type = d.getShort(e + 2) & 0xffff, n = d.getInt(e + 4);
			if (tag <= last) return; // (of a tag that is there twice, cpp-tiff may take one and ImageJ the other)
			last = tag;
			switch (tag) {
				case 256: // width, height, rows of a strip
				case 257:
				case 278:
					if (n != 1 || type != 3 && type != 4) return;
					long v = type == 3 ? d.getShort(e + 8) & 0xffff : d.getInt(e + 8) & 0xffffffffL;
					if (tag == 256) width = v;
					else if (tag == 257) height = v;
					else if (v > Integer.MAX_VALUE && v != 0xffffffffL) return; // (libtiff's count of the strips may overflow)
					else rows = v;
					break;
				case 258: // bits
					if (n != 1 || type != 3) return;
					bits = d.getShort(e + 8);
					break;
				case 259: // no compression, black is zero, one sample
				case 262:
				case 277:
					given++;
					// fall through
				case 274: // the first row on top, samples together, unsigned
				case 284:
				case 339:
					if (n != 1 || type != 3 || d.getShort(e + 8) != 1) return;
					break;
				case 270: // the description
					if (type != 2 || n < 1 || n > MOST_VALUES) return;
					ByteBuffer text = n <= 4 ? null : bytes(d.getInt(e + 8) & 0xffffffffL, n, length);
					if (n > 4 && (text == null || new String(text.array(), StandardCharsets.ISO_8859_1).contains("images="))) return;
					break;
				case 273: // where the strips are, and their bytes
				case 279:
					long[] values = values(d, e, type, n, length);
					if (values == null) return;
					if (tag == 273) offsets = values;
					else counts = values;
					break;
				default:
					if (!isAside(tag)) return;
			}
		}
		if (given != 3 || bits != 8 && bits != 16 || width < 1 || width > MOST || height < 1 || height > MOST || rows < 1) return;
		if (offsets == null || counts == null || offsets.length != (height + rows - 1) / rows || counts.length != offsets.length) return;
		long next = offsets[0], rowBytes = width * (bits / 8);
		for (int k = 0; k < offsets.length; k++) {
			if (offsets[k] != next || counts[k] != Math.min(rows, height - k * rows) * rowBytes) return;
			next += counts[k];
		}
		if (offsets[0] < 8 || next > length) return;
		pixelsAt = offsets[0];
		long[] v = new long[ParallelReadNative.TIFF_FIELDS];
		v[ParallelReadNative.TIFF_WIDTH] = width;
		v[ParallelReadNative.TIFF_HEIGHT] = height;
		v[ParallelReadNative.TIFF_SLICES] = v[ParallelReadNative.TIFF_DIRECTORIES] = 1;
		v[ParallelReadNative.TIFF_BITS] = bits;
		v[ParallelReadNative.TIFF_SAMPLES] = v[ParallelReadNative.TIFF_SAMPLE_FORMAT] = v[ParallelReadNative.TIFF_COMPRESSION] = 1;
		v[ParallelReadNative.TIFF_STRIP_SIZE] = rows;
		v[ParallelReadNative.TIFF_DATA_OFFSET] = -1;
		info = v;
	}

	/** The n SHORT or LONG values of the entry at e of the directory d, or null. */
	private long[] values(ByteBuffer d, int e, int type, int n, long length) throws IOException {
		if (n < 1 || n > MOST_VALUES || type != 3 && type != 4) return null;
		int each = type == 3 ? 2 : 4, at = e + 8;
		if (n * each > 4) {
			d = bytes(d.getInt(at) & 0xffffffffL, n * each, length);
			at = 0;
			if (d == null) return null;
		}
		long[] v = new long[n];
		for (int k = 0; k < n; k++) v[k] = type == 3 ? d.getShort(at + 2 * k) & 0xffff : d.getInt(at + 4 * k) & 0xffffffffL;
		return v;
	}

	/**
	 * Whether libtiff only keeps this tag, or drops it if its value is damaged:
	 * a page's kind, names, place, number and resolution, makers, programs,
	 * people and dates, ImageJ's and Micro-Manager's metadata, and the numbers
	 * anybody may use. (What ImageJ makes of them is its decoder's.)
	 */
	private static boolean isAside(int tag) {
		switch (tag) {
			case 254: case 269: case 271: case 272: case 282: case 283: case 285: case 286: case 287: case 296: case 297:
			case 305: case 306: case 315: case 316: case 33432: case 50838: case 50839: case 51123:
				return true;
			default:
				return tag >= 65000;
		}
	}

	/**
	 * The plain file's one plane, a byte[] or short[] in a new array.
	 *
	 * @throws IOException as {@link #read}
	 */
	Object[] readPlane() throws IOException {
		long n = info[ParallelReadNative.TIFF_WIDTH] * info[ParallelReadNative.TIFF_HEIGHT];
		Object[] planes = info[ParallelReadNative.TIFF_BITS] == 8 ? HeapFit.bytePlanes(1, n) : HeapFit.shortPlanes(1, n);
		boolean isRead = false;
		try {
			read(planes[0]);
			isRead = true;
		}
		finally {
			if (!isRead) HeapFit.forget(planes);
		}
		return planes;
	}

	/**
	 * Reads the plain file's pixels into plane, a byte[] or short[] of its size.
	 *
	 * @throws IOException if the file has become shorter, or the calling
	 * thread is interrupted (Java then closes the file)
	 */
	void read(Object plane) throws IOException {
		boolean bytes = plane instanceof byte[];
		int n = bytes ? ((byte[]) plane).length : ((short[]) plane).length, each = bytes ? 1 : 2;
		int piece = (int) Math.min(PIECE, (long) n * each);
		ByteBuffer b = BUFFER.get();
		if (b == null || b.capacity() < piece) BUFFER.set(b = ByteBuffer.allocateDirect(piece));
		b.order(order);
		// (not beside a read of ImageJ's decoder: on Windows both move the file's one position)
		synchronized (file) {
			FileChannel channel = file.getChannel();
			for (int k = 0; k < n;) {
				b.clear();
				b.limit(Math.min(b.capacity() / each, n - k) * each);
				long at = pixelsAt + (long) k * each;
				while (b.hasRemaining())
					if (channel.read(b, at + b.position()) < 0) throw new IOException("The file has become shorter");
				b.flip();
				int got = b.remaining() / each;
				if (bytes) b.get((byte[]) plane, k, got);
				else b.asShortBuffer().get((short[]) plane, k, got);
				k += got;
			}
		}
		images.incrementAndGet();
	}
}
