package edu.abc.berkeley;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.PrintStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.After;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import ij.IJ;
import ij.ImagePlus;
import ij.ImageStack;
import ij.ParallelVirtualStack;
import ij.VirtualStack;
import ij.io.FileSaver;
import ij.plugin.Duplicator;
import ij.plugin.ParallelFolderOpener;
import ij.plugin.ZProjector;
import ij.process.ByteProcessor;
import ij.process.ColorProcessor;
import ij.process.FloatProcessor;
import ij.process.ImageProcessor;
import ij.process.ShortProcessor;

/**
 * A folder shown as a virtual stack does not wait for the descriptions of its
 * TIFFs. One that is not like the first is shown as ImageJ's own virtual
 * stack shows it.
 */
public class FolderOfUnlikeFilesTest {
	private static final int W = 60, H = 40, FILES = 40;
	/** Those described before the stack is there: the first the system lists, which tells the size, and the first block's. */
	private static final int FIRST = 5;

	@Rule
	public final TemporaryFolder tmp = new TemporaryFolder();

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
	public void asOutsideTests() {
		System.setOut(out);
		HeapFit.heapForTests = -1;
	}

	private static File file(File dir, int i) {
		return new File(dir, String.format("f%02d.tif", i));
	}

	private static short[] pixels(int n, int value) {
		short[] p = new short[n];
		Arrays.fill(p, (short) value);
		return p;
	}

	private static void save(ImagePlus imp, File f) {
		FileSaver saver = new FileSaver(imp);
		assertTrue(imp.getStackSize() > 1 ? saver.saveAsTiffStack(f.getPath()) : saver.saveAsTiff(f.getPath()));
	}

	private static ImagePlus stack(int value, int planes) {
		ImageStack s = new ImageStack(W, H);
		for (int z = 0; z < planes; z++) s.addSlice(null, pixels(W * H, value + z));
		return new ImagePlus("", s);
	}

	/** Files of one plane, file i's of the value 100 + i. */
	private File folder(String name) throws IOException {
		File dir = tmp.newFolder(name);
		for (int i = 0; i < FILES; i++) save(stack(100 + i, 1), file(dir, i));
		return dir;
	}

	/** Opens it with the box ticked; at most that many files are described before it is there. */
	private static ImagePlus image(File dir, int described) {
		int before = TiffImage.described.get();
		ImagePlus imp = ParallelFolderOpener.open(dir.getPath(), "virtual", null);
		int n = TiffImage.described.get() - before;
		assertNotNull("the folder did not open", imp);
		assertEquals(FILES, imp.getStackSize());
		// (of a type the system happens to list first, which is not that of the first by name, ImageJ makes the stack)
		if (imp.getStack().getClass() == VirtualStack.class) return imp;
		assertEquals(ParallelVirtualStack.class, imp.getStack().getClass());
		// (looked at only then, as it describes files itself)
		if (n > described) assertTrue(n + " files described before the stack is there", n <= described + damagedFirst(dir));
		((ParallelVirtualStack) imp.getStack()).setReadAhead(false);
		return imp;
	}

	/** How many damaged files the system lists before the first other: the opener looks at each of them too, until one tells the size. The order is the file system's own. */
	private static int damagedFirst(File dir) {
		int n = 0;
		for (String name : FolderListing.of(dir.getPath()).withoutSubfolders()) {
			try {
				TiffImage.describe(new File(dir, name).getPath());
				return n;
			}
			catch (RuntimeException e) {
				n++;
			}
		}
		return n;
	}

	private static ImageStack open(File dir, int described) {
		return image(dir, described).getStack();
	}

	private static void assertPlanes(ImageStack stack, int but) {
		for (int i = 0; i < FILES; i++)
			if (i != but) assertEquals("file " + i, 100 + i, ((short[]) stack.getPixels(i + 1))[W * H - 1]);
	}

	/** File bad's plane is an error that names it and says this, each time; the others are shown. */
	private static void assertRefused(ImageStack stack, int bad, String says) {
		assertPlanes(stack, bad);
		for (int k = 0; k < 2; k++) {
			try {
				stack.getPixels(bad + 1);
			}
			catch (RuntimeException e) {
				String m = String.valueOf(e.getMessage());
				assertTrue(m, m.contains(file(null, bad).getName()) && m.contains(says));
				continue;
			}
			fail("the plane of another image was shown");
		}
	}

