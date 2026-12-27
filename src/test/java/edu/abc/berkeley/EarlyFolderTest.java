package edu.abc.berkeley;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.awt.Color;
import java.awt.EventQueue;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.PrintStream;
import java.io.RandomAccessFile;
import java.lang.ref.WeakReference;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Hashtable;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.junit.After;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.rules.Timeout;

import ij.CompositeImage;
import ij.IJ;
import ij.ImagePlus;
import ij.ImageStack;
import ij.Menus;
import ij.ParallelVirtualStack;
import ij.Prefs;
import ij.gui.Overlay;
import ij.gui.Roi;
import ij.gui.ScrollbarWithLabel;
import ij.gui.StackWindow;
import ij.io.FileInfo;
import ij.io.FileSaver;
import ij.measure.Calibration;
import ij.plugin.Duplicator;
import ij.plugin.ParallelFolderOpener;
import ij.process.ByteProcessor;
import ij.process.ColorProcessor;
import ij.process.FloatProcessor;
import ij.process.ImageProcessor;
import ij.process.LUT;
import ij.process.ShortProcessor;

/**
 * Folders shown once their first file is read (EarlyFolder), without a window:
 * in the end each is the image it is without that, whatever its files hold, and
 * what the user did meanwhile stays.
 */
public class EarlyFolderTest {
	@Rule
	public final TemporaryFolder tmp = new TemporaryFolder();
	@Rule
	public final Timeout limit = new Timeout(120, TimeUnit.SECONDS);

	private static final int W = 31, H = 17;
	private final ByteArrayOutputStream said = new ByteArrayOutputStream();
	private PrintStream out;
	/** The image as it was shown; null if it was not. */
	private volatile ImagePlus shown;
	private StackWindow window;
	/** The slice of its damaged plane. */
	private volatile int unread;

	@BeforeClass
	public static void natives() {
		Natives.required();
	}

	@Before
	public void wanted() {
		out = System.out;
		System.setOut(new PrintStream(said, true)); // (the Log's lines)
		Prefs.set(Opening.KEY, true);
		Opening.least = 1;
		// (also on a Mac's disk and few cores, so that the files after the second can be held back)
		FolderPrefetch.macDiskForTests = p -> false;
		System.setProperty(FolderPrefetch.READERS_PROPERTY, "3");
	}

	@After
	public void asOutsideTests() throws Exception {
		System.setOut(out);
		if (window != null) FailedStepTest.end(window);
		HeapFit.allocatedForTests = null;
		TiffImage.looked = null;
		FolderPlanes.readsForTests = null;
		HeldOpening.settle();
		HeldOpening.asOutsideTests();
		FolderPrefetch.readsForTests = null;
		FolderPrefetch.macDiskForTests = null;
		Prefs.useInvertingLut = false;
		IJ.resetEscape();
		System.clearProperty(FolderPrefetch.READERS_PROPERTY);
		// (a file that is being read when the image is closed is read to its end)
		assertTrue("nothing is claimed any more", FailedStepTest.until(() -> HeapFit.claimed() == 0));
	}

	// --- Folders ---

	private static ImageProcessor filled(int bits, int file, int z) {
		ImageProcessor ip = bits == 8 ? new ByteProcessor(W, H) : bits == 16 ? new ShortProcessor(W, H) : bits == 32 ? new FloatProcessor(W, H) : new ColorProcessor(W, H);
		for (int i = 0; i < W * H; i++) {
			if (bits == 24) ip.set(i, 0xFF000000 | (file * 7 + i) % 256 << 16 | i % 256 << 8 | (z * 13 + file) % 256);
			// (each file with a range of its own, the widest somewhere in the middle)
			else ip.setf(i, bits == 8 ? (file * 7 + z + i) % 256 : 500 + file * (z + 1) + i * (1 + file * 5 % 7));
		}
		return ip;
	}

	private static ImagePlus image(int bits, int file, int planes) {
		ImageStack stack = new ImageStack(W, H);
		for (int z = 0; z < planes; z++) stack.addSlice(null, filled(bits, file, z));
		ImagePlus imp = new ImagePlus("f" + file, stack);
		imp.getCalibration().pixelWidth = imp.getCalibration().pixelHeight = 0.25;
		imp.getCalibration().setUnit("micron");
		return imp;
	}

	private static ImagePlus calibrated(ImagePlus imp) {
		imp.getCalibration().setFunction(Calibration.STRAIGHT_LINE, new double[] { 1, 2 }, "x");
		return imp;
	}

	private static File save(File f, ImagePlus imp) {
		FileSaver saver = new FileSaver(imp);
		assertTrue(imp.getStackSize() > 1 ? saver.saveAsTiffStack(f.getPath()) : saver.saveAsTiff(f.getPath()));
		return f;
	}

	private static String name(int i) {
		return String.format("f%02d.tif", i);
	}

	private static String camera(int i) {
		return String.format("scan_Cam%s_ch0_t%04d.tif", i % 2 == 0 ? "A" : "B", i / 2);
	}

	private interface Work {
		void run() throws Exception;
	}

	private interface Make {
		ImagePlus file(int i);
	}

	private interface Name {
		String of(int i);
	}

	private File folder(String folder, int files, Name name, Make make) throws IOException {
		File dir = tmp.newFolder(folder);
		for (int i = 0; i < files; i++) save(new File(dir, name.of(i)), make.file(i));
		return dir;
	}

	// --- Opening them ---

	private String log() {
		String log = said.toString();
		said.reset();
		return log;
	}

	private static String without(File dir, String options, String[] log, ByteArrayOutputStream said) {
		String all;
		said.reset();
		try {
			all = all(ParallelFolderOpener.open(dir.getPath(), options, null));
		}
		catch (RuntimeException e) {
			all = e.toString();
		}
		log[0] = said.toString();
		said.reset();
		return all;
	}

	/** Opens the folder as one dropped on the window; test runs while all files but the first two are held back. */
	private ImagePlus early(File dir, String options, Work test) throws Exception {
		CountDownLatch go = new CountDownLatch(1), there = new CountDownLatch(1);
		shown = null;
		Opening.showsForTests = imp -> {
			shown = imp;
			there.countDown();
		};
		if (test != null) FolderPrefetch.readsForTests = i -> {
			if (i >= 2) OpeningWindowTest.InWindows.await(go);
		};
		Future<?> opened = HeldOpening.later(() -> ParallelFolderOpener.dropped(dir.getPath(), options, null));
		try {
			if (test != null) {
				assertTrue("it is shown while the files are read", there.await(30, TimeUnit.SECONDS));
				assertTrue(Opening.isRead(shown));
				test.run();
			}
		}
		finally {
			go.countDown();
		}
		Object end = HeldOpening.within(opened, 60000);
		HeldOpening.settle();
		HeldOpening.settle();
		FolderPrefetch.readsForTests = null;
		if (end instanceof RuntimeException) throw (RuntimeException) end;
		if (end instanceof Error) throw (Error) end;
		assertTrue("shown, or returned to be shown", shown == null || end == null);
		return shown != null ? shown : (ImagePlus) end;
	}

