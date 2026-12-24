package edu.abc.berkeley;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;

import org.junit.After;
import org.junit.Assume;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import ij.CompositeImage;
import ij.IJ;
import ij.ImagePlus;
import ij.ImageStack;
import ij.io.FileSaver;
import ij.measure.Calibration;
import ij.plugin.ParallelFolderOpener;
import ij.process.ByteProcessor;
import ij.process.ColorProcessor;
import ij.process.FloatProcessor;
import ij.process.ImageProcessor;
import ij.process.ShortProcessor;

/**
 * Opening a folder's files several at a time must give exactly what opening
 * them one at a time gives: every pixel, the dimensions, slice labels,
 * calibration, display range and composite mode, the files that are skipped,
 * and the error when one cannot be opened.
 */
public class FolderPrefetchTest {

	private static final int W = 40, H = 30;

	@Rule
	public TemporaryFolder tmp = new TemporaryFolder();

	@BeforeClass
	public static void nativesRequired() {
		Natives.required();
	}

	@After
	public void chosenBySize() {
		System.clearProperty(FolderPrefetch.READERS_PROPERTY);
		FolderPrefetch.losesForTests = null;
		FolderPrefetch.readsForTests = null;
		FolderPrefetch.noThreadsForTests = false;
		FolderPrefetch.macDiskForTests = null;
		FolderPrefetch.lookEvery = 1000;
		Thread.setDefaultUncaughtExceptionHandler(handler);
	}

	private final Thread.UncaughtExceptionHandler handler = Thread.getDefaultUncaughtExceptionHandler();

	private static ImagePlus open(File dir, int readers) {
		System.setProperty(FolderPrefetch.READERS_PROPERTY, Integer.toString(readers));
		try {
			return ParallelFolderOpener.open(dir.getPath(), "", null);
		}
		finally {
			System.clearProperty(FolderPrefetch.READERS_PROPERTY);
		}
	}

	/** The folder opened one file at a time, then with 2, 3 and 8 files at once: all the same. */
	private static ImagePlus assertSameEveryWay(File dir) {
		ImagePlus one = open(dir, 1);
		assertNotNull("the folder did not open", one);
		for (int readers : new int[] { 2, 3, 8 })
			assertSameImage(readers + " readers", one, open(dir, readers));
		return one;
	}

	static void assertSameImage(String what, ImagePlus a, ImagePlus b) {
		assertNotNull(what + ": no image", b);
		assertEquals(what + ": title", a.getTitle(), b.getTitle());
		assertEquals(what + ": width", a.getWidth(), b.getWidth());
		assertEquals(what + ": height", a.getHeight(), b.getHeight());
		assertEquals(what + ": channels", a.getNChannels(), b.getNChannels());
		assertEquals(what + ": slices", a.getNSlices(), b.getNSlices());
		assertEquals(what + ": frames", a.getNFrames(), b.getNFrames());
		assertEquals(what + ": type", a.getType(), b.getType());
		assertEquals(what + ": composite", a.isComposite(), b.isComposite());
		if (a.isComposite()) assertEquals(what + ": mode", ((CompositeImage) a).getMode(), ((CompositeImage) b).getMode());
		assertEquals(what + ": display min", a.getDisplayRangeMin(), b.getDisplayRangeMin(), 0);
		assertEquals(what + ": display max", a.getDisplayRangeMax(), b.getDisplayRangeMax(), 0);
		Calibration ca = a.getCalibration(), cb = b.getCalibration();
		assertEquals(what + ": pixel width", ca.pixelWidth, cb.pixelWidth, 0);
		assertEquals(what + ": pixel height", ca.pixelHeight, cb.pixelHeight, 0);
		assertEquals(what + ": pixel depth", ca.pixelDepth, cb.pixelDepth, 0);
		assertEquals(what + ": unit", ca.getUnit(), cb.getUnit());
		assertEquals(what + ": calibration function", ca.getFunction(), cb.getFunction());
		ImageStack sa = a.getStack(), sb = b.getStack();
		assertEquals(what + ": planes", sa.getSize(), sb.getSize());
		for (int n = 1; n <= sa.getSize(); n++) {
			assertEquals(what + ": label " + n, sa.getSliceLabel(n), sb.getSliceLabel(n));
			Object pa = sa.getPixels(n), pb = sb.getPixels(n);
			if (pa instanceof byte[]) assertArrayEquals(what + ": plane " + n, (byte[]) pa, (byte[]) pb);
			else if (pa instanceof short[]) assertArrayEquals(what + ": plane " + n, (short[]) pa, (short[]) pb);
			else if (pa instanceof int[]) assertArrayEquals(what + ": plane " + n, (int[]) pa, (int[]) pb);
			else assertArrayEquals(what + ": plane " + n, (float[]) pa, (float[]) pb, 0f);
		}
	}

	/** Every pixel of every file different, so a file read into the wrong place shows. */
	private static void fill(ImageProcessor ip, int file, int slice) {
		for (int i = 0; i < W * H; i++) ip.setf(i, (file * 97 + slice * 31 + i) % (ip instanceof ByteProcessor ? 256 : 30000));
	}

	private static short[][] shortSlices(int file, int z) {
		short[][] s = new short[z][W * H];
		for (int k = 0; k < z; k++)
			for (int i = 0; i < W * H; i++) s[k][i] = (short) ((file * 1009 + k * 131 + i) % 30000);
		return s;
	}

	@Test
	public void channelsAndTimePointsOpenTheSame() throws Exception {
		File dir = tmp.newFolder("series");
		String[][] cams = { { "CamA", "488nm" }, { "CamB", "560nm" } };
		ParallelWriteNative writer = new ParallelWriteNative();
		int f = 0;
		for (int t = 0; t < 4; t++)
			for (int c = 0; c < 2; c++)
				writer.parallelWriteTiff(new File(dir, String.format(
					"Scan_Iter_%04d_%s_ch0_CAM1_stack0000_%s_0000000msec_0000000000msecAbs_000x_000y_000z_0000t.tif",
					t, cams[c][0], cams[c][1])).getPath(), shortSlices(f++, 3), W, H, 3, 16);
		ImagePlus imp = assertSameEveryWay(dir);
		assertEquals(2, imp.getNChannels());
		assertEquals(4, imp.getNFrames());
	}

	@Test
	public void manySmallStacksOpenTheSame() throws Exception {
		File dir = tmp.newFolder("many");
		ParallelWriteNative writer = new ParallelWriteNative();
		for (int f = 0; f < 60; f++)
			writer.parallelWriteTiff(new File(dir, String.format("img_%03d.tif", f)).getPath(), shortSlices(f, 1 + f % 3), W, H, 1 + f % 3, 16);
		assertEquals(20 * 1 + 20 * 2 + 20 * 3, assertSameEveryWay(dir).getStackSize());
	}

