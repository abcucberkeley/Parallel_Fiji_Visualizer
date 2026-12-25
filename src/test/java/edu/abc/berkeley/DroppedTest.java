package edu.abc.berkeley;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.junit.Assume.assumeTrue;

import java.awt.EventQueue;
import java.awt.GraphicsEnvironment;
import java.awt.HeadlessException;
import java.awt.datatransfer.DataFlavor;
import java.awt.datatransfer.Transferable;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.PrintStream;
import java.io.RandomAccessFile;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.stream.Collectors;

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
import ij.Prefs;
import ij.VirtualStack;
import ij.WindowManager;
import ij.io.FileSaver;
import ij.macro.Interpreter;
import ij.measure.Calibration;
import ij.plugin.ParallelFolderOpener;
import ij.process.ImageProcessor;
import ij.process.ShortProcessor;

/**
 * Files dropped on the window together open as each of them does dropped
 * alone: the same images, lines in the Log and errors, however the readers
 * share them.
 */
public class DroppedTest {

	private static final int W = 40, H = 30, MB = 1_000_000;

	@Rule
	public TemporaryFolder tmp = new TemporaryFolder();
	private boolean batch, inverting;
	private PrintStream out, err;
	private final ByteArrayOutputStream said = new ByteArrayOutputStream();

	@BeforeClass
	public static void nativesRequired() {
		Natives.required();
	}

	/** Shown images go to ImageJ's list of a macro's images, in order, and the Log's lines and dialogs' messages to standard output. */
	@Before
	public void withoutWindows() {
		batch = Interpreter.batchMode;
		inverting = Prefs.useInvertingLut;
		Interpreter.batchMode = true;
		out = System.out;
		err = System.err;
		System.setOut(new PrintStream(said, true));
		// (the errors' stack traces)
		System.setErr(new PrintStream(new ByteArrayOutputStream(), true));
		// The order holds however slow the machine is
		FolderPrefetch.patience = 60_000;
		// (on a Mac's disk and up to 3 cores small files get a thread each)
		FolderPrefetch.macDiskForTests = p -> false;
	}

	@After
	public void asOutsideTests() throws Exception {
		System.setOut(out);
		System.setErr(err);
		HeapFit.heapForTests = -1;
		HeapFit.allocatedForTests = null;
		FolderPrefetch.readsForTests = null;
		FolderPrefetch.losesForTests = null;
		FolderPrefetch.macDiskForTests = null;
		FolderPrefetch.lookEvery = 1000;
		FolderPrefetch.patience = 50;
		PRT.readsForTests = null;
		System.clearProperty("pfv.forceVirtual");
		System.clearProperty(FolderPrefetch.READERS_PROPERTY);
		new ImagePlus().setGlobalCalibration(null);
		Prefs.useInvertingLut = inverting;
		finish();
		shown();
		Interpreter.batchMode = batch;
		WindowManager.setTempCurrentImage(null);
		assertEquals("heap still claimed", 0, HeapFit.claimed());
	}

	/** Waits until no thread that opens something is left: none is ever to hang. */
	private static void finish() throws Exception {
		long end = System.nanoTime() + 120_000_000_000L;
		// (a thread just started may not be listed yet, while the one that started it no longer is: none twice in a row)
		for (int none = 0; none < 2; Thread.sleep(5)) {
			List<String> left = threads();
			none = left.isEmpty() ? none + 1 : 0;
			assertTrue("still running: " + left, System.nanoTime() < end);
		}
	}

	private static List<String> threads() {
		// (not by getAllStackTraces: it lists the threads and then leaves out those that have ended
		// since, and so can miss both one that opens and those that it has just started)
		ThreadGroup all = Thread.currentThread().getThreadGroup();
		while (all.getParent() != null) all = all.getParent();
		Thread[] threads = new Thread[all.activeCount() + 1000];
		return Arrays.stream(threads, 0, all.enumerate(threads)).map(Thread::getName).filter(n -> n.equals("PFV open") || n.startsWith("PFV folder reader")).collect(Collectors.toList());
	}

	/** The images shown, in that order; they are open no longer. */
	private static List<ImagePlus> shown() {
		List<ImagePlus> images = new ArrayList<ImagePlus>();
		int[] ids = WindowManager.getIDList();
		if (ids != null) for (int id : ids) images.add(WindowManager.getImage(id));
		for (ImagePlus imp : images) Interpreter.removeBatchModeImage(imp);
		return images;
	}

	private List<String> lines() {
		List<String> lines = new ArrayList<String>();
		for (String line : said.toString().split("\\R")) if (!line.isEmpty()) lines.add(line);
		said.reset();
		return lines;
	}

	/** The lines, but for the names that the dialogs about files dropped together begin with where the message has none. */
	private List<String> withoutNames(List<File> files) {
		List<String> lines = lines();
		for (File f : files) lines.replaceAll(l -> l.replace(f.getName() + " was not opened: ", ""));
		return lines;
	}

	private static List<String> titles(List<ImagePlus> images) {
		return images.stream().map(ImagePlus::getTitle).collect(Collectors.toList());
	}

	private static List<String> names(List<File> files) {
		return files.stream().map(File::getName).collect(Collectors.toList());
	}

	private static List<ImagePlus> dropped(List<File> files) throws Exception {
		Dropped.open(files);
		finish();
		return shown();
	}

	private File tiff(String name, int planes, int seed) {
		File f = new File(tmp.getRoot(), name);
		short[][] s = new short[planes][W * H];
		for (int k = 0; k < planes; k++) for (int i = 0; i < W * H; i++) s[k][i] = (short) (seed * 101 + k * 13 + i);
		new ParallelWriteNative().parallelWriteTiff(f.getPath(), s, W, H, planes, 16);
		return f;
	}

	private List<File> tiffs(String name, int n) {
		List<File> files = new ArrayList<File>();
		for (int k = 0; k < n; k++) files.add(tiff(String.format("%s%03d.tif", name, k), 1 + k % 3, k));
		return files;
	}

	private File text(String name) throws Exception {
		return Files.write(new File(tmp.getRoot(), name).toPath(), "this is no image".getBytes(StandardCharsets.UTF_8)).toFile();
	}

	/** Images and other items of every kind, some of which cannot be opened. */
	private List<File> items() throws Exception {
		List<File> files = new ArrayList<File>();
		for (int k = 0; k < 40; k++) {
			String name = String.format("item%02d", k);
			if (k % 4 == 0) files.add(tiff(name + (k % 8 == 0 ? ".tif" : ".TIFF"), 1 + k % 5, k));
			else if (k % 4 == 1) {
				// ImageJ's, cut short, so that opening it says something
				File cut = TiffFixture.write(new File(tmp.getRoot(), name + ".tif"), new TiffFixture.Layout(16, 1, 1));
				if (k % 8 == 1) {
					try (RandomAccessFile f = new RandomAccessFile(cut, "rw")) {
						f.setLength(cut.length() - 13 * 7 * 2 * (1 + k % 3));
					}
				}
				files.add(cut);
			}
			else if (k % 4 == 2) {
				ImagePlus imp = IJ.createImage(name, "16-bit ramp", W, H + k, 1 + k % 3);
				Calibration cal = imp.getCalibration();
				cal.pixelWidth = cal.pixelHeight = 0.1 + k;
				cal.setUnit("micron");
				File f = new File(tmp.getRoot(), name + ".tif");
				IJ.saveAsTiff(imp, f.getPath());
				files.add(f);
			}
			else {
				File f = new File(tmp.getRoot(), name);
				ZarrFixture.writeV2(f, new long[] { H, W + k, 3 }, new long[] { 16, 16, 2 }, 'F', null);
				files.add(f);
			}
		}
		files.add(3, text("text.tif"));
		files.add(9, text("picture.png"));
		files.add(12, new File(tmp.getRoot(), "gone.tif"));
		files.add(20, tmp.newFolder("empty.zarr"));
		files.add(21, new File(tmp.getRoot(), "gone.png"));
		// A Zarr that holds one of an unknown size, and one named as a TIFF
		File group = tmp.newFolder("group");
		Files.write(new File(group, ".zgroup").toPath(), "{\"zarr_format\":2}".getBytes(StandardCharsets.UTF_8));
		ZarrFixture.writeV2(new File(group, "0"), new long[] { H, W, 3 }, new long[] { 16, 16, 2 }, 'F', null);
		files.add(25, group);
		File named = new File(tmp.getRoot(), "zarr.tif");
		ZarrFixture.writeV2(named, new long[] { H, W, 2 }, new long[] { 16, 16, 2 }, 'F', null);
		files.add(30, named);
		return files;
	}