	private static String all(ImagePlus imp) {
		if (imp == null) return "nothing";
		imp.getImage(); // (as its window does: a composite's processor takes the channel's range then)
		StringBuilder s = new StringBuilder();
		s.append(imp.getTitle()).append(' ').append(Arrays.toString(imp.getDimensions())).append(imp.getBitDepth()).append(imp.isHyperStack()).append(imp.getOpenAsHyperStack());
		s.append(" at ").append(imp.getCurrentSlice()).append(" range ").append(imp.getDisplayRangeMin()).append(' ').append(imp.getDisplayRangeMax());
		ImageProcessor ip = imp.getProcessor();
		s.append(' ').append(ip.getMin()).append(' ').append(ip.getMax()).append(' ').append(ip.getColorModel().hashCode()).append(' ').append(Arrays.toString(ip.getCalibrationTable() == null ? null : Arrays.copyOf(ip.getCalibrationTable(), 3)));
		if (imp.isComposite()) {
			s.append("\ncomposite ").append(((CompositeImage) imp).getMode()).append(((CompositeImage) imp).hasCustomLuts());
			for (LUT l : ((CompositeImage) imp).getLuts()) s.append(' ').append(l.min).append(' ').append(l.max).append(' ').append(Arrays.hashCode(l.getBytes()));
		}
		Calibration cal = imp.getCalibration();
		s.append("\ncalibration ").append(cal).append(cal.getFunction()).append(Arrays.toString(cal.getCoefficients())).append(cal.getUnit());
		Overlay o = imp.getOverlay();
		if (o != null) for (int i = 0; i < o.size(); i++) s.append("\nroi ").append(o.get(i)).append(" at ").append(o.get(i).getPosition());
		FileInfo fi = imp.getOriginalFileInfo();
		s.append("\nfile ").append(fi.directory).append(fi.fileName).append(fi.fileFormat).append(" info ").append(imp.getProperty("Info")).append(imp.getProperty("Label"));
		ImageStack stack = imp.getStack();
		s.append("\nstack ").append(stack.isVirtual()).append(stack.getSize()).append(stack.getColorModel() == null ? null : stack.getColorModel().hashCode());
		for (int n = 1; n <= stack.getSize(); n++) {
			ImageProcessor p = stack.getProcessor(n);
			s.append("\n").append(n).append(' ').append(stack.getSliceLabel(n)).append(' ').append(p.getMin()).append(' ').append(p.getMax()).append(' ');
			s.append(sum(p));
		}
		return s.toString();
	}

	private static long sum(ImageProcessor p) {
		long h = p.getPixels().getClass().getName().hashCode();
		for (int i = 0; i < W * H; i++) h = 31 * h + (p instanceof ColorProcessor ? p.get(i) : Float.floatToIntBits(p.getf(i)));
		return h;
	}

	/** The folder in the end equals the one opened without this, in all that a user or a command can ask for, and so do the Log's lines. */
	private void assertSameAsWithout(String what, File dir, String options, boolean isEarly) throws Exception {
		String[] log = { null };
		String expected = without(dir, options, log, said), got;
		try {
			got = all(early(dir, options, null));
		}
		catch (RuntimeException e) {
			got = e.toString();
		}
		String[] lines = expected.split("\n"), theirs = got.split("\n");
		for (int i = 0; i < Math.min(lines.length, theirs.length); i++) assertEquals(what, lines[i], theirs[i]);
		assertEquals(what, expected, got);
		assertEquals(what, log[0], log());
		assertEquals(what + ": shown early", isEarly, shown != null);
	}

	// --- The end ---

	/** Folders of every kind that is shown early. */
	@Test
	public void theSameImageInTheEnd() throws Exception {
		for (int bits : new int[] { 8, 16, 32, 24 }) {
			assertSameAsWithout("single planes, " + bits, folder("one" + bits, 12, EarlyFolderTest::name, i -> image(bits, i, 1)), null, true);
			assertSameAsWithout("stacks, " + bits, folder("stacks" + bits, 6, EarlyFolderTest::name, i -> image(bits, i, 5)), null, true);
			File cameras = folder("cameras" + bits, 8, EarlyFolderTest::camera, i -> image(bits, i, 3));
			assertSameAsWithout("a hyperstack, " + bits, cameras, null, bits != 24);
			assertSameAsWithout("no hyperstack, " + bits, cameras, "nohyperstack", true);
		}
		File many = folder("channels", 24, i -> String.format("scan_ch%d_t%04d.tif", i % 8, i / 8), i -> image(16, i, 2));
		assertSameAsWithout("many channels", many, null, true);
		assertSameAsWithout("time points", folder("times", 7, i -> String.format("scan_ch0_t%04d.tif", i), i -> image(16, i, 4)), null, true);
	}

	/** What the files tell beside their pixels: labels, texts, calibrations, colors. */
	@Test
	public void whatTheFilesTell() throws Exception {
		assertSameAsWithout("labels and texts", folder("labels", 9, EarlyFolderTest::name, i -> {
			ImagePlus imp = image(16, i, i % 3 == 0 ? 1 : 1 + i);
			if (i % 2 == 0) imp.setProperty("Info", "text of " + i);
			for (int n = 1; n <= imp.getStackSize() && i % 4 != 1; n++) imp.getStack().setSliceLabel(n % 2 == 0 ? "slice " + n : "a much longer label of slice " + n, n);
			return imp;
		}), null, true);
		for (boolean first : new boolean[] { false, true }) {
			assertSameAsWithout("another calibration", folder("calibration" + first, 6, EarlyFolderTest::name, i -> {
				ImagePlus imp = image(16, i, 2);
				if (first == (i == 0)) imp.getCalibration().pixelWidth = 0.5;
				return imp;
			}), null, true);
		}
		for (int kind = 0; kind < 3; kind++) {
			int k = kind;
			assertSameAsWithout("black files, " + kind, folder("black" + kind, 8, EarlyFolderTest::camera, i -> {
				ImagePlus imp = image(16, i, 2);
				if (k == 0 && i == 0 || k == 1 && i % 2 == 0 || k == 2) for (int n = 1; n <= 2; n++) Arrays.fill((short[]) imp.getStack().getPixels(n), (short) 0);
				return imp;
			}), null, true);
		}
		for (int mode : new int[] { CompositeImage.COMPOSITE, CompositeImage.COLOR })
			for (Name name : new Name[] { EarlyFolderTest::name, EarlyFolderTest::camera })
				assertSameAsWithout("files of channels, " + mode, folder("composites" + mode + name.of(0), 6, name, i -> {
					ImagePlus imp = image(16, i, 6);
					imp.setDimensions(2, 3, 1);
					CompositeImage c = new CompositeImage(imp, mode);
					c.setOpenAsHyperStack(true);
					LUT[] luts = { LUT.createLutFromColor(Color.orange), LUT.createLutFromColor(Color.cyan) };
					luts[0].min = 501;
					luts[0].max = 600 + i;
					luts[1].min = 502;
					luts[1].max = 700 + i;
					c.setLuts(luts);
					return c;
				}), null, true);
		assertSameAsWithout("a range of its own", folder("ranges", 6, EarlyFolderTest::name, i -> {
			ImagePlus imp = image(16, i, 1);
			imp.setDisplayRange(510 + i, 600);
			return imp;
		}), null, true);
		assertSameAsWithout("8-bit ranges", folder("ranges8", 6, EarlyFolderTest::name, i -> {
			ImagePlus imp = image(8, i, 2);
			imp.getProcessor().setLut(LUT.createLutFromColor(Color.green));
			imp.setDisplayRange(10 + i, 200);
			return imp;
		}), null, true);
	}