	@Test
	public void filesAreNotDescribedFirst() throws Exception {
		File dir = folder("alike");
		int before = TiffImage.described.get();
		assertPlanes(open(dir, FIRST), -1);
		int all = TiffImage.described.get() - before;
		assertTrue(all + " descriptions of " + FILES + " files", all <= FILES + 1);
	}

	@Test
	public void compressedFilesAreNotDescribedFirst() throws Exception {
		File dir = tmp.newFolder("compressed");
		for (int i = 0; i < FILES; i++) TiffFixture.writeZstd(file(dir, i), W, H, 1, H / 2);
		ImageStack stack = open(dir, FIRST);
		for (int n = 1; n <= FILES; n++) assertSame("plane " + n, new PRT(file(dir, n - 1).getPath(), false).getImp().getProcessor().getPixels(), stack.getPixels(n));
	}

	/** ImageJ's stack shows every slice where the first file has several, so their numbers must be known. */
	@Test
	public void filesOfSeveralSlicesAreDescribedFirst() throws Exception {
		File dir = tmp.newFolder("several");
		for (int i = 0; i < 9; i++) save(stack(100 + i, 2), file(dir, i));
		save(stack(109, 1), file(dir, 9));
		int before = TiffImage.described.get();
		assertEquals(19, ParallelFolderOpener.open(dir.getPath(), "virtual", null).getStackSize());
		assertTrue(TiffImage.described.get() - before >= 10);
	}

	/** One that does not fit in memory leaves out files of another size, so every file is described first. */
	@Test
	public void aFolderTooLargeForMemoryIsDescribedFirst() throws Exception {
		File dir = folder("large");
		save(image(16, H, W), file(dir, 20));
		HeapFit.heapForTests = HeapFit.needed(FILES - 1, 2 * W * H) - 1;
		ImagePlus imp = ParallelFolderOpener.open(dir.getPath(), "", null);
		assertEquals(ParallelVirtualStack.class, imp.getStack().getClass());
		assertEquals(FILES - 1, imp.getStackSize());
		assertTrue(lines("f20.tif"), lines("f20.tif").contains("wrong size"));
	}

	// --- One that is another image than the first ---

	private static ImagePlus image(int bits, int w, int h) {
		int n = w * h;
		ImageProcessor ip = bits == 8 ? new ByteProcessor(w, h) : bits == 16 ? new ShortProcessor(w, h) : bits == 24 ? new ColorProcessor(w, h) : new FloatProcessor(w, h);
		for (int i = 0; i < n; i++)
			if (bits == 32) ip.setf(i, i * 1.5f);
			else ip.set(i, bits == 8 ? i % 251 : bits == 16 ? 3 * i : i * 0x010305);
		ip.resetMinAndMax();
		return new ImagePlus("", ip);
	}

	/** Every plane and the labels of the others are those of ImageJ's stack: by pixels, in a projection, a copy and a save. */
	private void assertAsImageJ(String what, ImagePlus first, ImagePlus other, int... at) throws Exception {
		File dir = tmp.newFolder(what);
		for (int i = 0; i < FILES; i++) save(first, file(dir, i));
		for (int i : at) save(other, file(dir, i));
		assertAsImageJ(what, dir, first, other, at);
	}

	/** (One that cannot be described may be the first the system lists: then it is tried, and the next tells the size.) */
	private void assertAsImageJ(String what, File dir, ImagePlus first, ImagePlus other, int... at) throws Exception {
		VirtualStack is = new VirtualStack(first.getWidth(), first.getHeight(), null, dir.getPath());
		for (int i = 0; i < FILES; i++) is.addSlice(file(dir, i).getName());
		ImagePlus imp = image(dir, other == null ? FIRST + 1 : FIRST);
		ImageStack stack = imp.getStack();
		is.setBitDepth(stack.getBitDepth());
		assertEquals(first.getWidth(), stack.getWidth());
		assertEquals(first.getHeight(), stack.getHeight());
		if (stack instanceof ParallelVirtualStack) assertEquals(first.getBitDepth(), stack.getBitDepth());
		for (int n = FILES; n > 0; n--) assertSame(what + ", plane " + n, is.getPixels(n), stack.getPixels(n));
		for (int i : at) {
			assertEquals(is.getSliceLabel(i + 1), stack.getSliceLabel(i + 1));
			assertEquals(other != null && other.getProperty("Info") != null, stack.getSliceLabel(i + 1).contains("Camera: turned"));
			assertSame(what + ", as shown", is.getPixels(i + 1), stack.getProcessor(i + 1).getPixels());
		}
		assertFalse(IJ.redirectingErrorMessages());
		assertEquals("", lines("f25.tif"));
		ImagePlus copy = new Duplicator().run(imp);
		File saved = tmp.newFile(what + ".tif");
		PWT.write(imp, saved.getPath());
		ImageStack read = new PRT(saved.getPath(), false).getImp().getStack();
		for (int n = 1; n <= FILES; n++) {
			assertSame(what + ", copied", is.getPixels(n), copy.getStack().getPixels(n));
			assertSame(what + ", saved", withoutAlpha(is.getPixels(n)), withoutAlpha(read.getPixels(n)));
		}
		if (stack.getBitDepth() == 24) return;
		assertSame(what + ", projected", ZProjector.run(new ImagePlus("", is), "max").getProcessor().getPixels(), ZProjector.run(imp, "max").getProcessor().getPixels());
	}

