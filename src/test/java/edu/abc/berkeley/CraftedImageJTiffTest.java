package edu.abc.berkeley;

import static edu.abc.berkeley.ParallelReadNative.TIFF_IMAGEJ;
import static edu.abc.berkeley.ParallelReadNative.TIFF_SLICES;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.File;
import java.io.IOException;
import java.nio.ByteOrder;

import org.junit.After;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import edu.abc.berkeley.TiffFixture.Layout;
import ij.ImagePlus;

/**
 * ImageJ stacks whose description or first strip offset is crafted: an
 * images= count whose bytes wrap 64 bits, one past 2^31 (cpp-tiff up to
 * 1.8.1 parsed it with strtol, 32 bits on Windows), one of 2^63 or more or
 * negative, one larger than the file holds, and image data that starts past
 * the end of the file. Each fails with an exception, in memory and as a
 * virtual stack, rather than reading other bytes, allocating for the count,
 * or crashing the JVM; and a good stack reads correctly afterwards. Each is
 * tried both ways the natives read ImageJ stacks: their own reader (strip
 * offsets of type LONG or LONG8) and cpp-tiff's (type SLONG, which the
 * natives' reader does not follow).
 */
public class CraftedImageJTiffTest {

	private static final String FORCE_VIRTUAL = "pfv.forceVirtual";
	/** Strip offsets the natives' own reader follows, and one it leaves to cpp-tiff */
	private static final int[] OFFSET_TYPES = { 4, 9 };

	@Rule
	public TemporaryFolder tmp = new TemporaryFolder();

	private int files;

	@BeforeClass
	public static void nativesRequired() {
		Natives.required();
	}

	@After
	public void notVirtual() {
		System.clearProperty(FORCE_VIRTUAL);
	}

	private String write(Layout l) throws IOException {
		return TiffFixture.write(new File(tmp.getRoot(), "crafted" + files++ + ".tif"), l).getPath();
	}

	/** One slice of 64 x 64 16-bit pixels (8 KiB) in one block, its description claiming images. */
	private String claiming(String images, int offsetType) throws IOException {
		return write(new Layout(16, 1, 1).size(64, 64, 1).strips(0, offsetType).images(images));
	}

	/** The message of what task throws; fails if it returns. */
	private static String failure(String what, Runnable task) {
		try {
			task.run();
		}
		catch (RuntimeException e) {
			return String.valueOf(e.getMessage());
		}
		fail(what + " did not fail");
		return null;
	}

	/**
	 * Opening path fails, with PRT in memory and as a virtual stack (which
	 * reads its first plane as it opens), and with TiffImage when tiffImageFails.
	 */
	private static void openFails(String what, String path, boolean tiffImageFails, String message) {
		if (tiffImageFails) {
			String m = failure(what + ": TiffImage.open", () -> TiffImage.open(path));
			assertTrue(what + ": " + m, m.contains(message));
		}
		String m = failure(what + ": PRT", () -> new PRT(path, false));
		assertTrue(what + ": " + m, m.contains(message));
		System.setProperty(FORCE_VIRTUAL, "true");
		try {
			m = failure(what + ": PRT as a virtual stack", () -> new PRT(path, false));
			assertTrue(what + " (virtual): " + m, m.contains(message));
		}
		finally {
			System.clearProperty(FORCE_VIRTUAL);
		}
	}

	/** A good stack reads correctly, both ways, in memory and as a virtual stack. */
	private void goodStackReads() throws IOException {
		for (int type : OFFSET_TYPES) {
			for (boolean virtual : new boolean[] { false, true }) {
				Layout l = new Layout(16, 1, 1).size(13, 7, 4).order(ByteOrder.BIG_ENDIAN).strips(0, type);
				String path = write(l);
				if (virtual) System.setProperty(FORCE_VIRTUAL, "true");
				ImagePlus imp;
				try {
					imp = new PRT(path, false).getImp();
				}
				finally {
					System.clearProperty(FORCE_VIRTUAL);
				}
				assertEquals(l + ": planes", 4, imp.getStackSize());
				for (int n = 0; n < 4; n++)
					assertArrayEquals(l + (virtual ? ", virtual" : "") + ": plane " + n, (short[]) TiffFixture.plane(l, n), (short[]) imp.getStack().getPixels(n + 1));
			}
		}
	}

