package edu.abc.berkeley;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.PrintStream;
import java.io.RandomAccessFile;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Supplier;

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
import ij.io.FileSaver;
import ij.macro.Interpreter;
import ij.measure.Calibration;
import ij.measure.Measurements;
import ij.plugin.ParallelFolderOpener;
import ij.process.ShortProcessor;

/**
 * Import from Text List shows what opening the list's files one after another
 * shows: the same images in the same order, the same lines in the Log, and
 * the same error at the same file.
 */
public class TextListTest {

	private static final int W = 40, H = 30;

	@Rule
	public TemporaryFolder tmp = new TemporaryFolder();
	private boolean batch;

	@BeforeClass
	public static void nativesRequired() {
		Natives.required();
	}

	/** Shown images go to ImageJ's list of a macro's images, in order, instead of windows. */
	@Before
	public void withoutWindows() {
		batch = Interpreter.batchMode;
		Interpreter.batchMode = true;
	}

	@After
	public void asOutsideTests() throws Exception {
		Interpreter.batchMode = batch;
		WindowManager.setTempCurrentImage(null);
		HeapFit.heapForTests = -1;
		System.clearProperty("pfv.forceVirtual");
		System.clearProperty(FolderPrefetch.READERS_PROPERTY);
		FolderPrefetch.readsForTests = null;
		FolderPrefetch.macDiskForTests = null;
		// (an import that failed leaves its readers to finish the files they are
		// reading; one of them may not have claimed its image's heap yet)
		for (int k = 0; k < 500 && readers() > 0; k++) Thread.sleep(10);
		assertEquals("readers left", 0, readers());
		// (files being read when a folder or list is given up are read to their end)
		assertTrue("heap still claimed", FailedStepTest.until(() -> HeapFit.claimed() == 0));
	}

	/** How many reader threads there are. */
	private static int readers() {
		int n = 0;
		for (Thread t : Thread.getAllStackTraces().keySet()) if (t.getName().startsWith("PFV folder reader")) n++;
		return n;
	}

	/** What importing a list gave. */
	private static final class Shown {
		final List<ImagePlus> images = new ArrayList<ImagePlus>();
		final List<String> log = new ArrayList<String>();
		String thrown;
	}

	private static Shown shown(Runnable open) {
		Shown s = new Shown();
		PrintStream out = System.out;
		ByteArrayOutputStream lines = new ByteArrayOutputStream();
		System.setOut(new PrintStream(lines, true));
		try {
			open.run();
		}
		catch (RuntimeException | Error e) {
			s.thrown = e.toString();
		}
		finally {
			System.setOut(out);
		}
		for (String line : lines.toString().split("\\R")) if (!line.isEmpty()) s.log.add(line);
		int[] ids = WindowManager.getIDList();
		if (ids != null) {
			for (int id : ids) s.images.add(WindowManager.getImage(id));
			for (ImagePlus imp : s.images) Interpreter.removeBatchModeImage(imp);
		}
		WindowManager.setTempCurrentImage(null);
		return s;
	}

	/** As 1.6.4 imported a list. */
	private static void oneAfterAnother(List<String> lines) {
		for (String line : lines) {
			line = line.trim();
			if (line.isEmpty()) continue;
			if (PRT.isTiff(line)) new PRT(line);
			else if (ZarrMetadata.isZarr(new File(line)) || line.toLowerCase(Locale.ROOT).endsWith(".zarr")) new PRZ(line);
			else IJ.log(line + " is not a TIFF file (.tif or .tiff) or a Zarr folder; skipped.");
		}
	}

	private Shown imported(List<String> lines) throws Exception {
		File list = new File(tmp.getRoot(), "list.txt");
		Files.write(list.toPath(), lines, StandardCharsets.UTF_8);
		return shown(() -> new IFTL(list.getPath()));
	}

