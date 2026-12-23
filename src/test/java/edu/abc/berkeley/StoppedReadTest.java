package edu.abc.berkeley;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.PrintStream;
import java.lang.ref.WeakReference;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.IntFunction;

import org.junit.After;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.rules.Timeout;

/**
 * Reads that end before their time: the natives' look at the StopFlag in each
 * layout they read, what a stopped read leaves to the next, an image closed
 * while it is read (Opening), and a file that changes meanwhile.
 */
public class StoppedReadTest {
	@Rule
	public final TemporaryFolder tmp = new TemporaryFolder();
	@Rule
	public final Timeout limit = new Timeout(180, TimeUnit.SECONDS);

	private static final int W = 192, H = 160, PLANES = 24;

	@BeforeClass
	public static void natives() {
		Natives.required();
	}

	@Before
	public void smallSlabs() {
		ParallelReadNative.setTiffSlabBytes(64 << 10);
		ParallelReadNative.setZarrSlabBytes(64 << 10);
	}

	@After
	public void asOutsideTests() {
		ParallelReadNative.setTiffSlabBytes(0);
		ParallelReadNative.setZarrSlabBytes(1L << 30);
		HeapFit.allocatedForTests = null;
		HeldOpening.asOutsideTests();
	}

	// --- The natives ---

	@Test
	public void imageJStack() throws Exception {
		TiffFixture.Layout l = new TiffFixture.Layout(16, 1, 1).size(W, H, PLANES);
		stops("read straight into the planes", PLANES, tiff(TiffFixture.write(file("a.tif"), l)), short[][]::new);
	}

	@Test
	public void imageJStackConverted() throws Exception {
		TiffFixture.Layout l = new TiffFixture.Layout(16, 2, 1).size(W, H, PLANES).order(ByteOrder.BIG_ENDIAN);
		String path = TiffFixture.write(file("s.tif"), l).getPath();
		ParallelReadNative r = new ParallelReadNative();
		stops("signed", 2 * PLANES, dest -> r.parallelReadTiffINT16(path, (short[][]) dest), short[][]::new);
		String rgb = TiffFixture.write(file("rgb.tif"), new TiffFixture.Layout(8, 1, 3).size(W, H, PLANES)).getPath();
		stops("color", 2 * PLANES, dest -> r.parallelReadTiffRGB8(rgb, (int[][]) dest), int[][]::new);
	}

	/** Of a directory per slice, read by cpp-tiff in 8 slabs: uncompressed, LZW, tiled, and tiled with deflate. */
	@Test
	public void directories() throws Exception {
		stops("strips", 16, tiff(TiffFixture.write(file("d.tif"), new TiffFixture.Layout(16, 1, 1).size(W, H, PLANES).oneBlock(false))), short[][]::new);
		stops("lzw", 16, tiff(new File(HeldOpening.write(tmp.getRoot(), "lzw", 1, PLANES, W, H))), short[][]::new);
		stops("tiled", 16, tiff(tiled(file("t.tif"), false)), short[][]::new);
		stops("tiled, deflate", 16, tiff(tiled(file("td.tif"), true)), short[][]::new);
	}

	@Test
	public void zarrs() throws Exception {
		long[] shape = { PLANES, H, W }, chunks = { 2, 64, 64 };
		String[] zyx = { "z", "y", "x" };
		int[] axes = { 2, 1, 0, -1, -1 };
		stops("v2", 24, zarr(ZarrFixture.writeV2(file("a.zarr"), shape, chunks, 'C', null), shape, axes), short[][]::new);
		stops("v2 gzip", 24, zarr(ZarrFixture.writeV2Encoded(file("g.zarr"), shape, chunks, 'C', "{\"id\": \"gzip\", \"level\": 1}", null, ZlibReadTest::gzip), shape, axes), short[][]::new);
		stops("v2 zstd", 24, zarr(ZarrFixture.writeV2Zstd(file("z.zarr"), shape, chunks, null), shape, axes), short[][]::new);
		stops("v3", 24, zarr(ZarrFixture.writeV3(file("3.zarr"), shape, chunks, 'C', zyx), shape, axes), short[][]::new);
		stops("v3 gzip", 24, zarr(ZarrFixture.writeV3Encoded(file("3g.zarr"), shape, chunks, "{\"name\": \"gzip\", \"configuration\": {\"level\": 1}}", zyx, ZlibReadTest::gzip), shape, axes), short[][]::new);
		stops("v3 sharded", 24, zarr(ZarrFixture.writeV3Sharded(file("3s.zarr"), shape, new long[] { 8, 128, 128 }, chunks, 'C', zyx), shape, axes), short[][]::new);
		// The plugin's own (blosc, MATLAB's order), its chunks 256 deep: more planes, for several slabs
		File blosc = new File(HeldOpening.write(tmp.getRoot(), "zarr", 1, 600, 64, 48));
		long[] size = new ParallelReadNative().getZarrDims(blosc.getPath());
		stops("v2 blosc", 6, zarr(blosc, size, new int[] { 1, 0, 2, -1, -1 }), short[][]::new, 600);
	}

