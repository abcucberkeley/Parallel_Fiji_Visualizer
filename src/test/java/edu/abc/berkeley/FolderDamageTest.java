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
import java.io.RandomAccessFile;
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

import ij.ImagePlus;
import ij.ImageStack;
import ij.ParallelVirtualStack;
import ij.io.FileSaver;
import ij.plugin.Duplicator;
import ij.plugin.ParallelFolderOpener;
import ij.plugin.ZProjector;
import ij.process.ShortProcessor;

/**
 * A folder shown as a virtual stack one of whose files is damaged, missing or
 * replaced: every plane of the others is shown, whatever is read together with
 * it, and whoever asks for one of its own gets an error that names it, never
 * a plane of zeros.
 */
public class FolderDamageTest {
	private static final int W = 30, H = 20;
	private static final String GONE = " cannot be read any more: since it was opened it was moved, renamed or deleted, or its disk cannot be reached";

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
	public void asOutsideTests() throws Exception {
		System.setOut(out);
		HeapFit.heapForTests = -1;
		HeapFit.failAtForTests = -1;
		// (files being read when a folder or list is given up are read to their end)
		assertTrue("heap still claimed", FailedStepTest.until(() -> HeapFit.claimed() == 0));
	}

	private static short value(int file, int z) {
		return (short) (1000 + 10 * file + z);
	}

	private static ImagePlus image(int file, int planes) {
		ImageStack s = new ImageStack(W, H);
		for (int z = 0; z < planes; z++) {
			short[] p = new short[W * H];
			Arrays.fill(p, value(file, z));
			s.addSlice(null, p);
		}
		return new ImagePlus("f" + file, s);
	}

	private static File file(File dir, int i) {
		return new File(dir, String.format("f%02d.tif", i));
	}

	/** Files f00.tif, ... of ImageJ's, whose directory lies before their pixels: they can be described however short they are. */
	private File folder(String name, int files, int planes) throws IOException {
		File dir = tmp.newFolder(name);
		for (int i = 0; i < files; i++) {
			FileSaver saver = new FileSaver(image(i, planes));
			assertTrue(planes > 1 ? saver.saveAsTiffStack(file(dir, i).getPath()) : saver.saveAsTiff(file(dir, i).getPath()));
		}
		return dir;
	}

	/** The file without the last half of its last plane. */
	private static void cut(File f) throws IOException {
		try (RandomAccessFile r = new RandomAccessFile(f, "rw")) {
			r.setLength(r.length() - W * H);
		}
	}

	private static ImagePlus open(File dir, boolean box, int planes) {
		if (!box) HeapFit.heapForTests = HeapFit.needed(planes, 2 * W * H) - 1;
		try {
			ImagePlus imp = ParallelFolderOpener.open(dir.getPath(), box ? "virtual" : "", null);
			assertNotNull("the folder did not open", imp);
			assertEquals(ParallelVirtualStack.class, imp.getStack().getClass());
			assertEquals(planes, imp.getStackSize());
			return imp;
		}
		finally {
			HeapFit.heapForTests = -1;
		}
	}

	private static String error(ImageStack stack, int n) {
		try {
			Object p = stack.getPixels(n);
			fail("plane " + n + " was read as " + ((short[]) p)[0]);
		}
		catch (RuntimeException e) {
			return String.valueOf(e.getMessage());
		}
		return null;
	}

	/** Plane n is that of its file; one of file bad fails, with the file's name and what else is to be said. */
	private static void assertPlane(String what, ImageStack stack, int n, int planes, int bad, String says) {
		int f = (n - 1) / planes, z = (n - 1) % planes;
		if (f == bad) {
			String e = error(stack, n);
			assertTrue(what + ", plane " + n + ": " + e, e.contains(String.format("f%02d.tif", f)) && e.contains(says));
			return;
		}
		short[] p = (short[]) stack.getPixels(n);
		assertEquals(what + ", plane " + n, value(f, z), p[0]);
		assertEquals(what + ", plane " + n, value(f, z), p[W * H - 1]);
	}

	/** One after another, back, and in no order, with and without reading ahead. */
	private static void assertOthersShown(String what, ImagePlus imp, int planes, int bad, String says) {
		ParallelVirtualStack stack = (ParallelVirtualStack) imp.getStack();
		int n = stack.getSize();
		Random r = new Random(5);
		for (boolean ahead : new boolean[] { false, true }) {
			stack.setReadAhead(ahead);
			for (int i = 1; i <= n; i++) assertPlane(what, stack, i, planes, bad, says);
			for (int i = n; i >= 1; i--) assertPlane(what + ", back", stack, i, planes, bad, says);
			for (int k = 0; k < 2 * n; k++) assertPlane(what + ", jump", stack, 1 + r.nextInt(n), planes, bad, says);
		}
	}

