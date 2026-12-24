package edu.abc.berkeley;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.junit.After;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import ij.CompositeImage;
import ij.IJ;
import ij.ImagePlus;
import ij.ImageStack;
import ij.ParallelVirtualStack;
import ij.gui.Overlay;
import ij.gui.Roi;
import ij.io.FileSaver;
import ij.macro.Interpreter;
import ij.plugin.ParallelFolderOpener;
import ij.process.ByteProcessor;
import ij.process.ShortProcessor;

/**
 * A folder whose images do not fit in the heap opens whole, as a virtual stack
 * with the planes, order and labels it would have in memory, and a line in the
 * Log says so: at once if they cannot fit, or when the heap runs short while
 * they are read (in a JVM of its own). One that fits, however closely, opens
 * into memory; and of one that cannot be shown so the Log tells how much is
 * missing.
 */
public class FolderMemoryTest {

	private static final int W = 30, H = 20;
	private static final long PLANE = 2L * W * H;

	@Rule
	public TemporaryFolder tmp = new TemporaryFolder();

	private final PrintStream out = System.out;
	private final ByteArrayOutputStream said = new ByteArrayOutputStream();

	@BeforeClass
	public static void nativesRequired() {
		Natives.required();
	}

	@Before
	public void listen() {
		System.setOut(new PrintStream(said, true));
	}

	@After
	public void asOutsideTests() throws Exception {
		System.setOut(out);
		HeapFit.heapForTests = -1;
		// (files being read when a folder or list is given up are read to their end)
		assertTrue("heap still claimed", FailedStepTest.until(() -> HeapFit.claimed() == 0));
	}

	/** The Log's lines since the last call. */
	private String log() {
		String log = said.toString();
		said.reset();
		return log.trim();
	}

	private static ImagePlus open(File dir) {
		return ParallelFolderOpener.open(dir.getPath(), "", null);
	}

	/** The folder opened with a heap of that many bytes. */
	private static ImagePlus open(File dir, long heap) {
		HeapFit.heapForTests = heap;
		try {
			return open(dir);
		}
		finally {
			HeapFit.heapForTests = -1;
		}
	}

	private static void big(File f, int seed, int planes) {
		short[][] s = new short[planes][];
		for (int z = 0; z < planes; z++) s[z] = TiffFixture.plane(W, H, z, seed);
		new ParallelWriteNative().parallelWriteTiff(f.getPath(), s, W, H, planes, 16);
	}

	private File folder(String name, int files, int planes) throws IOException {
		File dir = tmp.newFolder(name);
		for (int i = 0; i < files; i++) big(new File(dir, String.format("run7_x%02d_y3.tif", i)), i, planes);
		return dir;
	}

	private File cameras(String name, int times, int planes) throws IOException {
		File dir = tmp.newFolder(name);
		for (int t = 0; t < times; t++)
			for (int c = 0; c < 2; c++) big(new File(dir, String.format("scan_Cam%s_ch0_t%04d.tif", c == 0 ? "A" : "B", t)), 2 * t + c, planes);
		return dir;
	}

	/** Everything but the display range (the first image's, as the others have not been read). */
	private static void assertAsInMemory(String what, ImagePlus memory, ImagePlus virtual) {
		assertFalse(what, memory.getStack().isVirtual());
		assertEquals(what, ParallelVirtualStack.class, virtual.getStack().getClass());
		assertArrayEquals(what, memory.getDimensions(), virtual.getDimensions());
		assertEquals(what, memory.getOpenAsHyperStack(), virtual.getOpenAsHyperStack());
		assertEquals(what, memory.getClass(), virtual.getClass());
		if (memory.isComposite()) assertEquals(what, ((CompositeImage) memory).getMode(), ((CompositeImage) virtual).getMode());
		assertEquals(what, memory.getTitle(), virtual.getTitle());
		assertEquals(what, memory.getBitDepth(), virtual.getBitDepth());
		assertEquals(what, memory.getCalibration().toString(), virtual.getCalibration().toString());
		ImageStack a = memory.getStack(), b = virtual.getStack();
		assertEquals(what, a.getSize(), b.getSize());
		for (int i = 1; i <= a.getSize(); i++) {
			assertArrayEquals(what + ", plane " + i, (short[]) a.getPixels(i), (short[]) b.getPixels(i));
			assertEquals(what + ", label " + i, a.getSliceLabel(i), b.getSliceLabel(i));
		}
	}

	private static String virtualLine(String title) {
		return title + ": opened as a virtual stack, which reads its planes as they are shown: ";
	}

