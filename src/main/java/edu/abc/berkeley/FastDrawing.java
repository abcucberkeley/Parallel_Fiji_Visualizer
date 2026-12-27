package edu.abc.berkeley;

import java.awt.Color;
import java.awt.Image;
import java.awt.image.BufferedImage;
import java.awt.image.ColorModel;
import java.awt.image.IndexColorModel;
import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;

import ij.ImageStack;
import ij.process.ByteProcessor;
import ij.process.FloatProcessor;
import ij.process.ImageProcessor;
import ij.process.LUT;
import ij.process.ShortProcessor;

/**
 * ImageJ's processors, drawing with every core (see FastPlanes). The pixels
 * drawn and what stays in a processor are ImageJ's, its oddities included. Only
 * createImage and updateComposite differ, and crop for several whole planes in a
 * row (see SparePlanes); whatever else changes or copies a plane is ImageJ's
 * code, which finds ImageJ's fields as it left them.
 * <p>
 * An image keeps the processors it was first shown with, and only their pixels
 * change from slice to slice. So a processor of these classes can draw both
 * ways: ImageJ's until the loops here are compiled (see prepare), as a first
 * image drawn by many cores in code not compiled yet took up to four times as
 * long as ImageJ's; and by every core from then on.
 */
public final class FastDrawing {
	/** Pixels a core takes at a time. */
	static final int PIECE = 1 << 16;

	/** Settable for tests */
	static volatile int cores = Runtime.getRuntime().availableProcessors();
	/** Whether the loops here are compiled. */
	static volatile boolean compiled;

	private FastDrawing() { }

	/** A processor without pixels for a plane like pixels; null for RGB. own: it draws by the loops here in any case, alone. guarded: it may be given an empty plane (see UnreadPlane). */
	static ImageProcessor empty(int width, int height, Object pixels, ColorModel cm, boolean own, boolean guarded) {
		if (pixels instanceof short[]) return new Shorts(width, height, cm, own, guarded);
		if (pixels instanceof byte[]) return new Bytes(width, height, cm, own, guarded);
		if (pixels instanceof float[]) return new Floats(width, height, cm, own, guarded);
		return null;
	}

	// --- The work shared out ---

	interface Piece {
		void run(int from, int to);
	}

	/** Runs piece for all of n pixels, on workers cores at most. */
	static void pieces(int workers, final int n, final Piece piece) {
		final int count = (n - 1) / PIECE + 1;
		final AtomicInteger next = new AtomicInteger(), done = new AtomicInteger();
		HeapFit.fromAllCores(Math.min(workers, count), () -> {
			for (int k; (k = next.getAndIncrement()) < count;) {
				int from = k * PIECE;
				piece.run(from, from + Math.min(PIECE, n - from));
				done.incrementAndGet();
			}
		}, () -> next.set(count));
		// With the heap full, Java can end a core's work without a word (see HeapFit)
		if (done.get() != count) throw new OutOfMemoryError("The heap ran out while a plane was drawn");
	}

	/** The colors of cm as 0xRRGGBB. */
	private static int[] colors(ColorModel cm) {
		IndexColorModel icm = (IndexColorModel) cm;
		int size = icm.getMapSize();
		byte[] r = new byte[size], g = new byte[size], b = new byte[size];
		icm.getReds(r);
		icm.getGreens(g);
		icm.getBlues(b);
		int[] c = new int[size];
		for (int i = 0; i < size; i++) c[i] = (r[i] & 0xff) << 16 | (g[i] & 0xff) << 8 | (b[i] & 0xff);
		return c;
	}

	// --- The loops: ImageJ's arithmetic, element for element. Each is a method
	// of its own, so that Java compiles it by itself.

	/** ImageProcessor.updateComposite for the 8-bit values v and their colors c; does nothing for a mode it does not know, as there. */
	private static void compose(int[] rgb, byte[] v, int[] c, int mode, int from, int to) {
		switch (mode) {
			case ImageProcessor.UPDATE_RED: replace(rgb, v, c, 0xff0000, from, to); break;
			case ImageProcessor.UPDATE_GREEN: replace(rgb, v, c, 0xff00, from, to); break;
			case ImageProcessor.UPDATE_BLUE: replace(rgb, v, c, 0xff, from, to); break;
			case ImageProcessor.SET_FIRST_CHANNEL: set(rgb, v, c, from, to); break;
			case ImageProcessor.SUM_PROJECTION: sum(rgb, v, c, from, to); break;
			case ImageProcessor.MAX_PROJECTION: max(rgb, v, c, from, to); break;
			case ImageProcessor.MIN_PROJECTION: min(rgb, v, c, from, to); break;
			default:
		}
	}

