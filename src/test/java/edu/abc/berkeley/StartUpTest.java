package edu.abc.berkeley;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.junit.Assume.assumeTrue;

import java.io.File;
import java.lang.management.ManagementFactory;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import ij.ImagePlus;

/** What is loaded while the plugin's window opens, and the threads a small file's open starts. */
public class StartUpTest {

	@Rule
	public TemporaryFolder tmp = new TemporaryFolder();

	@BeforeClass
	public static void nativesRequired() {
		Natives.required();
	}

	/** Opens the file given in a JVM of its own, after the start-up thread, beside it, or without it; prints what happened. */
	public static class FirstOpen {
		public static void main(String[] args) throws Exception {
			String when = args[0];
			if (!when.equals("without")) {
				// (the plugin's run() starts with its window, which needs a display)
				Thread t = when.equals("window") ? ParallelFijiVisualizer.start(() -> System.out.println("window")) : ParallelFijiVisualizer.prepare();
				System.out.println("daemon " + t.isDaemon());
				if (!when.equals("beside")) {
					t.join();
					Field loaded = NativeLibraries.class.getDeclaredField("loaded");
					loaded.setAccessible(true);
					System.out.println("loaded " + loaded.get(null));
					// what draws large planes is ready, and nothing was opened or numbered for it
					if ((Boolean) loaded.get(null)) System.out.println("draws " + FastDrawing.compiled + ", next image " + new ImagePlus().getID() + ", windows " + ij.WindowManager.getImageCount());
				}
			}
			for (int k = 0; k < 2; k++) {
				try {
					System.out.println("open " + new PRT(args[1], false).getImp().getStackSize());
				}
				catch (Throwable e) {
					System.out.println("threw " + e);
				}
			}
			System.exit(0);
		}
	}

	/** What ImageJ's classes, and the plugin's progress, keep for the whole of Fiji: image numbers, folders, preferences, the Log, the status line. */
	private static Map<String, String> state() throws Exception {
		Map<String, String> state = new TreeMap<String, String>();
		for (String c : new String[] { "ij.IJ", "ij.ImagePlus", "ij.Macro", "ij.Menus", "ij.Prefs", "ij.WindowManager", "ij.gui.Roi", "ij.gui.Toolbar", "ij.io.FileOpener",
			"ij.io.OpenDialog", "ij.io.Opener", "ij.io.SaveDialog", "ij.plugin.ParallelFolderOpener", "ij.plugin.frame.Recorder",
			"edu.abc.berkeley.PRT", "edu.abc.berkeley.ProgressEstimator" }) {
			for (Field f : Class.forName(c).getDeclaredFields()) {
				if (!Modifier.isStatic(f.getModifiers()) || f.getType().isArray()) continue;
				f.setAccessible(true);
				state.put(c + "." + f.getName(), String.valueOf(f.get(null)));
			}
		}
		return state;
	}

	/** Runs the start-up thread in a JVM of its own, and prints what it has changed. */
	public static class Quiet {
		private static final List<byte[]> HELD = new ArrayList<byte[]>();

		public static void main(String[] args) throws Exception {
			if (args[0].equals("quits")) {
				// Fiji is quit while the file is there: the two readers about to open it wait for the end
				final AtomicBoolean first = new AtomicBoolean(true);
				FolderPrefetch.readsForTests = i -> {
					synchronized (first) {
						if (first.getAndSet(false)) System.out.println("quits, file there " + new File(NativeLibraries.unpackedTo, WarmUp.FILE).isFile());
					}
					System.exit(0);
				};
			}
			// (a file cannot be written over a folder)
			if (args[0].equals("cannot write")) WarmUp.writesForTests = f -> new File(f, "x").mkdirs();
			if (args[0].equals("debugging")) ij.IJ.debugMode = true;
			if (args[0].equals("heap")) for (long held = 0; held < Runtime.getRuntime().maxMemory() / 10 * 6; held += 1 << 16) HELD.add(new byte[1 << 16]);
			Map<String, String> before = state();
			Thread first = ParallelFijiVisualizer.prepare(), second = args[0].equals("twice") ? ParallelFijiVisualizer.prepare() : first;
			first.join();
			second.join();
			Map<String, String> after = state();
			after.entrySet().removeAll(before.entrySet());
			System.out.println("read " + TiffImage.described.get() + ", changed " + after + ", heap " + (HeapFit.claimed() + HeapFit.tracked())
				+ ", file there " + new File(NativeLibraries.unpackedTo, WarmUp.FILE).isFile() + ", draws " + FastDrawing.compiled);
			if (args[0].equals("cannot write")) new File(NativeLibraries.unpackedTo, WarmUp.FILE + "/x").delete();
			System.exit(0);
		}
	}

	/** (its file four times, each time as a plain one and as any other) */
	private static final String READ = "read 8, changed {}, heap 0, file there false, draws true";

	/** A folder for a JVM's temporary files, and that nothing is left in it (on Windows the libraries are, until the next start: they are in use). */
	private File temporary(String name) throws Exception {
		File dir = new File(tmp.getRoot(), name);
		assertTrue(dir.mkdir());
		return dir;
	}