	/** ImageJ's own TIFFs (classic, with ImageJ's description): calibration and display range. */
	@Test
	public void imageJTiffsOpenTheSame() throws Exception {
		for (String kind : new String[] { "8-bit", "32-bit", "RGB" }) {
			File dir = tmp.newFolder(kind);
			for (int f = 0; f < 12; f++) {
				ImageProcessor ip = kind.equals("8-bit") ? new ByteProcessor(W, H) : kind.equals("32-bit") ? new FloatProcessor(W, H) : null;
				if (ip != null) fill(ip, f, 0);
				else {
					int[] px = new int[W * H];
					for (int i = 0; i < px.length; i++) px[i] = 0xFF000000 | ((f * 7 + i) % 256) << 16 | (i % 256) << 8 | (f * 13) % 256;
					ip = new ColorProcessor(W, H, px);
				}
				ImagePlus imp = new ImagePlus("f" + f, ip);
				Calibration cal = imp.getCalibration();
				cal.pixelWidth = 0.104;
				cal.pixelHeight = 0.104;
				cal.setUnit("micron");
				assertTrue(new FileSaver(imp).saveAsTiff(new File(dir, String.format("%s_%02d.tif", kind, f)).getPath()));
			}
			ImagePlus imp = assertSameEveryWay(dir);
			assertEquals(kind, 12, imp.getStackSize());
			assertEquals(kind, "micron", imp.getCalibration().getUnit());
		}
	}

	/**
	 * Single-plane 16-bit files, each of its own range: the readers find each
	 * file's display range, and the folder's is still that of all its pixels.
	 */
	@Test
	public void sixteenBitPlanesKeepTheirDisplayRange() throws Exception {
		File dir = tmp.newFolder("planes16");
		ParallelWriteNative writer = new ParallelWriteNative();
		int min = Integer.MAX_VALUE, max = Integer.MIN_VALUE;
		for (int f = 0; f < 24; f++) {
			short[][] s = new short[1][W * H];
			int low = 100 + 997 * f, span = 50 + 211 * (f % 7);
			for (int i = 0; i < W * H; i++) {
				int v = low + (i * 37 + f) % span;
				s[0][i] = (short) v;
				min = Math.min(min, v);
				max = Math.max(max, v);
			}
			writer.parallelWriteTiff(new File(dir, String.format("plane_%02d.tif", f)).getPath(), s, W, H, 1, 16);
		}
		ImagePlus imp = assertSameEveryWay(dir);
		assertEquals(24, imp.getStackSize());
		assertEquals(min, imp.getDisplayRangeMin(), 0);
		assertEquals(max, imp.getDisplayRangeMax(), 0);
	}

	/**
	 * ImageJ's single-plane 16-bit and float TIFFs, each saved with a display
	 * range of its own (and a calibration): the same folder for every reader count.
	 */
	@Test
	public void planesWithTheirOwnDisplayRangesOpenTheSame() throws Exception {
		for (String kind : new String[] { "16-bit", "32-bit" }) {
			File dir = tmp.newFolder("ranges" + kind);
			boolean shorts = kind.equals("16-bit");
			for (int f = 0; f < 16; f++) {
				ImageProcessor ip = shorts ? new ShortProcessor(W, H) : new FloatProcessor(W, H);
				for (int i = 0; i < W * H; i++)
					ip.setf(i, shorts ? 200 + 503 * f + (i * 13) % (40 + 17 * f) : -2.5f * f + 0.01f * ((i * 7 + f) % 900));
				ip.resetMinAndMax();
				// Every second file shows a narrower range than its pixels, so one read from the file shows
				double lo = ip.getMin(), hi = ip.getMax();
				if (f % 2 == 1) ip.setMinAndMax(lo + (hi - lo) / 4, hi - (hi - lo) / 4);
				ImagePlus imp = new ImagePlus("p" + f, ip);
				Calibration cal = imp.getCalibration();
				cal.pixelWidth = 0.108;
				cal.pixelHeight = 0.108;
				cal.pixelDepth = 0.3;
				cal.setUnit("micron");
				assertTrue(new FileSaver(imp).saveAsTiff(new File(dir, String.format("p_%02d.tif", f)).getPath()));
			}
			ImagePlus imp = assertSameEveryWay(dir);
			assertEquals(kind, 16, imp.getStackSize());
			assertEquals(kind, "micron", imp.getCalibration().getUnit());
			// The TIFF holds the pixel size as a fraction, so it reads back close to what was saved
			assertEquals(kind, 0.108, imp.getCalibration().pixelWidth, 1e-6);
		}
	}

	/**
	 * A file that opens as a virtual stack for want of memory gives the folder
	 * the same planes, slice labels and display range as one in memory: one of
	 * the files, and all of them.
	 */
	@Test
	public void filesThatOpenVirtualGiveTheSameFolder() throws Exception {
		for (String kind : new String[] { "plain", "labels", "single", "labelled single", "signed", "other type", "channels", "color", "rgb", "zarr" }) {
			File dir = tmp.newFolder("virtual " + kind);
			boolean single = kind.endsWith("single");
			for (int f = 0; f < 5; f++) {
				File file = new File(dir, "f" + f + ".tif");
				// Every plane of a range of its own
				ImageStack stack = new ImageStack(W, H);
				for (int z = 0; z < (single ? 1 : 4); z++) {
					ImageProcessor ip = kind.equals("other type") && f != 2 ? new ByteProcessor(W, H) : new ShortProcessor(W, H);
					for (int i = 0; i < W * H; i++) ip.set(i, 20 + 5 * f + 11 * z + i % (30 + 13 * z));
					stack.addSlice(kind.startsWith("label") ? z == 2 ? "a label longer than 15 characters" : "p" + z : null, ip);
				}
				ImagePlus imp = new ImagePlus("f" + f, stack);
				if (kind.equals("channels")) {
					imp.setDimensions(2, 2, 1);
					imp = new CompositeImage(imp, IJ.COMPOSITE);
					imp.setDisplayRange(3, 99);
				}
				if (kind.equals("signed")) TiffFixture.write(file, new TiffFixture.Layout(16, 2, 1).size(W, H, 3));
				else if (kind.equals("color")) TiffFixture.write(file, W, H, 2, 3, false);
				else if (kind.equals("rgb")) TiffFixture.write(file, new TiffFixture.Layout(8, 1, 3).size(W, H, 3));
				else if (kind.equals("plain")) new ParallelWriteNative().parallelWriteTiff(file.getPath(), shortSlices(f, 4), W, H, 4, 16);
				else if (kind.equals("zarr")) ZarrFixture.writeV2(new File(dir, "f" + f), new long[] { H, W, 4 }, new long[] { 16, 16, 2 }, 'F', null);
				else assertTrue(new FileSaver(imp).saveAsTiff(file.getPath()));
			}
			ImagePlus inMemory = open(dir, 1);
			System.setProperty("pfv.forceVirtual", "true");
			try {
				assertSameImage(kind + ", every file virtual", inMemory, open(dir, 1));
				assertSameImage(kind + ", every file virtual, read ahead", inMemory, open(dir, 3));
			}
			finally {
				System.clearProperty("pfv.forceVirtual");
			}
			if (kind.equals("zarr")) continue;
			// One file alone, f3: the heap runs short at the first planes allocated after f2's description is read
			PRT.readsForTests = path -> {
				if (path.endsWith("f2.tif")) HeapFit.failAtForTests = 0;
			};
			try {
				ImagePlus one = open(dir, 1);
				assertEquals(kind + ": the file did not run short", -1, HeapFit.failAtForTests);
				assertSameImage(kind + ", one file virtual", inMemory, one);
			}
			finally {
				PRT.readsForTests = null;
				HeapFit.failAtForTests = -1;
			}
		}
	}

