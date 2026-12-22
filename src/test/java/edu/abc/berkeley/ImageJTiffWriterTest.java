package edu.abc.berkeley;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.junit.Assume.assumeNoException;
import static org.junit.Assume.assumeTrue;

import java.awt.AWTError;
import java.awt.Color;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.lang.management.BufferPoolMXBean;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.util.function.Supplier;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import ij.CompositeImage;
import ij.ImagePlus;
import ij.ImageStack;
import ij.Prefs;
import ij.VirtualStack;
import ij.gui.Overlay;
import ij.gui.OvalRoi;
import ij.gui.Plot;
import ij.gui.PointRoi;
import ij.gui.Roi;
import ij.gui.RoiListener;
import ij.io.FileInfo;
import ij.io.FileSaver;
import ij.measure.Calibration;
import ij.process.ByteProcessor;
import ij.process.ColorProcessor;
import ij.process.FHT;
import ij.process.FloatProcessor;
import ij.process.ImageProcessor;
import ij.process.LUT;
import ij.process.ShortProcessor;

/**
 * The TIFFs written with ImageJ's encoder and the plugin's threads are byte for
 * byte those of ImageJ's FileSaver, leave the image as it does, and fail as it
 * does. Needs no natives.
 */
public class ImageJTiffWriterTest {

	@Rule
	public TemporaryFolder tmp = new TemporaryFolder();

	private boolean intel;

	@Before
	public void everySize() {
		intel = Prefs.intelByteOrder;
		ImageJTiffWriter.minBytes = 0;
		// (one core: FileSaver writes everything)
		assumeTrue(Runtime.getRuntime().availableProcessors() > 1);
		assertTrue("the writer does not write what this ImageJ's FileSaver writes", ImageJTiffWriter.writesAsFileSaver());
	}

	@After
	public void defaults() {
		Prefs.intelByteOrder = intel;
		ImageJTiffWriter.minBytes = ImageJTiffWriter.MIN_BYTES;
		ImageJTiffWriter.losesWritersForTests.set(0);
		assertEquals("threads left", 0, writers());
	}

	private static int writers() {
		int n = 0;
		for (Thread t : Thread.getAllStackTraces().keySet()) if (t.getName().equals("PFV TIFF write") && t.isAlive()) n++;
		return n;
	}

	/** Plane n of the type (8, 16, 32 or 24 bits), every bit of the pixels used, NaNs and infinities among the floats. */
	private static ImageProcessor plane(int bits, int w, int h, int n) {
		int[] v = new int[w * h];
		int x = 12345 + 7919 * n;
		for (int i = 0; i < v.length; i++) {
			x = x * 1103515245 + 12345;
			v[i] = x ^ x >>> 15;
		}
		if (bits == 24) return new ColorProcessor(w, h, v);
		if (bits == 32) {
			float[] f = new float[v.length];
			for (int i = 0; i < f.length; i++) f[i] = Float.intBitsToFloat(v[i]);
			return new FloatProcessor(w, h, f, null);
		}
		if (bits == 16) {
			short[] s = new short[v.length];
			for (int i = 0; i < s.length; i++) s[i] = (short) v[i];
			return new ShortProcessor(w, h, s, null);
		}
		byte[] b = new byte[v.length];
		for (int i = 0; i < b.length; i++) b[i] = (byte) v[i];
		return new ByteProcessor(w, h, b);
	}

	private static ImagePlus image(int bits, int w, int h, int n) {
		if (n == 1) return new ImagePlus("image", plane(bits, w, h, 0));
		ImageStack stack = new ImageStack(w, h);
		for (int i = 0; i < n; i++) stack.addSlice(i % 3 == 0 ? "label \u00b5 " + i : null, plane(bits, w, h, i));
		return new ImagePlus("image", stack);
	}