	/** Color as a TIFF holds it. */
	private static Object withoutAlpha(Object pixels) {
		return pixels instanceof int[] ? Arrays.stream((int[]) pixels).map(p -> p & 0xFFFFFF).toArray() : pixels;
	}

	private static void assertSame(String what, Object expected, Object pixels) {
		assertTrue(what, Arrays.deepEquals(new Object[] { expected }, new Object[] { pixels }));
	}

	@Test
	public void anotherShapeIsShownAsByImageJ() throws Exception {
		ImagePlus portrait = image(16, H, W);
		portrait.setProperty("Info", "Camera: turned");
		assertAsImageJ("portrait among landscape", image(16, W, H), portrait, 1, 25, 26);
		assertAsImageJ("landscape among portrait", image(16, H, W), image(16, W, H), 1, 25, 39);
	}

	@Test
	public void anotherTypeIsShownAsByImageJ() throws Exception {
		assertAsImageJ("8 among 16 bits", image(16, W, H), image(8, W, H), 2, 25);
		assertAsImageJ("16 among 8 bits", image(8, W, H), image(16, W, H), 2, 25);
		assertAsImageJ("float among 16 bits", image(16, W, H), image(32, W, H), 2, 25);
		assertAsImageJ("color among 16 bits", image(16, W, H), image(24, W, H), 2, 25);
		assertAsImageJ("16 bits among color", image(24, W, H), image(16, W, H), 2, 25);
	}

	/** One long enough to hold several is described first, and every slice of it is shown; of a compressed one the length does not tell. */
	@Test
	public void severalSlicesAmongFilesOfOne() throws Exception {
		File dir = folder("slices");
		save(stack(125, 3), file(dir, 25));
		int before = TiffImage.described.get();
		ImagePlus imp = ParallelFolderOpener.open(dir.getPath(), "virtual", null);
		assertTrue(TiffImage.described.get() - before <= FIRST + 1);
		assertEquals(FILES + 2, imp.getStackSize());
		for (int n = 1; n <= FILES + 2; n++) assertEquals(99 + n, ((short[]) imp.getStack().getPixels(n))[0] + (n > 28 ? 2 : 0));
		dir = tmp.newFolder("compressed slices");
		for (int i = 0; i < FILES; i++) {
			short[][] planes = i == 25 ? new short[][] { pixels(W * H, 125), pixels(W * H, 7) } : new short[][] { pixels(W * H, 100 + i) };
			new ParallelWriteNative().parallelWriteTiff(file(dir, i).getPath(), planes, W, H, planes.length, 16);
		}
		ImageStack stack = open(dir, FIRST);
		assertEquals("", lines("f25.tif"));
		assertPlanes(stack, -1);
		assertTrue(lines("f25.tif"), lines("f25.tif").contains("only the first of its 2 planes is shown"));
	}

	@Test
	public void anotherSizeIsShownAsByImageJ() throws Exception {
		assertAsImageJ("larger among smaller", image(16, W, H), image(16, W + 9, H + 5), 3, 25, 26);
		assertAsImageJ("smaller among larger", image(16, W, H), image(8, W - 9, H + 5), 3, 25, 26);
		for (int[] types : new int[][] { { 16 }, { 8, 16, 32, 24 } }) {
			File dir = tmp.newFolder("all unlike " + types.length);
			int[] at = new int[FILES - 1];
			save(image(16, W, H), file(dir, 0));
			for (int i = 1; i < FILES; i++) save(image(types[i % types.length], W + i % 5 - 2, H + i % 3), file(dir, at[i - 1] = i));
			assertAsImageJ("all " + types.length, dir, image(16, W, H), null, at);
		}
	}

