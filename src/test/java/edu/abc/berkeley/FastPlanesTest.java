package edu.abc.berkeley;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.awt.Color;
import java.awt.Image;
import java.awt.Rectangle;
import java.awt.image.ColorModel;
import java.awt.image.IndexColorModel;
import java.io.File;
import java.lang.reflect.Modifier;
import java.util.Objects;
import java.util.Random;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import ij.CompositeImage;
import ij.IJ;
import ij.ImagePlus;
import ij.ImageStack;
import ij.ParallelVirtualStack;
import ij.VirtualStack;
import ij.plugin.HyperStackConverter;
import ij.plugin.ParallelFolderOpener;
import ij.process.ByteProcessor;
import ij.process.FloatProcessor;
import ij.process.ImageProcessor;
import ij.process.LUT;
import ij.process.ShortProcessor;

/** The processors that draw with every core draw, and keep, what ImageJ's do. */
public class FastPlanesTest {

	/** Just above the size from which planes are drawn so, in pieces of unequal length. */
	private static final int W = 421, H = 323;

	@Rule
	public TemporaryFolder tmp = new TemporaryFolder();

	@Before
	public void everyLoop() {
		// (the same work on any machine)
		FastDrawing.cores = 4;
		FastPlanes.checked = false;
		FastDrawing.compiled = false;
		FastDrawing.prepare();
		assertTrue("this ImageJ draws like FastDrawing", FastPlanes.checked && FastDrawing.compiled);
	}

	@After
	public void asBefore() {
		System.clearProperty("pfv.forceVirtual");
		FastDrawing.cores = Runtime.getRuntime().availableProcessors();
		FastPlanes.checked = FastDrawing.compiled = false;
	}

	// --- Random use, step by step ---

	private static final float[] ODD = { Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, -0f, Float.MAX_VALUE };

	private static Object pixels(Random r, int bits) {
		int kind = r.nextInt(4), n = W * H;
		if (bits == 8) {
			byte[] p = new byte[n];
			r.nextBytes(p);
			return p;
		}
		if (bits == 16) {
			short[] p = new short[n];
			for (int i = 0; i < n; i++) p[i] = (short) (kind == 0 ? r.nextInt(65536) : kind == 1 ? 100 + r.nextInt(400) : kind == 2 ? 777 : 65000 + r.nextInt(536));
			return p;
		}
		float[] p = new float[n];
		for (int i = 0; i < n; i++) p[i] = kind == 0 ? r.nextFloat() : kind == 1 ? r.nextInt() * 1e-3f : kind == 2 ? -3f : r.nextInt(50) == 0 ? ODD[r.nextInt(5)] : r.nextFloat() * 1000 - 500;
		return p;
	}

	private static Object copy(Object p) {
		return p instanceof byte[] ? ((byte[]) p).clone() : p instanceof short[] ? ((short[]) p).clone() : ((float[]) p).clone();
	}

	private static ColorModel lut(Random r) {
		int k = r.nextInt(4);
		if (k < 2) {
			Color[] c = { Color.red, Color.green, Color.blue, Color.white, Color.cyan, Color.magenta, Color.yellow };
			LUT l = LUT.createLutFromColor(c[r.nextInt(c.length)]);
			return k == 0 ? l : l.createInvertedLut();
		}
		// (now and then with fewer colors than a plane has values: ImageJ fails then)
		int size = r.nextInt(8) == 0 ? 200 : 256;
		byte[] a = new byte[size], b = new byte[size], c = new byte[size];
		r.nextBytes(a);
		r.nextBytes(b);
		r.nextBytes(c);
		return new IndexColorModel(8, size, a, b, c);
	}

	private static String compose(ImageProcessor ip, int[] rgb, int mode) {
		try {
			ip.updateComposite(rgb, mode);
			return null;
		}
		catch (RuntimeException e) {
			return e.getClass().getName();
		}
	}