	@Test
	public void aFileCutShort() throws Exception {
		for (boolean box : new boolean[] { true, false })
			for (int bad : new int[] { 1, 3, 20, 47 }) {
				File dir = folder("cut" + box + bad, 48, 1);
				cut(file(dir, bad));
				assertOthersShown("file " + bad + ", box " + box, open(dir, box, 48), 1, bad, "");
			}
	}

	@Test
	public void aFileDeletedOrReplaced() throws Exception {
		for (int planes : new int[] { 1, 3 }) {
			File dir = folder("gone" + planes, 40, planes);
			ImagePlus imp = open(dir, true, 40 * planes);
			assertTrue(file(dir, 30).delete());
			assertOthersShown("deleted", imp, planes, 30, GONE);
			// It comes back: so do its planes
			assertTrue(planes > 1 ? new FileSaver(image(30, planes)).saveAsTiffStack(file(dir, 30).getPath()) : new FileSaver(image(30, planes)).saveAsTiff(file(dir, 30).getPath()));
			for (int i = 30 * planes + 1; i <= 31 * planes; i++) assertPlane("back again", imp.getStack(), i, planes, -1, "");
		}
	}

	/** One plane of a file of several: the file's others are shown too. */
	@Test
	public void onePlaneOfAFile() throws Exception {
		File dir = tmp.newFolder("zstd");
		for (int i = 0; i < 12; i++) {
			File f = file(dir, i);
			TiffFixture.writeZstd(f, W, H, 6, 3);
		}
		ImageStack whole = open(dir, true, 72).getStack();
		Object[] expected = new Object[73];
		for (int i = 1; i <= 72; i++) expected[i] = whole.getPixels(i);
		File f = file(dir, 7);
		byte[] b = java.nio.file.Files.readAllBytes(f.toPath());
		int at = FailedStepTest.strip(b, (H + 2) / 3 * 4);
		for (int k = 0; k < 8; k++) b[at + k] = 7;
		java.nio.file.Files.write(f.toPath(), b);
		ImageStack stack = open(dir, true, 72).getStack();
		for (int i = 1; i <= 72; i++) {
			if (i == 47) assertTrue(error(stack, i).contains("f07.tif"));
			else assertArrayEquals("plane " + i, (short[]) expected[i], (short[]) stack.getPixels(i));
		}
	}

	/** The files read with a bad one are read once, and that one alone each time its plane is asked for. */
	@Test
	public void theOthersAreReadOnce() throws Exception {
		File dir = folder("reads", 32, 1);
		cut(file(dir, 10));
		List<String> reads = new ArrayList<String>();
		String[] names = dir.list();
		Arrays.sort(names);
		ParallelVirtualStack stack = new ParallelVirtualStack(FolderPlanes.of(dir.getPath(), names, names, null, null, 16, false)) {
			@Override
			protected Object[] readBox(int c0, int c1, int z0, int z1, int t0, int t1, boolean show) {
				reads.add(z0 + "-" + z1);
				return super.readBox(c0, c1, z0, z1, t0, t1, show);
			}
		};
		stack.setReadAhead(false);
		for (int i = 1; i <= 16; i++)
			if (i != 11) stack.getPixels(i);
		assertEquals(Arrays.asList("0-4", "4-8", "8-16"), reads);
		for (int k = 0; k < 3; k++) error(stack, 11);
		stack.getPixels(12);
		assertEquals(Arrays.asList("0-4", "4-8", "8-16", "10-11", "10-11", "10-11"), reads);
		// Mended, it is read once more
		assertTrue(new FileSaver(image(10, 1)).saveAsTiff(file(dir, 10).getPath()));
		for (int k = 0; k < 3; k++) assertPlane("mended", stack, 11, 1, -1, "");
		assertEquals(7, reads.size());
		// The first plane, which is asked for before any other
		File gone = folder("first reads", 32, 1);
		ParallelVirtualStack other = new ParallelVirtualStack(FolderPlanes.of(gone.getPath(), names, names, null, null, 16, false)) {
			@Override
			protected Object[] readBox(int c0, int c1, int z0, int z1, int t0, int t1, boolean show) {
				reads.add(z0 + "-" + z1);
				return super.readBox(c0, c1, z0, z1, t0, t1, show);
			}
		};
		other.setReadAhead(false);
		assertTrue(file(gone, 0).delete());
		assertPlane("after the first", other, 2, 1, -1, "");
		reads.clear();
		for (int k = 0; k < 3; k++) error(other, 1);
		assertEquals(Arrays.asList("0-1", "0-1", "0-1"), reads);
	}

