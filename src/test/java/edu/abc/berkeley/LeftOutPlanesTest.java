package edu.abc.berkeley;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.File;
import java.io.RandomAccessFile;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntPredicate;
import java.util.function.Supplier;

import org.junit.After;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.rules.Timeout;

/**
 * Reads that leave out the planes somebody else has (StopFlag.Taker): on every
 * way the natives fill planes, the others are what they are without it. What
 * Opening makes of it is OpeningTest's.
 */
public class LeftOutPlanesTest {
	@Rule
	public final TemporaryFolder tmp = new TemporaryFolder();
	@Rule
	public final Timeout limit = new Timeout(180, TimeUnit.SECONDS);

	private int files;

	@BeforeClass
	public static void natives() {
		Natives.required();
	}

	@After
	public void asOutsideTests() {
		ParallelReadNative.setTiffSlabBytes(0);
		ParallelReadNative.setZarrSlabBytes(1L << 30);
		ParallelReadNative.limitThreads(0);
	}

	/** HeapFit knows an image's planes by the first, which the plugin never leaves out: those read here without it would count as held in every test after this. */
	@AfterClass
	public static void forgetsThePlanes() {
		HeapFit.collect();
	}

	private File file(String name) {
		return new File(tmp.getRoot(), files++ + name);
	}

	/** Has the planes that out says from the first; what the read is told is counted. */
	private static final class Has implements StopFlag.Taker {
		final IntPredicate out;
		final AtomicInteger begun = new AtomicInteger(), allocated = new AtomicInteger();

		Has(IntPredicate out) {
			this.out = out;
		}

		@Override
		public void planes(Object[] planes, boolean all) {
			(all ? allocated : begun).incrementAndGet();
		}

		@Override
		public boolean has(int i) {
			return out.test(i);
		}
	}

	/** Every third plane, two of three, all but one in the middle, and all left out. */
	private static void same(String what, Supplier<Object[]> read) {
		Object[] all = read.get();
		int one = all.length / 2;
		same(what, all, read, i -> i % 3 == 1);
		same(what, all, read, i -> i % 3 != 1);
		same(what, all, read, i -> i != one);
		same(what, all, read, i -> true);
	}

	private static void same(String what, Object[] all, Supplier<Object[]> read, IntPredicate out) {
		Has has = new Has(out);
		Object[] some = new StopFlag(has).during(read);
		assertEquals(what, 1, has.begun.get());
		assertEquals(what, 1, has.allocated.get());
		assertEquals(what, all.length, some.length);
		for (int i = 0; i < all.length; i++) {
			if (out.test(i)) assertNull(what + ": plane " + i, some[i]);
			else assertPlane(what + ": plane " + i, all[i], some[i]);
		}
	}

	private static void assertPlane(String what, Object expected, Object plane) {
		assertNotNull(what, plane);
		assertEquals(what, expected.getClass(), plane.getClass());
		if (plane instanceof byte[]) assertArrayEquals(what, (byte[]) expected, (byte[]) plane);
		else if (plane instanceof short[]) assertArrayEquals(what, (short[]) expected, (short[]) plane);
		else if (plane instanceof int[]) assertArrayEquals(what, (int[]) expected, (int[]) plane);
		else assertTrue(what, Arrays.equals((float[]) expected, (float[]) plane));
	}

	/** Read at once, and in slabs of about two slices. */
	private static void tiff(String what, File f, long sliceBytes) {
		TiffImage t = TiffImage.open(f.getPath());
		for (long slab : new long[] { 0, 2 * sliceBytes }) {
			ParallelReadNative.setTiffSlabBytes(slab);
			same(what + ", slabs of " + slab, () -> t.read(0, t.planes()));
		}
	}