	/** TIFFs that ImageJ did not write, Zarrs, a selection of the files, and files read one after another. */
	@Test
	public void otherFiles() throws Exception {
		File big = tmp.newFolder("big"), zarrs = tmp.newFolder("zarrs");
		for (int i = 0; i < 6; i++) {
			short[][] s = new short[4][];
			for (int z = 0; z < 4; z++) s[z] = (short[]) filled(16, i, z).getPixels();
			new ParallelWriteNative().parallelWriteTiff(new File(big, name(i)).getPath(), s, W, H, 4, 16);
			ZarrFixture.writeV2(new File(zarrs, "z" + i), new long[] { H, W, 3 }, new long[] { 16, 16, 2 }, 'F', null);
		}
		assertSameAsWithout("BigTIFFs", big, null, true);
		assertSameAsWithout("some of the files", big, "start=2 step=2", true);
		assertSameAsWithout("Zarrs", zarrs, null, true);
		System.setProperty(FolderPrefetch.READERS_PROPERTY, "1");
		assertSameAsWithout("one after another", big, null, true);
	}

	/** Files that end early or have another size: the Log's lines, once each. */
	@Test
	public void filesThatDoNotFit() throws Exception {
		File dir = folder("odd", 9, EarlyFolderTest::name, i -> i == 3 || i == 7 ? new ImagePlus("odd", new ShortProcessor(W + 1, H)) : image(16, i, 4));
		File cut = new File(dir, name(5));
		try (RandomAccessFile f = new RandomAccessFile(cut, "rw")) {
			f.setLength(f.length() - W * H * 3);
		}
		assertSameAsWithout("odd files", dir, null, true);
	}

	/** Those that open as without the setting. */
	@Test
	public void foldersThatAreNotShownEarly() throws Exception {
		File dir = folder("some", 6, EarlyFolderTest::name, i -> image(16, i, 2));
		assertSameAsWithout("virtual", dir, "virtual", false);
		assertSameAsWithout("scaled", dir, "scale=50", false);
		assertSameAsWithout("another type", dir, "bitdepth=32", false);
		assertSameAsWithout("two types", folder("types", 6, EarlyFolderTest::name, i -> image(i == 4 ? 8 : 16, i, 2)), null, false);
		assertSameAsWithout("a single file", folder("single", 1, EarlyFolderTest::name, i -> image(16, i, 2)), null, false);
		File mixed = folder("mixed", 6, EarlyFolderTest::name, i -> image(16, i, 2));
		assertTrue(new FileSaver(image(8, 3, 1)).saveAsPng(new File(mixed, "f03b.png").getPath()));
		assertSameAsWithout("another format", mixed, null, false);
		Prefs.useInvertingLut = true;
		assertSameAsWithout("inverted", folder("inverted", 6, EarlyFolderTest::name, i -> image(8, i, 2)), null, false);
		Prefs.useInvertingLut = false;
		Opening.least = 12L * W * H * 2 + 1;
		assertSameAsWithout("a small folder", dir, null, false);
		Opening.least--;
		assertSameAsWithout("a large one", dir, null, true);
		Prefs.set(Opening.KEY, false);
		assertSameAsWithout("not wanted", dir, null, false);
		Prefs.set(Opening.KEY, true);
		shown = null;
		assertNotNull("a script's folder", ParallelFolderOpener.open(dir.getPath(), null));
		assertNull(shown);
	}

	// --- Meanwhile ---

	/** The user steps on and changes pixels, a range and the overlay; a command waits for the whole folder, and gets it as it is in the end. */
	@Test
	public void whatTheUserDidStays() throws Exception {
		for (boolean cameras : new boolean[] { false, true }) {
			File dir = folder("user" + cameras, 12, cameras ? EarlyFolderTest::camera : EarlyFolderTest::name, i -> image(16, i, 3));
			ImagePlus expected = ParallelFolderOpener.open(dir.getPath(), null);
			Future<?>[] command = { null };
			ImagePlus imp = early(dir, null, () -> {
				ImageStack s = ((Opening.Shown) shown).raw();
				assertEquals("all that there will be", 36, s.getSize());
				for (int n = 1; n <= 36; n++) assertEquals(expected.getStack().getSliceLabel(n), s.getSliceLabel(n));
				for (int n : new int[] { 30, 2, 17 }) assertEquals("plane " + n, sum(expected.getStack().getProcessor(n)), sum(s.getProcessor(n)));
				EventQueue.invokeAndWait(() -> {
					int[] at = shown.convertIndexToPosition(20);
					shown.setPosition(at[0], at[1], at[2]);
					shown.getProcessor().set(5, 6, 77);
					shown.setDisplayRange(400, 401);
					shown.setOverlay(new Overlay(new Roi(1, 1, 2, 2)));
				});
				command[0] = HeldOpening.later(() -> all(new Duplicator().run(shown)));
				assertEquals(HeldOpening.WAITS, HeldOpening.within(command[0], 300));
			});
			assertEquals(20, imp.getCurrentSlice());
			assertEquals(400, imp.getDisplayRangeMin(), 0);
			assertEquals(401, imp.getDisplayRangeMax(), 0);
			if (cameras) {
				LUT[] luts = ((CompositeImage) imp).getLuts(), theirs = ((CompositeImage) expected).getLuts();
				assertEquals("the other channel's is that of all files", theirs[0].max, luts[0].max, 0);
				assertEquals(401, luts[1].max, 0);
			}
			expected.getStack().getProcessor(20).set(5, 6, 77);
			for (int n = 1; n <= 36; n++) assertEquals("plane " + n, sum(expected.getStack().getProcessor(n)), sum(imp.getStack().getProcessor(n)));
			assertEquals(1, imp.getOverlay().size());
			assertEquals("the command's image", all(new Duplicator().run(imp)), HeldOpening.within(command[0], 10000));
		}
	}

