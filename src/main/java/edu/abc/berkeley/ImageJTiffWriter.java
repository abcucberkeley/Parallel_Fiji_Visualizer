package edu.abc.berkeley;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.Set;

import ij.CompositeImage;
import ij.IJ;
import ij.ImagePlus;
import ij.ImageStack;
import ij.ParallelVirtualStack;
import ij.VirtualStack;
import ij.gui.Overlay;
import ij.gui.Plot;
import ij.gui.Roi;
import ij.io.FileInfo;
import ij.io.FileSaver;
import ij.io.RoiEncoder;
import ij.io.TiffEncoder;
import ij.process.ByteProcessor;
import ij.process.ColorProcessor;
import ij.process.FloatProcessor;
import ij.process.ImageProcessor;
import ij.process.LUT;
import ij.process.ShortProcessor;

/**
 * ImageJ's Save As Tiff (FileSaver.saveAsTiff) with the pixels converted on
 * several threads: ImageJ converts and writes them on one. The file is byte
 * for byte the one FileSaver writes. ImageJ's own TiffEncoder writes all of it
 * but the pixels (header, directories, description, labels, overlay, LUTs), so
 * that a later ImageJ keeps its own format; only the pixels it would convert
 * go through a few threads, each converting a piece of the file and then
 * writing it when its turn comes. (More than one writer to a file at a time
 * was slower on network storage: they wait for the file's lock.)
 *
 * What it takes over from FileSaver is the filling of the FileInfo, its
 * message when a write fails, and clearing the image's changes flag. Whatever
 * is not certain to come out the same goes to FileSaver itself (see covered),
 * all of it if this ImageJ's FileSaver turns out to write something else (see
 * writesAsFileSaver).
 */
final class ImageJTiffWriter {

	/** Threads that convert and, in turn, write; 8 gained nothing over 4 */
	private static final int THREADS = 4;
	/** The bytes of a piece, and of each thread's buffer */
	private static final int PIECE_BYTES = 8 << 20;
	/** The most bytes of a virtual stack's planes that wait to be written while the next is read */
	private static final long VIRTUAL_PENDING_BYTES = 256L << 20;

	/**
	 * Images of fewer bytes are left to FileSaver. Up to 16 MB the threads took
	 * longer than it, from 64 MB on up to 0.05 s less, from 256 MB on 0.1 s and
	 * more; but the first save here also tries the writer (see
	 * writesAsFileSaver), for 0.3 s. (Settable for tests.)
	 */
	static final long MIN_BYTES = 512L << 20;
	static volatile long minBytes = MIN_BYTES;
	/** For tests: the saves written here rather than by FileSaver, and the pieces they were written in. */
	static volatile int saves, pieces;

	private ImageJTiffWriter() {
	}

	/** Saves imp as new FileSaver(imp).saveAsTiff(path) does: false after a failure it has shown a message for. */
	static boolean saveAsTiff(ImagePlus imp, String path) {
		FileInfo fi = covered(imp, path);
		if (fi == null || !writesAsFileSaver()) return new FileSaver(imp).saveAsTiff(path);
		if (!write(imp, fi, path)) return false;
		saves++;
		return true;
	}

	// --- What is written here -------------------------------------------

	/** The fields of ImageJ's FileInfo (1.54f to 1.54p) */
	private static final Set<String> KNOWN_FIELDS = new HashSet<>(Arrays.asList("fileFormat", "fileType", "fileName", "directory",
		"url", "width", "height", "offset", "nImages", "gapBetweenImages", "whiteIsZero", "intelByteOrder", "compression",
		"stripOffsets", "stripLengths", "rowsPerStrip", "lutSize", "reds", "greens", "blues", "pixels", "debugInfo",
		"sliceLabels", "info", "inputStream", "virtualStack", "sliceNumber", "pixelWidth", "pixelHeight", "pixelDepth", "unit",
		"calibrationFunction", "coefficients", "valueUnit", "frameInterval", "description", "longOffset", "longGap",
		"metaDataTypes", "metaData", "displayRanges", "channelLuts", "plot", "roi", "overlay", "samplesPerPixel",
		"openNextDir", "openNextName", "properties", "imageSaved"));

