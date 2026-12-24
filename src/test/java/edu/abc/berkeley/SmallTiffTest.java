package edu.abc.berkeley;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.awt.Color;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.PrintStream;
import java.io.RandomAccessFile;
import java.lang.reflect.Array;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Random;
import java.util.TreeMap;
import java.util.zip.Deflater;

import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import ij.IJ;
import ij.ImagePlus;
import ij.io.FileInfo;
import ij.io.FileSaver;
import ij.measure.Calibration;
import ij.process.ImageProcessor;
import ij.process.LUT;

/**
 * Small, plain TIFFs are read through one open of the file ({@link SmallTiff})
 * and give in every way what they give read by cpp-tiff, as every other file
 * still is; and no file stays open.
 */
public class SmallTiffTest {

	@Rule
	public TemporaryFolder tmp = new TemporaryFolder();

	@Before
	public void natives() {
		Natives.required();
	}

	/**
	 * The planes of earlier tests are collected first. They may fill the heap (the tests' has 512 MB),
	 * and a file is then rightly opened anew after a collection, and what is counted shrinks as they go.
	 */
	@Before
	public void withoutOthersPlanes() throws Exception {
		for (int k = 0; k < 100 && HeapFit.tracked() > 0; k++) {
			HeapFit.collect();
			Thread.sleep(10);
		}
		assertEquals("planes of earlier tests", 0, HeapFit.tracked());
	}

	@After
	public void after() {
		SmallTiff.offForTests = false;
		PRT.readsForTests = null;
		PRT.closedForTests = null;
		SmallTiff.opensForTests = null;
		HeapFit.gcForTests = null;
		HeapFit.heapForTests = -1;
	}

	// --- A TIFF of any entries ---

	/** The entries of a directory: tag, type and values, those that do not fit in the entry behind the directory. */
	private static final class Tiff {
		final ByteOrder order;
		final int w, h, bits;
		/** The strips' rows, and the order they are stored in (null: one after another). */
		int rows;
		int[] stored;
		byte[] compressed;
		final TreeMap<Integer, Object[]> entries = new TreeMap<Integer, Object[]>();
		byte[] description;
		boolean second;

		Tiff(ByteOrder order, int w, int h, int bits, int rows) {
			this.order = order;
			this.w = w;
			this.h = h;
			this.bits = bits;
			this.rows = rows;
			set(256, 4, w).set(257, 4, h).set(258, 3, bits).set(259, 3, 1).set(262, 3, 1).set(277, 3, 1).set(278, 4, rows);
		}

		Tiff set(int tag, int type, long... values) {
			entries.put(tag, new Object[] { type, values });
			return this;
		}

		Tiff without(int tag) {
			entries.remove(tag);
			return this;
		}

		Tiff text(int tag, String s) {
			byte[] b = (s + "\0").getBytes(StandardCharsets.ISO_8859_1);
			long[] v = new long[b.length];
			for (int i = 0; i < v.length; i++) v[i] = b[i];
			return set(tag, 2, v);
		}

		private static int bytes(int type) {
			return type == 3 || type == 8 ? 2 : type == 4 || type == 9 || type == 11 ? 4 : type == 5 || type == 10 || type == 12 ? 8 : 1;
		}

		private static void put(ByteBuffer b, int type, long v) {
			if (bytes(type) == 1) b.put((byte) v);
			else if (bytes(type) == 2) b.putShort((short) v);
			else if (bytes(type) == 4) b.putInt((int) v);
			else b.putLong(v);
		}

		/** The file: the pixels first, then the directory. */
		byte[] bytes() {
			int rowBytes = w * bits / 8, strips = (h + rows - 1) / rows;
			ByteBuffer pixels = ByteBuffer.allocate(rowBytes * h).order(order);
			for (int i = 0; i < w * h; i++) put(pixels, bits == 8 ? 1 : bits == 16 ? 3 : 4, i * 37L + 5);
			byte[] data = compressed != null ? compressed : pixels.array();
			long[] offsets = new long[strips], counts = new long[strips];
			if (compressed != null) {
				offsets[0] = 8;
				counts[0] = data.length;
			}
			else {
				byte[] moved = new byte[data.length];
				int at = 0;
				for (int k = 0; k < strips; k++) {
					int s = stored == null ? k : stored[k];
					offsets[s] = 8 + at;
					counts[s] = Math.min(rows, h - s * rows) * rowBytes;
					System.arraycopy(data, s * rows * rowBytes, moved, at, (int) counts[s]);
					at += counts[s];
				}
				data = moved;
			}
			if (!entries.containsKey(273)) set(273, 4, offsets);
			if (!entries.containsKey(279)) set(279, 4, counts);
			int n = entries.size(), directory = 8 + data.length + data.length % 2, extra = directory + 2 + 12 * n + 4, size = extra;
			for (Object[] e : entries.values()) {
				int bytes = ((long[]) e[1]).length * bytes((Integer) e[0]);
				if (bytes > 4) size += bytes + bytes % 2;
			}
			ByteBuffer b = ByteBuffer.allocate(size + (second ? 2 + 12 * n + 4 : 0)).order(order);
			b.put((byte) (order == ByteOrder.LITTLE_ENDIAN ? 'I' : 'M')).put(b.get(0)).putShort((short) 42).putInt(directory).put(data);
			for (int d = 0; d < (second ? 2 : 1); d++) {
				b.position(d == 0 ? directory : size);
				b.putShort((short) n);
				int at = extra;
				for (Map.Entry<Integer, Object[]> entry : entries.entrySet()) {
					int type = (Integer) entry.getValue()[0];
					long[] values = (long[]) entry.getValue()[1];
					b.putShort((short) (int) entry.getKey()).putShort((short) type).putInt(values.length);
					int next = b.position() + 4, bytes = values.length * bytes(type);
					if (bytes > 4) {
						b.putInt(at);
						b.position(at);
						at += bytes + bytes % 2;
					}
					for (long v : values) put(b, type, v);
					b.position(next);
				}
				b.putInt(d == 0 && second ? size : 0);
			}
			return b.array();
		}
	}

