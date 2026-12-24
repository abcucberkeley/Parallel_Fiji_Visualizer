package edu.abc.berkeley;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.awt.Color;
import java.awt.image.ColorModel;
import java.awt.image.IndexColorModel;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import javax.imageio.ImageIO;

import org.junit.After;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import ij.CompositeImage;
import ij.IJ;
import ij.ImagePlus;
import ij.ImageStack;
import ij.ParallelVirtualStack;
import ij.VirtualStack;
import ij.io.FileSaver;
import ij.measure.Calibration;
import ij.plugin.ParallelFolderOpener;
import ij.plugin.StackWriter;
import ij.plugin.filter.AVI_Writer;
import ij.process.ByteProcessor;
import ij.process.ColorProcessor;
import ij.process.FloatProcessor;
import ij.process.ImageProcessor;
import ij.process.LUT;
import ij.process.ShortProcessor;
import ij.process.StackConverter;

/**
 * The display range of a folder's planes, by which ImageJ makes movies, JPEGs
 * and conversions of its slices: with the box for virtual stacks ticked each
 * file's own, as in ImageJ's virtual stack; of a folder that is virtual for
 * want of memory the image's, as in a stack in memory.
 */
public class FolderRangeTest {
	private static final int W = 60, H = 40, FILES = 24;

	@Rule
	public final TemporaryFolder tmp = new TemporaryFolder();

	@BeforeClass
	public static void nativesRequired() {
		Natives.required();
	}

	@After
	public void asOutsideTests() {
		HeapFit.heapForTests = -1;
		SmallTiff.opensForTests = null;
	}

	/** The range that file i states, or null. */
	private interface Range {
		double[] of(int i);
	}

	private static final Range NONE = i -> null;

	private static Range same(int bits) {
		return bits == 8 ? i -> new double[] { 25, 125 } : i -> new double[] { 500, 2500 };
	}

	/** Some files with one, each another, and some without. */
	private static Range own(int bits) {
		int by = bits == 8 ? 1 : 20;
		return i -> i % 5 == 3 ? null : new double[] { by * (10 + 3 * i), by * (100 + 5 * i) };
	}

	/** A plane whose values and their span are plane i's own. */
	private static ImageProcessor plane(int bits, int w, int h, int i) {
		int n = w * h;
		ImageProcessor ip = bits == 8 ? new ByteProcessor(w, h) : bits == 16 ? new ShortProcessor(w, h) : bits == 24 ? new ColorProcessor(w, h) : new FloatProcessor(w, h);
		for (int k = 0; k < n; k++) {
			int v = bits == 8 ? 3 * i + k % 150 : 100 * i + 7 * (k % 311);
			if (bits == 24) ip.set(k, v * 0x010203);
			else ip.setf(k, v);
		}
		if (bits == 16 || bits == 32) ip.resetMinAndMax();
		return ip;
	}

	private static void save(ImageProcessor ip, double[] range, Calibration cal, File f) {
		if (range != null) ip.setMinAndMax(range[0], range[1]);
		ImagePlus imp = new ImagePlus("", ip);
		if (cal != null) imp.setCalibration(cal);
		assertTrue(new FileSaver(imp).saveAsTiff(f.getPath()));
	}

	private static File file(File dir, int i) {
		return new File(dir, String.format("f%02d.tif", i));
	}

	private File folder(String name, int bits, int w, int h, Range range, ColorModel cm, Calibration cal) throws IOException {
		File dir = tmp.newFolder(name);
		for (int i = 0; i < FILES; i++) {
			ImageProcessor ip = plane(bits, w, h, i);
			if (cm != null) ip.setColorModel(cm);
			save(ip, range.of(i), cal, file(dir, i));
		}
		return dir;
	}

	private static ImagePlus ticked(File dir) {
		ImagePlus imp = ParallelFolderOpener.open(dir.getPath(), "virtual", null);
		assertNotNull("the folder did not open", imp);
		assertEquals(ParallelVirtualStack.class, imp.getStack().getClass());
		return imp;
	}