	private Shown assertSameAsOneAfterAnother(List<String> lines) throws Exception {
		Shown one = shown(() -> oneAfterAnother(lines));
		List<Boolean> virtual = virtual(one);
		// (the heap has room for the import's as it had for these)
		List<ImagePlus> images = new ArrayList<ImagePlus>(one.images);
		if (HeapFit.heapForTests >= 0) {
			one.images.clear();
			images.clear();
			MemoryFallbackTest.collectAll();
		}
		Shown list = imported(lines);
		assertEquals("error", one.thrown, list.thrown);
		assertEquals("Log", withoutFree(one.log), withoutFree(list.log));
		assertEquals("virtual stacks", virtual, virtual(list));
		// ImageJ finds an image by its number: none twice, nor given again to the next image
		Set<Integer> numbers = new HashSet<Integer>();
		int next = new ImagePlus().getID();
		for (ImagePlus imp : list.images) assertTrue(imp.getTitle() + ": number " + imp.getID() + ", next " + next, numbers.add(imp.getID()) && imp.getID() > next);
		if (HeapFit.heapForTests < 0) {
			assertEquals("images", images.size(), list.images.size());
			for (int i = 0; i < images.size(); i++) FolderPrefetchTest.assertSameImage("image " + i, images.get(i), list.images.get(i));
		}
		return list;
	}

	/** The lines without how much memory was free, which counts what has not been collected yet. */
	private static List<String> withoutFree(List<String> log) {
		List<String> lines = new ArrayList<String>();
		for (String line : log) lines.add(line.replaceAll("which has \\S+ [MG]B free", "which has less free"));
		return lines;
	}

	private static List<Boolean> virtual(Shown s) {
		List<Boolean> virtual = new ArrayList<Boolean>();
		for (ImagePlus imp : s.images) virtual.add(imp.getStack().isVirtual());
		return virtual;
	}

	/** n files, each in a folder of its own: ImageJ's TIFFs, cpp-tiff's, and Zarrs, every one different. */
	private List<String> files(int n) throws Exception {
		List<String> paths = new ArrayList<String>();
		for (int f = 0; f < n; f++) {
			File dir = tmp.newFolder("folder" + f);
			File file = new File(dir, "image " + f + (f % 3 == 2 ? "" : f % 2 == 0 ? ".tif" : ".TIFF"));
			if (f % 3 == 0) {
				ShortProcessor ip = new ShortProcessor(W + f % 4, H);
				for (int i = 0; i < ip.getPixelCount(); i++) ip.set(i, 7 * f + i);
				ImagePlus imp = new ImagePlus("f" + f, ip);
				Calibration cal = imp.getCalibration();
				cal.pixelWidth = cal.pixelHeight = 0.1 + f;
				cal.setUnit("micron");
				assertTrue(new FileSaver(imp).saveAsTiff(file.getPath()));
				if (!file.exists()) assertTrue(new File(dir, "image " + f + ".tif").renameTo(file));
			}
			else if (f % 3 == 1) {
				int z = 1 + f % 4;
				short[][] s = new short[z][W * H];
				for (int k = 0; k < z; k++)
					for (int i = 0; i < W * H; i++) s[k][i] = (short) (f * 101 + k * 13 + i);
				new ParallelWriteNative().parallelWriteTiff(file.getPath(), s, W, H, z, 16);
			}
			else ZarrFixture.writeV2(file, new long[] { H, W + f % 5, 3 }, new long[] { 16, 16, 2 }, 'F', null);
			paths.add(file.getPath());
		}
		return paths;
	}

	@Test
	public void theListsImagesInItsOrder() throws Exception {
		List<String> lines = files(60);
		lines.add(3, "");
		lines.add(9, "  " + lines.get(8) + "\t");
		lines.add(20, lines.get(2));
		Shown s = assertSameAsOneAfterAnother(lines);
		assertNull(s.thrown);
		assertEquals(62, s.images.size());
	}