	private static Tiff tiff(int bits) {
		return new Tiff(ByteOrder.LITTLE_ENDIAN, 12, 10, bits, 10);
	}

	/** Files that are plain, by what they are. */
	private static Map<String, byte[]> plain() {
		Map<String, byte[]> all = new TreeMap<String, byte[]>();
		for (ByteOrder order : new ByteOrder[] { ByteOrder.LITTLE_ENDIAN, ByteOrder.BIG_ENDIAN }) {
			for (int bits : new int[] { 8, 16 }) {
				String what = order + " " + bits + " bits ";
				for (int rows : new int[] { 1, 3, 9, 10 }) all.put(what + rows + " rows a strip", new Tiff(order, 12, 10, bits, rows).bytes());
				all.put(what + "one pixel", new Tiff(order, 1, 1, bits, 1).bytes());
				all.put(what + "two strips, SHORT", new Tiff(order, 12, 10, bits, 5).set(273, 3, 8, 8 + 60 * bits / 8).set(279, 3, 60 * bits / 8, 60 * bits / 8).bytes());
				all.put(what + "SHORT sizes", new Tiff(order, 12, 10, bits, 10).set(256, 3, 12).set(257, 3, 10).set(278, 3, 10).bytes());
				all.put(what + "more rows a strip than rows", new Tiff(order, 12, 10, bits, 10).set(278, 4, 0xffffffffL).bytes());
				all.put(what + "big", new Tiff(order, 700, 900, bits, 900).bytes());
				all.put(what + "big, in strips", new Tiff(order, 700, 900, bits, 7).bytes());
				all.put(what + "every default", new Tiff(order, 12, 10, bits, 10).set(274, 3, 1).set(284, 3, 1).set(339, 3, 1).bytes());
				all.put(what + "described", new Tiff(order, 12, 10, bits, 10).text(270, "ImageJ=1.54f\nunit=um\nmin=7.0\nmax=99.0\nspacing=0.3\nfinterval=2\n")
					.set(282, 5, order == ByteOrder.BIG_ENDIAN ? (10L << 32) + 3 : (3L << 32) + 10).set(283, 5, order == ByteOrder.BIG_ENDIAN ? (10L << 32) + 3 : (3L << 32) + 10)
					.set(296, 3, 1).bytes());
				all.put(what + "of other programs", new Tiff(order, 12, 10, bits, 10).set(254, 4, 0).text(270, "{\"shape\": [10, 12]}").text(271, "maker").text(272, "model")
					.text(305, "program").text(306, "2024:01:01 00:00:00").text(315, "x").set(65000, 12, 5).set(65001, 7, 1, 2, 3, 4, 5, 6).text(51123, "{\"a\": 1}").bytes());
				all.put(what + "short texts", new Tiff(order, 12, 10, bits, 10).text(270, "abc").text(305, "").bytes());
			}
		}
		return all;
	}

