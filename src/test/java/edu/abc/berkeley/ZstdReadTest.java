package edu.abc.berkeley;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;

import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import ij.ImagePlus;

/**
 * Files compressed with zstd, the two places where users' files reach zstd's
 * streaming decoder (ZSTD_decompressContinue): TIFF strips (Compression
 * 50000) through PRT, whose frames, as libtiff writes them, name no content
 * size; and chunks of the zstd codec of Zarr v2 and v3 through PRZ, large
 * enough to be decoded part by part. The frames are raw blocks
 * ({@link ZstdFixture}), so every pixel must come back exactly. And frames
 * whose matches reach beyond their window, which zstd 1.6.0 (the fix of
 * CVE-2026-124851) refuses and zstd 1.5.7 decoded: their reads must fail
 * with an error, in TIFF strips and in a Zarr chunk.
 */
public class ZstdReadTest {

	@Rule
	public TemporaryFolder tmp = new TemporaryFolder();

	@BeforeClass
	public static void nativesRequired() {
		Natives.required();
	}

	@Test
	public void zstdTiffStack() throws Exception {
		final int w = 64, h = 50, slices = 3; // strips of 16 rows: four per slice, the last one short
		String path = TiffFixture.writeZstd(new File(tmp.getRoot(), "zstd.tif"), w, h, slices, 16).getPath();
		long[] info = new ParallelReadNative().getTiffInfo(path);
		assertEquals(50000, info[ParallelReadNative.TIFF_COMPRESSION]);
		assertEquals(0, info[ParallelReadNative.TIFF_IMAGEJ]);
		assertEquals(slices, info[ParallelReadNative.TIFF_SLICES]);
		ImagePlus imp = new PRT(path, false).getImp();
		assertNotNull("no image", imp);
		assertEquals(slices, imp.getStackSize());
		for (int z = 0; z < slices; z++)
			assertArrayEquals("slice " + z, TiffFixture.plane(w, h, z, 0), (short[]) imp.getStack().getPixels(z + 1));
	}

	// Two chunks of 2.4 MB, each two whole planes: chunks of 1 MiB or more
	// whose planes run along the read's slowest axis are decoded part by part
	private static final long[] SHAPE = { 4, 600, 1000 }, CHUNKS = { 2, 600, 1000 };

	@Test
	public void zstdZarrV2() throws Exception {
		// Named as xarray names them: unnamed, a 3D v2 array is read in MATLAB's order
		assertZarr(ZarrFixture.writeV2Zstd(new File(tmp.getRoot(), "v2.zarr"), SHAPE, CHUNKS, "{\"_ARRAY_DIMENSIONS\": [\"z\", \"y\", \"x\"]}"));
	}

	@Test
	public void zstdZarrV3() throws Exception {
		assertZarr(ZarrFixture.writeV3Zstd(new File(tmp.getRoot(), "v3.zarr"), SHAPE, CHUNKS, new String[] { "z", "y", "x" }));
	}

	private static void assertZarr(File dir) throws Exception {
		ImagePlus imp = capped(() -> new PRZ(dir.getPath(), false).getImp());
		assertNotNull("no image", imp);
		assertEquals("width", SHAPE[2], imp.getWidth());
		assertEquals("height", SHAPE[1], imp.getHeight());
		assertEquals("slices", SHAPE[0], imp.getStackSize());
		int[] axes = ZarrAxisOrder.roles("zyx");
		for (int z = 0; z < SHAPE[0]; z++)
			assertArrayEquals("z" + z, ZarrFixture.plane(SHAPE, axes, 0, z, 0), (short[]) imp.getStack().getPixels(z + 1));
	}

	/**
	 * The threads of the Zarr reads here. cpp-zarr decodes a read's zstd
	 * chunks whole, each in one call (ZSTD_decompressDCtx), when they are at
	 * most a quarter of its threads, and part by part only otherwise: with 2
	 * threads, a read of one chunk or more takes the streaming decoder on any
	 * machine.
	 */
	private static final int THREADS = 2;

	/**
	 * What read gives, run on a thread of its own whose native reads use at
	 * most {@link #THREADS} threads (OpenMP keeps the limit per thread, as the
	 * folder opener's readers set theirs); what it throws is thrown again.
	 */
	private static <T> T capped(Callable<T> read) throws Exception {
		FutureTask<T> task = new FutureTask<T>(() -> {
			ParallelReadNative.limitThreads(THREADS);
			return read.call();
		});
		Thread t = new Thread(task, "zstd read");
		t.start();
		try {
			return task.get();
		}
		catch (ExecutionException e) {
			if (e.getCause() instanceof Exception) throw (Exception) e.getCause();
			throw e;
		}
	}

	/** The pixels of {@link ZstdFixture#periodic} bytes, as 16-bit little-endian values. */
	private static short[] periodicPixels(int bytes, int reach) {
		short[] p = new short[bytes / 2];
		ByteBuffer.wrap(ZstdFixture.periodic(bytes, reach)).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(p);
		return p;
	}

	// TIFFs of two strips of 1 MiB, each a frame of matches
	// ({@link ZstdFixture#matches}): libtiff decodes them with a decoder of
	// its own, whose buffer of about 384 KiB turns round in each strip
	private static final int TIFF_W = 1024, TIFF_H = 1024, TIFF_ROWS = 512, STRIP_BYTES = TIFF_W * TIFF_ROWS * 2;