	private Consumer<Object[]> tiff(File f) {
		ParallelReadNative r = new ParallelReadNative();
		return dest -> r.parallelReadTiffUINT16(f.getPath(), (short[][]) dest);
	}

	private Consumer<Object[]> zarr(File f, long[] shape, int[] axes) {
		ParallelReadNative r = new ParallelReadNative();
		return dest -> r.parallelReadZarrUINT16(f.getPath(), new long[shape.length], shape, axes, (short[][]) dest);
	}

	private void stops(String what, int least, Consumer<Object[]> read, IntFunction<Object[]> array) {
		stops(what, least, read, array, PLANES);
	}

	/**
	 * Read as without a flag when it is not raised; stopped at each look at it,
	 * of which there are at least so many, with part of the planes read, more
	 * the later it is; and read right by the next read.
	 */
	private void stops(String what, int least, Consumer<Object[]> read, IntFunction<Object[]> array, int planes) {
		Object[] all = planes(array, planes);
		read.accept(all);
		assertEquals(what, 0, whole(planes(array, planes), all));
		StopFlag flag = new StopFlag();
		flag.raiseAtForTests(1 << 20);
		Object[] again = planes(array, planes);
		during(flag, read, again);
		assertEquals(what, planes, whole(again, all));
		int looks = (1 << 20) - flag.looksLeftForTests();
		assertTrue(what + ": " + looks + " looks", looks >= least);
		int most = 0;
		for (int look = 1; look <= looks; look += Math.max(1, looks / 12)) {
			StopFlag stop = new StopFlag();
			stop.raiseAtForTests(look);
			Object[] some = planes(array, planes);
			String said = during(stop, read, some);
			assertTrue(what + ", look " + look + " of " + looks + ": " + said, said != null && said.contains("stopped"));
			int filled = whole(some, all);
			assertTrue(what + ", look " + look + " of " + looks + ": all planes read", filled < planes);
			if (look == 1) assertEquals(what, 0, filled);
			most = Math.max(most, filled);
			some = planes(array, planes);
			read.accept(some);
			assertEquals(what + ", after a stop at look " + look, planes, whole(some, all));
		}
		assertTrue(what + ": stopped half way", most > 0);
		// Raised before, and by another thread's hand
		StopFlag before = new StopFlag();
		before.raise();
		before.raise();
		Object[] none = planes(array, planes);
		assertTrue(during(before, read, none).contains("stopped"));
		assertEquals(what, 0, whole(none, all));
		assertNull(StopFlag.current());
	}

	private static String during(StopFlag flag, Consumer<Object[]> read, Object[] dest) {
		try {
			flag.during(() -> {
				read.accept(dest);
				return null;
			});
			return null;
		}
		catch (RuntimeException e) {
			return e.getMessage();
		}
	}

	private static Object[] planes(IntFunction<Object[]> array, int n) {
		Object[] p = array.apply(n);
		for (int i = 0; i < n; i++) p[i] = p instanceof short[][] ? new short[n == PLANES ? W * H : 64 * 48] : new int[W * H];
		return p;
	}

	/** How many planes of p are those of all. */
	private static int whole(Object[] p, Object[] all) {
		int n = 0;
		for (int i = 0; i < p.length; i++)
			if (p[i] instanceof short[] ? Arrays.equals((short[]) p[i], (short[]) all[i]) : Arrays.equals((int[]) p[i], (int[]) all[i])) n++;
		return n;
	}

	private File file(String name) {
		return new File(tmp.getRoot(), name);
	}

