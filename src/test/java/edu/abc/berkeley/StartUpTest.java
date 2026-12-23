package edu.abc.berkeley;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.File;
import java.lang.management.ManagementFactory;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;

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

	private static List<String> firstOpen(String when, String path, File natives) throws Exception {
		File java = new File(System.getProperty("java.home"), "bin/java.exe");
		if (!java.exists()) java = new File(System.getProperty("java.home"), "bin/java");
		File out = File.createTempFile("first", ".txt", new File(path).getParentFile());
		List<String> command = new ArrayList<String>(Arrays.asList(java.getPath(), "-Djava.awt.headless=true"));
		if (natives != null) command.add("-Dpfv.natives.dir=" + natives.getPath());
		command.addAll(Arrays.asList("-cp", System.getProperty("java.class.path"), FirstOpen.class.getName(), when, path));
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