	private static void nothingLeft(File dir) {
		String[] left = dir.list();
		if (!System.getProperty("os.name").startsWith("Windows")) assertEquals(Arrays.toString(left), 0, left.length);
		for (String natives : left) assertFalse(natives, new File(dir, natives + "/" + WarmUp.FILE).exists());
	}

	private List<String> quiet(String how, File temporary) throws Exception {
		return lines(how, File.createTempFile("quiet", ".txt", tmp.getRoot()), "-Xmx256m", "-Djava.io.tmpdir=" + temporary.getPath(), Quiet.class.getName(), how);
	}

	/** Java compiles ImageJ's search for the display range for the pixels it is rehearsed with: new lowest and highest ones come, but as rarely as in an image. */
	@Test
	public void rangeRehearsedAsInAnImage() {
		short[] s = WarmUp.rangePixels(1 << 16);
		int min = s[0] & 0xffff, max = min, lower = 0, higher = 0;
		for (short p : s) {
			int v = p & 0xffff;
			if (v < min) {
				min = v;
				lower++;
			}
			else if (v > max) {
				max = v;
				higher++;
			}
		}
		assertTrue(lower + " lower", lower >= 10 && lower <= s.length / 1000);
		assertTrue(higher + " higher", higher >= 10 && higher <= s.length / 1000);
	}

	/** The start-up thread reads a small folder, and nothing tells of it afterwards. */
	@Test
	public void leavesNoTrace() throws Exception {
		File dir = temporary("tmp");
		assertEquals(Arrays.asList(READ), quiet("runs", dir));
		nothingLeft(dir);
	}

	@Test
	public void quitWhileItReads() throws Exception {
		File dir = temporary("tmp");
		assertEquals(Arrays.asList("quits, file there true"), quiet("quits", dir));
		nothingLeft(dir);
	}

	/** A file that cannot be written is not said, and what follows is done. */
	@Test
	public void fileThatCannotBeWritten() throws Exception {
		File dir = temporary("tmp");
		assertEquals(Arrays.asList(READ.replace("read 8", "read 0")), quiet("cannot write", dir));
		nothingLeft(dir);
	}

	/** Two windows opened one right after the other: the file is there once, and read by one thread's readers. */
	@Test
	public void twoWindows() throws Exception {
		for (int k = 0; k < 5; k++) {
			File dir = temporary("tmp" + k);
			assertEquals(Arrays.asList(READ), quiet("twice", dir));
			nothingLeft(dir);
		}
	}

	/** Nothing is read where the Log would show it, or where it could have a nearly full heap collected. */
	@Test
	public void readsNothing() throws Exception {
		for (String when : new String[] { "debugging", "heap" })
			assertEquals(when, Arrays.asList(READ.replace("read 8", "read 0")), quiet(when, temporary(when)));
	}

	/** Two Fijis started at once share the folder of temporary files, here of a user whose name is not ASCII. */
	@Test
	public void twoAtOnce() throws Exception {
		assumeTrue("Java names files in another encoding than UTF-8", File.separatorChar == '\\' || "UTF-8".equals(System.getProperty("sun.jnu.encoding")));
		File dir = temporary("Zo\u00eb");
		ExecutorService two = Executors.newFixedThreadPool(2);
		try {
			List<Future<List<String>>> said = new ArrayList<Future<List<String>>>();
			for (int k = 0; k < 2; k++) said.add(two.submit(() -> quiet("runs", dir)));
			for (Future<List<String>> f : said) assertEquals(Arrays.asList(READ), f.get());
		}
		finally {
			two.shutdownNow();
		}
		nothingLeft(dir);
	}

	private static List<String> firstOpen(String when, String path, File natives) throws Exception {
		File out = File.createTempFile("first", ".txt", new File(path).getParentFile());
		if (natives == null) return lines(when, out, FirstOpen.class.getName(), when, path);
		return lines(when, out, "-Dpfv.natives.dir=" + natives.getPath(), FirstOpen.class.getName(), when, path);
	}

	/** What a JVM of its own prints (to out), given these arguments after the class path. */
	private static List<String> lines(String when, File out, String... arguments) throws Exception {
		File java = new File(System.getProperty("java.home"), "bin/java.exe");
		if (!java.exists()) java = new File(System.getProperty("java.home"), "bin/java");
		List<String> command = new ArrayList<String>(Arrays.asList(java.getPath(), "-Djava.awt.headless=true", "-cp", System.getProperty("java.class.path")));
		command.addAll(Arrays.asList(arguments));
		Process p = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(out).start();
		if (!p.waitFor(60, TimeUnit.SECONDS)) {
			p.destroyForcibly();
			fail(when + ": still opening after 60 s");
		}
		List<String> lines = new ArrayList<String>();
		for (String line : Files.readAllLines(out.toPath(), StandardCharsets.UTF_8))
			if (!line.startsWith("SLF4J") && !line.startsWith("Picked up") && !line.startsWith("WARNING")) lines.add(line);
		return lines;
	}