	private static String step(Random r, ImageProcessor[] xy, int bits) {
		int kind = r.nextInt(15), m = r.nextInt(50), mode = r.nextInt(4);
		double lo = r.nextInt(3000) - 500, hi = lo + r.nextInt(3000), u = r.nextDouble(), v = r.nextDouble();
		Object p = kind == 0 ? pixels(r, bits) : null;
		ColorModel cm = kind == 5 ? lut(r) : null;
		String what = null;
		for (int k = 0; k < 2; k++) {
			ImageProcessor ip = xy[k];
			switch (kind) {
				case 0: ip.setPixels(k == 0 ? p : copy(p)); what = "setPixels"; break;
				case 1: ip.setMinAndMax(lo, hi); what = "setMinAndMax"; break;
				case 2: ip.resetMinAndMax(); what = "resetMinAndMax"; break;
				case 3: {
					double t1 = ip.getMin() + u * (ip.getMax() - ip.getMin());
					ip.setThreshold(t1, t1 + v * (ip.getMax() - t1), mode);
					what = "setThreshold " + mode;
					break;
				}
				case 4: ip.resetThreshold(); what = "resetThreshold"; break;
				case 5: ip.setColorModel(cm); what = "setColorModel"; break;
				case 6: ip.add(m); what = "add"; break;
				case 7: if (ip.getColorModel() instanceof IndexColorModel && ((IndexColorModel) ip.getColorModel()).getMapSize() == 256) ip.invertLut(); what = "invertLut"; break;
				case 8: ip.setLutAnimation(m > 25); what = "setLutAnimation " + (m > 25); break;
				case 9: ip.snapshot(); ip.multiply(1.5); if (m > 25) ip.reset(); what = "snapshot"; break;
				case 10: xy[k] = (ImageProcessor) ip.clone(); what = "clone"; break;
				case 11: ip.setSnapshotPixels(null); ip.setPixels(ip.getPixels()); what = "the same pixels"; break;
				case 12: ip.setMinAndMax(ip.getMin(), hi); what = "the maximum alone"; break;
				default: what = "nothing";
			}
		}
		return what;
	}

	/** Every way of drawing, after every change that ImageJ's commands make, also when the loops become compiled half way. */
	@Test
	public void drawsAndKeepsWhatImageJDoes() {
		for (int round = 0; round < 18; round++) {
			Random r = new Random(100 + round);
			int bits = 8 << round % 3, compiledFrom = round % 4 == 0 ? r.nextInt(12) : 0;
			Object p = pixels(r, bits);
			ColorModel cm = r.nextBoolean() ? null : lut(r);
			FastDrawing.compiled = compiledFrom == 0;
			ImageStack a = new ImageStack(W, H, cm), b = FastPlanes.stack(W, H, cm);
			a.addSlice(null, p);
			b.addSlice(null, copy(p));
			ImageProcessor[] xy = { a.getProcessor(1), b.getProcessor(1) };
			String at = "round " + round + ", " + bits + " bits:";
			for (int step = 0; step < 14; step++) {
				if (step == compiledFrom) FastDrawing.compiled = true;
				at += " " + step(r, xy, bits);
				ImageProcessor x = xy[0], y = xy[1];
				assertTrue(at, y.getClass() != x.getClass() && x.getClass().isInstance(y));
				assertTrue(at + ": state", FastDrawing.same(x, y));
				if (r.nextInt(3) > 0) {
					Image i = null, j = null;
					String ex = null, ey = null;
					try { i = x.createImage(); } catch (RuntimeException e) { ex = e.getClass().getName(); }
					try { j = y.createImage(); } catch (RuntimeException e) { ey = e.getClass().getName(); }
					assertEquals(at, ex, ey);
					if (i != null && ((IndexColorModel) x.getCurrentColorModel()).getMapSize() == 256) assertArrayEquals(at + ": image", FastDrawing.shown(i), FastDrawing.shown(j));
				}
				for (int k = 0; k < 3; k++) {
					int mode = r.nextInt(9);
					int[] u = new int[W * H];
					for (int i = 0; i < u.length; i++) u[i] = r.nextInt();
					int[] v = u.clone();
					String ex = compose(x, u, mode), ey = compose(y, v, mode);
					assertEquals(at + ": mode " + mode, ex, ey);
					// (one that failed is not shown; how far it came is not compared)
					if (ex == null) assertArrayEquals(at + ": mode " + mode, u, v);
				}
				assertTrue(at + ": state after drawing", FastDrawing.same(x, y));
				if (r.nextInt(3) == 0) copies(at, x, y);
			}
		}
	}

