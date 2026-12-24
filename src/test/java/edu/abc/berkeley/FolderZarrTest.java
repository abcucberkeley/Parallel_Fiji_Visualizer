package edu.abc.berkeley;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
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
import java.util.Random;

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
import ij.Prefs;
import ij.plugin.ParallelFolderOpener;

/**
 * A folder of Zarrs (and of TIFFs among them) as a virtual stack, with the
 * dialog's box ticked or because it does not fit in the heap: the planes,
 * order, labels and calibration it has in memory, for every form of Zarr that
 * opens into memory; planes of one chunk are read together; and none of its
 * Zarrs is saved over.
 */
public class FolderZarrTest {

	private static final int W = 14, H = 9;
	private static final String ORDER = "pfv.zarrAxisOrder";

	@Rule
	public TemporaryFolder tmp = new TemporaryFolder();

	private final PrintStream out = System.out;
	private final ByteArrayOutputStream said = new ByteArrayOutputStream();
	private String order;

	@BeforeClass
	public static void nativesRequired() {
		Natives.required();
	}

	@Before
	public void listen() {
		System.setOut(new PrintStream(said, true));
		order = Prefs.get(ORDER, "Auto");
	}

	@After
	public void asOutsideTests() throws Exception {
		System.setOut(out);
		Prefs.set(ORDER, order);
		HeapFit.heapForTests = -1;
		HeapFit.failAtForTests = -1;
		// (files being read when a folder or list is given up are read to their end)
		assertTrue("heap still claimed", FailedStepTest.until(() -> HeapFit.claimed() == 0));
	}

	/** Makes one Zarr of a folder. */
	private interface Maker {
		void make(File dir) throws IOException;
	}

	/** Changes the values in a Zarr's (uncompressed) chunks, so that no two of a folder are alike, but for index bytes at each file's end. */
	private static void stamp(File dir, int with, int index) throws IOException {
		for (File f : dir.listFiles()) {
			if (f.isDirectory()) stamp(f, with, index);
			else if (!f.getName().startsWith(".z") && !f.getName().equals("zarr.json")) {
				byte[] b = Files.readAllBytes(f.toPath());
				for (int i = 0; i < b.length - index; i += 2) b[i] ^= with;
				Files.write(f.toPath(), b);
			}
		}
	}

	private File folder(String name, int zarrs, Maker maker) throws IOException {
		return folder(name, zarrs, 0, maker);
	}

	private File folder(String name, int zarrs, int index, Maker maker) throws IOException {
		File dir = tmp.newFolder(name);
		for (int i = 0; i < zarrs; i++) {
			File zarr = new File(dir, String.format("tile_x%03d.zarr", i));
			maker.make(zarr);
			stamp(zarr, 37 * (i + 1), index);
		}
		return dir;
	}

	/** The metadata file with a replaced by b. */
	private static void edit(File file, String a, String b) throws IOException {
		String s = new String(Files.readAllBytes(file.toPath()), "UTF-8");
		assertTrue(s, s.contains(a));
		ZarrFixture.write(file, s.replace(a, b));
	}

	private static ImagePlus open(File dir, String options) {
		return ParallelFolderOpener.open(dir.getPath(), options, null);
	}

	private static void assertPixels(String what, Object expected, Object pixels) {
		assertEquals(what, expected.getClass(), pixels.getClass());
		if (expected instanceof byte[]) assertArrayEquals(what, (byte[]) expected, (byte[]) pixels);
		else if (expected instanceof short[]) assertArrayEquals(what, (short[]) expected, (short[]) pixels);
		else assertArrayEquals(what, (float[]) expected, (float[]) pixels, 0f);
	}

	/** The folder as in memory, both with the box ticked and when the heap is too small; how many planes it has. */
	private int assertAsInMemory(String what, File dir) {
		return assertAsInMemory(what, dir, Integer.MAX_VALUE);
	}