	/** A virtual stack (ImageJ's class) of imp's planes, which fails to give plane failAt (0: never). */
	private static ImagePlus virtual(ImagePlus imp, int failAt, Runnable atPlane2) {
		ImageStack stack = new VirtualStack(imp.getWidth(), imp.getHeight(), null, null) {
			@Override
			public int getSize() {
				return imp.getStackSize();
			}

			@Override
			public int getBitDepth() {
				return imp.getBitDepth();
			}

			@Override
			public String getSliceLabel(int n) {
				return imp.getStack().getSliceLabel(n);
			}

			@Override
			public ImageProcessor getProcessor(int n) {
				if (n == failAt) throw new IllegalStateException("plane " + n + " fails on purpose");
				if (n == 2 && atPlane2 != null) atPlane2.run();
				return imp.getStack().getProcessor(n).duplicate();
			}
		};
		return new ImagePlus("virtual", stack);
	}

	/** imp saved by FileSaver and by the plugin (here: by its threads, or else by FileSaver too): the same bytes, and the image left the same. */
	private void assertAsFileSaver(String what, ImagePlus imp, boolean here) throws IOException {
		assertAsFileSaver(what, imp, here, "theirs.tif", "ours.tif");
	}

	private void assertAsFileSaver(String what, ImagePlus imp, boolean here, String theirName, String ourName) throws IOException {
		File theirs = new File(tmp.getRoot(), theirName), ours = new File(tmp.getRoot(), ourName);
		String title = imp.getTitle();
		FileInfo info = imp.getOriginalFileInfo();
		Object stack = imp.getStack().isVirtual() ? imp.getStack() : null;
		imp.changes = true;
		assertTrue(what + ": FileSaver", new FileSaver(imp).saveAsTiff(theirs.getPath()));
		boolean changes = imp.changes;
		imp.changes = true;
		int saves = ImageJTiffWriter.saves;
		assertTrue(what, ImageJTiffWriter.saveAsTiff(imp, ours.getPath()));
		assertEquals(what + ": saved with the plugin's threads", here ? 1 : 0, ImageJTiffWriter.saves - saves);
		assertSameBytes(what, theirs, ours);
		assertEquals(what + ": changes", changes, imp.changes);
		assertEquals(what + ": title", title, imp.getTitle());
		assertSame(what + ": the original FileInfo", info, imp.getOriginalFileInfo());
		if (stack != null) assertSame(what + ": the stack", stack, imp.getStack());
		assertTrue(theirs.delete() && ours.delete());
	}

	private static void assertSameBytes(String what, File expected, File actual) throws IOException {
		assertEquals(what + ": length", expected.length(), actual.length());
		try (InputStream a = new BufferedInputStream(Files.newInputStream(expected.toPath()), 1 << 20);
			InputStream b = new BufferedInputStream(Files.newInputStream(actual.toPath()), 1 << 20)) {
			byte[] x = new byte[1 << 20], y = new byte[1 << 20];
			for (long at = 0;; at += x.length) {
				int n = read(a, x), m = read(b, y);
				assertEquals(n, m);
				if (!java.util.Arrays.equals(x, y)) assertArrayEquals(what + ": the MiB from byte " + at, x, y);
				if (n < x.length) return;
			}
		}
	}

	private static int read(InputStream in, byte[] to) throws IOException {
		int n = 0;
		for (int k; n < to.length && (k = in.read(to, n, to.length - n)) > 0;) n += k;
		return n;
	}

	@Test
	public void planesAndStacksOfEveryType() throws Exception {
		for (boolean little : new boolean[] { false, true }) {
			Prefs.intelByteOrder = little;
			for (int bits : new int[] { 8, 16, 32, 24 })
				for (int n : new int[] { 1, 2, 3, 60 }) {
					String what = bits + " bits, " + n + " planes" + (little ? ", little endian" : "");
					ImagePlus imp = image(bits, 37, 23, n);
					assertAsFileSaver(what, imp, true);
					if (n > 1) assertAsFileSaver(what + ", virtual", virtual(imp, 0, null), true);
				}
		}
	}