	/** Lines that are skipped, and what the files' opening says, are logged in the list's order. */
	@Test
	public void theLogsLinesInTheListsOrder() throws Exception {
		List<String> lines = files(30);
		for (int k = 0; k < 8; k++) {
			File cut = TiffFixture.write(new File(tmp.getRoot(), "cut" + k + ".tif"), new TiffFixture.Layout(16, 1, 1));
			try (RandomAccessFile f = new RandomAccessFile(cut, "rw")) {
				f.setLength(cut.length() - 13 * 7 * 2 * (1 + k % 3));
			}
			lines.add(3 * k + 1, cut.getPath());
			lines.add(3 * k + 2, "no image " + k + ".png");
		}
		Shown s = assertSameAsOneAfterAnother(lines);
		assertNull(s.thrown);
		assertEquals(s.log.toString(), 16, s.log.size());
		assertTrue(s.log.get(0), s.log.get(0).startsWith("cut0.tif: opened 3 of 4 slices"));
		assertEquals("no image 0.png is not a TIFF file (.tif or .tiff) or a Zarr folder; skipped.", s.log.get(1));
	}

	/** The import fails at the file it failed at, the images before it shown and none after; what was read ahead says nothing. */
	@Test
	public void aFileThatCannotBeOpened() throws Exception {
		// (on a Mac's disk and up to 3 cores only two small files are read ahead)
		FolderPrefetch.macDiskForTests = p -> false;
		for (String kind : new String[] { "missing.tif", "missing.zarr", "text.tif" }) {
			List<String> lines = new ArrayList<String>();
			for (int k = 0; k < 20; k++)
				lines.add(TiffFixture.write(new File(tmp.getRoot(), kind + k + ".tif"), new TiffFixture.Layout(16, 1, 1)).getPath());
			File cut = TiffFixture.write(new File(tmp.getRoot(), "after.tif"), new TiffFixture.Layout(16, 1, 1));
			try (RandomAccessFile f = new RandomAccessFile(cut, "rw")) {
				f.setLength(cut.length() - 20);
			}
			lines.add(5, cut.getPath());
			File broken = new File(tmp.getRoot(), kind);
			if (kind.startsWith("text")) Files.write(broken.toPath(), "this is not a TIFF".getBytes(StandardCharsets.UTF_8));
			lines.add(4, broken.getPath());
			lines.add(2, "skipped");
			// The file (the fifth image) fails once the readers have opened some
			// after it, among them the one that has something to say
			final Set<Integer> opened = Collections.synchronizedSet(new HashSet<Integer>());
			final int before = TiffImage.described.get();
			FolderPrefetch.readsForTests = i -> {
				if (i != 4) opened.add(i);
				else for (int k = 0; k < 3000 && !(opened.containsAll(Arrays.asList(5, 6, 7, 8)) && TiffImage.described.get() - before >= 8); k++) IJ.wait(10);
			};
			Shown s = imported(lines);
			FolderPrefetch.readsForTests = null;
			assertTrue("nothing was read ahead: " + opened, opened.containsAll(Arrays.asList(5, 6, 7, 8)));
			assertTrue("nothing was read ahead", TiffImage.described.get() - before > 5);
			assertNotNull(kind, s.thrown);
			assertEquals(kind, 4, s.images.size());
			assertEquals(kind, Arrays.asList("skipped is not a TIFF file (.tif or .tiff) or a Zarr folder; skipped."), s.log);
			assertSameAsOneAfterAnother(lines);
		}
	}