	/** Every type and sample count: ImageJ's stacks, as they are stored and converted, and directories read by cpp-tiff. */
	@Test
	public void tiffs() throws Exception {
		int[][] types = { { 8, 1, 1 }, { 8, 2, 1 }, { 16, 1, 1 }, { 16, 2, 1 }, { 32, 3, 1 }, { 32, 2, 1 }, { 32, 1, 1 }, { 64, 3, 1 }, { 8, 1, 3 }, { 8, 1, 4 },
			{ 16, 1, 2 }, { 32, 3, 3 } };
		for (int[] type : types)
			for (ByteOrder order : new ByteOrder[] { ByteOrder.LITTLE_ENDIAN, ByteOrder.BIG_ENDIAN })
				for (boolean oneBlock : new boolean[] { true, false }) {
					TiffFixture.Layout l = new TiffFixture.Layout(type[0], type[1], type[2]).size(33, 21, 13).order(order).oneBlock(oneBlock);
					tiff(l.toString(), TiffFixture.write(file(".tif"), l), l.sliceBytes());
				}
		// Planes of over 1 MB, which several threads share
		TiffFixture.Layout l = new TiffFixture.Layout(16, 1, 1).size(1100, 700, 7);
		tiff("large planes", TiffFixture.write(file(".tif"), l), l.sliceBytes());
		tiff("large converted planes", TiffFixture.write(file(".tif"), l.order(ByteOrder.BIG_ENDIAN).oneBlock(false)), l.sliceBytes());
		TiffFixture.Layout rgb = new TiffFixture.Layout(8, 1, 3).size(1100, 700, 7);
		tiff("large color planes", TiffFixture.write(file(".tif"), rgb), rgb.sliceBytes());
		tiff("lzw", new File(HeldOpening.write(tmp.getRoot(), "lzw", 1, 13, 60, 50)), 60 * 50 * 2);
	}

	/** Zarrs in both orders, their planes stored row by row and transposed, in slabs, in bricks and a channel at a time. */
	@Test
	public void zarrs() throws Exception {
		long[] size = { 45, 38, 7, 3, 2 };
		for (String order : new String[] { "yxz", "zyx", "tczyx", "tzyxc", "yxzct", "cxyzt" })
			for (char stored : new char[] { 'C', 'F' }) {
				int n = order.length();
				long[] shape = new long[n], chunks = new long[n];
				for (int d = 0; d < n; d++) {
					int role = "xyzct".indexOf(order.charAt(d));
					shape[d] = size[role];
					chunks[d] = role < 2 ? 8 : role == 2 ? 3 : 1;
				}
				File f = ZarrFixture.writeV2(file(".zarr"), shape, chunks, stored, null);
				for (String type : new String[] { "u2", "i2", "f2" }) {
					File meta = new File(f, ".zarray");
					Files.write(meta.toPath(), new String(Files.readAllBytes(meta.toPath()), StandardCharsets.UTF_8).replaceAll("<..", "<" + type).getBytes(StandardCharsets.UTF_8));
					zarr(order + ", " + stored + " order, " + type, f, shape, ZarrAxisOrder.roles(order), type);
				}
			}
		// Planes of over 1 MB
		long[] shape = { 7, 700, 1100 };
		File f = ZarrFixture.writeV2(file(".zarr"), shape, new long[] { 3, 256, 256 }, 'C', null);
		zarr("large planes", f, shape, ZarrAxisOrder.roles("zyx"), "u2");
	}

	private static void zarr(String what, File f, long[] shape, int[] axes, String type) {
		ParallelReadNative r = new ParallelReadNative();
		long[] start = new long[shape.length];
		long planes = ParallelReadNative.planes(start, shape, axes), n = ParallelReadNative.planeElements(start, shape, axes);
		for (long slab : new long[] { 1L << 40, 3000, 1 }) {
			if (n > 1 << 16 && slab < 1L << 40) slab <<= 20;
			ParallelReadNative.setZarrSlabBytes(slab);
			same(what + ", " + ParallelReadNative.describeZarrRead(f.getPath(), start, shape, axes), () -> {
				if (type.equals("f2")) return r.parallelReadZarrFLOAT16(f.getPath(), start, shape, axes, false, HeapFit.floatPlanes(planes, n));
				if (type.equals("i2")) return r.parallelReadZarrINT16(f.getPath(), start, shape, axes, HeapFit.shortPlanes(planes, n));
				return r.parallelReadZarrUINT16(f.getPath(), start, shape, axes, HeapFit.shortPlanes(planes, n));
			});
		}
	}