	@Test
	public void aFolderThatCannotFitOpensWhole() throws Exception {
		File[] dirs = { folder("singles", 40, 1), folder("stacks", 12, 3), cameras("cameras", 6, 1), cameras("cameras of stacks", 5, 4) };
		for (File dir : dirs) {
			ImagePlus memory = open(dir);
			int n = memory.getStackSize();
			assertEquals("", log());
			ImagePlus imp = open(dir, HeapFit.needed(n, PLANE) - 1);
			String line = log();
			assertTrue(line, line.startsWith(virtualLine(dir.getName()) + "its "));
			assertEquals("one line: " + line, 1, line.split("\n").length);
			assertAsInMemory(dir.getName(), memory, imp);
		}
	}

	/** Only what is certain turns a folder virtual: planes that need the whole heap to the last byte are still read into it. */
	@Test
	public void aFolderThatFitsOpensIntoMemory() throws Exception {
		File dir = folder("fits", 40, 1), stacks = folder("stacks", 9, 4);
		assertFalse(open(dir, HeapFit.needed(40, PLANE)).getStack().isVirtual());
		assertFalse(open(stacks, HeapFit.needed(36, PLANE)).getStack().isVirtual());
		assertTrue(open(stacks, HeapFit.needed(36, PLANE) - 1).getStack().isVirtual());
		// A first file larger than the others: they are all looked at before
		File uneven = tmp.newFolder("uneven");
		for (int i = 0; i < 20; i++) big(new File(uneven, String.format("a%02d.tif", i)), i, i == 0 ? 9 : 1);
		ImagePlus imp = open(uneven, HeapFit.needed(28, PLANE));
		assertFalse(imp.getStack().isVirtual());
		assertEquals(28, imp.getStackSize());
		String[] names = uneven.list();
		Arrays.sort(names);
		FolderPlanes planes = FolderPlanes.of(uneven.getPath(), names, names, null, null, 16, true);
		HeapFit.heapForTests = HeapFit.needed(28, PLANE);
		assertTrue("told by the first alone", FolderPlanes.exceedMemory(TiffImage.describe(new File(uneven, "a00.tif").getPath()), 20));
		assertFalse(planes.exceedMemory());
		HeapFit.heapForTests--;
		assertTrue(planes.exceedMemory());
	}

	/** The images ImageJ has open count, each array of theirs once, and virtual ones not. */
	@Test
	public void openImagesCount() throws Exception {
		File dir = folder("beside", 40, 1);
		long need = HeapFit.needed(40, PLANE), other = HeapFit.needed(10, 2000);
		short[] same = new short[1000];
		ImageStack repeated = new ImageStack(40, 25), stack = new ImageStack(40, 25);
		for (int i = 0; i < 500; i++) repeated.addSlice(null, same);
		for (int i = 0; i < 9; i++) stack.addSlice(null, new short[1000]);
		ImagePlus[] shown = { new ImagePlus("one array", repeated), new ImagePlus("nine", stack), ParallelFolderOpener.open(dir.getPath(), "virtual", null) };
		boolean batch = Interpreter.batchMode;
		Interpreter.batchMode = true;
		try {
			for (ImagePlus imp : shown) Interpreter.addBatchModeImage(imp);
			// (an image that cannot be asked is not certain to stay)
			ImageStack broken = new ImageStack(40, 25) {
				@Override public Object getPixels(int n) { throw new IllegalStateException("broken"); }
			};
			broken.addSlice(null, new short[1000]);
			ImagePlus bad = new ImagePlus("broken", broken);
			Interpreter.addBatchModeImage(bad);
			assertFalse(HeapFit.exceeds(1, PLANE));
			Interpreter.removeBatchModeImage(bad);
			HeapFit.heapForTests = need + HeapFit.needed(1, 2000) + HeapFit.needed(9, 2000);
			assertTrue(HeapFit.heapForTests >= need + other);
			assertFalse(HeapFit.exceeds(40, PLANE));
			HeapFit.heapForTests--;
			assertTrue(HeapFit.exceeds(40, PLANE));
		}
		finally {
			HeapFit.heapForTests = -1;
			for (ImagePlus imp : shown) Interpreter.removeBatchModeImage(imp);
			Interpreter.batchMode = batch;
		}
	}