	/** What cpp-tiff does not open but ImageJ does: here an image of another format, in a file named as a TIFF. */
	@Test
	public void whatOnlyImageJOpensIsShown() throws Exception {
		File dir = folder("png");
		File f = file(dir, 25), png = tmp.newFile("a.png");
		assertTrue(new FileSaver(image(8, W, H)).saveAsPng(png.getPath()));
		Files.copy(png.toPath(), f.toPath(), StandardCopyOption.REPLACE_EXISTING);
		assertAsImageJ("a png", dir, image(16, W, H), null, 25);
	}

	/** Files that ImageJ's stack does not open: a BigTIFF like the first is shown, and one that is not is refused by name, not shown as that stack's white plane. */
	@Test
	public void bigTiffsAmongOthers() throws Exception {
		File dir = folder("big");
		TiffFixture.Layout like = new TiffFixture.Layout(16, 1, 1).size(W, H, 1).bigTiff(true, 16), other = new TiffFixture.Layout(16, 1, 1).size(H, W, 1).bigTiff(true, 16);
		TiffFixture.write(file(dir, 12), like);
		TiffFixture.write(file(dir, 25), other);
		ImageStack stack = open(dir, FIRST);
		assertSame("alike", TiffFixture.plane(like, 0), stack.getPixels(13));
		try {
			stack.getPixels(26);
			fail("the BigTIFF of another size was shown");
		}
		catch (RuntimeException e) {
			assertTrue(e.getMessage(), e.getMessage().contains("f25.tif cannot be shown: it has another size or type"));
		}
		assertEquals("ImageJ's opener was asked", "", lines("Opener"));
	}

	/**
	 * ImageJ opens a file only on the thread that asks for its plane, as in its
	 * own stack: it may end a macro or show a dialog there, and would stand
	 * still if its event thread waited for that dialog's thread.
	 */
	@Test
	public void imageJOpensOnlyWhatIsAskedFor() throws Exception {
		File dir = folder("asked");
		TiffFixture.write(file(dir, 20), new TiffFixture.Layout(16, 1, 1).size(H, W, 1).bigTiff(true, 16));
		Files.write(file(dir, 21).toPath(), "no image at all".getBytes("US-ASCII"));
		save(image(8, H, W), file(dir, 22));
		String[] names = dir.list();
		Arrays.sort(names);
		FolderListing listing = FolderListing.of(dir.getPath());
		listing.withoutSubfolders();
		FolderPlanes planes = FolderPlanes.of(dir.getPath(), names, names, null, null, 16, false, listing);
		for (int k = 19; k < 24; k++) assertEquals("ahead, " + k, k > 19 && k < 23, planes.read(0, 1, k, k + 1, 0, 1, false)[0] == null);
		for (boolean show : new boolean[] { false, true }) {
			Object[] block = planes.read(0, 1, 16, 32, 0, 1, show);
			for (int k = 16; k < 32; k++) assertEquals("a block, " + k, k > 19 && k < 23, block[k - 16] == null);
		}
		assertEquals("", said.toString());
		assertNotNull(planes.read(0, 1, 22, 23, 0, 1, true)[0]);
		for (int k : new int[] { 20, 21 }) {
			try {
				planes.read(0, 1, k, k + 1, 0, 1, true);
				fail("what ImageJ cannot open was read");
			}
			catch (RuntimeException e) {
				assertTrue(e.getMessage(), e.getMessage().contains("f" + k + ".tif"));
			}
		}
		// (nor does its opener get what it cannot open, with a dialog of its own)
		assertEquals("", lines("Opener"));
		assertTrue(file(dir, 22).delete());
		try {
			planes.read(0, 1, 22, 23, 0, 1, true);
			fail("what is gone was read");
		}
		catch (RuntimeException e) {
			assertTrue(e.getMessage(), e.getMessage().contains("f22.tif cannot be read any more"));
		}
	}

	/** Beside Zarrs, which ImageJ's stack does not show, files of another size are left out, so every file is described first. */
	@Test
	public void besideZarrsEveryFileIsDescribedFirst() throws Exception {
		File dir = folder("zarrs");
		save(image(16, H, W), file(dir, 25));
		ZarrFixture.writeV2(new File(dir, "g.zarr"), new long[] { H, W, 1 }, new long[] { H, W, 1 }, 'F', null);
		ImagePlus imp = ParallelFolderOpener.open(dir.getPath(), "virtual", null);
		assertEquals(ParallelVirtualStack.class, imp.getStack().getClass());
		assertEquals(FILES, imp.getStackSize());
		assertTrue(lines("f25.tif"), lines("f25.tif").contains("wrong size"));
	}