	/** Without a taker, no flag or one that only stops, a missing plane is an error. */
	@Test
	public void aMissingPlaneIsAnError() throws Exception {
		String ij = TiffFixture.write(file(".tif"), new TiffFixture.Layout(16, 1, 1).size(60, 50, 6)).getPath();
		String directories = TiffFixture.write(file(".tif"), new TiffFixture.Layout(16, 1, 1).size(60, 50, 6).oneBlock(false)).getPath();
		String rgb = TiffFixture.write(file(".tif"), new TiffFixture.Layout(8, 1, 3).size(60, 50, 6)).getPath();
		long[] shape = { 6, 50, 60 };
		String zarr = ZarrFixture.writeV2(file(".zarr"), shape, new long[] { 2, 32, 32 }, 'C', null).getPath();
		ParallelReadNative r = new ParallelReadNative();
		for (StopFlag flag : new StopFlag[] { null, new StopFlag() }) {
			missing(flag, () -> r.parallelReadTiffUINT16(ij, without(new short[6][3000])));
			missing(flag, () -> r.parallelReadTiffUINT16(directories, without(new short[6][3000])));
			missing(flag, () -> r.parallelReadTiffRGB8(rgb, without(new int[6][3000])));
			missing(flag, () -> r.parallelReadZarrUINT16(zarr, new long[3], shape, new int[] { 2, 1, 0, -1, -1 }, without(new short[6][3000])));
		}
		// With a taker a plane of another size still is one
		short[][] planes = without(new short[6][3000]);
		planes[4] = new short[2999];
		missing(new StopFlag(new Has(i -> i == 3)), () -> r.parallelReadTiffUINT16(ij, planes));
	}

	private static <T> T[] without(T[] planes) {
		planes[3] = null;
		return planes;
	}

	private static void missing(StopFlag flag, Supplier<Object[]> read) {
		try {
			if (flag == null) read.get();
			else flag.during(read);
			fail("read without a plane");
		}
		catch (RuntimeException e) {
			assertEquals("Destination plane has the wrong size for the image", e.getMessage());
		}
	}

	/** What is left out does not count as read: else the next batch, which keeps the JVM's collector waiting, would be too large. */
	@Test
	public void batchesKeepTheirSize() throws Exception {
		TiffFixture.Layout l = new TiffFixture.Layout(16, 1, 1).size(1024, 512, 256);
		File f = file(".tif");
		byte[] start = TiffFixture.directories(l);
		try (RandomAccessFile out = new RandomAccessFile(f, "rw")) {
			out.write(start);
			out.setLength(start.length + l.slices * l.sliceBytes()); // (a hole: 256 MB)
		}
		ParallelReadNative.limitThreads(1);
		StopFlag flag = new StopFlag(new Has(i -> i < 255));
		flag.raiseAtForTests(1 << 20);
		short[][] planes = new short[256][];
		planes[255] = new short[1024 * 512];
		flag.during(() -> new ParallelReadNative().parallelReadTiffUINT16(f.getPath(), planes));
		// Four batches of 64 MB, and the plane in a piece
		assertEquals(4 + 1, (1 << 20) - flag.looksLeftForTests());
	}

	/** Near the heap's end only the planes that are made need room. */
	@Test
	public void theHeapsEnd() {
		long each = HeapFit.MAX_HEAP / 100 * 55; // (as if so large: room for one, or for the margin)
		assertEquals(3, new StopFlag(new Has(i -> true)).during(() -> HeapFit.planes(3, each, byte[][]::new, i -> new byte[1])).length);
		try {
			new StopFlag(new Has(i -> i > 0)).during(() -> HeapFit.planes(3, each, byte[][]::new, i -> new byte[1]));
			fail("no room for the first");
		}
		catch (HeapFit.DoesNotFit e) {
			assertNotNull(e.getMessage());
		}
	}
}