	/** Planes of several pieces, pieces that end inside planes, and pieces of many planes. */
	@Test
	public void planesLargerAndSmallerThanAPiece() throws Exception {
		for (int bits : new int[] { 8, 16, 32, 24 }) {
			assertAsFileSaver(bits + " bits, a large plane", image(bits, 3001, 3001, 1), true);
			ImagePlus large = image(bits, 3001, 2999, 3);
			assertAsFileSaver(bits + " bits, large planes", large, true);
			assertAsFileSaver(bits + " bits, large virtual planes", virtual(large, 0, null), true);
			int pieces = ImageJTiffWriter.pieces;
			assertAsFileSaver(bits + " bits, small planes", image(bits, 301, 211, 200), true);
			// (the last plane is ImageJ's own)
			long bytes = 199L * 301 * 211 * (bits / 8);
			assertEquals("pieces of small planes", (bytes + (8 << 20) - 1) / (8 << 20), ImageJTiffWriter.pieces - pieces, bits == 24 ? 1 : 0);
		}
	}

	@Test
	public void whatImageJSavesBesideThePixels() throws Exception {
		for (int bits : new int[] { 8, 16, 32, 24 })
			for (int n : new int[] { 1, 12 }) {
				ImagePlus imp = image(bits, 40, 30, n);
				imp.setProperty("Info", "line 1\nline 2 \u00e9\u4e2d");
				imp.setProp("key", "value \u00fc");
				Calibration cal = imp.getCalibration();
				cal.pixelWidth = 0.108;
				cal.pixelHeight = 0.109;
				cal.pixelDepth = 0.3;
				cal.setUnit("\u00b5m");
				cal.setZUnit("nm");
				cal.frameInterval = 2.5;
				cal.xOrigin = 3;
				cal.fps = 7;
				Overlay overlay = new Overlay(new OvalRoi(3, 4, 10, 8));
				overlay.add(new PointRoi(5, 6));
				imp.setOverlay(overlay);
				imp.setRoi(new Roi(2, 3, 9, 7));
				if (bits != 24) {
					imp.getProcessor().setLut(LUT.createLutFromColor(Color.CYAN));
					imp.setDisplayRange(3, 99);
				}
				assertAsFileSaver(bits + " bits, " + n + " planes with everything", imp, true);
				imp.setHideOverlay(true);
				imp.getProcessor().invertLut();
				assertAsFileSaver(bits + " bits, " + n + " planes, inverted", imp, true);
			}
	}

	@Test
	public void hyperstacksAndComposites() throws Exception {
		for (int bits : new int[] { 8, 16, 32, 24 }) {
			ImagePlus imp = image(bits, 31, 17, 2 * 3 * 4);
			imp.setDimensions(2, 3, 4);
			imp.setOpenAsHyperStack(true);
			assertAsFileSaver(bits + " bits, hyperstack", imp, true);
			if (bits == 24) continue;
			for (int mode : new int[] { CompositeImage.COMPOSITE, CompositeImage.COLOR, CompositeImage.GRAYSCALE }) {
				CompositeImage ci = new CompositeImage(imp, mode);
				ci.setChannelLut(LUT.createLutFromColor(Color.ORANGE), 2);
				ci.setPosition(2, 1, 1);
				ci.setDisplayRange(5, 77);
				assertAsFileSaver(bits + " bits, composite, mode " + mode, ci, true);
			}
			ImagePlus virtual = virtual(imp, 0, null);
			virtual.setDimensions(2, 3, 4);
			assertAsFileSaver(bits + " bits, virtual composite", new CompositeImage(virtual, CompositeImage.COMPOSITE), true);
		}
	}