	private String matchesTiff(String name, int reach) throws Exception {
		final byte[] frame = ZstdFixture.matches(STRIP_BYTES, reach);
		return TiffFixture.writeZstd(new File(tmp.getRoot(), name), TIFF_W, TIFF_H, TIFF_ROWS, new byte[][][] { { frame, frame } }).getPath();
	}

	// Zarr v2 arrays of one chunk of 16 MiB, a frame of matches: bigger than
	// the buffer of any decoder cpp-zarr kept from reads before (a sized
	// fixture frame stays under ZstdFixture.SIZED_LIMIT), so that it turns
	// round in it
	private static final long[] WINDOW_SHAPE = { 16, 512, 1024 };
	private static final int CHUNK_BYTES = (int) (WINDOW_SHAPE[0] * WINDOW_SHAPE[1] * WINDOW_SHAPE[2] * 2);
	private static final int PLANE = (int) (WINDOW_SHAPE[1] * WINDOW_SHAPE[2]);

	private File matchesZarr(String name, int reach) throws Exception {
		assertTrue("the chunk must be bigger than decoders' kept buffers", CHUNK_BYTES >= ZstdFixture.POOLED_BEYOND);
		File dir = ZarrFixture.writeV2ZstdMetadata(new File(tmp.getRoot(), name), WINDOW_SHAPE, WINDOW_SHAPE, "{\"_ARRAY_DIMENSIONS\": [\"z\", \"y\", \"x\"]}");
		new File(dir, "0/0").mkdirs();
		Files.write(new File(dir, "0/0/0").toPath(), ZstdFixture.matches(CHUNK_BYTES, reach));
		return dir;
	}

	/** Whether imp holds the Zarr's periodic content reaching reach bytes back. */
	private static boolean holdsZarr(ImagePlus imp, int reach) {
		short[] want = periodicPixels(CHUNK_BYTES, reach);
		boolean same = imp.getStackSize() == WINDOW_SHAPE[0];
		for (int z = 0; z < WINDOW_SHAPE[0] && same; z++)
			same = Arrays.equals(Arrays.copyOfRange(want, z * PLANE, (z + 1) * PLANE), (short[]) imp.getStack().getPixels(z + 1));
		return same;
	}

	/**
	 * Strips whose matches reach beyond their window
	 * ({@link ZstdFixture#beyondWindow}): opening the file fails with an
	 * error, and shows no pixels.
	 */
	@Test
	public void zstdTiffMatchesBeyondTheWindowAreRefused() throws Exception {
		String path = matchesTiff("beyond.tif", ZstdFixture.REACH);
		ImagePlus imp;
		try {
			imp = new PRT(path, false).getImp();
		}
		catch (RuntimeException e) {
			// (cpp-tiff reports libtiff's decoding errors without libtiff's text)
			assertRefused(e, "Parallel TIFF read failed");
			return;
		}
		if (imp == null) fail("the read of strips whose matches reach beyond their window did not fail, and gave no image");
		short[] want = periodicPixels(STRIP_BYTES, ZstdFixture.REACH), got = (short[]) imp.getStack().getPixels(1);
		fail("the read of strips whose matches reach beyond their window did not fail"
			+ (Arrays.equals(want, Arrays.copyOf(got, want.length)) ? " (it returned their content)" : ""));
	}

	/**
	 * The same strips, but for matches that stay inside the window
	 * ({@link ZstdFixture#withinWindow}), read right: the frames the refusal
	 * above is about are made right but for their reach.
	 */
	@Test
	public void zstdTiffMatchesWithinTheWindowRead() throws Exception {
		ImagePlus imp = new PRT(matchesTiff("within.tif", ZstdFixture.INSIDE), false).getImp();
		assertNotNull("no image", imp);
		short[] strip = periodicPixels(STRIP_BYTES, ZstdFixture.INSIDE), want = new short[TIFF_W * TIFF_H];
		System.arraycopy(strip, 0, want, 0, strip.length);
		System.arraycopy(strip, 0, want, strip.length, strip.length);
		assertArrayEquals(want, (short[]) imp.getStack().getPixels(1));
	}

	/**
	 * A chunk whose matches reach beyond its window, read part by part: the
	 * read fails with an error, and shows no pixels.
	 */
	@Test
	public void zstdZarrMatchesBeyondTheWindowAreRefused() throws Exception {
		File dir = matchesZarr("beyond.zarr", ZstdFixture.REACH);
		ImagePlus imp;
		try {
			imp = capped(() -> new PRZ(dir.getPath(), false).getImp());
		}
		catch (RuntimeException e) {
			assertRefused(e, "Decompression error (Data corruption detected)");
			return;
		}
		if (imp == null) fail("the read of a chunk whose matches reach beyond its window did not fail, and gave no image");
		fail("the read of a chunk whose matches reach beyond its window did not fail"
			+ (holdsZarr(imp, ZstdFixture.REACH) ? " (it returned its content)" : ""));
	}

	/** The same chunk, but for matches that stay inside the window, read right. */
	@Test
	public void zstdZarrMatchesWithinTheWindowRead() throws Exception {
		File dir = matchesZarr("within.zarr", ZstdFixture.INSIDE);
		ImagePlus imp = capped(() -> new PRZ(dir.getPath(), false).getImp());
		assertNotNull("no image", imp);
		assertTrue("the chunk read wrong", holdsZarr(imp, ZstdFixture.INSIDE));
	}

	/** The error a refused read gives (the plugin shows it, as any read's error): its message holds what. */
	private static void assertRefused(RuntimeException e, String what) {
		String m = String.valueOf(e.getMessage());
		assertTrue(m, m.contains(what));
	}
}