	/** With setLutAnimation(true), ImageJ makes the next composite of an 8-bit plane from the plane before, whatever was set since; also when that was drawn by its own loops. */
	@Test
	public void anEightBitPlaneTakenAgain() {
		for (int from = 0; from < 2; from++) {
			Random r = new Random(5);
			byte[] p = (byte[]) pixels(r, 8), q = (byte[]) pixels(r, 8);
			int[][] seen = new int[2][W * H];
			FastDrawing.compiled = from == 0;
			for (int k = 0; k < 2; k++) {
				ImageStack s = k == 0 ? new ImageStack(W, H, null) : FastPlanes.stack(W, H, null);
				s.addSlice(null, p);
				ImageProcessor ip = s.getProcessor(1);
				ip.updateComposite(seen[k], ImageProcessor.SET_FIRST_CHANNEL);
				FastDrawing.compiled = true;
				ip.setLutAnimation(true);
				ip.setPixels(q);
				ip.updateComposite(seen[k], ImageProcessor.SET_FIRST_CHANNEL);
				FastDrawing.compiled = from == 0;
				assertEquals("the plane before", p[7] & 0xff, seen[k][7] & 0xff);
			}
			assertArrayEquals(seen[0], seen[1]);
		}
	}

	/** Colors set while ImageJ still draws, which it goes on with in composites after a createImage (see FastDrawing), are gone on with once the loops are compiled. */
	@Test
	public void colorsSetBeforeTheLoopsAreCompiled() {
		Color[] set = { Color.red, Color.green, Color.blue };
		for (int bits = 8; bits <= 32; bits *= 2) {
			// (every value from the least to the greatest, so that the colors show)
			ImageProcessor ramp = new FloatProcessor(W, H);
			for (int i = 0; i < W * H; i++) ramp.setf(i, i % 256);
			Object p = (bits == 8 ? ramp.convertToByteProcessor(false) : bits == 16 ? ramp.convertToShort(false) : ramp).getPixels();
			int[][] seen = new int[2][W * H];
			for (int k = 0; k < 2; k++) {
				FastDrawing.compiled = false;
				ImageStack s = k == 0 ? new ImageStack(W, H, null) : FastPlanes.stack(W, H, null);
				s.addSlice(null, p);
				ImageProcessor ip = s.getProcessor(1);
				for (Color c : set) {
					ip.setColorModel(LUT.createLutFromColor(c));
					// (the last is taken by the image alone)
					if (c == Color.blue) ip.createImage();
					else ip.updateComposite(seen[k], ImageProcessor.SET_FIRST_CHANNEL);
				}
				FastDrawing.compiled = true;
				ip.updateComposite(seen[k], ImageProcessor.SET_FIRST_CHANNEL);
			}
			assertArrayEquals(bits + " bits", seen[0], seen[1]);
		}
	}

	/** What commands make of a processor is ImageJ's, in class, pixels and state. */
	private static void copies(String at, ImageProcessor x, ImageProcessor y) {
		if (((IndexColorModel) x.getCurrentColorModel()).getMapSize() != 256) return;
		ImageProcessor[][] made = new ImageProcessor[2][];
		for (int k = 0; k < 2; k++) {
			ImageProcessor ip = k == 0 ? x : y;
			ip.setRoi(new Rectangle(5, 9, W / 2, H / 3));
			ImageProcessor part = ip.crop();
			ip.resetRoi();
			made[k] = new ImageProcessor[] { part, ip.crop(), ip.duplicate(), ip.createProcessor(7, 5), ip.convertToByte(true), ip.convertToShort(true), ip.convertToFloat(), ip.convertToRGB(), ip.resize(40, 30) };
		}
		for (int k = 0; k < made[0].length; k++) {
			// (a conversion to its own type is the processor itself)
			if (made[0][k] == x) assertSame(at, y, made[1][k]);
			else {
				assertEquals(at + ": copy " + k, made[0][k].getClass(), made[1][k].getClass());
				assertTrue(at + ": copy " + k, FastDrawing.same(made[0][k], made[1][k]));
			}
		}
		assertArrayEquals(at, x.getHistogram(), y.getHistogram());
		assertTrue(at + ": state after copies", FastDrawing.same(x, y));
	}