	@Test
	public void signedAndCalibratedPixels() throws Exception {
		for (int n : new int[] { 1, 5 }) {
			ImagePlus signed = image(16, 20, 10, n);
			signed.getCalibration().setSigned16BitCalibration();
			assertAsFileSaver("signed 16 bits", signed, true);
			ImagePlus density = image(8, 20, 10, n);
			density.getCalibration().setFunction(Calibration.STRAIGHT_LINE, new double[] { 1, 0.5 }, "OD");
			assertAsFileSaver("a calibrated 8-bit image", density, true);
		}
	}

	@Test
	public void namesWithOtherCharacters() throws Exception {
		assumeTrue("the system's file names cannot hold these", java.nio.charset.Charset.forName(System.getProperty("sun.jnu.encoding", "US-ASCII"))
			.newEncoder().canEncode("\u00e9"));
		ImagePlus imp = image(16, 20, 10, 4);
		imp.setTitle("caf\u00e9 \u4e2d.tif");
		assertAsFileSaver("a name of other characters", imp, true, "theirs \u00e9.tif", "ours \u00e9.tif");
	}

	/** An image opened from an ImageJ TIFF, saved with the window's button's code: as before. */
	@Test
	public void theSaveButtonSavesImageJsImagesHere() throws Exception {
		ImagePlus imp = image(16, 50, 40, 9);
		FileInfo info = new FileInfo();
		info.description = "ImageJ=1.54f\nimages=9\n";
		imp.setFileInfo(info);
		File theirs = new File(tmp.getRoot(), "theirs.tif"), ours = new File(tmp.getRoot(), "ours.tif");
		new FileSaver(imp).saveAsTiff(theirs.getPath());
		// (over a longer file that is there)
		Files.write(ours.toPath(), new byte[200000]);
		int saves = ImageJTiffWriter.saves;
		PWT.write(imp, ours.getPath());
		assertEquals(1, ImageJTiffWriter.saves - saves);
		assertSameBytes("the button's save", theirs, ours);
	}

	/** A virtual stack (ImageJ's class) of imp's planes that hands out arrays arrays in turn, each filled anew. */
	private static ImagePlus reusing(ImagePlus imp, int arrays) {
		ImageProcessor[] pool = new ImageProcessor[arrays];
		for (int i = 0; i < arrays; i++) pool[i] = imp.getStack().getProcessor(1).duplicate();
		int[] turn = { 0 };
		return new ImagePlus("reusing", new VirtualStack(imp.getWidth(), imp.getHeight(), null, null) {
			@Override
			public int getSize() {
				return imp.getStackSize();
			}

			@Override
			public int getBitDepth() {
				return imp.getBitDepth();
			}

			@Override
			public ImageProcessor getProcessor(int n) {
				ImageProcessor ip = pool[turn[0]++ % arrays];
				System.arraycopy(imp.getStack().getPixels(n), 0, ip.getPixels(), 0, getWidth() * getHeight());
				return ip;
			}
		});
	}

	/** A plane that waits to be written is not the array the stack fills with the next one. */
	@Test
	public void stacksThatReuseTheirArrays() throws Exception {
		for (int bits : new int[] { 16, 24 })
			for (int[] size : new int[][] { { 200, 30 }, { 1200, 12 }, { 2100, 5 } }) {
				ImagePlus imp = image(bits, size[0], size[0], size[1]);
				for (int arrays : new int[] { 1, 2, 3 })
					assertAsFileSaver(bits + " bits, " + size[0] + " x " + size[0] + ", " + arrays + " arrays", reusing(imp, arrays), true);
			}
	}