	/** The folder as 1.7.0 showed it: ImageJ's virtual stack in an image like imp. */
	private static ImagePlus imageJs(File dir, ImagePlus imp) {
		VirtualStack stack = new VirtualStack(imp.getWidth(), imp.getHeight(), imp.getProcessor().getColorModel(), dir.getPath() + File.separator);
		stack.setBitDepth(imp.getBitDepth());
		String[] names = dir.list();
		Arrays.sort(names);
		for (String s : names) stack.addSlice(s);
		ImagePlus is = new ImagePlus(imp.getTitle(), stack);
		is.setDisplayRange(imp.getDisplayRangeMin(), imp.getDisplayRangeMax());
		is.setCalibration(imp.getCalibration());
		is.setDimensions(imp.getNChannels(), imp.getNSlices(), imp.getNFrames());
		is.setOpenAsHyperStack(imp.getOpenAsHyperStack());
		return is;
	}

	private static byte[] drawn(ImageProcessor ip) throws IOException {
		ByteArrayOutputStream b = new ByteArrayOutputStream();
		ImageIO.write(ip.convertToRGB().getBufferedImage(), "png", b);
		return b.toByteArray();
	}

	private static void assertPixels(String what, ImagePlus expected, ImagePlus imp) {
		assertEquals(what, expected.getStackSize(), imp.getStackSize());
		for (int n = 1; n <= imp.getStackSize(); n++) {
			Object a = expected.getStack().getPixels(n), b = imp.getStack().getPixels(n);
			assertEquals(what, a.getClass(), b.getClass());
			if (a instanceof byte[]) assertArrayEquals(what + ", plane " + n, (byte[]) a, (byte[]) b);
			else if (a instanceof short[]) assertArrayEquals(what + ", plane " + n, (short[]) a, (short[]) b);
			else assertArrayEquals(what + ", plane " + n, (int[]) a, (int[]) b);
		}
	}

	private byte[] avi(ImagePlus imp) throws IOException {
		File f = tmp.newFile();
		new AVI_Writer().writeImage(imp, f.getPath(), AVI_Writer.NO_COMPRESSION, 90);
		return Files.readAllBytes(f.toPath());
	}

	private static void assertRanges(String what, ImageStack expected, ImageStack stack) throws IOException {
		int size = stack.getSize();
		assertEquals(what, expected.getSize(), size);
		// (in order, with planes read ahead; the same again; and here and there)
		Random random = new Random(7);
		for (int k = 0; k < 4 * size; k++) {
			int n = k < 2 * size ? k % size + 1 : random.nextInt(size) + 1;
			ImageProcessor a = expected.getProcessor(n), b = stack.getProcessor(n);
			String at = what + ", plane " + n + ", asked for as number " + k;
			assertEquals(at, a.getMin(), b.getMin(), 0);
			assertEquals(at, a.getMax(), b.getMax(), 0);
			assertEquals(at, expected.getSliceLabel(n), stack.getSliceLabel(n));
			if (k >= size && k < 2 * size) assertArrayEquals(at + ": drawn", drawn(a), drawn(b));
		}
	}

	/** The files of an image sequence saved from the image: their pixels, ranges and Info. */
	private void assertSaved(String what, ImagePlus expected, ImagePlus imp) throws IOException {
		for (String format : new String[] { "tiff", "jpeg" }) {
			File a = tmp.newFolder(), b = tmp.newFolder();
			StackWriter.save(expected, a.getPath() + File.separator, "format=" + format + " name=x");
			StackWriter.save(imp, b.getPath() + File.separator, "format=" + format + " name=x");
			String[] names = a.list();
			assertEquals(what, imp.getStackSize(), names.length);
			for (String name : names) assertArrayEquals(what + ": saved " + name, Files.readAllBytes(new File(a, name).toPath()), Files.readAllBytes(new File(b, name).toPath()));
		}
	}