	private static void replace(int[] rgb, byte[] v, int[] c, int mask, int from, int to) {
		for (int i = from; i < to; i++) rgb[i] = rgb[i] & ~mask | c[v[i] & 0xff] & mask;
	}

	private static void set(int[] rgb, byte[] v, int[] c, int from, int to) {
		for (int i = from; i < to; i++) rgb[i] = c[v[i] & 0xff];
	}

	private static void sum(int[] rgb, byte[] v, int[] c, int from, int to) {
		for (int i = from; i < to; i++) {
			int p = rgb[i], q = c[v[i] & 0xff];
			rgb[i] = Math.min((p & 0xff0000) + (q & 0xff0000), 0xff0000) | Math.min((p & 0xff00) + (q & 0xff00), 0xff00) | Math.min((p & 0xff) + (q & 0xff), 0xff);
		}
	}

	private static void max(int[] rgb, byte[] v, int[] c, int from, int to) {
		for (int i = from; i < to; i++) {
			int p = rgb[i], q = c[v[i] & 0xff];
			rgb[i] = p & 0xff000000 | Math.max(p & 0xff0000, q & 0xff0000) | Math.max(p & 0xff00, q & 0xff00) | Math.max(p & 0xff, q & 0xff);
		}
	}

	private static void min(int[] rgb, byte[] v, int[] c, int from, int to) {
		for (int i = from; i < to; i++) {
			int p = rgb[i], q = c[v[i] & 0xff];
			rgb[i] = p & 0xff000000 | Math.min(p & 0xff0000, q & 0xff0000) | Math.min(p & 0xff00, q & 0xff00) | Math.min(p & 0xff, q & 0xff);
		}
	}

	/** What ShortProcessor.create8BitImage makes of every 16-bit value. */
	private static byte[] table(int min, int max) {
		byte[] t = new byte[65536];
		double scale = 256.0 / (max - min + 1);
		for (int i = 0; i < t.length; i++) {
			int value = i - min;
			if (value < 0) value = 0;
			value = (int) (value * scale + 0.5);
			if (value > 255) value = 255;
			t[i] = (byte) value;
		}
		return t;
	}

	private static void to8Bits(short[] pixels, byte[] table, byte[] v, int from, int to) {
		for (int i = from; i < to; i++) v[i] = table[pixels[i] & 0xffff];
	}

	/** FloatProcessor.create8BitImage */
	private static void to8Bits(float[] pixels, double min, double scale, byte[] v, int from, int to) {
		for (int i = from; i < to; i++) {
			double value = pixels[i] - min;
			if (value < 0.0) value = 0.0;
			int k = (int) (value * scale + 0.5);
			if (k > 255) k = 255;
			v[i] = (byte) k;
		}
	}

	/** Notes how many planes ip's stack has after its own (see SparePlanes). ip: one of these classes. */
	static void after(ImageProcessor ip, int planes) {
		if (ip instanceof Shorts) ((Shorts) ip).after = planes;
		else if (ip instanceof Bytes) ((Bytes) ip).after = planes;
		else ((Floats) ip).after = planes;
	}

	/** ip.crop() of a whole plane, into the array to. ip: one of these classes. */
	static ImageProcessor copy(ImageProcessor ip, Object to) {
		return ip instanceof Shorts ? ((Shorts) ip).copy(to) : ip instanceof Bytes ? ((Bytes) ip).copy(to) : ((Floats) ip).copy(to);
	}

	// --- The processors. What ImageJ keeps between two drawings, and why it
	// matters, is said once, here:
	// - pixels8, the plane in 8 bits, shown by the image that createImage gave;
	// - lutAnimation: take pixels8 as it is. For 16 and 32 bits ImageJ never
	//   sets it (setLutAnimation clears it), so it can tell super.createImage
	//   that pixels8 is ready;
	// - the colors a composite is made with, private in ImageProcessor. They are
	//   taken from cm anew when it is not cm2; but createImage sets cm2 too, and
	//   then a composite goes on with the colors before. Kept here as well, also
	//   while ImageJ draws, for the time when it no longer does.
	// A drawing holds the processor's lock: another thread's drawing meanwhile
	// would take pixels8 as ready.

	public static final class Shorts extends UnreadPlane.Shorts {
		private final boolean own;
		private int after;
		private int[] colors;
		private byte[] table;
		private int tableMin, tableMax;

		Shorts(int width, int height, ColorModel cm, boolean own, boolean guarded) {
			super(width, height, null, cm, guarded);
			this.own = own;
		}

