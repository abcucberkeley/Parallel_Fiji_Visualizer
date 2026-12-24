package edu.abc.berkeley;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import ij.IJ;
import ij.ImagePlus;
import ij.ImageStack;
import ij.io.FileInfo;
import ij.io.FileOpener;
import ij.plugin.ParallelFolderOpener;
import ij.process.FloatProcessor;
import ij.process.ShortProcessor;

/**
 * Runs what opens a folder once, on the start-up thread, so that Java has it
 * loaded when the user opens the first one (4 files of 128 KB then open in 7
 * to 9 ms instead of 36 to 41, on 8 cores of one Linux node). It reads a tiny TIFF,
 * which it writes to the folder the native libraries were unpacked to and
 * deletes at once.
 * <p>
 * Nobody is to notice: it stays below ImagePlus and the folder opener, as
 * ImageJ numbers its images and the opener shows its progress, changes
 * ImageJ's error messages and the like, and what fails here is not said.
 */
final class WarmUp {
	/** The file, there for a few milliseconds. */
	static final String FILE = "start-up.tif";
	/** For tests: called with the file just before it is written. */
	static volatile Consumer<File> writesForTests = null;

	/** Once per Java: each window opened starts the start-up thread. */
	private static final AtomicBoolean ran = new AtomicBoolean();

	private WarmUp() {}

	/** For the start-up thread, once the native libraries are loaded. */
	static void run() {
		try {
			// (a file's description would be shown in the Log)
			if (IJ.debugMode || ran.getAndSet(true)) return;
			for (Class<?> c : new Class<?>[] { ParallelFolderOpener.class, ImagePlus.class, Opening.class }) Class.forName(c.getName());
			// Loaded only: some look up ImageJ's settings when they are first used
			for (String c : new String[] { "ij.CompositeImage", "ij.ParallelVirtualStack", "ij.VirtualStack", "edu.abc.berkeley.FolderPlanes", "edu.abc.berkeley.EarlyFolder", "ij.gui.Overlay", "ij.gui.Roi", "ij.measure.Calibration",
				"ij.plugin.FileInfoVirtualStack", "ij.plugin.HyperStackConverter", "ij.plugin.frame.Recorder", "ij.util.DicomTools" })
				Class.forName(c, false, WarmUp.class.getClassLoader());
			names();
			displayRanges();
			files();
		}
		catch (Throwable e) {
			// the first folder loads it, as without this
		}
	}

	/** The names of a folder's files. */
	private static void names() {
		String[] names = new String[8];
		for (int i = 0; i < names.length; i++) names[i] = "Cam" + (i % 2 == 0 ? "A" : "B") + "_ch0_Iter_000" + i / 2 + "_488nm_0x_0y_0z_000" + i / 2 + "t.tif";
		names = SeriesLayout.sortNumerically(names);
		SeriesLayout.detect(names);
		SeriesLayout.distinguishingNames(names);
	}

	/** ImageJ's search for a plane's display range, until Java has compiled it: every file's image makes one. */
	private static void displayRanges() throws ClassNotFoundException {
		// First: Java drops what it compiled for these classes when a subclass is loaded
		for (Class<?> c : new Class<?>[] { FastDrawing.Shorts.class, FastDrawing.Floats.class }) Class.forName(c.getName(), false, c.getClassLoader());
		int side = 256;
		short[] s = rangePixels(side * side);
		float[] f = new float[s.length];
		for (int i = 0; i < s.length; i++) f[i] = s[i] & 0xffff;
		for (int k = 0; k < 20; k++) {
			new ShortProcessor(side, side, s, null).getMin();
			new FloatProcessor(side, side, f, null).getMin();
		}
	}

	/**
	 * Pixels of which a few are lower than all before, a few higher: Java drops
	 * what it compiled at a branch it has not seen taken. As few as in an image:
	 * with many it compiles the search for branches that nothing foretells, and
	 * every 16-bit plane's then takes up to 3 times as long until Fiji is quit.
	 */
	static short[] rangePixels(int n) {
		short[] s = new short[n];
		for (int i = 0; i < n; i++) s[i] = (short) (32768 + (i % 4096 == 0 ? -i / 3 : i % 4096 == 1 ? i / 3 : 0));
		return s;
	}

	private static void files() throws IOException {
		File dir = NativeLibraries.unpackedTo;
		// (planes allocated with the heap nearly full would have it collected)
		Runtime rt = Runtime.getRuntime();
		if (dir == null || rt.totalMemory() - rt.freeMemory() > rt.maxMemory() / 2) return;
		File f = new File(dir, FILE);
		// Asked for first: Fiji may be quit while the file is there
		f.deleteOnExit();
		Consumer<File> test = writesForTests;
		if (test != null) test.accept(f);
		// Fails if it is there: the libraries map the files they read, and a
		// mapped file that is cut short ends Java
		Files.createFile(f.toPath());
		try {
			Files.write(f.toPath(), tiff(), StandardOpenOption.WRITE);
			FolderListing listing = FolderListing.of(dir.getPath());
			if (listing != null) listing.withoutSubfolders();
			String[] files = new String[4];
			Arrays.fill(files, FILE);
			FolderPrefetch.rehearse(dir.getPath(), files);
		}
		finally {
			f.delete();
		}
	}

	/** Reads the file as PRT does, up to the image: as the plain file it is, and before that as any other. */
	static void read(String path) {
		TiffImage tiff = TiffImage.open(path);
		HeapFit.forget(tiff.read(0, tiff.planes()));
		Object[] planes;
		FileInfo fi;
		try (SmallTiff file = SmallTiff.open(path)) {
			if (file == null) return; // (a name Java may take for another file)
			planes = TiffImage.of(path, file).read(file, "");
			HeapFit.forget(planes);
			fi = ImageJDescription.read(path, tiff.directories(), file.file)[0];
		}
		catch (IOException e) {
			throw new RuntimeException(e);
		}
		FileOpener fo = new FileOpener(null);
		ImageStack stack = FastPlanes.stack(tiff.width, tiff.height, fo.createColorModel(fi));
		stack.addSlice(null, planes[0]);
		stack.getProcessor(1).getMin();
		fo.decodeDescriptionString(fi);
	}

	/** An ImageJ TIFF of one plane of 32 x 32 16-bit pixels. */
	static byte[] tiff() {
		int side = 32, bytes = 2 * side * side;
		byte[] description = "ImageJ=1.54f\nunit=um\n\0".getBytes(StandardCharsets.US_ASCII);
		int entries = 10, descriptionAt = 8 + 2 + 12 * entries + 4, pixelsAt = descriptionAt + description.length;
		ByteBuffer b = ByteBuffer.allocate(pixelsAt + bytes).order(ByteOrder.LITTLE_ENDIAN);
		b.put((byte) 'I').put((byte) 'I').putShort((short) 42).putInt(8).putShort((short) entries);
		// width, height, bits, no compression, black is zero, description, strip, samples, rows a strip, bytes of the strip
		int[][] tags = { { 256, 4, 1, side }, { 257, 4, 1, side }, { 258, 3, 1, 16 }, { 259, 3, 1, 1 }, { 262, 3, 1, 1 }, { 270, 2, description.length, descriptionAt },
			{ 273, 4, 1, pixelsAt }, { 277, 3, 1, 1 }, { 278, 4, 1, side }, { 279, 4, 1, bytes } };
		for (int[] t : tags) b.putShort((short) t[0]).putShort((short) t[1]).putInt(t[2]).putInt(t[3]);
		b.putInt(0).put(description);
		return b.array();
	}
}