	/** A command that waited has the range and calibration of all files, not the first one's. */
	@Test
	public void aCommandGetsTheImageAsItIsInTheEnd() throws Exception {
		File dir = folder("command", 8, EarlyFolderTest::camera, i -> {
			ImagePlus imp = image(16, i, 2);
			if (i == 6) imp.getCalibration().pixelWidth = 3;
			return imp;
		});
		String expected = all(new Duplicator().run(ParallelFolderOpener.open(dir.getPath(), null)));
		Future<?>[] command = { null };
		CountDownLatch done = new CountDownLatch(1);
		early(dir, null, () -> {
			EventQueue.invokeLater(() -> OpeningWindowTest.InWindows.await(done)); // (what the end leaves to the event thread comes after the command)
			command[0] = HeldOpening.later(() -> {
				try {
					return all(new Duplicator().run(shown));
				}
				finally {
					done.countDown();
				}
			});
			assertEquals(HeldOpening.WAITS, HeldOpening.within(command[0], 300));
		});
		assertEquals(expected, HeldOpening.within(command[0], 10000));
		ImagePlus imp = early(dir, null, () -> shown.getCalibration().pixelDepth = 7);
		assertEquals("the user's calibration", 7, imp.getCalibration().pixelDepth, 0);
	}

	/** All planes of a file count in the heap, also once the user has seen its first, by which HeapFit knows them. */
	@Test
	public void planesOfFilesWhoseFirstWasSeen() throws Exception {
		int files = 12, planes = 10;
		File dir = folder("seen", files, EarlyFolderTest::name, i -> image(16, i, planes));
		HeapFit.collect();
		long before = HeapFit.tracked();
		CountDownLatch last = new CountDownLatch(1);
		Future<Boolean>[] counted = futures(1);
		ImagePlus imp = early(dir, null, () -> {
			ImageStack s = ((Opening.Shown) shown).raw();
			for (int i = 1; i < files; i++) assertEquals(sum(filled(16, i, 0)), sum(s.getProcessor(i * planes + 1)));
			// Now all but the last file are read
			FolderPrefetch.readsForTests = i -> {
				if (i == files - 1) OpeningWindowTest.InWindows.await(last);
			};
			counted[0] = HeldOpening.later(() -> {
				try {
					return FailedStepTest.until(() -> {
						HeapFit.collect();
						return HeapFit.tracked() - before >= (files - 1) * HeapFit.needed(planes, 2 * W * H);
					});
				}
				finally {
					last.countDown();
				}
			});
		});
		assertEquals("they are counted", true, HeldOpening.within(counted[0], 1000));
		assertEquals(files * planes, imp.getStackSize());
	}

	@SuppressWarnings("unchecked")
	private static <T> Future<T>[] futures(int n) {
		return new Future[n];
	}

	/** The files are described once, before the image is shown, and those that may have changed since again. */
	@Test
	public void describedOnce() throws Exception {
		File dir = folder("once", 12, EarlyFolderTest::name, i -> image(16, i, 2));
		File changed = new File(dir, name(7));
		long past = TiffImage.pastMillis;
		try {
			for (int k = 0; k < 3; k++) {
				// (just written: a further change might not show in a file's times)
				TiffImage.pastMillis = k == 0 ? past : -past;
				boolean changes = k == 2;
				int[] before = { 0 };
				ImagePlus imp = early(dir, null, () -> {
					before[0] = TiffImage.described.get();
					if (!changes) return;
					ImagePlus other = image(16, 30, 2);
					other.setProperty("Info", String.join("", Collections.nCopies(500, "longer ")));
					assertTrue(new FileSaver(other).saveAsTiffStack(changed.getPath()));
				});
				// (the second file's reader can begin before the files are described, and end after the image is shown)
				int again = TiffImage.described.get() - before[0], least = k == 0 ? 10 : k == 1 ? 0 : 1;
				assertTrue("described again: " + again, again == least || again == least + 1);
				assertEquals(all(ParallelFolderOpener.open(dir.getPath(), null)), all(imp));
			}
		}
		finally {
			TiffImage.pastMillis = past;
		}
	}

	/**
	 * A network client tells the times of a file from what it remembers, and gives
	 * the file as it is now: one that became another since it was described is
	 * opened anew, though it seemed the same just before it was read.
	 */
	@Test
	public void aFileThatOnlySeemsUnchanged() throws Exception {
		long past = TiffImage.pastMillis;
		TiffImage.pastMillis = -past; // (files just written count as told by their times)
		try {
			for (int bits : new int[] { 16, 32, 0 }) {
				// (files of one plane are read as another type without an error: only the look after the read tells)
				int planes = bits == 32 ? 1 : 2;
				File dir = folder("seems" + bits, 12, EarlyFolderTest::name, i -> image(16, i, planes)), changed = new File(dir, name(7));
				// (its pixels begin elsewhere, or are of another type; or it is shorter, and cannot be read as it was)
				ImagePlus other = bits > 0 ? image(bits, 30, planes) : new ImagePlus("odd", IJ.createImage("odd", "16-bit ramp", 5, 5, 2).getStack());
				if (bits > 0) other.setProperty("Info", String.join("", Collections.nCopies(500, "longer ")));
				AtomicInteger stale = new AtomicInteger();
				Work change = () -> {
					List<Object> was = TiffImage.state(changed.getPath());
					save(changed, other);
					List<Object> is = TiffImage.state(changed.getPath());
					TiffImage.looked = s -> is.equals(s) && stale.getAndIncrement() == 0 ? was : s;
				};
				if (bits == 16) {
					ImagePlus imp = early(dir, null, change);
					assertEquals(all(ParallelFolderOpener.open(dir.getPath(), null)), all(imp));
				}
				else assertSaysChanged(dir, 7, change);
				assertTrue("it was looked at again: " + stale, stale.get() > 1);
				TiffImage.looked = null;
			}
		}
		finally {
			TiffImage.pastMillis = past;
		}
	}

	private void assertSaysChanged(File dir, int file, Work change) throws Exception {
		try {
			early(dir, null, change);
			fail();
		}
		catch (IllegalStateException e) {
			assertTrue(e.getMessage(), e.getMessage().startsWith(name(file) + " has changed"));
		}
	}