	/**
	 * Whether FileInfo, through which FileSaver gives TiffEncoder all it
	 * writes, has no field that a later ImageJ has added: FileSaver might set
	 * it, and the file then hold something that would be missing here.
	 */
	static boolean fileInfoIsKnown() {
		for (Field f : FileInfo.class.getFields())
			if (!Modifier.isStatic(f.getModifiers()) && !KNOWN_FIELDS.contains(f.getName())) return false;
		return true;
	}

	/** Bytes of a pixel in the file, or 0 for a type left to ImageJ (its 48-bit RGB interleaves three planes). */
	private static int fileBytes(int fileType) {
		switch (fileType) {
			case FileInfo.GRAY8: case FileInfo.COLOR8: return 1;
			case FileInfo.GRAY16_UNSIGNED: case FileInfo.GRAY16_SIGNED: return 2;
			case FileInfo.RGB: return 3;
			case FileInfo.GRAY32_FLOAT: return 4;
			default: return 0;
		}
	}

	/** Bytes of a pixel in an ImageJ plane of the type: an int for RGB. */
	private static int heapBytes(int fileType) {
		return fileType == FileInfo.RGB ? 4 : fileBytes(fileType);
	}

	/** Whether p is the array ImageJ's writer expects of a plane of pixels pixels of the type. */
	private static boolean isPlane(Object p, int fileType, long pixels) {
		int b = fileBytes(fileType);
		boolean typed = b == 1 ? p instanceof byte[] : b == 2 ? p instanceof short[] : b == 3 ? p instanceof int[] : p instanceof float[];
		return typed && Array.getLength(p) >= pixels;
	}

	/** The FileInfo to save imp from, or null if FileSaver is to save it. */
	private static FileInfo covered(ImagePlus imp, String path) {
		if (Runtime.getRuntime().availableProcessors() < 2) return null;
		FileInfo fi = imp.getFileInfo();
		long pixels = (long) fi.width * fi.height, planeBytes = pixels * fileBytes(fi.fileType);
		if (planeBytes <= 0 || planeBytes > Integer.MAX_VALUE || fi.nImages < 1 || planeBytes * fi.nImages < minBytes) return null;
		// (FileSaver saves something else than the pixels shown, or more)
		if (imp.getProperty("FHT") != null || imp.getProperty(Plot.PROPERTY_KEY) != null) return null;
		if (fi.nImages == 1) return isPlane(fi.pixels, fi.fileType, pixels) ? fi : null;
		ImageStack stack = imp.getStack();
		if (stack.isVirtual()) {
			if (!(stack instanceof VirtualStack)) return null;
			// (FileSaver refuses to save it over its own file, with its message)
			FileInfo ofi = imp.getOriginalFileInfo();
			return ofi != null && path.equals(ofi.directory + ofi.fileName) ? null : fi;
		}
		if (!(fi.pixels instanceof Object[]) || ((Object[]) fi.pixels).length < fi.nImages) return null;
		for (int i = 0; i < fi.nImages; i++)
			if (!isPlane(((Object[]) fi.pixels)[i], fi.fileType, pixels)) return null;
		return fi;
	}

	// --- The save ---------------------------------------------------------