	/** With the user's setting, an image that is opened by itself is shown before it is read. */
	@Test
	public void theFirstPlaneAtOnce() throws Exception {
		File zarr = new File(tmp.getRoot(), "one.zarr");
		ZarrFixture.writeV2(zarr, new long[] { H, W, 5 }, new long[] { 16, 16, 2 }, 'F', null);
		AtomicInteger early = new AtomicInteger();
		Opening.least = 1;
		Opening.beforeRead = early::incrementAndGet;
		try {
			for (boolean wanted : new boolean[] { false, true }) {
				Prefs.set(Opening.KEY, wanted);
				for (List<File> files : Arrays.asList(Arrays.asList(tiff("one.tif", 5, 1)), Arrays.asList(tiff("two.tif", 5, 2), zarr), Arrays.asList(zarr))) {
					Dropped.open(files);
					finish();
					HeldOpening.settle(); // (they are shown on the event thread)
					assertEquals(files.size(), shown().size());
				}
				assertEquals(wanted ? 4 : 0, early.get());
			}
		}
		finally {
			Prefs.set(Opening.KEY, false);
			HeldOpening.asOutsideTests();
		}
	}

	/** Among many files dropped too: with the setting, those that are opened by themselves are shown before they are read, and in the end every image is the same. */
	@Test
	public void theFirstPlaneOfTheBigOnesAmongMany() throws Exception {
		List<File> files = items();
		File big = megabytes("big", 1, 6, true).get(0);
		lengthen(big, 68);
		files.add(5, big);
		AtomicInteger early = new AtomicInteger();
		Opening.beforeRead = early::incrementAndGet;
		Opening.least = 1;
		List<Map<String, String>> images = new ArrayList<Map<String, String>>();
		try {
			for (boolean wanted : new boolean[] { false, true }) {
				Prefs.set(Opening.KEY, wanted);
				Map<String, String> all = new TreeMap<String, String>();
				Dropped.open(files);
				finish();
				HeldOpening.settle();
				for (ImagePlus imp : shown()) assertNull(all.put(imp.getTitle(), HeldOpening.sum(imp) + HeldOpening.about(imp)));
				images.add(all);
				// (the big one, the Zarr group and the Zarr named as a TIFF; the readers' are not)
				assertEquals(wanted ? 3 : 0, early.get());
			}
		}
		finally {
			Prefs.set(Opening.KEY, false);
			HeldOpening.asOutsideTests();
		}
		assertTrue(images.get(0).containsKey("big000.tif"));
		assertEquals(images.get(0), images.get(1));
	}

	/** Files dropped beside a folder that is shown while it is read: all of its planes count, and every file opens. */
	@Test
	public void besideAFolderBeingRead() throws Exception {
		File dir = moved(megabytes("f", 10, 8, true), tmp.newFolder("folder"));
		Object[] planes = folder(dir, "").getStack().getImageArray().clone();
		List<File> files = megabytes("d", 12, 8, true);
		CountDownLatch reads = new CountDownLatch(1), go = new CountDownLatch(1);
		PRT.readsForTests = path -> {
			if (!path.endsWith("f005.tif")) return;
			reads.countDown();
			try {
				assertTrue(go.await(60, TimeUnit.SECONDS));
			}
			catch (InterruptedException e) {
				throw new RuntimeException(e);
			}
		};
		Opening.least = 1;
		Prefs.set(Opening.KEY, true);
		Thread opener = new Thread(() -> ParallelFolderOpener.dropped(dir.getPath(), "", null));
		try {
			room(80, 80 + 40);
			HeapFit.heapForTests += HeapFit.heapForTests / 7; // (the planes shown early)
			opener.start();
			assertTrue(reads.await(60, TimeUnit.SECONDS));
			long left = HeapFit.heap() - HeapFit.needed(80, MB);
			// (with six cores or more the readers are at that file before the opener shows the first one, from when on the
			// whole folder counts; and until they are done with the others, claims come and go between the two sums)
			assertTrue("the folder counts whole: " + left + ", at first " + (HeapFit.room() + HeapFit.claimed()), FailedStepTest.until(() -> HeapFit.room() + HeapFit.claimed() == left));
			Dropped.open(files);
			for (long end = System.nanoTime() + 60_000_000_000L; WindowManager.getImageCount() < 13 || threads().contains("PFV open"); Thread.sleep(5))
				assertTrue("shown: " + WindowManager.getImageCount(), System.nanoTime() < end);
		}
		finally {
			go.countDown();
			opener.join(60_000);
			HeldOpening.settle();
			HeldOpening.settle();
			HeldOpening.asOutsideTests();
		}
		List<ImagePlus> images = shown();
		ImagePlus early = images.remove(0);
		assertEquals("folder", early.getTitle());
		assertEquals(names(files), titles(images));
		assertTrue("all in memory", virtual(images) > 0);
		assertEquals(80, early.getStackSize());
		for (int n = 1; n <= 80; n++) assertArrayEquals("plane " + n, (byte[]) planes[n - 1], (byte[]) early.getStack().getPixels(n));
	}

	/** Under ImageJ's inverting lookup table an 8-bit file is opened as without the setting after all, with all that its description says. */
	@Test
	public void anInvertedOneKeepsItsDescription() throws Exception {
		ImagePlus made = IJ.createImage("inverted", "8-bit ramp", W, H, 3);
		made.getCalibration().pixelWidth = 0.25;
		made.getCalibration().setUnit("micron");
		// (longer than what may be left in memory of a file that is closed)
		made.setProperty("Info", String.join("", Collections.nCopies(30_000, "what it is ")));
		File f = new File(tmp.getRoot(), "inverted.tif");
		IJ.saveAsTiff(made, f.getPath());
		new PRT(f.getPath(), false); // (the first of all is described on a thread of its own)
		Opening.least = 1;
		Prefs.set(Opening.KEY, true);
		Prefs.useInvertingLut = true;
		try {
			ImagePlus imp = PRT.dropped(f.getPath()).getImp();
			assertEquals(HeldOpening.about(new PRT(f.getPath(), false).getImp()), HeldOpening.about(imp));
			assertEquals("micron", imp.getCalibration().getUnit());
		}
		finally {
			HeldOpening.asOutsideTests();
		}
	}

	/** Java's open of a file that is shown with its first plane is closed before: whoever sees the image may delete the file. */
	@Test
	public void closedBeforeItIsShown() throws Exception {
		File f = tiff("closed.tif", 5, 1);
		List<String> events = Collections.synchronizedList(new ArrayList<String>());
		PRT.closedForTests = file -> {
			try {
				events.add(file.file.getFD().valid() ? "open" : "closed");
			}
			catch (IOException e) {
				throw new AssertionError(e);
			}
		};
		Opening.least = 1;
		Opening.showsForTests = imp -> events.add("shown");
		Prefs.set(Opening.KEY, true);
		try {
			PRT.dropped(f.getPath());
			HeldOpening.settle();
		}
		finally {
			PRT.closedForTests = null;
			HeldOpening.asOutsideTests();
		}
		assertEquals(Arrays.asList("closed", "shown"), events);
	}

	/** Every item opens, or fails, as it does dropped by itself, which goes no other way than it did. */
	@Test
	public void eachAsDroppedAlone() throws Exception {
		List<File> files = items();
		Map<String, ImagePlus> alone = new TreeMap<String, ImagePlus>();
		List<String> log = new ArrayList<String>();
		for (File f : files) {
			for (ImagePlus imp : dropped(Collections.singletonList(f))) assertNull(alone.put(f.getName(), imp));
			List<String> lines = lines();
			assertEquals(f + ": " + lines, 1, (alone.containsKey(f.getName()) ? 1 : 0) + (lines.isEmpty() || lines.get(0).contains("ends early") ? 0 : 1));
			log.addAll(lines);
		}
		List<ImagePlus> together = dropped(files);
		List<String> lines = withoutNames(files);
		Collections.sort(log);
		Collections.sort(lines);
		assertEquals(log, lines);
		assertEquals(42, alone.size());
		assertEquals(alone.size(), together.size());
		HashSet<Integer> numbers = new HashSet<Integer>();
		for (ImagePlus imp : together) {
			String name = imp.getOriginalFileInfo().fileName;
			FolderPrefetchTest.assertSameImage(name, alone.remove(name), imp);
			assertTrue("number twice", numbers.add(imp.getID()));
		}
	}