	/** A file saved over once the user has seen a plane of it: that plane stays, the others are the new file's, and the Log says so. */
	@Test
	public void aFileSavedOverBesideAStep() throws Exception {
		for (boolean zarrs : new boolean[] { false, true }) for (boolean steps : new boolean[] { true, false }) for (boolean saves : new boolean[] { true, false }) {
			String what = (zarrs ? "Zarrs" : "TIFFs") + (steps ? ", a step" : "") + (saves ? ", saved over" : "");
			File dir = tmp.newFolder("over" + zarrs + steps + saves);
			String[] names = new String[8];
			for (int i = 0; i < 8; i++) {
				names[i] = zarrs ? "z" + i : name(i);
				if (zarrs) ZarrFixture.writeV2(new File(dir, names[i]), new long[] { H, W, 4 }, new long[] { 16, 16, 4 }, 'F', null);
				else save(new File(dir, names[i]), image(16, i, 4));
			}
			long[] seen = { 0 };
			log();
			ImagePlus imp = early(dir, null, () -> {
				// (the second plane of file 5)
				if (steps) seen[0] = sum(((Opening.Shown) shown).raw().getProcessor(22));
				if (!saves) return;
				File f = new File(dir, names[5]);
				if (zarrs) {
					// (each chunk in its own file, with other values)
					try (Stream<Path> files = Files.walk(f.toPath())) {
						for (Path chunk : files.filter(p -> p.toFile().isFile() && !p.endsWith(".zarray")).collect(Collectors.toList())) {
							byte[] b = Files.readAllBytes(chunk);
							for (int k = 0; k < b.length; k += 2) b[k] ^= 5;
							Files.write(chunk, b);
						}
					}
					f = new File(f, ".zarray");
				}
				else save(f, image(16, 30, 4));
				// (also where a file system notes times in steps)
				assertTrue(f.setLastModified(System.currentTimeMillis() + 10000));
			});
			String said = log();
			if (steps && saves) assertTrue(what + ": " + said, said.startsWith(names[5] + ": " + (zarrs ? ZarrImage.CHANGED : TiffImage.CHANGED) + " while it was read") && said.trim().split("\\R").length == 1);
			else assertEquals(what, "", said);
			ImagePlus now = ParallelFolderOpener.open(dir.getPath(), null);
			for (int n = 1; n <= 32; n++) {
				long is = sum(now.getStack().getProcessor(n)), found = sum(imp.getStack().getProcessor(n));
				if (n == 22 && steps) {
					assertEquals(what, seen[0], found);
					assertEquals(what, saves, is != found);
				}
				else assertEquals(what + ", plane " + n, is, found);
			}
		}
	}

	/** Its first file is not kept beside the image, nor the planes read of it for its description. */
	@Test
	public void theFirstFileIsNotKept() throws Exception {
		File dir = folder("first", 3, EarlyFolderTest::name, i -> image(16, i, 2));
		String[] names = { name(0), name(1), name(2) };
		FolderPlanes planes = FolderPlanes.of(dir.getPath(), names, names, null, null, 16, true);
		assertNotNull(EarlyFolder.begin(TiffImage.describe(new File(dir, name(0)).getPath()), null, 3, () -> planes, null));
		assertNull(planes.takeFirst());
	}

	/** Whether the image shown is being read, and has not begun to turn virtual (for which the plane shown is read). */
	private boolean isStillRead() {
		try {
			ImageStack s = ((Opening.Shown) shown).raw();
			Object o = s instanceof Opening.Planes ? FailedStepTest.field(Opening.Planes.class, "opening").get(s) : null;
			return o != null && FailedStepTest.field(Opening.class, "state").get(o).toString().equals("READ");
		}
		catch (Exception e) {
			throw new RuntimeException(e);
		}
	}

	/** Once memory has run short, chunks of many planes are read whole, as of a folder that is virtual from the start. */
	@Test
	public void wholeChunksOnceItIsVirtual() throws Exception {
		File dir = tmp.newFolder("deep");
		for (int i = 0; i < 4; i++) ZarrFixture.writeV2(new File(dir, "z" + i), new long[] { H, W, 32 }, new long[] { 16, 16, 32 }, 'F', null);
		ImagePlus expected = ParallelFolderOpener.open(dir.getPath(), null);
		ImagePlus imp = early(dir, null, () -> {
			((Opening.Shown) shown).raw().getPixels(70); // (such a step reads few)
			HeapFit.allocatedForTests = new ArrayList<WeakReference<Object>>() {
				private static final long serialVersionUID = 1L;

				@Override
				public boolean add(WeakReference<Object> plane) {
					if (isStillRead()) throw new HeapFit.DoesNotFit("test");
					return true;
				}
			};
		});
		HeapFit.allocatedForTests = null;
		assertTrue(((Opening.Shown) imp).raw() instanceof ParallelVirtualStack);
		AtomicInteger reads = new AtomicInteger();
		FolderPlanes.readsForTests = i -> {
			if (i == 2) reads.incrementAndGet();
		};
		for (int n = 1; n <= 128; n++) assertEquals("plane " + n, sum(expected.getStack().getProcessor(n)), sum(imp.getStack().getProcessor(n)));
		assertEquals("reads of the third Zarr", 1, reads.get());
	}

	/** Small, plain files go on being read through one open of each, which tells what they are now, whatever was said of them before. */
	@Test
	public void smallFilesByOneOpen() throws Exception {
		File dir = folder("small", 12, EarlyFolderTest::name, i -> image(16, i, 1));
		int before = SmallTiff.images.get();
		ImagePlus imp = early(dir, null, () -> {
			ImagePlus other = image(16, 30, 1);
			other.setProperty("Info", String.join("", Collections.nCopies(500, "longer ")));
			save(new File(dir, name(7)), other);
		});
		assertEquals(12, SmallTiff.images.get() - before);
		assertEquals(all(ParallelFolderOpener.open(dir.getPath(), null)), all(imp));
	}

	/** Closed by the user: the read ends without a message, and nothing is returned to be shown. */
	@Test
	public void closed() throws Exception {
		File dir = folder("closed", 40, EarlyFolderTest::name, i -> image(16, i, 2));
		ImagePlus imp = early(dir, null, () -> {
			shown.changes = false;
			shown.close();
			shown.flush();
		});
		assertTrue(imp == shown);
		assertEquals("", log());
	}

	/** Escape before the image is on the screen ends the folder as it always did; afterwards it does nothing. */
	@Test
	public void escape() throws Exception {
		File dir = folder("escape", 12, EarlyFolderTest::name, i -> image(16, i, 2));
		ImagePlus imp = early(dir, null, () -> IJ.setKeyDown(java.awt.event.KeyEvent.VK_ESCAPE));
		assertEquals(24, imp.getStackSize());
		assertFalse(imp.getStack().isVirtual());
		FolderPrefetch.readsForTests = i -> {
			if (i == 0) IJ.setKeyDown(java.awt.event.KeyEvent.VK_ESCAPE);
		};
		imp = early(dir, null, null);
		assertNull(shown);
		assertEquals(2, imp.getStackSize());
	}

	/** A file that cannot be read closes the image, and the message is the one the folder always had. */
	@Test
	public void aDamagedFile() throws Exception {
		for (boolean cameras : new boolean[] { true, false }) for (boolean one : new boolean[] { false, true }) {
			String what = "cameras " + cameras + ", one plane " + one;
			File dir = tmp.newFolder("damaged" + cameras + one);
			for (int i = 0; i < 8; i++) {
				ImagePlus imp = image(16, i, 3);
				File f = new File(dir, cameras ? camera(i) : name(i));
				if (i != 5) save(f, imp);
				else if (one) {
					TiffFixture.writeZstd(f, W, H, 3, 3);
					byte[] b = Files.readAllBytes(f.toPath());
					Arrays.fill(b, FailedStepTest.strip(b, (H + 2) / 3 * 2), FailedStepTest.strip(b, (H + 2) / 3 * 2) + 8, (byte) 7);
					Files.write(f.toPath(), b);
				}
				else {
					PWT.write(imp, f.getPath()); // (compressed)
					byte[] b = Files.readAllBytes(f.toPath());
					for (int k = 16; k < 200; k++) b[k] = (byte) 0xA5;
					Files.write(f.toPath(), b);
				}
			}
			String bad = cameras ? camera(5) : name(5);
			String[] log = { null };
			String expected = without(dir, null, log, said);
			assertTrue(expected, expected.contains(bad));
			String got;
			try {
				got = all(early(dir, null, () -> {
					if (cameras) besideADamagedPlane(one ? 2 : 0);
					else stepsBesideADamagedPlane(one ? 2 : 0);
				}));
			}
			catch (RuntimeException e) {
				got = e.toString();
			}
			assertEquals(what, expected, got);
			assertEquals(what, log[0], log());
			assertNotNull(shown);
			if (window != null) FailedStepTest.end(window);
			window = null;
			assertEquals("closed", HeldOpening.CANCELLED, HeldOpening.within(HeldOpening.later(() -> ((Opening.Shown) shown).raw().getPixels(unread)), 5000));
		}
	}