	/** Fills fi as FileSaver's saveAsTiff (one plane) and saveAsTiffStack do. */
	private static void fill(FileInfo fi, ImagePlus imp) {
		FileSaver saver = new FileSaver(imp);
		fi.info = imp.getInfoProperty();
		if (fi.nImages == 1) {
			String label = imp.hasImageStack() ? imp.getStack().getSliceLabel(1) : null;
			if (label != null) fi.sliceLabels = new String[] { label };
		}
		else if (imp.getStack().isVirtual()) {
			String[] labels = null;
			ImageStack stack = imp.getStack();
			for (int i = 1; i <= stack.getSize(); i++) {
				String label = stack.getSliceLabel(i);
				if (i == 1 && label == null) break;
				if (labels == null) labels = new String[stack.getSize()];
				labels[i - 1] = label;
			}
			fi.sliceLabels = labels;
		}
		else fi.sliceLabels = imp.getStack().getSliceLabels();
		fi.description = saver.getDescriptionString();
		fi.roi = RoiEncoder.saveAsByteArray(imp.getRoi());
		fi.overlay = FileSaver.getOverlay(imp);
		fi.properties = imp.getPropertiesAsArray();
		if (fi.nImages > 1 && imp.isComposite()) saver.saveDisplayRangesAndLuts(imp, fi);
	}

	private static boolean write(ImagePlus imp, FileInfo fi, String path) {
		fill(fi, imp);
		boolean stack = fi.nImages > 1;
		Object pixels = stack && imp.getStack().isVirtual() ? imp.getStack() : fi.pixels;
		TiffEncoder encoder = new TiffEncoder(fi);
		if (fi.offset <= 0) return new FileSaver(imp).saveAsTiff(path);   // (metadata of 2 GB)
		// The threads and buffers come before the file, which opening it empties
		Pipe pipe;
		try {
			pipe = new Pipe(fi);
		}
		catch (OutOfMemoryError e) {
			return new FileSaver(imp).saveAsTiff(path);
		}
		FileOutputStream file = null;
		try {
			try {
				file = new FileOutputStream(path);
			}
			catch (IOException e) {
				// (fails there in the same way, with ImageJ's message)
				return new FileSaver(imp).saveAsTiff(path);
			}
			pipe.to(file.getChannel());
			Output out = new Output(file, fi, pipe, stack ? null : pixels);
			if (stack) fi.virtualStack = new Planes(fi, pixels, pipe, out);
			encoder.write(out);
			out.flush();
			file.close();
		}
		catch (IOException | WriteFailed e) {
			showErrorMessage(stack ? "saveAsTiffStack" : "saveAsTiff", path, e instanceof WriteFailed ? ((WriteFailed) e).getCause() : (IOException) e);
			return false;
		}
		finally {
			// (its threads write to the file, those of a save that failed too)
			pipe.close();
			if (file != null) try {
				file.close();
			}
			catch (IOException e) {
				// (as in FileSaver: what failed first has been reported)
			}
		}
		imp.changes = false;
		return true;
	}

	/** FileSaver's message. */
	private static void showErrorMessage(String title, String path, IOException e) {
		String msg = String.valueOf(e.getMessage());
		if (msg.length() > 100) msg = msg.substring(0, 100);
		IJ.error("FileSaver." + title, "File saving error (IOException):\n   \"" + msg + "\"" + " \n   " + path);
		IJ.showProgress(1.0);
	}

	/** An IOException on its way through ImageJ's writer, whose stacks cannot throw one. */
	private static final class WriteFailed extends RuntimeException {
		private static final long serialVersionUID = 1L;

		WriteFailed(IOException cause) {
			super(cause);
		}

		@Override
		public synchronized IOException getCause() {
			return (IOException) super.getCause();
		}
	}

	/**
	 * What TiffEncoder writes to. An image of one plane has no stack to ask for
	 * it: its pixels are written once the encoder is where they begin
	 * (fi.offset). ImageJ's writer comes next and is then left nothing to do:
	 * it takes the plane's size from fi, which says 0 x 0 (the encoder writes
	 * nothing after a single plane).
	 */
	private static final class Output extends OutputStream {
		private final FileOutputStream file;
		private final FileInfo fi;
		private final Pipe pipe;
		private Object plane;
		private final byte[] buffer = new byte[32768];
		private int held = 0;
		/** Bytes the encoder has written, those of the pixels only if ImageJ wrote them */
		long position = 0;

