package edu.abc.berkeley;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.URI;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageOutputStream;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.ToolProvider;

import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import ij.CompositeImage;
import ij.IJ;
import ij.ImagePlus;
import ij.ImageStack;
import ij.Prefs;
import ij.gui.Line;
import ij.gui.Overlay;
import ij.gui.Roi;
import ij.io.FileInfo;
import ij.io.FileSaver;
import ij.io.Opener;
import ij.measure.Calibration;
import ij.process.LUT;

/**
 * ImageJ's description of a TIFF, read in blocks from one open of the file,
 * is ImageJ's own in every field, of whatever file; and takes few requests.
 */
public class ImageJDescriptionTest {

	@Rule
	public TemporaryFolder tmp = new TemporaryFolder();

	/** A FileInfo's every field, whatever ImageJ's version has, by its name. */
	private static Map<String, Object> fields(FileInfo fi) {
		Map<String, Object> fields = new TreeMap<String, Object>();
		for (Class<?> c = fi.getClass(); c != Object.class; c = c.getSuperclass()) {
			for (Field f : c.getDeclaredFields()) {
				if (Modifier.isStatic(f.getModifiers())) continue;
				try {
					f.setAccessible(true);
					Object v = f.get(fi);
					fields.put(f.getName(), v != null && v.getClass().isArray() ? elements(v) : v);
				}
				catch (IllegalAccessException e) {
					throw new AssertionError(e);
				}
			}
		}
		return fields;
	}

	private static List<Object> elements(Object array) {
		List<Object> l = new ArrayList<Object>();
		for (int i = 0; i < Array.getLength(array); i++) {
			Object v = Array.get(array, i);
			l.add(v != null && v.getClass().isArray() ? elements(v) : v);
		}
		return l;
	}

	/** What a way of describing a file gives: every field of every directory, null, or what it throws. */
	private static Object outcome(java.util.concurrent.Callable<FileInfo[]> way) {
		try {
			FileInfo[] info = way.call();
			if (info == null) return null;
			List<Object> all = new ArrayList<Object>();
			for (FileInfo fi : info) all.add(fields(fi));
			return all;
		}
		catch (Throwable e) {
			return e.getClass();
		}
	}

	/** Asserts that path is described as ImageJ does; returns its first directory's description, or null. */
	private static FileInfo assertSame(String what, String path) {
		assertEquals(what, outcome(() -> Opener.getTiffFileInfo(path)), outcome(() -> ImageJDescription.read(path, 300)));
		try {
			FileInfo[] info = ImageJDescription.read(path, 300);
			return info == null ? null : info[0];
		}
		catch (RuntimeException | Error e) {
			return null;
		}
	}

	private static List<TiffFixture.Layout> layouts() {
		List<TiffFixture.Layout> all = new ArrayList<TiffFixture.Layout>();
		for (ByteOrder order : new ByteOrder[] { ByteOrder.LITTLE_ENDIAN, ByteOrder.BIG_ENDIAN })
			for (boolean oneBlock : new boolean[] { true, false })
				for (int samples : new int[] { 1, 2, 3, 4 })
					for (int[] type : new int[][] { { 8, 1 }, { 8, 2 }, { 16, 1 }, { 16, 2 }, { 32, 1 }, { 32, 3 }, { 64, 3 } }) {
						all.add(new TiffFixture.Layout(type[0], type[1], samples).order(order).oneBlock(oneBlock));
						all.add(new TiffFixture.Layout(type[0], type[1], samples).order(order).oneBlock(oneBlock).strips(2, 4));
						all.add(new TiffFixture.Layout(type[0], type[1], samples).order(order).oneBlock(oneBlock).strips(3, 3).size(5, 6, 2));
					}
		all.add(new TiffFixture.Layout(16, 1, 1).size(8, 4, 12).hyperstack(3));
		all.add(new TiffFixture.Layout(16, 1, 1).images("99999999999"));
		all.add(new TiffFixture.Layout(16, 1, 1).images("0"));
		all.add(new TiffFixture.Layout(16, 1, 1).firstOffset(1L << 31));
		all.add(new TiffFixture.Layout(16, 1, 1).size(8, 4, 300).oneBlock(false));
		return all;
	}

