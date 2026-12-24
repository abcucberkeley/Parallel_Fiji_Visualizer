package edu.abc.berkeley;

import java.awt.Color;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.util.Arrays;

import ij.CompositeImage;
import ij.ImagePlus;
import ij.ImageStack;
import ij.io.FileSaver;
import ij.measure.Calibration;
import ij.process.ImageProcessor;
import ij.process.LUT;
import ij.process.ShortProcessor;

/**
 * The files of Beside's groups: noise with a bright spot that moves from plane to plane, a few outliers and, in 32 bits, NaNs.
 * Written once; the TIFFs by ImageJ's own writer, the Zarrs and the compressed TIFF by the plugin's.
 */
final class TestFiles extends Beside {
	/** The deep TIFF: many planes, each its own directory, as microscopes' software writes them. */
	static final int DEEP_W = 420, DEEP_H = 400, DEEP = 600;

	static void make() throws Exception {
		File done = new File(DIR, "beside.done");
		if (done.exists()) return;
		for (int bits = 8; bits <= 32; bits *= 2) tiff(image(1200, 1000, bits, 1, 5, 1), "s" + bits + ".tif");
		for (int[] c : Drawing.COMPOSITES) tiff(image(900, 700, c[1], c[0], 3, 1), "c" + c[0] + "_" + c[1] + ".tif");
		// The smallest plane that the plugin draws with several threads (131,072 pixels), and one just below it
		tiff(image(512, 256, 16, 2, 3, 1), "edge.tif");
		tiff(image(511, 256, 16, 2, 3, 1), "small.tif");
		tiff(image(600, 512, 16, 3, 6, 3), "hyper.tif");
		tiff(image(560, 480, 8, 2, 6, 3), "hyper8.tif");
		tiff(image(560, 480, 32, 2, 6, 3), "hyper32.tif");
		tiff(image(2048, 2048, 16, 1, 24, 1), "big.tif");
		tiff(image(2048, 2048, 16, 1, 1, 1), "one.tif");
		tiff(image(600, 500, 16, 1, 1, 12), "time.tif");
		deep(new File(DIR, "deep.tif"), DEEP_W, DEEP_H, DEEP, 0);
		NativeLibraries.load();
		PWT.write(lzw(), new File(DIR, "lzw.tif").getPath());
		PWZ.write(zarr(), new File(DIR, "h.zarr"));
		PWZ.write(zarr32(), new File(DIR, "f.zarr"));

		File f = new File(DIR, "numbered");
		f.mkdir();
		for (int k = 1; k <= 25; k++) {
			ImagePlus i = new ImagePlus("p", new ShortProcessor(256, 256, (short[]) plane(256, 256, 16, k), null));
			i.setDisplayRange(100 + k, 2000 + 10 * k);
			new FileSaver(i).saveAsTiff(new File(f, "img_" + k + ".tif").getPath());
		}
		f = new File(DIR, "cameras");
		f.mkdir();
		for (int k = 0; k < 24; k++) {
			int c = k / 2 % 2;
			PWT.write(new ImagePlus("p", new ShortProcessor(600, 500, (short[]) plane(600, 500, 16, k), null)),
				new File(f, "Cam" + (k % 2 == 0 ? "A" : "B") + "_ch" + c + "_stack0000_" + (c == 0 ? "488" : "560") + "nm_000" + k / 4 + "000msec.tif").getPath());
		}
		f = new File(DIR, "stacks");
		f.mkdir();
		for (int k = 0; k < 4; k++) PWT.write(image(320, 260, 16, 1, 6, 1), new File(f, "st_" + k * 5 + ".tif").getPath());
		Files.createFile(done.toPath());
	}

	static ImagePlus lzw() { return image(600, 500, 16, 1, 20, 1); }
	static ImagePlus zarr() { return image(500, 400, 16, 3, 10, 3); }
	static ImagePlus zarr32() { return image(400, 300, 32, 1, 100, 1); }

	private static int noise(int x, int y, int k) {
		int h = x * 374761393 + y * 668265263 + k * 1274126177;
		h = (h ^ h >>> 13) * 1274126177;
		return (h ^ h >>> 16) & 0x7fffffff;
	}

	private static Object plane(int w, int h, int bits, int k) {
		Object p = bits == 8 ? new byte[w * h] : bits == 16 ? new short[w * h] : new float[w * h];
		int cx = w / 4 + k * 37 % (w / 2), cy = h / 4 + k * 53 % (h / 2), r2 = w * h / 60;
		for (int y = 0, i = 0; y < h; y++) for (int x = 0; x < w; x++, i++) {
			int d = (x - cx) * (x - cx) + (y - cy) * (y - cy);
			int v = 100 + noise(x, y, k) % 200 + (d < r2 ? (int) (3000.0 * (r2 - d) / r2) : 0) + (x + k) % 64;
			if (bits == 8) ((byte[]) p)[i] = (byte) Math.min(255, v / 13);
			else if (bits == 16) ((short[]) p)[i] = (short) (noise(x, y, k + 9) % 5000 == 0 ? 60000 : v);
			else ((float[]) p)[i] = noise(x, y, k + 9) % 7000 == 0 ? Float.NaN : v * 0.37f - 90;
		}
		return p;
	}

