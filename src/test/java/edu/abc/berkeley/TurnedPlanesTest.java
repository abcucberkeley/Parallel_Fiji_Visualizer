package edu.abc.berkeley;

import static org.junit.Assert.assertEquals;

import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Random;

import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * Zarrs whose planes are stored column by column (MATLAB's order), which the
 * natives turn a block of 8 x 8 elements at a time for some types and one by
 * one for the others: every type, in planes of every width and height around
 * the blocks and the tiles they lie in.
 */
public class TurnedPlanesTest {

	@Rule
	public TemporaryFolder tmp = new TemporaryFolder();

	@BeforeClass
	public static void nativesRequired() {
		Natives.required();
	}

	private static final int HEIGHT = 211, WIDTH = 197, PLANES = 3;

	private interface Read {
		Object[] planes(String path, long[] start, long[] end, int[] axes);
	}

	/** A (y, x, z) array of random bytes, in one chunk stored in F order. */
	private byte[] write(File dir, String type, int bytes) throws Exception {
		byte[] data = new byte[HEIGHT * WIDTH * PLANES * bytes];
		new Random(type.hashCode()).nextBytes(data);
		dir.mkdirs();
		String size = "[" + HEIGHT + ", " + WIDTH + ", " + PLANES + "]";
		Files.write(new File(dir, ".zarray").toPath(), ("{\"zarr_format\": 2, \"shape\": " + size + ", \"chunks\": " + size + ", \"dtype\": \"" + type
			+ "\", \"compressor\": null, \"fill_value\": 0, \"order\": \"F\", \"filters\": null}").getBytes(StandardCharsets.UTF_8));
		Files.write(new File(dir, "0.0.0").toPath(), data);
		return data;
	}

	/** The bits of the pixel the stored element at a gives. */
	private static int pixel(ByteBuffer stored, int a, String type) {
		switch (type) {
			case "|u1": return stored.get(a);
			case "|i1": return (byte) (stored.get(a) ^ 0x80);
			case "<u2": return stored.getShort(a);
			case "<i2": return (short) (stored.getShort(a) ^ 0x8000);
			case "<f2": return bits(half(stored.getShort(a)));
			case "<f4": return bits(stored.getFloat(a));
			case "<i4": return bits(stored.getInt(a));
			case "<u4": return bits(stored.getInt(a) & 0xffffffffL);
			case "<i8": return bits(stored.getLong(a));
			default: return bits((float) stored.getDouble(a));
		}
	}

	private static float half(short h) {
		int exponent = h >> 10 & 31, mantissa = h & 1023;
		double v = exponent == 31 ? mantissa != 0 ? Double.NaN : Double.POSITIVE_INFINITY : exponent == 0 ? mantissa * 0x1p-24 : (1024 + mantissa) * Math.pow(2, exponent - 25);
		return (float) (h < 0 ? -v : v);
	}

	private static int bits(float v) {
		return Float.floatToIntBits(v);
	}

	private static int pixel(Object plane, int i) {
		return plane instanceof byte[] ? ((byte[]) plane)[i] : plane instanceof short[] ? ((short[]) plane)[i] : bits(((float[]) plane)[i]);
	}

	private void everySize(String type, int bytes, Read read) throws Exception {
		File dir = new File(tmp.getRoot(), type.substring(1));
		ByteBuffer stored = ByteBuffer.wrap(write(dir, type, bytes)).order(ByteOrder.LITTLE_ENDIAN);
		int[] sides = { 1, 3, 4, 5, 7, 8, 9, 12, 15, 17, 63, 64, 65, 71, 72, 127, 131, 190 };
		int[] axes = ZarrAxisOrder.roles("yxz");
		for (int w : sides)
			for (int h : sides) {
				int x0 = (w * 5 + h) % (WIDTH - w), y0 = (h * 3 + w) % (HEIGHT - h);
				Object[] planes = read.planes(dir.getPath(), new long[] { y0, x0, 0 }, new long[] { y0 + h, x0 + w, PLANES }, axes);
				assertEquals(PLANES, planes.length);
				for (int z = 0; z < PLANES; z++)
					for (int y = 0; y < h; y++)
						for (int x = 0; x < w; x++) {
							int want = pixel(stored, bytes * (y0 + y + HEIGHT * (x0 + x + WIDTH * z)), type), got = pixel(planes[z], y * w + x);
							if (want != got) assertEquals(type + ", " + w + " x " + h + ": x " + x + ", y " + y + ", z " + z, want, got);
						}
			}
	}

	@Test
	public void everyTypeAndSize() throws Exception {
		ParallelReadNative r = new ParallelReadNative();
		everySize("|u1", 1, r::parallelReadZarrUINT8);
		everySize("|i1", 1, r::parallelReadZarrINT8);
		everySize("<u2", 2, r::parallelReadZarrUINT16);
		everySize("<i2", 2, r::parallelReadZarrINT16);
		everySize("<f2", 2, (p, s, e, a) -> r.parallelReadZarrFLOAT16(p, s, e, a, false));
		everySize("<f4", 4, r::parallelReadZarrFLOAT);
		everySize("<i4", 4, r::parallelReadZarrINT32);
		everySize("<u4", 4, r::parallelReadZarrUINT32);
		everySize("<i8", 8, r::parallelReadZarrINT64);
		everySize("<f8", 8, r::parallelReadZarrDOUBLE);
	}
}