	/** The stack says so of each read: those on the thread that reads ahead are not asked for. */
	@Test
	public void theStackAsksOnlyOnTheAskingThread() throws Exception {
		File dir = folder("ahead");
		for (int i = 5; i < FILES; i += 3) save(image(8, H, W), file(dir, i));
		String[] names = dir.list();
		Arrays.sort(names);
		FolderListing listing = FolderListing.of(dir.getPath());
		listing.withoutSubfolders();
		Thread asking = Thread.currentThread();
		List<Boolean> wrong = Collections.synchronizedList(new ArrayList<Boolean>());
		AtomicInteger ahead = new AtomicInteger();
		ParallelVirtualStack stack = new ParallelVirtualStack(FolderPlanes.of(dir.getPath(), names, names, null, null, 16, false, listing)) {
			@Override
			protected Object[] readBox(int c0, int c1, int z0, int z1, int t0, int t1, boolean showProgress) {
				if (showProgress != (Thread.currentThread() == asking)) wrong.add(showProgress);
				if (!showProgress) ahead.incrementAndGet();
				return super.readBox(c0, c1, z0, z1, t0, t1, showProgress);
			}
		};
		VirtualStack is = new VirtualStack(W, H, null, dir.getPath());
		is.setBitDepth(16);
		for (String name : names) is.addSlice(name);
		for (int n = 1; n <= FILES; n++) assertSame("plane " + n, is.getPixels(n), stack.getPixels(n));
		assertTrue("nothing was read ahead", ahead.get() > 0);
		assertEquals(Collections.<Boolean>emptyList(), wrong);
	}

	/** A TIFF of one tile of w x h pixels (multiples of 16) of the value v, which ImageJ does not open. */
	private static void tiled(File f, int w, int h, int v) throws IOException {
		int[][] tags = { { 256, w }, { 257, h }, { 258, 16 }, { 259, 1 }, { 262, 1 }, { 277, 1 }, { 322, w }, { 323, h }, { 324, 8 + 2 + 11 * 12 + 4 }, { 325, 2 * w * h }, { 339, 1 } };
		ByteBuffer b = ByteBuffer.allocate(tags[8][1] + 2 * w * h).order(ByteOrder.LITTLE_ENDIAN);
		b.put((byte) 'I').put((byte) 'I').putShort((short) 42).putInt(8).putShort((short) tags.length);
		for (int[] t : tags) b.putShort((short) t[0]).putShort((short) 4).putInt(1).putInt(t[1]);
		b.putInt(0);
		while (b.hasRemaining()) b.putShort((short) v);
		Files.write(f.toPath(), b.array());
	}

	/** The plugin reads a tiled TIFF like the first; one of another size is refused by name, and ImageJ's opener not asked. */
	@Test
	public void tiledFilesAmongOthers() throws Exception {
		File dir = tmp.newFolder("tiles");
		for (int i = 0; i < FILES; i++) save(new ImagePlus("", new ShortProcessor(64, 32, pixels(64 * 32, 100 + i), null)), file(dir, i));
		tiled(file(dir, 12), 64, 32, 112);
		tiled(file(dir, 25), 32, 64, 125);
		ImageStack stack = open(dir, FIRST);
		for (int i = 0; i < FILES; i++) if (i != 25) assertEquals("file " + i, 100 + i, ((short[]) stack.getPixels(i + 1))[64 * 32 - 1]);
		try {
			stack.getPixels(26);
			fail("the tiled file of another size was shown");
		}
		catch (RuntimeException e) {
			assertTrue(e.getMessage(), e.getMessage().contains("f25.tif cannot be shown: it has another size or type"));
		}
		assertEquals("ImageJ's opener was asked", "", lines("Opener"));
	}