	/**
	 * images=2^51 + 1 slices of 8 KiB: 2^64 + 8 KiB bytes, which wrap to one
	 * slice's. cpp-tiff 1.8.1 allocated that when it allocated the output
	 * itself (PFV's reads give it planes of the slices asked for), and a read
	 * of the last slices found them inside the file. The count is read as it
	 * is; the image does not open, nor do its last slices read.
	 */
	@Test
	public void sliceCountWhoseBytesWrap() throws Exception {
		final long count = (1L << 51) + 1;
		for (int type : OFFSET_TYPES) {
			String path = claiming(Long.toString(count), type);
			long[] info = new ParallelReadNative().getTiffInfo(path);
			assertEquals("an ImageJ stack", 1, info[TIFF_IMAGEJ]);
			assertEquals("the images= count", count, info[TIFF_SLICES]);
			openFails("images=" + count + ", offsets of type " + type, path, true, "more planes than ImageJ can show");
			// The natives, asked for the last slice directly (TiffImage refuses the count): its end, 2^64 + 8 KiB
			// bytes on, wrapped to the end of the first slice
			String m = failure("type " + type + ": the natives' read of the last slice",
				() -> new ParallelReadNative().parallelReadTiffUINT16(path, info, count - 1, count, null));
			assertTrue(m, m.contains("damaged"));
		}
		goodStackReads();
	}

	/**
	 * images= past 2^31 is read as it is on every system (cpp-tiff 1.8.1 held
	 * it to 2^31 - 1 on Windows), and no image opens: it has more planes than
	 * ImageJ shows.
	 */
	@Test
	public void sliceCountsPast2To31() throws Exception {
		for (long count : new long[] { (1L << 31) + 5, (1L << 32) + 1, 1L << 40 }) {
			for (int type : OFFSET_TYPES) {
				String path = claiming(Long.toString(count), type);
				assertEquals("the images= count", count, new ParallelReadNative().getTiffInfo(path)[TIFF_SLICES]);
				openFails("images=" + count + ", offsets of type " + type, path, true, "more planes than ImageJ can show");
			}
		}
		goodStackReads();
	}

	/**
	 * images= of 2^63 or more, or negative, which a long holds as a negative
	 * number: read as an unsigned 64-bit count (strtoull), and refused.
	 */
	@Test
	public void sliceCountsOf2To63OrMore() throws Exception {
		String[][] counts = {
			{ "9223372036854775808", "9223372036854775808" },     // 2^63
			{ "18446744073709551615", "18446744073709551615" },   // 2^64 - 1
			{ "-1", "18446744073709551615" },
		};
		for (String[] c : counts) {
			for (int type : OFFSET_TYPES) {
				String path = claiming(c[0], type);
				assertEquals("images=" + c[0], c[1], Long.toUnsignedString(new ParallelReadNative().getTiffInfo(path)[TIFF_SLICES]));
				openFails("images=" + c[0] + ", offsets of type " + type, path, true, "more planes than ImageJ can show");
			}
		}
		goodStackReads();
	}

	/**
	 * A count larger than the file holds (two slices of 1,000): no image
	 * opens, in memory or as a virtual stack (whose planes the count would
	 * set). The slices the file holds still read, and the others fail.
	 */
	@Test
	public void sliceCountLargerThanTheFile() throws Exception {
		for (int type : OFFSET_TYPES) {
			Layout l = new Layout(16, 1, 1).size(13, 7, 2).strips(0, type).images("1000");
			String path = write(l);
			openFails("images=1000 in a file of 2, offsets of type " + type, path, false, "ends before its image data does");
			TiffImage tiff = TiffImage.open(path);
			assertEquals("slices", 1000, tiff.slices);
			Object[] two = tiff.read(0, 2);
			for (int n = 0; n < 2; n++) assertArrayEquals(l + ": plane " + n, (short[]) TiffFixture.plane(l, n), (short[]) two[n]);
			for (long[] range : new long[][] { { 0, 1000 }, { 2, 3 }, { 999, 1000 } }) {
				String m = failure(l + ": read planes " + range[0] + "-" + range[1], () -> tiff.read(range[0], range[1]));
				assertTrue(m, m.contains("damaged"));
			}
		}
		goodStackReads();
	}

	/**
	 * Image data that starts past the end of the file, as a BigTIFF's first
	 * strip offset (LONG8) far beyond it, or near 2^64, where the end of the
	 * data wrapped to a place inside the file. The file holds as many bytes
	 * as the slices, so only the offset is wrong; nothing reads.
	 */
	@Test
	public void dataPastTheEnd() throws Exception {
		for (long offset : new long[] { 1L << 40, Long.MAX_VALUE - 100, -256, -1 }) {
			Layout l = new Layout(16, 1, 1).size(13, 7, 2).bigTiff(true, 16).firstOffset(offset);
			String path = write(l);
			String what = "a first strip at " + Long.toUnsignedString(offset);
			openFails(what, path, false, "damaged");
			TiffImage tiff = TiffImage.open(path);
			for (long[] range : new long[][] { { 0, 2 }, { 1, 2 } }) {
				String m = failure(what + ": read planes " + range[0] + "-" + range[1], () -> tiff.read(range[0], range[1]));
				assertTrue(m, m.contains("damaged"));
			}
		}
		goodStackReads();
	}
}