	/**
	 * Images that do not fit in memory open as virtual stacks, the ones that
	 * do one after another: reading ahead takes no memory from the next image.
	 */
	@Test
	public void imagesThatDoNotFit() throws Exception {
		int w = 512, h = 512;
		List<String> lines = new ArrayList<String>();
		for (int k = 0; k < 24; k++) {
			// every fifth image is four times as big
			int z = k % 5 == 3 ? 8 : 2;
			String path = new File(tmp.getRoot(), "m" + k + ".tif").getPath();
			new ParallelWriteNative().parallelWriteTiff(path, new short[z][w * h], w, h, z, 16);
			lines.add(path);
		}
		long image = HeapFit.needed(2, 2L * w * h);
		for (int room : new int[] { 0, 3, 11 }) {
			MemoryFallbackTest.collectAll();
			HeapFit.heapForTests = HeapFit.held() + HeapFit.tracked() + HeapFit.headroom(8, 2L * w * h) + room * image + image / 2;
			List<Boolean> virtual = virtual(assertSameAsOneAfterAnother(lines));
			if (room == 0) assertFalse("room for none", virtual.contains(false) && !virtual.get(23));
			else assertTrue(room + ": " + virtual, virtual.contains(true) && virtual.contains(false));
		}
	}

	/**
	 * An image that the heap has no room for even as a virtual stack ends the
	 * import, as in 1.6.4: the images before it stay, and the error names it.
	 */
	@Test
	public void anImageThereIsNoMemoryForAtAll() throws Exception {
		for (int n : new int[] { 2, 12 }) { // (two files are not read ahead)
			List<String> lines = new ArrayList<String>();
			for (int k = 0; k < n; k++) {
				int side = k == n / 2 ? 96 : 64;
				lines.add(new File(tmp.getRoot(), n + "n" + k + ".tif").getPath());
				new ParallelWriteNative().parallelWriteTiff(lines.get(k), new short[2][side * side], side, side, 2, 16);
			}
			// No plane of that image's size can be allocated
			HeapFit.allocatedForTests = new ArrayList<WeakReference<Object>>() {
				@Override
				public boolean add(WeakReference<Object> plane) {
					Object p = plane.get();
					if (p instanceof short[] && ((short[]) p).length == 96 * 96) throw new OutOfMemoryError("Java heap space");
					return true;
				}
			};
			Shown s;
			try {
				s = imported(lines);
			}
			finally {
				HeapFit.allocatedForTests = null;
			}
			assertEquals("images", n / 2, s.images.size());
			for (int k = 0; k < n / 2; k++) assertEquals(new File(lines.get(k)).getName(), s.images.get(k).getTitle());
			assertNotNull("no error", s.thrown);
			assertTrue(s.thrown, s.thrown.contains(lines.get(n / 2) + " was not opened: Fiji's memory is full."));
		}
	}

	@Test
	public void imagesForcedVirtual() throws Exception {
		System.setProperty("pfv.forceVirtual", "true");
		Shown s = assertSameAsOneAfterAnother(files(12));
		assertFalse(virtual(s).contains(false));
	}

	/** Reading ahead is for lists of three files or more, small ones, and while no answer of the user's is needed. */
	@Test
	public void whichListsAreReadAhead() throws Exception {
		String[] paths = files(8).toArray(new String[0]);
		long heap = 64L << 30;
		assertNull("two files", FolderPrefetch.startList(Arrays.copyOf(paths, 2), 24, heap));
		try (FolderPrefetch p = FolderPrefetch.startList(Arrays.copyOf(paths, 3), 24, heap)) {
			assertEquals("each file its share of the cores", 3, p.few);
		}
		// (a Java just started loads and compiles with the first two)
		int before = TiffImage.described.get();
		try (FolderPrefetch p = FolderPrefetch.startList(paths, 24, heap)) {
			for (int i = 0; i < paths.length; i++) {
				p.take(i);
				if (i < 2) assertEquals("read beside file " + i, i + 1, TiffImage.described.get() - before);
				if (i == 2) assertEquals("read ahead", paths.length, p.submitted);
			}
		}
		assertEquals("each TIFF read once (every third file is a Zarr)", 6, TiffImage.described.get() - before);
		Calibration global = new Calibration();
		global.pixelWidth = 7;
		new ImagePlus().setGlobalCalibration(global);
		try {
			assertNull("a global calibration", FolderPrefetch.startList(paths, 24, heap));
		}
		finally {
			new ImagePlus().setGlobalCalibration(null);
		}
		// (one file, listed four times: Windows gives it all of its length on the disk)
		File big = new File(tmp.getRoot(), "big.tif");
		Files.copy(new File(paths[0]).toPath(), big.toPath());
		try (RandomAccessFile r = new RandomAccessFile(big, "rw")) {
			r.setLength((1L << 30) + 1);
		}
		String[] bigs = new String[4];
		Arrays.fill(bigs, big.getPath());
		assertNull("big files", FolderPrefetch.startList(bigs, 24, heap));
	}