	/** A 16-bit TIFF of a directory per slice in tiles of 64 x 64 pixels, those at the edges padded. */
	private static File tiled(File f, boolean deflate) throws IOException {
		int across = (W + 63) / 64, tiles = across * ((H + 63) / 64), ifd = 2 + 11 * 12 + 4, each = ifd + 8 * tiles;
		ByteArrayOutputStream data = new ByteArrayOutputStream();
		ByteBuffer b = ByteBuffer.allocate(8 + PLANES * each).order(ByteOrder.LITTLE_ENDIAN);
		b.put((byte) 'I').put((byte) 'I').putShort((short) 42).putInt(8);
		for (int z = 0; z < PLANES; z++) {
			int at = 8 + z * each, lists = at + ifd;
			b.position(at);
			b.putShort((short) 11);
			int[][] entries = { { 256, 4, 1, W }, { 257, 4, 1, H }, { 258, 3, 1, 16 }, { 259, 3, 1, deflate ? 8 : 1 }, { 262, 3, 1, 1 }, { 277, 3, 1, 1 },
				{ 322, 4, 1, 64 }, { 323, 4, 1, 64 }, { 324, 4, tiles, lists }, { 325, 4, tiles, lists + 4 * tiles }, { 339, 3, 1, 1 } };
			for (int[] e : entries) b.putShort((short) e[0]).putShort((short) e[1]).putInt(e[2]).putInt(e[3]);
			b.putInt(z + 1 < PLANES ? at + each : 0);
			for (int t = 0; t < tiles; t++) {
				ByteBuffer tile = ByteBuffer.allocate(64 * 64 * 2).order(ByteOrder.LITTLE_ENDIAN);
				for (int y = 0; y < 64; y++)
					for (int x = 0; x < 64; x++) tile.putShort((short) (1 + z * 97 + (t / across * 64 + y) * 211 + t % across * 64 + x));
				byte[] stored = deflate ? ZlibReadTest.zlib(tile.array()) : tile.array();
				b.putInt(lists + 4 * t, b.capacity() + data.size());
				b.putInt(lists + 4 * (tiles + t), stored.length);
				data.write(stored);
			}
		}
		try (java.io.OutputStream out = Files.newOutputStream(f.toPath())) {
			out.write(b.array());
			data.writeTo(out);
		}
		return f;
	}

	// --- An image closed while it is read ---

	/** As HeldOpening's, or "block": one directory, then every slice, which the natives read themselves (ImageJ writes one from 4 GB on). */
	private static String write(File dir, String kind, int planes, int width, int height) throws IOException {
		if (!kind.equals("block")) return HeldOpening.write(dir, kind, 1, planes, width, height);
		return TiffFixture.write(new File(dir, "block.tif"), new TiffFixture.Layout(16, 1, 1).size(width, height, planes)).getPath();
	}

	/** Closed before the read begins: no plane is allocated for it, and nothing stays claimed. */
	@Test
	public void closedBeforeItIsRead() throws Exception {
		for (String kind : new String[] { "block", "ij", "lzw", "zarr" }) {
			HeldOpening o = new HeldOpening(write(tmp.getRoot(), kind, 40, 60, 50), null, false);
			List<WeakReference<Object>> made = HeapFit.allocatedForTests = Collections.synchronizedList(new ArrayList<WeakReference<Object>>());
			o.close();
			assertTrue(HeapFit.claimed() > 0);
			assertSame("no error is shown", o.imp, o.go());
			assertEquals(kind, 0, made.size());
			assertEquals(0, HeapFit.claimed());
			HeapFit.allocatedForTests = null;
		}
	}

	/** Closed while its planes are allocated: the rest are not; and once they all are: none is read. */
	@Test
	public void closedWhileItIsRead() throws Exception {
		for (String kind : new String[] { "block", "ij", "lzw", "zarr" }) {
			String path = write(tmp.getRoot(), kind, 40, 1024, 1024);
			String expected = HeldOpening.sum(HeldOpening.today(path));
			for (int at : new int[] { 3, 40 }) {
				HeapFit.collect();
				HeldOpening o = new HeldOpening(path, null, false);
				List<Object> planes = Collections.synchronizedList(new ArrayList<Object>());
				HeapFit.allocatedForTests = new ArrayList<WeakReference<Object>>() {
					private static final long serialVersionUID = 1L;

					@Override
					public synchronized boolean add(WeakReference<Object> plane) {
						planes.add(plane.get());
						if (planes.size() == at) o.imp.flush();
						return true;
					}
				};
				assertSame("no error is shown", o.imp, o.go());
				HeapFit.allocatedForTests = null;
				assertTrue(kind + ": " + planes.size() + " planes allocated", at == 40 ? planes.size() == 40 : planes.size() < 40);
				short[] empty = new short[1024 * 1024];
				for (Object p : planes) assertTrue(kind + ": a plane was read", Arrays.equals(empty, (short[]) p));
				assertEquals(0, HeapFit.claimed());
				planes.clear();
				// Another image's planes can be allocated: the reserve is there
				assertEquals(expected, HeldOpening.sum(HeldOpening.today(path)));
			}
		}
	}