	/** The same with a heap too small for that many planes: what the folder is guessed to hold, at least, from the file the system lists first. */
	private int assertAsInMemory(String what, File dir, int guess) {
		said.reset();
		ImagePlus memory = open(dir, "");
		String line = said.toString();
		assertNotNull(what, memory);
		assertFalse(what, memory.getStack().isVirtual());
		ImageStack a = memory.getStack();
		int n = a.getSize();
		for (int i = 1; i < n; i++)
			for (int k = i + 1; k <= n && n < 40; k++)
				assertFalse(what + ": the test's planes " + i + " and " + k + " are alike", Arrays.deepEquals(new Object[] { a.getPixels(i) }, new Object[] { a.getPixels(k) }));
		for (boolean box : new boolean[] { true, false }) {
			said.reset();
			ImagePlus imp;
			if (box) imp = open(dir, "virtual");
			else {
				HeapFit.heapForTests = HeapFit.needed(Math.min(n, guess), (long) a.getWidth() * a.getHeight() * memory.getBytesPerPixel()) - 1;
				imp = open(dir, "");
				HeapFit.heapForTests = -1;
				assertTrue(what, said.toString().contains(dir.getName() + ": opened as a virtual stack, which reads its planes as they are shown: "));
			}
			assertTrue(what, said.toString().contains(line));
			String w = what + (box ? ", box" : ", heap");
			assertEquals(w, ParallelVirtualStack.class, imp.getStack().getClass());
			assertArrayEquals(w, memory.getDimensions(), imp.getDimensions());
			assertEquals(w, memory.getOpenAsHyperStack(), imp.getOpenAsHyperStack());
			assertEquals(w, memory.getTitle(), imp.getTitle());
			assertEquals(w, memory.getType(), imp.getType());
			assertEquals(w, memory.getCalibration().toString(), imp.getCalibration().toString());
			assertArrayEquals(w, memory.getCalibration().getCTable(), imp.getCalibration().getCTable(), 0f);
			ImageStack b = imp.getStack();
			assertEquals(w, n, b.getSize());
			for (int i = 1; i <= n; i++) {
				assertPixels(w + ", plane " + i, a.getPixels(i), b.getPixels(i));
				if (!box) assertEquals(w + ", label " + i, a.getSliceLabel(i), b.getSliceLabel(i));
			}
			Random r = new Random(3);
			for (int k = 0; k < 2 * n; k++) {
				int i = 1 + r.nextInt(n);
				assertPixels(w + ", jump to " + i, a.getPixels(i), b.getPixels(i));
			}
		}
		return n;
	}

	@Test
	public void everyFormOpensAsInMemory() throws Exception {
		String[] czyx = { "c", "z", "y", "x" }, tczyx = { "t", "c", "z", "y", "x" };
		assertEquals(35, assertAsInMemory("v2, C, planes", folder("a", 5, f -> ZarrFixture.writeV2(f, new long[] { 7, H, W }, new long[] { 1, 5, 6 }, 'C', null))));
		assertEquals(36, assertAsInMemory("v2, F, MATLAB's", folder("b", 4, f -> ZarrFixture.writeV2(f, new long[] { H, W, 9 }, new long[] { 5, 6, 4 }, 'F', null))));
		assertEquals(5, assertAsInMemory("v2, one plane each", folder("c", 5, f -> ZarrFixture.writeV2(f, new long[] { H, W }, new long[] { 5, 6 }, 'C', null))));
		assertEquals(36, assertAsInMemory("v3, named, channels", folder("d", 3, f -> ZarrFixture.writeV3(f, new long[] { 2, 6, H, W }, new long[] { 1, 4, 5, 6 }, 'C', czyx))));
		assertEquals(48, assertAsInMemory("v3, three channels", folder("d3", 2, f -> ZarrFixture.writeV3(f, new long[] { 3, 8, H, W }, new long[] { 1, 1, 5, 6 }, 'C', czyx))));
		assertEquals(36, assertAsInMemory("v3, F, channels, time", folder("e", 3, f -> ZarrFixture.writeV3(f, new long[] { 3, 2, 2, H, W }, new long[] { 2, 2, 2, 5, 6 }, 'F', tczyx))));
		assertEquals(32, assertAsInMemory("v3, one chunk", folder("f", 4, f -> ZarrFixture.writeV3(f, new long[] { 8, H, W }, new long[] { 8, H, W }, 'C', new String[] { "z", "y", "x" }))));
		assertEquals(32, assertAsInMemory("v3, sharded", folder("s", 4, 8 * 16, f -> ZarrFixture.writeV3Sharded(f, new long[] { 8, H, W }, new long[] { 4, 10, 12 }, new long[] { 2, 5, 6 }, 'C', new String[] { "z", "y", "x" }))));
		assertEquals(36, assertAsInMemory("v3, unnamed", folder("g", 3, f -> ZarrFixture.writeV3(f, new long[] { 2, 6, H, W }, new long[] { 1, 6, 5, 6 }, 'C', null))));
		Prefs.set(ORDER, "xyz");
		File users = folder("h", 3, f -> ZarrFixture.writeV2(f, new long[] { W, H, 6 }, new long[] { 5, 6, 4 }, 'C', null));
		assertEquals(18, assertAsInMemory("the user's order", users));
		assertEquals(W, open(users, "virtual").getWidth());
	}