	/** Everything that ImageJ makes of the slices by their ranges; open gives a fresh image each time. */
	private void assertMade(String what, Supplier<ImagePlus> expected, Supplier<ImagePlus> open) throws IOException {
		assertArrayEquals(what + ": AVI", avi(expected.get()), avi(open.get()));
		assertSaved(what, expected.get(), open.get());
		ImagePlus c = new ImagePlus("", expected.get().getStack()), d = new ImagePlus("", open.get().getStack());
		assertEquals(what, c.getDisplayRangeMin(), d.getDisplayRangeMin(), 0);
		assertEquals(what, c.getDisplayRangeMax(), d.getDisplayRangeMax(), 0);
		ImagePlus a = expected.get(), b = open.get();
		boolean hyper = a.getNDimensions() > 3;
		if (!hyper && a.getBitDepth() != 24) {
			new StackConverter(a).convertToRGB();
			new StackConverter(b).convertToRGB();
			assertPixels(what + ": RGB", a, b);
		}
		if (a.getBitDepth() == 32) {
			new StackConverter(a = expected.get()).convertToGray16();
			new StackConverter(b = open.get()).convertToGray16();
			assertPixels(what + ": 16-bit", a, b);
		}
		if (a.getBitDepth() == 16 || a.getBitDepth() == 32 || !hyper && a.getBitDepth() == 24) {
			a = expected.get();
			b = open.get();
			if (a.getBitDepth() == 24) return;
			new StackConverter(a).convertToGray8();
			new StackConverter(b).convertToGray8();
			assertPixels(what + ": 8-bit", a, b);
		}
	}

	private void assertAsImageJ(String what, File dir) throws IOException {
		ImagePlus imp = ticked(dir);
		assertRanges(what, imageJs(dir, imp).getStack(), imp.getStack());
		assertMade(what, () -> imageJs(dir, ticked(dir)), () -> ticked(dir));
	}

	@Test
	public void eachFilesOwnRange() throws Exception {
		for (int bits : new int[] { 8, 16, 32 }) {
			assertAsImageJ("same " + bits, folder("same" + bits, bits, W, H, same(bits), null, null));
			assertAsImageJ("own " + bits, folder("own" + bits, bits, W, H, own(bits), null, null));
			assertAsImageJ("none " + bits, folder("none" + bits, bits, W, H, NONE, null, null));
		}
		assertAsImageJ("color", folder("color", 24, W, H, NONE, null, null));
	}

	/** Large enough for the plugin's processors, which draw with every core. */
	@Test
	public void eachFilesOwnRangeOfLargePlanes() throws Exception {
		for (int bits : new int[] { 8, 16, 32 }) assertAsImageJ("large " + bits, folder("large" + bits, bits, 400, 400, own(bits), null, null));
	}

	@Test
	public void eachFilesOwnRangeWithAColorTable() throws Exception {
		byte[] r = new byte[256], g = new byte[256], b = new byte[256];
		for (int i = 0; i < 256; i++) {
			r[i] = (byte) Math.min(255, 2 * i);
			g[i] = (byte) (255 - i);
			b[i] = (byte) (i / 2);
		}
		ColorModel table = new IndexColorModel(8, 256, r, g, b), inverted = ij.LookUpTable.createGrayscaleColorModel(true);
		for (int bits : new int[] { 8, 16, 32 }) {
			assertAsImageJ("table " + bits, folder("table" + bits, bits, W, H, own(bits), table, null));
			assertAsImageJ("inverted " + bits, folder("inverted" + bits, bits, W, H, own(bits), inverted, null));
		}
	}

	/** Files with a color table each. */
	@Test
	public void eachFilesOwnColorTable() throws Exception {
		LUT[] luts = { LUT.createLutFromColor(Color.green), LUT.createLutFromColor(Color.magenta), LUT.createLutFromColor(Color.white) };
		for (int bits : new int[] { 8, 16, 32 }) {
			File dir = tmp.newFolder("tables" + bits);
			for (int i = 0; i < FILES; i++) {
				ImageProcessor ip = plane(bits, W, H, i);
				ip.setColorModel(luts[i % 3]);
				save(ip, own(bits).of(i), null, file(dir, i));
			}
			ImageProcessor other = plane(bits, W + 9, H - 7, 10); // (shown as ImageJ fits it to the first)
			other.setColorModel(luts[1]);
			save(other, own(bits).of(10), null, file(dir, 10));
			assertAsImageJ("tables " + bits, dir);
		}
	}

