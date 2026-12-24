package edu.abc.berkeley;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.awt.Color;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.PrintStream;
import java.io.RandomAccessFile;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Random;

import org.junit.After;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import ij.ImagePlus;
import ij.ImageStack;
import ij.ParallelVirtualStack;
import ij.VirtualStack;
import ij.gui.Overlay;
import ij.gui.Roi;
import ij.io.FileSaver;
import ij.plugin.Duplicator;
import ij.plugin.HyperStackConverter;
import ij.plugin.ParallelFolderOpener;
import ij.plugin.ZProjector;
import ij.process.ByteProcessor;
import ij.process.ColorProcessor;
import ij.process.FloatProcessor;
import ij.process.ImageProcessor;
import ij.process.LUT;
import ij.process.ShortProcessor;

/**
 * A folder of TIFFs as a virtual stack that the plugin reads (the dialog's
 * "Use virtual stack"): every plane of every file as in memory, in any order;
 * no file of the folder is ever saved over; and a folder that cannot be read so
 * opens as it did.
 */
public class FolderPlanesTest {

	private static final int W = 30, H = 20;

	@Rule
	public TemporaryFolder tmp = new TemporaryFolder();

	@BeforeClass
	public static void nativesRequired() {
		Natives.required();
	}

	private final PrintStream out = System.out;
	private final ByteArrayOutputStream said = new ByteArrayOutputStream();

	/** Without ImageJ's window its Log goes to the console. */
	@Before
	public void listen() {
		System.setOut(new PrintStream(said, true));
	}

	@After
	public void asOutsideTests() {
		System.setOut(out);
		HeapFit.failAtForTests = -1;
		ImageJTiffWriter.minBytes = ImageJTiffWriter.MIN_BYTES;
	}

	/** The Log's lines since the last call. */
	private String log() {
		String log = said.toString();
		said.reset();
		return log;
	}

	private static ImagePlus open(File dir, String options) {
		return ParallelFolderOpener.open(dir.getPath(), options, null);
	}

	/** The folder as a virtual stack that the plugin reads. */
	private static ImagePlus virtual(File dir) {
		ImagePlus imp = open(dir, "virtual");
		assertNotNull("the folder did not open", imp);
		assertEquals(ParallelVirtualStack.class, imp.getStack().getClass());
		return imp;
	}