		private Piece to8Bits() {
			int lo = (int) getMin(), hi = (int) getMax();
			if (pixels8 == null) pixels8 = new byte[width * height];
			if (table == null || lo != tableMin || hi != tableMax) {
				table = table(lo, hi);
				tableMin = lo;
				tableMax = hi;
			}
			final short[] p = pixels;
			final byte[] t = table, v = pixels8;
			return (from, to) -> FastDrawing.to8Bits(p, t, v, from, to);
		}

		@Override
		public synchronized Image createImage() {
			if ((own || compiled) && pixels != null && !(minThreshold != NO_THRESHOLD && lutUpdateMode < NO_LUT_UPDATE)) {
				pieces(own ? 1 : cores, width * height, to8Bits());
				lutAnimation = true;
			}
			try {
				return super.createImage();
			}
			finally {
				lutAnimation = false; // (also when the heap runs out in there)
			}
		}

		@Override
		public synchronized void updateComposite(final int[] rgb, final int mode) {
			if (cm == null) makeDefaultColorModel();
			boolean anew = colors == null || cm != cm2;
			if (anew) colors = colors(cm);
			if (!(own || compiled) || pixels == null) {
				super.updateComposite(rgb, mode);
				return;
			}
			if (anew) cm2 = cm;
			final Piece to8Bits = to8Bits();
			final byte[] v = pixels8;
			final int[] c = colors;
			pieces(own ? 1 : cores, width * height, (from, to) -> {
				to8Bits.run(from, to);
				compose(rgb, v, c, mode, from, to);
			});
			lutAnimation = false;
		}

		@Override
		public ImageProcessor crop() {
			UnreadPlane.taken(guard());
			Object to = own || compiled ? SparePlanes.next(this, pixels, after) : null;
			return to == null ? super.crop() : copy(to);
		}

		/** What createProcessor and crop make, but for whose array it is. The pixels come last, as there: the display range may be found again, in the array while it is blank. */
		private ImageProcessor copy(Object to) {
			ImageProcessor ip = new ShortProcessor(width, height, (short[]) to, getColorModel());
			ip.setMinAndMax(getMin(), getMax());
			ip.setInterpolationMethod(interpolationMethod);
			SparePlanes.copy(pixels, to);
			return ip;
		}
	}

	public static final class Floats extends UnreadPlane.Floats {
		private final boolean own;
		private int after;
		private int[] colors;

		Floats(int width, int height, ColorModel cm, boolean own, boolean guarded) {
			super(width, height, null, cm, guarded);
			this.own = own;
		}

		private Piece to8Bits() {
			final double lo = getMin(), scale = 255.0 / (getMax() - lo);
			if (pixels8 == null) pixels8 = new byte[width * height];
			final float[] p = (float[]) raw();
			final byte[] v = pixels8;
			return (from, to) -> FastDrawing.to8Bits(p, lo, scale, v, from, to);
		}

		@Override
		public synchronized Image createImage() {
			if ((own || compiled) && raw() != null && !(minThreshold != NO_THRESHOLD && lutUpdateMode < NO_LUT_UPDATE)) {
				pieces(own ? 1 : cores, width * height, to8Bits());
				lutAnimation = true;
			}
			try {
				return super.createImage();
			}
			finally {
				lutAnimation = false; // (also when the heap runs out in there)
			}
		}

		@Override
		public synchronized void updateComposite(final int[] rgb, final int mode) {
			if (cm == null) makeDefaultColorModel();
			boolean anew = colors == null || cm != cm2;
			if (anew) colors = colors(cm);
			if (!(own || compiled) || raw() == null) {
				super.updateComposite(rgb, mode);
				return;
			}
			if (anew) cm2 = cm;
			final Piece to8Bits = to8Bits();
			final byte[] v = pixels8;
			final int[] c = colors;
			pieces(own ? 1 : cores, width * height, (from, to) -> {
				to8Bits.run(from, to);
				compose(rgb, v, c, mode, from, to);
			});
			lutAnimation = false;
		}

		@Override
		public ImageProcessor crop() {
			UnreadPlane.taken(guard());
			Object to = own || compiled ? SparePlanes.next(this, raw(), after) : null;
			return to == null ? super.crop() : copy(to);
		}

		/** What createProcessor and crop make, but for whose array it is. */
		private ImageProcessor copy(Object to) {
			ImageProcessor ip = new FloatProcessor(width, height, (float[]) to, getColorModel());
			ip.setMinAndMax(getMin(), getMax());
			ip.setInterpolationMethod(interpolationMethod);
			SparePlanes.copy(raw(), to);
			return ip;
		}
	}