	@Test
	public void inTheOrderDropped() throws Exception {
		List<File> files = tiffs("b", 40);
		Collections.reverse(files);
		List<ImagePlus> images = dropped(files);
		assertEquals(names(files), titles(images));
		for (ImagePlus imp : images) assertTrue("gets ImageJ's menu bar on a Mac when it is used", imp.setIJMenuBar);
		for (int n : new int[] { 2, 3 }) assertEquals(n + " files", new HashSet<String>(names(files.subList(0, n))), new HashSet<String>(titles(dropped(files.subList(0, n)))));
		assertEquals(Collections.emptyList(), dropped(Collections.emptyList()));
	}

	/** On a Mac no window but the last takes ImageJ's menu bar as it is shown, and while a file takes long the one in front gets it. */
	@Test
	public void theMenuBar() throws Exception {
		MenuBar bar = new MenuBar(true);
		List<ImagePlus> images = bar.dropped(tiffs("m", 8), 3, () -> bar.given.contains("m002.tif"));
		assertEquals(8, images.size());
		assertEquals(Collections.singletonList("m007.tif"), bar.asked);
		assertTrue("the menu bar came while the fourth was awaited", bar.came);
		// (on a slow machine also after others)
		assertTrue(bar.given.toString(), bar.given.contains("m002.tif"));
		assertEquals("m007.tif", bar.given.get(bar.given.size() - 1));
	}

	/** Files that do not open take the menu bar nowhere, and the image shown last has it at the end if they are the last ones. */
	@Test
	public void theMenuBarBesideFilesThatDoNotOpen() throws Exception {
		List<File> files = tiffs("m", 4);
		for (int k = 0; k < 30; k++) files.add(2, text("text" + k + ".tif"));
		files.add(text("last.tif"));
		MenuBar bar = new MenuBar(true);
		// (awaited after those 30: a move for each would come with the first)
		List<ImagePlus> images = bar.dropped(files, 33, () -> {
			if (!bar.given.contains("m002.tif")) return false;
			Thread.sleep(500);
			return true;
		});
		assertEquals(names(tiffs("m", 4)), titles(images));
		assertEquals(Collections.emptyList(), bar.asked);
		assertTrue("the menu bar came while the last image was awaited", bar.came);
		assertTrue(bar.given.toString(), bar.given.contains("m002.tif") && bar.given.size() < 20);
		assertEquals("m003.tif", bar.given.get(bar.given.size() - 1));
	}

	/** While images keep coming no window is given the menu bar but the last one, at the end, and nothing is left of what waits for a pause. */
	@Test
	public void theMenuBarWhileImagesKeepComing() throws Exception {
		MenuBar bar = new MenuBar(true);
		bar.pause = 100; // (all together take longer than the second after which the window in front gets it)
		assertEquals(24, bar.dropped(tiffs("m", 24), -1, null).size());
		assertEquals("m023.tif", bar.given.get(bar.given.size() - 1));
		// (none, but on a machine that stood still for so long)
		int pauses = 0;
		for (int k = 1; k < 24; k++) if (bar.times.get(k) - bar.times.get(k - 1) > 900_000_000L) pauses++;
		assertTrue(bar.given + " after " + pauses + " pauses", bar.given.size() - 1 <= pauses);
		assertTrue("its thread goes on", FailedStepTest.until(() -> Thread.getAllStackTraces().keySet().stream().noneMatch(t -> t.getName().equals("PFV menu bar"))));
	}

	/** A file by itself is shown as ImageJ shows it, and so is the only image of a drop, whichever of its files that is. */
	@Test
	public void theMenuBarOfOneImage() throws Exception {
		File one = tiffs("m", 1).get(0);
		List<File> texts = Arrays.asList(text("a.tif"), text("b.tif"), text("c.tif"), text("d.tif"));
		MenuBar bar = new MenuBar(true);
		assertEquals(1, bar.dropped(Collections.singletonList(one), -1, null).size());
		assertEquals("(not among those opened together)", Collections.emptyList(), bar.given);
		for (int k = 0; k <= 4; k++) {
			List<File> files = new ArrayList<File>(texts);
			files.add(k, one);
			bar = new MenuBar(true);
			assertEquals(1, bar.dropped(files, -1, null).size());
			assertEquals(k == 4 ? Collections.singletonList("m000.tif") : Collections.emptyList(), bar.asked);
			assertEquals("m000.tif", bar.given.get(bar.given.size() - 1));
		}
		bar = new MenuBar(true);
		assertEquals(0, bar.dropped(texts, -1, null).size());
		assertEquals(Collections.emptyList(), bar.given);
	}

	/** Where the user switched off that ImageJ moves its menu bar, as it is on other systems, no window takes it. */
	@Test
	public void theMenuBarSwitchedOff() throws Exception {
		MenuBar bar = new MenuBar(false);
		long start = System.nanoTime();
		assertEquals(8, bar.dropped(tiffs("m", 8), 3, () -> System.nanoTime() - start > 2_500_000_000L).size());
		assertEquals(Collections.emptyList(), bar.asked);
		// (at the end, when the setting may be on again)
		assertEquals(Collections.singletonList("m007.tif"), bar.given);
	}

	/** Files dropped where ImageJ moves its menu bar to the window in front, as on a Mac, or where the user switched that off. */
	private static final class MenuBar {
		/** The images that asked for it as they were shown, and the last one shown each time that the window in front was given it. */
		private final List<String> asked = Collections.synchronizedList(new ArrayList<String>()), given = Collections.synchronizedList(new ArrayList<String>());
		private final boolean on;
		private volatile boolean came;
		/** How long each image takes before it is shown, and when that began. */
		private int pause;
		private final List<Long> times = Collections.synchronizedList(new ArrayList<Long>());

		private MenuBar(boolean on) {
			this.on = on;
		}

		/** The images shown; the file at that index is awaited until then. */
		private List<ImagePlus> dropped(List<File> files, int awaited, FailedStepTest.Condition until) throws Exception {
			boolean usual = Prefs.setIJMenuBar;
			Consumer<ImagePlus> menuBar = Dropped.menuBar;
			Prefs.setIJMenuBar = on;
			Dropped.showsForTests = imp -> {
				if (imp.setIJMenuBar()) asked.add(imp.getTitle());
				times.add(System.nanoTime());
				if (pause > 0) IJ.wait(pause);
			};
			Dropped.menuBar = imp -> {
				menuBar.accept(imp);
				given.add(imp.getTitle());
			};
			FolderPrefetch.readsForTests = i -> {
				try {
					if (i == awaited) came = FailedStepTest.until(until);
				}
				catch (Exception e) {
					throw new RuntimeException(e);
				}
			};
			try {
				List<ImagePlus> images = DroppedTest.dropped(files);
				assertEquals("ImageJ's setting", on, Prefs.setIJMenuBar);
				for (ImagePlus imp : images) assertTrue("gets it when it is used", imp.setIJMenuBar);
				return images;
			}
			finally {
				Prefs.setIJMenuBar = usual;
				Dropped.menuBar = menuBar;
				Dropped.showsForTests = null;
				FolderPrefetch.readsForTests = null;
			}
		}
	}

	/** The drop returns while nothing is read yet, and a file that takes long holds up none of the others, however many. */
	@Test
	public void aFileThatTakesLong() throws Exception {
		FolderPrefetch.patience = 0;
		List<File> files = tiffs("w", 60);
		CountDownLatch go = new CountDownLatch(1), slow = new CountDownLatch(1);
		FolderPrefetch.readsForTests = i -> {
			try {
				assertTrue(go.await(60, TimeUnit.SECONDS));
				if (i == 2) assertTrue(slow.await(60, TimeUnit.SECONDS));
			}
			catch (InterruptedException e) {
				throw new RuntimeException(e);
			}
		};
		Dropped.open(files);
		int[] ids = WindowManager.getIDList();
		assertNull("opened before the drop returned", ids);
		go.countDown();
		for (long end = System.nanoTime() + 50_000_000_000L; (ids = WindowManager.getIDList()) == null || ids.length < 59; Thread.sleep(5))
			assertTrue("shown beside the slow file: " + (ids == null ? 0 : ids.length), System.nanoTime() < end);
		slow.countDown();
		finish();
		List<String> titles = titles(shown());
		assertEquals("w002.tif", titles.get(59));
		assertEquals(new HashSet<String>(names(files)), new HashSet<String>(titles));
	}