	/** A file of another size is left out, with the line it always had; one that ends early gives what it holds. */
	@Test
	public void filesThatDoNotBelongAreLeftOutAsInMemory() throws Exception {
		File dir = folder("mixed", 12, 1);
		new ParallelWriteNative().parallelWriteTiff(new File(dir, "run7_x05_y3.tif").getPath(), new short[][] { new short[(W + 4) * H] }, W + 4, H, 1, 16);
		ImagePlus memory = open(dir);
		String line = "run7_x05_y3.tif: wrong size; " + W + "x" + H + " expected, " + (W + 4) + "x" + H + " found";
		assertEquals(line, log());
		ImagePlus imp = open(dir, HeapFit.needed(11, PLANE) - 1);
		String lines = log();
		assertTrue(lines, lines.contains(line) && lines.contains(virtualLine("mixed")));
		assertEquals(2, lines.split("\n").length);
		assertAsInMemory("mixed", memory, imp);
		assertFalse(open(dir, HeapFit.needed(11, PLANE)).getStack().isVirtual());
		// (with so small a heap each file says that it is read as a virtual stack)
		lines = log();
		assertEquals("said once: " + lines, lines.indexOf("wrong size"), lines.lastIndexOf("wrong size"));
	}

	/** The files' overlays are not shown; the planes are. */
	@Test
	public void overlaysDoNotKeepAFolderFromOpeningWhole() throws Exception {
		File dir = folder("overlays", 6, 1);
		ImagePlus marked = new ImagePlus("m", new ShortProcessor(W, H));
		marked.setOverlay(new Overlay(new Roi(2, 3, 5, 6)));
		assertTrue(new FileSaver(marked).saveAsTiff(new File(dir, "run7_x00_y0.tif").getPath()));
		ImagePlus memory = open(dir);
		ImagePlus imp = open(dir, HeapFit.needed(7, PLANE) - 1);
		assertEquals("nor are they in memory", memory.getOverlay(), imp.getOverlay());
		assertAsInMemory("overlays", memory, imp);
	}

	/** Folders that cannot be shown so open into memory as before, whatever its size. */
	@Test
	public void otherFoldersOpenAsBefore() throws Exception {
		File png = folder("png", 6, 1), type = folder("type", 6, 1), plain = folder("plain", 6, 1);
		assertTrue(new FileSaver(new ImagePlus("p", new ShortProcessor(W, H))).saveAsPng(new File(png, "run7_x09.png").getPath()));
		assertFalse(open(png, 100).getStack().isVirtual());
		assertEquals(7, open(png, 100).getStackSize());
		assertTrue(new FileSaver(new ImagePlus("b", new ByteProcessor(W, H))).saveAsTiff(new File(type, "run7_x09.tif").getPath()));
		log();
		String before;
		try {
			before = String.valueOf(open(type).getStackSize());
		}
		catch (RuntimeException e) {
			before = e.toString();
		}
		String now;
		try {
			ImagePlus imp = open(type, 100);
			assertFalse(imp.getStack().isVirtual());
			now = String.valueOf(imp.getStackSize());
		}
		catch (RuntimeException e) {
			now = e.toString();
		}
		assertEquals(before, now);
		HeapFit.heapForTests = 100;
		assertFalse("converted", ParallelFolderOpener.open(plain.getPath(), "bitdepth=32", null).getStack().isVirtual());
		assertFalse("scaled", ParallelFolderOpener.open(plain.getPath(), "scale=50", null).getStack().isVirtual());
		assertFalse("its size given", ParallelFolderOpener.open(plain.getPath(), W + 2, H, "").getStack().isVirtual());
		HeapFit.heapForTests = -1;
		// A file that is no TIFF fails as before, by name
		Files.write(new File(plain, "run7_x03_y3.tif").toPath(), "none".getBytes("US-ASCII"));
		try {
			open(plain, 100);
			fail("a file that is no TIFF");
		}
		catch (RuntimeException e) {
			assertTrue(e.getMessage(), e.getMessage().contains("run7_x03_y3.tif"));
		}
	}

	// --- A heap that runs short for real ---

	private static final int SIDE = 700, FILES = 61;   // (planes of 957 KB: one in each of the heap's regions of 1 MB)