	/**
	 * With ImageJ's "Use inverting lookup table" the uncalibrated optical density is that of
	 * files opened one by one: show() inverts the table, and an image that had
	 * its calibration before that measures with the table as it was.
	 */
	@Test
	public void opticalDensityOfStacksWithTheInvertingTable() throws Exception {
		List<String> lines = new ArrayList<String>();
		for (int f = 0; f < 4; f++) {
			// (one plane and several, without ImageJ's description)
			byte[][] s = new byte[1 + f % 2 * 2][W * H];
			for (byte[] plane : s) Arrays.fill(plane, (byte) 200);
			File file = new File(tmp.getRoot(), "gel" + f + ".tif");
			new ParallelWriteNative().parallelWriteTiff(file.getPath(), s, W, H, s.length, 8);
			lines.add(file.getPath());
		}
		boolean before = Prefs.useInvertingLut;
		Prefs.useInvertingLut = true;
		try {
			List<Double> one = densities(shown(() -> oneAfterAnother(lines)));
			assertEquals("the inverted table's", -Math.log10(200 / 255.0), one.get(0), 0.01);
			assertEquals(one, densities(imported(lines)));
		}
		finally {
			Prefs.useInvertingLut = before;
		}
	}

	/** The mean uncalibrated optical density of each image, once its table is inverted as show() does with a window. */
	private static List<Double> densities(Shown s) throws Exception {
		Method invert = ImagePlus.class.getDeclaredMethod("invertLookupTable");
		invert.setAccessible(true);
		List<Double> means = new ArrayList<Double>();
		for (ImagePlus imp : s.images) {
			invert.invoke(imp);
			imp.getCalibration().setFunction(Calibration.UNCALIBRATED_OD, null, "Uncalibrated OD");
			means.add(imp.getStatistics(Measurements.MEAN).mean);
		}
		return means;
	}

	/**
	 * With ImageJ's "Use inverting lookup table" the optical density is that of
	 * files opened one by one, also of those shown once it is switched on: an
	 * image that had its calibration before show() inverts its table measures
	 * with the table as it was.
	 */
	@Test
	public void opticalDensityWithTheInvertingTable() throws Exception {
		List<String> lines = new ArrayList<String>();
		for (File f : InvertingTable.files(tmp.getRoot(), 24)) lines.add(f.getPath());
		for (int from : new int[] { 0, 5 }) {
			try (InvertingTable on = new InvertingTable(from)) {
				InvertingTable.assertDensities(shown(() -> oneAfterAnother(lines)).images, 24 - from);
			}
			try (InvertingTable on = new InvertingTable(from)) {
				List<ImagePlus> images = imported(lines).images;
				assertEquals(24, images.size());
				InvertingTable.assertDensities(images, 24 - from);
			}
		}
	}

	/** While images do not fit in memory none is read ahead: each would be read again without the others. */
	@Test
	public void noneIsReadAheadWhileTheyDoNotFit() throws Exception {
		String[] paths = new String[30];
		for (int k = 0; k < paths.length; k++) {
			paths[k] = new File(tmp.getRoot(), "v" + k + ".tif").getPath();
			new ParallelWriteNative().parallelWriteTiff(paths[k], new short[2][64 * 64], 64, 64, 2, 16);
		}
		HeapFit.heapForTests = 0;
		int before = TiffImage.described.get();
		shown(() -> {
			try (FolderPrefetch p = FolderPrefetch.startList(paths, 24, 64L << 30)) {
				for (int i = 0; i < paths.length; i++) assertTrue(p.take(i).getStack().isVirtual());
			}
		});
		assertEquals("files opened", paths.length, TiffImage.described.get() - before);
	}