	@Test
	public void everyTypeOpensAsInMemory() throws Exception {
		for (String type : new String[] { "<i2", "<f2" }) {
			File dir = folder("type " + type.substring(1), 4, f -> {
				ZarrFixture.writeV2(f, new long[] { H, W, 5 }, new long[] { 5, 6, 3 }, 'F', null);
				edit(new File(f, ".zarray"), "<u2", type);
			});
			assertEquals(20, assertAsInMemory(type, dir));
		}
		for (String type : new String[] { "|u1", "|i1", "<i4", "<f4", "<i8", "<u8" }) {
			int bytes = type.charAt(2) - '0';
			// (as many bytes in rows of other values; the first byte of each value is what the files differ in)
			File dir = folder("type " + type.substring(1), 3, f -> {
				ZarrFixture.writeV2(f, new long[] { 5, 8, 16 }, new long[] { 1, 4, 16 }, 'C', null);
				int x = 32 / bytes;
				edit(new File(f, ".zarray"), "\"<u2\"", "\"" + type + "\"");
				edit(new File(f, ".zarray"), ZarrFixture.list(new long[] { 5, 8, 16 }), ZarrFixture.list(new long[] { 5, 8, x }));
				edit(new File(f, ".zarray"), ZarrFixture.list(new long[] { 1, 4, 16 }), ZarrFixture.list(new long[] { 1, 4, x }));
			});
			assertEquals(15, assertAsInMemory(type, dir));
		}
	}

	private static final String OME = "{\"multiscales\": [{\"version\": \"0.4\", \"axes\": ["
		+ "{\"name\": \"z\", \"type\": \"space\", \"unit\": \"micrometer\"}, {\"name\": \"y\", \"type\": \"space\", \"unit\": \"micrometer\"},"
		+ " {\"name\": \"x\", \"type\": \"space\", \"unit\": \"micrometer\"}], \"datasets\": [{\"path\": \"0\", \"coordinateTransformations\":"
		+ " [{\"type\": \"scale\", \"scale\": [0.5, 0.108, 0.108]}]}]}]}";

	private File groups(String name) throws IOException {
		return folder(name, 4, f -> {
			ZarrFixture.writeV2Group(f, OME);
			ZarrFixture.writeV2(new File(f, "0"), new long[] { 6, H, W }, new long[] { 4, 5, 6 }, 'C', null);
		});
	}

	@Test
	public void groupsOpenAsInMemory() throws Exception {
		File dir = groups("ome");
		assertEquals(24, assertAsInMemory("OME", dir));
		assertEquals(0.108, open(dir, "virtual").getCalibration().pixelWidth, 1e-9);
		assertEquals(0.5, open(dir, "virtual").getCalibration().pixelDepth, 1e-9);
	}

