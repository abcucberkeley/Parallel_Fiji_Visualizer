package edu.abc.berkeley;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;

import java.io.File;

import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import ij.ImagePlus;

/**
 * Files compressed with zstd, the two places where users' files reach zstd's
 * streaming decoder: TIFF strips (Compression 50000) through PRT, and chunks
 * of the zstd codec of Zarr v2 and v3 through PRZ, large enough to be
 * decoded part by part. The frames are raw blocks ({@link ZstdFixture}), so
 * every pixel must come back exactly.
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

	private static void assertZarr(File dir) {
		ImagePlus imp = new PRZ(dir.getPath(), false).getImp();
		assertNotNull("no image", imp);
		assertEquals("width", SHAPE[2], imp.getWidth());
		assertEquals("height", SHAPE[1], imp.getHeight());
		assertEquals("slices", SHAPE[0], imp.getStackSize());
		int[] axes = ZarrAxisOrder.roles("zyx");
		for (int z = 0; z < SHAPE[0]; z++)
			assertArrayEquals("z" + z, ZarrFixture.plane(SHAPE, axes, 0, z, 0), (short[]) imp.getStack().getPixels(z + 1));
	}
}