	/** A plane that is asked for alone waits for the read ahead under way, as every other read does. */
	@Test
	public void noTwoReadsAtOnce() throws Exception {
		File dir = folder("together", 48, 1);
		cut(file(dir, 5));
		String[] names = dir.list();
		Arrays.sort(names);
		java.util.concurrent.atomic.AtomicInteger now = new java.util.concurrent.atomic.AtomicInteger(), most = new java.util.concurrent.atomic.AtomicInteger(), ahead = new java.util.concurrent.atomic.AtomicInteger();
		Thread asks = Thread.currentThread();
		ParallelVirtualStack stack = new ParallelVirtualStack(FolderPlanes.of(dir.getPath(), names, names, null, null, 16, false)) {
			@Override
			protected Object[] readBox(int c0, int c1, int z0, int z1, int t0, int t1, boolean show) {
				most.accumulateAndGet(now.incrementAndGet(), Math::max);
				try {
					if (Thread.currentThread() != asks) {
						ahead.incrementAndGet();
						Thread.sleep(100);
					}
					return super.readBox(c0, c1, z0, z1, t0, t1, show);
				}
				catch (InterruptedException e) {
					throw new IllegalStateException(e);
				}
				finally {
					now.decrementAndGet();
				}
			}
		};
		stack.setReadAhead(true);
		for (int i = 1; i <= 48; i++) {
			assertPlane("on", stack, i, 1, 5, "");
			if (i >= 6 && i <= 8) error(stack, 6);
		}
		assertTrue("nothing was read ahead", ahead.get() > 0);
		assertEquals(1, most.get());
	}

	/** Commands over the folder fail, and take no zeros for the plane. */
	@Test
	public void commandsFail() throws Exception {
		File dir = folder("commands", 24, 1);
		cut(file(dir, 9));
		ImagePlus imp = open(dir, true, 24);
		File saved = new File(tmp.getRoot(), "saved.tif");
		Runnable[] all = {
			() -> new Duplicator().run(imp),
			() -> {
				ZProjector z = new ZProjector(imp);
				z.setMethod(ZProjector.MIN_METHOD);
				z.doProjection();
			},
			() -> imp.setSlice(10),
			() -> new ij.process.StackStatistics(imp),
			() -> PWT.write(imp, saved.getPath()),
		};
		for (int k = 0; k < all.length; k++) {
			try {
				all[k].run();
				fail("command " + k);
			}
			catch (RuntimeException e) {
				assertTrue(k + ": " + e.getMessage(), String.valueOf(e.getMessage()).contains("f09.tif"));
			}
		}
		assertFalse(saved.exists());
		assertEquals(value(3, 0), new Duplicator().run(imp, 3, 6).getStack().getProcessor(2).get(0));
	}

	/** A folder whose first file cannot be read does not open, as before, with the file's name, and does not say that it did. */
	@Test
	public void theFirstFile() throws Exception {
		File dir = folder("first", 12, 1);
		cut(file(dir, 0));
		for (String how : new String[] { "virtual", "", "too large" }) {
			said.reset();
			if (how.equals("too large")) HeapFit.heapForTests = 100;
			try {
				ParallelFolderOpener.open(dir.getPath(), how.equals("virtual") ? how : "", null);
				fail(how);
			}
			catch (RuntimeException e) {
				assertTrue(how + ": " + e.getMessage(), e.getMessage().startsWith("f00.tif: "));
			}
			HeapFit.heapForTests = -1;
			assertFalse(said.toString(), said.toString().contains("first: opened"));
		}
	}

	/** A damaged chunk, and a Zarr that is gone. */
	@Test
	public void aZarrsChunk() throws Exception {
		File dir = tmp.newFolder("zarrs");
		for (int i = 0; i < 6; i++) ZarrFixture.writeV2Zstd(new File(dir, "a" + i + ".zarr"), new long[] { 12, H, W }, new long[] { 4, H, W }, "{\"_ARRAY_DIMENSIONS\": [\"z\", \"y\", \"x\"]}");
		for (boolean box : new boolean[] { true, false }) {
			ImageStack whole = open(dir, true, 72).getStack();
			Object[] expected = new Object[73];
			for (int i = 1; i <= 72; i++) expected[i] = whole.getPixels(i);
			File chunk = null;
			for (String n : new String[] { "1/0/0", "1.0.0" }) if (new File(dir, "a3.zarr/" + n).exists()) chunk = new File(dir, "a3.zarr/" + n);
			byte[] good = java.nio.file.Files.readAllBytes(chunk.toPath());
			java.nio.file.Files.write(chunk.toPath(), new byte[] { 1, 2, 3, 4, 5, 6, 7, 8, 9 });
			ImageStack stack = open(dir, box, 72).getStack();
			for (int i = 1; i <= 72; i++) {
				if (i > 40 && i <= 44) assertTrue(error(stack, i).contains("a3.zarr"));
				else assertArrayEquals("plane " + i, (short[]) expected[i], (short[]) stack.getPixels(i));
			}
			java.nio.file.Files.write(chunk.toPath(), good);
		}
	}