		Output(FileOutputStream file, FileInfo fi, Pipe pipe, Object plane) {
			this.file = file;
			this.fi = fi;
			this.pipe = pipe;
			this.plane = plane;
		}

		@Override
		public void write(int b) throws IOException {
			if (held == buffer.length) flush();
			buffer[held++] = (byte) b;
			wrote(1);
		}

		@Override
		public void write(byte[] b, int off, int len) throws IOException {
			if (len > buffer.length - held) flush();
			if (len > buffer.length) file.write(b, off, len);
			else {
				System.arraycopy(b, off, buffer, held, len);
				held += len;
			}
			wrote(len);
		}

		private void wrote(int n) throws IOException {
			position += n;
			if (plane == null || position != fi.offset) return;
			flush();
			Object p = plane;
			plane = null;
			int pixels = fi.width * fi.height, step = Math.max(1, (int) (PIECE_BYTES / fileBytes(fi.fileType)));
			// (as ImageJ, which shows the progress of planes from 25 MB on)
			boolean show = (long) pixels * fileBytes(fi.fileType) >= 26214400;
			// (by what was added: a plane may have nearly as many pixels as an int counts)
			for (int from = 0, k; from < pixels; from += k) {
				k = Math.min(step, pixels - from);
				pipe.add(p, from, k);
				if (show) IJ.showProgress((from + (double) k) / pixels);
			}
			pipe.finish();
			fi.width = fi.height = 0;
		}

		@Override
		public void flush() throws IOException {
			if (held > 0) file.write(buffer, 0, held);
			held = 0;
		}
	}

	/**
	 * The stack ImageJ's writer writes. It asks for one plane after another,
	 * showing its status and progress: each is given to the threads, and ImageJ
	 * gets a plane of no pixels to write (fi, where it looks up the size, says
	 * 0 x 0). The last plane it writes itself, once the threads are done: fi
	 * then has the size again that the directories after the pixels need.
	 */
	private static final class Planes extends VirtualStack {
		private final FileInfo fi;
		private final int width, height;
		private final Object[] planes;
		private final VirtualStack virtual;
		private final boolean reuses;
		private final Pipe pipe;
		private final Output out;
		private final ImageProcessor nothing;

		Planes(FileInfo fi, Object pixels, Pipe pipe, Output out) {
			this.fi = fi;
			this.pipe = pipe;
			this.out = out;
			width = fi.width;
			height = fi.height;
			virtual = pixels instanceof VirtualStack ? (VirtualStack) pixels : null;
			// What waits to be written while the next plane is read must be a
			// copy if the stack may fill the same array for it
			reuses = virtual != null && !ParallelVirtualStack.givesOwnArrays(virtual);
			planes = virtual == null ? (Object[]) pixels : null;
			nothing = processor(1, 1, null);
		}

		private ImageProcessor processor(int w, int h, Object p) {
			switch (fileBytes(fi.fileType)) {
				case 1: return p == null ? new ByteProcessor(w, h) : new ByteProcessor(w, h, (byte[]) p);
				case 2: return p == null ? new ShortProcessor(w, h) : new ShortProcessor(w, h, (short[]) p, null);
				case 3: return p == null ? new ColorProcessor(w, h) : new ColorProcessor(w, h, (int[]) p);
				default: return p == null ? new FloatProcessor(w, h) : new FloatProcessor(w, h, (float[]) p, null);
			}
		}

		@Override
		public int getSize() {
			return fi.nImages;
		}