	/** Shown as it is; only a composite takes a loop. */
	public static final class Bytes extends UnreadPlane.Bytes {
		private final boolean own;
		private int after;
		private int[] colors;
		/** The plane of the last composite: with lutAnimation, which 8 bits do have, ImageJ takes it again, whatever the plane is now. */
		private byte[] composed;

		Bytes(int width, int height, ColorModel cm, boolean own, boolean guarded) {
			super(width, height, null, cm, guarded);
			this.own = own;
		}

		@Override
		public synchronized void updateComposite(final int[] rgb, final int mode) {
			if (composed == null || !lutAnimation) composed = pixels;
			if (cm == null) makeDefaultColorModel();
			boolean anew = colors == null || cm != cm2;
			if (anew) colors = colors(cm);
			if (!(own || compiled) || composed == null) {
				super.updateComposite(rgb, mode);
				return;
			}
			if (anew) cm2 = cm;
			final byte[] v = composed;
			final int[] c = colors;
			pieces(own ? 1 : cores, width * height, (from, to) -> compose(rgb, v, c, mode, from, to));
			lutAnimation = false;
		}

		@Override
		public ImageProcessor crop() {
			UnreadPlane.taken(guard());
			Object to = own || compiled ? SparePlanes.next(this, pixels, after) : null;
			return to == null ? super.crop() : copy(to);
		}

		/** What createProcessor and crop make, but for whose array it is. */
		private ImageProcessor copy(Object to) {
			ImageProcessor ip = new ByteProcessor(width, height, (byte[]) to, getColorModel());
			if (baseCM != null) ip.setMinAndMax(getMin(), getMax());
			ip.setInterpolationMethod(interpolationMethod);
			SparePlanes.copy(pixels, to);
			return ip;
		}
	}

	// --- Whether this ImageJ draws like that, and the loops compiled ---

	/**
	 * Makes these classes ready: compares them with ImageJ's own, then runs
	 * their loops until Java has compiled them (0.2 s or so, on this thread).
	 * For the start-up thread, while the user looks for a file; without it, or
	 * when anything differs or fails, as another version of ImageJ may draw
	 * otherwise or lack a method, every plane stays ImageJ's.
	 */
	static void prepare() {
		prepare((width, height, cm) -> new FastPlanes.Stack(width, height, cm, true));
	}

	static void prepare(Factory factory) {
		try {
			if (FastPlanes.checked || !drawsLikeImageJ(factory)) return;
			FastPlanes.checked = true;
			compile();
			compiled = true;
			SparePlanes.prepare();
		}
		catch (Throwable e) {
			// ImageJ's processors then, or its drawing
		}
	}

	private static void compile() {
		int side = 512;
		Random r = new Random(1);
		short[] s = new short[side * side];
		float[] f = new float[s.length];
		byte[] b = new byte[s.length];
		int[] rgb = new int[s.length];
		for (int i = 0; i < s.length; i++) {
			int v = r.nextInt();
			s[i] = (short) (v >>> 20);
			f[i] = v >>> 20;
			b[i] = (byte) v;
		}
		ColorModel[] cm = { LUT.createLutFromColor(Color.white), LUT.createLutFromColor(Color.magenta) };
		ImageProcessor[] ips = new ImageProcessor[3];
		int k = 0;
		for (Object p : new Object[] { s, f, b }) {
			ips[k] = empty(side, side, p, cm[0], true, false);
			ips[k++].setPixels(p);
		}
		// (values below and above the range too: a branch never taken is not compiled)
		for (int round = 0; round < ROUNDS; round++) {
			for (ImageProcessor ip : ips) {
				if (ip != ips[2]) {
					ip.setMinAndMax(500 + round, 3000);
					ip.createImage();
				}
				ip.setColorModel(cm[round & 1]);
				ip.updateComposite(rgb, 1 + round % 7);
			}
		}
	}

	private static final int ROUNDS = 42;

	/** Makes the stacks compared with ImageJ's (others in tests). */
	interface Factory {
		ImageStack stack(int width, int height, ColorModel cm);
	}