	private static String child(String... args) throws Exception {
		File bin = new File(System.getProperty("java.home"), "bin");
		File java = new File(bin, "java.exe").isFile() ? new File(bin, "java.exe") : new File(bin, "java");
		List<String> command = new ArrayList<String>(Arrays.asList(java.getPath(), "-Xmx64m", "-XX:+UseG1GC", "-Djava.awt.headless=true"));
		for (String p : new String[] { "pfv.natives.dir", "pfv.requireNatives" })
			if (System.getProperty(p) != null) command.add("-D" + p + "=" + System.getProperty(p));
		command.addAll(Arrays.asList("-cp", System.getProperty("java.class.path"), FolderMemoryTest.class.getName()));
		command.addAll(Arrays.asList(args));
		File log = File.createTempFile("child", ".log");
		try {
			Process child = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log).start();
			boolean ended = child.waitFor(120, TimeUnit.SECONDS);
			if (!ended) child.destroyForcibly().waitFor();
			String out = new String(Files.readAllBytes(log.toPath()), "UTF-8");
			assertTrue("did not end in 120 s:\n" + out, ended);
			assertEquals(out, 0, child.exitValue());
			return out;
		}
		finally {
			assertTrue(log.delete());
		}
	}

	private static short[] shorts(int value) {
		short[] s = new short[SIDE * SIDE];
		Arrays.fill(s, (short) value);
		return s;
	}

	/** Planes that would just fill the heap, which has other things in it too. */
	private File tooLarge(String name) throws IOException {
		File dir = tmp.newFolder(name);
		for (int i = 0; i < FILES; i++) {
			new ParallelWriteNative().parallelWriteTiff(new File(dir, String.format("p%02d.tif", i)).getPath(), new short[][] { shorts(1000 + i) }, SIDE, SIDE, 1, 16);
		}
		return dir;
	}

	@Test
	public void theHeapRunsShortWhileAFolderIsRead() throws Exception {
		File dir = tooLarge("short");
		new ParallelWriteNative().parallelWriteTiff(new File(dir, "p03 other.tif").getPath(), new short[1][SIDE], SIDE, 1, 1, 16);
		ImagePlus first = new ImagePlus("p", new ShortProcessor(SIDE, SIDE, shorts(1000), null));
		first.getCalibration().pixelWidth = first.getCalibration().pixelHeight = 0.25;
		first.getCalibration().setUnit("micron");
		assertTrue(new FileSaver(first).saveAsTiff(new File(dir, "p00.tif").getPath()));
		String out = child(dir.getPath());
		// (the first is calibrated, the others are not)
		assertTrue(out, out.contains("a pixel of 0.25 micron"));
		String line = "p03 other.tif: wrong size; ";
		assertTrue(out, out.contains(line));
		assertEquals("said once: " + out, out.indexOf(line), out.lastIndexOf(line));
		assertTrue(out, out.contains(virtualLine("short") + "Fiji's memory ran short"));
		assertEquals("one line says it: " + out, out.indexOf("opened as a virtual stack"), out.lastIndexOf("opened as a virtual stack"));
		assertTrue(out, out.contains("RESULT virtual true, " + FILES + " planes, all right true, errors in the Log false"));
		assertTrue(out, out.contains("the image's range for each plane: true, once it is set: true"));
		assertFalse(out, out.contains("Out of memory"));
		assertFalse(out, out.contains("missing"));
	}

	@Test
	public void theLogTellsHowMuchOfAFolderIsMissing() throws Exception {
		File dir = tooLarge("part");
		ImagePlus png = new ImagePlus("p", new ShortProcessor(SIDE, SIDE));
		assertTrue(new FileSaver(png).saveAsPng(new File(dir, "q.png").getPath()));
		String out = child(dir.getPath());
		java.util.regex.Matcher m = java.util.regex.Pattern.compile("part: opened in part only, as Fiji's memory ran short: (\\d+) of its " + (FILES + 1) + " files are missing or incomplete").matcher(out);
		assertTrue(out, m.find());
		java.util.regex.Matcher r = java.util.regex.Pattern.compile("RESULT virtual false, (\\d+) planes, all right true").matcher(out);
		assertTrue(out, r.find());
		assertEquals(out, FILES + 1, Integer.parseInt(m.group(1)) + Integer.parseInt(r.group(1)));
		assertTrue(out, out.contains("Out of memory"));
		assertTrue(out, out.contains("errors in the Log false"));
	}

	private static boolean ranged(ImagePlus imp) {
		ImageStack stack = imp.getStack();
		boolean same = true;
		for (int i = 1; i <= stack.getSize(); i += 7)
			same &= stack.getProcessor(i).getMin() == imp.getDisplayRangeMin() && stack.getProcessor(i).getMax() == imp.getDisplayRangeMax();
		return same;
	}

	/** Opens the folder args[0] and checks every plane it gives. */
	public static void main(String[] args) throws Exception {
		ImagePlus imp = open(new File(args[0]));
		ImageStack stack = imp.getStack();
		boolean right = true;
		for (int i = 1; i <= stack.getSize(); i++) {
			short[] p = (short[]) stack.getPixels(i);
			right &= p[0] == 999 + i && p[p.length - 1] == 999 + i;
		}
		System.out.println("RESULT virtual " + stack.isVirtual() + ", " + stack.getSize() + " planes, all right " + right + ", errors in the Log " + IJ.redirectingErrorMessages());
		System.out.println("a pixel of " + imp.getCalibration().pixelWidth + " " + imp.getCalibration().getUnit());
		boolean before = ranged(imp);
		imp.setDisplayRange(990, 1070);
		System.out.println("the image's range for each plane: " + before + ", once it is set: " + ranged(imp));
		System.exit(0);
	}
}