	/** Where the writer cannot be tried, FileSaver saves, asked once and without a message of a file the user does not know. */
	@Test
	public void aTemporaryFolderWithoutRoom() throws Exception {
		ImagePlus imp = image(16, 20, 10, 4);
		File file = new File(tmp.getRoot(), "a.tif");
		int saves = ImageJTiffWriter.saves;
		try {
			ImageJTiffWriter.forgetTrial();
			ImageJTiffWriter.trialFolder = new File(tmp.getRoot(), "none");
			assertEquals("", messages(() -> ImageJTiffWriter.saveAsTiff(imp, file.getPath()), true));
			// (it could be tried now, but is not at every save)
			ImageJTiffWriter.trialFolder = null;
			assertEquals("", messages(() -> ImageJTiffWriter.saveAsTiff(imp, file.getPath()), true));
			assertEquals(saves, ImageJTiffWriter.saves);
		}
		finally {
			ImageJTiffWriter.trialFolder = null;
			ImageJTiffWriter.forgetTrial();
		}
		assertTrue(ImageJTiffWriter.writesAsFileSaver());
	}

	/** The heap full while the writer is tried: FileSaver saves that image, and the writer is tried again for the next. */
	@Test
	public void aFullHeapIsNoAnswer() {
		ImagePlus imp = image(16, 20, 10, 4);
		File file = new File(tmp.getRoot(), "a.tif");
		int saves = ImageJTiffWriter.saves;
		ImageJTiffWriter.forgetTrial();
		ImageJTiffWriter.trialRunsShortForTests = true;
		try {
			assertTrue(ImageJTiffWriter.saveAsTiff(imp, file.getPath()));
			assertEquals(saves, ImageJTiffWriter.saves);
		}
		finally {
			ImageJTiffWriter.trialRunsShortForTests = false;
		}
		assertTrue(ImageJTiffWriter.saveAsTiff(imp, file.getPath()));
		assertEquals(saves + 1, ImageJTiffWriter.saves);
	}

	/** Trying the writer tells no ROI listener of its images. */
	@Test
	public void theTrialIsNoSelectionOfTheUsers() {
		int[] told = { 0 };
		RoiListener listener = (imp, id) -> told[0]++;
		Roi.addRoiListener(listener);
		try {
			ImageJTiffWriter.forgetTrial();
			assertTrue(ImageJTiffWriter.writesAsFileSaver());
		}
		finally {
			Roi.removeRoiListener(listener);
		}
		assertEquals(0, told[0]);
	}

	/** Small images, and what FileSaver treats in its own way, are left to it. */
	@Test
	public void whatIsLeftToFileSaver() throws Exception {
		ImageJTiffWriter.minBytes = 20 * 10 * 2 * 4 + 1;
		assertAsFileSaver("a small image", image(16, 20, 10, 4), false);
		ImageJTiffWriter.minBytes--;
		assertAsFileSaver("an image of the least size", image(16, 20, 10, 4), true);
		ImageJTiffWriter.minBytes = 0;
		ImagePlus fft = image(8, 32, 32, 1);
		fft.setProperty("FHT", new FHT(plane(8, 32, 32, 1)));
		assertAsFileSaver("an FFT", fft, false, "FFT of theirs.tif", "FFT of ours.tif");
		ImagePlus rgb48 = image(16, 20, 10, 3);
		rgb48.getStack().setSliceLabel("Red", 1);
		rgb48.setDimensions(3, 1, 1);
		CompositeImage ci = new CompositeImage(rgb48, CompositeImage.COMPOSITE);
		assertEquals(FileInfo.RGB48, ci.getFileInfo().fileType);
		assertAsFileSaver("a 48-bit RGB image", ci, false);
	}

	@Test
	public void plotsAreLeftToFileSaver() throws Exception {
		ImagePlus imp = null;
		try {
			Plot plot = new Plot("plot", "x", "y");
			plot.add("line", new double[] { 1, 2, 3 }, new double[] { 3, 1, 2 });
			imp = plot.getImagePlus();
		}
		catch (AWTError | NoClassDefFoundError e) {
			assumeNoException("a plot is drawn with the display, which cannot be reached", e);
		}
		assertAsFileSaver("a plot", imp, false);
	}

	// ---- Failures ---------------------------------------------------------