	// --- The check at the start ---

	/** ImageJ's processors, but for one thing wrong. */
	private static ImageStack wrong(int w, int h, ColorModel cm, final String how) {
		return new ImageStack(w, h, cm) {
			@Override
			public ImageProcessor getProcessor(int n) {
				final ImageProcessor ip = super.getProcessor(n);
				if (how.equals("range") && ip.getBitDepth() == 32 && ip.getMax() == 520) ip.setMinAndMax(10, 519);
				if (!(ip instanceof ShortProcessor)) return ip;
				if (how.equals("slice")) ip.setSliceNumber(7);
				ShortProcessor s = new ShortProcessor(ip.getWidth(), ip.getHeight(), (short[]) ip.getPixels(), getColorModel()) {
					@Override
					public void updateComposite(int[] rgb, int mode) {
						if (how.equals("method")) throw new NoSuchMethodError("updateComposite");
						super.updateComposite(rgb, mode);
						if (how.equals("pixel") && mode == MIN_PROJECTION) rgb[200] ^= 1;
						if (how.equals("state") && mode == MAX_PROJECTION) lutAnimation = true;
					}

					@Override
					public Image createImage() {
						Image i = super.createImage();
						if (how.equals("image")) pixels8[100]++;
						return i;
					}
				};
				if (ip.getSliceNumber() > 1) s.setSliceNumber(ip.getSliceNumber());
				if (ip.getMax() == 521) s.setMinAndMax(10, 521);
				return s;
			}
		};
	}

	/** An ImageJ that draws otherwise, or lacks a method, gets its own processors. */
	@Test
	public void imageJsWhereAnythingDiffers() {
		for (String how : new String[] { "pixel", "state", "image", "slice", "range", "method" }) {
			FastPlanes.checked = FastDrawing.compiled = false;
			FastDrawing.prepare((w, h, cm) -> wrong(w, h, cm, how));
			assertFalse(how, FastPlanes.checked || FastDrawing.compiled);
			onlyImageJs();
		}
		// (it is the one thing that is found: without it, all is well)
		FastDrawing.prepare((w, h, cm) -> wrong(w, h, cm, "nothing"));
		assertTrue(FastPlanes.checked && FastDrawing.compiled);
	}

	private static void onlyImageJs() {
		for (Object p : new Object[] { new byte[W * H], new short[W * H], new float[W * H] }) {
			ImageStack s = FastPlanes.stack(W, H, null);
			s.addSlice(null, p);
			Class<?> c = p instanceof byte[] ? ByteProcessor.class : p instanceof short[] ? ShortProcessor.class : FloatProcessor.class;
			assertSame(c, s.getProcessor(1).getClass());
			assertEquals(null, FastPlanes.processor(W, H, p, null, 0));
		}
	}

	/** Until the start-up thread has checked them, and without it, every plane is ImageJ's; small ones and RGB always are. */
	@Test
	public void imageJsUntilChecked() {
		FastPlanes.checked = FastDrawing.compiled = false;
		onlyImageJs();
		FastPlanes.checked = FastDrawing.compiled = true;
		assertSame(ImageStack.class, FastPlanes.stack(256, 511, null).getClass());
		assertEquals(null, FastPlanes.processor(256, 511, new short[256 * 511], null, 0));
		ImageStack rgb = FastPlanes.stack(W, H, null);
		rgb.addSlice(null, new int[W * H]);
		assertSame(ij.process.ColorProcessor.class, rgb.getProcessor(1).getClass());
	}

	/** Scripts find a class's methods by reflection: they may call those of a class that is public only. */
	@Test
	public void scriptsMayCallThem() {
		for (Object p : new Object[] { new byte[W * H], new short[W * H], new float[W * H] }) {
			ImageStack s = FastPlanes.stack(W, H, null);
			s.addSlice(null, p);
			assertTrue(Modifier.isPublic(s.getClass().getModifiers()));
			assertTrue(Modifier.isPublic(s.getProcessor(1).getClass().getModifiers()));
		}
	}