		@Override
		public ImageProcessor getProcessor(int n) {
			try {
				if (n == 1) {
					if (out.position != fi.offset) throw new IllegalStateException("ImageJ's TIFF encoder began the pixels at "
						+ out.position + ", not at " + fi.offset);
					out.flush();
				}
				ImageProcessor ip = null;
				Object p;
				// (the stack's plane and its copy)
				long bytes = (long) width * height * heapBytes(fi.fileType) * (reuses ? 2 : 1);
				if (virtual != null) {
					pipe.awaitRoom(bytes);
					ip = virtual.getProcessor(n);
					p = ip.getPixels();
					if (!isPlane(p, fi.fileType, (long) width * height)) throw new IllegalStateException("Plane " + n
						+ " of the image is not " + (long) width * height + " pixels of the image's type");
				}
				else p = planes[n - 1];
				if (n < fi.nImages) {
					boolean copied = reuses && bytes <= pipe.pendingLimit;
					pipe.add(copied ? copy(p) : p, 0, width * height);
					// (nothing would be read beside a plane this big: written before the next is asked for, it needs no copy)
					if (reuses && !copied) pipe.finish();
					fi.width = fi.height = 0;
					return nothing;
				}
				pipe.finish();
				fi.width = width;
				fi.height = height;
				return ip != null ? ip : processor(width, height, exact(p));
			}
			catch (IOException e) {
				throw new WriteFailed(e);
			}
		}

		/** (a processor refuses an array of more pixels than its size, which ImageJ's writer takes) */
		private Object exact(Object p) {
			return Array.getLength(p) == width * height ? p : copy(p);
		}

		private Object copy(Object p) {
			int pixels = width * height;
			Object q = Array.newInstance(p.getClass().getComponentType(), pixels);
			System.arraycopy(p, 0, q, 0, pixels);
			return q;
		}
	}

	/** Pixels that follow each other in the file: parts of planes. */
	private static final class Piece {
		long number;
		long bytes;
		List<Object> planes = new ArrayList<>(1);
		final List<int[]> ranges = new ArrayList<>(1);
	}

	/** For tests: so many writing threads end without a word once they have taken a piece. */
	static final AtomicInteger losesWritersForTests = new AtomicInteger();
	/** How long a wait of one thread for another lasts, in ms, before it looks whether that one is alive. */
	private static final long LOOK_MILLIS = 500;

	/** The threads: each takes the next piece, converts it to its buffer, waits for its turn and writes it. */
	private static final class Pipe implements AutoCloseable {
		private final int type, pixelBytes;
		private final ByteOrder order;
		private final ByteBuffer[] buffers;
		private final Thread[] threads;
		private final long pendingLimit = Math.min(VIRTUAL_PENDING_BYTES, Runtime.getRuntime().maxMemory() / 32);
		private Piece filling;
		private FileChannel channel;
		// (guarded by this pipe's lock)
		private final ArrayDeque<Piece> queue = new ArrayDeque<>();
		private long added = 0, written = 0, pendingBytes = 0;
		private Throwable failure;
		private boolean closing = false;
		/** The save's thread */
		private final Thread saver = Thread.currentThread();

		Pipe(FileInfo fi) {
			type = fi.fileType;
			pixelBytes = fileBytes(type);
			order = fi.intelByteOrder ? ByteOrder.LITTLE_ENDIAN : ByteOrder.BIG_ENDIAN;
			int n = Math.min(THREADS, Runtime.getRuntime().availableProcessors());
			buffers = new ByteBuffer[n];
			threads = new Thread[n];
			boolean started = false;
			try {
				for (int i = 0; i < n; i++) buffers[i] = ByteBuffer.allocateDirect(PIECE_BYTES);
				for (int i = 0; i < n; i++) {
					final ByteBuffer buffer = buffers[i];
					Thread t = new Thread(() -> work(buffer), "PFV TIFF write");
					t.setDaemon(true);
					t.start();
					threads[i] = t;
				}
				started = true;
			}
			finally {
				if (!started) close();
			}
		}

		synchronized void to(FileChannel channel) {
			this.channel = channel;
		}