	@Test
	public void namesTellChannelsAndTimePoints() throws Exception {
		File dir = tmp.newFolder("cameras");
		for (int t = 0; t < 4; t++)
			for (int c = 0; c < 2; c++) {
				File f = new File(dir, String.format("scan_Cam%s_ch0_t%04d.zarr", c == 0 ? "A" : "B", t));
				ZarrFixture.writeV2(f, new long[] { H, W, 4 }, new long[] { 5, 6, 3 }, 'F', null);
				stamp(f, 11 * (2 * t + c + 1), 0);
			}
		assertEquals(32, assertAsInMemory("cameras", dir));
		assertArrayEquals(new int[] { W, H, 2, 4, 4 }, open(dir, "virtual").getDimensions());
	}

	/** TIFFs and Zarrs in one folder open into memory as one stack, and so do they as a virtual one. */
	@Test
	public void tiffsAndZarrsInOneFolder() throws Exception {
		File dir = folder("mixed", 4, f -> ZarrFixture.writeV2(f, new long[] { H, W, 5 }, new long[] { 5, 6, 3 }, 'F', null));
		for (int i = 0; i < 4; i++) {
			short[][] planes = new short[1 + i][];
			for (int z = 0; z <= i; z++) planes[z] = TiffFixture.plane(W, H, z, 50 + i);
			new ParallelWriteNative().parallelWriteTiff(new File(dir, String.format("tile_x%03d.tif", 2 * i)).getPath(), planes, W, H, 1 + i, 16);
		}
		// (of 8 files the one listed first may be the TIFF of one plane)
		assertEquals(30, assertAsInMemory("mixed", dir, 8));
	}

	/** Zarrs of another size are left out of a folder too large for memory, as in memory; a folder with a broken one opens as before. */
	@Test
	public void foldersThatCannotBeShownSoOpenAsBefore() throws Exception {
		File dir = folder("odd", 5, f -> ZarrFixture.writeV2(f, new long[] { H, W, 4 }, new long[] { 5, 6, 3 }, 'F', null));
		File odd = new File(dir, "tile_x007.zarr");
		ZarrFixture.writeV2(odd, new long[] { H + 1, W, 4 }, new long[] { 5, 6, 3 }, 'F', null);
		assertEquals(20, open(dir, "").getStackSize());
		HeapFit.heapForTests = 100;
		ImagePlus imp = open(dir, "");
		HeapFit.heapForTests = -1;
		assertTrue(imp.getStack().isVirtual());
		assertEquals(20, imp.getStackSize());
		assertTrue(said.toString(), said.toString().contains("tile_x007.zarr: wrong size"));
		File broken = folder("broken", 3, f -> ZarrFixture.writeV2(f, new long[] { H, W, 4 }, new long[] { 5, 6, 3 }, 'F', null));
		edit(new File(broken, "tile_x001.zarr/.zarray"), "<u2", "<c8");
		HeapFit.heapForTests = 100;
		try {
			open(broken, "");
			fail("a Zarr of complex numbers");
		}
		catch (RuntimeException e) {
			assertTrue(e.getMessage(), e.getMessage().contains("tile_x001.zarr holds complex numbers"));
		}
	}

	// --- Chunks ---

	/** The runs of planes read: { first, end } each. */
	private static ParallelVirtualStack noting(File dir, List<String> reads) {
		String[] names = dir.list();
		Arrays.sort(names);
		ParallelVirtualStack stack = new ParallelVirtualStack(FolderPlanes.of(dir.getPath(), names, names, null, null, 16, false)) {
			@Override
			protected Object[] readBox(int c0, int c1, int z0, int z1, int t0, int t1, boolean showProgress) {
				reads.add(z0 + "-" + z1);
				return super.readBox(c0, c1, z0, z1, t0, t1, showProgress);
			}
		};
		stack.setReadAhead(false);
		return stack;
	}