	/** 16-bit color: one composite per file, its channels stacked. */
	@Test
	public void sixteenBitColorOpensTheSame() throws Exception {
		File dir = tmp.newFolder("color48");
		for (int f = 0; f < 8; f++) TiffFixture.write(new File(dir, String.format("rgb48_%d.tif", f)), 16, 12, 2, 3, false);
		assertEquals(8 * 6, assertSameEveryWay(dir).getStackSize());
	}

	@Test
	public void zarrArraysOpenTheSame() throws Exception {
		File dir = tmp.newFolder("zarrs");
		long[] shape = { H, W, 4 };
		for (int f = 0; f < 10; f++) {
			if (f % 2 == 0) ZarrFixture.writeV2(new File(dir, "a" + f), shape, new long[] { 16, 16, 2 }, 'F', null);
			else ZarrFixture.writeV3(new File(dir, "a" + f), shape, new long[] { 16, 16, 2 }, 'F', new String[] { "y", "x", "z" });
		}
		assertEquals(40, assertSameEveryWay(dir).getStackSize());
	}

	/** Files the plugin does not read itself (here PNGs) stay in their place among the others. */
	@Test
	public void otherFormatsKeepTheirPlace() throws Exception {
		File dir = tmp.newFolder("mixed");
		ParallelWriteNative writer = new ParallelWriteNative();
		for (int f = 0; f < 12; f++) {
			String name = String.format("img_%02d", f);
			if (f % 4 == 1) {
				ShortProcessor ip = new ShortProcessor(W, H);
				fill(ip, f, 0);
				assertTrue(new FileSaver(new ImagePlus(name, ip)).saveAsPng(new File(dir, name + ".png").getPath()));
			}
			else writer.parallelWriteTiff(new File(dir, name + ".tif").getPath(), shortSlices(f, 1), W, H, 1, 16);
		}
		Files.write(new File(dir, "notes.txt").toPath(), "not an image".getBytes(StandardCharsets.UTF_8));
		assertEquals(12, assertSameEveryWay(dir).getStackSize());
	}

	/** A file far bigger than the others is read by the opener itself, in its place. */
	@Test
	public void aMuchBiggerFileIsReadInItsPlace() throws Exception {
		File dir = tmp.newFolder("oneBig");
		ParallelWriteNative writer = new ParallelWriteNative();
		String[] names = new String[10];
		for (int f = 0; f < 10; f++) {
			names[f] = String.format("img_%02d.tif", f);
			writer.parallelWriteTiff(new File(dir, names[f]).getPath(), shortSlices(f, 2), W, H, 2, 16);
		}
		// The same image in a 100 MB file (the rest unused): far bigger than the others
		try (RandomAccessFile big = new RandomAccessFile(new File(dir, names[4]), "rw")) {
			big.setLength(100L << 20);
		}
		System.setProperty(FolderPrefetch.READERS_PROPERTY, "4");
		FolderPrefetch prefetch = FolderPrefetch.start(dir.getPath(), names, null, null);
		System.clearProperty(FolderPrefetch.READERS_PROPERTY);
		assertNotNull(prefetch);
		try {
			assertFalse("the big file is read ahead", prefetch.handles(4));
			assertTrue(prefetch.handles(3));
		}
		finally {
			prefetch.close();
		}
		assertEquals(20, assertSameEveryWay(dir).getStackSize());
	}

	/** A file of another size is skipped, with or without reading ahead. */
	@Test
	public void wrongSizedFilesAreSkippedTheSame() throws Exception {
		File dir = tmp.newFolder("sizes");
		ParallelWriteNative writer = new ParallelWriteNative();
		for (int f = 0; f < 10; f++) {
			int w = f == 6 ? W + 2 : W;
			short[][] s = new short[1][w * H];
			for (int i = 0; i < w * H; i++) s[0][i] = (short) (f * 100 + i);
			writer.parallelWriteTiff(new File(dir, String.format("img_%02d.tif", f)).getPath(), s, w, H, 1, 16);
		}
		assertEquals(9, assertSameEveryWay(dir).getStackSize());
	}

	/** A file that cannot be opened throws the same error, and no reader is left running. */
	@Test
	public void aBrokenFileFailsTheSame() throws Exception {
		File dir = tmp.newFolder("broken");
		ParallelWriteNative writer = new ParallelWriteNative();
		for (int f = 0; f < 12; f++) {
			File file = new File(dir, String.format("img_%02d.tif", f));
			if (f == 7) Files.write(file.toPath(), "this is not a TIFF".getBytes(StandardCharsets.UTF_8));
			else writer.parallelWriteTiff(file.getPath(), shortSlices(f, 2), W, H, 2, 16);
		}
		String[] messages = new String[2];
		int k = 0;
		for (int readers : new int[] { 1, 6 }) {
			try {
				open(dir, readers);
				fail("opened a folder with a broken file, " + readers + " readers");
			}
			catch (RuntimeException e) {
				messages[k++] = e.getClass().getName() + ": " + e.getMessage();
			}
		}
		assertEquals(messages[0], messages[1]);
		long deadline = System.currentTimeMillis() + 5000;
		while (readerThreads() > 0 && System.currentTimeMillis() < deadline) Thread.sleep(50);
		assertEquals("reader threads still running", 0, readerThreads());
	}

	private static int readerThreads() {
		int n = 0;
		for (Thread t : Thread.getAllStackTraces().keySet())
			if (t.getName().startsWith("PFV folder reader") && t.isAlive()) n++;
		return n;
	}

	/**
	 * Natives that cannot be loaded (an Intel Fiji on an Apple-silicon Mac, say)
	 * give the loader's error with or without reading ahead, instead of leaving
	 * the opener waiting for readers that could not start. A PNG comes first,
	 * so the folder's first look loads no natives. Natives load once per JVM,
	 * so the folder is opened in JVMs of their own, with an empty natives folder.
	 */
	@Test
	public void nativesThatCannotLoadFailTheSame() throws Exception {
		File dir = tmp.newFolder("noNatives");
		assertTrue(new FileSaver(new ImagePlus("a", new ByteProcessor(W, H))).saveAsPng(new File(dir, "a.png").getPath()));
		for (int f = 0; f < 6; f++) {
			ByteProcessor ip = new ByteProcessor(W, H);
			fill(ip, f, 0);
			assertTrue(new FileSaver(new ImagePlus("b" + f, ip)).saveAsTiff(new File(dir, "b" + f + ".tif").getPath()));
		}
		File natives = tmp.newFolder("emptyNatives");
		String one = openElsewhere(dir, natives, 1), six = openElsewhere(dir, natives, 6);
		assertTrue(one, one.startsWith("java.lang.UnsatisfiedLinkError"));
		assertEquals(one, six);
	}