	// --- The stack ---

	private static void sameProcessors(String at, ImageStack a, ImageStack b) {
		assertEquals(at, a.getSize(), b.getSize());
		for (int n = 1; n <= a.getSize(); n++) assertTrue(at + ", slice " + n, FastDrawing.same(a.getProcessor(n), b.getProcessor(n)));
		for (int n : new int[] { 0, a.getSize() + 1 }) {
			String ea = null, eb = null;
			try { a.getProcessor(n); } catch (IllegalArgumentException e) { ea = e.getMessage(); }
			try { b.getProcessor(n); } catch (IllegalArgumentException e) { eb = e.getMessage(); }
			assertTrue(at, ea != null && Objects.equals(ea, eb));
		}
	}

	/** Its processors hold what those of ImageJ's stack hold, whatever was done to the stack. */
	@Test
	public void theStacksProcessors() {
		Random r = new Random(3);
		for (int bits : new int[] { 8, 16, 32 }) for (int other : new int[] { 8, 16, 32 }) for (int size : new int[] { 0, 9 }) {
			String at = bits + " bits, then " + other + ", " + size;
			ImageStack a = new ImageStack(W, H, null), b = FastPlanes.stack(W, H, null);
			assertFalse(b.isVirtual());
			assertTrue(ParallelVirtualStack.givesOwnArrays(b));
			Object p = pixels(r, bits), q = pixels(r, bits);
			ImageStack one = new ImageStack(W - size, H);
			one.addSlice(null, size == 0 ? pixels(r, other) : other == 8 ? new byte[(W - size) * H] : other == 16 ? new short[(W - size) * H] : (Object) new float[(W - size) * H]);
			for (ImageStack s : new ImageStack[] { a, b }) {
				s.setBitDepth(bits);
				ImageProcessor first = one.getProcessor(1);
				first.setMinAndMax(3, 180);
				s.addSlice("first", first);
				s.addSlice("p", p);
			}
			sameProcessors(at + " added", a, b);
			for (ImageStack s : new ImageStack[] { a, b }) {
				ImageProcessor ip = s.getProcessor(2);
				ip.setMinAndMax(20, 90);
				ip.setCalibrationTable(bits == 32 ? null : new float[bits == 8 ? 256 : 65536]);
				ip.setColorModel(LUT.createLutFromColor(Color.green));
				s.update(ip);
				s.update(null);
			}
			sameProcessors(at + " updated", a, b);
			for (ImageStack s : new ImageStack[] { a, b }) {
				ImageProcessor ip = s.getProcessor(1);
				ip.setMinAndMax(0, 0);
				s.update(ip);
				s.setPixels(q, 1);
				s.addSlice("between", s.getProcessor(2), 1);
				s.deleteSlice(3);
			}
			sameProcessors(at + " changed", a, b);
			for (ImageStack s : new ImageStack[] { a, b }) {
				while (s.getSize() > 0) s.deleteLastSlice();
				ImageProcessor ip = new ShortProcessor(W, H);
				ip.set(7, 1234);
				s.addSlice("anew", ip);
			}
			sameProcessors(at + " anew", a, b);
			assertSame(ImageStack.class, b.duplicate().getClass());
		}
	}

	// --- Whole images ---

	/** 4 channels, 3 z, 2 time points. */
	private static ImagePlus hyperstack(int bits) {
		ImageStack s = new ImageStack(W, H);
		Random r = new Random(bits);
		for (int n = 0; n < 24; n++) {
			ImageProcessor ip = new FloatProcessor(W, H);
			for (int i = 0; i < W * H; i++) ip.setf(i, (i % W + n * 9) % 200 + r.nextInt(50));
			s.addSlice(null, bits == 8 ? ip.convertToByteProcessor(false) : bits == 16 ? ip.convertToShort(false) : ip);
		}
		return HyperStackConverter.toHyperStack(new ImagePlus("made", s), 4, 3, 2, "xyczt", "composite");
	}