	@Test
	public void planesOfAChunkAreReadTogether() throws Exception {
		List<String> reads = new ArrayList<String>();
		// Chunks of 20 planes, the last of each Zarr of 5
		File dir = folder("deep", 3, f -> ZarrFixture.writeV2(f, new long[] { H, W, 45 }, new long[] { 5, 6, 20 }, 'F', null));
		ParallelVirtualStack stack = noting(dir, reads);
		for (int i = 1; i <= 135; i++) stack.getPixels(i);
		assertEquals(Arrays.asList("0-4", "4-8", "0-20", "20-40", "40-45", "45-65", "65-85", "85-90", "90-110", "110-130", "130-135"), reads);
		reads.clear();
		stack.getPixels(30);
		assertEquals("after a jump", Arrays.asList("28-32"), reads);
		// Chunks of 3 planes: as many whole ones as a block holds, none of two Zarrs
		reads.clear();
		stack = noting(folder("small", 3, f -> ZarrFixture.writeV2(f, new long[] { H, W, 25 }, new long[] { 5, 6, 3 }, 'F', null)), reads);
		for (int i = 1; i <= 75; i++) stack.getPixels(i);
		assertEquals(Arrays.asList("0-3", "3-6", "6-9", "6-12", "12-18", "12-24", "24-25", "25-37", "37-49", "49-50", "50-62", "62-74", "74-75"), reads);
		// Zarrs of 2 planes: whole ones
		reads.clear();
		stack = noting(folder("flat", 20, f -> ZarrFixture.writeV2(f, new long[] { 2, H, W }, new long[] { 1, 5, 6 }, 'C', null)), reads);
		for (int i = 1; i <= 40; i++) stack.getPixels(i);
		assertEquals(Arrays.asList("0-4", "4-8", "8-16", "16-32", "32-40"), reads);
	}

	/** As many planes as lie in the same chunks, in the order in which they are shown. */
	@Test
	public void planesOfAChunk() throws Exception {
		String[] czyx = { "c", "z", "y", "x" }, tczyx = { "t", "c", "z", "y", "x" };
		long[][] cases = {
			// c, z, t; their chunks; planes that share chunks
			{ 1, 9, 1, 1, 4, 1, 4 }, { 1, 9, 1, 1, 1, 1, 1 }, { 3, 9, 1, 1, 4, 1, 12 }, { 3, 9, 1, 1, 1, 1, 1 }, { 3, 9, 1, 3, 1, 1, 3 },
			{ 1, 9, 4, 1, 3, 2, 3 }, { 1, 2, 4, 1, 2, 3, 6 }, { 2, 2, 4, 1, 2, 9, 16 }, { 1, 9, 4, 1, 20, 1, 9 },
		};
		int n = 0;
		for (long[] k : cases) {
			File f = new File(tmp.getRoot(), "chunks" + n++ + ".zarr");
			if (k[2] == 1) ZarrFixture.writeV3(f, new long[] { k[0], k[1], H, W }, new long[] { k[3], k[4], 5, 6 }, 'C', czyx);
			else ZarrFixture.writeV3(f, new long[] { k[2], k[0], k[1], H, W }, new long[] { k[5], k[3], k[4], 5, 6 }, 'C', tczyx);
			assertEquals(Arrays.toString(k), k[6], ZarrImage.open(f).planesPerChunk());
		}
	}

	private static void assertNoLonger(int most, List<String> reads) {
		assertFalse(reads.isEmpty());
		for (String read : reads) assertTrue(reads.toString(), Integer.parseInt(read.split("-")[1]) - Integer.parseInt(read.split("-")[0]) <= most);
	}