	/** What opening the folder threw, in a JVM of its own loading natives from the folder given. */
	private static String openElsewhere(File dir, File natives, int readers) throws Exception {
		File java = new File(System.getProperty("java.home"), "bin/java.exe");
		if (!java.exists()) java = new File(System.getProperty("java.home"), "bin/java");
		File out = new File(natives.getParentFile(), "opened" + readers + ".txt");
		Process p = new ProcessBuilder(java.getPath(), "-Djava.awt.headless=true", "-Dpfv.natives.dir=" + natives.getPath(),
			"-D" + FolderPrefetch.READERS_PROPERTY + "=" + readers, "-cp", System.getProperty("java.class.path"),
			OpenFolder.class.getName(), dir.getPath()).redirectErrorStream(true).redirectOutput(out).start();
		if (!p.waitFor(60, TimeUnit.SECONDS)) {
			p.destroyForcibly();
			fail(readers + " readers: the folder was still opening after 60 s");
		}
		String output = new String(Files.readAllBytes(out.toPath()), StandardCharsets.UTF_8);
		for (String line : output.split("\\R"))
			if (line.startsWith("threw ")) return line.substring("threw ".length());
		fail(readers + " readers: " + output);
		return null;
	}

	/** Opens the folder given and prints what that threw. */
	public static class OpenFolder {
		public static void main(String[] args) {
			try {
				ParallelFolderOpener.open(args[0], "", null);
				System.out.println("opened");
			}
			catch (Throwable e) {
				System.out.println("threw " + e);
			}
			System.exit(0);
		}
	}

	/** The readers' thread limits are their own: the opener's thread keeps every core. */
	@Test
	public void theCallersThreadLimitIsUntouched() throws Exception {
		File dir = tmp.newFolder("limit");
		ParallelWriteNative writer = new ParallelWriteNative();
		for (int f = 0; f < 8; f++)
			writer.parallelWriteTiff(new File(dir, String.format("img_%02d.tif", f)).getPath(), shortSlices(f, 1), W, H, 1, 16);
		int before = ParallelReadNative.threadLimit();
		assertNotNull(open(dir, 4));
		assertEquals(before, ParallelReadNative.threadLimit());
	}

	@Test
	public void readersAreChosenFromTheFileSize() {
		long heap = 64L << 30, mb = 1L << 20;
		int many = 10000;
		assertEquals(1, FolderPrefetch.readers(0, 0, 0, many, 48, heap));
		// Small files wait for round trips: 32 to 64 at once, twice the cores
		for (long size : new long[] { 1, mb / 8, mb }) {
			assertEquals(64, FolderPrefetch.readers(size, size, size, many, 48, heap));
			assertEquals(48, FolderPrefetch.readers(size, size, size, many, 24, heap));
			assertEquals(32, FolderPrefetch.readers(size, size, size, many, 2, heap));
		}
		// Up to 16 MB one per core, 8 to 32
		for (long size : new long[] { mb + 1, 8 * mb, 16 * mb }) {
			assertEquals(32, FolderPrefetch.readers(size, size, size, many, 48, heap));
			assertEquals(24, FolderPrefetch.readers(size, size, size, many, 24, heap));
			assertEquals(8, FolderPrefetch.readers(size, size, size, many, 4, heap));
		}
		// Bigger files: up to 8, or half the cores (a laptop's 8 read 4 at once, 2 cores none)
		for (long size : new long[] { 16 * mb + 1, 32 * mb, 128 * mb, 256 * mb })
			assertEquals(size / mb + " MB", 8, FolderPrefetch.readers(size, size, size, many, 48, heap));
		assertEquals(4, FolderPrefetch.readers(512 * mb, 0, 0, many, 48, heap));
		assertEquals(2, FolderPrefetch.readers(1024 * mb, 0, 0, many, 48, heap));
		assertEquals(1, FolderPrefetch.readers(2048 * mb, 0, 0, many, 48, heap));
		assertEquals(4, FolderPrefetch.readers(32 * mb, 0, 0, many, 8, heap));
		assertEquals(1, FolderPrefetch.readers(32 * mb, 0, 0, many, 2, heap));
		// No more than there are files, so that each gets its share of the
		// cores, but not fewer than bigger files get
		assertEquals(10, FolderPrefetch.readers(8 * mb, 8 * mb, 8 * mb, 10, 24, heap));
		assertEquals(8, FolderPrefetch.readers(8 * mb, 8 * mb, 8 * mb, 3, 24, heap));
		// The files read ahead stay within an eighth of the heap
		assertEquals(4, FolderPrefetch.readers(128 * mb, 0, 0, many, 48, 8L << 30));
		assertEquals(1, FolderPrefetch.readers(512 * mb, 0, 0, many, 48, 8L << 30));
		assertEquals(16, FolderPrefetch.readers(8 * mb, 8 * mb, 8 * mb, many, 48, 2L << 30));
		assertEquals(16, FolderPrefetch.readers(mb, mb, mb, many, 48, 256 * mb));
		// Small files whose images are big, compressed: by the images
		assertEquals(24, FolderPrefetch.readers(mb / 8, 8 * mb, 8 * mb, many, 24, heap));
		assertEquals(8, FolderPrefetch.readers(mb / 8, 100 * mb, 100 * mb, many, 24, heap));
		// The memory counts what the images take of the heap, up to twice their
		// pixels; the size is that of the pixels
		assertEquals(24, FolderPrefetch.readers(16 * mb, 16 * mb, 32 * mb, many, 24, heap));
		assertEquals(8, FolderPrefetch.readers(8 * mb, 8 * mb, 16 * mb, many, 48, 2L << 30));
		// On a Mac's disk small files get the few readers, others as many as elsewhere
		for (long size : new long[] { 1, mb / 8, mb }) {
			assertEquals(5, FolderPrefetch.readers(size, size, size, many, 10, heap, true));
			assertEquals(8, FolderPrefetch.readers(size, size, size, many, 24, heap, true));
			assertEquals(32, FolderPrefetch.readers(size, size, size, many, 10, heap, false));
		}
		assertEquals(10, FolderPrefetch.readers(mb + 1, mb + 1, mb + 1, many, 10, heap, true));
		assertEquals(10, FolderPrefetch.readers(mb / 8, 8 * mb, 8 * mb, many, 10, heap, true));
	}