	/** Two drops, the second while the files of the first are being read. */
	@Test
	public void twoDropsAtOnce() throws Exception {
		List<File> one = tiffs("one", 30), two = tiffs("two", 30);
		CountDownLatch second = new CountDownLatch(1);
		FolderPrefetch.readsForTests = i -> {
			try {
				assertTrue(second.await(60, TimeUnit.SECONDS));
			}
			catch (InterruptedException e) {
				throw new RuntimeException(e);
			}
		};
		Dropped.open(one);
		Dropped.open(two);
		second.countDown();
		finish();
		List<String> titles = titles(shown());
		assertEquals(60, titles.size());
		// (each in its own order)
		assertEquals(names(one), titles.stream().filter(t -> t.startsWith("one")).collect(Collectors.toList()));
		assertEquals(names(two), titles.stream().filter(t -> t.startsWith("two")).collect(Collectors.toList()));
	}

	/** A file whose reader is lost while the heap is full is opened all the same. */
	@Test
	public void aReaderThatIsLost() throws Exception {
		FolderPrefetch.lookEvery = 20;
		List<File> files = tiffs("l", 20);
		FolderPrefetch.losesForTests = i -> {
			if (i == 7) throw new IllegalStateException("(this reader ends)");
			return i == 0 || i == 5;
		};
		assertEquals(new HashSet<String>(names(files)), new HashSet<String>(titles(dropped(files))));
	}

	/** Images that do not fit in memory open as virtual stacks, those that do in memory. */
	@Test
	public void imagesThatDoNotFit() throws Exception {
		int w = 512, h = 512;
		List<File> files = new ArrayList<File>();
		for (int k = 0; k < 24; k++) {
			int z = k % 5 == 3 ? 8 : 2;
			files.add(new File(tmp.getRoot(), String.format("m%02d.tif", k)));
			new ParallelWriteNative().parallelWriteTiff(files.get(k).getPath(), new short[z][w * h], w, h, z, 16);
		}
		long image = HeapFit.needed(2, 2L * w * h);
		for (int patience : new int[] { 60_000, 0 }) {
			FolderPrefetch.patience = patience;
			for (int room : new int[] { 0, 3, 11, 30 }) {
				MemoryFallbackTest.collectAll();
				HeapFit.heapForTests = HeapFit.held() + HeapFit.tracked() + HeapFit.headroom(8, 2L * w * h) + room * image + image / 2;
				List<ImagePlus> images = dropped(files);
				assertEquals(new HashSet<String>(names(files)), new HashSet<String>(titles(images)));
				assertEquals(24, images.size());
				long memory = 0;
				int virtual = 0;
				for (ImagePlus imp : images) {
					memory += HeapFit.heldBy(imp);
					if (imp.getStack().isVirtual()) virtual++;
				}
				// (which ones is a matter of time: the heap is to do for a virtual stack of each of those not opened yet)
				assertTrue(room + " images' room: " + memory + " bytes in memory", memory <= HeapFit.heapForTests - HeapFit.headroom(2, 2L * w * h) && (room < 30 || memory > 0));
				if (patience > 0) assertEquals(names(files), titles(images));
				assertTrue(virtual > 0);
				assertEquals("lines", virtual, lines().size());
				images.clear();
			}
		}
	}

	/**
	 * Where the images do not all fit, the first ones leave the others enough
	 * for a virtual stack each. Opened one after another they fill the heap,
	 * and those after them, which take a few planes each too, do not open.
	 */
	@Test
	public void roomForTheOthersAsVirtualStacks() throws Exception {
		int w = 1024, h = 1024, z = 8, n = 24;
		List<File> files = new ArrayList<File>();
		for (int k = 0; k < n; k++) {
			files.add(new File(tmp.getRoot(), String.format("v%02d.tif", k)));
			new ParallelWriteNative().parallelWriteTiff(files.get(k).getPath(), new byte[z][w * h], w, h, z, 8);
		}
		long plane = HeapFit.needed(1, (long) w * h);
		MemoryFallbackTest.collectAll();
		HeapFit.heapForTests = HeapFit.held() + HeapFit.tracked() + HeapFit.headroom(z, (long) w * h) + 12 * z * plane;
		List<ImagePlus> images = dropped(files);
		assertEquals(names(files), titles(images));
		int virtual = 0;
		for (ImagePlus imp : images) if (imp.getStack().isVirtual()) virtual++;
		assertTrue(virtual + " virtual", virtual >= 13 && virtual < n);
		long held = 0;
		for (ImagePlus imp : images) held += HeapFit.heldBy(imp);
		assertTrue("room for the others: " + held / plane + " planes in memory, " + virtual + " virtual", held + 2 * virtual * plane <= 12 * z * plane);
	}

	/** Files of z planes of 1 MB each; of zeros (a hundredth of it in the file) unless raw. */
	private List<File> megabytes(String name, int n, int z, boolean raw) {
		List<File> files = new ArrayList<File>();
		for (int k = 0; k < n; k++) {
			byte[][] s = new byte[z][MB];
			if (raw) for (byte[] plane : s) new Random(k).nextBytes(plane);
			files.add(new File(tmp.getRoot(), String.format("%s%03d.tif", name, k)));
			new ParallelWriteNative().parallelWriteTiff(files.get(k).getPath(), s, 1000, 1000, z, 8);
		}
		return files;
	}

	private static void lengthen(File f, int megabytes) throws Exception {
		try (RandomAccessFile r = new RandomAccessFile(f, "rw")) {
			r.setLength((long) megabytes * MB);
		}
	}

	/** What the plugin's planes take, once those of images no longer open are collected (the heap would grow by them in the middle of a test). */
	private static long taken() throws Exception {
		// (ImageJ keeps the last image a thread showed in a macro's way, also of threads that ended)
		Field last = WindowManager.class.getDeclaredField("tempImageTable");
		last.setAccessible(true);
		((Map<?, ?>) last.get(null)).clear();
		for (int k = 0; k < 100 && HeapFit.tracked() > 0; k++) {
			HeapFit.collect();
			Thread.sleep(10);
		}
		return HeapFit.held() + HeapFit.tracked();
	}

	/** This much heap for images of planes of 1 MB, beside what is taken. */
	private static void room(int planes, int megabytes) throws Exception {
		HeapFit.heapForTests = taken() + HeapFit.headroom(planes, MB) + megabytes * HeapFit.needed(1, MB);
	}

	private static int virtual(List<ImagePlus> images) {
		int virtual = 0;
		for (ImagePlus imp : images) if (imp.getStack().isVirtual()) virtual++;
		return virtual;
	}

	/** Images that just fit all open in memory, beside a big file that opened by itself before the others' sizes are looked at. */
	@Test
	public void theBigFileIsCountedOnce() throws Exception {
		File big = megabytes("big", 1, 20, false).get(0);
		lengthen(big, 68);
		List<File> files = megabytes("s", 24, 14, false);
		files.add(0, big);
		files.addAll(0, megabytes("r", 4, 1, true));
		String[] paths = files.stream().map(File::getPath).toArray(String[]::new);
		room(20, 24 * 14 + 20 + 4 + 4); // (4 to spare)
		List<ImagePlus> images = new ArrayList<ImagePlus>();
		CountDownLatch looked = holdFrom(8);
		try (FolderPrefetch p = FolderPrefetch.startDropped(paths, 8, HeapFit.heapForTests)) {
			assertFalse(p.handles(4));
			assertFalse("looked at before the first", p.looked());
			long before = HeapFit.held();
			new PRT(paths[4], false).getImp().show();
			assertTrue("not in memory", HeapFit.held() - before >= 20 * MB);
			for (int k = 0; k < 28; k++) {
				if (k == 7) {
					assertTrue("not looked at", p.looked());
					looked.countDown();
				}
				images.add(p.take(p.next()));
				images.get(k).show();
			}
		}
		assertEquals(28, images.size());
		assertEquals("virtual", 0, virtual(images));
	}