	/** Libraries that cannot be loaded are explained by the first open as before, once, and nothing else is said. */
	@Test
	public void librariesThatCannotLoad() throws Exception {
		String path = TiffFixture.write(new File(tmp.getRoot(), "a.tif"), new TiffFixture.Layout(16, 1, 1)).getPath();
		File empty = tmp.newFolder("no natives");
		List<String> without = firstOpen("without", path, empty);
		assertEquals(without.toString(), 2, without.size());
		assertTrue(without.get(0), without.get(0).startsWith("threw java.lang.UnsatisfiedLinkError"));
		assertTrue(without.get(0), without.get(0).contains(empty.getName()));
		List<String> expected = new ArrayList<String>(without);
		expected.add(0, "daemon true");
		assertEquals(expected, firstOpen("beside", path, empty));
		expected.add(1, "loaded false");
		assertEquals(expected, firstOpen("after", path, empty));
	}

	/** (-2 is the first number ImageJ gives) */
	private static final String READY = "draws true, next image -2, windows 0";

	@Test
	public void theFirstOpenBesideIt() throws Exception {
		String path = TiffFixture.write(new File(tmp.getRoot(), "a.tif"), new TiffFixture.Layout(16, 1, 1)).getPath();
		assertEquals(Arrays.asList("daemon true", "open 4", "open 4"), firstOpen("beside", path, null));
		assertEquals(Arrays.asList("daemon true", "loaded true", READY, "open 4", "open 4"), firstOpen("after", path, null));
		assertEquals(Arrays.asList("window", "daemon true", "loaded true", READY, "open 4", "open 4"), firstOpen("window", path, null));
	}

	/**
	 * Damaged files whose strip lists claim to go on far past the end of the
	 * file: ImageJ's description, which asks for every byte of them, took over
	 * a minute, before the pixels' error.
	 */
	@Test(timeout = 60_000)
	public void damagedStripCounts() throws Exception {
		new PRT(TiffFixture.write(new File(tmp.getRoot(), "a.tif"), new TiffFixture.Layout(16, 1, 1)).getPath(), false);
		String[] what = { "counts 1M", "offsets 1M", "both 1M", "both 5M" };
		int[][] counts = { { 1, 1_000_000 }, { 1_000_000, 1 }, { 1_000_000, 1_000_000 }, { 5_000_000, 5_000_000 } };
		int opened = 0;
		for (int k = 0; k < counts.length; k++) {
			String path = ImageJDescriptionTest.strips(new File(tmp.getRoot(), "d" + k + ".tif"), counts[k][0], counts[k][1]).getPath();
			int asked = ImageJDescription.asked.get();
			long t0 = System.nanoTime();
			try {
				assertEquals(what[k], 64, new PRT(path, false).getImp().getWidth());
				opened++;
			}
			catch (RuntimeException | Error e) {
				if (e instanceof AssertionError) throw e;
				assertEquals(what[k] + ": described before the pixels failed", asked, ImageJDescription.asked.get());
			}
			long ms = (System.nanoTime() - t0) / 1_000_000;
			assertTrue(what[k] + ": " + ms + " ms", ms < 5000);
		}
		assertEquals("the one whose counts alone are wrong opens", 1, opened);
	}

	/** A small file's description is read on the thread that opens it: a thread for each file cost more than reading it. */
	@Test
	public void noThreadForASmallFile() throws Exception {
		String small = TiffFixture.write(new File(tmp.getRoot(), "small.tif"), new TiffFixture.Layout(16, 1, 1).size(20, 10, 1).oneBlock(false)).getPath();
		String deep = TiffFixture.write(new File(tmp.getRoot(), "deep.tif"),
			new TiffFixture.Layout(16, 1, 1).size(8, 4, PRT.DIRECTORIES_AT_ONCE + 1).oneBlock(false)).getPath();
		for (int warm = 0; warm < 3; warm++) new PRT(small, false);
		long before = ManagementFactory.getThreadMXBean().getTotalStartedThreadCount();
		for (int k = 0; k < 20; k++) new PRT(small, false);
		long started = ManagementFactory.getThreadMXBean().getTotalStartedThreadCount() - before;
		assertTrue(started + " threads for 20 files", started < 10); // (Swing's and ImageJ's own come and go)
		ImagePlus imp = new PRT(deep, false).getImp();
		assertEquals(PRT.DIRECTORIES_AT_ONCE + 1, imp.getStackSize());
		assertFalse("described beside the pixels", imp.getOriginalFileInfo() == null || imp.getOriginalFileInfo().width != 8);
	}

	/** Opening a small file takes few requests of the storage: ImageJ's description took 158, one for each byte. */
	@Test
	public void fewRequestsForASmallFile() throws Exception {
		String small = TiffFixture.write(new File(tmp.getRoot(), "small.tif"), new TiffFixture.Layout(16, 1, 1).size(20, 10, 1).oneBlock(false)).getPath();
		for (int warm = 0; warm < 3; warm++) new PRT(small, false);
		long before = ImageJDescriptionTest.requests();
		for (int k = 0; k < 20; k++) new PRT(small, false);
		long made = ImageJDescriptionTest.requests() - before;
		assertTrue(made + " requests for 20 files", made < 20 * 40);
	}
}