	/**
	 * Files are read further ahead than 1.6.4 did only while the images fit in
	 * an eighth of the heap, whatever their compressed files take: here
	 * images of 2 MB in files of a few KB.
	 */
	@Test
	public void readingAheadStaysWithinItsMemory() throws Exception {
		FolderPrefetch.macDiskForTests = p -> false;
		File dir = tmp.newFolder("compressed");
		int w = 1024, h = 1024, n = 150;
		String[] names = new String[n];
		new ParallelWriteNative().parallelWriteTiff(new File(dir, "f000.tif").getPath(), new short[1][w * h], w, h, 1, 16);
		for (int f = 0; f < n; f++) {
			names[f] = String.format("f%03d.tif", f);
			if (f > 0) Files.copy(new File(dir, names[0]).toPath(), new File(dir, names[f]).toPath());
		}
		assertTrue("the test's files are compressed", new File(dir, names[0]).length() < 1 << 20);
		TiffImage first = TiffImage.open(new File(dir, names[0]).getPath());
		// What an image takes of this JVM's heap (its pixels, or up to twice that)
		long image = HeapFit.needed(1, 2L * w * h);
		// 24 readers' window is 48 files; an eighth of the heap holds as many images as given
		for (int[] c : new int[][] { { 1000, 48 }, { 32, 31 }, { 16, 16 } }) {
			FolderPrefetch p = FolderPrefetch.start(dir.getPath(), names, first, null, 24, 8 * c[0] * image);
			try {
				for (int i = 0; i <= 16; i++) {
					assertNotNull(p.take(i));
					// (as 1.6.4 until 16 images are taken)
					assertEquals("files handed out after file " + i + ", room for " + c[0], i < 16 ? 16 : c[1], p.submitted - 1 - i);
				}
			}
			finally {
				p.close();
			}
		}
		// Not described: the images taken tell
		FolderPrefetch p = FolderPrefetch.start(dir.getPath(), names, null, null, 24, 8 * 32 * image);
		try {
			assertEquals("one for 8 files", 18, p.readers);
			for (int i = 0; i <= 16; i++) p.take(i);
			assertEquals(31, p.submitted - 1 - 16);
		}
		finally {
			p.close();
		}
	}

	/** On a Mac's disk a folder and a list of small files keep the few readers they begin with. */
	@Test
	public void smallFilesOnAMacsDiskKeepTheFewReaders() throws Exception {
		File dir = tmp.newFolder("mac");
		// (as many as 32 readers have 8 each of)
		String[] names = numbered(dir, 256);
		TiffImage first = TiffImage.open(new File(dir, names[0]).getPath());
		String[] paths = new String[names.length];
		for (int i = 0; i < paths.length; i++) paths[i] = new File(dir, names[i]).getPath();
		for (boolean mac : new boolean[] { true, false }) {
			FolderPrefetch.macDiskForTests = p -> mac;
			for (boolean list : new boolean[] { false, true }) {
				try (FolderPrefetch p = list ? FolderPrefetch.startList(paths, 10, 64L << 30) : FolderPrefetch.start(dir.getPath(), names, first, null, 10, 64L << 30)) {
					for (int i = 0; i < names.length; i++) assertNotNull(p.take(i));
					assertEquals("readers, a Mac's disk: " + mac + ", a list: " + list, mac ? 5 : 32, p.readersNow());
				}
			}
		}
		// Small files of bigger images, compressed, get more: a list shows it once its images are in
		File compressed = tmp.newFolder("macCompressed");
		int w = 1024, h = 1024;
		new ParallelWriteNative().parallelWriteTiff(new File(compressed, names[0]).getPath(), new short[1][w * h], w, h, 1, 16);
		for (int i = 0; i < names.length; i++) {
			paths[i] = new File(compressed, names[i]).getPath();
			if (i > 0) Files.copy(new File(paths[0]).toPath(), new File(paths[i]).toPath());
		}
		assertTrue("the test's files are compressed", new File(paths[0]).length() < 1 << 20);
		first = TiffImage.open(paths[0]);
		FolderPrefetch.macDiskForTests = p -> true;
		for (boolean list : new boolean[] { false, true }) {
			try (FolderPrefetch p = list ? FolderPrefetch.startList(paths, 10, 64L << 30) : FolderPrefetch.start(compressed.getPath(), names, first, null, 10, 64L << 30)) {
				for (int i = 0; i < names.length; i++) assertNotNull(p.take(i));
				assertEquals("readers of bigger images, a list: " + list, 10, p.readersNow());
			}
		}
	}

	/** A list of files from several places goes by where most of them are, whichever is first; each is asked about once. */
	@Test
	public void aListOfSeveralPlacesGoesByMostOfItsFiles() throws Exception {
		File dir = tmp.newFolder("places");
		String[] names = numbered(dir, 64), paths = new String[names.length];
		for (int i = 0; i < paths.length; i++) paths[i] = new File(dir, names[i]).getPath();
		for (int onMac : new int[] { 1, 32, 33, 63 }) {
			for (boolean first : new boolean[] { true, false }) {
				Set<String> mac = new HashSet<String>(java.util.Arrays.asList(java.util.Arrays.copyOfRange(paths, first ? 0 : 64 - onMac, first ? onMac : 64)));
				AtomicInteger asked = new AtomicInteger();
				FolderPrefetch.macDiskForTests = path -> {
					asked.incrementAndGet();
					return mac.contains(path);
				};
				try (FolderPrefetch p = FolderPrefetch.startList(paths, 10, 64L << 30)) {
					for (int i = 0; i < paths.length; i++) assertNotNull(p.take(i));
					assertEquals("readers, " + onMac + " of 64 on a Mac's disk, those first: " + first, onMac > 32 ? 5 : 32, p.readersNow());
				}
				assertEquals("asked", paths.length, asked.get());
			}
		}
	}

	/** A folder of few small files gets one reader for 8 of them, and never fewer than it begins with; a list, and bigger files, as many as ever. */
	@Test
	public void fewSmallFilesGetFewReaders() throws Exception {
		FolderPrefetch.macDiskForTests = p -> false;
		File dir = tmp.newFolder("few");
		String[] names = numbered(dir, 200), paths = new String[60];
		for (int i = 0; i < paths.length; i++) paths[i] = new File(dir, names[i]).getPath();
		for (int[] c : new int[][] { { 60, 8 }, { 71, 8 }, { 80, 10 }, { 200, 25 } }) {
			try (FolderPrefetch p = FolderPrefetch.start(dir.getPath(), java.util.Arrays.copyOf(names, c[0]), null, null, 24, 64L << 30)) {
				assertEquals(c[0] + " files", c[1], p.readers);
			}
		}
		try (FolderPrefetch p = FolderPrefetch.startList(paths, 24, 64L << 30)) {
			assertEquals("a list", 48, p.readers);
		}
		File bigger = tmp.newFolder("bigger");
		try (RandomAccessFile f = new RandomAccessFile(new File(bigger, "a.tif"), "rw")) {
			f.setLength((1 << 20) + 1);
		}
		String[] same = new String[60];
		java.util.Arrays.fill(same, "a.tif");
		try (FolderPrefetch p = FolderPrefetch.start(bigger.getPath(), same, null, null, 24, 64L << 30)) {
			assertEquals("files over 1 MB", 24, p.readers);
		}
	}

	/** What the system says of its own disk and of a file that is gone. */
	@Test
	public void aMacsDiskIsKnown() throws Exception {
		String os = System.getProperty("os.name"), type = Files.getFileStore(tmp.getRoot().toPath()).type();
		assertEquals(os + ", " + type, os.startsWith("Mac") && (type.equals("apfs") || type.equals("hfs")), FolderPrefetch.onMacDisk(tmp.getRoot().getPath()));
		assertFalse("a missing file", FolderPrefetch.onMacDisk(new File(tmp.getRoot(), "missing.tif").getPath()));
	}