	/** Draws small planes of each type in every mode, by ImageJ's classes and by the factory's, and compares what is seen and what is left in the processors. */
	static boolean drawsLikeImageJ(Factory factory) {
		int w = 24, h = 16;
		Random r = new Random(7);
		ImageStack two = new ImageStack(1, 1);
		two.addSlice(null, new byte[1]);
		two.addSlice(null, new byte[1]);
		FastPlanes.numbered = two.getProcessor(2).getSliceNumber() == 2;
		for (int bits = 8; bits <= 32; bits *= 2) {
			Object[] planes = new Object[2];
			for (int k = 0; k < 2; k++) {
				planes[k] = bits == 8 ? new byte[w * h] : bits == 16 ? new short[w * h] : (Object) new float[w * h];
				for (int i = 0; i < w * h; i++) {
					int v = r.nextInt(4) == 0 ? r.nextInt(65536) : r.nextInt(300);
					if (bits == 8) Array.setByte(planes[k], i, (byte) v);
					else if (bits == 16) Array.setShort(planes[k], i, (short) v);
					else Array.setFloat(planes[k], i, i == 5 ? Float.NaN : v * 0.5f - 20);
				}
			}
			ImageStack a = new ImageStack(w, h, null), b = factory.stack(w, h, null);
			for (Object p : planes) {
				a.addSlice(null, p);
				b.addSlice(null, p);
			}
			ImageProcessor x = null, y = null;
			for (int step = 0; step < 10; step++) {
				if (step == 0 || step == 2) {
					x = a.getProcessor(2);
					y = b.getProcessor(2);
					if (!same(x, y)) return false;
				}
				for (ImageProcessor ip : new ImageProcessor[] { x, y }) {
					switch (step) {
						case 1:
							// (every second value of 16 and 32 bits halfway between two of 8: rounding shows)
							ip.setMinAndMax(10, bits == 8 ? 201 : bits == 16 ? 521 : 520);
							(ip == x ? a : b).update(ip);
							break;
						case 3: ip.setColorModel(LUT.createLutFromColor(Color.orange)); break;
						case 4:
							ip.setLutAnimation(true);
							ip.setPixels(planes[0]);
							break;
						case 5: ip.setThreshold(30, 90, ImageProcessor.RED_LUT); break;
						case 6: ip.setThreshold(40, 150, ImageProcessor.BLACK_AND_WHITE_LUT); break;
						case 7: ip.resetThreshold(); break;
						case 8: ip.invertLut(); break;
						case 9: ip.setMinAndMax(ip.getMin(), 300); break; // (the maximum alone)
						default:
					}
				}
				// (before the first composite of a processor, after it, and in between)
				if (step != 0 && !Arrays.equals(shown(x.createImage()), shown(y.createImage()))) return false;
				// (each mode once the last, whose state is compared)
				for (int k = 0; k <= 8; k++) {
					int mode = (step + k) % 9;
					int[] u = new int[w * h];
					for (int i = 0; i < u.length; i++) u[i] = r.nextInt();
					int[] v = u.clone();
					x.updateComposite(u, mode);
					y.updateComposite(v, mode);
					if (!Arrays.equals(u, v)) return false;
				}
				if (!same(x, y)) return false;
			}
		}
		return true;
	}

	/** The colors of an image, pixel by pixel. */
	static int[] shown(Image image) {
		BufferedImage b = (BufferedImage) image;
		return b.getRGB(0, 0, b.getWidth(), b.getHeight(), null, 0, b.getWidth());
	}

	/**
	 * Whether two processors hold the same: every field of ImageJ's classes, but
	 * for the four in which it keeps a composite's plane and colors, which show
	 * in the next composite. Slow: for the check and the tests.
	 */
	static boolean same(ImageProcessor x, ImageProcessor y) {
		try {
			for (Class<?> c = x.getClass(); c != Object.class; c = c.getSuperclass())
				for (Field f : c.getDeclaredFields()) {
					String name = f.getName();
					if (Modifier.isStatic(f.getModifiers()) || name.equals("bytes") || name.equals("reds") || name.equals("greens") || name.equals("blues")) continue;
					f.setAccessible(true);
					if (!same(f.get(x), f.get(y))) return false;
				}
			Field cm = ImageProcessor.class.getDeclaredField("cm"), cm2 = ImageProcessor.class.getDeclaredField("cm2");
			cm.setAccessible(true);
			cm2.setAccessible(true);
			return (cm.get(x) == cm2.get(x)) == (cm.get(y) == cm2.get(y));
		}
		catch (ReflectiveOperationException e) {
			return false;
		}
	}

	private static boolean same(Object a, Object b) {
		if (a == b) return true;
		if (a == null || b == null || a.getClass() != b.getClass()) return false;
		if (a instanceof Number || a instanceof Boolean || a instanceof IndexColorModel) return a.equals(b);
		if (a.getClass().isArray()) return Arrays.deepEquals(new Object[] { a }, new Object[] { b });
		return true; // (an image and its raster: they are compared as shown)
	}
}