	/** Colors the user picks are in what ImageJ makes of the slices, as long as the files all have the same (in 1.7.0 they were not). */
	@Test
	public void colorsPickedInTheWindow() throws Exception {
		LUT green = LUT.createLutFromColor(Color.green), red = LUT.createLutFromColor(Color.red);
		for (int bits : new int[] { 8, 16, 32 }) {
			ImagePlus imp = ticked(folder("picked" + bits, bits, W, H, same(bits), green, null));
			imp.setSlice(9);
			assertEquals("green before", 0, new Color(imp.getStack().getProcessor(9).convertToRGB().get(149)).getRed());
			imp.setLut(red);
			imp.setSlice(3);
			new StackConverter(imp).convertToRGB();
			for (int n = 1; n <= FILES; n++)
				for (int v : (int[]) imp.getStack().getPixels(n)) assertEquals("not red", 0, v & 0xffff);
			assertTrue((((int[]) imp.getStack().getPixels(1))[149] & 0xff0000) > 0);
		}
	}

	/** A description that Java cannot take apart gives no range, and the plane is there. */
	@Test
	public void aDamagedDescriptionStatesNone() throws Exception {
		File dir = folder("damaged", 16, W, H, same(16), null, null);
		byte[] b = Files.readAllBytes(file(dir, 20).toPath());
		int at = new String(b, StandardCharsets.ISO_8859_1).indexOf("min=500");
		System.arraycopy("m=\\uxyz".getBytes(StandardCharsets.ISO_8859_1), 0, b, at, 7);
		Files.write(file(dir, 20).toPath(), b);
		ImageProcessor ip = ticked(dir).getStack().getProcessor(21), own = plane(16, W, H, 20);
		assertArrayEquals((short[]) own.getPixels(), (short[]) ip.getPixels());
		assertEquals(own.getMax(), ip.getMax(), 0);
	}

	@Test
	public void eachFilesOwnRangeWithACalibration() throws Exception {
		Calibration cal = new Calibration();
		cal.setFunction(Calibration.STRAIGHT_LINE, new double[] { -300, 2.5 }, "counts");
		for (int bits : new int[] { 8, 16 }) assertAsImageJ("calibrated " + bits, folder("calibrated" + bits, bits, W, H, own(bits), null, cal));
	}

	/** Those of files that are shown as ImageJ fits them to the first: converted, cut and filled. */
	@Test
	public void rangesOfUnlikeFiles() throws Exception {
		for (int bits : new int[] { 8, 16, 32 }) {
			File dir = folder("unlike" + bits, bits, W, H, own(bits), null, null);
			int i = 6;
			for (int other : new int[] { 8, 16, 32 }) {
				save(plane(other, W, H, i), same(other).of(0), null, file(dir, i));
				save(plane(other, W, H, i + 1), null, null, file(dir, i + 1));
				save(plane(other, W + 9, H - 7, i + 2), same(other).of(0), null, file(dir, i + 2));
				i += 4;
			}
			// (the first the system lists tells the type)
			ImagePlus imp = ParallelFolderOpener.open(dir.getPath(), "virtual", null);
			if (imp.getStack().getClass() == VirtualStack.class) continue;
			assertAsImageJ("unlike " + bits, dir);
		}
	}

	private File names(int bits) throws IOException {
		File dir = tmp.newFolder();
		for (int t = 0, i = 0; t < 6; t++)
			for (int c = 0; c < 2; c++, i++) {
				ImageProcessor ip = plane(bits, W, H, i);
				ip.setColorModel(LUT.createLutFromColor(c == 0 ? Color.green : Color.magenta));
				save(ip, own(bits).of(i), null, new File(dir, "a_ch" + c + "_t" + String.format("%03d", t) + ".tif"));
			}
		return dir;
	}