	/** Files that are not, by why. */
	private static Map<String, byte[]> others() {
		Map<String, byte[]> all = new TreeMap<String, byte[]>();
		for (int bits : new int[] { 8, 16 }) {
			String what = bits + " bits ";
			Tiff t = tiff(bits);
			t.rows = 2;
			t.set(278, 4, 2).stored = new int[] { 1, 0, 2, 4, 3 };
			all.put(what + "strips out of order", t.bytes());
			t = tiff(bits);
			t.second = true;
			all.put(what + "two directories", t.bytes());
			all.put(what + "images=2", tiff(bits).text(270, "ImageJ=1.54f\nimages=2\nslices=2\n").bytes());
			all.put(what + "images=1", tiff(bits).text(270, "ImageJ=1.54f\nimages=1\n").bytes());
			all.put(what + "images=2 without ImageJ", tiff(bits).text(270, "images=2\n").bytes());
			all.put(what + "images=2 behind the text's end", tiff(bits).text(270, "ImageJ=1.54f\n\0images=2\n").bytes());
			all.put(what + "white is zero", tiff(bits).set(262, 3, 0).bytes());
			all.put(what + "a color table that is missing", tiff(bits).set(262, 3, 3).bytes());
			long[] table = new long[768];
			for (int i = 0; i < 768; i++) table[i] = i * 85;
			all.put(what + "a color table", tiff(bits).set(262, 3, 3).set(320, 3, table).bytes());
			all.put(what + "signed", tiff(bits).set(339, 3, 2).bytes());
			all.put(what + "no format", tiff(bits).set(339, 3, 4).bytes());
			all.put(what + "format of no type", tiff(bits).set(339, 7, 1).bytes());
			all.put(what + "bits as text", tiff(bits).set(258, 2, bits).bytes());
			all.put(what + "bits twice", tiff(bits).set(258, 3, bits, bits).bytes());
			all.put(what + "width as float", tiff(bits).set(256, 11, Float.floatToIntBits(12)).bytes());
			all.put(what + "width as a byte", tiff(bits).set(256, 1, 12).bytes());
			all.put(what + "width of 0", tiff(bits).set(256, 4, 0).bytes());
			all.put(what + "width twice", tiff(bits).set(256, 3, 12, 12).bytes());
			all.put(what + "wider than its strip", tiff(bits).set(256, 4, 13).bytes());
			all.put(what + "narrower", tiff(bits).set(256, 4, 11).bytes());
			all.put(what + "higher", tiff(bits).set(257, 4, 11).bytes());
			all.put(what + "too large", tiff(bits).set(256, 4, 0x7fffffff).set(257, 4, 0x7fffffff).set(278, 4, 0x7fffffff).bytes());
			all.put(what + "no rows a strip", tiff(bits).set(278, 4, 0).bytes());
			all.put(what + "nearly all rows in a strip", tiff(bits).set(278, 4, 0xfffffffeL).bytes());
			all.put(what + "strip bytes of 0", tiff(bits).set(279, 4, 0).bytes());
			all.put(what + "strip bytes too few", tiff(bits).set(279, 4, 50).bytes());
			all.put(what + "strip bytes too many", tiff(bits).set(279, 4, 5000).bytes());
			all.put(what + "strip bytes as a float", tiff(bits).set(279, 11, 1).bytes());
			all.put(what + "strip behind the end", tiff(bits).set(273, 4, 100000).bytes());
			all.put(what + "strip at 0", tiff(bits).set(273, 4, 0).bytes());
			all.put(what + "two offsets of one strip", tiff(bits).set(273, 4, 8, 20).bytes());
			all.put(what + "sideways", tiff(bits).set(274, 3, 6).bytes());
			all.put(what + "bits in the other order", tiff(bits).set(266, 3, 2).bytes());
			all.put(what + "two samples", tiff(bits).set(277, 3, 2).bytes());
			all.put(what + "extra samples", tiff(bits).set(338, 3, 0).bytes());
			all.put(what + "planar", tiff(bits).set(284, 3, 2).bytes());
			all.put(what + "tiles", tiff(bits).set(322, 3, 16).set(323, 3, 16).bytes());
			all.put(what + "a depth", tiff(bits).set(32997, 4, 2).bytes());
			all.put(what + "least and most of no type", tiff(bits).set(280, 2, 1).bytes());
			all.put(what + "description of numbers", tiff(bits).set(270, 3, 1, 2, 3, 4).bytes());
			for (int tag : new int[] { 256, 257, 258, 259, 262, 277, 278 }) all.put(what + "without " + tag, tiff(bits).without(tag).bytes());
			for (int cut : new int[] { 0, 1, 4, 8, 9, 100, 130, 200, 300 }) {
				byte[] b = tiff(bits).bytes();
				if (cut < b.length) all.put(what + "cut to " + cut, Arrays.copyOf(b, cut));
			}
			Deflater d = new Deflater();
			byte[] raw = new byte[120 * bits / 8], packed = new byte[1000];
			for (int i = 0; i < raw.length; i++) raw[i] = (byte) (i * 3);
			d.setInput(raw);
			d.finish();
			Tiff z = tiff(bits);
			z.compressed = Arrays.copyOf(packed, d.deflate(packed));
			all.put(what + "compressed", z.set(259, 3, 8).bytes());
			z.set(259, 3, 1);
			all.put(what + "compressed, and says it is not", z.bytes());
			// the same entry twice, and entries out of order
			byte[] b = tiff(bits).bytes();
			int first = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).getInt(4) + 2;
			byte[] twice = b.clone();
			System.arraycopy(b, first, twice, first + 12, 12);
			all.put(what + "width twice, no height", twice);
			byte[] swapped = b.clone();
			System.arraycopy(b, first, swapped, first + 12, 12);
			System.arraycopy(b, first + 12, swapped, first, 12);
			all.put(what + "out of order", swapped);
		}
		all.put("32 bits", new Tiff(ByteOrder.LITTLE_ENDIAN, 12, 10, 32, 10).set(339, 3, 3).bytes());
		all.put("text", "This is no TIFF file at all, but a line of text".getBytes(StandardCharsets.US_ASCII));
		return all;
	}

	// --- What an open gives ---

	private static Object calibration(Calibration c) {
		return c == null ? null : c + " " + c.xOrigin + " " + c.yOrigin + " " + c.zOrigin + " " + c.fps + " " + c.loop + " " + c.frameInterval + " " + c.getTimeUnit() + " "
			+ c.getYUnit() + " " + c.getZUnit() + " " + c.getInvertY() + " " + c.info + " " + c.getFunction() + " " + Arrays.toString(c.getCoefficients()) + " " + c.getValueUnit()
			+ " " + c.isSigned16Bit();
	}

	/** Of a text or list of any length, which a damaged file's may be, what tells it from another: kept whole it could leave the next open too little memory. */
	private static Object brief(Object o) {
		int n = o instanceof String ? ((String) o).length() : o instanceof List ? ((List<?>) o).size() : 0;
		return n < 10000 ? o : n + " of hash " + o.hashCode();
	}

	/** Everything of the image. */
	static Map<String, Object> all(ImagePlus imp) {
		Map<String, Object> m = new TreeMap<String, Object>();
		m.put("title", imp.getTitle());
		m.put("type", imp.getType() + " " + imp.getClass().getName() + " " + imp.getStack().getClass().getName());
		m.put("dimensions", Arrays.toString(imp.getDimensions()) + imp.getOpenAsHyperStack() + imp.getDisplayMode());
		m.put("calibration", calibration(imp.getCalibration()));
		ImageProcessor ip = imp.getProcessor();
		m.put("range", ip.getMin() + " " + ip.getMax() + " " + ip.isInvertedLut() + " " + ip.getColorModel());
		m.put("table", Arrays.toString(imp.getLuts()) + (imp.getLuts().length > 0 ? Arrays.toString(imp.getLuts()[0].getBytes()) : ""));
		m.put("info", brief(imp.getProperty("Info")));
		Properties p = imp.getProperties();
		m.put("properties", p == null ? null : brief(new TreeMap<Object, Object>(p).toString()));
		m.put("props", Arrays.toString(imp.getPropertiesAsArray()));
		m.put("roi", String.valueOf(imp.getRoi()));
		m.put("overlay", imp.getOverlay() == null ? null : Arrays.toString(imp.getOverlay().toArray()));
		Map<String, Object> file = imp.getOriginalFileInfo() == null ? null : ImageJDescriptionTest.fields(imp.getOriginalFileInfo());
		if (file != null) for (Map.Entry<String, Object> e : file.entrySet()) e.setValue(brief(e.getValue()));
		m.put("file", file);
		for (int i = 1; i <= imp.getStackSize(); i++) {
			Object pixels = imp.getStack().getPixels(i);
			// (a damaged file's may be large)
			m.put("plane " + i, pixels.getClass() + " " + Array.getLength(pixels) + " " + (Array.getLength(pixels) < 10000 ? Arrays.deepToString(new Object[] { pixels })
				: Arrays.deepHashCode(new Object[] { pixels })));
			m.put("label " + i, imp.getStack().getSliceLabel(i));
		}
		return m;
	}

	/** What opening path gives: the whole image or the failure, and the Log's lines. */
	private static Map<String, Object> outcome(String path) {
		PrintStream out = System.out;
		ByteArrayOutputStream said = new ByteArrayOutputStream();
		System.setOut(new PrintStream(said, true));
		Map<String, Object> m;
		try {
			m = all(new PRT(path, false).getImp());
		}
		catch (RuntimeException | Error e) {
			m = new TreeMap<String, Object>();
			m.put("fails", e.toString());
		}
		finally {
			System.setOut(out);
		}
		// (the heap that is free at that moment is not the file's)
		m.put("said", said.toString().replaceAll("which has \\S+ \\S+ free", "which has ... free"));
		return m;
	}

	/** Asserts that path opens as it does by cpp-tiff; returns whether it was read here. */
	private static boolean assertAsBefore(String what, String path) {
		int images = SmallTiff.images.get();
		Map<String, Object> now = outcome(path);
		int read = SmallTiff.images.get() - images;
		assertNotOpen(what, path);
		SmallTiff.offForTests = true;
		Map<String, Object> before = outcome(path);
		SmallTiff.offForTests = false;
		assertEquals(what, before, now);
		assertTrue(what, read <= 1);
		return read == 1;
	}

	/** No handle on path is left in this process (Linux tells). */
	private static void assertNotOpen(String what, String path) {
		File[] handles = new File("/proc/self/fd").listFiles();
		if (handles == null) return;
		for (File h : handles) {
			try {
				assertFalse(what + " is still open", Files.readSymbolicLink(h.toPath()).toString().startsWith(path));
			}
			catch (IOException e) {
				// closed meanwhile
			}
		}
	}

	private File write(String name, byte[] bytes) throws IOException {
		File f = new File(tmp.getRoot(), name);
		Files.write(f.toPath(), bytes);
		return f;
	}

	/** One open for each, the image as by cpp-tiff, and the file can be deleted at once. */
	@Test
	public void plainFilesAreOpenedOnce() throws Exception {
		new PRT(write("first.tif", tiff(16).bytes()).getPath(), false);
		int n = 0;
		for (Map.Entry<String, byte[]> e : plain().entrySet()) {
			File f = write("plain" + n++ + ".tif", e.getValue());
			int opened = ImageJDescription.Blocks.opened.get();
			new PRT(f.getPath(), false);
			assertEquals(e.getKey() + ": opens", 1, ImageJDescription.Blocks.opened.get() - opened);
			assertTrue(e.getKey() + ": was read by cpp-tiff", assertAsBefore(e.getKey(), f.getPath()));
			// (Windows deletes no file that is open)
			Files.delete(f.toPath());
		}
	}

	/** What a plain file is said to be is what cpp-tiff says. */
	@Test
	public void plainFilesAreDescribedAsByTheNatives() throws Exception {
		for (Map.Entry<String, byte[]> e : plain().entrySet()) {
			File f = write("described.tif", e.getValue());
			long[] natives = new ParallelReadNative().getTiffInfo(f.getPath());
			try (SmallTiff file = SmallTiff.open(f.getPath())) {
				assertTrue(e.getKey(), file.isPlain());
				long[] here = file.info().clone();
				// (libtiff cuts a single strip into smaller ones; an ImageJ file of one plane reads as any other)
				for (int i : new int[] { ParallelReadNative.TIFF_STRIP_SIZE, ParallelReadNative.TIFF_IMAGEJ }) here[i] = natives[i] = 0;
				assertEquals(e.getKey(), Arrays.toString(natives), Arrays.toString(here));
			}
		}
	}

	/** Every other file opens, or fails, as it did, and is closed after. */
	@Test
	public void otherFilesAreReadAsBefore() throws Exception {
		new PRT(write("first.tif", tiff(16).bytes()).getPath(), false);
		int n = 0;
		for (Map.Entry<String, byte[]> e : others().entrySet()) {
			File f = write("other" + n++ + ".tif", e.getValue());
			int opened = ImageJDescription.Blocks.opened.get();
			outcome(f.getPath());
			assertEquals(e.getKey() + ": opens by Java", 1, ImageJDescription.Blocks.opened.get() - opened);
			assertFalse(e.getKey() + ": was not read by cpp-tiff", assertAsBefore(e.getKey(), f.getPath()));
			Files.delete(f.toPath());
		}
		for (TiffFixture.Layout l : new TiffFixture.Layout[] { new TiffFixture.Layout(16, 1, 1), new TiffFixture.Layout(8, 1, 3), new TiffFixture.Layout(16, 1, 1).oneBlock(false),
			new TiffFixture.Layout(16, 1, 1).size(8, 4, 1).oneBlock(false).bigTiff(true, 16), new TiffFixture.Layout(16, 1, 1).size(8, 4, 300).oneBlock(false) })
			assertFalse(l.toString(), assertAsBefore(l.toString(), TiffFixture.write(new File(tmp.getRoot(), "layout.tif"), l).getPath()));
		assertFalse(assertAsBefore("a folder", tmp.newFolder("folder.tif").getPath()));
		assertFalse(assertAsBefore("nothing", new File(tmp.getRoot(), "missing.tif").getPath()));
	}

	/** Mistakes at random places, most of them in the header and the directory: whatever becomes of the file, it opens or fails as it did. */
	@Test
	public void damagedFiles() throws Exception {
		Random random = new Random(Long.getLong("pfv.testSeed", 7));
		List<byte[]> good = new ArrayList<byte[]>();
		for (byte[] b : plain().values()) if (b.length < 2000) good.add(b);
		int read = 0, not = 0;
		File f = new File(tmp.getRoot(), "damaged.tif");
		for (int k = 0, times = Integer.getInteger("pfv.testDamages", 1500); k < times; k++) {
			byte[] b = good.get(random.nextInt(good.size())).clone();
			ByteBuffer v = ByteBuffer.wrap(b).order(b[0] == 'I' ? ByteOrder.LITTLE_ENDIAN : ByteOrder.BIG_ENDIAN);
			int directory = v.getInt(4), entries = v.getShort(directory);
			for (int m = random.nextInt(3); m >= 0; m--) {
				int e = directory + 2 + 12 * random.nextInt(entries);
				switch (random.nextInt(9)) {
					case 0: // another tag, near or one that means something
						v.putShort(e, (short) (random.nextBoolean() ? v.getShort(e) + random.nextInt(5) - 2 : 254 + random.nextInt(90)));
						break;
					case 1:
						v.putShort(e + 2, (short) random.nextInt(19));
						break;
					case 2:
						v.putInt(e + 4, random.nextInt(random.nextBoolean() ? 4 : 70000));
						break;
					case 3: // a value
						v.putInt(e + 8, random.nextInt(random.nextBoolean() ? 20 : 2 * b.length) - (random.nextInt(4) == 0 ? 20 : 0));
						break;
					case 4:
						v.putShort(e + 8, (short) random.nextInt(20));
						break;
					case 5: // the header, the entries' number, the link
						b[random.nextInt(8)] = (byte) random.nextInt(random.nextBoolean() ? 50 : 256);
						break;
					case 6:
						b[directory + random.nextInt(2)] = (byte) random.nextInt(20);
						break;
					case 7:
						b[Math.min(b.length - 1, directory + 2 + 12 * entries + random.nextInt(4))] = (byte) random.nextInt(256);
						break;
					default: // anywhere from the directory on
						b[directory + random.nextInt(b.length - directory)] = (byte) random.nextInt(256);
				}
			}
			// (ImageJ makes a text of as many characters as the file says, though it has not that many)
			boolean longText = false;
			for (int i = 0; i < entries; i++) longText |= v.getShort(directory + 2 + 12 * i) == 270 && (v.getInt(directory + 2 + 12 * i + 4) & 0xffffffffL) > 1 << 24;
			if (random.nextInt(10) == 0) b = Arrays.copyOf(b, random.nextInt(b.length + 1));
			Files.write(f.toPath(), b);
			if (longText || isLarge(f.getPath())) {
				// (whether it opens is up to the heap that happens to be free)
				try (SmallTiff file = SmallTiff.open(f.getPath())) {
					assertFalse("damaged file " + k, file.isPlain());
				}
				not++;
			}
			else if (assertAsBefore("damaged file " + k, f.getPath())) read++;
			else not++;
		}
		System.out.println("SmallTiffTest: " + read + " damaged files read here, " + not + " by cpp-tiff");
		assertTrue(read + " read here, " + not + " not", read > (read + not) / 50 && not > (read + not) / 4);
	}

	/** Whether the image the file claims to hold has more than 100 MB. */
	private static boolean isLarge(String path) {
		try {
			TiffImage t = TiffImage.open(path);
			return t.planeBytes() * t.planes() > 100 << 20;
		}
		catch (RuntimeException e) {
			return false;
		}
	}

	/** Files as ImageJ saves them, with all it keeps in them. */
	@Test
	public void savedByImageJ() throws Exception {
		for (String type : new String[] { "8-bit", "16-bit" }) {
			ImagePlus imp = ImageJDescriptionTest.full(type, 1, 1, 1, 30);
			imp.setDisplayRange(3, 77);
			File f = new File(tmp.getRoot(), type + ".tif");
			assertTrue(new FileSaver(imp).saveAsTiff(f.getPath()));
			assertTrue(type, assertAsBefore(type, f.getPath()));
			Map<String, Object> m = outcome(f.getPath());
			assertTrue(m.toString(), String.valueOf(m.get("info")).contains("line two"));
		}
		ImagePlus colors = ImageJDescriptionTest.full("8-bit", 1, 1, 1, 30);
		colors.setLut(LUT.createLutFromColor(Color.RED));
		assertTrue(new FileSaver(colors).saveAsTiff(new File(tmp.getRoot(), "red.tif").getPath()));
		assertFalse("a color table", assertAsBefore("a color table", new File(tmp.getRoot(), "red.tif").getPath()));
	}

	/** The first file of a session is described on another thread, through the same file and beside the pixels. */
	@Test
	public void describedBesideThePixels() throws Exception {
		Map<String, byte[]> plain = plain();
		byte[] big = plain.get("LITTLE_ENDIAN 16 bits big");
		assertNotNull(big);
		File f = write("big.tif", big), g = write("described.tif", plain.get("BIG_ENDIAN 16 bits described"));
		for (int k = 0; k < 100; k++) {
			ImageJDescription.asked.set(0);
			assertTrue(assertAsBefore("open " + k, (k % 2 == 0 ? f : g).getPath()));
		}
	}

	/** A file that became shorter after it was looked at is not read here, and opens or fails as it then is. */
	@Test
	public void cutShortMeanwhile() throws Exception {
		File f = write("cut.tif", plain().get("LITTLE_ENDIAN 16 bits big"));
		try (SmallTiff file = SmallTiff.open(f.getPath())) {
			assertTrue(file.isPlain());
			try (RandomAccessFile cut = new RandomAccessFile(f, "rw")) {
				cut.setLength(5000);
			}
			catch (IOException e) {
				Assume.assumeNoException("Windows cuts no file that is mapped", e);
			}
			TiffImage tiff = TiffImage.of(f.getPath(), file);
			long tracked = HeapFit.tracked();
			try {
				tiff.read(file, "test");
				throw new AssertionError("read past the end");
			}
			catch (IOException e) {
				assertEquals("planes counted", tracked, HeapFit.tracked());
			}
		}
		assertFalse(assertAsBefore("cut", f.getPath()));
	}

	/** The description of a file that is not plain is read as the file is after its pixels were, not as it was when it was opened. */
	@Test
	public void changedMeanwhile() throws Exception {
		new PRT(write("first.tif", tiff(16).bytes()).getPath(), false);
		byte[] before = tiff(16).set(266, 3, 2).text(270, "ImageJ=1.54f\nmax=50\n").bytes(), after = tiff(16).set(266, 3, 2).text(270, "ImageJ=1.54f\nmax=60\n").bytes();
		for (boolean off : new boolean[] { true, false }) {
			File f = write("changed.tif", before);
			SmallTiff.offForTests = off;
			PRT.readsForTests = p -> {
				try (RandomAccessFile now = new RandomAccessFile(p, "rw")) {
					now.write(after);
				}
				catch (IOException e) {
					throw new AssertionError(e);
				}
			};
			assertEquals("off " + off, 60, new PRT(f.getPath(), false).getImp().getDisplayRangeMax(), 0);
		}
	}

	/** An interrupted thread opens files as before, though Java then reads none through a channel; it stays interrupted. */
	@Test
	public void interrupted() throws Exception {
		File f = write("interrupted.tif", tiff(16).set(278, 4, 10).bytes());
		new PRT(f.getPath(), false);
		SmallTiff.offForTests = true;
		Map<String, Object> before = outcome(f.getPath());
		SmallTiff.offForTests = false;
		Thread.currentThread().interrupt();
		Map<String, Object> now = outcome(f.getPath());
		assertTrue(Thread.interrupted());
		assertEquals(before, now);
		assertNotOpen("interrupted", f.getPath());
	}

	/** An open that runs out of memory at the description is done again as for any file, with the file as it then is, and leaves none open. */
	@Test
	public void outOfMemory() throws Exception {
		byte[] before = tiff(16).text(270, "ImageJ=1.54f\nmax=50\n").bytes(), after = tiff(16).text(270, "ImageJ=1.54f\nmax=60\n").bytes();
		File f = write("memory.tif", after);
		new PRT(f.getPath(), false);
		Map<String, Object> then = outcome(f.getPath());
		for (int asked : new int[] { 0, 1 }) {
			write("memory.tif", before);
			boolean[] thrown = { false };
			PRT.readsForTests = p -> {
				if (thrown[0]) return;
				thrown[0] = true;
				try (RandomAccessFile now = new RandomAccessFile(p, "rw")) {
					now.write(after);
				}
				catch (IOException e) {
					throw new AssertionError(e);
				}
				throw new OutOfMemoryError("for the test");
			};
			ImageJDescription.asked.set(asked);
			assertEquals(then, outcome(f.getPath()));
			assertTrue(thrown[0]);
			assertNotOpen("out of memory", f.getPath());
		}
	}

	/** Virtual stacks, which go by the file's state, that is not asked for here, and files that ImageJ is to log are read as before. */
	@Test
	public void virtualStacksAndDebugging() throws Exception {
		File f = write("virtual.tif", tiff(16).bytes());
		System.setProperty("pfv.forceVirtual", "true");
		try {
			assertFalse(assertAsBefore("virtual", f.getPath()));
		}
		finally {
			System.clearProperty("pfv.forceVirtual");
		}
		IJ.debugMode = true;
		try {
			assertFalse(assertAsBefore("debugging", f.getPath()));
		}
		finally {
			IJ.debugMode = false;
		}
	}

	/** Whoever is shown an image may delete its file, and cpp-tiff may find it open by nobody: this open of it is closed before. */
	@Test
	public void closedBeforeItIsShown() throws Exception {
		File plain = write("closed.tif", tiff(16).bytes()), other = write("other.tif", others().get("16 bits compressed"));
		List<Boolean> open = new ArrayList<Boolean>();
		PRT.closedForTests = file -> {
			try {
				open.add(file.file.getFD().valid());
			}
			catch (IOException e) {
				throw new AssertionError(e);
			}
		};
		for (File f : new File[] { plain, other }) new PRT(f.getPath(), false);
		assertEquals(Arrays.asList(false, false), open);
		// one that turns out not to be read here
		open.clear();
		boolean[] thrown = { false };
		PRT.readsForTests = p -> {
			if (thrown[0]) return;
			thrown[0] = true;
			throw new OutOfMemoryError("for the test");
		};
		assertNotNull(new PRT(plain.getPath(), false).getImp());
		assertTrue(thrown[0]);
		assertEquals(Arrays.asList(false), open);
		// one that cannot be looked at
		SmallTiff[] looked = { null };
		SmallTiff.opensForTests = file -> {
			looked[0] = file;
			throw new IllegalStateException("for the test");
		};
		assertNull(SmallTiff.open(plain.getPath()));
		assertFalse(looked[0].file.getFD().valid());
	}

	/** With the heap full, one collection tells that a file does not fit, not one for each way to read it. */
	@Test
	public void oneCollectionForAFile() throws Exception {
		File f = write("full.tif", tiff(16).bytes());
		long bytes = TiffImage.open(f.getPath()).bytesPerPlane();
		// planes nobody has shown, which a collection might free
		short[][] unknown = HeapFit.shortPlanes(4, 1 << 20);
		java.util.Set<Thread> collections = Collections.synchronizedSet(new java.util.HashSet<Thread>());
		HeapFit.gcForTests = () -> collections.add(Thread.currentThread());
		for (boolean off : new boolean[] { true, false }) {
			SmallTiff.offForTests = off;
			for (int k = 0; k < 3; k++) {
				collections.clear();
				HeapFit.heapForTests = HeapFit.held() + HeapFit.needed(1, bytes) + HeapFit.headroom(1, bytes) + HeapFit.tracked() / 2;
				assertTrue(new PRT(f.getPath(), false).getImp().getStack().isVirtual());
				assertEquals("off " + off, 1, collections.size());
			}
		}
		assertEquals(4, unknown.length);
	}

	/**
	 * The pixels are read by several threads while ImageJ's decoder reads the
	 * description, all through one open: on Windows a read at a place moves the
	 * file's one position, which the decoder's reads go by.
	 */
	@Test
	public void severalThreadsAtOneFile() throws Exception {
		File f = write("shared.tif", plain().get("BIG_ENDIAN 16 bits described"));
		short[] expected = (short[]) new PRT(f.getPath(), false).getImp().getProcessor().getPixels();
		String description = String.valueOf(ImageJDescription.read(f.getPath(), 1)[0]);
		assertTrue(expected.length > 0);
		try (SmallTiff file = SmallTiff.open(f.getPath())) {
			assertTrue(file.isPlain());
			long until = System.nanoTime() + 1_000_000_000L;
			List<Throwable> wrong = Collections.synchronizedList(new ArrayList<Throwable>());
			Thread[] threads = new Thread[4];
			int[] rounds = new int[threads.length];
			for (int t = 0; t < threads.length; t++) {
				final int me = t;
				threads[t] = new Thread(() -> {
					try {
						while (wrong.isEmpty() && System.nanoTime() - until < 0) {
							if (me == 0) {
								file.file.forget();
								FileInfo[] info = ImageJDescription.read(f.getPath(), 1, file.file);
								assertEquals(description, info == null ? null : String.valueOf(info[0]));
							}
							else {
								short[] p = new short[expected.length];
								file.read(p);
								if (!Arrays.equals(expected, p)) throw new AssertionError("pixels");
							}
							rounds[me]++;
						}
					}
					catch (Throwable e) {
						wrong.add(e);
					}
				});
				threads[t].start();
			}
			for (Thread t : threads) t.join();
			if (!wrong.isEmpty()) throw new AssertionError("a read beside others", wrong.get(0));
			for (int r : rounds) assertTrue(r > 0);
		}
	}

	/** Paths that Java and the natives might take for different files. */
	@Test
	public void namesOfPaths() throws Exception {
		File dir = tmp.newFolder("na\u00efve \u00b5m");
		List<String> paths = new ArrayList<String>();
		byte[] b = tiff(16).text(270, "ImageJ=1.54f\nunit=um\n").bytes();
		for (String name : new String[] { "a.tif", "\u00e9t\u00e9 \u4e2d.tif", "~.tif", "a?.tif" }) {
			File f = new File(dir, name);
			try {
				Files.write(f.toPath(), b);
			}
			catch (IOException | RuntimeException e) {
				continue; // (not a name on this system)
			}
			paths.add(f.getPath());
			paths.add(dir.getPath() + "//" + name);
			paths.add(dir.getPath() + "/../" + dir.getName() + "/" + name);
		}
		Assume.assumeFalse("no such folder in this encoding", paths.isEmpty());
		for (String path : paths) assertAsBefore(path, path);
		assertNull("a folder's name", SmallTiff.open(paths.get(0) + "/"));
		// (in the working folder, as only a path from there starts so)
		File home = new File("~pfv_test_" + System.nanoTime() + ".tif");
		Files.write(home.toPath(), b);
		try {
			assertNull("the natives take ~ for a home folder", SmallTiff.open(home.getPath()));
		}
		finally {
			Files.delete(home.toPath());
		}
	}

	/** A folder's files, a list's and dropped ones are opened once each (a folder's first is looked at before). */
	@Test
	public void foldersListsAndDrops() throws Exception {
		File dir = tmp.newFolder("many");
		String[] names = new String[40], paths = new String[40];
		for (int i = 0; i < 40; i++) {
			names[i] = String.format("f%02d.tif", i);
			File f = new File(dir, names[i]);
			Files.write(f.toPath(), tiff(16).text(270, "ImageJ=1.54f\nmax=" + (100 + i) + "\n").bytes());
			paths[i] = f.getPath();
		}
		new PRT(paths[0], false);
		for (String how : new String[] { "folder", "list", "drop" }) {
			int opened = ImageJDescription.Blocks.opened.get(), images = SmallTiff.images.get();
			FolderPrefetch p = how.equals("folder") ? FolderPrefetch.start(dir.getPath(), names, TiffImage.open(paths[0]), FolderListing.of(dir.getPath()), 8, 8L << 30)
				: how.equals("list") ? FolderPrefetch.startList(paths, 8, 8L << 30) : FolderPrefetch.startDropped(paths, 8, 8L << 30);
			try {
				boolean[] seen = new boolean[40];
				for (int k = 0; k < 40; k++) {
					int i = how.equals("drop") ? p.next() : k;
					assertFalse(seen[i]);
					seen[i] = true;
					ImagePlus imp = p.take(i);
					assertEquals(names[i], imp.getTitle());
					assertEquals(100 + i, imp.getDisplayRangeMax(), 0);
				}
			}
			finally {
				p.close();
			}
			assertEquals(how + ": opens by Java", 40, ImageJDescription.Blocks.opened.get() - opened);
			assertEquals(how + ": read here", how.equals("folder") ? 39 : 40, SmallTiff.images.get() - images);
		}
		assertNotOpen("a folder's file", dir.getPath());
	}

	/** Files too large to be read here go the old way, those that just fit do not; a thread of a folder's readers, which has one core, reads larger ones. */
	@Test
	public void theLargest() throws Exception {
		int side = 1024;
		for (long most : new long[] { SmallTiff.MOST_ALONE, SmallTiff.MOST }) {
			for (int more = 0; more < 2; more++) {
				int height = (int) (most / side / 2) - 1 + more;
				File f = write("large.tif", new Tiff(ByteOrder.LITTLE_ENDIAN, side, height, 16, height).bytes());
				assertEquals(more == 0, f.length() <= most);
				for (int threads : new int[] { 0, 2, 1 }) {
					ParallelReadNative.limitThreads(threads);
					try {
						int images = SmallTiff.images.get();
						ImagePlus imp = new PRT(f.getPath(), false).getImp();
						assertEquals(height + " rows, " + threads + " threads", f.length() <= (threads == 1 ? SmallTiff.MOST : SmallTiff.MOST_ALONE) ? 1 : 0, SmallTiff.images.get() - images);
						short[] p = (short[]) imp.getProcessor().getPixels();
						for (int i = 0; i < p.length; i++) if (p[i] != (short) (i * 37L + 5)) throw new AssertionError("pixel " + i);
					}
					finally {
						ParallelReadNative.limitThreads(0);
					}
				}
			}
		}
	}
}
