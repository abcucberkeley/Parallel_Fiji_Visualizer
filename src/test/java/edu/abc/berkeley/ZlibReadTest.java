package edu.abc.berkeley;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.GZIPOutputStream;

import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import ij.ImagePlus;

/**
 * Zarr chunks compressed with deflate, read through PRZ: v2's gzip and zlib
 * compressors, blosc with its zlib codec, and v3's gzip codec. cpp-zarr
 * decodes them all with the zlib-ng it compiles itself (from 1.8.3, from
 * c-blosc2's sources), the gzip and zlib streams in its own reader and the
 * blosc ones in c-blosc2. The chunks are made with java.util.zip, so that
 * nothing of cpp-zarr's makes what it reads, and every pixel must come back
 * exactly. The arrays are several chunks along every axis, with partial
 * chunks at every far edge.
 */
public class ZlibReadTest {

	@Rule
	public TemporaryFolder tmp = new TemporaryFolder();

	@BeforeClass
	public static void nativesRequired() {
		Natives.required();
	}

	// (z, y, x): 3 chunks along each axis, the last of each partial
	private static final long[] SHAPE = { 5, 70, 90 }, CHUNKS = { 2, 32, 40 };
	// The same as MATLAB writes it, (y, x, z) in F order
	private static final long[] YXZ = { 70, 90, 5 }, YXZ_CHUNKS = { 32, 40, 2 };

	// Named as xarray names them: unnamed, a 3D v2 array is read in MATLAB's order
	private static final String ZYX = "{\"_ARRAY_DIMENSIONS\": [\"z\", \"y\", \"x\"]}";

	@Test
	public void gzipZarrV2() throws Exception {
		assertZarr(ZarrFixture.writeV2Encoded(new File(tmp.getRoot(), "gzip.zarr"), SHAPE, CHUNKS, 'C',
			"{\"id\": \"gzip\", \"level\": 1}", ZYX, ZlibReadTest::gzip), SHAPE, "zyx");
	}

	/** Chunks of two gzip members each, as concatenated gzip files are: both are read. */
	@Test
	public void gzipMembersZarrV2() throws Exception {
		assertZarr(ZarrFixture.writeV2Encoded(new File(tmp.getRoot(), "members.zarr"), SHAPE, CHUNKS, 'C',
			"{\"id\": \"gzip\", \"level\": 1}", ZYX, ZlibReadTest::gzipMembers), SHAPE, "zyx");
	}

	@Test
	public void zlibZarrV2() throws Exception {
		assertZarr(ZarrFixture.writeV2Encoded(new File(tmp.getRoot(), "zlib.zarr"), SHAPE, CHUNKS, 'C',
			"{\"id\": \"zlib\", \"level\": 1}", ZYX, ZlibReadTest::zlib), SHAPE, "zyx");
	}

	/** zlib in MATLAB's layout, as PetaKit5D writes arrays: y fastest in F order, unnamed. */
	@Test
	public void zlibZarrV2MatlabOrder() throws Exception {
		assertZarr(ZarrFixture.writeV2Encoded(new File(tmp.getRoot(), "yxz.zarr"), YXZ, YXZ_CHUNKS, 'F',
			"{\"id\": \"zlib\", \"level\": 1}", null, ZlibReadTest::zlib), YXZ, "yxz");
	}

	@Test
	public void bloscZlibZarrV2() throws Exception {
		assertZarr(ZarrFixture.writeV2Encoded(new File(tmp.getRoot(), "blosc.zarr"), SHAPE, CHUNKS, 'C',
			"{\"id\": \"blosc\", \"cname\": \"zlib\", \"clevel\": 1, \"shuffle\": 0, \"blocksize\": 0}", ZYX,
			ZlibReadTest::bloscZlib), SHAPE, "zyx");
	}

	@Test
	public void gzipZarrV3() throws Exception {
		assertZarr(ZarrFixture.writeV3Encoded(new File(tmp.getRoot(), "v3.zarr"), SHAPE, CHUNKS,
			"{\"name\": \"gzip\", \"configuration\": {\"level\": 1}}", new String[] { "z", "y", "x" }, ZlibReadTest::gzip),
			SHAPE, "zyx");
	}

	/** dir, an array of the given shape whose axes are order, read through PRZ: every pixel as the fixture stored it. */
	private static void assertZarr(File dir, long[] shape, String order) throws Exception {
		int[] axes = ZarrAxisOrder.roles(order);
		ImagePlus imp = new PRZ(dir.getPath(), false).getImp();
		assertNotNull("no image", imp);
		assertEquals("width", shape[axes[0]], imp.getWidth());
		assertEquals("height", shape[axes[1]], imp.getHeight());
		assertEquals("slices", shape[axes[2]], imp.getStackSize());
		for (int z = 0; z < shape[axes[2]]; z++)
			assertArrayEquals("z" + z, ZarrFixture.plane(shape, axes, 0, z, 0), (short[]) imp.getStack().getPixels(z + 1));
	}

	/** b as one gzip member (RFC 1952), at Java's default level. */
	static byte[] gzip(byte[] b) {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		try (OutputStream g = new GZIPOutputStream(out)) {
			g.write(b);
		}
		catch (IOException e) {
			throw new UncheckedIOException(e);
		}
		return out.toByteArray();
	}

	/** b as two gzip members, its first half and the rest. */
	static byte[] gzipMembers(byte[] b) {
		byte[] first = gzip(Arrays.copyOf(b, b.length / 2)), rest = gzip(Arrays.copyOfRange(b, b.length / 2, b.length));
		byte[] both = Arrays.copyOf(first, first.length + rest.length);
		System.arraycopy(rest, 0, both, first.length, rest.length);
		return both;
	}

	/** b as one zlib stream (RFC 1950), at level 1. */
	static byte[] zlib(byte[] b) {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		Deflater d = new Deflater(1);
		try (OutputStream z = new DeflaterOutputStream(out, d)) {
			z.write(b);
		}
		catch (IOException e) {
			throw new UncheckedIOException(e);
		}
		finally {
			d.end();
		}
		return out.toByteArray();
	}

	/**
	 * b as a blosc chunk of the blosc 1 format (16-byte header) as c-blosc
	 * writes it with the zlib codec: no shuffle, one block of all of b, kept
	 * in one stream (not split by byte), which holds b as one zlib stream.
	 */
	static byte[] bloscZlib(byte[] b) {
		byte[] z = zlib(b);
		// A stream as long as its block is taken as stored, not decoded
		if (z.length >= b.length) throw new IllegalArgumentException("the chunk does not compress");
		final int header = 16, starts = 4, size = header + starts + 4 + z.length;
		ByteBuffer c = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN);
		c.put((byte) 2);                         // the blosc 1 format, version 2
		c.put((byte) 1);                         // the codec's format version
		c.put((byte) (3 << 5 | 0x10));           // the zlib codec (3), streams not split; no shuffle
		c.put((byte) 2);                         // the type size: uint16
		c.putInt(b.length);                      // bytes decoded
		c.putInt(b.length);                      // the block size: one block
		c.putInt(size);                          // bytes in the chunk
		c.putInt(header + starts);               // where the block starts
		c.putInt(z.length).put(z);               // its one stream: its size, then its bytes
		return c.array();
	}
}