	/**
	 * A folder begins with 1.6.4's readers, gets the others once they have
	 * read two files each, and is back at 1.6.4's when 3/4 of the heap are images.
	 */
	@Test
	public void theReadersGrowAndShrink() throws Exception {
		FolderPrefetch.macDiskForTests = p -> false;
		File dir = tmp.newFolder("grows");
		String[] names = new String[150];
		ParallelWriteNative writer = new ParallelWriteNative();
		writer.parallelWriteTiff(new File(dir, "f000.tif").getPath(), new short[1][512 * 512], 512, 512, 1, 16);
		for (int f = 0; f < names.length; f++) {
			names[f] = String.format("f%03d.tif", f);
			if (f > 0) Files.copy(new File(dir, names[0]).toPath(), new File(dir, names[f]).toPath());
		}
		TiffImage first = TiffImage.open(new File(dir, names[0]).getPath());
		long image = HeapFit.needed(1, 2L * 512 * 512);
		// 3/4 of this heap are 120 images; it has room for 10 readers
		FolderPrefetch p = FolderPrefetch.start(dir.getPath(), names, first, null, 24, 160 * image);
		try {
			assertEquals(10, p.readers);
			for (int i = 0; i < names.length; i++) {
				assertNotNull(p.take(i));
				assertEquals("readers at file " + i, i < 16 || i > 120 ? 8 : 10, p.readersNow());
				if (i == 100) assertEquals("the files' share of the heap", 100 + 19, p.submitted - 1);
				if (i == 130) assertEquals("a heap nearly full", 130 + 16, p.submitted - 1);
			}
			assertReaderThreadsEndAt(8);
		}
		finally {
			p.close();
		}

		// Files whose images are bigger than the first's fill the heap before
		// the readers have grown: they never do
		File big = tmp.newFolder("fillsEarly");
		Files.copy(new File(dir, names[0]).toPath(), new File(big, names[0]).toPath());
		writer.parallelWriteTiff(new File(big, names[1]).getPath(), new short[1][2048 * 4096], 2048, 4096, 1, 16);
		for (int f = 2; f < 100; f++) Files.copy(new File(big, names[1]).toPath(), new File(big, names[f]).toPath());
		p = FolderPrefetch.start(big.getPath(), java.util.Arrays.copyOf(names, 100), first, null, 24, 16 * 12 * image);
		try {
			assertEquals(12, p.readers);
			for (int i = 0; i < 100; i++) {
				assertNotNull(p.take(i));
				assertEquals("readers at file " + i, 8, p.readersNow());
			}
		}
		finally {
			p.close();
		}

		// Readers asked for by the property are there from the start, and stay
		System.setProperty(FolderPrefetch.READERS_PROPERTY, "12");
		p = FolderPrefetch.start(dir.getPath(), names, first, null, 24, 160 * image);
		try {
			for (int i = 0; i < names.length; i++) {
				p.take(i);
				assertEquals("readers at file " + i, 12, p.readersNow());
			}
		}
		finally {
			p.close();
		}
		assertReaderThreadsEndAt(0);
	}

	/** The reader threads are n, once those no longer needed have ended. */
	private static void assertReaderThreadsEndAt(int n) throws Exception {
		long deadline = System.currentTimeMillis() + 5000;
		while (readerThreads() > n && System.currentTimeMillis() < deadline) Thread.sleep(20);
		assertEquals("reader threads", n, readerThreads());
	}

	/** An open that ends early (Escape) drops the files not begun: only those being read are finished. */
	@Test
	public void closingStopsTheReaders() throws Exception {
		// (on a Mac's disk and up to 3 cores nothing is read ahead of small files)
		FolderPrefetch.macDiskForTests = p -> false;
		File dir = tmp.newFolder("closed");
		String[] names = new String[400];
		new ParallelWriteNative().parallelWriteTiff(new File(dir, "f000.tif").getPath(), shortSlices(0, 1), W, H, 1, 16);
		for (int f = 0; f < names.length; f++) {
			names[f] = String.format("f%03d.tif", f);
			if (f > 0) Files.copy(new File(dir, names[0]).toPath(), new File(dir, names[f]).toPath());
		}
		FolderPrefetch p = FolderPrefetch.start(dir.getPath(), names, null, null);
		assertNotNull(p);
		assertNotNull(p.take(0));
		p.close();
		assertTrue(p.submitted + " files handed out", p.submitted <= 1 + 2 * 64);
		assertReaderThreadsEndAt(0);
	}

	/** n files of a folder, every one different. */
	private String[] numbered(File dir, int n) {
		String[] names = new String[n];
		for (int f = 0; f < n; f++) {
			names[f] = String.format("f%03d.tif", f);
			new ParallelWriteNative().parallelWriteTiff(new File(dir, names[f]).getPath(), shortSlices(f, 2), W, H, 2, 16);
		}
		return names;
	}

	private static FolderPrefetch ahead(File dir, String[] names, boolean list, int readers) {
		System.setProperty(FolderPrefetch.READERS_PROPERTY, Integer.toString(readers));
		if (!list) return FolderPrefetch.start(dir.getPath(), names, null, null);
		String[] paths = new String[names.length];
		for (int f = 0; f < names.length; f++) paths[f] = new File(dir, names[f]).getPath();
		return FolderPrefetch.startList(paths);
	}

	/** Takes every file: each the image it is; returns how many had lost their reader. */
	private static int takeAll(FolderPrefetch p, int files) {
		assertNotNull(p);
		try {
			for (int f = 0; f < files; f++) {
				ImagePlus imp = p.take(f);
				assertEquals(String.format("f%03d.tif", f), imp.getTitle());
				for (int k = 0; k < 2; k++) assertArrayEquals("file " + f, shortSlices(f, 2)[k], (short[]) imp.getStack().getPixels(k + 1));
			}
			return p.lost;
		}
		finally {
			p.close();
		}
	}