		/** Pixels [from, from + count) of a plane are next in the file. Waits while the threads have enough to do. */
		void add(Object plane, int from, int count) throws IOException {
			final int most = PIECE_BYTES / pixelBytes;
			for (int done = 0; done < count;) {
				if (filling == null) filling = new Piece();
				int k = (int) Math.min(count - done, most - filling.bytes / pixelBytes);
				filling.planes.add(plane);
				filling.ranges.add(new int[] { from + done, k });
				filling.bytes += (long) k * pixelBytes;
				done += k;
				if (filling.bytes / pixelBytes == most) send();
			}
			// (a virtual stack's big plane is not held by a piece that waits for the next plane)
			if ((long) count * pixelBytes >= PIECE_BYTES / 2) send();
		}

		private void send() throws IOException {
			if (filling == null) return;
			synchronized (this) {
				awaitUntil(() -> queue.size() < threads.length);
				filling.number = added++;
				pendingBytes += filling.bytes / pixelBytes * heapBytes(type);
				queue.add(filling);
				notifyAll();
			}
			filling = null;
		}

		/** Waits until a virtual stack's plane of bytes bytes may be read beside those still to be written. */
		synchronized void awaitRoom(long bytes) throws IOException {
			awaitUntil(() -> pendingBytes == 0 || pendingBytes + bytes <= pendingLimit);
		}

		/** Waits until all that was added is written. */
		void finish() throws IOException {
			send();
			synchronized (this) {
				awaitUntil(() -> written == added);
			}
		}

		/**
		 * Waits (called with the lock) for a state of the pipe, or throws what
		 * failed in it. As FileSaver, a save goes on when interrupted. With the
		 * heap full Java can end a thread without its last lines ("failed
		 * reallocation of scalar replaced objects"), and the piece it had is
		 * never written: the save has failed.
		 */
		private void awaitUntil(java.util.function.BooleanSupplier state) throws IOException {
			boolean interrupted = false;
			try {
				while (failure == null && !state.getAsBoolean()) {
					for (Thread t : threads) if (!t.isAlive()) failure = new IOException("A writing thread ended early (Fiji's memory may have run short)");
					if (failure != null) {
						notifyAll();
						break;
					}
					try {
						wait(LOOK_MILLIS);
					}
					catch (InterruptedException e) {
						interrupted = true;
					}
				}
			}
			finally {
				if (interrupted) Thread.currentThread().interrupt();
			}
			if (failure instanceof IOException) throw (IOException) failure;
			if (failure instanceof Error) throw (Error) failure;
			if (failure != null) throw (RuntimeException) failure;
		}

		private void work(ByteBuffer buffer) {
			byte[] rgb = pixelBytes == 3 ? new byte[3 << 14] : null;
			try {
				for (Piece p; (p = take()) != null;) {
					if (losesWritersForTests.get() > 0 && losesWritersForTests.getAndDecrement() > 0) return;
					buffer.clear();
					for (int i = 0; i < p.planes.size(); i++) convert(p.planes.get(i), p.ranges.get(i)[0], p.ranges.get(i)[1], buffer, rgb);
					// (a virtual stack's planes are garbage from here on)
					p.planes = null;
					buffer.flip();
					FileChannel to;
					synchronized (this) {
						while (written != p.number && failure == null && !closing && saver.isAlive()) wait(LOOK_MILLIS);
						if (written != p.number || failure != null || closing) return;
						to = channel;
					}
					while (buffer.hasRemaining()) to.write(buffer);
					synchronized (this) {
						written++;
						pieces++;
						pendingBytes -= p.bytes / pixelBytes * heapBytes(type);
						notifyAll();
					}
				}
			}
			catch (Throwable e) {
				synchronized (this) {
					if (failure == null) failure = e instanceof InterruptedException ? new IOException("The save was interrupted") : e;
					notifyAll();
				}
			}
		}

		private synchronized Piece take() throws InterruptedException {
			while (queue.isEmpty() && failure == null && !closing && saver.isAlive()) wait(LOOK_MILLIS);
			if (queue.isEmpty() || failure != null || closing) return null;
			Piece p = queue.remove();
			notifyAll();
			return p;
		}