	/** Beside a damaged Zarr nothing decoded is kept: its block's files are read again, one after another, once the reads have ended. */
	@Test
	public void afterADamagedZarrFilesAreReadInTurn() throws Exception {
		File dir = tmp.newFolder("in turn");
		for (int i = 0; i < 12; i++) ZarrFixture.writeV2Zstd(new File(dir, String.format("a%02d.zarr", i)), new long[] { 1, H, W }, new long[] { 1, H, W }, "{\"_ARRAY_DIMENSIONS\": [\"z\", \"y\", \"x\"]}");
		String[] names = dir.list();
		Arrays.sort(names);
		File chunk = new File(dir, "a07.zarr/0/0/0");
		if (!chunk.exists()) chunk = new File(dir, "a07.zarr/0.0.0");
		assertTrue(chunk.exists());
		FolderPlanes planes = FolderPlanes.of(dir.getPath(), names, names, null, null, 16, false);
		List<String> reads = java.util.Collections.synchronizedList(new ArrayList<String>());
		FolderPlanes.readsForTests = f -> reads.add(f + " " + (Thread.currentThread().getName().startsWith("PFV") ? "beside" : "here"));
		try {
			Object[] good = planes.read(0, 1, 0, 12, 0, 1, false);
			assertEquals("a healthy block is read once", 12, reads.size());
			java.nio.file.Files.write(chunk.toPath(), new byte[] { 1, 2, 3, 4, 5, 6, 7, 8, 9 });
			reads.clear();
			Object[] read = planes.read(0, 1, 0, 12, 0, 1, false);
			assertEquals(24, reads.size());
			for (int i = 0; i < 12; i++) {
				assertEquals(i + " here", reads.get(12 + i));
				if (i == 7) assertEquals(null, read[i]);
				else assertArrayEquals("plane " + i, (short[]) good[i], (short[]) read[i]);
			}
		}
		finally {
			FolderPlanes.readsForTests = null;
		}
	}

	/** A file of another size is left out: those after it keep their names, in labels and errors. */
	@Test
	public void afterAFileLeftOut() throws Exception {
		File dir = folder("left out", 12, 1);
		TiffFixture.write(file(dir, 4), W + 3, H, 1, 1, true);
		ImagePlus imp = open(dir, false, 11);
		assertTrue(said.toString(), said.toString().contains("f04.tif: wrong size; "));
		assertTrue(imp.getStack().getSliceLabel(5).startsWith("f05"));
		assertTrue(file(dir, 8).delete());
		assertTrue(error(imp.getStack(), 8).startsWith("f08.tif"));
		assertEquals(value(9, 0), ((short[]) imp.getStack().getPixels(9))[0]);
	}

	/** Of a folder with Zarrs, of which ImageJ's virtual stack shows nothing, the box leaves out what memory leaves out; the Log says when it cannot. */
	@Test
	public void foldersOfUnlikeZarrs() throws Exception {
		String axes = "{\"_ARRAY_DIMENSIONS\": [\"z\", \"y\", \"x\"]}";
		File dir = tmp.newFolder("unlike");
		for (int i = 0; i < 5; i++) ZarrFixture.writeV2(new File(dir, "a" + i + ".zarr"), new long[] { 3, H, i == 2 ? W + 2 : W }, new long[] { 2, H, W }, 'C', axes);
		ImagePlus memory = ParallelFolderOpener.open(dir.getPath(), "", null);
		assertEquals(12, memory.getStackSize());
		String line = "a2.zarr: wrong size; ";
		assertTrue(said.toString(), said.toString().contains(line));
		said.reset();
		ImagePlus imp = open(dir, true, 12);
		assertTrue(said.toString(), said.toString().contains(line));
		assertFalse(said.toString(), said.toString().contains("blank"));
		for (int i = 1; i <= 12; i++) assertArrayEquals((short[]) memory.getStack().getPixels(i), (short[]) imp.getStack().getPixels(i));
		// Another type
		File array = new File(dir, "a3.zarr/.zarray");
		ZarrFixture.write(array, new String(java.nio.file.Files.readAllBytes(array.toPath()), "UTF-8").replace("<u2", "<f2"));
		said.reset();
		ParallelFolderOpener.open(dir.getPath(), "virtual", null);
		assertTrue(said.toString(), said.toString().contains("unlike: its Zarrs are shown blank. "));
	}