	@Test
	public void everyLayoutOfTheFixtures() throws Exception {
		int described = 0, n = 0;
		for (TiffFixture.Layout l : layouts()) {
			File f = TiffFixture.write(new File(tmp.getRoot(), "l" + n++ + ".tif"), l);
			if (assertSame(l.toString(), f.getPath()) != null) described++;
		}
		assertTrue(described + " of " + n + " described", described > n / 2);
		assertSame("zstd", TiffFixture.writeZstd(new File(tmp.getRoot(), "z.tif"), 20, 10, 3, 4).getPath());
	}

	@Test
	public void bigTiffsHaveNone() throws Exception {
		for (ByteOrder order : new ByteOrder[] { ByteOrder.LITTLE_ENDIAN, ByteOrder.BIG_ENDIAN }) {
			File f = TiffFixture.write(new File(tmp.getRoot(), "big.tif"), new TiffFixture.Layout(16, 1, 1).order(order).bigTiff(true, 16));
			assertNull(ImageJDescription.read(f.getPath(), 4));
		}
	}

	/** An image with everything ImageJ keeps in a TIFF. */
	private static ImagePlus full(String type, int channels, int slices, int frames, int labelLength) {
		ImagePlus imp = IJ.createHyperStack("full", 32, 20, channels, slices, frames, type.equals("8-bit") ? 8 : type.equals("16-bit") ? 16 : type.equals("32-bit") ? 32 : 24);
		ImageStack stack = imp.getStack();
		StringBuilder longer = new StringBuilder();
		while (longer.length() < labelLength) longer.append("\u00b5m label ");
		for (int i = 1; i <= stack.size(); i++) {
			stack.getProcessor(i).setValue(i);
			stack.getProcessor(i).fill();
			if (i % 5 != 0) stack.setSliceLabel(longer + "slice " + i, i);
		}
		if (channels > 1 && !type.equals("RGB")) {
			CompositeImage c = new CompositeImage(imp, IJ.COMPOSITE);
			for (int k = 1; k <= channels; k++) {
				c.setC(k);
				c.setChannelLut(LUT.createLutFromColor(new Color(40 * k, 255 - 40 * k, 90)));
				c.setDisplayRange(k, 100 * k);
			}
			imp = c;
		}
		Calibration cal = imp.getCalibration();
		cal.pixelWidth = 0.104;
		cal.pixelHeight = 0.105;
		cal.pixelDepth = 0.3;
		cal.frameInterval = 2.5;
		cal.xOrigin = 3;
		cal.setUnit("\u00b5m");
		if (type.equals("8-bit")) cal.setFunction(Calibration.STRAIGHT_LINE, new double[] { 1.5, 2 }, "OD");
		imp.setProperty("Info", "made for a test\nline two \u03b1");
		imp.setProp("key", "a value");
		imp.setProp("other key", "another \u00e9");
		Overlay overlay = new Overlay(new Roi(2, 3, 10, 8));
		overlay.add(new Line(1, 1, 20, 12));
		imp.setOverlay(overlay);
		imp.setRoi(new Roi(4, 4, 9, 7));
		return imp;
	}

	@Test
	public void whatImageJSaves() throws Exception {
		boolean before = Prefs.intelByteOrder;
		int n = 0;
		try {
			for (boolean little : new boolean[] { false, true })
				for (String type : new String[] { "8-bit", "16-bit", "32-bit", "RGB" })
					for (int[] d : new int[][] { { 1, 1, 1, 0 }, { 1, 7, 1, 0 }, { 3, 4, 2, 0 }, { 2, 150, 1, 300 } }) {
						Prefs.intelByteOrder = little;
						ImagePlus imp = full(type, d[0], d[1], d[2], d[3]);
						File f = new File(tmp.getRoot(), "ij" + n++ + ".tif");
						FileSaver saver = new FileSaver(imp);
						assertTrue(imp.getStackSize() > 1 ? saver.saveAsTiffStack(f.getPath()) : saver.saveAsTiff(f.getPath()));
						String what = type + " " + Arrays.toString(d) + (little ? " little-endian" : " big-endian");
						FileInfo fi = assertSame(what, f.getPath());
						// (the comparison is of files that have all of it)
						assertEquals(what, little, fi.intelByteOrder);
						assertNotNull(what, fi.info);
						assertNotNull(what, fi.properties);
						assertNotNull(what, fi.overlay);
						assertNotNull(what, fi.roi);
						assertNotNull(what, fi.description);
						if (imp.getStackSize() > 1) assertEquals(what, imp.getStackSize(), fi.sliceLabels.length);
						if (imp.isComposite()) assertEquals(what, d[0], fi.channelLuts.length);
					}
		}
		finally {
			Prefs.intelByteOrder = before;
		}
	}