		/** Appends pixels [from, from + count) of a plane to buffer as ImageJ's ImageWriter writes them. */
		private void convert(Object plane, int from, int count, ByteBuffer buffer, byte[] rgb) {
			int at = buffer.position();
			buffer.order(order);
			switch (pixelBytes) {
				case 1:
					buffer.put((byte[]) plane, from, count);
					return;
				case 2:
					buffer.asShortBuffer().put((short[]) plane, from, count);
					break;
				case 4:
					buffer.asFloatBuffer().put((float[]) plane, from, count);
					break;
				default:
					int[] p = (int[]) plane;
					for (int i = from; i < from + count;) {
						int j = 0;
						for (int end = Math.min(from + count, i + rgb.length / 3); i < end; i++) {
							int v = p[i];
							rgb[j++] = (byte) (v >> 16);
							rgb[j++] = (byte) (v >> 8);
							rgb[j++] = (byte) v;
						}
						buffer.put(rgb, 0, j);
					}
					return;
			}
			buffer.position(at + count * pixelBytes);
		}

		/** Ends the threads (what is not written yet is dropped), waits for them, and frees their buffers. */
		@Override
		public void close() {
			synchronized (this) {
				closing = true;
				notifyAll();
			}
			boolean interrupted = false;
			for (Thread t : threads) {
				while (t != null && t.isAlive()) {
					try {
						t.join();
					}
					catch (InterruptedException e) {
						interrupted = true;
					}
				}
			}
			for (int i = 0; i < buffers.length; i++) {
				if (buffers[i] != null) free(buffers[i]);
				buffers[i] = null;
			}
			if (interrupted) Thread.currentThread().interrupt();
		}
	}

	/**
	 * Frees a buffer no thread uses any more. Java frees them itself only when
	 * it next collects, which saves in memory seldom make it do: many saves
	 * would hold many buffers. Where Java does not let it, it is left to that.
	 */
	private static void free(ByteBuffer buffer) {
		try {
			Class<?> unsafe = Class.forName("sun.misc.Unsafe");
			Method clean;
			try {
				clean = unsafe.getMethod("invokeCleaner", ByteBuffer.class);
			}
			catch (NoSuchMethodException e) {
				// Java 8
				Method cleaner = Class.forName("sun.nio.ch.DirectBuffer").getMethod("cleaner");
				Object c = cleaner.invoke(buffer);
				c.getClass().getMethod("clean").invoke(c);
				return;
			}
			Field the = unsafe.getDeclaredField("theUnsafe");
			the.setAccessible(true);
			clean.invoke(the.get(null), buffer);
		}
		catch (ReflectiveOperationException | RuntimeException e) {
			// left to the garbage collector
		}
	}

	// --- Whether it writes what this ImageJ's FileSaver writes ---------------

	private static Boolean asFileSaver;
	/** Bytes that must fit in the temporary folder, more than the samples' files */
	private static final int TRIAL_BYTES = 100000;
	/** For tests: the folder to try the writer in, or null for the temporary folder. */
	static File trialFolder;

	/** For tests: the heap is full while the writer is tried. */
	static volatile boolean trialRunsShortForTests = false;

	/** For tests: tries the writer again at the next save. */
	static synchronized void forgetTrial() {
		asFileSaver = null;
	}