	/** Memory that runs short while the folder is described for the box: no image, and nothing left behind. */
	@Test
	public void shortWithTheBox() throws Exception {
		File dir = folder("short box", 6, 1);
		boolean[] asked = { false };
		PRT.readsForTests = p -> {
			asked[0] = true;
			throw new OutOfMemoryError("Java heap space");
		};
		ImagePlus imp;
		try {
			imp = ParallelFolderOpener.open(dir.getPath(), "virtual", null);
		}
		finally {
			PRT.readsForTests = null;
		}
		assertTrue("nothing ran short", asked[0]);
		assertEquals(null, imp);
		assertTrue(said.toString(), said.toString().contains("short box: opened in part only, as Fiji's memory ran short: 6 of its 6 files are missing"));
		assertFalse(ij.IJ.redirectingErrorMessages());
		assertOthersShown("afterwards", open(dir, true, 6), 1, -1, "");
	}

	/** Files that open as virtual stacks before memory runs short of the folder say so only if the folder does not: one line tells it. */
	@Test
	public void oneLineSaysThatMemoryRanShort() throws Exception {
		File dir = folder("lines", 40, 2);
		for (boolean ends : new boolean[] { true, false }) {
			said.reset();
			// (once 40 planes were read files do not fit, and 12 planes later none can be allocated any more, until the folder is described)
			java.util.concurrent.atomic.AtomicInteger read = new java.util.concurrent.atomic.AtomicInteger();
			HeapFit.allocatedForTests = new ArrayList<java.lang.ref.WeakReference<Object>>() {
				@Override
				public boolean add(java.lang.ref.WeakReference<Object> plane) {
					int n = read.incrementAndGet();
					if (n < 0) return true;
					if (n >= 40) HeapFit.heapForTests = 100;
					if (n < 52 || !ends) return true;
					if (Arrays.stream(new Throwable().getStackTrace()).noneMatch(e -> e.getMethodName().equals("afterShortage"))) throw new OutOfMemoryError("Java heap space");
					read.set(Integer.MIN_VALUE); // (from here on there is room again)
					return true;
				}
			};
			System.setProperty("pfv.folderReaders", "1");
			ImagePlus imp;
			try {
				imp = ParallelFolderOpener.open(dir.getPath(), "", null);
			}
			finally {
				System.clearProperty("pfv.folderReaders");
				HeapFit.allocatedForTests = null;
				HeapFit.heapForTests = -1;
			}
			assertEquals(80, imp.getStackSize());
			assertEquals(ends, imp.getStack().isVirtual());
			String lines = said.toString();
			assertEquals(lines, ends, lines.contains("lines" + HeapFit.VIRTUAL));
			if (ends) assertEquals(lines, lines.indexOf(HeapFit.VIRTUAL), lines.lastIndexOf(HeapFit.VIRTUAL));
			else assertTrue(lines, lines.contains("f35.tif" + HeapFit.VIRTUAL));
		}
	}

	/** A folder that is cut short keeps the lines of its files that opened as virtual stacks. */
	@Test
	public void aFolderCutShortKeepsItsFilesLines() throws Exception {
		File dir = folder("cut lines", 40, 2);
		assertTrue(new FileSaver(new ImagePlus("p", new ShortProcessor(W, H))).saveAsPng(new File(dir, "q.png").getPath()));
		java.util.concurrent.atomic.AtomicInteger read = new java.util.concurrent.atomic.AtomicInteger();
		HeapFit.allocatedForTests = new ArrayList<java.lang.ref.WeakReference<Object>>() {
			@Override
			public boolean add(java.lang.ref.WeakReference<Object> plane) {
				int n = read.incrementAndGet();
				if (n >= 40) HeapFit.heapForTests = 100;
				if (n >= 52) throw new OutOfMemoryError("Java heap space");
				return true;
			}
		};
		System.setProperty("pfv.folderReaders", "1");
		try {
			ParallelFolderOpener.open(dir.getPath(), "", null);
		}
		finally {
			System.clearProperty("pfv.folderReaders");
			HeapFit.allocatedForTests = null;
			HeapFit.heapForTests = -1;
		}
		String lines = said.toString();
		assertTrue(lines, lines.contains("cut lines: opened in part only"));
		assertTrue(lines, lines.contains("f21.tif" + HeapFit.VIRTUAL));
	}