	/** Channels and time points from the files' names. */
	@Test
	public void rangesOfAHyperstack() throws Exception {
		for (int bits : new int[] { 8, 16, 32 }) {
			File dir = names(bits);
			ImagePlus imp = ticked(dir);
			assertEquals(2, imp.getNChannels());
			String[] names = ((ParallelVirtualStack) imp.getStack()).fileNames();
			assertEquals(12, names.length);
			VirtualStack is = new VirtualStack(W, H, null, dir.getPath() + File.separator);
			is.setBitDepth(bits);
			for (int n = 1; n <= 12; n++) is.addSlice(imp.getStack().getSliceLabel(n).split("\n")[0]);
			assertRanges("hyperstack " + bits, is, imp.getStack());
			for (int mode : new int[] { IJ.COMPOSITE, IJ.COLOR }) {
				ImagePlus[] both = { new ImagePlus("", is), ticked(dir) };
				for (int k = 0; k < 2; k++) {
					both[k].setDimensions(2, 1, 6);
					both[k] = new CompositeImage(both[k], mode);
				}
				for (int t : new int[] { 1, 5, 2 })
					for (int c = 1; c <= 2; c++) {
						for (ImagePlus b : both) b.setPosition(c, 1, t);
						assertArrayEquals((int[]) both[0].flatten().getProcessor().getPixels(), (int[]) both[1].flatten().getProcessor().getPixels());
					}
				assertArrayEquals(avi(both[0]), avi(both[1]));
			}
		}
	}

	/** Several slices each: ImageJ's stack of these gives them no range. */
	@Test
	public void filesOfSeveralSlicesGiveNone() throws Exception {
		File dir = tmp.newFolder("several");
		for (int i = 0; i < 4; i++) {
			ImageStack s = new ImageStack(W, H);
			for (int z = 0; z < 3; z++) s.addSlice(plane(16, W, H, 3 * i + z));
			ImagePlus imp = new ImagePlus("", s);
			imp.setDisplayRange(500, 2500);
			assertTrue(new FileSaver(imp).saveAsTiffStack(file(dir, i).getPath()));
		}
		ImageStack stack = ticked(dir).getStack();
		for (int n = 1; n <= 12; n++) {
			ImageProcessor own = plane(16, W, H, n - 1), ip = stack.getProcessor(n);
			assertEquals(own.getMin(), ip.getMin(), 0);
			assertEquals(own.getMax(), ip.getMax(), 0);
		}
	}

	/** ImageJ's Info and labels, as its stack shows them once a file has been read. */
	@Test
	public void labelsHoldTheInfo() throws Exception {
		for (int bits : new int[] { 8, 16, 24, 32 }) {
			File dir = tmp.newFolder("info" + bits);
			for (int i = 0; i < FILES; i++) {
				ImagePlus imp = new ImagePlus("", plane(bits, W, H, i));
				if (i % 4 == 1) imp.setProperty("Info", "stage: " + i + "\nlens: b");
				if (i % 4 == 2) imp.setProp("Slice_Label", "position " + i);
				if (i % 8 == 3) imp.setProperty("Info", "Software: x");
				if (i % 8 == 7) imp.setProperty("Info", "Label: y" + i);
				assertTrue(new FileSaver(imp).saveAsTiff(file(dir, i).getPath()));
			}
			ImageStack stack = ticked(dir).getStack();
			assertEquals("before it is read", "f21.tif", stack.getSliceLabel(22));
			stack.getProcessor(22);
			assertEquals("f21.tif\nstage: 21\nlens: b", stack.getSliceLabel(22));
			assertAsImageJ("info " + bits, dir);
			assertEquals("in the place of a stack in memory", "f21.tif", inMemory(dir, false).getStack().getSliceLabel(22).split("\n")[0]);
		}
	}

	/** The window's range, not the files', at each step; and the range a user sets stays. */
	@Test
	public void theWindowKeepsItsRange() throws Exception {
		for (int bits : new int[] { 8, 16, 32 }) {
			File dir = folder("window" + bits, bits, W, H, own(bits), null, null);
			ImagePlus imp = ticked(dir), is = imageJs(dir, imp);
			double[] first = own(bits).of(0);
			for (int round = 0; round < 2; round++) {
				for (int n : new int[] { 1, 2, 5, 4, 20, 3 }) {
					imp.setSlice(n);
					is.setSlice(n);
					assertEquals(first[0], imp.getDisplayRangeMin(), 0);
					assertEquals(first[1], imp.getDisplayRangeMax(), 0);
					assertArrayEquals((int[]) is.flatten().getProcessor().getPixels(), (int[]) imp.flatten().getProcessor().getPixels());
				}
				first = new double[] { 40, 90 };
				imp.setDisplayRange(40, 90);
				is.setDisplayRange(40, 90);
				assertArrayEquals(avi(is), avi(imp));
			}
		}
	}