	private static ImageProcessor filled(int bits, int file, int z) {
		ImageProcessor ip = bits == 8 ? new ByteProcessor(W, H) : bits == 16 ? new ShortProcessor(W, H) : bits == 32 ? new FloatProcessor(W, H) : new ColorProcessor(W, H);
		for (int i = 0; i < W * H; i++) {
			if (bits == 24) ip.set(i, 0xFF000000 | (file * 7 + i) % 256 << 16 | i % 256 << 8 | (z * 13 + file) % 256);
			else ip.setf(i, (file * 97 + z * 31 + i) % (bits == 8 ? 256 : 30000));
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

	private static void imageJ(File f, ImagePlus imp) {
		FileSaver saver = new FileSaver(imp);
		assertTrue(imp.getStackSize() > 1 ? saver.saveAsTiffStack(f.getPath()) : saver.saveAsTiff(f.getPath()));
	}

	/** A BigTIFF, as cpp-tiff writes them. */
	private static void big(File f, int file, int planes) {
		short[][] s = new short[planes][];
		for (int z = 0; z < planes; z++) s[z] = (short[]) filled(16, file, z).getPixels();
		new ParallelWriteNative().parallelWriteTiff(f.getPath(), s, W, H, planes, 16);
	}

	/** files files f00.tif, ... of planes planes each, ImageJ's or BigTIFFs. */
	private File folder(String name, int files, int planes, boolean big) throws IOException {
		File dir = tmp.newFolder(name);
		for (int i = 0; i < files; i++) {
			File f = new File(dir, String.format("f%02d.tif", i));
			if (big) big(f, i, planes);
			else imageJ(f, image(16, i, planes));
		}
		return dir;
	}

	/** Two cameras at time points, each file of planes planes. */
	private File cameras(String name, int times, int planes) throws IOException {
		File dir = tmp.newFolder(name);
		for (int t = 0; t < times; t++)
			for (int c = 0; c < 2; c++) big(new File(dir, String.format("scan_Cam%s_ch0_t%04d.tif", c == 0 ? "A" : "B", t)), 2 * t + c, planes);
		return dir;
	}

	private static void assertPixels(String what, Object expected, Object pixels) {
		assertEquals(what, expected.getClass(), pixels.getClass());
		if (expected instanceof byte[]) assertArrayEquals(what, (byte[]) expected, (byte[]) pixels);
		else if (expected instanceof short[]) assertArrayEquals(what, (short[]) expected, (short[]) pixels);
		else if (expected instanceof int[]) assertArrayEquals(what, (int[]) expected, (int[]) pixels);
		else assertArrayEquals(what, (float[]) expected, (float[]) pixels, 0f);
	}

	/** Dimensions, calibration and every plane as in memory: one after another, back again, and in no order. */
	private static void assertAsInMemory(String what, ImagePlus memory, ImagePlus virtual) {
		assertFalse(what, memory.getStack().isVirtual());
		assertTrue(what, virtual.getStack().isVirtual());
		assertArrayEquals(what, memory.getDimensions(), virtual.getDimensions());
		assertEquals(what, memory.getOpenAsHyperStack(), virtual.getOpenAsHyperStack());
		assertEquals(what, memory.getType(), virtual.getType());
		assertEquals(what, memory.getTitle(), virtual.getTitle());
		assertEquals(what, memory.getCalibration().toString(), virtual.getCalibration().toString());
		ImageStack a = memory.getStack(), b = virtual.getStack();
		int n = a.getSize();
		assertEquals(what, n, b.getSize());
		for (int i = 1; i <= n; i++) assertPixels(what + ", plane " + i, a.getPixels(i), b.getPixels(i));
		for (int i = n; i >= 1; i--) assertPixels(what + ", back, plane " + i, a.getPixels(i), b.getPixels(i));
		Random r = new Random(7);
		for (int k = 0; k < 3 * n; k++) {
			int i = 1 + r.nextInt(n);
			assertPixels(what + ", jump to plane " + i, a.getPixels(i), b.getPixels(i));
		}
	}

	/** ImageJ's reader knows no BigTIFFs: these gave blank planes, or an image of 0 x 0 pixels. */
	@Test
	public void bigTiffsGiveThePlanesTheyGiveInMemory() throws Exception {
		for (int planes : new int[] { 1, 3 }) {
			File dir = folder("big" + planes, 23, planes, true);
			ImagePlus imp = virtual(dir);
			assertEquals(23 * planes, imp.getStackSize());
			assertAsInMemory(planes + " planes a file", open(dir, ""), imp);
		}
		assertEquals("", log());
	}

	@Test
	public void camerasAndTimePointsAreAHyperstackAsInMemory() throws Exception {
		for (int planes : new int[] { 1, 4 }) {
			File dir = cameras("cameras" + planes, 9, planes);
			ImagePlus imp = virtual(dir);
			assertArrayEquals(new int[] { W, H, 2, planes, 9 }, imp.getDimensions());
			assertTrue(imp.isHyperStack());
			assertAsInMemory(planes + " planes a file", open(dir, ""), imp);
			ImagePlus flat = open(dir, "virtual nohyperstack");
			assertArrayEquals(new int[] { W, H, 1, 18 * planes, 1 }, flat.getDimensions());
			assertAsInMemory(planes + " planes a file, flat", open(dir, "nohyperstack"), flat);
		}
		// As many planes in all, but not in each: no hyperstack
		File dir = cameras("uneven cameras", 2, 2);
		big(new File(dir, "scan_CamB_ch0_t0000.tif"), 1, 1);
		big(new File(dir, "scan_CamA_ch0_t0001.tif"), 2, 3);
		assertArrayEquals(new int[] { W, H, 1, 8, 1 }, virtual(dir).getDimensions());
		assertAsInMemory("uneven", open(dir, ""), virtual(dir));
	}

	/** Files of ImageJ's, of every type, one plane each and several; and a folder where some hold more than others. */
	@Test
	public void imageJsFilesGiveThePlanesTheyGiveInMemory() throws Exception {
		for (int bits : new int[] { 8, 16, 24, 32 })
			for (int planes : new int[] { 1, 2 }) {
				File dir = tmp.newFolder("ij" + bits + " " + planes);
				for (int i = 0; i < 11; i++) imageJ(new File(dir, "f" + i + ".tif"), image(bits, i, planes));
				assertAsInMemory(bits + " bits, " + planes + " planes", open(dir, ""), virtual(dir));
			}
		File dir = tmp.newFolder("uneven");
		for (int i = 0; i < 11; i++) big(new File(dir, "f" + i + ".tif"), i, 1 + i * 5 % 7);
		assertAsInMemory("uneven", open(dir, ""), virtual(dir));
		// One plane of three 16-bit samples: a channel each
		dir = tmp.newFolder("samples");
		for (int i = 0; i < 5; i++) TiffFixture.write(new File(dir, "f" + i + ".tif"), W, H, 2, 3, false);
		assertAsInMemory("samples", open(dir, ""), virtual(dir));
	}

	/** What scripts read of a virtual folder stays: the files' names whole as labels, the first file's range and calibration. */
	@Test
	public void aFolderOfSinglePlanesLooksAsBefore() throws Exception {
		File dir = tmp.newFolder("scan");
		VirtualStack before = new VirtualStack(W, H, null, dir.getPath() + File.separator);
		for (int i = 0; i < 12; i++) {
			String name = String.format("scan_0000_x%03d_488nm.tif", i);
			ImagePlus one = image(16, i, 1);
			one.setDisplayRange(5 + i, 300 + i);
			imageJ(new File(dir, name), one);
			before.addSlice(name);
		}
		ImagePlus imp = virtual(dir);
		VirtualStack stack = (VirtualStack) imp.getStack();
		assertEquals(before.getDirectory(), stack.getDirectory());
		assertEquals(16, stack.getBitDepth());
		for (int i = 1; i <= 12; i++) {
			assertEquals(before.getSliceLabel(i), stack.getSliceLabel(i));
			assertEquals(before.getFileName(i), stack.getFileName(i));
			assertPixels("plane " + i, before.getPixels(i), stack.getPixels(i));
		}
		assertEquals("scan", imp.getTitle());
		assertEquals(5, imp.getDisplayRangeMin(), 0);
		assertEquals(300, imp.getDisplayRangeMax(), 0);
		assertEquals(0.25, imp.getCalibration().pixelWidth, 1e-9);
		assertEquals(0.25, imp.getCalibration().pixelDepth, 1e-9);
		assertEquals("micron", imp.getCalibration().getUnit());
		assertEquals(dir.getPath(), imp.getOriginalFileInfo().directory);
		assertEquals("", imp.getOriginalFileInfo().fileName);
		assertEquals("the first file's", H, imp.getOriginalFileInfo().height);
		// Of files of several planes the label also tells the plane
		File stacks = folder("stacks", 3, 2, false);
		imp = virtual(stacks);
		assertEquals("f00.tif:1", imp.getStack().getSliceLabel(1));
		assertEquals("f02.tif:2", imp.getStack().getSliceLabel(6));
	}

	@Test
	public void theFilesChosenAreTheOnesRead() throws Exception {
		File dir = folder("chosen", 20, 1, true);
		for (String options : new String[] { "filter=f1", "start=4", "start=3 step=5", "filter=(f0[2-7])", "start=2 step=3 filter=f0" })
			assertAsInMemory(options, open(dir, options), open(dir, "virtual " + options));
	}

	/** Slices deleted, or shown in another order, keep their planes and labels; copies and projections are as in memory. */
	@Test
	public void imageJsCommandsFindThePlanes() throws Exception {
		File dir = cameras("commands", 6, 3);
		ImagePlus memory = open(dir, ""), imp = virtual(dir);
		ImagePlus copy = new Duplicator().run(imp);
		assertFalse(copy.getStack().isVirtual());
		assertArrayEquals(memory.getDimensions(), copy.getDimensions());
		for (int i = 1; i <= 36; i++) assertPixels("duplicate, " + i, memory.getStack().getPixels(i), copy.getStack().getPixels(i));
		assertPixels("projection", ZProjector.run(memory, "max").getProcessor().getPixels(), ZProjector.run(imp, "max").getProcessor().getPixels());
		imp = open(dir, "virtual nohyperstack");
		memory = open(dir, "nohyperstack");
		List<String> labels = new ArrayList<String>();
		for (int i = 1; i <= imp.getStackSize(); i++) labels.add(imp.getStack().getSliceLabel(i));
		for (int n : new int[] { 30, 1, 7, 7, 20 }) {
			imp.getStack().deleteSlice(n);
			memory.getStack().deleteSlice(n);
			labels.remove(n - 1);
		}
		VirtualStack stack = (VirtualStack) imp.getStack();
		assertEquals(labels.size(), stack.getSize());
		for (int i = 1; i <= stack.getSize(); i++) {
			assertPixels("after deleting, " + i, memory.getStack().getPixels(i), stack.getPixels(i));
			assertEquals(labels.get(i - 1), stack.getSliceLabel(i));
			assertTrue(stack.getSliceLabel(i).startsWith(stack.getFileName(i)));
		}
		// Stack to Hyperstack with another order: the label is that of the plane shown
		imp = open(dir, "virtual nohyperstack");
		ImageStack planes = open(dir, "virtual nohyperstack").getStack();
		HyperStackConverter.toHyperStack(imp, 2, 3, 6, "xyzct", "grayscale");
		int[] shown = new int[36];
		for (int i = 1; i <= 36; i++) {
			for (int k = 1; k <= 36; k++) if (planes.getSliceLabel(k).equals(imp.getStack().getSliceLabel(i))) shown[i - 1] = k;
			assertPixels("reordered, " + i, planes.getPixels(shown[i - 1]), imp.getStack().getPixels(i));
		}
		assertEquals("the second channel's first plane comes second", 4, shown[1]);
	}

	private static ImageStack stackOf(File dir) {
		return open(dir, "virtual").getStack();
	}

	/** Folders the plugin does not read so open as ImageJ's virtual stacks, as before. */
	@Test
	public void otherFoldersOpenAsBefore() throws Exception {
		File size = folder("size", 5, 1, false);
		ImagePlus wide = new ImagePlus("wide", new ShortProcessor(W + 8, H));
		imageJ(new File(size, "f02.tif"), wide);
		File type = folder("type", 5, 1, false);
		imageJ(new File(type, "f02.tif"), image(8, 2, 1));
		File png = folder("png", 5, 1, false);
		assertTrue(new FileSaver(image(8, 2, 1)).saveAsPng(new File(png, "f02a.png").getPath()));
		File junk = folder("junk", 5, 1, false);
		Files.write(new File(junk, "f02.tif").toPath(), "no TIFF at all".getBytes("US-ASCII"));
		File overlay = folder("overlay", 5, 1, false);
		ImagePlus marked = image(16, 0, 1);
		marked.setOverlay(new Overlay(new Roi(2, 3, 5, 6)));
		imageJ(new File(overlay, "f00.tif"), marked);
		File dicom = tmp.newFolder("dicom");
		for (int i = 0; i < 5; i++) {
			ImagePlus one = image(16, i, 1);
			one.setProperty("Info", "0020,0013  Image Number: " + (5 - i) + "\n7FE0,0010  Pixel Data: 1200\n");
			imageJ(new File(dicom, "f0" + i + ".tif"), one);
		}
		// (files of another size or type are shown as ImageJ's stack shows them: see FolderOfUnlikeFilesTest)
		File large = folder("large", 5, 1, false);
		imageJ(new File(large, "f02.tif"), new ImagePlus("large", new ShortProcessor(2 * W, H)));
		assertEquals(W, stackOf(size).getWidth());
		assertEquals(16, stackOf(type).getProcessor(3).getBitDepth());
		for (File dir : new File[] { png, large, overlay, dicom }) assertEquals(dir.getName(), VirtualStack.class, stackOf(dir).getClass());
		assertEquals(6, stackOf(png).getSize());
		assertEquals(5, stackOf(junk).getSize());
		try {
			stackOf(junk).getProcessor(3);
			fail("what is no image was shown to a script");
		}
		catch (RuntimeException e) {
			assertTrue(e.getMessage(), e.getMessage().contains("f02.tif"));
		}
		assertNotNull(stackOf(overlay).getProcessor(1).getOverlay());
		File plain = folder("plain", 5, 1, false);
		assertEquals(VirtualStack.class, ParallelFolderOpener.open(plain.getPath(), 2 * W, H, "virtual").getStack().getClass());
		assertEquals(2 * W, ParallelFolderOpener.open(plain.getPath(), 2 * W, H, "virtual").getWidth());
		ImagePlus as32 = open(plain, "virtual bitdepth=32");
		assertEquals(VirtualStack.class, as32.getStack().getClass());
		assertEquals(32, as32.getStack().getProcessor(2).getBitDepth());
		assertEquals(VirtualStack.class, open(plain, "virtual scale=50").getStack().getClass());
		// The dialog's "RGB" (no option of a script sets it)
		ParallelFolderOpener opener = new ParallelFolderOpener();
		for (String field : new String[] { "convertToRGB", "openAsVirtualStack" }) {
			Field f = ParallelFolderOpener.class.getDeclaredField(field);
			f.setAccessible(true);
			f.set(opener, true);
		}
		assertEquals(VirtualStack.class, opener.openFolder(plain.getPath()).getStack().getClass());
	}

	/** In the colors of the first file, as ImageJ's. */
	@Test
	public void theFirstFilesColorsAreShown() throws Exception {
		File dir = tmp.newFolder("colors");
		for (int i = 0; i < 5; i++) {
			ImagePlus one = image(8, i, 1);
			one.getProcessor().setLut(LUT.createLutFromColor(i == 0 ? Color.red : Color.green));
			imageJ(new File(dir, "f" + i + ".tif"), one);
		}
		ImagePlus imp = virtual(dir);
		assertEquals(0xFFFF0000, imp.getStack().getColorModel().getRGB(255));
		assertEquals(0xFFFF0000, imp.getProcessor().getColorModel().getRGB(255));
	}

	/** An ImageJ stack that ends early gives the slices it holds, and the Log says so once. */
	@Test
	public void aFileThatEndsEarlyIsReadAsFarAsItGoes() throws Exception {
		File dir = folder("short", 6, 4, false);
		File cut = new File(dir, "f03.tif");
		try (RandomAccessFile f = new RandomAccessFile(cut, "rw")) {
			f.setLength(f.length() - 3 * W * H);
		}
		log();
		ImagePlus imp = virtual(dir);
		assertEquals(PRT.endsEarly("f03.tif", 2, 4), log().trim());
		assertEquals(22, imp.getStackSize());
		assertAsInMemory("cut", open(dir, ""), imp);
	}

	// --- Saving ---

	private static void assertRefused(String what, ImagePlus imp, File target, File source) throws IOException {
		byte[] before = Files.readAllBytes(source.toPath());
		String[] beside = source.getParentFile().list();
		try {
			PWT.write(imp, target.getPath());
			fail(what + ": saved over a file of the folder");
		}
		catch (RuntimeException e) {
			assertTrue(what + ": " + e.getMessage(), String.valueOf(e.getMessage()).startsWith("Could not save " + target.getName() + ": the image is a virtual stack"));
		}
		assertArrayEquals(what, before, Files.readAllBytes(source.toPath()));
		assertEquals(what + ": files beside it", beside.length, source.getParentFile().list().length);
	}

	/** Saving over a file of the folder is refused and leaves it as it was, by ImageJ's writer and the plugin's, however the file is named. */
	@Test
	public void noFileOfTheFolderIsSavedOver() throws Exception {
		for (boolean big : new boolean[] { false, true })
			for (int planes : new int[] { 1, 3 }) {
				File dir = folder("own " + big + planes, 5, planes, big), elsewhere = tmp.newFolder();
				for (long minBytes : new long[] { ImageJTiffWriter.MIN_BYTES, 0 }) {
					ImageJTiffWriter.minBytes = minBytes;
					ImagePlus imp = virtual(dir);
					// A slice deleted: its file is still read, along with those beside it
					for (int i = 0; i < planes; i++) imp.getStack().deleteSlice(3 * planes + 1);
					assertEquals(4 * planes, imp.getStackSize());
					for (int i = 0; i < 5; i++) {
						File f = new File(dir, "f0" + i + ".tif");
						String what = f + ", BigTIFF " + big + ", from " + minBytes + " bytes";
						assertRefused(what, imp, f, f);
						assertRefused(what + ", by its parent", imp, new File(new File(new File(dir, ".."), dir.getName()), f.getName()), f);
						File capitals = new File(new File(dir.getParentFile(), dir.getName().toUpperCase(Locale.ROOT)), f.getName().toUpperCase(Locale.ROOT));
						if (capitals.exists()) assertRefused(what + ", in capitals", imp, capitals, f);
						String small = ParallelReadNative.shortPathName(f.getPath());
						if (small != null) assertRefused(what + ", by its short name", imp, new File(small), f);
						for (boolean hard : new boolean[] { false, true }) {
							File link = new File(elsewhere, "link.tif");
							try {
								Path p = hard ? Files.createLink(link.toPath(), f.toPath()) : Files.createSymbolicLink(link.toPath(), f.toPath());
								assertRefused(what + ", through a link, hard " + hard, imp, p.toFile(), f);
								assertTrue(link.delete());
							}
							catch (IOException | UnsupportedOperationException e) {
								// (Windows lets few users make one)
							}
						}
					}
					// Any other file is written
					File other = new File(elsewhere, "other.tif");
					Files.write(other.toPath(), new byte[9]);
					PWT.write(imp, other.getPath());
					ImagePlus saved = new PRT(other.getPath(), false).getImp();
					assertEquals(imp.getStackSize(), saved.getStackSize());
					for (int i = 1; i <= saved.getStackSize(); i++) assertPixels("saved, " + i, imp.getStack().getPixels(i), saved.getStack().getPixels(i));
				}
			}
	}

	// --- Reading ---

	/** Notes the planes of each read. */
	private static ParallelVirtualStack noting(File dir, List<Integer> reads) {
		String[] names = dir.list();
		Arrays.sort(names);
		FolderPlanes planes = FolderPlanes.of(dir.getPath(), names, names, null, null, 16, false);
		assertNotNull(planes);
		ParallelVirtualStack stack = new ParallelVirtualStack(planes) {
			@Override
			protected Object[] readBox(int c0, int c1, int z0, int z1, int t0, int t1, boolean showProgress) {
				reads.add((c1 - c0) * (z1 - z0) * (t1 - t0));
				return super.readBox(c0, c1, z0, z1, t0, t1, showProgress);
			}
		};
		stack.setReadAhead(false);
		return stack;
	}

	/** Few files are read after a jump, more at once while the planes follow each other. */
	@Test
	public void blocksGrowWithTheTravel() throws Exception {
		File dir = folder("travel", 96, 1, true);
		List<Integer> reads = new ArrayList<Integer>();
		ParallelVirtualStack stack = noting(dir, reads);
		for (int i = 1; i <= 64; i++) stack.getPixels(i);
		assertEquals(Arrays.asList(4, 4, 8, 16, 16, 16), reads);
		reads.clear();
		stack.getPixels(90);
		assertEquals("after a jump", Arrays.asList(4), reads);
		// The user's limit holds
		reads.clear();
		stack = noting(dir, reads);
		stack.setMaxBlockPlanes(2);
		for (int i = 1; i <= 40; i++) stack.getPixels(i);
		assertEquals(20, reads.size());
	}

	/** The heap runs short while a block is read: smaller blocks from then on, and the same planes. */
	@Test
	public void aBlockThatDoesNotFitIsReadInSmallerOnes() throws Exception {
		File dir = folder("full", 24, 1, true);
		ImageStack memory = open(dir, "").getStack();
		List<Integer> reads = new ArrayList<Integer>();
		ParallelVirtualStack stack = noting(dir, reads);
		for (int i = 1; i <= 24; i++) {
			if (i == 9) HeapFit.failAtForTests = 0;
			assertPixels("plane " + i, memory.getPixels(i), stack.getPixels(i));
		}
		assertEquals("it did not run short", -1, HeapFit.failAtForTests);
		assertEquals(Arrays.asList(4, 4, 8, 4, 4, 4, 4), reads);
	}

	/** Reads side by side leave the calling thread its cores. */
	@Test
	public void theCallersThreadsAreLeftAsTheyWere() throws Exception {
		File dir = folder("threads", 95, 1, true);   // (enough for each thread to do some)
		int before = ParallelReadNative.threadLimit();
		try {
			ParallelReadNative.limitThreads(3);
			ImageStack stack = stackOf(dir);
			for (int i = 1; i <= 12; i++) stack.getPixels(i);
			assertEquals(3, ParallelReadNative.threadLimit());
		}
		finally {
			ParallelReadNative.limitThreads(before);
		}
	}

	/** Between reads no file is held: each can be renamed and deleted (Windows refuses that of an open one), and a plane of it then says so. */
	@Test
	public void theFilesAreFreeBetweenReads() throws Exception {
		for (int planes : new int[] { 1, 3 }) {
			File dir = folder("free" + planes, 90, planes, planes == 3);
			ImagePlus imp = virtual(dir);
			ParallelVirtualStack stack = (ParallelVirtualStack) imp.getStack();
			stack.setReadAhead(false);
			for (int i = 1; i <= imp.getStackSize(); i++) stack.getPixels(i);
			for (int i = 0; i < 90; i++) {
				File f = new File(dir, String.format("f%02d.tif", i)), g = new File(dir, "g" + i);
				assertTrue("renamed", f.renameTo(g));
				if (i == 2) assertTrue("deleted", g.delete());
				else assertTrue("renamed back", g.renameTo(f));
			}
			// (planes 1 on are long out of the blocks held)
			try {
				stack.getPixels(2 * planes + 1);
				fail("a plane of a deleted file");
			}
			catch (RuntimeException e) {
				assertEquals("f02.tif cannot be read any more: since it was opened it was moved, renamed or deleted, or its disk cannot be reached", e.getMessage());
			}
			assertNotNull(stack.getPixels(5 * planes + 1));
		}
	}

	/** A file replaced by one of another size is not shown, and the message names it. */
	@Test
	public void aFileThatChangedSaysSo() throws Exception {
		File dir = folder("changed", 40, 2, false);
		ImageStack stack = stackOf(dir);
		imageJ(new File(dir, "f33.tif"), new ImagePlus("other", new ShortProcessor(W + 9, H + 4)));
		assertNotNull(stack.getPixels(1));
		try {
			stack.getPixels(67);
			fail("a plane of a file of another size");
		}
		catch (RuntimeException e) {
			assertTrue(e.getMessage(), e.getMessage().startsWith("f33.tif has changed since it was opened"));
		}
	}

	@Test
	public void nothingToShowIsNoFolderOfPlanes() throws Exception {
		File dir = folder("none", 3, 1, true);
		String[] names = { "f00.tif", "f01.tif", "f02.tif" };
		assertNotNull(FolderPlanes.of(dir.getPath(), names, names, null, null, 16, false));
		assertNull("no files", FolderPlanes.of(dir.getPath(), new String[0], names, null, null, 16, false));
		assertNull("shown as another type", FolderPlanes.of(dir.getPath(), names, names, null, null, 32, false));
		assertNull("no TIFF", FolderPlanes.of(dir.getPath(), new String[] { "f00.tif", "f01.png" }, names, null, null, 16, false));
		assertNull("not there", FolderPlanes.of(dir.getPath(), new String[] { "f00.tif", "f07.tif" }, names, null, null, 16, false));
	}
}