	/** Beside a damaged file of one channel the other's block stays held, where little memory is kept. */
	@Test
	public void theOtherChannelsBlockIsKept() throws Exception {
		File dir = tmp.newFolder("two");
		for (int c = 0; c < 2; c++)
			for (int t = 0; t < 2; t++) new FileSaver(image(2 * t + c, 32)).saveAsTiffStack(new File(dir, String.format("scan_Cam%s_ch0_t%04d.tif", c == 0 ? "A" : "B", t)).getPath());
		String[] names = new java.util.TreeSet<String>(Arrays.asList(dir.list())).toArray(new String[0]);
		SeriesLayout layout = SeriesLayout.detect(names);
		List<String> reads = new ArrayList<String>();
		ParallelVirtualStack stack = new ParallelVirtualStack(FolderPlanes.of(dir.getPath(), layout.order, layout.order, null, layout, 16, false)) {
			@Override
			protected long maxHeapBytes() {
				return 8L * 4 * 2 * W * H;   // (4 planes are kept)
			}
			@Override
			protected Object[] readBox(int c0, int c1, int z0, int z1, int t0, int t1, boolean show) {
				reads.add(c0 + "-" + c1 + " " + z0 + "-" + z1);
				return super.readBox(c0, c1, z0, z1, t0, t1, show);
			}
		};
		stack.setReadAhead(false);
		assertTrue(new File(dir, "scan_CamB_ch0_t0000.tif").delete());
		for (int z = 0; z < 32; z++) {
			assertEquals(value(0, z), ((short[]) stack.getPixels(1 + 2 * z))[0]);
			error(stack, 2 + 2 * z);
		}
		assertEquals("read again: " + reads, new java.util.HashSet<String>(reads).size(), reads.size());
	}

	/** A camera folder that is too large shows the first file's range in each channel, as in memory. */
	@Test
	public void displayRangeOfAComposite() throws Exception {
		for (int bits : new int[] { 8, 16, 32 }) displayRangeOfAComposite(bits);
	}

	private void displayRangeOfAComposite(int bits) throws Exception {
		File dir = tmp.newFolder("range of cameras " + bits);
		for (int t = 0; t < 4; t++)
			for (int c = 0; c < 2; c++) {
				byte[] p = new byte[W * H];
				for (int k = 0; k < p.length; k++) p[k] = (byte) (k + 9 * t + c);
				ij.process.ImageProcessor ip = new ij.process.ByteProcessor(W, H, p, null);
				ImagePlus imp = new ImagePlus("r", bits == 8 ? ip : bits == 16 ? ip.convertToShort(false) : ip.convertToFloat());
				imp.setDisplayRange(5, 99);
				assertTrue(new FileSaver(imp).saveAsTiff(new File(dir, String.format("scan_Cam%s_ch0_t%04d.tif", c == 0 ? "A" : "B", t)).getPath()));
			}
		ImagePlus memory = ParallelFolderOpener.open(dir.getPath(), "", null);
		HeapFit.heapForTests = 100;
		ImagePlus large = ParallelFolderOpener.open(dir.getPath(), "", null);
		HeapFit.heapForTests = -1;
		assertTrue(large.getStack().isVirtual() && large.isComposite() && memory.isComposite());
		for (int t : new int[] { 1, 3 })
			for (int c = 1; c <= 2; c++) {
				memory.setPosition(c, 1, t);
				large.setPosition(c, 1, t);
				String what = bits + " bits, channel " + c + ", t " + t;
				assertEquals(what, 5, memory.getDisplayRangeMin(), 0);
				assertEquals(what, memory.getDisplayRangeMin(), large.getDisplayRangeMin(), 0);
				assertEquals(what, memory.getDisplayRangeMax(), large.getDisplayRangeMax(), 0);
				for (int v = 0; v < 256; v++) assertEquals(what, memory.getLuts()[c - 1].getRGB(v), large.getLuts()[c - 1].getRGB(v));
				assertArrayEquals(what, (int[]) memory.flatten().getProcessor().getPixels(), (int[]) large.flatten().getProcessor().getPixels());
			}
	}

	/** So does one of one channel, with z and time. */
	@Test
	public void eightBitDisplayRangeOfOneChannel() throws Exception {
		File dir = tmp.newFolder("range of one channel");
		for (int t = 0; t < 4; t++) {
			ij.ImageStack z = new ij.ImageStack(W, H);
			for (int k = 0; k < 3; k++) z.addSlice("", new byte[W * H]);
			ImagePlus imp = new ImagePlus("r", z);
			imp.setDisplayRange(5, 99);
			assertTrue(new FileSaver(imp).saveAsTiffStack(new File(dir, String.format("scan_CamA_ch0_t%04d.tif", t)).getPath()));
		}
		HeapFit.heapForTests = 100;
		ImagePlus large = ParallelFolderOpener.open(dir.getPath(), "", null);
		HeapFit.heapForTests = -1;
		assertTrue(large.getStack().isVirtual());
		assertArrayEquals(new int[] { W, H, 1, 3, 4 }, large.getDimensions());
		large.setPosition(1, 2, 3);
		assertEquals(5, large.getDisplayRangeMin(), 0);
		assertEquals(99, large.getDisplayRangeMax(), 0);
	}