	/** Whole chunks are read of Zarrs of as many planes each, and no more planes than the stack is told to read at once. */
	@Test
	public void wholeChunksAreNotAlwaysRead() throws Exception {
		List<String> reads = new ArrayList<String>();
		File dir = folder("uneven", 3, f -> ZarrFixture.writeV2(f, new long[] { H, W, f.getName().contains("x001") ? 44 : 45 }, new long[] { 5, 6, 20 }, 'F', null));
		ParallelVirtualStack stack = noting(dir, reads);
		for (int i = 1; i <= 134; i++) stack.getPixels(i);
		assertNoLonger(16, reads);
		reads.clear();
		stack = noting(folder("even", 3, f -> ZarrFixture.writeV2(f, new long[] { H, W, 45 }, new long[] { 5, 6, 20 }, 'F', null)), reads);
		stack.setMaxBlockPlanes(4);
		for (int i = 1; i <= 135; i++) stack.getPixels(i);
		assertNoLonger(4, reads);
	}

	/** A chunk's planes that take more than an eighth of the heap, or that the heap runs short of, are read in parts. */
	@Test
	public void aChunkTooLargeIsReadInParts() throws Exception {
		File dir = folder("large", 2, f -> ZarrFixture.writeV2(f, new long[] { H, W, 45 }, new long[] { 5, 6, 40 }, 'F', null));
		ImageStack memory = open(dir, "").getStack();
		List<String> reads = new ArrayList<String>();
		String[] names = dir.list();
		Arrays.sort(names);
		long[] heap = { 8 * HeapFit.needed(1, 2 * W * H) * 35 };
		ParallelVirtualStack stack = new ParallelVirtualStack(FolderPlanes.of(dir.getPath(), names, names, null, null, 16, false)) {
			@Override
			protected long maxHeapBytes() {
				return heap[0];
			}

			@Override
			protected Object[] readBox(int c0, int c1, int z0, int z1, int t0, int t1, boolean showProgress) {
				reads.add(z0 + "-" + z1);
				return super.readBox(c0, c1, z0, z1, t0, t1, showProgress);
			}
		};
		stack.setReadAhead(false);
		for (int i = 1; i <= 45; i++) assertPixels("plane " + i, memory.getPixels(i), stack.getPixels(i));
		assertEquals(Arrays.asList("0-4", "4-8", "0-32", "32-40", "40-45"), reads);
		reads.clear();
		stack = noting(dir, reads);
		for (int i = 1; i <= 90; i++) {
			if (i == 9) HeapFit.failAtForTests = 0;
			assertPixels("plane " + i, memory.getPixels(i), stack.getPixels(i));
		}
		assertEquals("it did not run short", -1, HeapFit.failAtForTests);
		assertEquals(Arrays.asList("0-4", "4-8", "0-40", "0-32", "32-40", "40-45", "45-77", "77-85", "85-90"), reads);
	}

	// --- Saving ---

	private static byte[] contents(File dir) throws IOException {
		ByteArrayOutputStream all = new ByteArrayOutputStream();
		File[] files = dir.listFiles();
		Arrays.sort(files);
		for (File f : files) {
			all.write(f.getName().getBytes("UTF-8"));
			all.write(f.isDirectory() ? contents(f) : Files.readAllBytes(f.toPath()));
		}
		return all.toByteArray();
	}

	private static void assertRefused(ImagePlus imp, File target, File dir) throws IOException {
		byte[] before = contents(dir);
		try {
			PWZ.write(imp, target);
			fail(target + ": saved over what the stack is read from");
		}
		catch (RuntimeException e) {
			assertTrue(target + ": " + e.getMessage(), String.valueOf(e.getMessage()).startsWith("Could not save " + target.getName() + ": the image is a virtual stack"));
		}
		assertArrayEquals(target.getPath(), before, contents(dir));
	}

