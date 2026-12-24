package edu.abc.berkeley;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.PrintStream;
import java.io.RandomAccessFile;
import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import org.junit.After;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import ij.IJ;
import ij.ImagePlus;
import ij.Prefs;
import ij.WindowManager;
import ij.macro.Interpreter;
import ij.measure.Calibration;

/**
 * Files dropped on the window together open as each of them does dropped
 * alone: the same images, lines in the Log and errors, however the readers
 * share them.
 */
public class DroppedTest {

	private static final int W = 40, H = 30;

	@Rule
	public TemporaryFolder tmp = new TemporaryFolder();
	private boolean batch;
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
		new ImagePlus().setGlobalCalibration(null);
		finish();
		shown();
		Interpreter.batchMode = batch;
		WindowManager.setTempCurrentImage(null);
		assertEquals("heap still claimed", 0, HeapFit.claimed());
	}

	/** Waits until no thread that opens something is left: none is ever to hang. */
	private static void finish() throws Exception {
		long end = System.nanoTime() + 120_000_000_000L;
		for (List<String> left; !(left = threads()).isEmpty(); Thread.sleep(5)) assertTrue("still running: " + left, System.nanoTime() < end);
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
		List<String> lines = lines();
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
		assertEquals(names(files), titles(dropped(files)));
		for (int n : new int[] { 2, 3 }) assertEquals(n + " files", new HashSet<String>(names(files.subList(0, n))), new HashSet<String>(titles(dropped(files.subList(0, n)))));
		assertEquals(Collections.emptyList(), dropped(Collections.emptyList()));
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

	/** Images that do not fit in memory open as virtual stacks, those that do as if dropped one after another. */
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
			for (int room : new int[] { 0, 3, 11 }) {
				MemoryFallbackTest.collectAll();
				HeapFit.heapForTests = HeapFit.held() + HeapFit.tracked() + HeapFit.headroom(8, 2L * w * h) + room * image + image / 2;
				List<Boolean> after = new ArrayList<Boolean>(), together = new ArrayList<Boolean>();
				List<ImagePlus> images = new ArrayList<ImagePlus>();
				for (File f : files) images.add(new PRT(f.getPath()).getImp());
				for (ImagePlus imp : images) after.add(imp.getStack().isVirtual());
				images.clear();
				shown();
				lines();
				MemoryFallbackTest.collectAll();
				images = dropped(files);
				assertEquals(new HashSet<String>(names(files)), new HashSet<String>(titles(images)));
				assertEquals(24, images.size());
				for (ImagePlus imp : images) together.add(imp.getStack().isVirtual());
				if (patience > 0) {
					assertEquals(room + " images' room", after, together);
					assertEquals(names(files), titles(images));
				}
				int virtual = Collections.frequency(together, true);
				assertTrue(virtual > 0);
				assertEquals("lines", virtual, lines().size());
				images.clear();
			}
		}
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
		List<String> lines = lines();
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
		int all = Runtime.getRuntime().availableProcessors();
		assertEquals(all, (int) threads.get("zeros.tif"));
		assertEquals(2, (int) threads.get("a008.tif"));
	}
}