	/** Has the files from this index on read only once the latch it returns is released, so that none of them is open before. */
	private static CountDownLatch holdFrom(int first) {
		CountDownLatch looked = new CountDownLatch(1);
		FolderPrefetch.readsForTests = i -> {
			try {
				assertTrue(i < first || looked.await(60, TimeUnit.SECONDS));
			}
			catch (InterruptedException e) {
				throw new RuntimeException(e);
			}
		};
		return looked;
	}

	/** When the sizes are looked at late, the images taken before count too. */
	@Test
	public void theImagesTakenBeforeCount() throws Exception {
		List<File> files = megabytes("r", 4, 1, true);
		files.addAll(megabytes("s", 16, 8, false));
		File last = megabytes("t", 1, 8, false).get(0);
		lengthen(last, 35);
		files.add(last);
		String[] paths = files.stream().map(File::getPath).toArray(String[]::new);
		room(8, 130); // (of 140 MB)
		List<ImagePlus> images = new ArrayList<ImagePlus>();
		CountDownLatch looked = holdFrom(7);
		try (FolderPrefetch p = FolderPrefetch.startDropped(paths, 8, HeapFit.heapForTests)) {
			for (int k = 0; k < paths.length; k++) {
				if (k == 7) {
					assertTrue("not looked at", p.looked());
					looked.countDown();
				}
				images.add(p.take(p.next()));
				images.get(k).show();
			}
		}
		assertEquals(names(files), titles(images));
		assertTrue(virtual(images) + " virtual", virtual(images) >= 4);
	}

	/** ImageJ's copies of the shown planes, which HeapFit does not count, are left room when they decide whether many small images fit. */
	@Test
	public void roomForTheCopiesOnTheScreen() throws Exception {
		int n = 200, side = 512;
		List<File> files = new ArrayList<File>();
		for (int k = 0; k < n; k++) {
			files.add(new File(tmp.getRoot(), String.format("c%03d.tif", k)));
			new ParallelWriteNative().parallelWriteTiff(files.get(k).getPath(), new short[2][side * side], side, side, 2, 16);
		}
		long planes = n * HeapFit.needed(2, 2L * side * side), copies = n * HeapFit.needed(1, side * side);
		for (boolean fits : new boolean[] { false, true }) {
			HeapFit.heapForTests = taken() + HeapFit.headroom(2, 2L * side * side) + planes + (fits ? copies + copies / 8 : copies / 8);
			List<ImagePlus> images = dropped(files);
			assertEquals(names(files), titles(images));
			long held = copies;
			for (ImagePlus imp : images) held += HeapFit.heldBy(imp);
			assertTrue("in memory: " + held, held < HeapFit.heapForTests);
			assertEquals("virtual: " + virtual(images), fits, virtual(images) == 0);
			images.clear();
		}
	}

	/** Images of 256 x 256 pixels whose channels are shown together, or one at a time: Zarrs, TIFFs with a sample for each channel, or ImageJ's. */
	private List<File> channels(String kind, int n, int channels) throws Exception {
		List<File> files = new ArrayList<File>();
		int side = 256;
		for (int k = 0; k < n; k++) {
			File f = new File(tmp.getRoot(), String.format("%s%d_%03d.%s", kind, channels, k, kind.equals("zarr") ? "zarr" : "tif"));
			if (kind.equals("zarr")) ZarrFixture.writeV2(f, new long[] { channels, side, side }, new long[] { channels, side, side }, 'C', "{\"_ARRAY_DIMENSIONS\": [\"c\", \"y\", \"x\"]}");
			else if (kind.equals("samples")) TiffFixture.write(f, side, side, 1, channels, false);
			else {
				ImageStack stack = new ImageStack(side, side);
				for (int c = 0; c < channels; c++) stack.addSlice(null, new short[side * side]);
				ImagePlus imp = new ImagePlus(f.getName(), stack);
				imp.setDimensions(channels, 1, 1);
				assertTrue(new FileSaver(new CompositeImage(imp, kind.equals("color") ? IJ.COLOR : IJ.COMPOSITE)).saveAsTiffStack(f.getPath()));
			}
			files.add(f);
		}
		return files;
	}

	/**
	 * Of channels shown together ImageJ keeps a copy each, and the color plane
	 * they make: they are left room, so that every image opens, and all in
	 * memory where they fit with them.
	 */
	@Test
	public void roomForTheCopiesOfChannelsShownTogether() throws Exception {
		int n = 60, pixels = 256 * 256;
		for (String kind : new String[] { "samples", "composite", "zarr" }) {
			// (with few readers, what is kept for each image as it opens tells; with many, what is kept for those being opened)
			if (kind.equals("composite")) System.clearProperty(FolderPrefetch.READERS_PROPERTY);
			else System.setProperty(FolderPrefetch.READERS_PROPERTY, "2");
			for (int channels : kind.equals("composite") ? new int[] { 2, 3, 7 } : new int[] { 3, 7 }) {
				List<File> files = channels(kind, n, channels);
				long planes = n * HeapFit.needed(channels, 2 * pixels);
				long copies = n * (channels * HeapFit.needed(1, pixels) + HeapFit.needed(1, 4 * pixels));
				for (boolean fits : new boolean[] { false, true }) {
					String what = kind + " of " + channels + (fits ? " that fit" : "");
					// (without: for a copy of each image, as if the channels were shown one at a time, and some)
					HeapFit.heapForTests = taken() + HeapFit.headroom(channels, 2 * pixels) + planes + (fits ? copies : n * HeapFit.needed(1, pixels) + copies / 8);
					List<ImagePlus> images = dropped(files);
					assertEquals(what, names(files), titles(images));
					long held = 0;
					for (ImagePlus imp : images) {
						held += HeapFit.heldBy(imp) + HeapFit.screen(imp);
						assertEquals(what, imp.getStack().isVirtual() ? 0 : IJ.COMPOSITE, imp.getDisplayMode());
					}
					assertTrue(what + ", in memory: " + held + " of " + HeapFit.heapForTests, held < HeapFit.heapForTests);
					assertEquals(what + ", virtual: " + virtual(images), fits, virtual(images) == 0);
					images.clear();
				}
			}
		}
	}

	/** Channels shown one at a time have one copy, so that images which fit with it open in memory. */
	@Test
	public void noRoomForCopiesThatAreNotMade() throws Exception {
		int n = 60, pixels = 256 * 256;
		for (int channels : new int[] { 3, 9 }) {
			List<File> files = channels(channels == 9 ? "samples" : "color", n, channels);
			HeapFit.heapForTests = taken() + HeapFit.headroom(channels, 2 * pixels) + n * (HeapFit.needed(channels, 2 * pixels) + HeapFit.needed(1, pixels));
			List<ImagePlus> images = dropped(files);
			assertEquals(lines().toString(), names(files), titles(images));
			assertEquals(channels + " channels, virtual", 0, virtual(images));
			images.clear();
		}
	}

	/** The copies of images open before count too, also of virtual stacks whose channels the user has shown together. */
	@Test
	public void theCopiesOfImagesOpenBeforeCount() throws Exception {
		int n = 60, pixels = 256 * 256;
		List<File> files = channels("samples", n, 2);
		// (ImageJ's class, whose planes are not the plugin's)
		ImageStack stack = new VirtualStack(256, 256, null, null) {
			@Override
			public int getSize() {
				return 3;
			}

			@Override
			public ImageProcessor getProcessor(int slice) {
				return new ShortProcessor(256, 256);
			}
		};
		List<ImagePlus> open = new ArrayList<ImagePlus>();
		for (int k = 0; k < n; k++) {
			ImagePlus imp = new ImagePlus("before " + k, stack);
			imp.setDimensions(3, 1, 1);
			open.add(imp);
		}
		long room = HeapFit.headroom(2, 2 * pixels) + n * (HeapFit.needed(2, 2 * pixels) + 2 * HeapFit.needed(1, pixels) + HeapFit.needed(1, 4 * pixels) + HeapFit.needed(1, pixels));
		for (boolean together : new boolean[] { false, true }) {
			for (int k = 0; k < n; k++) {
				if (together) open.set(k, new CompositeImage(open.get(k), IJ.COMPOSITE));
				Interpreter.addBatchModeImage(open.get(k));
			}
			assertEquals(n * (together ? 3 * HeapFit.needed(1, pixels) + HeapFit.needed(1, 4 * pixels) : HeapFit.needed(1, pixels)), HeapFit.screens());
			HeapFit.heapForTests = taken() + room;
			Dropped.open(files);
			finish();
			List<ImagePlus> images = shown();
			images.removeAll(open);
			assertEquals(names(files), titles(images));
			assertEquals("virtual: " + virtual(images), together, virtual(images) > 0);
			images.clear();
		}
	}