	/** A reader whose frames Java dropped (the heap was full) says nothing any more: its file is opened all the same. */
	@Test(timeout = 120000)
	public void aFileWhoseReaderIsLostIsOpenedByTheOpener() throws Exception {
		File dir = tmp.newFolder("lost");
		final int n = 40;
		String[] names = numbered(dir, n);
		FolderPrefetch.lookEvery = 50;
		Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
			if (!(e instanceof OutOfMemoryError)) handler.uncaughtException(t, e);
		});
		for (boolean list : new boolean[] { false, true }) {
			String what = list ? "list" : "folder";
			// The reader goes on to the next file
			FolderPrefetch.losesForTests = i -> i % 7 == 3;
			assertEquals(what + ": left", 6, takeAll(ahead(dir, names, list, 3), n));
			// The reader ends, and the pool makes another
			FolderPrefetch.losesForTests = i -> {
				if (i % 7 == 3) throw new OutOfMemoryError("lost for tests");
				return false;
			};
			assertEquals(what + ": ended", 6, takeAll(ahead(dir, names, list, 3), n));
			// Every reader ends, and none comes after them: all but the files
			// the list opens alone first, and the 9 the readers did
			FolderPrefetch.losesForTests = i -> {
				if (i < 11) return false;
				FolderPrefetch.noThreadsForTests = true;
				throw new OutOfMemoryError("lost for tests");
			};
			int lost = takeAll(ahead(dir, names, list, 3), n);
			assertEquals(what + ": none left", n - 11, lost);
			FolderPrefetch.noThreadsForTests = false;
		}
		FolderPrefetch.losesForTests = null;
		ImagePlus one = open(dir, 1);
		FolderPrefetch.losesForTests = i -> i % 7 == 3;
		assertSameImage("a folder with lost files", one, open(dir, 3));
		assertReaderThreadsEndAt(0);
	}

	/** A file that takes long, and those that wait for a reader meanwhile, are waited for, not opened a second time. */
	@Test(timeout = 120000)
	public void aSlowFileIsNotLost() throws Exception {
		File dir = tmp.newFolder("slow");
		String[] names = numbered(dir, 12);
		FolderPrefetch.lookEvery = 1;
		for (boolean list : new boolean[] { false, true }) {
			final AtomicInteger started = new AtomicInteger();
			FolderPrefetch.losesForTests = i -> {
				started.incrementAndGet();
				try {
					Thread.sleep(i == 4 ? 3000 : 100);
				}
				catch (InterruptedException e) {
					throw new RuntimeException(e);
				}
				return false;
			};
			int described = TiffImage.described.get();
			assertEquals("files given up", 0, takeAll(ahead(dir, names, list, 2), names.length));
			assertEquals("files opened", names.length, TiffImage.described.get() - described);
			assertEquals("files read ahead", list ? names.length - 2 : names.length, started.get());
		}
		// Files that arrive just as the opener looks: none is taken for lost
		FolderPrefetch.losesForTests = null;
		for (int k = 0; k < 200; k++) assertEquals("files given up", 0, takeAll(ahead(dir, names, false, 3), names.length));
	}

	/** Lost files are not waited for either when they are dropped to make room for the image before them. */
	@Test(timeout = 120000)
	public void lostFilesAreDropped() throws Exception {
		File dir = tmp.newFolder("dropped");
		String[] names = numbered(dir, 12);
		FolderPrefetch.lookEvery = 50;
		final CountDownLatch lost = new CountDownLatch(2), ranOut = new CountDownLatch(1);
		// One reader loses files 4 and 5 (and waits with the next), then file 3 runs the heap out in the other
		FolderPrefetch.losesForTests = i -> {
			try {
				if (i == 3 && ranOut.getCount() > 0) {
					assertTrue(lost.await(30, TimeUnit.SECONDS));
					HeapFit.failAtForTests = 0;
					ranOut.countDown();
				}
				else if (i > 5) {
					ranOut.await(30, TimeUnit.SECONDS);
					for (int k = 0; k < 3000 && HeapFit.failAtForTests >= 0; k++) Thread.sleep(10);
				}
			}
			catch (InterruptedException e) {
				return false;
			}
			boolean loses = (i == 4 || i == 5) && lost.getCount() > 0;
			if (loses) lost.countDown();
			return loses;
		};
		FolderPrefetch p = ahead(dir, names, true, 2);
		try {
			for (int f = 0; f < 3; f++) p.take(f);
			ImagePlus third = p.take(3);
			assertEquals("the read did not run out", -1, HeapFit.failAtForTests);
			assertFalse("not opened again", third.getStack().isVirtual());
			assertEquals("lost files dropped", 2, p.lost);
			for (int f = 4; f < names.length; f++) assertArrayEquals("file " + f, shortSlices(f, 2)[1], (short[]) p.take(f).getStack().getPixels(2));
		}
		finally {
			HeapFit.failAtForTests = -1;
			p.close();
		}
	}

	/** A file that a reader has no memory for, beside those read ahead, is opened by the opener once they are dropped. */
	@Test(timeout = 120000)
	public void aFileThatRanOutOfMemoryInAReaderIsOpenedAgain() throws Exception {
		File dir = tmp.newFolder("short");
		final int n = 40;
		String[] names = numbered(dir, n);
		// (the last file has none read ahead beside it)
		final int[] fails = { 5, 6, 23, n - 1 };
		ImagePlus one = open(dir, 1);
		for (boolean list : new boolean[] { false, true }) {
			boolean[] failed = new boolean[n];
			FolderPrefetch.readsForTests = i -> {
				for (int k : fails) {
					if (i != k || failed[i]) continue;
					failed[i] = true;
					throw new OutOfMemoryError("Java heap space");
				}
			};
			assertEquals("readers lost", 0, takeAll(ahead(dir, names, list, 3), n));
			assertTrue("the first did not fail", failed[5]);
			assertTrue("the last did not fail", failed[n - 1]);
		}
		boolean[] failed = { false };
		FolderPrefetch.readsForTests = i -> {
			if (i != 7 || failed[0]) return;
			failed[0] = true;
			throw new OutOfMemoryError("Java heap space");
		};
		assertSameImage("a folder short of memory", one, open(dir, 3));
		assertTrue("none failed", failed[0]);
		// Another failure is thrown as it is
		FolderPrefetch.readsForTests = i -> { throw new IllegalStateException("not for want of memory"); };
		FolderPrefetch p = ahead(dir, names, false, 3);
		try {
			p.take(0);
			fail("the failure was lost");
		}
		catch (IllegalStateException e) {
			assertEquals("not for want of memory", e.getMessage());
		}
		finally {
			p.close();
		}
		assertReaderThreadsEndAt(0);
	}

	/** The entries of helpers lost while the heap was full are asked for by the caller, and the first failure is still the one thrown. */
	@Test
	public void entriesOfLostHelpersAreAskedForAgain() throws Exception {
		Thread.setDefaultUncaughtExceptionHandler((t, e) -> { });
		Thread caller = Thread.currentThread();
		for (int failsAt : new int[] { -1, 3, 500 }) {
			AtomicIntegerArray answers = new AtomicIntegerArray(1000);
			CyclicBarrier together = new CyclicBarrier(FolderPrefetch.LOOKUPS);
			boolean[] first = { true };
			try {
				FolderPrefetch.lookUp(1000, i -> {
					// (every thread has an entry before the helpers are lost)
					if (Thread.currentThread() != caller || first[0]) {
						if (Thread.currentThread() == caller) first[0] = false;
						try {
							together.await(30, TimeUnit.SECONDS);
						}
						catch (Exception e) {
							throw new IllegalStateException("not 16 at a time", e);
						}
					}
					// (no kind of failure that lookUp catches: the thread ends)
					if (Thread.currentThread() != caller) FolderPrefetchTest.<RuntimeException>end(new Exception("lost for tests"));
					if (i == failsAt) throw new IllegalArgumentException("entry " + i);
					answers.incrementAndGet(i);
				});
				assertEquals("the failure was lost", -1, failsAt);
			}
			catch (IllegalArgumentException e) {
				assertEquals("entry " + failsAt, e.getMessage());
			}
			for (int i = 0; i < (failsAt < 0 ? 1000 : failsAt); i++) assertEquals("entry " + i, 1, answers.get(i));
		}
	}

	@SuppressWarnings("unchecked")
	private static <E extends Throwable> void end(Throwable t) throws E {
		throw (E) t;
	}

	/** Every entry is asked for once, 16 at a time, and the first failure in order is the one thrown. */
	@Test
	public void entriesAreLookedUpSeveralAtATime() throws Exception {
		AtomicIntegerArray asked = new AtomicIntegerArray(1000);
		CyclicBarrier together = new CyclicBarrier(FolderPrefetch.LOOKUPS);
		FolderPrefetch.lookUp(1000, i -> {
			asked.incrementAndGet(i);
			if (i >= FolderPrefetch.LOOKUPS) return;
			try {
				together.await(30, TimeUnit.SECONDS); // passes only when 16 wait here at once
			}
			catch (Exception e) {
				throw new IllegalStateException("not 16 at a time", e);
			}
		});
		for (int i = 0; i < 1000; i++) assertEquals("entry " + i, 1, asked.get(i));
		FolderPrefetch.lookUp(0, i -> fail("nothing to look up"));
		for (int n : new int[] { 10, 1000 }) {
			try {
				FolderPrefetch.lookUp(n, i -> {
					if (i == 7) IJ.wait(20); // so that later ones fail first
					if (i >= 7) throw new IllegalArgumentException("entry " + i);
				});
				fail("the failure was lost");
			}
			catch (IllegalArgumentException e) {
				assertEquals("entry 7", e.getMessage());
			}
		}
		Thread.currentThread().interrupt();
		FolderPrefetch.lookUp(1000, i -> { });
		assertTrue("the interruption was lost", Thread.interrupted());
	}

	/** The first file is described when the folder is looked at, and not again when it is read, however that is. */
	@Test
	public void everyFileIsDescribedOnce() throws Exception {
		File dir = tmp.newFolder("described");
		ParallelWriteNative writer = new ParallelWriteNative();
		for (int f = 0; f < 20; f++)
			writer.parallelWriteTiff(new File(dir, String.format("img_%02d.tif", f)).getPath(), shortSlices(f, 2), W, H, 2, 16);
		for (int readers : new int[] { 1, 6 }) {
			int before = TiffImage.described.get();
			assertEquals(40, open(dir, readers).getStackSize());
			assertEquals(readers + " readers", 20, TiffImage.described.get() - before);
		}
	}

	/** What a folder's entries are taken for: subfolders are left out, Zarr images and all else kept in order. */
	@Test
	public void subfoldersAreLeftOut() throws Exception {
		File dir = tmp.newFolder("entries");
		List<String> all = new ArrayList<String>(), kept = new ArrayList<String>();
		for (int k = 0; k < 40; k++) {
			for (String kind : new String[] { "file", "sub", "zarr", "group", "link", "dirlink", "gone" }) {
				String name = kind + k;
				File f = new File(dir, name);
				if (kind.equals("file")) assertTrue(f.createNewFile());
				else if (kind.equals("zarr")) ZarrFixture.writeV2(f, new long[] { 4, 4, 1 }, new long[] { 4, 4, 1 }, 'F', null);
				else if (kind.equals("sub") || kind.equals("group")) {
					assertTrue(f.mkdir());
					if (kind.equals("group")) Files.write(new File(f, ".zgroup").toPath(), "{\"zarr_format\": 2}".getBytes(StandardCharsets.UTF_8));
				}
				else {
					// Links to a file, a folder and nothing (Windows allows them to administrators only)
					String to = kind.equals("link") ? "file0" : kind.equals("dirlink") ? "sub0" : "nothing";
					try {
						Files.createSymbolicLink(f.toPath(), new File(dir, to).toPath());
					}
					catch (IOException | UnsupportedOperationException e) {
						continue;
					}
				}
				all.add(name);
				if (!kind.equals("sub") && !kind.equals("group") && !kind.equals("dirlink")) kept.add(name);
			}
		}
		List<String> inOrder = new ArrayList<String>(java.util.Arrays.asList(dir.list()));
		assertEquals(new HashSet<String>(all), new HashSet<String>(inOrder));
		inOrder.retainAll(kept);
		for (boolean atOnce : new boolean[] { false, true }) assertEquals(inOrder, java.util.Arrays.asList(FolderListing.of(dir.getPath(), atOnce).withoutSubfolders()));
	}

	/** Counts the lookups and opens of one folder's entries, through the checks Java makes before each. */
	@SuppressWarnings({ "removal", "deprecation" })
	private static final class Requests extends SecurityManager {
		private final String folder;
		private int now = 0, most = 0;
		final Map<String, Integer> opens = new HashMap<String, Integer>();

		Requests(File dir) {
			this.folder = dir.getPath() + File.separator;
		}

		@Override
		public void checkPermission(java.security.Permission p) {}

		@Override
		public void checkRead(String file) {
			if (!file.startsWith(folder)) return;
			boolean open = false;
			for (StackTraceElement e : new Throwable().getStackTrace())
				open |= e.getClassName().equals("java.io.RandomAccessFile");
			synchronized (this) {
				if (open) opens.merge(new File(file).getName(), 1, Integer::sum);
				most = Math.max(most, ++now);
			}
			if (!open) IJ.wait(2); // a round trip
			synchronized (this) {
				now--;
			}
		}
	}

	/**
	 * 1.6.4 asked for one entry after another, had ImageJ read the first
	 * TIFF's description once more than the others', and opened each once more
	 * to look for a BigTIFF.
	 */
	@Test
	@SuppressWarnings({ "removal", "deprecation" })
	public void theFolderIsAskedForLittleAndAtOnce() throws Exception {
		File dir = tmp.newFolder("requests");
		for (int f = 0; f < 200; f++) {
			// (text files are left out once the folder is listed)
			if (f >= 3) assertTrue(new File(dir, String.format("f%03d.txt", f)).createNewFile());
			else assertTrue(new FileSaver(new ImagePlus("f", new ByteProcessor(W, H))).saveAsTiff(new File(dir, String.format("f%03d.tif", f)).getPath()));
		}
		Requests requests = new Requests(dir);
		SecurityManager before = System.getSecurityManager();
		try {
			System.setSecurityManager(requests);
		}
		catch (UnsupportedOperationException e) {
			Assume.assumeNoException("Java 18 and later have none to count with", e);
		}
		ImagePlus imp;
		System.setProperty(FolderPrefetch.READERS_PROPERTY, "1"); // the lookups only
		try {
			imp = ParallelFolderOpener.open(dir.getPath(), "", null);
		}
		finally {
			System.setSecurityManager(before);
		}
		assertEquals(3, imp.getStackSize());
		// (Windows tells all in one listing: FolderListingTest.askedOnce; it asks for none, but where a security manager is to be asked too)
		if (!IJ.isWindows()) assertTrue("entries asked for at once: " + requests.most, requests.most >= 8);
		assertEquals(requests.opens.toString(), 3, requests.opens.size());
		assertEquals("opens of each TIFF by Java: " + requests.opens, new HashSet<Integer>(Collections.singleton(1)), new HashSet<Integer>(requests.opens.values()));
	}
}