	/**
	 * Images are numbered in turn: one made while another thread numbers its
	 * own waits for it. (Two that got the same number would show it only now
	 * and then.)
	 */
	@Test
	public void imagesAreNumberedInTurn() throws Exception {
		File folder = tmp.newFolder("pngs");
		ImagePlus small = new ImagePlus("a", new ShortProcessor(W, H).convertToByte(false));
		for (String name : new String[] { "a.png", "b.png" }) assertTrue(new FileSaver(small).saveAsPng(new File(folder, name).getPath()));
		String tiff = TiffFixture.write(new File(tmp.getRoot(), "t.tif"), new TiffFixture.Layout(16, 1, 1)).getPath();
		File zarr = new File(tmp.getRoot(), "z.zarr");
		ZarrFixture.writeV2(zarr, new long[] { H, W, 3 }, new long[] { 16, 16, 2 }, 'F', null);
		waitsItsTurn("an image", () -> FolderPrefetch.newImage("a", small.getStack()));
		waitsItsTurn("one made of another", () -> FolderPrefetch.newImage(small::createImagePlus));
		waitsItsTurn("a TIFF", () -> new PRT(tiff, false).getImp());
		waitsItsTurn("a Zarr", () -> new PRZ(zarr.getPath(), false).getImp());
		// (ImageJ opens the folder's files: only its own image is numbered in turn)
		waitsItsTurn("a folder", () -> ParallelFolderOpener.open(folder.getPath(), "", null));
	}

	private static void waitsItsTurn(String what, Supplier<ImagePlus> make) throws Exception {
		Field numbers = FolderPrefetch.class.getDeclaredField("NUMBERS");
		numbers.setAccessible(true);
		Object lock = numbers.get(null);
		ImagePlus[] made = { null };
		Thread t = new Thread(() -> made[0] = make.get(), "making " + what);
		synchronized (lock) {
			t.start();
			boolean waits = false;
			for (long end = System.nanoTime() + 30_000_000_000L; !waits && t.isAlive() && System.nanoTime() < end; Thread.sleep(2)) {
				ThreadInfo info = ManagementFactory.getThreadMXBean().getThreadInfo(t.getId());
				waits = info != null && info.getLockOwnerId() == Thread.currentThread().getId() && info.getLockInfo() != null
					&& info.getLockInfo().getIdentityHashCode() == System.identityHashCode(lock);
			}
			assertTrue(what + " did not wait", waits);
		}
		t.join(30_000);
		assertNotNull(what, made[0]);
	}

	/** Nothing is read ahead of a list past the memory it may take, not even the first few files a folder always reads. */
	@Test
	public void readingAheadStopsWhereMemoryDoes() throws Exception {
		int w = 512, h = 512;
		String[] paths = new String[60];
		for (int k = 0; k < paths.length; k++) {
			paths[k] = new File(tmp.getRoot(), "a" + k + ".tif").getPath();
			new ParallelWriteNative().parallelWriteTiff(paths[k], new short[1][w * h], w, h, 1, 16);
		}
		long image = HeapFit.needed(1, 2L * w * h), held = HeapFit.held();
		// an eighth of this heap holds 5 images, 3/4 of it 30 beside what is open
		long heap = Math.max(40 * image, (30 * image + held) / 3 * 4);
		try (FolderPrefetch p = FolderPrefetch.startList(paths, 24, heap)) {
			for (int i = 0; i < paths.length; i++) {
				assertNotNull(p.take(i));
				if (i == 0) continue; // (no image had told what one takes)
				int ahead = p.submitted - 1 - i;
				if (i >= 16) assertTrue("file " + i + ": " + ahead + " ahead", ahead <= heap / 8 / image);
				if (i > heap / 4 * 3 / image) assertEquals("file " + i, 0, ahead);
			}
		}
	}
}