	/** The colors of every step along z and t, of a channel turned off, of another range, and of ImageJ's other modes. */
	private static int[][] played(ImagePlus imp) {
		assertTrue(imp.isComposite());
		CompositeImage c = (CompositeImage) imp;
		int[][] seen = new int[16][];
		int k = 0;
		for (int t = 1; t <= 2; t++) for (int z = 1; z <= 3; z++) {
			imp.setPositionWithoutUpdate(1, z, t);
			seen[k++] = seen(imp);
		}
		imp.setPositionWithoutUpdate(3, 2, 1);
		imp.getProcessor().setMinAndMax(60, 190);
		seen[k++] = seen(imp);
		c.setChannelLut(LUT.createLutFromColor(Color.orange), 3);
		seen[k++] = seen(imp);
		c.getActiveChannels()[1] = false;
		seen[k++] = seen(imp);
		for (String projection : new String[] { "Max", "Min", "Invert", "Sum" }) {
			imp.setProp("CompositeProjection", projection);
			seen[k++] = seen(imp);
		}
		for (int mode : new int[] { IJ.COLOR, IJ.GRAYSCALE, IJ.COMPOSITE }) {
			c.setMode(mode);
			imp.setPositionWithoutUpdate(2, 3, 2);
			seen[k++] = seen(imp);
		}
		return seen;
	}

	private static int[] seen(ImagePlus imp) {
		imp.updateImage();
		return FastDrawing.shown(imp.getImage());
	}

	/** A composite of a TIFF, a Zarr and a folder, in memory and virtual, step by step as ImageJ's own classes show it. */
	@Test
	public void compositesOfFiles() throws Exception {
		Natives.required();
		for (int bits : new int[] { 8, 16, 32 }) {
			ImagePlus made = hyperstack(bits);
			File tif = new File(tmp.getRoot(), bits + ".tif"), zarr = new File(tmp.getRoot(), bits + ".zarr"), dir = tmp.newFolder("folder" + bits);
			PWT.write(made, tif.getPath());
			PWZ.write(made, zarr);
			for (int n = 1; n <= 24; n++) PWT.write(new ImagePlus("plane", made.getStack().getProcessor(n)), new File(dir, String.format("p%02d.tif", n)).getPath());
			for (File f : new File[] { tif, zarr, dir }) for (int virtual = 0; virtual < (f == dir ? 1 : 2); virtual++) {
				String at = f.getName() + (virtual == 1 ? " virtual" : "");
				if (virtual == 1) System.setProperty("pfv.forceVirtual", "true");
				int[][][] seen = new int[3][][];
				for (int how = 0; how < 3; how++) {
					// ImageJ's; these; and these from the check on, compiled while the image is shown
					FastPlanes.checked = how > 0;
					FastDrawing.compiled = how == 1;
					ImagePlus imp = f == dir ? ParallelFolderOpener.open(dir.getPath(), "nohyperstack", null) : f == tif ? new PRT(f.getPath(), false).getImp() : new PRZ(f.getPath(), false).getImp();
					assertEquals(at, 24, imp.getStackSize());
					assertEquals(at, virtual == 1, imp.getStack() instanceof VirtualStack);
					assertTrue(at, ParallelVirtualStack.givesOwnArrays(imp.getStack()));
					if (!imp.isComposite()) imp = HyperStackConverter.toHyperStack(imp, 4, 3, 2, "xyczt", "composite");
					String c = imp.getProcessor().getClass().getName(), c2 = imp.getStack().getProcessor(5).getClass().getName();
					assertEquals(at + ": " + c, how > 0, c.contains("FastDrawing"));
					assertEquals(at + ": " + c2, how > 0, c2.contains("FastDrawing"));
					if (how == 2) {
						seen(imp);
						FastDrawing.compiled = true;
					}
					seen[how] = played(imp);
				}
				System.clearProperty("pfv.forceVirtual");
				for (int k = 0; k < seen[0].length; k++) for (int how = 1; how < 3; how++) assertArrayEquals(at + ", view " + k, seen[0][k], seen[how][k]);
			}
		}
	}
}