	/** The display range that 8-bit files were saved with is that of the first, on every slice. */
	@Test
	public void eightBitDisplayRange() throws Exception {
		File dir = tmp.newFolder("range");
		for (int i = 0; i < 6; i++) {
			byte[] p = new byte[W * H];
			for (int k = 0; k < p.length; k++) p[k] = (byte) (k + i);
			ImagePlus imp = new ImagePlus("r", new ij.process.ByteProcessor(W, H, p, null));
			imp.setDisplayRange(5, 99);
			assertTrue(new FileSaver(imp).saveAsTiff(file(dir, i).getPath()));
		}
		ImagePlus memory = ParallelFolderOpener.open(dir.getPath(), "", null), box = ParallelFolderOpener.open(dir.getPath(), "virtual", null);
		HeapFit.heapForTests = 100;
		ImagePlus large = ParallelFolderOpener.open(dir.getPath(), "", null);
		HeapFit.heapForTests = -1;
		for (ImagePlus imp : new ImagePlus[] { box, large })
			for (int slice : new int[] { 1, 4, 6, 1 }) {
				imp.setSlice(slice);
				memory.setSlice(slice);
				assertEquals(5, memory.getDisplayRangeMin(), 0);
				assertEquals(5, imp.getDisplayRangeMin(), 0);
				assertEquals(99, imp.getDisplayRangeMax(), 0);
				assertArrayEquals((byte[]) memory.getStack().getPixels(slice), (byte[]) imp.getProcessor().getPixels());
				for (int v = 0; v < 256; v++) {
					assertEquals("value " + v, memory.getProcessor().getColorModel().getRGB(v), imp.getProcessor().getColorModel().getRGB(v));
					assertEquals("value " + v, memory.getLuts()[0].getRGB(v), imp.getLuts()[0].getRGB(v));
				}
			}
	}

	/** Two channels shown together along time: the blocks grow as one channel's do. */
	@Test
	public void blocksOfACompositeGrowAlongTime() throws Exception {
		File dir = tmp.newFolder("cameras");
		for (int t = 0; t < 56; t++)
			for (int c = 0; c < 2; c++)
				new ParallelWriteNative().parallelWriteTiff(new File(dir, String.format("scan_Cam%s_ch0_t%04d.tif", c == 0 ? "A" : "B", t)).getPath(), time(2 * t + c), W, H, 20, 16);
		ImagePlus imp = ParallelFolderOpener.open(dir.getPath(), "virtual", null);
		assertArrayEquals(new int[] { W, H, 2, 20, 56 }, imp.getDimensions());
		int[] longest = { 0 };
		String[] names = new java.util.TreeSet<String>(Arrays.asList(dir.list())).toArray(new String[0]);
		SeriesLayout layout = SeriesLayout.detect(names);
		ParallelVirtualStack stack = new ParallelVirtualStack(FolderPlanes.of(dir.getPath(), layout.order, layout.order, null, layout, 16, false)) {
			@Override
			protected Object[] readBox(int c0, int c1, int z0, int z1, int t0, int t1, boolean show) {
				longest[0] = Math.max(longest[0], t1 - t0);
				return super.readBox(c0, c1, z0, z1, t0, t1, show);
			}
		};
		stack.setReadAhead(false);
		for (int t = 0; t < 56; t++)
			for (int c = 0; c < 2; c++)
				assertEquals(value(2 * t + c, 5), ((short[]) stack.getPixels(1 + c + 2 * (5 + 20 * t)))[0]);
		assertEquals(16, longest[0]);
	}

	private static short[][] time(int file) {
		short[][] planes = new short[20][W * H];
		for (int z = 0; z < 20; z++) Arrays.fill(planes[z], value(file, z));
		return planes;
	}

	// --- Calibration tables ---

	private interface Result {
		Object of(ImagePlus imp) throws Exception;
	}

	private static String numbers(ImagePlus imp) {
		StringBuilder s = new StringBuilder(imp.getBitDepth() + " ");
		for (int i = 1; i <= imp.getStackSize(); i++)
			for (int at : new int[] { 0, 7, W * H - 1 }) s.append(imp.getStack().getProcessor(i).getPixelValue(at % W, at / W)).append(' ');
		return s.toString();
	}