	/**
	 * Whether files written here are FileSaver's, tried once a session with
	 * small images that have all that FileSaver saves with an image: a later
	 * ImageJ may save more than was known here, or write pixels in another way.
	 * Where they cannot be written (a full temporary folder), FileSaver saves
	 * the session's images, and nothing is said: its message would name a file
	 * the user knows nothing of, so whether there is room is tried first.
	 */
	static synchronized boolean writesAsFileSaver() {
		if (asFileSaver != null) return asFileSaver;
		File theirs = null, ours = null;
		try {
			boolean same = fileInfoIsKnown();
			if (same) {
				if (trialRunsShortForTests) throw new OutOfMemoryError("for tests");
				theirs = File.createTempFile("pfv", ".tif", trialFolder);
				ours = File.createTempFile("pfv", ".tif", trialFolder);
				Files.write(theirs.toPath(), new byte[TRIAL_BYTES]);
				Files.write(theirs.toPath(), new byte[0]);
			}
			for (ImagePlus imp : same ? samples() : new ImagePlus[0]) {
				same = same && new FileSaver(imp).saveAsTiff(theirs.getPath()) && write(imp, imp.getFileInfo(), ours.getPath())
					&& Arrays.equals(Files.readAllBytes(theirs.toPath()), Files.readAllBytes(ours.toPath()));
			}
			asFileSaver = same;
		}
		catch (OutOfMemoryError e) {
			// (says nothing of ImageJ's writer: tried again at the next save)
			return false;
		}
		catch (IOException | RuntimeException | LinkageError e) {
			asFileSaver = false;
		}
		finally {
			if (theirs != null) theirs.delete();
			if (ours != null) ours.delete();
		}
		return asFileSaver;
	}

	// (numbered in turn: a folder's readers may be making images meanwhile)
	private static ImagePlus sample(ImageStack stack) {
		return FolderPrefetch.newImage(() -> new ImagePlus("sample", stack));
	}

	private static ImagePlus sample(ImageProcessor ip) {
		return FolderPrefetch.newImage(() -> new ImagePlus("sample", ip));
	}

	/** An image of each type, with what ImageJ saves beside the pixels. */
	private static ImagePlus[] samples() {
		final int w = 7, h = 5;
		ImageStack gray8 = new ImageStack(w, h), gray16 = new ImageStack(w, h), gray32 = new ImageStack(w, h), rgb = new ImageStack(w, h);
		for (int n = 0; n < 4; n++) {
			ImageProcessor b = new ByteProcessor(w, h), s = new ShortProcessor(w, h), f = new FloatProcessor(w, h), c = new ColorProcessor(w, h);
			for (int i = 0; i < w * h; i++) {
				b.set(i, 7 * i + n);
				s.set(i, 1801 * i + n);
				f.setf(i, i * 1.37f - n);
				c.set(i, 0xff000000 | 470001 * i + n);
			}
			gray8.addSlice("a" + n, b);
			gray16.addSlice("b" + n, s);
			gray32.addSlice(f);
			rgb.addSlice("c" + n, c);
		}
		ImagePlus hyper = sample(gray16);
		hyper.setDimensions(2, 1, 2);
		CompositeImage composite = (CompositeImage) FolderPrefetch.newImage(() -> new CompositeImage(hyper, CompositeImage.COLOR));
		composite.setChannelLut(LUT.createLutFromColor(java.awt.Color.ORANGE), 1);
		composite.setOpenAsHyperStack(true);
		ImagePlus[] all = { sample(gray8), composite, sample(gray32), sample(rgb), sample(gray8.getProcessor(1).duplicate()),
			sample(rgb.getProcessor(1).duplicate()) };
		for (ImagePlus imp : all) {
			imp.setProperty("Info", "sample\u00b5");
			imp.setProp("key", "value");
			imp.getCalibration().pixelWidth = 0.25;
			imp.getCalibration().pixelHeight = 0.5;
			imp.getCalibration().setUnit("um");
			imp.getCalibration().frameInterval = 1.5;
			Overlay overlay = new Overlay(new Roi(1, 1, 3, 2));
			overlay.add(new Roi(2, 2, 2, 2));
			imp.setOverlay(overlay);
			imp.setRoi(new Roi(1, 2, 3, 2) {
				@Override
				public void notifyListeners(int id) {
					// (no selection of the user's: ROI listeners are not told of it)
				}
			});
		}
		return all;
	}
}
