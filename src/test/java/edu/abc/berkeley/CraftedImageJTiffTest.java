package edu.abc.berkeley;

import static edu.abc.berkeley.ParallelReadNative.TIFF_DATA_OFFSET;
import static edu.abc.berkeley.ParallelReadNative.TIFF_IMAGEJ;
import static edu.abc.berkeley.ParallelReadNative.TIFF_SLICES;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.PrintStream;
import java.io.RandomAccessFile;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;

import org.junit.After;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import edu.abc.berkeley.TiffFixture.Layout;
import ij.ImagePlus;
import ij.ImageStack;
import ij.plugin.ParallelFolderOpener;

/**
 * ImageJ stacks whose file ends early or whose description or first strip
 * offset is crafted. Counts that ImageJ cannot show fail with an exception,
 * in memory and as a virtual stack: an images= count whose bytes wrap 64
 * bits, one past 2^31 (cpp-tiff up to 1.8.1 parsed it with strtol, 32 bits on
 * Windows), one of 2^63 or more or negative. So does a file that holds no
 * whole slice, such as one whose image data starts past its end. A stack cut
 * short, or whose count is larger than its file holds, opens the slices the
 * file holds whole, as ImageJ opens it, with a line in the Log; so does a
 * folder of such files. None reads other bytes, allocates for the count, or
 * crashes the JVM, and a good stack reads correctly afterwards. Each is tried
 * both ways the natives read ImageJ stacks: their own reader (strip offsets
 * of type LONG or LONG8) and cpp-tiff's (type SLONG, which the natives'
 * reader does not follow).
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

	/** What run printed to the Log (IJ.log prints to System.out without ImageJ's window). */
	private static List<String> logged(Runnable run) {
		PrintStream out = System.out;
		ByteArrayOutputStream lines = new ByteArrayOutputStream();
		System.setOut(new PrintStream(lines, true));
		try {
			run.run();
		}
		finally {
			System.setOut(out);
		}
		List<String> logged = new ArrayList<String>();
		for (String line : lines.toString().split("\\R")) if (!line.isEmpty()) logged.add(line);
		return logged;
	}

	/**
	 * The file at path opens, in memory and as a virtual stack, to the first
	 * held of l's slices, with one line in the Log when held is fewer than
	 * claimed.
	 */
	private static void opensHeld(String what, String path, Layout l, int held, long claimed) {
		for (boolean virtual : new boolean[] { false, true }) {
			final String how = what + (virtual ? ", virtual" : ", in memory");
			final ImagePlus[] imp = new ImagePlus[1];
			if (virtual) System.setProperty(FORCE_VIRTUAL, "true");
			List<String> log;
			try {
				log = logged(() -> imp[0] = new PRT(path, false).getImp());
			}
			finally {
				System.clearProperty(FORCE_VIRTUAL);
			}
			assertEquals(how + ": planes", held, imp[0].getStackSize());
			for (int n = 0; n < held; n++)
				assertArrayEquals(how + ": plane " + n, (short[]) TiffFixture.plane(l, n), (short[]) imp[0].getStack().getPixels(n + 1));
			String line = new File(path).getName() + ": opened " + held + " of " + claimed + " slices; the file ends early (is it damaged or still being written?)";
			assertTrue(how + ": the Log holds " + log, held < claimed ? log.contains(line) : log.stream().noneMatch(s -> s.contains("ends early")));
		}
	}

	/** Cuts the file at path to bytes long. */
	private static void cut(String path, long bytes) throws IOException {
		try (RandomAccessFile f = new RandomAccessFile(path, "rw")) {
			f.setLength(bytes);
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
	 * A count larger than the file holds (two slices of 1,000): the two open,
	 * in memory and as a virtual stack, with a line in the Log. The natives
	 * still refuse reads of the slices it lacks.
	 */
	@Test
	public void sliceCountLargerThanTheFile() throws Exception {
		for (int type : OFFSET_TYPES) {
			Layout l = new Layout(16, 1, 1).size(13, 7, 2).strips(0, type).images("1000");
			String path = write(l);
			TiffImage tiff = TiffImage.open(path);
			assertEquals("slices claimed", 1000, tiff.claimedSlices);
			assertEquals("slices held", 2, tiff.slices);
			Object[] two = tiff.read(0, 2);
			for (int n = 0; n < 2; n++) assertArrayEquals(l + ": plane " + n, (short[]) TiffFixture.plane(l, n), (short[]) two[n]);
			opensHeld(l.toString(), path, l, 2, 1000);
			long[] info = new ParallelReadNative().getTiffInfo(path);
			for (long[] range : new long[][] { { 0, 1000 }, { 2, 3 }, { 999, 1000 } }) {
				String m = failure(l + ": read planes " + range[0] + "-" + range[1],
					() -> new ParallelReadNative().parallelReadTiffUINT16(path, info, range[0], range[1], null));
				assertTrue(m, m.contains("damaged"));
			}
		}
		goodStackReads();
	}

	/**
	 * A stack cut short, as an interrupted copy or save leaves it, or as it is
	 * while being written: 20 slices of 8 KiB cut to 12.5 slices open 12, and
	 * cut 100 bytes short 19, in memory and as a virtual stack, with a line in
	 * the Log. The data offset counts: a file short by less than its header
	 * and directory opens one slice fewer too. Before 1.6.4 such a stack
	 * failed to open in memory; as a virtual stack it opened all 20 planes.
	 */
	@Test
	public void stackCutShort() throws Exception {
		for (int type : OFFSET_TYPES) {
			Layout l = new Layout(16, 1, 1).size(64, 64, 20).strips(0, type);
			final long start = TiffFixture.directories(l).length, slice = l.sliceBytes();
			assertTrue("the header is shorter than a slice", start < slice);
			long[][] cuts = { { start + 12 * slice + slice / 2, 12 }, { start + 20 * slice - 100, 19 }, { 20 * slice, 19 }, { start + 20 * slice, 20 } };
			for (long[] c : cuts) {
				String path = write(l);
				cut(path, c[0]);
				assertEquals(l + ", the data offset", start, new ParallelReadNative().getTiffInfo(path)[TIFF_DATA_OFFSET]);
				TiffImage tiff = TiffImage.open(path);
				assertEquals(l + ", cut to " + c[0] + " bytes: slices held", c[1], tiff.slices);
				opensHeld(l + ", cut to " + c[0] + " bytes", path, l, (int) c[1], 20);
			}
		}
		goodStackReads();
	}

	/**
	 * A crafted count within what ImageJ can show (2^31 - 1 slices of one
	 * channel), of which the file holds 3: the 3 open, and nothing is
	 * allocated for the count.
	 */
	@Test(timeout = 120_000)
	public void craftedCountWithinTheLimit() throws Exception {
		for (int type : OFFSET_TYPES) {
			Layout l = new Layout(16, 1, 1).size(64, 64, 3).strips(0, type).images(String.valueOf(Integer.MAX_VALUE));
			String path = write(l);
			assertEquals("slices held", 3, TiffImage.open(path).slices);
			opensHeld(l.toString(), path, l, 3, Integer.MAX_VALUE);
		}
		goodStackReads();
	}

	/**
	 * A file that holds no whole slice, whatever its count, is refused with the
	 * count and the file's size: one cut inside its first slice, and one that
	 * claims slices larger than the file (8,000 x 8,000 slices of 128 MB in a
	 * file of a few KB).
	 */
	@Test
	public void noWholeSlice() throws Exception {
		for (int type : OFFSET_TYPES) {
			Layout l = new Layout(16, 1, 1).size(64, 64, 3).strips(0, type);
			String path = write(l);
			final long bytes = TiffFixture.directories(l).length + l.sliceBytes() - 1;
			cut(path, bytes);
			openFails("a file cut inside its first slice, offsets of type " + type, path, true, "holds no whole slice of its 3");
			assertTrue(failure("TiffImage.open", () -> TiffImage.open(path)).contains("the file is " + bytes + " bytes"));
		}
		Layout big = new Layout(16, 1, 1).size(8000, 8000, 2);
		File f = new File(tmp.getRoot(), "big.tif");
		java.nio.file.Files.write(f.toPath(), TiffFixture.directories(big));
		openFails("slices larger than the file", f.getPath(), true, "holds no whole slice of its 2");
		goodStackReads();
	}

	/**
	 * Image data that starts past the end of the file, as a BigTIFF's first
	 * strip offset (LONG8) far beyond it, or near 2^64, where the end of the
	 * data wrapped to a place inside the file. The file holds as many bytes
	 * as the slices, so only the offset is wrong: the file holds no whole
	 * slice from there, and nothing reads.
	 */
	@Test
	public void dataPastTheEnd() throws Exception {
		for (long offset : new long[] { 1L << 40, Long.MAX_VALUE - 100, -256, -1 }) {
			Layout l = new Layout(16, 1, 1).size(13, 7, 2).bigTiff(true, 16).firstOffset(offset);
			String path = write(l);
			String what = "a first strip at " + Long.toUnsignedString(offset);
			long[] info = new ParallelReadNative().getTiffInfo(path);
			assertEquals(what + ": the data offset", offset < 0 ? Long.MAX_VALUE : offset, info[TIFF_DATA_OFFSET]);
			openFails(what, path, true, "holds no whole slice of its 2");
			for (long[] range : new long[][] { { 0, 2 }, { 1, 2 } }) {
				String m = failure(what + ": read planes " + range[0] + "-" + range[1],
					() -> new ParallelReadNative().parallelReadTiffUINT16(path, info, range[0], range[1], null));
				assertTrue(m, m.contains("damaged"));
			}
		}
		goodStackReads();
	}

	/**
	 * The script API's whole-file reads with no destination, on a stack of
	 * one slice that claims 2^32 + 1: they fail at once. Up to 1.6.4's first
	 * build the natives made an array of 1 for the count (cast to 32 bits)
	 * and then 2^32 + 1 planes, which ran for hours.
	 */
	@Test(timeout = 60_000)
	public void scriptReadOfAHugeCountFailsFast() throws Exception {
		final String count = Long.toString((1L << 32) + 1);
		for (int type : OFFSET_TYPES) {
			String signed = write(new Layout(16, 2, 1).size(64, 64, 1).strips(0, type).images(count));
			String unsigned = write(new Layout(16, 1, 1).size(64, 64, 1).strips(0, type).images(count));
			String rgb = write(new Layout(8, 1, 3).size(64, 64, 1).strips(0, type).images(count));
			failure("INT16, offsets of type " + type, () -> new ParallelReadNative().parallelReadTiffINT16(signed, (short[][]) null));
			failure("UINT16, offsets of type " + type, () -> new ParallelReadNative().parallelReadTiffUINT16(unsigned, (short[][]) null));
			long[] info = new ParallelReadNative().getTiffInfo(rgb);
			failure("RGB8, offsets of type " + type, () -> new ParallelReadNative().parallelReadTiffRGB8(rgb, info, 0, info[TIFF_SLICES], null));
		}
		goodStackReads();
	}

	/**
	 * A folder of ImageJ stacks, one whole, one cut short and one whose count
	 * (2^31 - 1) is crafted: each adds the slices it holds, read ahead or not,
	 * and as a virtual stack too (where ImageJ's own reading of the count made
	 * an entry for each slice it claims). A file that holds no whole slice
	 * stops the folder from opening, as any file that cannot be read does;
	 * as a virtual stack only when it is the first file the opener looks at,
	 * and otherwise it is skipped.
	 */
	@Test(timeout = 120_000)
	public void folderOfStacksThatEndEarly() throws Exception {
		File dir = tmp.newFolder("folder");
		Layout l = new Layout(16, 1, 1).size(64, 64, 4);
		final long start = TiffFixture.directories(l).length, slice = l.sliceBytes();
		TiffFixture.write(new File(dir, "a.tif"), l);
		cut(TiffFixture.write(new File(dir, "b.tif"), l).getPath(), start + 2 * slice + slice / 2);
		Layout crafted = new Layout(16, 1, 1).size(64, 64, 2).images(String.valueOf(Integer.MAX_VALUE));
		TiffFixture.write(new File(dir, "c.tif"), crafted);
		final int[] from = { 4, 2, 2 }; // the planes of each file
		for (String options : new String[] { "", "virtual" }) {
			for (String readers : new String[] { "1", "2" }) {
				System.setProperty(FolderPrefetch.READERS_PROPERTY, readers);
				ImagePlus imp;
				List<String> log;
				try {
					final ImagePlus[] opened = new ImagePlus[1];
					log = logged(() -> opened[0] = ParallelFolderOpener.open(dir.getPath(), options, null));
					imp = opened[0];
				}
				finally {
					System.clearProperty(FolderPrefetch.READERS_PROPERTY);
				}
				String what = "options \"" + options + "\", " + readers + " reader(s)";
				assertNotNull(what + ": did not open", imp);
				ImageStack stack = imp.getStack();
				assertEquals(what + ": planes", 8, stack.getSize());
				int n = 1;
				for (int file = 0; file < 3; file++)
					for (int z = 0; z < from[file]; z++, n++)
						assertArrayEquals(what + ": file " + file + ", plane " + z, (short[]) TiffFixture.plane(file == 2 ? crafted : l, z), (short[]) stack.getPixels(n));
				assertEquals(what + ": the Log holds " + log, 1, log.stream().filter(s -> s.startsWith("b.tif: opened 2 of 4 slices")).count());
				assertEquals(what + ": the Log holds " + log, 1, log.stream().filter(s -> s.startsWith("c.tif: opened 2 of " + Integer.MAX_VALUE + " slices")).count());
			}
		}
		// A file that holds no whole slice
		cut(TiffFixture.write(new File(dir, "d.tif"), l).getPath(), start + slice - 1);
		String m = failure("a folder with a file that holds no whole slice", () -> ParallelFolderOpener.open(dir.getPath(), "", null));
		assertTrue(m, m.contains("d.tif holds no whole slice"));
		// As a virtual stack it is skipped, unless it is the file the opener
		// looks at first (the folder's listing, in the file system's order)
		try {
			ImagePlus imp = ParallelFolderOpener.open(dir.getPath(), "virtual", null);
			assertEquals("as a virtual stack: planes", 8, imp.getStackSize());
		}
		catch (IllegalArgumentException e) {
			assertTrue(e.getMessage(), e.getMessage().contains("d.tif holds no whole slice"));
		}
	}
}