	/** Java's own TIFF writer: strips, palettes, several compressions. */
	@Test
	public void compressedAndPaletteFiles() throws Exception {
		java.util.Iterator<ImageWriter> writers = ImageIO.getImageWritersByFormatName("tiff");
		Assume.assumeTrue("Java 9 or newer writes TIFFs", writers.hasNext());
		ImageWriter writer = writers.next();
		int n = 0;
		for (int type : new int[] { BufferedImage.TYPE_BYTE_GRAY, BufferedImage.TYPE_USHORT_GRAY, BufferedImage.TYPE_INT_RGB, BufferedImage.TYPE_BYTE_INDEXED,
			BufferedImage.TYPE_BYTE_BINARY, BufferedImage.TYPE_4BYTE_ABGR })
			for (String compression : new String[] { null, "LZW", "Deflate", "ZLib", "PackBits", "JPEG" }) {
				if ("JPEG".equals(compression) && type != BufferedImage.TYPE_BYTE_GRAY && type != BufferedImage.TYPE_INT_RGB) continue;
				BufferedImage image = new BufferedImage(60, 45, type);
				for (int i = 0; i < 60 * 45; i++) image.setRGB(i % 60, i / 60, i * 4711);
				File f = new File(tmp.getRoot(), "java" + n++ + ".tif");
				ImageWriteParam param = writer.getDefaultWriteParam();
				if (compression != null) {
					param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
					param.setCompressionType(compression);
				}
				try (ImageOutputStream out = ImageIO.createImageOutputStream(f)) {
					writer.setOutput(out);
					writer.write(null, new IIOImage(image, null, null), param);
				}
				assertSame("type " + type + ", " + compression, f.getPath());
			}
	}

	/** The position of the value of entry tag in directory number k of a little-endian classic TIFF. */
	private static int valueAt(ByteBuffer b, int k, int tag) {
		int ifd = b.getInt(4);
		for (; k > 0; k--) ifd = b.getInt(ifd + 2 + 12 * b.getShort(ifd));
		for (int e = 0; e < b.getShort(ifd); e++)
			if ((b.getShort(ifd + 2 + 12 * e) & 0xFFFF) == tag) return ifd + 2 + 12 * e + 8;
		throw new AssertionError("no tag " + tag);
	}

	/** ImageJ describes no directory of a file when it refuses a later one; so the image opens without its calibration, as before. */
	@Test
	public void aLaterDirectoryImageJRefuses() throws Exception {
		File good = TiffFixture.write(new File(tmp.getRoot(), "good.tif"), new TiffFixture.Layout(16, 1, 1).oneBlock(false));
		assertNotNull(assertSame("the file as written", good.getPath()));
		for (int[] change : new int[][] { { 259, 50000 }, { 258, 7 }, { 339, 3 } }) {
			ByteBuffer b = ByteBuffer.wrap(Files.readAllBytes(good.toPath())).order(ByteOrder.LITTLE_ENDIAN);
			b.putShort(valueAt(b, 2, change[0]), (short) change[1]);
			File f = new File(tmp.getRoot(), "refused" + change[0] + ".tif");
			Files.write(f.toPath(), b.array());
			assertNull("tag " + change[0], assertSame("tag " + change[0], f.getPath()));
		}
	}

	/** Links that lead back to a directory read before, which ImageJ follows until its memory is full, end the description. */
	@Test(timeout = 60_000)
	public void directoriesInACircle() throws Exception {
		File good = TiffFixture.write(new File(tmp.getRoot(), "good.tif"), new TiffFixture.Layout(16, 1, 1).oneBlock(false));
		ByteBuffer b = ByteBuffer.wrap(Files.readAllBytes(good.toPath())).order(ByteOrder.LITTLE_ENDIAN);
		int last = valueAt(b, 3, 256) - 10;
		b.putInt(last + 2 + 12 * b.getShort(last), b.getInt(4));
		File f = new File(tmp.getRoot(), "circle.tif");
		Files.write(f.toPath(), b.array());
		assertNull(ImageJDescription.read(f.getPath(), 4));
	}