	/** Images of a single plane, which take no less as virtual stacks, open in memory as far as they fit. */
	@Test
	public void singlePlanesThatDoNotFit() throws Exception {
		int n = 12 + (int) (HeapFit.headroom(1, MB) / HeapFit.needed(1, MB)) + 8; // (more than the heap, so that they are looked at)
		List<File> files = megabytes("p", n, 1, false);
		room(1, 12);
		List<ImagePlus> images = dropped(files);
		assertEquals("in memory", 12, images.size() - virtual(images), 1);
	}

	/** Room is kept for files too whose description is damaged: they open without it, with as many as virtual stacks. */
	@Test
	public void roomForFilesOfADamagedDescription() throws Exception {
		int n = 24;
		int[] virtual = new int[2];
		for (int damaged = 0; damaged < 2; damaged++) {
			List<File> files = new ArrayList<File>();
			for (int k = 0; k < n; k++) {
				ImageStack stack = new ImageStack(256, 256);
				for (int z = 0; z < 8; z++) stack.addSlice(null, new short[256 * 256]);
				File f = new File(tmp.getRoot(), "damaged" + damaged + "_" + k + ".tif");
				assertTrue(new FileSaver(new ImagePlus(f.getName(), stack)).saveAsTiffStack(f.getPath()));
				if (damaged == 1) {
					// (the description's length, in the first directory, is one that no file has)
					ByteBuffer b = ByteBuffer.wrap(Files.readAllBytes(f.toPath()));
					b.order(b.get(0) == 'I' ? ByteOrder.LITTLE_ENDIAN : ByteOrder.BIG_ENDIAN);
					int entry = b.getInt(4) + 2;
					while (b.getShort(entry) != 270) entry += 12;
					b.putInt(entry + 4, Integer.MAX_VALUE);
					Files.write(f.toPath(), b.array());
				}
				files.add(f);
			}
			HeapFit.heapForTests = taken() + HeapFit.headroom(8, 2 * 256 * 256) + n / 2 * HeapFit.needed(8, 2 * 256 * 256);
			List<ImagePlus> images = dropped(files);
			assertEquals(lines().toString(), n, images.size());
			for (ImagePlus imp : images) assertEquals(8, imp.getStackSize());
			virtual[damaged] = virtual(images);
			images.clear();
		}
		assertTrue("virtual: " + virtual[0], virtual[0] > n / 2);
		assertEquals("virtual", virtual[0], virtual[1], 1);
	}

	/** Images shown while a macro runs in batch mode are held by nothing once they are closed: neither ImageJ nor the plugin keeps them for the threads that showed them. */
	@Test
	public void imagesShownInBatchModeCanBeCollected() throws Exception {
		List<File> files = tiffs("kept", 5);
		// (together, and one alone)
		for (List<File> drop : Arrays.asList(files, files.subList(0, 1))) {
			List<WeakReference<ImagePlus>> images = weakly(drop);
			assertEquals(lines().toString(), drop.size(), images.size());
			for (int k = 0; k < 200 && !areCollected(images); k++) {
				System.gc();
				Thread.sleep(10);
			}
			assertTrue("images still held, of the drop of " + drop, areCollected(images));
		}
	}

	/** The images of a drop, closed as the macro ends. */
	private static List<WeakReference<ImagePlus>> weakly(List<File> files) throws Exception {
		List<WeakReference<ImagePlus>> images = new ArrayList<WeakReference<ImagePlus>>();
		for (ImagePlus imp : dropped(files)) images.add(new WeakReference<ImagePlus>(imp));
		WindowManager.setTempCurrentImage(null);
		return images;
	}

	private static boolean areCollected(List<WeakReference<ImagePlus>> images) {
		for (WeakReference<ImagePlus> imp : images) if (imp.get() != null) return false;
		return true;
	}

	/** The event thread's current image, as of a command that waits for its dialog there, is the same after a task of the plugin has run in between. */
	@Test
	public void theEventThreadKeepsItsCurrentImage() throws Exception {
		ImagePlus imp = IJ.createImage("a command's", "16-bit ramp", W, H, 1);
		ImagePlus[] after = new ImagePlus[1];
		AtomicBoolean ran = new AtomicBoolean();
		EventQueue.invokeAndWait(() -> {
			WindowManager.setTempCurrentImage(imp);
			Background.reported(() -> ran.set(true)).run();
			after[0] = WindowManager.getTempCurrentImage();
			WindowManager.setTempCurrentImage(null);
		});
		assertTrue(ran.get());
		assertSame(imp, after[0]);
	}

	/** What fails while the plugin opens something else does not keep the files after it from being tried, nor does a file whose size cannot be told. */
	@Test
	public void triedAgainWhereTheHeapNeedNotBeFull() throws Exception {
		for (boolean beside : new boolean[] { true, false }) {
			int n = 12;
			List<File> files = tiffs(beside ? "b" : "g", n);
			String[] paths = files.stream().map(File::getPath).toArray(String[]::new);
			String none = new File(tmp.getRoot(), "none.tif").getPath();
			Thread opener = Thread.currentThread();
			AtomicInteger tried = new AtomicInteger();
			HeapFit.allocatedForTests = new ArrayList<WeakReference<Object>>() {
				@Override
				public boolean add(WeakReference<Object> plane) {
					tried.incrementAndGet();
					// (the last try of a file, which is open: from now on its path, asked for its size, is one of no
					// file. The file itself could not be deleted on Windows)
					if (!beside && Thread.currentThread() == opener) Arrays.fill(paths, 0, n - 1, none);
					throw new OutOfMemoryError("Java heap space");
				}
			};
			HeapFit.Claim other = HeapFit.keep();
			if (beside) other.hold(MB);
			try (FolderPrefetch p = FolderPrefetch.startDropped(paths, 4, 64L << 30)) {
				boolean unsized = false;
				for (int k = 0; k < n; k++) {
					int before = tried.get();
					try {
						p.take(k);
						fail("opened " + k);
					}
					catch (RuntimeException | OutOfMemoryError e) {
						unsized |= k < n - 1 && e instanceof OutOfMemoryError && paths[k].equals(none);
						if (k == n - 1) assertTrue("no file failed for memory without telling its size", beside || unsized);
						if (k == n - 1) assertTrue((beside ? "beside another image: " : "after one of no size: ") + e, tried.get() > before);
					}
				}
			}
			finally {
				other.release();
				HeapFit.allocatedForTests = null;
			}
		}
	}

	/** A dialog about a file dropped with others names it, also where the memory ran out. */
	@Test
	public void theDialogNamesTheFile() throws Exception {
		List<File> files = tiffs("n", 5);
		File big = new File(tmp.getRoot(), "big.tif");
		new ParallelWriteNative().parallelWriteTiff(big.getPath(), new short[2][96 * 96], 96, 96, 2, 16);
		files.add(2, big);
		HeapFit.allocatedForTests = new ArrayList<WeakReference<Object>>() {
			@Override
			public boolean add(WeakReference<Object> plane) {
				if (((short[]) plane.get()).length == 96 * 96) throw new OutOfMemoryError("Java heap space");
				return true;
			}
		};
		assertEquals(5, dropped(files).size());
		List<String> lines = lines();
		assertTrue(lines.toString(), lines.stream().anyMatch(l -> l.contains("big.tif was not opened: ")));
	}