	/** What save prints (ImageJ prints its messages when it has no window), and its result. */
	private static String messages(Supplier<Boolean> save, boolean saved) {
		PrintStream out = System.out, err = System.err;
		ByteArrayOutputStream said = new ByteArrayOutputStream();
		PrintStream to = new PrintStream(said, true);
		System.setOut(to);
		System.setErr(to);
		try {
			assertEquals("saved", saved, save.get());
		}
		finally {
			System.setOut(out);
			System.setErr(err);
		}
		return said.toString();
	}

	private static void assertFailsAsFileSaver(String what, ImagePlus imp, String path) {
		imp.changes = true;
		int saves = ImageJTiffWriter.saves;
		String theirs = messages(() -> new FileSaver(imp).saveAsTiff(path), false);
		String ours = messages(() -> ImageJTiffWriter.saveAsTiff(imp, path), false);
		assertTrue(what + ": " + theirs, theirs.contains("FileSaver") || theirs.contains("File saving error") || theirs.contains("cannot be saved"));
		assertEquals(what, theirs, ours);
		assertEquals(saves, ImageJTiffWriter.saves);
		assertTrue(what + ": changes", imp.changes);
		assertEquals(what + ": threads left", 0, writers());
	}

	@Test
	public void failedSavesSayWhatFileSaverSays() throws Exception {
		// (small and large: a failure in the first write and in a later one, of one plane and of a stack)
		for (int[] a : new int[][] { { 16, 20, 1 }, { 16, 20, 5 }, { 24, 1200, 15 }, { 16, 4000, 1 } }) {
			ImagePlus imp = image(a[0], a[1], a[1], a[2]);
			assertFailsAsFileSaver("no such folder", imp, new File(tmp.getRoot(), "none" + File.separator + "a.tif").getPath());
			assertFailsAsFileSaver("a folder of that name", imp, tmp.getRoot().getPath());
			// Linux's device that is always full
			if (new File("/dev/full").exists()) assertFailsAsFileSaver("a full disk", imp, "/dev/full");
		}
		ImagePlus virtual = virtual(image(16, 20, 10, 5), 0, null);
		FileInfo info = new FileInfo();
		info.directory = tmp.getRoot().getPath() + File.separator;
		info.fileName = "own.tif";
		virtual.setFileInfo(info);
		Files.write(new File(tmp.getRoot(), "own.tif").toPath(), new byte[9]);
		assertFailsAsFileSaver("a virtual stack over its own file", virtual, info.directory + info.fileName);
		assertEquals("its file", 9, new File(tmp.getRoot(), "own.tif").length());
	}

	/** A plane that cannot be read fails the save with the stack's error, and leaves no file and no thread. */
	@Test
	public void aFailedReadLeavesNoFile() throws Exception {
		ImagePlus imp = image(16, 600, 500, 40);
		FileInfo info = new FileInfo();
		info.description = "ImageJ=1.54f\n";
		// (plane 1 is read when the image is made)
		for (int failAt : new int[] { 2, 30, 40 }) {
			ImagePlus virtual = virtual(imp, failAt, null);
			virtual.setFileInfo(info);
			File file = new File(tmp.getRoot(), "failed.tif");
			try {
				PWT.write(virtual, file.getPath());
				fail("plane " + failAt + " did not fail the save");
			}
			catch (IllegalStateException e) {
				assertEquals("plane " + failAt + " fails on purpose", e.getMessage());
			}
			assertFalse("the incomplete file", file.exists());
			assertEquals("threads left", 0, writers());
		}
	}