	private static void assertSameResults(String what, ImagePlus memory, ImagePlus virtual) throws Exception {
		assertFalse(memory.getStack().isVirtual());
		assertTrue(virtual.getStack().isVirtual());
		assertArrayEquals(what, memory.getCalibration().getCTable(), virtual.getCalibration().getCTable(), 0f);
		List<Result> all = new ArrayList<Result>();
		all.add(i -> new ij.process.StackStatistics(i).toString() + new ij.process.StackStatistics(i).median);
		all.add(FolderDamageTest::numbers);
		for (int m = 0; m < ZProjector.METHODS.length; m++) {
			int method = m;
			all.add(i -> {
				ZProjector z = new ZProjector(i);
				z.setMethod(method);
				z.doProjection();
				return ZProjector.METHODS[method] + numbers(z.getProjection());
			});
		}
		all.add(i -> {
			i.setRoi(2, 3, 9, 8);
			ij.gui.Plot p = new ij.plugin.ZAxisProfiler().getPlot(i);
			i.deleteRoi();
			return Arrays.toString(p.getYValues());
		});
		all.add(i -> numbers(new Duplicator().run(i)));
		all.add(i -> numbers(new Duplicator().run(i, 2, 3)));
		for (int k = 0; k < all.size(); k++) assertEquals(what + ", " + k, String.valueOf(all.get(k).of(memory)), String.valueOf(all.get(k).of(virtual)));
	}

	private static ImagePlus calibrated(boolean signed, int file, int planes) {
		ImageStack s = new ImageStack(W, H);
		Random r = new Random(file);
		for (int z = 0; z < planes; z++) {
			if (signed) {
				short[] p = new short[W * H];
				for (int i = 0; i < p.length; i++) p[i] = (short) (32768 - 300 + r.nextInt(900));
				s.addSlice(null, p);
			}
			else {
				byte[] p = new byte[W * H];
				r.nextBytes(p);
				s.addSlice(null, p);
			}
		}
		ImagePlus imp = new ImagePlus("c" + file, s);
		if (signed) imp.getCalibration().setSigned16BitCalibration();
		else imp.getCalibration().setFunction(ij.measure.Calibration.STRAIGHT_LINE, new double[] { 3, -0.01 }, "OD");
		return imp;
	}

	/** Signed 16-bit and density-calibrated files: every command gives what it gives in memory; also those of one file. */
	@Test
	public void calibratedValuesAreThoseInMemory() throws Exception {
		for (boolean signed : new boolean[] { true, false })
			for (int planes : new int[] { 1, 3 }) {
				File dir = tmp.newFolder("calibrated" + signed + planes);
				for (int i = 0; i < 7; i++) {
					FileSaver saver = new FileSaver(calibrated(signed, i, planes));
					assertTrue(planes > 1 ? saver.saveAsTiffStack(file(dir, i).getPath()) : saver.saveAsTiff(file(dir, i).getPath()));
				}
				String what = "signed " + signed + ", planes " + planes;
				ImagePlus memory = ParallelFolderOpener.open(dir.getPath(), "", null);
				assertTrue(memory.getCalibration().calibrated());
				assertSameResults(what, memory, ParallelFolderOpener.open(dir.getPath(), "virtual", null));
				HeapFit.heapForTests = 100;
				ImagePlus large = ParallelFolderOpener.open(dir.getPath(), "", null);
				HeapFit.heapForTests = -1;
				assertSameResults(what + ", too large", memory, large);
				if (planes == 1) continue;
				ImagePlus file = new PRT(file(dir, 2).getPath(), false).getImp();
				System.setProperty("pfv.forceVirtual", "true");
				try {
					assertSameResults(what + ", one file", file, new PRT(file(dir, 2).getPath(), false).getImp());
				}
				finally {
					System.clearProperty("pfv.forceVirtual");
				}
			}
	}

	/** Signed 16-bit Zarrs. */
	@Test
	public void signedZarrs() throws Exception {
		File dir = tmp.newFolder("signed zarrs");
		for (int i = 0; i < 4; i++) {
			File f = new File(dir, "a" + i + ".zarr");
			ZarrFixture.writeV2(f, new long[] { 5, H, W }, new long[] { 2, H, W }, 'C', "{\"_ARRAY_DIMENSIONS\": [\"z\", \"y\", \"x\"]}");
			File array = new File(f, ".zarray");
			ZarrFixture.write(array, new String(java.nio.file.Files.readAllBytes(array.toPath()), "UTF-8").replace("<u2", "<i2"));
		}
		ImagePlus memory = ParallelFolderOpener.open(dir.getPath(), "", null);
		assertTrue(memory.getCalibration().isSigned16Bit());
		assertSameResults("Zarrs", memory, ParallelFolderOpener.open(dir.getPath(), "virtual", null));
	}
}
