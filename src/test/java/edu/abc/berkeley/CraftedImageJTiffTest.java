package edu.abc.berkeley;

import static edu.abc.berkeley.ParallelReadNative.TIFF_DATA_OFFSET;
import static edu.abc.berkeley.ParallelReadNative.TIFF_IMAGEJ;
import static edu.abc.berkeley.ParallelReadNative.TIFF_SLICES;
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
import java.lang.reflect.Method;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;

import org.junit.After;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import edu.abc.berkeley.TiffFixture.Layout;
import ij.IJ;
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
	 * (one being written, of its header alone) stops the folder from opening
	 * in memory, as any file that cannot be read does, naming the file; a
	 * virtual stack skips it, with a line in the Log; and a filter that leaves
	 * it out opens the rest. The opener's first look at the folder, for the
	 * images' size, passes it by wherever the listing puts it: here first.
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
		java.nio.file.Files.write(new File(dir, "z_writing.tif").toPath(), TiffFixture.directories(l));
		String m = failure("a folder with a file that holds no whole slice", () -> openWritingFirst(dir, ""));
		assertTrue(m, m.contains("z_writing.tif holds no whole slice of its 4"));
		assertFalse("ImageJ's errors still go to the Log", IJ.redirectingErrorMessages());
		final ImagePlus[] opened = new ImagePlus[1];
		List<String> log = logged(() -> opened[0] = openWritingFirst(dir, "virtual"));
		assertEquals("as a virtual stack: planes", 8, opened[0].getStackSize());
		assertTrue("as a virtual stack: the Log holds " + log,
			log.contains("z_writing.tif: opened 0 of 4 slices; the file ends early (is it damaged or still being written?)"));
		for (String options : new String[] { "filter=a", "virtual filter=a" }) {
			ImagePlus imp = openWritingFirst(dir, options);
			assertNotNull(options + ": did not open", imp);
			assertEquals(options + ": planes", 4, imp.getStackSize());
			for (int z = 0; z < 4; z++)
				assertArrayEquals(options + ": plane " + z, (short[]) TiffFixture.plane(l, z), (short[]) imp.getStack().getPixels(z + 1));
		}
	}

	/**
	 * A single plane saved by ImageJ, as IJ.saveAsTiff saves a 2D image (one
	 * directory and an ImageJ description without images=), and one whose
	 * description says images=1: one slice, no data offset asked for (-1, so
	 * no further open of the file), and it opens. Cut short, it fails as its
	 * plane is read, as in 1.6.3.
	 */
	@Test
	public void singlePlane() throws Exception {
		File saved = new File(tmp.getRoot(), "saved.tif");
		ImagePlus ramp = IJ.createImage("plane", "16-bit ramp", 64, 48, 1);
		assertTrue("ImageJ saved it", IJ.saveAsTiff(ramp, saved.getPath()));
		Layout one = new Layout(16, 1, 1).size(64, 64, 1);
		String fixture = write(one);
		Object[][] planes = { { saved.getPath(), ramp.getProcessor().getPixels() }, { fixture, TiffFixture.plane(one, 0) } };
		for (Object[] p : planes) {
			String path = (String) p[0];
			long[] info = new ParallelReadNative().getTiffInfo(path);
			assertEquals(path + ": an ImageJ file", 1, info[TIFF_IMAGEJ]);
			assertEquals(path + ": slices", 1, info[TIFF_SLICES]);
			assertEquals(path + ": the data offset", -1, info[TIFF_DATA_OFFSET]);
			ImagePlus imp = new PRT(path, false).getImp();
			assertEquals(path + ": planes", 1, imp.getStackSize());
			assertArrayEquals(path + ": pixels", (short[]) p[1], (short[]) imp.getProcessor().getPixels());
		}
		cut(fixture, new File(fixture).length() - 100);
		assertEquals("cut short: slices", 1, TiffImage.open(fixture).slices);
		String m = failure("cut short: PRT", () -> new PRT(fixture, false));
		assertTrue(m, m.contains("damaged"));
		goodStackReads();
	}

	/**
	 * An ImageJ hyperstack of 2 channels and 5 slices cut to 7 of its 10
	 * planes: the 7 open as a plain stack (1 channel, 7 slices, 1 frame), as
	 * ImageJ opens it; whole, it opens as 2 channels of 5 slices.
	 */
	@Test
	public void hyperstackCutShort() throws Exception {
		Layout l = new Layout(16, 1, 1).size(64, 64, 10).hyperstack(2);
		String path = write(l);
		ImagePlus whole = new PRT(path, false).getImp();
		assertEquals("whole: channels", 2, whole.getNChannels());
		assertEquals("whole: slices", 5, whole.getNSlices());
		cut(path, TiffFixture.directories(l).length + 7 * l.sliceBytes() + 100);
		opensHeld(l.toString(), path, l, 7, 10);
		for (boolean virtual : new boolean[] { false, true }) {
			if (virtual) System.setProperty(FORCE_VIRTUAL, "true");
			ImagePlus imp;
			try {
				imp = new PRT(path, false).getImp();
			}
			finally {
				System.clearProperty(FORCE_VIRTUAL);
			}
			String what = virtual ? "virtual: " : "in memory: ";
			assertEquals(what + "channels", 1, imp.getNChannels());
			assertEquals(what + "slices", 7, imp.getNSlices());
			assertEquals(what + "frames", 1, imp.getNFrames());
		}
		goodStackReads();
	}

	/**
	 * Strip offsets of the other integer types libtiff takes, BYTE, SSHORT and
	 * SLONG8 (which cpp-tiff's reader reads): the data offset is found, so a
	 * stack of 20 slices cut to 12 whole ones and a part opens 12, as with
	 * SHORT, LONG and SLONG, not 13 counted from the start of the file.
	 */
	@Test
	public void otherOffsetTypes() throws Exception {
		Layout[] layouts = {
			new Layout(16, 1, 1).size(64, 64, 20).strips(0, 1),
			new Layout(16, 1, 1).size(64, 64, 20).strips(0, 8),
			new Layout(16, 1, 1).size(64, 64, 20).bigTiff(true, 17),
		};
		for (Layout l : layouts) {
			final long start = TiffFixture.directories(l).length, slice = l.sliceBytes();
			String path = write(l);
			cut(path, start + 12 * slice + 100);
			assertEquals(l + ": the data offset", start, new ParallelReadNative().getTiffInfo(path)[TIFF_DATA_OFFSET]);
			assertEquals(l + ": slices held", 12, TiffImage.open(path).slices);
			opensHeld(l.toString(), path, l, 12, 20);
		}
		goodStackReads();
	}

	/**
	 * The script API's read with no destination of a plane of 2^32 + 2^16
	 * pixels (a TIFF of a few KB that claims 65,536 x 65,537 8-bit pixels): it
	 * fails at once, before anything is read or allocated. A Java array cannot
	 * hold the plane, and its length cast to 32 bits was 65,536, an array the
	 * natives would have written past.
	 */
	@Test(timeout = 30_000)
	public void planeTooLargeForAJavaArray() throws Exception {
		Layout l = new Layout(8, 1, 1).size(65536, 65537, 1).oneBlock(false).strips(1024, 4);
		File f = new File(tmp.getRoot(), "wide.tif");
		java.nio.file.Files.write(f.toPath(), TiffFixture.directories(l));
		long[] info = new ParallelReadNative().getTiffInfo(f.getPath());
		assertEquals("width", 65536, info[ParallelReadNative.TIFF_WIDTH]);
		assertEquals("height", 65537, info[ParallelReadNative.TIFF_HEIGHT]);
		String m = failure("the read", () -> new ParallelReadNative().parallelReadTiffUINT8(f.getPath(), info, 0, 1, null));
		assertTrue(m, m.contains("more pixels in a plane, than a Java array can hold"));
		goodStackReads();
	}

	/**
	 * A folder whose every TIFF the opener cannot open fails with why the
	 * first one cannot be opened, not with ImageJ's message that the folder
	 * holds no images: one of files being written, of their headers alone, and
	 * one of a file named .tif that is no TIFF.
	 */
	@Test
	public void folderOfNoTiffThatOpens() throws Exception {
		Layout l = new Layout(16, 1, 1).size(64, 64, 4);
		File writing = tmp.newFolder("writing");
		for (String name : new String[] { "a_writing.tif", "b_writing.tif" })
			java.nio.file.Files.write(new File(writing, name).toPath(), TiffFixture.directories(l));
		for (String options : new String[] { "", "virtual" }) {
			String m = failure("a folder of files being written, " + options, () -> ParallelFolderOpener.open(writing.getPath(), options, null));
			assertTrue(m, m.matches("[ab]_writing\\.tif holds no whole slice of its 4 .*"));
			assertFalse(options + ": ImageJ's errors still go to the Log", IJ.redirectingErrorMessages());
		}
		File notTiff = tmp.newFolder("notTiff");
		java.nio.file.Files.write(new File(notTiff, "x.tif").toPath(), "not a TIFF".getBytes("US-ASCII"));
		String m = failure("a folder of a file that is no TIFF", () -> ParallelFolderOpener.open(notTiff.getPath(), "", null));
		assertTrue(m, m.contains("The file cannot be opened as a TIFF"));
		assertFalse("ImageJ's errors still go to the Log", IJ.redirectingErrorMessages());
	}

	/**
	 * A folder opened as a virtual stack, a 64 x 64 stack of 4 slices first,
	 * then a 32 x 32 one: each file's planes are counted from its own size, so
	 * the second adds 4, and the Log has no line about a file that ends early
	 * (counted with the first file's plane size, it held 1 of 4).
	 */
	@Test
	public void virtualFolderOfTwoPlaneSizes() throws Exception {
		File dir = tmp.newFolder("sizes");
		TiffFixture.write(new File(dir, "a.tif"), new Layout(16, 1, 1).size(64, 64, 4));
		TiffFixture.write(new File(dir, "b.tif"), new Layout(16, 1, 1).size(32, 32, 4));
		final ImagePlus[] opened = new ImagePlus[1];
		List<String> log = logged(() -> opened[0] = ParallelFolderOpener.open(dir.getPath(), "virtual", null));
		assertNotNull("did not open", opened[0]);
		assertEquals("planes", 8, opened[0].getStackSize());
		assertTrue("the Log holds " + log, log.stream().noneMatch(s -> s.contains("ends early")));
	}

	/**
	 * A folder of single planes, a 2D time series whose last plane is still
	 * being written (cut short): opening it in memory fails naming that file,
	 * whose read fails without naming it.
	 */
	@Test
	public void folderFailureNamesTheFile() throws Exception {
		File dir = tmp.newFolder("series");
		Layout l = new Layout(16, 1, 1).size(64, 64, 1);
		for (String name : new String[] { "t0.tif", "t1.tif", "t2.tif" }) TiffFixture.write(new File(dir, name), l);
		File last = new File(dir, "t2.tif");
		cut(last.getPath(), last.length() - 100);
		for (String readers : new String[] { "1", "2" }) {
			System.setProperty(FolderPrefetch.READERS_PROPERTY, readers);
			try {
				ParallelFolderOpener.open(dir.getPath(), "", null);
				fail(readers + " reader(s): opened");
			}
			catch (RuntimeException e) {
				assertEquals(readers + " reader(s)", "t2.tif: Parallel TIFF read failed (is the file damaged?)", e.getMessage());
				assertNotNull(readers + " reader(s): the cause", e.getCause());
				assertFalse(readers + " reader(s): ImageJ's errors still go to the Log", IJ.redirectingErrorMessages());
			}
			finally {
				System.clearProperty(FolderPrefetch.READERS_PROPERTY);
			}
		}
	}

	/**
	 * The folder opened with options as ParallelFolderOpener.open opens it,
	 * but with the file being written (z_writing.tif) first in the folder's
	 * listing, which the opener looks at in the file system's order.
	 */
	private static ImagePlus openWritingFirst(File dir, String options) {
		ParallelFolderOpener opener = new ParallelFolderOpener() {
			@Override
			public String[] trimFileList(String[] raw) {
				String[] list = super.trimFileList(raw);
				for (int i = 0; i < list.length; i++)
					if (list[i].equals("z_writing.tif")) {
						list[i] = list[0];
						list[0] = "z_writing.tif";
					}
				return list;
			}
		};
		try {
			Method setOptions = ParallelFolderOpener.class.getDeclaredMethod("setOptions", String.class);
			setOptions.setAccessible(true);
			setOptions.invoke(opener, options);
		}
		catch (ReflectiveOperationException e) {
			throw new AssertionError(e);
		}
		return opener.openFolder(dir.getPath());
	}
}