	@Test
	public void noZarrOfTheFolderIsSavedOver() throws Exception {
		File dir = groups("own"), elsewhere = tmp.newFolder("elsewhere");
		ImagePlus imp = open(dir, "virtual");
		for (int i = 0; i < 6; i++) imp.getStack().deleteSlice(7);
		for (int i = 0; i < 4; i++) {
			File zarr = new File(dir, "tile_x00" + i + ".zarr");
			for (File target : new File[] { zarr, new File(zarr, "0"), new File(zarr, "0/0"), new File(zarr, "new.zarr"), new File(zarr, "0/7/1"),
				new File(new File(new File(dir, ".."), dir.getName()), zarr.getName()) }) assertRefused(imp, target, dir);
			File link = new File(elsewhere, "link" + i);
			try {
				Files.createSymbolicLink(link.toPath(), zarr.toPath());
				assertRefused(imp, link, dir);
				assertRefused(imp, new File(link, "0"), dir);
				assertRefused(imp, new File(link, "new.zarr"), dir);
			}
			catch (IOException | UnsupportedOperationException e) {
				// (Windows lets few users make one)
			}
		}
		assertRefused(imp, dir, dir);
		assertRefused(imp, tmp.getRoot(), dir);
		// A Zarr that is linked into the folder is one of its own too, where it lies
		File real = tmp.newFolder("real"), linked = tmp.newFolder("linked");
		ZarrFixture.writeV2(new File(real, "a.zarr"), new long[] { H, W, 6 }, new long[] { 5, 6, 4 }, 'F', null);
		try {
			Files.createSymbolicLink(new File(linked, "a.zarr").toPath(), new File(real, "a.zarr").toPath());
			ImagePlus one = open(linked, "virtual");
			assertRefused(one, new File(real, "a.zarr"), real);
			assertRefused(one, real, real);
			// So is an array that is linked into its group
			File group = tmp.newFolder("group"), arrays = tmp.newFolder("arrays");
			ZarrFixture.writeV2Group(new File(group, "g.zarr"), OME);
			ZarrFixture.writeV2(new File(arrays, "a"), new long[] { 6, H, W }, new long[] { 4, 5, 6 }, 'C', null);
			Files.createSymbolicLink(new File(group, "g.zarr/0").toPath(), new File(arrays, "a").toPath());
			ImagePlus two = open(group, "virtual");
			assertEquals(ParallelVirtualStack.class, two.getStack().getClass());
			assertRefused(two, new File(arrays, "a"), arrays);
		}
		catch (IOException | UnsupportedOperationException e) {
			// (as above)
		}
		// Beside them it is saved, whole
		File beside = new File(dir, "saved.zarr");
		PWZ.write(imp, beside);
		ImagePlus saved = new PRZ(beside.getPath(), false).getImp();
		assertEquals(18, saved.getStackSize());
		for (int i = 1; i <= 18; i++) assertPixels("saved, " + i, imp.getStack().getPixels(i), saved.getStack().getPixels(i));
	}

	/** A Zarr moved away says so, by name. */
	@Test
	public void aZarrThatIsGoneSaysSo() throws Exception {
		File dir = folder("gone", 3, f -> ZarrFixture.writeV2(f, new long[] { H, W, 40 }, new long[] { 5, 6, 4 }, 'F', null));
		ImageStack stack = open(dir, "virtual").getStack();
		assertTrue(new File(dir, "tile_x002.zarr").renameTo(new File(dir, "other")));
		try {
			stack.getPixels(100);
			fail("a plane of a Zarr that is gone");
		}
		catch (RuntimeException e) {
			assertTrue(e.getMessage(), e.getMessage().startsWith("tile_x002.zarr cannot be read any more"));
		}
		assertNotNull(stack.getPixels(1));
	}

	/** A folder whose first Zarr cannot be described fails, and ImageJ's errors go to dialogs again. */
	@Test
	public void errorsGoToDialogsAgain() throws Exception {
		File dir = folder("unreadable", 2, f -> ZarrFixture.writeV2(f, new long[] { H, W, 3 }, new long[] { 5, 6, 2 }, 'F', null));
		for (File zarr : dir.listFiles()) ZarrFixture.write(new File(zarr, ".zarray"), "{");
		for (String options : new String[] { "", "virtual" }) {
			try {
				open(dir, options);
				fail();
			}
			catch (RuntimeException e) {
				assertFalse(options + ": ImageJ's errors still go to the Log, after " + e, IJ.redirectingErrorMessages());
			}
			finally {
				IJ.redirectErrorMessages(false);
			}
		}
	}
}