	/** ranged() wins, for the thread it works for. */
	@Test
	public void aRangeSetForSomeWorkWins() throws Exception {
		ParallelVirtualStack stack = (ParallelVirtualStack) ticked(folder("ranged", 16, W, H, own(16), null, null)).getStack();
		stack.ranged(7, 77, () -> assertEquals(77, stack.getProcessor(3).getMax(), 0));
		assertEquals(own(16).of(2)[1], stack.getProcessor(3).getMax(), 0);
	}

	/** Setting an 8-bit plane's range changes its colors, and no other's. */
	@Test
	public void theStacksColorsStay() throws Exception {
		for (int w : new int[] { W, 400 }) {
			ImagePlus imp = ticked(folder("colors" + w, 8, w, w, own(8), null, null));
			ImageStack stack = imp.getStack();
			ColorModel cm = stack.getColorModel();
			byte[] before = new byte[256], after = new byte[256];
			((IndexColorModel) cm).getReds(before);
			for (int n = 1; n <= FILES; n++) stack.getProcessor(n).setMinAndMax(100, 110);
			assertTrue(cm == stack.getColorModel());
			((IndexColorModel) cm).getReds(after);
			assertArrayEquals(before, after);
			for (int i = 0; i < 256; i++) assertEquals(i, after[i] & 0xff);
		}
	}

	/** Small files are opened once for each read, described and read by it, and none for its range alone. */
	@Test
	public void theRangeTakesNoOpenOfItsOwn() throws Exception {
		File dir = folder("opens", 16, W, H, own(16), null, null);
		ImagePlus imp = ticked(dir);
		((ParallelVirtualStack) imp.getStack()).setReadAhead(false);
		int before = ImageJDescription.Blocks.opened.get(), described = TiffImage.described.get();
		imp.getStack().getProcessor(FILES);
		int opens = ImageJDescription.Blocks.opened.get() - before;
		assertTrue(opens + " opens for a block of 4 files", opens >= 1 && opens <= 4);
		assertEquals("described by cpp-tiff too", described, TiffImage.described.get());
		imp.getStack().getProcessor(FILES);
		assertEquals("a plane in memory was read again", before + opens, ImageJDescription.Blocks.opened.get());
	}

	/** What cpp-tiff reads is opened once more to be described, at its first read only. */
	@Test
	public void theRangeOfOtherFilesTakesOneOpen() throws Exception {
		ParallelVirtualStack stack = (ParallelVirtualStack) ticked(folder("opens32", 32, W, H, own(32), null, null)).getStack();
		stack.setReadAhead(false);
		stack.setMaxBlockPlanes(1);
		int before = ImageJDescription.Blocks.opened.get(), reads = stack.getBlockReads();
		for (int n = 10; n <= 20; n++) stack.getProcessor(n);
		assertEquals(11, ImageJDescription.Blocks.opened.get() - before);
		for (int n = 10; n <= 20; n++) assertEquals(own(32).of(n - 1) == null ? 100 * (n - 1) + 7 * 310 : own(32).of(n - 1)[1], stack.getProcessor(n).getMax(), 0);
		assertTrue("not read again", stack.getBlockReads() - reads >= 20);
		assertEquals(11, ImageJDescription.Blocks.opened.get() - before);
	}

	/** Nothing of the ranges is read when the folder is opened, but of the first files shown. */
	@Test
	public void noRangeIsReadAtOpening() throws Exception {
		File dir = folder("opening", 32, W, H, own(32), null, null);
		AtomicInteger opens = new AtomicInteger();
		SmallTiff.opensForTests = f -> opens.incrementAndGet();
		ticked(dir);
		assertTrue(opens + " files opened", opens.get() <= 4);
	}

	/** A file saved over with another range shows the new one once it is read again. */
	@Test
	public void theRangeIsThatOfThePixelsRead() throws Exception {
		File dir = folder("saved", 16, W, H, same(16), null, null);
		ImagePlus imp = ticked(dir);
		ImageStack stack = imp.getStack();
		((ParallelVirtualStack) stack).setReadAhead(false);
		((ParallelVirtualStack) stack).setMaxBlockPlanes(1); // (few are kept)
		assertEquals(2500, stack.getProcessor(2).getMax(), 0);
		save(plane(16, W, H, 1), new double[] { 600, 3000 }, null, file(dir, 1));
		for (int n = 1; n <= FILES; n++) stack.getProcessor(n);
		assertEquals(3000, stack.getProcessor(2).getMax(), 0);
	}