	/** While the files are read, plane bad of file 5 being damaged: it is waited for, and the others can be had. */
	private void besideADamagedPlane(int bad) throws Exception {
		ImageStack s = ((Opening.Shown) shown).raw();
		List<Future<?>> waits = new ArrayList<Future<?>>();
		for (int k = 0; k < 2; k++)
			for (int n = 1; n <= 24; n++) {
				final int at = n;
				int file = 0;
				while (!s.getSliceLabel(n).contains(SeriesLayout.distinguishingNames(cameras())[file])) file++;
				int z = s.getSliceLabel(n).endsWith(":3") ? 2 : s.getSliceLabel(n).endsWith(":2") ? 1 : 0;
				Future<Long> plane = HeldOpening.later(() -> sum(s.getProcessor(at)));
				if (file == 5 && z == bad) {
					waits.add(plane);
					unread = n;
				}
				else assertEquals("plane " + n + ", " + s.getSliceLabel(n), sum(file, z, bad), HeldOpening.within(plane, 10000));
			}
		assertEquals(2, waits.size());
		for (Future<?> plane : waits) assertEquals(HeldOpening.WAITS, HeldOpening.within(plane, 50));
	}

	private static long sum(int file, int z, int bad) {
		if (file != 5 || bad == 0) return sum(filled(16, file, z));
		ImageProcessor ip = new ShortProcessor(W, H);
		for (int i = 0; i < W * H; i++) ip.set(i, TiffFixture.value(z, 0, i) & 0xFFFF);
		return sum(ip);
	}

	private static String[] cameras() {
		String[] names = new String[8];
		for (int i = 0; i < 8; i++) names[i] = camera(i);
		return names;
	}

	/** The same with ImageJ's window and its slider: a step to such a plane keeps the user from no other. */
	private void stepsBesideADamagedPlane(int bad) throws Exception {
		showInAWindow();
		unread = 16 + bad;
		for (int n : new int[] { 16 + bad, 19, 16 + bad, 15, 17, 24, 18 - bad, 1, 16 + bad, 14 }) {
			boolean there = n != unread;
			move(n);
			if (there) assertTrue("plane " + n, FailedStepTest.until(() -> at() == n));
			else Thread.sleep(100);
			assertEquals("plane " + n, there, at() == n);
			if (there) assertEquals("plane " + n, sum((n - 1) / 3, (n - 1) % 3, bad), sum(shown.getProcessor()));
		}
	}

	private void showInAWindow() throws Exception {
		EventQueue.invokeAndWait(() -> {
			try {
				window = FailedStepTest.windowOf(shown);
			}
			catch (Exception e) {
				throw new RuntimeException(e);
			}
		});
	}

	private int at() {
		return ((Opening.Shown) shown).shown();
	}

	private void move(int n) throws Exception {
		move("zSelector", n);
	}

	private void move(String slider, int n) throws Exception {
		EventQueue.invokeAndWait(() -> {
			try {
				FailedStepTest.moved(window, (ScrollbarWithLabel) FailedStepTest.field(StackWindow.class, slider).get(window), n);
			}
			catch (Exception e) {
				throw new RuntimeException(e);
			}
		});
	}


	/** Memory runs short: the image goes on as the folder's virtual stack, with the lines of the files not read yet and one that says so. */
	@Test
	public void shortOfMemory() throws Exception {
		File dir = folder("short", 10, EarlyFolderTest::camera, i -> i == 9 ? new ImagePlus("odd", new ShortProcessor(W + 1, H)) : calibrated(image(16, i, i == 8 ? 2 : 3)));
		for (Error e : new Error[] { new HeapFit.DoesNotFit("test"), new OutOfMemoryError("test") }) {
			ImagePlus expected = ParallelFolderOpener.open(dir.getPath(), null);
			log();
			ImagePlus imp = early(dir, null, () -> HeapFit.allocatedForTests = new ArrayList<WeakReference<Object>>() {
				private static final long serialVersionUID = 1L;

				@Override
				public boolean add(WeakReference<Object> plane) {
					if (isStillRead()) throw e;
					return true;
				}
			});
			HeapFit.allocatedForTests = null;
			assertTrue(((Opening.Shown) imp).raw() instanceof ParallelVirtualStack);
			for (int n = 1; n <= expected.getStackSize(); n++) {
				assertEquals("plane " + n, sum(expected.getStack().getProcessor(n)), sum(imp.getStack().getProcessor(n)));
				assertEquals(expected.getStack().getSliceLabel(n), imp.getStack().getSliceLabel(n));
				assertEquals("a calibrated value of plane " + n, 2 * expected.getStack().getProcessor(n).get(3, 4) + 1, imp.getStack().getProcessor(n).getPixelValue(3, 4), 0);
			}
			List<String> lines = Arrays.stream(log().split("\\R")).filter(l -> !l.isEmpty()).collect(Collectors.toList());
			String last = lines.remove(lines.size() - 1);
			assertTrue(last, last.startsWith("short: opened as a virtual stack") && last.endsWith(Opening.LOST));
			assertEquals("the file that was not reached", FolderPlanes.wrongSize(camera(9), W, H, W + 1, H), lines.remove(lines.size() - 1));
			assertEquals("none of a file that was tried as a virtual stack first", "[]", lines.toString());
		}
	}