	static ImagePlus image(int w, int h, int bits, int c, int z, int t) {
		int n = c * z * t;
		ImageStack s = new ImageStack(w, h);
		for (int k = 0; k < n; k++) s.addSlice(n > 1 ? "plane " + (k + 1) : null, plane(w, h, bits, k));
		ImagePlus i = new ImagePlus("made", s);
		i.setDimensions(c, z, t);
		if (c > 1 || t > 1) i.setOpenAsHyperStack(true);
		Calibration k = i.getCalibration();
		k.setUnit("um");
		k.pixelWidth = k.pixelHeight = 0.108;
		k.pixelDepth = 0.3;
		k.frameInterval = 2.5;
		k.setTimeUnit("sec");
		i.setDisplayRange(bits == 8 ? 5 : bits == 16 ? 120 : -40, bits == 8 ? 200 : bits == 16 ? 2500 : 900);
		if (c == 1) return i;
		CompositeImage ci = new CompositeImage(i, CompositeImage.COMPOSITE);
		Color[] colors = { Color.red, Color.green, Color.blue, Color.gray, Color.cyan, Color.magenta, Color.yellow };
		for (int m = 1; m <= c; m++) {
			LUT l = LUT.createLutFromColor(colors[m - 1]);
			l.min = (bits == 32 ? -40 : 5) + m;
			l.max = bits == 8 ? 150 + 10 * m : 1500 + 100 * m;
			ci.setChannelLut(l, m);
		}
		ci.setCalibration(k);
		return ci;
	}

	private static void tiff(ImagePlus i, String name) throws Exception {
		FileSaver s = new FileSaver(i);
		String to = new File(DIR, name).getPath();
		if (!(i.getStackSize() > 1 ? s.saveAsTiffStack(to) : s.saveAsTiff(to))) throw new IOException("could not write " + name);
	}

	// ---- planes that can be told from each other, for files that change while they are open ----

	private static int deepAt(int x, int y, int k) { return (k * 7 + (x / 8 + y / 8) * 5 + (noise(x, y, k) & 63)) & 0xffff; }

	static short[] deepPlane(int w, int h, int k) {
		short[] p = new short[w * h];
		for (int y = 0, i = 0; y < h; y++) for (int x = 0; x < w; x++, i++) p[i] = (short) deepAt(x, y, k);
		return p;
	}

	private static byte[] littleEndian(short[] p) {
		ByteBuffer b = ByteBuffer.allocate(2 * p.length).order(ByteOrder.LITTLE_ENDIAN);
		b.asShortBuffer().put(p);
		return b.array();
	}

	/** Which of the first n planes made with a salt this is, from 1; -1: none. */
	static int which(Object pixels, int w, int h, int salt, int n) {
		if (pixels instanceof short[] && ((short[]) pixels).length == w * h) for (int k = 0; k < n; k++) if (Arrays.equals((short[]) pixels, deepPlane(w, h, k + salt))) return k + 1;
		return -1;
	}

	private static ByteBuffer header(int size, int firstDirectory) {
		return ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN).put((byte) 'I').put((byte) 'I').putShort((short) 42).putInt(firstDirectory);
	}

	/** A TIFF of one directory a plane, 16 bits, one strip each, without ImageJ's description. */
	static void deep(File f, int w, int h, int planes, int salt) throws IOException {
		try (OutputStream o = new BufferedOutputStream(new FileOutputStream(f), 1 << 22)) {
			int px = 2 * w * h, at = 8;
			o.write(header(8, 8 + px).array());
			for (int k = 0; k < planes; k++) {
				o.write(littleEndian(deepPlane(w, h, k + salt)));
				int[][] tags = { { 256, 4, w }, { 257, 4, h }, { 258, 3, 16 }, { 259, 3, 1 }, { 262, 3, 1 }, { 273, 4, at }, { 277, 3, 1 }, { 278, 4, h }, { 279, 4, px } };
				ByteBuffer b = ByteBuffer.allocate(2 + 12 * tags.length + 4).order(ByteOrder.LITTLE_ENDIAN);
				b.putShort((short) tags.length);
				for (int[] t : tags) b.putShort((short) t[0]).putShort((short) t[1]).putInt(1).putInt(t[2]);
				at += px + b.capacity();
				b.putInt(k == planes - 1 ? 0 : at + px);
				o.write(b.array());
			}
		}
	}

	/** An ImageJ TIFF whose one directory stands for all planes, which follow each other: ImageJ writes stacks over 4 GB so, and Python's tifffile any. */
	static void oneDirectory(File f, int w, int h, int n, int salt) throws IOException {
		byte[] d = ("ImageJ=1.54f\nimages=" + n + "\nslices=" + n + "\nloop=false\n\0").getBytes("US-ASCII");
		int entries = 10, text = 8 + 2 + 12 * entries + 4, px = text + d.length + d.length % 2;
		int[][] tags = { { 256, 4, 1, w }, { 257, 4, 1, h }, { 258, 3, 1, 16 }, { 259, 3, 1, 1 }, { 262, 3, 1, 1 }, { 270, 2, d.length, text }, { 273, 4, 1, px }, { 277, 3, 1, 1 }, { 278, 4, 1, h }, { 279, 4, 1, 2 * w * h } };
		ByteBuffer b = header(px, 8).putShort((short) entries);
		for (int[] t : tags) b.putShort((short) t[0]).putShort((short) t[1]).putInt(t[2]).putInt(t[3]);
		b.putInt(0).put(d);
		try (OutputStream o = new BufferedOutputStream(new FileOutputStream(f), 1 << 22)) {
			o.write(b.array());
			for (int k = 0; k < n; k++) o.write(littleEndian(deepPlane(w, h, k + salt)));
		}
	}

	/** The same planes by ImageJ's writer, in 8, 16 or 32 bits. */
	static void imageJ(File f, int w, int h, int n, int salt, int bits) {
		ImageStack s = new ImageStack(w, h);
		for (int k = 0; k < n; k++) {
			ImageProcessor p = new ShortProcessor(w, h, deepPlane(w, h, k + salt), null);
			s.addSlice(null, bits == 8 ? p.convertToByte(false) : bits == 32 ? p.convertToFloat() : p);
		}
		new FileSaver(new ImagePlus("v", s)).saveAsTiffStack(f.getPath());
	}
}