	// --- A folder that does not fit in memory ---

	private static ImagePlus inMemory(File dir, boolean fits) {
		HeapFit.heapForTests = fits ? -1 : 1 << 12;
		try {
			ImagePlus imp = ParallelFolderOpener.open(dir.getPath(), "", null);
			assertEquals(!fits, imp.getStack() instanceof ParallelVirtualStack);
			return imp;
		}
		finally {
			HeapFit.heapForTests = -1;
		}
	}

	/** The window's range for every plane, as in memory: also of files that state none, after steps, and once the user has set another. */
	@Test
	public void aFolderTooLargeForMemoryHasTheImagesRange() throws Exception {
		for (int bits : new int[] { 8, 16, 32 })
			for (Range range : Arrays.asList(same(bits), own(bits), NONE)) {
				String what = "large " + bits + (range == NONE ? " none" : Arrays.toString(range.of(1)));
				File dir = folder("memory" + bits + "_" + tmp.getRoot().list().length, bits, W, H, range, null, null);
				ImagePlus imp = inMemory(dir, false), in = inMemory(dir, true);
				// (over all files in memory; the first file's where they are not read)
				in.setDisplayRange(imp.getDisplayRangeMin(), imp.getDisplayRangeMax());
				double[] ranges = { Double.NaN, 0, 40, 90, 60, 200 };
				for (int k = 0; k < ranges.length; k += 2) {
					if (k > 0) {
						imp.setDisplayRange(ranges[k], ranges[k + 1]);
						in.setDisplayRange(ranges[k], ranges[k + 1]);
					}
					assertRanges(what, in.getStack(), imp.getStack());
					assertArrayEquals(what + ": AVI", avi(in), avi(imp));
					for (int n : new int[] { 3, 17, 9 }) {
						imp.setSlice(n);
						in.setSlice(n);
						assertEquals(what, in.getDisplayRangeMax(), imp.getDisplayRangeMax(), 0);
						assertRanges(what + " at slice " + n, in.getStack(), imp.getStack());
					}
				}
				for (int to : new int[] { 24, 16, 8 }) {
					if (to == 16 && bits != 32 || to == 8 && bits == 8) continue;
					ImagePlus a = inMemory(dir, true), b = inMemory(dir, false);
					a.setDisplayRange(b.getDisplayRangeMin(), b.getDisplayRangeMax());
					for (ImagePlus i : new ImagePlus[] { a, b }) {
						StackConverter c = new StackConverter(i);
						if (to == 24) c.convertToRGB();
						else if (to == 16) c.convertToGray16();
						else c.convertToGray8();
					}
					assertPixels(what + " to " + to + " bits", a, b);
				}
			}
	}

	/** The same of channels from the files' names, each with a range of its own in the image. */
	@Test
	public void aCompositeTooLargeForMemoryHasItsRanges() throws Exception {
		for (int bits : new int[] { 8, 16, 32 }) {
			File dir = names(bits);
			ImagePlus imp = inMemory(dir, false), in = inMemory(dir, true);
			assertTrue(imp.isComposite() && in.isComposite());
			for (ImagePlus i : new ImagePlus[] { imp, in })
				for (int c = 1; c <= 2; c++) {
					i.setPosition(c, 1, 1);
					i.setDisplayRange(20 * c, 100 + 60 * c);
				}
			for (int c = 1; c <= 2; c++)
				for (int t : new int[] { 1, 4, 2 }) {
					String what = bits + " bits, channel " + c + ", time point " + t;
					imp.setPosition(c, 1, t);
					in.setPosition(c, 1, t);
					assertRanges(what, in.getStack(), imp.getStack());
					assertArrayEquals(what, (int[]) in.flatten().getProcessor().getPixels(), (int[]) imp.flatten().getProcessor().getPixels());
				}
			assertArrayEquals(bits + " bits: AVI", avi(in), avi(imp));
		}
	}
}