	/**
	 * Memory runs short while the window's slider, a key or Play waits for a file that is
	 * gone: they come to the empty slice of the virtual stack, and go on past it.
	 */
	@Test
	public void toAGoneFileAsMemoryRunsShort() throws Exception {
		Hashtable<?, ?> commands = FailedStepTest.keys();
		try {
			for (String waits : new String[] { "slider", "key", "play" }) {
				File dir = folder("gone " + waits, 10, EarlyFolderTest::name, i -> image(16, i, 3));
				ImagePlus imp = early(dir, null, () -> {
					showInAWindow();
					move(18);
					assertTrue(FailedStepTest.until(() -> at() == 18));
					assertTrue(new File(dir, name(6)).delete());
					shown.getCalibration().fps = 200;
					if (waits.equals("slider")) move(19);
					else IJ.doCommand(shown, waits.equals("key") ? "Next Slice [>]" : "Start Animation [\\]");
					Thread.sleep(200);
					assertEquals(waits + ": it waits, as the read may yet have the file", 18, at());
					HeapFit.allocatedForTests = new ArrayList<WeakReference<Object>>() {
						private static final long serialVersionUID = 1L;

						@Override
						public boolean add(WeakReference<Object> plane) {
							if (isStillRead()) throw new HeapFit.DoesNotFit("test");
							return true;
						}
					};
				});
				HeapFit.allocatedForTests = null;
				if (waits.equals("play")) {
					assertTrue("Play stopped at " + at() + ": " + said, FailedStepTest.until(() -> at() > 24));
					window.setAnimate(false);
					assertTrue(FailedStepTest.until(() -> !isCommanded("Start Animation")));
				}
				else assertEmpty(waits, imp);
				for (boolean next : new boolean[] { true, false }) {
					move(next ? 18 : 20);
					assertTrue(FailedStepTest.until(() -> at() == (next ? 18 : 20)));
					IJ.doCommand(imp, next ? "Next Slice [>]" : "Previous Slice [<]");
					assertEmpty(waits + ", then a key", imp);
				}
				move(22);
				assertTrue(FailedStepTest.until(() -> at() == 22));
				assertEquals("a slice after it", sum(filled(16, 7, 0)), sum(imp.getProcessor()));
				String log = log();
				assertEquals(waits + ", told once: " + log, 2, log.split("The window shows an empty plane", -1).length);
				assertFalse(log, log.contains("Exception") || log.contains("The window may still show"));
				FailedStepTest.end(window);
				window = null;
			}
		}
		finally {
			FailedStepTest.set(Menus.class, null, "pluginsTable", commands);
		}
	}

	/** Without memory for a plane once the image has turned virtual the slider's step says so, also before it has its virtual stack. */
	@Test
	public void aStepWithoutMemoryAsItTurnsTells() throws Exception {
		CountDownLatch free = new CountDownLatch(1);
		boolean[] turned = { false };
		File dir = folder("no memory", 10, EarlyFolderTest::name, i -> image(16, i, 3));
		Thread.UncaughtExceptionHandler was = Thread.getDefaultUncaughtExceptionHandler();
		Thread.setDefaultUncaughtExceptionHandler((t, e) -> {});
		try {
			early(dir, null, () -> {
				showInAWindow();
				move(4);
				assertTrue(FailedStepTest.until(() -> at() == 4));
				EventQueue.invokeLater(() -> {
					try {
						free.await(20, TimeUnit.SECONDS);
					}
					catch (InterruptedException e) {
						throw new RuntimeException(e);
					}
				});
				HeapFit.allocatedForTests = new ArrayList<WeakReference<Object>>() {
					private static final long serialVersionUID = 1L;

					@Override
					public boolean add(WeakReference<Object> plane) {
						if (Opening.isRead(shown)) throw new HeapFit.DoesNotFit("test");
						if (turned[0]) throw new OutOfMemoryError("Java heap space");
						return true;
					}
				};
				new Thread(() -> {
					try {
						FailedStepTest.until(() -> !Opening.isRead(shown));
						turned[0] = true;
						// (from here: the event thread is held)
						FailedStepTest.moved(window, (ScrollbarWithLabel) FailedStepTest.field(StackWindow.class, "zSelector").get(window), 25);
						Thread.sleep(700);
					}
					catch (Exception e) {
						throw new RuntimeException(e);
					}
					finally {
						free.countDown();
					}
				}, "mover").start();
			});
			HeldOpening.settle();
			String log = log();
			assertTrue(log, log.contains("Not enough memory to read the plane"));
		}
		finally {
			free.countDown();
			HeapFit.allocatedForTests = null;
			Thread.setDefaultUncaughtExceptionHandler(was);
		}
	}

	/** The image turned virtual at a slice whose file is gone, and so keeps its first stack for now: that one gives empty slices too, of a composite as well, and to the wheel. */
	@Test
	public void beforeItHasItsVirtualStack() throws Exception {
		Hashtable<?, ?> commands = FailedStepTest.keys();
		try {
			for (String how : new String[] { "a stack's slider", "a stack's wheel", "a composite's slider", "a composite's wheel" }) {
				boolean cameras = how.contains("composite"), wheel = how.contains("wheel");
				File dir = folder(how, 10, cameras ? EarlyFolderTest::camera : EarlyFolderTest::name, i -> image(16, i, cameras ? 1 : 3));
				ImagePlus imp = early(dir, null, () -> {
					showInAWindow();
					assertEquals("(a plane that the first file brought, and the virtual stack does not have)", 1, at());
					// (the first two files are read, the others held back)
					java.lang.reflect.Method there = Opening.Planes.class.getDeclaredMethod("at", int.class);
					there.setAccessible(true);
					assertTrue(FailedStepTest.until(() -> there.invoke(((Opening.Shown) shown).raw(), cameras ? 2 : 4) != null));
					for (int i = 0; i < (cameras ? 2 : 1); i++) assertTrue(new File(dir, cameras ? camera(i) : name(i)).delete());
					HeapFit.allocatedForTests = new ArrayList<WeakReference<Object>>() {
						private static final long serialVersionUID = 1L;

						@Override
						public boolean add(WeakReference<Object> plane) {
							if (isStillRead()) throw new HeapFit.DoesNotFit("test");
							return true;
						}
					};
				});
				HeapFit.allocatedForTests = null;
				assertTrue(((Opening.Shown) imp).raw() instanceof Opening.Planes);
				log();
				if (wheel) FailedStepTest.tick(window, 1);
				else move(cameras ? "cSelector" : "zSelector", 2);
				assertTrue(how + ", at " + at() + ": " + said, FailedStepTest.until(() -> at() == 2));
				HeldOpening.settle();
				assertEquals(cameras, imp.isComposite());
				assertEquals(how, 0, empty(imp));
				// (it waited for the step, whose message comes on the event thread after that)
				HeldOpening.settle();
				String log = log();
				assertTrue(log, log.contains("The window shows an empty plane") && !log.contains("Exception") && !log.contains("The window may still show"));
				try {
					imp.getStack().getProcessor(2);
					fail("a script gets the error");
				}
				catch (RuntimeException e) {
					assertTrue(e.getMessage(), e.getMessage().contains("cannot be read any more"));
				}
				assertTrue(((Opening.Shown) imp).raw() instanceof Opening.Planes);
				if (wheel && !cameras) for (int n = 3; n <= 4; n++) { // (the wheel goes through the channels of a hyperstack)
					int next = n;
					FailedStepTest.tick(window, 1);
					assertTrue(how + ", at " + at(), FailedStepTest.until(() -> at() == next));
				}
				else move(cameras ? "tSelector" : "zSelector", cameras ? 2 : 4);
				assertTrue(how + ", at " + at(), FailedStepTest.until(() -> at() == 4));
				HeldOpening.settle(); // (without the plugin's own listener the wheel's step is made on the event thread, slice first and pixels after)
				assertEquals(sum(filled(16, cameras ? 3 : 1, 0)), sum(imp.getProcessor()));
				assertTrue("it has its virtual stack", FailedStepTest.until(() -> ((Opening.Shown) imp).raw() instanceof ParallelVirtualStack));
				FailedStepTest.end(window);
				window = null;
			}
		}
		finally {
			FailedStepTest.set(Menus.class, null, "pluginsTable", commands);
		}
	}