	/**
	 * Whether ImageJ can be asked for the file quickly: no directory comes
	 * back to one read before (it would go round for ever) and no list is so
	 * long that it reads past the end of the file for minutes.
	 */
	private static boolean readable(byte[] file) {
		if (file.length < 8) return true;
		ByteBuffer b = ByteBuffer.wrap(file);
		if (file[0] == 'I') b.order(ByteOrder.LITTLE_ENDIAN);
		List<Long> seen = new ArrayList<Long>();
		for (long ifd = b.getInt(4) & 0xFFFFFFFFL; ifd > 0 && ifd + 2 < file.length;) {
			if (seen.contains(ifd)) return false;
			seen.add(ifd);
			int n = b.getShort((int) ifd);
			if (n < 1 || n > 1000) return true;
			for (int e = 0; e < n; e++) {
				int at = (int) ifd + 2 + 12 * e;
				if (at + 12 > file.length) return true;
				int tag = b.getShort(at) & 0xFFFF;
				if (Math.abs((long) b.getInt(at + 4)) > 5000 || tag == 50838 || tag == 50839) return false;
			}
			ifd = ifd + 2 + 12 * n + 4 > file.length ? 0 : b.getInt((int) ifd + 2 + 12 * n) & 0xFFFFFFFFL;
		}
		return true;
	}

	/** A 64 x 64 image of one strip whose directory claims these many strip offsets and byte counts. */
	static File strips(File f, int offsets, int counts) throws IOException {
		int pixels = 64 * 64 * 2;
		int[][] entries = { { 256, 4, 1, 64 }, { 257, 4, 1, 64 }, { 258, 3, 1, 16 }, { 259, 3, 1, 1 }, { 262, 3, 1, 1 }, { 273, 4, offsets, 8 }, { 277, 3, 1, 1 },
			{ 278, 4, 1, 64 }, { 279, 4, counts, pixels } };
		ByteBuffer b = ByteBuffer.allocate(8 + pixels + 2 + 12 * entries.length + 4).order(ByteOrder.LITTLE_ENDIAN);
		b.put((byte) 'I').put((byte) 'I').putShort((short) 42).putInt(8 + pixels);
		for (int i = 0; i < 64 * 64; i++) b.putShort((short) (i + 1));
		b.putShort((short) entries.length);
		for (int[] e : entries) b.putShort((short) e[0]).putShort((short) e[1]).putInt(e[2]).putInt(e[3]);
		b.putInt(0);
		Files.write(f.toPath(), b.array());
		return f;
	}

	/** Strip lists that go on past the end of the file, which ImageJ reads to their end, are described as by ImageJ and without asking for each byte. */
	@Test(timeout = 120_000)
	public void stripsPastTheEnd() throws Exception {
		File f = new File(tmp.getRoot(), "strips.tif");
		for (int[] n : new int[][] { { 1, 1 }, { 1, 20_000 }, { 20_000, 1 }, { 20_000, 20_000 }, { 5000, 3000 }, { 50_000, 7 } })
			assertSame(Arrays.toString(n), strips(f, n[0], n[1]).getPath());
		strips(f, 5_000_000, 5_000_000);
		ImageJDescription.read(f.getPath(), 1);
		long before = requests();
		ImageJDescription.read(f.getPath(), 1);
		long made = requests() - before;
		assertTrue(made + " requests", made < 50);
	}