	/** Once there is no memory for one image at all, none with planes as big is tried until an image is closed; smaller ones are. */
	@Test
	public void notTriedAgainWhileTheHeapIsFull() throws Exception {
		List<File> files = tiffs("n", 1);
		files.addAll(megabytes("p", 60, 1, false));
		files.addAll(tiffs("o", 4));
		files.addAll(megabytes("q", 2, 1, false));
		String[] paths = files.stream().map(File::getPath).toArray(String[]::new);
		HeapFit.allocatedForTests = new ArrayList<WeakReference<Object>>() {
			@Override
			public boolean add(WeakReference<Object> plane) {
				Object p = plane.get();
				if (p instanceof byte[] && ((byte[]) p).length == MB) throw new OutOfMemoryError("Java heap space");
				return true;
			}
		};
		List<String> tried = Collections.synchronizedList(new ArrayList<String>());
		PRT.readsForTests = path -> tried.add(new File(path).getName());
		int failed = 0;
		try (FolderPrefetch p = FolderPrefetch.startDropped(paths, 4, 64L << 30)) {
			for (int k = 0; k < paths.length; k++) {
				if (k == paths.length - 1) {
					// (an image was closed, and there is memory again)
					HeapFit.allocatedForTests = null;
					Interpreter.removeBatchModeImage(WindowManager.getImage(WindowManager.getIDList()[0]));
				}
				try {
					p.take(p.next()).show();
				}
				catch (OutOfMemoryError e) {
					failed++;
				}
			}
		}
		assertEquals("not opened", 61, failed);
		assertEquals("opened", 5, shown().size());
		assertEquals("tried " + tried, 1, Collections.frequency(tried, "q001.tif"));
		int big = 0;
		for (String name : tried) if (name.startsWith("p") || name.equals("q000.tif")) big++;
		assertTrue("tried " + tried, big <= 30);
	}

	/** An image there is no memory for at all says so; a text list ends there, dropped files after it open. */
	@Test
	public void anImageThereIsNoMemoryForAtAll() throws Exception {
		List<File> files = tiffs("n", 12);
		File big = new File(tmp.getRoot(), "big.tif");
		new ParallelWriteNative().parallelWriteTiff(big.getPath(), new short[2][96 * 96], 96, 96, 2, 16);
		List<File> all = new ArrayList<File>(files);
		all.add(6, big);
		// No plane of that image's size can be allocated
		HeapFit.allocatedForTests = new ArrayList<WeakReference<Object>>() {
			@Override
			public boolean add(WeakReference<Object> plane) {
				Object p = plane.get();
				if (p instanceof short[] && ((short[]) p).length == 96 * 96) throw new OutOfMemoryError("Java heap space");
				return true;
			}
		};
		assertEquals(names(files), titles(dropped(all)));
		List<String> lines = withoutNames(all);
		assertEquals(Collections.emptyList(), dropped(Collections.singletonList(big)));
		assertFalse("no error", lines.isEmpty());
		assertEquals("as dropped alone", lines(), lines);
	}

	/** Which files the readers share, and which open on a thread of their own as if dropped alone. */
	@Test
	public void whatIsReadTogether() throws Exception {
		long heap = 64L << 30;
		List<File> files = tiffs("t", 6);
		File zarr = new File(tmp.getRoot(), "z"), group = tmp.newFolder("g"), large = new File(tmp.getRoot(), "large");
		ZarrFixture.writeV2(zarr, new long[] { H, W, 3 }, new long[] { 16, 16, 2 }, 'F', null);
		ZarrFixture.writeV2(large, new long[] { H, W, 3 }, new long[] { 16, 16, 2 }, 'F', null);
		File meta = new File(large, ".zarray");
		String json = new String(Files.readAllBytes(meta.toPath()), StandardCharsets.UTF_8);
		String longer = json.replaceFirst("(\"shape\"\\s*:\\s*\\[\\s*" + H + "\\s*,\\s*" + W + "\\s*,\\s*)3", "$1300000");
		assertFalse(json, json.equals(longer));
		Files.write(meta.toPath(), longer.getBytes(StandardCharsets.UTF_8));
		File big = new File(tmp.getRoot(), "big.tif");
		Files.copy(files.get(0).toPath(), big.toPath());
		try (RandomAccessFile r = new RandomAccessFile(big, "rw")) {
			r.setLength(65L << 20);
		}
		files.addAll(Arrays.asList(zarr, group, large, big));
		String[] paths = files.stream().map(File::getPath).toArray(String[]::new);
		boolean[] handled = new boolean[paths.length];
		try (FolderPrefetch p = FolderPrefetch.startDropped(paths, 24, heap)) {
			for (int i = 0; i < paths.length; i++) handled[i] = p.handles(i);
		}
		assertArrayEquals(new boolean[] { true, true, true, true, true, true, true, false, false, false }, handled);
		assertNull("one small file", FolderPrefetch.startDropped(new String[] { paths[0], paths[7], paths[8] }, 24, heap));
		assertNull("two files", FolderPrefetch.startDropped(Arrays.copyOf(paths, 2), 24, heap));
		// (one file, dropped three times: Windows gives it all of its length on the disk)
		try (RandomAccessFile r = new RandomAccessFile(big, "rw")) {
			r.setLength((256L << 20) + 1);
		}
		assertNull("big files", FolderPrefetch.startDropped(new String[] { paths[9], paths[9], paths[9] }, 24, heap));
		Calibration global = new Calibration();
		global.pixelWidth = 7;
		new ImagePlus().setGlobalCalibration(global);
		assertNull("a global calibration", FolderPrefetch.startDropped(paths, 24, heap));
		new ImagePlus().setGlobalCalibration(null);
		Prefs.useInvertingLut = true;
		assertNull("the inverting table", FolderPrefetch.startDropped(paths, 24, heap));
	}

	/** What is dropped on the window opens. */
	@Test
	public void theListenerOpensWhatIsDropped() throws Exception {
		List<File> files = tiffs("d", 4);
		DragDropListener.open(new Transferable() {
			@Override
			public DataFlavor[] getTransferDataFlavors() {
				return new DataFlavor[] { DataFlavor.javaFileListFlavor };
			}

			@Override
			public boolean isDataFlavorSupported(DataFlavor flavor) {
				return flavor.isFlavorJavaFileListType();
			}

			@Override
			public Object getTransferData(DataFlavor flavor) {
				return files;
			}
		}, DataFlavor.javaFileListFlavor);
		finish();
		assertEquals(names(files), titles(shown()));
	}

	/** An item whose path cannot even be looked at says so, and the others open. */
	@Test
	public void aPathThatCannotBeLookedAt() throws Exception {
		List<File> files = tiffs("p", 4), all = new ArrayList<File>(files);
		all.add(2, new File("no\0path.tif"));
		assertEquals(names(files), titles(dropped(all)));
		List<String> lines = lines();
		// (each system words it differently: all name the path)
		assertEquals(lines.toString(), 1, lines.stream().filter(l -> l.contains("path.tif")).count());
	}

	/** A folder of images dropped beside files goes the way of one dropped alone, by its dialog (which a test cannot show). */
	@Test
	public void aFolderAmongFiles() throws Exception {
		assumeTrue(GraphicsEnvironment.isHeadless());
		File folder = tmp.newFolder("folder");
		Files.copy(tiff("f.tif", 2, 1).toPath(), new File(folder, "f.tif").toPath());
		assertEquals(Collections.emptyList(), dropped(Collections.singletonList(folder)));
		List<String> alone = lines();
		// (Java's own words for it, which differ between systems, and on a Mac with and without a desktop session)
		HeadlessException none = new HeadlessException();
		System.out.println(none.getMessage() != null ? none.getMessage() : none.toString());
		assertEquals("no word of the dialog", lines(), alone);
		List<File> files = tiffs("p", 4), all = new ArrayList<File>(files);
		all.add(1, folder);
		assertEquals(names(files), titles(dropped(all)));
		assertEquals(alone, lines());
	}

	private static ImagePlus folder(File dir, String options) {
		return ParallelFolderOpener.open(dir.getPath(), options, null);
	}

	private static File moved(List<File> files, File dir) throws Exception {
		for (File f : files) Files.move(f.toPath(), new File(dir, f.getName()).toPath());
		return dir;
	}