	/** As FileSaver's, a save goes on when its thread is interrupted (which it stays), or its image closed. */
	@Test
	public void interruptedAndClosedImagesAreSaved() throws Exception {
		ImagePlus imp = image(16, 1500, 1500, 12);
		File theirs = new File(tmp.getRoot(), "theirs.tif"), ours = new File(tmp.getRoot(), "ours.tif");
		new FileSaver(imp).saveAsTiff(theirs.getPath());
		ImagePlus virtual = virtual(imp, 0, () -> Thread.currentThread().interrupt());
		assertTrue(ImageJTiffWriter.saveAsTiff(virtual, ours.getPath()));
		assertTrue("the interrupt is kept", Thread.interrupted());
		assertSameBytes("interrupted", theirs, ours);
		ImagePlus[] closed = { null };
		closed[0] = virtual(imp, 0, () -> closed[0].close());
		assertTrue(ImageJTiffWriter.saveAsTiff(closed[0], ours.getPath()));
		assertSameBytes("closed", theirs, ours);
	}

	/** Bytes of the buffers Java holds outside its heap now. */
	private static long directBytes() {
		for (BufferPoolMXBean pool : ManagementFactory.getPlatformMXBeans(BufferPoolMXBean.class))
			if (pool.getName().equals("direct")) return pool.getMemoryUsed();
		return 0;
	}

	/** The threads' buffers are freed with the save, not when Java next happens to collect. */
	@Test
	public void theBuffersAreFreed() throws Exception {
		ImagePlus imp = image(16, 300, 200, 5);
		ImagePlus failing = virtual(imp, 3, null);
		File file = new File(tmp.getRoot(), "a.tif");
		long before = directBytes();
		for (int i = 0; i < 20; i++) {
			assertTrue(ImageJTiffWriter.saveAsTiff(imp, file.getPath()));
			try {
				ImageJTiffWriter.saveAsTiff(failing, file.getPath());
				fail("the save did not fail");
			}
			catch (IllegalStateException e) {
				// as it should
			}
		}
		assertTrue("bytes held after 40 saves: " + (directBytes() - before), directBytes() - before < 32 << 20);
	}

	/**
	 * Over 4 GB ImageJ writes the first plane's directory only. Two files of
	 * 4.6 GB in the temporary folder: run with -Dpfv.testBigFiles=true.
	 */
	@Test
	public void filesOver4GB() throws Exception {
		assumeTrue(Boolean.getBoolean("pfv.testBigFiles"));
		for (int bits : new int[] { 16, 24 }) {
			int w = 4096, h = 4096;
			ImageStack stack = new ImageStack(w, h);
			ImageProcessor a = plane(bits, w, h, 1), b = plane(bits, w, h, 2);
			for (long bytes = 0; bytes < 4_600_000_000L; bytes += (long) w * h * (bits / 8)) stack.addSlice(stack.getSize() % 2 == 0 ? a : b);
			assertAsFileSaver(bits + " bits, over 4 GB", new ImagePlus("big", stack), true);
		}
	}

	/** One writing thread, or every one, ends without its last lines, as with the heap full: the save fails, says why and leaves no file, for a stack in memory, a virtual one and a plane. */
	@Test(timeout = 60000)
	public void aLostWriterFailsTheSave() throws Exception {
		assertTrue(ImageJTiffWriter.writesAsFileSaver());
		ImagePlus stack = image(24, 300, 300, 100);
		File file = new File(tmp.getRoot(), "lost.tif");
		for (ImagePlus imp : new ImagePlus[] { stack, reusing(stack, 1), image(24, 300, 300, 1) }) for (int lost : new int[] { 1, 1000 }) {
			ImageJTiffWriter.losesWritersForTests.set(lost);
			try {
				String told = messages(() -> ImageJTiffWriter.saveAsTiff(imp, file.getPath()), false);
				assertTrue(told, told.contains("ended early"));
				file.delete();
				ImageJTiffWriter.losesWritersForTests.set(lost);
				messages(() -> {
					try {
						PWT.write(imp, file.getPath());
						return true;
					}
					catch (RuntimeException e) {
						return false;
					}
				}, false);
				assertFalse("an incomplete file is left", file.exists());
			}
			finally {
				ImageJTiffWriter.losesWritersForTests.set(0);
			}
		}
	}
}