	/** Names that tell channels and time points make the hyperstack that ImageJ's stack is shown as. */
	@Test
	public void aHyperstackStaysOne() throws Exception {
		File dir = tmp.newFolder("hyper");
		for (int t = 0; t < 20; t++)
			for (int c = 0; c < 2; c++) save(t == 11 ? image(16, H, W) : stack(100 * c + t, 1), new File(dir, String.format("a_ch%d_t%03d.tif", c, t)));
		ImagePlus imp = image(dir, 2 * FIRST);
		assertEquals(2, imp.getNChannels());
		assertEquals(20, imp.getNFrames());
		VirtualStack is = new VirtualStack(W, H, null, dir.getPath());
		is.setBitDepth(16);
		for (int n = 1; n <= FILES; n++) is.addSlice(((ParallelVirtualStack) imp.getStack()).getFileName(n));
		for (int n = 1; n <= FILES; n++) assertSame("plane " + n, is.getPixels(n), imp.getStack().getPixels(n));
	}

	/** What is no TIFF of that length is told of when it is shown, and so is one that has gone. */
	@Test
	public void damagedAndGoneFilesAreNamed() throws Exception {
		File dir = folder("damaged");
		Files.write(file(dir, 5).toPath(), new byte[2 * W * H]);
		ImageStack stack = open(dir, FIRST);
		assertRefused(stack, 5, "");
		// (the one that is listed first, where that is not the first by name, by which the stack is made)
		dir = folder("damaged first");
		int first = Integer.parseInt(FolderListing.of(dir.getPath()).withoutSubfolders()[0].substring(1, 3));
		if (first > 0) {
			Files.write(file(dir, first).toPath(), new byte[2 * W * H]);
			assertEquals(1, damagedFirst(dir));
			assertRefused(open(dir, FIRST), first, "");
		}
		File gone = folder("gone");
		stack = open(gone, FIRST);
		assertTrue(file(gone, 7).delete());
		assertRefused(stack, 7, "cannot be read any more");
	}

	/** A file saved over between the folder's opening and its first read is shown as it is now if it is alike, else refused. */
	@Test
	public void aFileChangedBeforeItsFirstReadIsShownAsItIs() throws Exception {
		File dir = folder("changed"), other = tmp.newFolder("other");
		ImageStack stack = open(dir, FIRST);
		save(stack(500, 1), file(other, 13));
		save(image(16, H, W), file(other, 15));
		for (int i : new int[] { 13, 15 }) Files.move(file(other, i).toPath(), file(dir, i).toPath(), StandardCopyOption.REPLACE_EXISTING);
		assertEquals(500, ((short[]) stack.getPixels(14))[0]);
		try {
			stack.getPixels(16);
			fail("the plane of another image was shown");
		}
		catch (RuntimeException e) {
			assertTrue(e.getMessage(), e.getMessage().contains("f15.tif has changed since the folder was opened"));
		}
	}

	/** A file that claims more slices than it holds has its line in the Log once it is read, and the first at once. */
	@Test
	public void aShortStackHasItsLine() throws Exception {
		File dir = folder("short"), f = file(dir, 25);
		// (three slices claimed, and the file ends within the second)
		assertTrue(new FileSaver(stack(125, 3)).saveAsTiffStack(f.getPath()));
		try (RandomAccessFile r = new RandomAccessFile(f, "rw")) {
			r.setLength(r.length() - 3 * W * H);
		}
		ImageStack stack = open(dir, FIRST);
		assertEquals("", lines("f25.tif"));
		assertPlanes(stack, -1);
		assertPlanes(stack, -1);
		assertEquals(1, lines("f25.tif").split("f25.tif", -1).length - 1);
		Files.copy(f.toPath(), file(dir, 0).toPath(), StandardCopyOption.REPLACE_EXISTING);
		open(dir, FIRST);
		assertNotEquals("", lines("f00.tif"));
	}

	/** A plane cut short is no plane, in a folder of images that are alike. */
	@Test
	public void aPlaneCutShortIsRefused() throws Exception {
		File dir = folder("cut");
		try (RandomAccessFile r = new RandomAccessFile(file(dir, 25), "rw")) {
			r.setLength(W * H);
		}
		assertRefused(open(dir, FIRST), 25, "is the file damaged?");
		// (after the folder was opened: before it is read, and also so short that it cannot be described)
		for (long left : new long[] { W * H, 3 }) {
			dir = folder("cut later to " + left);
			ImageStack stack = open(dir, FIRST);
			try (RandomAccessFile r = new RandomAccessFile(file(dir, 25), "rw")) {
				r.setLength(left);
			}
			assertRefused(stack, 25, "f25.tif has changed since ");
		}
	}

	private String lines(String name) {
		StringBuilder of = new StringBuilder();
		for (String line : said.toString().split("\n")) if (line.contains(name)) of.append(line);
		return of.toString();
	}
}