	/** Every channel of an 8-bit folder has the first file's range, as without this, also if memory runs short. */
	@Test
	public void theRangeOf8BitChannels() throws Exception {
		File dir = folder("8 bits", 8, EarlyFolderTest::camera, i -> {
			ImagePlus imp = image(8, i, 2);
			imp.setDisplayRange(i == 0 ? 5 : 20 + i, i == 0 ? 99 : 200);
			return imp;
		});
		assertSameAsWithout("in memory", dir, null, true);
		ImagePlus imp = early(dir, null, () -> HeapFit.allocatedForTests = new ArrayList<WeakReference<Object>>() {
			private static final long serialVersionUID = 1L;

			@Override
			public boolean add(WeakReference<Object> plane) {
				if (isStillRead()) throw new HeapFit.DoesNotFit("test");
				return true;
			}
		});
		HeapFit.allocatedForTests = null;
		assertTrue(((Opening.Shown) imp).raw() instanceof ParallelVirtualStack);
		assertTrue(imp.isComposite());
		for (int n = 1; n <= imp.getStackSize(); n++) {
			imp.setSlice(n);
			for (LUT l : ((CompositeImage) imp).getLuts()) assertEquals("slice " + n, "5.0 99.0", l.min + " " + l.max);
			assertEquals(5, imp.getDisplayRangeMin(), 0);
			assertEquals(99, imp.getDisplayRangeMax(), 0);
		}
	}

	private void assertEmpty(String what, ImagePlus imp) throws Exception {
		assertTrue(what + ": at " + at() + ": " + said, FailedStepTest.until(() -> at() == 19 && !isCommanded(" Slice [")));
		HeldOpening.settle();
		// (its text is at the top)
		assertEquals(what, 0, empty(imp));
	}

	/** A pixel at the foot of the empty plane that the image has once its step is made: who takes it for data waits for that, and gets the error. */
	private static int empty(ImagePlus imp) {
		try {
			imp.getProcessor();
			fail("a script takes the empty plane at " + imp.getCurrentSlice());
		}
		catch (RuntimeException e) {
			assertTrue(e.getMessage(), e.getMessage().contains("cannot be read any more"));
		}
		return FailedStepTest.pixels(imp)[(H - 1) * imp.getWidth() + 3];
	}

	private static boolean isCommanded(String command) {
		for (Thread t : Thread.getAllStackTraces().keySet()) if (t.getName().contains(command)) return true;
		return false;
	}

	/** The file by which the folder is looked at becomes one of another type after it was described: it is read as what it is and converted to the folder's type, or the folder says that it has changed, with first planes shown early or not, read ahead or not. */
	@Test
	public void theFirstFileChangesOnceDescribed() throws Exception {
		for (boolean wanted : new boolean[] { true, false }) for (String readers : new String[] { "1", "3" }) {
			// (without the setting and readers nothing is between the two looks)
			if (!wanted && readers.equals("1")) continue;
			System.setProperty(FolderPrefetch.READERS_PROPERTY, readers);
			// (some file systems list the newest first: that is the folder's last file, or its first if they are made backwards)
			for (int planes : new int[] { 1, 3 }) for (boolean back : new boolean[] { true, false }) {
				String what = "first planes early: " + wanted + ", " + readers + " readers, " + planes + " planes, made backwards: " + back;
				File dir = folder("first" + wanted + readers + planes + back, 12, i -> name(back ? 11 - i : i), i -> image(16, i, planes));
				// (it is the first the system lists)
				String first = FolderListing.of(dir.getPath()).withoutSubfolders()[0];
				int at = dir.list((d, n) -> n.compareTo(first) < 0).length;
				AtomicInteger changed = new AtomicInteger();
				Runnable change = () -> {
					if (changed.getAndIncrement() == 0) save(new File(dir, first), image(32, 30, planes));
				};
				if (wanted) {
					// (the first look at a file is before it is described; the next is at another file)
					AtomicInteger looks = new AtomicInteger();
					TiffImage.looked = s -> {
						if (looks.incrementAndGet() == 2) change.run();
						return s;
					};
				}
				else FolderPrefetch.readsForTests = i -> {
					if (i == at) change.run();
				};
				ImagePlus imp;
				try {
					imp = wanted ? early(dir, null, null) : ParallelFolderOpener.open(dir.getPath(), null);
				}
				catch (IllegalStateException e) {
					// (the folder is on the screen by then, unless the file is its first)
					assertTrue(what + ": " + e, wanted && at > 0 && e.getMessage().startsWith(first + " has changed"));
					continue;
				}
				finally {
					TiffImage.looked = null;
					FolderPrefetch.readsForTests = null;
				}
				assertTrue(what, changed.get() > 0);
				assertEquals(what, 12 * planes, imp.getStackSize());
				for (int n = 1; n <= 12 * planes; n++) {
					int file = (n - 1) / planes, z = (n - 1) % planes;
					ImageProcessor is = imp.getStack().getProcessor(n), was = filled(file == at ? 32 : 16, file == at ? 30 : back ? 11 - file : file, z);
					if (file == at) {
						// (ImageJ scales 32-bit planes to 16 bits by the range the file is shown with, its first plane's)
						ImageProcessor range = filled(32, 30, 0);
						range.resetMinAndMax();
						was.setMinAndMax(range.getMin(), range.getMax());
						was = was.convertToShort(true);
					}
					for (int i = 0; i < W * H; i++) assertEquals(what + ", plane " + n, was.getf(i), is.getf(i), 0);
				}
			}
		}
	}

	/** A file that has become another since the folder was opened. */
	@Test
	public void aFileThatChanges() throws Exception {
		for (int planes : new int[] { 2, 4 }) {
			File dir = folder("changes" + planes, 8, EarlyFolderTest::name, i -> image(16, i, 3));
			try {
				early(dir, null, () -> save(new File(dir, name(6)), image(16, 6, planes)));
				fail();
			}
			catch (IllegalStateException e) {
				assertTrue(e.getMessage(), e.getMessage().startsWith(name(6) + " has changed"));
			}
		}
		// Another type; and another size, for which it is left out, also the last one
		for (int planes : new int[] { 1, 3 }) {
			File dir = folder("type" + planes, 8, EarlyFolderTest::name, i -> image(16, i, planes));
			assertSaysChanged(dir, 6, () -> save(new File(dir, name(6)), image(32, 6, planes)));
		}
		for (int file : new int[] { 6, 7 }) {
			File dir = folder("size" + file, 8, EarlyFolderTest::name, i -> image(16, i, 3));
			assertSaysChanged(dir, file, () -> save(new File(dir, name(file)), new ImagePlus("odd", new ShortProcessor(W + 1, H))));
		}
	}
}