	/** The line of each dropped file that opens as a virtual stack is there at once, and once, also while a folder being opened keeps its files' back. */
	@Test
	public void theLinesBesideAFolder() throws Exception {
		File dir = moved(tiffs("f", 10), tmp.newFolder("folder"));
		List<File> files = megabytes("d", 12, 8, false);
		CountDownLatch reads = new CountDownLatch(1), go = new CountDownLatch(1);
		PRT.readsForTests = path -> {
			if (!path.endsWith("f005.tif")) return;
			reads.countDown();
			try {
				assertTrue(go.await(60, TimeUnit.SECONDS));
			}
			catch (InterruptedException e) {
				throw new RuntimeException(e);
			}
		};
		room(8, 40);
		ImagePlus[] opened = new ImagePlus[1];
		Thread opener = new Thread(() -> opened[0] = folder(dir, ""));
		opener.start();
		List<ImagePlus> images;
		try {
			assertTrue(reads.await(60, TimeUnit.SECONDS));
			Dropped.open(files);
			for (long end = System.nanoTime() + 60_000_000_000L; WindowManager.getImageCount() < 12 || threads().contains("PFV open"); Thread.sleep(5))
				assertTrue("shown: " + WindowManager.getImageCount(), System.nanoTime() < end);
			images = shown();
			List<String> lines = lines();
			assertTrue("all in memory", virtual(images) > 0);
			assertEquals("lines", virtual(images), lines.size());
			for (ImagePlus imp : images)
				assertEquals(imp.getTitle(), imp.getStack().isVirtual() ? 1 : 0, lines.stream().filter(l -> l.startsWith(imp.getTitle() + ": opened as a virtual stack")).count());
		}
		finally {
			go.countDown();
			opener.join(60_000);
		}
		assertEquals(names(files), titles(images));
		assertEquals("of 10 files", 19, opened[0].getStackSize());
	}

	/** A folder too big for memory opens whole beside files dropped, which have heap kept for them, and takes none of them its own. */
	@Test
	public void aFolderTooBigBesideFilesThatDoNotFit() throws Exception {
		File dir = moved(megabytes("f", 20, 8, false), tmp.newFolder("folder"));
		List<File> files = megabytes("d", 12, 8, false);
		String[] paths = files.stream().map(File::getPath).toArray(String[]::new);
		room(8, 40);
		List<ImagePlus> images = new ArrayList<ImagePlus>();
		CountDownLatch opened = holdFrom(1);
		try (FolderPrefetch p = FolderPrefetch.startDropped(paths, 8, HeapFit.heapForTests)) {
			assertTrue("nothing kept", HeapFit.claimed() > 0);
			ImagePlus folder = folder(dir, "");
			assertTrue("in memory", folder.getStack().isVirtual());
			assertEquals(160, folder.getStackSize());
			List<String> lines = lines();
			assertEquals(lines.toString(), 1, lines.size());
			assertTrue(lines.get(0), lines.get(0).startsWith("folder: opened as a virtual stack"));
			opened.countDown();
			for (int k = 0; k < paths.length; k++) {
				images.add(p.take(p.next()));
				images.get(k).show();
			}
		}
		assertEquals(names(files), titles(images));
		assertTrue("none in memory", virtual(images) < 12);
	}

	/** A file cut short among those dropped, and one in a folder opened meanwhile, keep none of the others from being shown. */
	@Test
	public void damagedFilesHereAndInAFolder() throws Exception {
		// (ImageJ's: the directory lies before the pixels, so that a file cut short is still known for one)
		File dir = tmp.newFolder("folder");
		List<File> inFolder = new ArrayList<File>(), files = new ArrayList<File>();
		for (int k = 0; k < 24; k++) {
			File f = new File(k < 12 ? tmp.getRoot() : dir, String.format("%s%03d.tif", k < 12 ? "d" : "f", k % 12));
			short[] plane = new short[W * H];
			Arrays.fill(plane, (short) (1000 + k));
			ImageStack stack = new ImageStack(W, H);
			stack.addSlice(null, plane);
			IJ.saveAsTiff(new ImagePlus("", stack), f.getPath());
			(k < 12 ? files : inFolder).add(f);
		}
		for (File f : new File[] { files.get(7), inFolder.get(4) })
			try (RandomAccessFile r = new RandomAccessFile(f, "rw")) {
				r.setLength(r.length() - W * H);
			}
		ImagePlus[] opened = new ImagePlus[1];
		Thread opener = new Thread(() -> opened[0] = folder(dir, "virtual"));
		opener.start();
		List<ImagePlus> images = dropped(files);
		opener.join(60_000);
		List<String> expected = names(files);
		assertEquals("d007.tif", expected.remove(7));
		assertEquals(expected, titles(images));
		List<String> lines = lines();
		assertEquals(lines.toString(), 1, lines.size());
		for (int k = 0; k < 11; k++) assertEquals(expected.get(k), 1000 + k + (k < 7 ? 0 : 1), images.get(k).getProcessor().get(W * H - 1));
		assertEquals(12, opened[0].getStackSize());
		for (int k = 0; k < 12; k++) {
			if (k != 4) {
				assertEquals("plane " + k, 1012 + k, ((short[]) opened[0].getStack().getPixels(k + 1))[W * H - 1]);
				continue;
			}
			try {
				opened[0].getStack().getPixels(5);
				fail("read");
			}
			catch (RuntimeException e) {
				assertTrue(e.getMessage(), e.getMessage().contains("f004.tif"));
			}
		}
	}

	/** The optical density with ImageJ's "Use inverting lookup table" is that of files dropped alone, also of those shown once it is switched on. */
	@Test
	public void opticalDensityWithTheInvertingTable() throws Exception {
		List<File> files = InvertingTable.files(tmp.getRoot(), 24);
		for (int from : new int[] { 0, 5 }) {
			try (InvertingTable on = new InvertingTable(from)) {
				List<ImagePlus> images = dropped(files);
				assertEquals(24, images.size());
				InvertingTable.assertDensities(images, 24 - from);
			}
		}
	}

	/** Where memory runs short, a file read ahead whose turn was before gives its memory up too, and is read again. */
	@Test
	public void theMemoryOfAFileBefore() throws Exception {
		FolderPrefetch.patience = 0;
		List<File> files = tiffs("e", 6);
		String[] paths = files.stream().map(File::getPath).toArray(String[]::new);
		CountDownLatch slow = new CountDownLatch(1);
		FolderPrefetch.readsForTests = i -> {
			if (i == 3) throw new OutOfMemoryError("(for tests)");
			try {
				assertTrue(slow.await(60, TimeUnit.SECONDS));
			}
			catch (InterruptedException e) {
				throw new RuntimeException(e);
			}
		};
		List<String> read = Collections.synchronizedList(new ArrayList<String>());
		PRT.readsForTests = path -> read.add(new File(path).getName());
		try (FolderPrefetch p = FolderPrefetch.startDropped(paths, 24, 64L << 30)) {
			assertEquals(3, p.next());
			slow.countDown();
			assertEquals("e003.tif", p.take(3).getTitle());
			for (int i; (i = p.next()) >= 0;) p.take(i);
		}
		assertEquals("e000.tif read twice: " + read, 2, Collections.frequency(read, "e000.tif"));
	}

	/** An image much bigger than its compressed file tells, and than the others, is read with every core. */
	@Test
	public void aBigImageInASmallFile() throws Exception {
		List<File> files = tiffs("a", 10);
		File big = new File(tmp.getRoot(), "zeros.tif");
		new ParallelWriteNative().parallelWriteTiff(big.getPath(), new byte[9][4096 * 2048], 4096, 2048, 9, 8);
		assertTrue("compressed", big.length() < 16 << 20);
		files.add(5, big);
		String[] paths = files.stream().map(File::getPath).toArray(String[]::new);
		Map<String, Integer> threads = Collections.synchronizedMap(new TreeMap<String, Integer>());
		PRT.readsForTests = path -> threads.put(new File(path).getName(), ParallelReadNative.threadLimit());
		new PRT(paths[0], false); // (the first file's description is read on another thread)
		try (FolderPrefetch p = FolderPrefetch.startDropped(paths, 16, 64L << 30)) {
			for (int k = 0; k < paths.length; k++) assertNotNull(p.take(p.next()));
			assertEquals("all taken", -1, p.next());
		}
		int all = ParallelReadNative.threadLimit(); // (this thread's own: every core, or what OMP_NUM_THREADS says)
		assertEquals(all, (int) threads.get("zeros.tif"));
		assertEquals(2, (int) threads.get("a008.tif"));
	}
}