	/** Damaged files, which ImageJ describes in part, refuses, or fails on with other exceptions. */
	@Test
	public void damagedFiles() throws Exception {
		Random random = new Random(12);
		List<byte[]> good = new ArrayList<byte[]>();
		int n = 0;
		for (TiffFixture.Layout l : layouts())
			if (n++ % 9 == 0) good.add(Files.readAllBytes(TiffFixture.write(new File(tmp.getRoot(), "whole.tif"), l).toPath()));
		int described = 0, not = 0;
		File f = new File(tmp.getRoot(), "damaged.tif");
		for (byte[] whole : good) {
			for (int k = 0; k < 120; k++) {
				byte[] b = whole.clone();
				if (k < 40) b = Arrays.copyOf(b, random.nextInt(Math.min(b.length, k < 30 ? 400 : b.length)));
				else for (int m = 0; m <= k % 3; m++) b[random.nextInt(Math.min(b.length, 700))] = (byte) (k % 2 == 0 ? random.nextInt(8) : random.nextInt(256));
				if (!readable(b)) continue;
				Files.write(f.toPath(), b);
				if (assertSame("damaged file " + k, f.getPath()) != null) described++;
				else not++;
			}
		}
		// What is no TIFF at all, and metadata cut short
		for (int length : new int[] { 0, 1, 2, 3, 4, 7, 8, 9, 5000 }) {
			byte[] b = new byte[length];
			random.nextBytes(b);
			if (length == 8 || length == 9) System.arraycopy(good.get(0), 0, b, 0, length);
			Files.write(f.toPath(), b);
			assertSame(length + " bytes", f.getPath());
		}
		assertTrue(new FileSaver(full("16-bit", 2, 5, 1, 40)).saveAsTiffStack(f.getPath()));
		byte[] whole = Files.readAllBytes(f.toPath());
		for (int length = 100; length < 3000; length += 37) {
			Files.write(f.toPath(), Arrays.copyOf(whole, length));
			assertSame("metadata cut at " + length, f.getPath());
		}
		assertTrue(described + " described and " + not + " not", described > 100 && not > 100);
	}

	@Test
	public void theFileIsNamedAsImageJDoes() throws Exception {
		File f = TiffFixture.write(new File(tmp.newFolder("a folder"), "x.tif"), new TiffFixture.Layout(16, 1, 1));
		// (a file beside the build's, named from there; Windows may have the test's folder on another drive)
		String relative = "pom.xml";
		for (String path : new String[] { f.getPath(), f.getParent() + "/x.tif", f.getParent() + "//x.tif", f.getParent() + "/../a folder/x.tif", relative,
			f.getParent(), new File(f.getParent(), "missing.tif").getPath(), "missing.tif", "a\\missing.tif", "/missing.tif", "" })
			assertSame("\"" + path + "\"", path);
	}

	/** With debugging on, ImageJ's description says what it saw of the file. */
	@Test
	public void debugging() throws Exception {
		File f = TiffFixture.write(new File(tmp.getRoot(), "debug.tif"), new TiffFixture.Layout(16, 1, 1).oneBlock(false));
		IJ.debugMode = true;
		try {
			assertTrue(assertSame("debugging", f.getPath()).debugInfo.contains("number of IFDs: 4"));
		}
		finally {
			IJ.debugMode = false;
		}
	}

	/** The blocks hold what the file does, wherever and however it is read. */
	@Test
	public void blocksReadAsTheFile() throws Exception {
		byte[] content = new byte[300_001];
		Random random = new Random(3);
		random.nextBytes(content);
		File f = new File(tmp.getRoot(), "bytes");
		Files.write(f.toPath(), content);
		try (RandomAccessFile plain = new RandomAccessFile(f, "r"); RandomAccessFile blocks = new ImageJDescription.Blocks(f)) {
			for (int k = 0; k < 20_000; k++) {
				int what = random.nextInt(6);
				if (what == 0) {
					long to = random.nextInt(content.length + 5000);
					plain.seek(to);
					blocks.seek(to);
				}
				else if (what == 1) {
					long to = Math.max(0, plain.getFilePointer() + random.nextInt(9000) - 4500);
					plain.seek(to);
					blocks.seek(to);
				}
				else if (what < 4) assertEquals(plain.read(), blocks.read());
				else {
					// (as ImageJ reads arrays: until it has them, or the end of the file)
					byte[] a = new byte[random.nextInt(what == 4 ? 20 : 30_000)], b = new byte[a.length];
					assertEquals(readAll(plain, a), readAll(blocks, b));
					assertArrayEquals(a, b);
				}
				assertEquals(plain.getFilePointer(), blocks.getFilePointer());
			}
			try {
				blocks.seek(-1);
				throw new AssertionError("a negative position");
			}
			catch (IOException e) {
				// as the file's
			}
		}
	}

	private static int readAll(RandomAccessFile f, byte[] b) throws IOException {
		int n = 0;
		for (int r; n < b.length && (r = f.read(b, n, b.length - n)) >= 0;) n += r;
		return n;
	}