	/** An allocation that is stopped, between two planes or in a collection near the heap's end, leaves the reserve to the other images'. */
	@Test
	public void theReserveStays() {
		HeapFit.shortPlanes(2, 100);
		Object reserve = HeapFit.reserveForTests();
		assertTrue(reserve != null);
		StopFlag between = new StopFlag();
		assertTrue(doesNotFit(between, 1 << 10, between::raise));
		assertSame("stopped between two planes", reserve, HeapFit.reserveForTests());
		StopFlag atTheEnd = new StopFlag();
		int[] collections = { 0 };
		HeapFit.gcForTests = () -> {
			collections[0]++;
			atTheEnd.raise();
		};
		try {
			// (planes said to be as large as the heap)
			assertTrue(doesNotFit(atTheEnd, HeapFit.MAX_HEAP, () -> { }));
		}
		finally {
			HeapFit.gcForTests = null;
		}
		assertTrue("it was stopped in a collection", collections[0] > 0);
		assertSame("stopped in a collection", reserve, HeapFit.reserveForTests());
	}

	private static boolean doesNotFit(StopFlag stop, long planeBytes, Runnable atEachPlane) {
		try {
			stop.during(() -> HeapFit.planes(4096, planeBytes, byte[][]::new, i -> {
				atEachPlane.run();
				return new byte[1];
			}));
			return false;
		}
		catch (HeapFit.DoesNotFit e) {
			return true;
		}
	}

	/** A Zarr's folder or file that could not be looked at once has not changed. */
	@Test
	public void aStateThatCannotBeRead() throws Exception {
		ZarrImage zarr = ZarrImage.open(new File(HeldOpening.write(tmp.getRoot(), "zarr", 1, 8, 60, 50)));
		List<Object> before = zarr.state(), now = new ArrayList<Object>(before);
		assertFalse(ZarrImage.differ(before, zarr.state()));
		now.set(0, null);
		assertFalse(ZarrImage.differ(before, now));
		assertFalse(ZarrImage.differ(now, before));
		now.set(1, Arrays.<Object>asList(1L, 2L));
		assertTrue(ZarrImage.differ(before, now));
	}

	// --- A file that changes while it is read ---

	@Test
	public void theFileChanges() throws Exception {
		for (String kind : new String[] { "block", "ij", "lzw", "zarr" }) {
			String path = write(tmp.getRoot(), kind, 40, 60, 50);
			String other = write(tmp.newFolder(), kind, 40, 60, 50);
			assertEquals(kind + ", left alone", "", said(path, () -> { }));
			assertEquals(kind + ", its rights changed", "", said(path, () -> new File(path).setWritable(false)));
			new File(path).setWritable(true);
			String line = said(path, () -> replace(other, path));
			String says = kind.equals("zarr") ? "its files changed, or something was put into its folder, while it was read" : "its file changed while it was read";
			assertTrue(kind + ", saved again: " + line, line.contains(new File(path).getName() + ": " + says));
			assertEquals("one line: " + line, 1, line.trim().split("\n").length);
		}
	}

	/** A file that has become another image is an error: an ImageJ stack's bytes would show scrambled. */
	@Test
	public void theFileBecomesAnotherImage() throws Exception {
		for (String kind : new String[] { "block", "ij" }) {
			String path = write(tmp.getRoot(), kind, 40, 60, 50), other = write(tmp.newFolder(), kind, 80, 50, 60);
			old(new File(path));
			HeldOpening o = new HeldOpening(path, null, false);
			replace(other, path);
			Object end = o.go();
			if (kind.equals("block")) assertTrue("" + end, end instanceof IllegalStateException && ((Exception) end).getMessage().contains("has changed since it was opened"));
			else assertTrue("" + end, end instanceof RuntimeException);
			assertEquals(0, HeapFit.claimed());
		}
	}

	/** What the Log says while path is opened and change is made before it is read. */
	private static String said(String path, Runnable change) throws Exception {
		old(new File(path));
		ByteArrayOutputStream lines = new ByteArrayOutputStream();
		PrintStream out = System.out;
		HeldOpening o = new HeldOpening(path, null, false);
		change.run();
		System.setOut(new PrintStream(lines, true)); // (ImageJ's Log without its window)
		try {
			assertSame(o.imp, o.go());
		}
		finally {
			System.setOut(out);
		}
		assertFalse(Opening.isRead(o.imp));
		o.close();
		return lines.toString();
	}

	/** Changed an hour ago, so that a change now shows in the times of any file system. */
	private static void old(File f) {
		File[] in = f.listFiles();
		if (in != null) for (File g : in) old(g);
		assertTrue(f.setLastModified(System.currentTimeMillis() - 3600000));
	}

	/** Writes the file, or the folder's files, over those of to. */
	private static void replace(String from, String to) {
		File[] in = new File(from).listFiles();
		try {
			if (in == null) Files.copy(new File(from).toPath(), new File(to).toPath(), StandardCopyOption.REPLACE_EXISTING);
			else for (File f : in) {
				new File(to).mkdirs();
				replace(f.getPath(), new File(to, f.getName()).getPath());
			}
		}
		catch (IOException e) {
			throw new RuntimeException(e);
		}
	}
}