	/** The read requests this process has made (Linux counts them). */
	static long requests() throws IOException {
		File io = new File("/proc/self/io");
		Assume.assumeTrue("only Linux counts a process's reads", io.canRead());
		for (String line : Files.readAllLines(io.toPath()))
			if (line.startsWith("syscr: ")) return Long.parseLong(line.substring(7).trim());
		throw new AssertionError("no syscr");
	}

	/** Few requests: a block for a small file, one or two for each directory of a stack; ImageJ makes one for each byte. */
	@Test
	public void fewRequests() throws Exception {
		File small = TiffFixture.write(new File(tmp.getRoot(), "small.tif"), new TiffFixture.Layout(16, 1, 1).size(200, 100, 1).oneBlock(false));
		File stack = TiffFixture.write(new File(tmp.getRoot(), "stack.tif"), new TiffFixture.Layout(16, 1, 1).size(8, 4, 200).oneBlock(false));
		for (int warm = 0; warm < 2; warm++) assertSame("the stack", stack.getPath());
		long r0 = requests();
		for (int i = 0; i < 10; i++) Opener.getTiffFileInfo(small.getPath());
		long r1 = requests();
		for (int i = 0; i < 10; i++) ImageJDescription.read(small.getPath(), 1);
		long r2 = requests();
		for (int i = 0; i < 10; i++) ImageJDescription.read(stack.getPath(), 200);
		long r3 = requests();
		assertTrue("ImageJ made " + (r1 - r0), r1 - r0 > 10 * 100);
		assertTrue("a small file 10 times: " + (r2 - r1), r2 - r1 <= 10 * 3);
		// (this stack's directories lie one after another)
		assertTrue("200 directories 10 times: " + (r3 - r2), r3 - r2 <= 10 * 30);
	}

	/**
	 * An ImageJ whose decoder cannot be given the file (here one without the
	 * field, compiled for the test) describes files itself.
	 */
	@Test
	public void anotherDecoderOpensTheFileItself() throws Exception {
		JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
		Assume.assumeNotNull(compiler);
		File classes = tmp.newFolder("otherDecoder");
		String source = "package ij.io; public class TiffDecoder { private final String name; public TiffDecoder(String directory, String name) { this.name = name; }"
			+ " public void enableDebugging() {} public FileInfo[] getTiffInfo() throws java.io.IOException { FileInfo fi = new FileInfo(); fi.fileName = \"other \" + name; return new FileInfo[] { fi }; } }";
		JavaFileObject unit = new SimpleJavaFileObject(URI.create("string:///ij/io/TiffDecoder.java"), JavaFileObject.Kind.SOURCE) {
			@Override
			public CharSequence getCharContent(boolean ignoreEncodingErrors) {
				return source;
			}
		};
		assertTrue(compiler.getTask(null, null, null, Arrays.asList("-d", classes.getPath(), "-cp", System.getProperty("java.class.path"), "-proc:none"),
			null, Collections.singletonList(unit)).call());
		List<URL> urls = new ArrayList<URL>();
		urls.add(classes.toURI().toURL());
		for (Class<?> c : new Class<?>[] { IJ.class, ImageJDescription.class }) urls.add(c.getProtectionDomain().getCodeSource().getLocation());
		File f = TiffFixture.write(new File(tmp.getRoot(), "f.tif"), new TiffFixture.Layout(16, 1, 1));
		File big = TiffFixture.write(new File(tmp.getRoot(), "b.tif"), new TiffFixture.Layout(16, 1, 1).bigTiff(true, 16));
		// (a loader of its own, which has none of this test's classes above it)
		try (URLClassLoader loader = new URLClassLoader(urls.toArray(new URL[0]), ClassLoader.getSystemClassLoader().getParent())) {
			Method read = Class.forName(ImageJDescription.class.getName(), true, loader).getDeclaredMethod("read", String.class, long.class);
			read.setAccessible(true);
			for (int k = 0; k < 2; k++) {
				Object info = read.invoke(null, f.getPath(), 4L);
				Object first = Array.get(info, 0);
				assertFalse("this test's own ImageJ", first instanceof FileInfo);
				assertEquals("other f.tif", first.getClass().getField("fileName").get(first));
				assertNull("a BigTIFF", read.invoke(null, big.getPath(), 4L));
			}
		}
		catch (InvocationTargetException e) {
			throw new AssertionError(e.getCause());
		}
	}
}
