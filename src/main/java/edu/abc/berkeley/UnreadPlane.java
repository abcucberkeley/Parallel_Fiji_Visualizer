package edu.abc.berkeley;

import java.awt.image.BufferedImage;
import java.awt.image.ColorModel;
import java.lang.ref.WeakReference;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import ij.ImagePlus;
import ij.process.ByteProcessor;
import ij.process.ColorProcessor;
import ij.process.FloatProcessor;
import ij.process.ImageProcessor;
import ij.process.ShortProcessor;

/**
 * ImageJ's processors, but that they know when the pixels they were given are an
 * empty plane in the place of one that cannot be read (see FailedStep). An image
 * has one processor, the one that its stack gave it first, and ImageJ puts the
 * pixels of each slice into that. It reads nothing while the image stays at a
 * slice: who takes the pixels of the slice shown (Measure, a macro's getValue, a
 * script) would have the empty plane's zeros for data, and nobody asks the stack.
 * So the processor asks FailedStep, which reads the slice again or throws. Who only
 * draws them gets them. With a plane that was read, each is ImageJ's own.
 * Without a guard are the planes of a stack in memory, which are never empty.
 */
public final class UnreadPlane {
	private UnreadPlane() { }

	/** What cannot be read: who takes the pixels of a processor that has the empty plane for it is told of here: that puts the plane into it, or throws. */
	interface Lost {
		void taken(Guard by);

		/** The processor has other pixels now. */
		void left(Guard by);
	}

	/** An empty plane, known by its array, which ImageJ hands from processor to processor. */
	private static final class Empty extends WeakReference<Object> {
		final Lost lost;

		Empty(Object pixels, Lost lost) {
			super(pixels);
			this.lost = lost;
		}
	}

	private static final List<Empty> EMPTIES = new CopyOnWriteArrayList<Empty>();

	/** ip, which is one of these, has an empty plane in the place of what is lost. */
	static ImageProcessor empty(ImageProcessor ip, Lost lost) {
		EMPTIES.removeIf(e -> e.get() == null);
		EMPTIES.add(new Empty(raw(ip), lost));
		((Plane) ip).guard().empty = lost;
		return ip;
	}

	/** What a processor knows of its pixels. Weak, as threads keep it. */
	static final class Guard extends WeakReference<ImageProcessor> {
		/** Set while the processor has an empty plane. */
		volatile Lost empty;
		/** The thread that asked it for its pixels last and has asked no other since: a loop asks on and on, and LAST takes three times as long as the rest. */
		Thread by;

		Guard(ImageProcessor ip) {
			super(ip);
		}
	}

	interface Plane {
		Guard guard();

		/** Without its guard from now on: its image is in memory (see Opening). */
		void free();

		/** Its pixels, whoever asks. */
		Object raw();
	}

	/** The pixels of ip, whoever asks: also an empty plane. */
	public static Object raw(ImageProcessor ip) {
		return ip instanceof Plane ? ((Plane) ip).raw() : ip.getPixels();
	}

	/** The image's planes are all in memory now, and none of them is an empty one: its processor, which it keeps, is as fast as ImageJ's own again. */
	static void free(ImagePlus imp) {
		for (Object ip : FailedStep.processors(imp)) if (ip instanceof Plane && emptyOf((ImageProcessor) ip) == null) ((Plane) ip).free();
	}

	/** The guard of ip if it has an empty plane, else null. Known by the array for one that a plugin put into the image in the place of ours. */
	static Guard emptyOf(ImageProcessor ip) {
		Guard g = ip instanceof Plane ? ((Plane) ip).guard() : null;
		if (g != null) return g.empty == null ? null : g;
		Object pixels = ip == null || EMPTIES.isEmpty() ? null : ip.getPixels();
		if (pixels == null) return null;
		g = new Guard(ip);
		return comes(g, pixels) == null ? null : g;
	}

	/** What a thread did last: the processor that it asked for its pixels, that whose pixels it gave to a virtual stack, and the slice it gave them for. */
	private static final class Last {
		Guard asked, handed;
		int slice;

		void forget(Thread t) {
			if (asked != null && asked.by == t) asked.by = null;
			asked = null;
		}
	}

	private static final ThreadLocal<Last> LAST = ThreadLocal.withInitial(Last::new);

	/**
	 * ImageJ's setSlice hands the pixels of the image's processor to the stack, for the slice
	 * that it leaves, just before it asks for the new one: so the stack knows the processor of an
	 * image that it cannot know, as a script made it and never showed it.
	 */
	public static void handed(Object pixels, int n) {
		Last last = LAST.get();
		ImageProcessor ip = last.asked == null ? null : last.asked.get();
		last.handed = ip != null && raw(ip) == pixels ? last.asked : null;
		last.forget(Thread.currentThread());
		last.slice = n;
	}

	/** That processor, once; or null. */
	static ImageProcessor handedBy() {
		Last last = LAST.get();
		Guard g = last.handed;
		last.handed = null;
		return g == null ? null : g.get();
	}

	/** And the slice left (0: none yet). */
	static int leftSlice() {
		return LAST.get().slice;
	}

	/** The processor of a plane that was read. */
	public static ImageProcessor processor(int width, int height, Object pixels, ColorModel cm) {
		if (pixels instanceof byte[]) return new Bytes(width, height, (byte[]) pixels, cm, true);
		if (pixels instanceof short[]) return new Shorts(width, height, (short[]) pixels, cm, true);
		if (pixels instanceof int[]) return new Colors(width, height, (int[]) pixels);
		return new Floats(width, height, (float[]) pixels, cm, true);
	}

	// --- The processors. Overridden is what gives pixels away, as far as ImageJ lets it be (get and getf of an
	// index are final): the same lines in each, as Java has no other way. Without a guard is what ImageJ's
	// constructors call, and a plane in memory. Public, as a script calls their methods by reflection.

	/** The pixels are taken from the processor with this guard. */
	static void taken(Guard g) {
		if (g != null && g.empty != null) asks(g);
	}

	/** Again if another thread has brought the image to the next lost slice meanwhile (it had its lock): that one's empty plane is no data either. */
	private static void asks(Guard g) {
		for (Lost was = null, lost = g.empty; lost != null && lost != was; lost = g.empty) {
			was = lost;
			lost.taken(g);
		}
	}

	/** One of ImageJ's commands is about to change the pixels, or to read them by the final methods: this is what it calls before. */
	private static void by(Guard g, String command) {
		if (g == null || g.empty == null) return;
		for (StackTraceElement f : new Throwable().getStackTrace())
			if (f.getClassName().equals(command)) {
				taken(g);
				return;
			}
	}

	/** Its array p too, by getPixels (see handed). Asked after p was read: another thread's step may be putting an empty plane there. */
	private static Object array(Plane by, Object p) {
		Guard g = by.guard();
		if (g == null) return p;
		asked(g);
		for (Lost was = null, lost = g.empty; lost != null && lost != was; lost = g.empty) {
			was = lost;
			lost.taken(g);
			asked(g);
			p = by.raw();
		}
		return p;
	}

	private static void asked(Guard g) {
		Thread t = Thread.currentThread();
		if (g.by == t) return;
		Last last = LAST.get();
		last.forget(t);
		last.asked = g;
		g.by = t;
	}

	/** It is about to be given these pixels. If they are an empty plane's this is noted before, and that it has others after that (see given): who takes them on another thread meanwhile is asked once too often, not once too little. */
	private static Lost comes(Guard g, Object pixels) {
		if (g != null) for (Empty e : EMPTIES) if (pixels != null && e.get() == pixels) return g.empty = e.lost;
		return null;
	}

	private static void given(Guard g, Lost is) {
		Lost was = g == null ? null : g.empty;
		if (is != null || was == null) return;
		g.empty = null;
		was.left(g);
	}

	public static class Bytes extends ByteProcessor implements Plane {
		private Guard guard;

		Bytes(int width, int height, byte[] pixels, ColorModel cm, boolean guarded) {
			super(width, height, pixels, cm);
			if (guarded) guard = new Guard(this);
		}

		@Override public final Guard guard() { return guard; }
		@Override public final void free() { guard = null; }

		@Override public final Object raw() { return super.getPixels(); }

		@Override public Object getPixels() { return array(this, super.getPixels()); }

		/** With a guard of its own, as it is given other pixels by itself, and marked by the array that it has now: another thread's step may come between. */
		@Override public Object clone() { Bytes c = (Bytes) super.clone(); if (c.guard != null) comes(c.guard = new Guard(c), c.raw()); return c; }

		@Override public synchronized void setPixels(Object pixels) { Lost is = comes(guard, pixels); super.setPixels(pixels); given(guard, is); }

		/** The last thing that ImageJ's getProcessor() does before it hands this over. */
		@Override public void setCalibrationTable(float[] table) { super.setCalibrationTable(table); taken(guard); }

		@Override public Object getPixelsCopy() { taken(guard); return super.getPixelsCopy(); }

		@Override public int getPixel(int x, int y) { taken(guard); return super.getPixel(x, y); }

		@Override public float getPixelValue(int x, int y) { taken(guard); return super.getPixelValue(x, y); }

		@Override public double getInterpolatedPixel(double x, double y) { taken(guard); return super.getInterpolatedPixel(x, y); }

		@Override public int[] getHistogram() { taken(guard); return super.getHistogram(); }

		@Override public void snapshot() { by(guard, "ij.plugin.filter.PlugInFilterRunner"); super.snapshot(); }

		@Override public double getMinThreshold() { by(guard, "ij.plugin.filter.ThresholdToSelection"); return super.getMinThreshold(); }

		/** A macro asks for it by is("binary"). */
		@Override public boolean isBinary() { taken(guard); return super.isBinary(); }

		@Override public ImageProcessor crop() { taken(guard); return super.crop(); }

		@Override public ImageProcessor duplicate() { taken(guard); return super.duplicate(); }

		@Override public ImageProcessor resize(int width, int height) { taken(guard); return super.resize(width, height); }

		@Override public BufferedImage getBufferedImage() { taken(guard); return super.getBufferedImage(); }

		@Override public FloatProcessor toFloat(int channel, FloatProcessor fp) { taken(guard); return super.toFloat(channel, fp); }
	}

	public static class Shorts extends ShortProcessor implements Plane {
		private Guard guard;

		Shorts(int width, int height, short[] pixels, ColorModel cm, boolean guarded) {
			super(width, height, pixels, cm);
			if (guarded) guard = new Guard(this);
		}

		@Override public final Guard guard() { return guard; }
		@Override public final void free() { guard = null; }

		@Override public final Object raw() { return super.getPixels(); }

		@Override public Object getPixels() { return array(this, super.getPixels()); }

		/** With a guard of its own, as it is given other pixels by itself, and marked by the array that it has now: another thread's step may come between. */
		@Override public Object clone() { Shorts c = (Shorts) super.clone(); if (c.guard != null) comes(c.guard = new Guard(c), c.raw()); return c; }

		@Override public void setPixels(Object pixels) { Lost is = comes(guard, pixels); super.setPixels(pixels); given(guard, is); }

		@Override public void setCalibrationTable(float[] table) { super.setCalibrationTable(table); taken(guard); }

		@Override public Object getPixelsCopy() { taken(guard); return super.getPixelsCopy(); }

		@Override public int getPixel(int x, int y) { taken(guard); return super.getPixel(x, y); }

		@Override public int get(int x, int y) { taken(guard); return super.get(x, y); }

		@Override public float getPixelValue(int x, int y) { taken(guard); return super.getPixelValue(x, y); }

		@Override public double getInterpolatedPixel(double x, double y) { taken(guard); return super.getInterpolatedPixel(x, y); }

		@Override public int[] getHistogram() { taken(guard); return super.getHistogram(); }

		@Override public void snapshot() { by(guard, "ij.plugin.filter.PlugInFilterRunner"); super.snapshot(); }

		/** The range of the pixels is found in them: a macro's resetMinAndMax and getMinAndMax measure it. */
		@Override public void resetMinAndMax() { taken(guard); super.resetMinAndMax(); }

		@Override public double getMinThreshold() { by(guard, "ij.plugin.filter.ThresholdToSelection"); return super.getMinThreshold(); }

		@Override public ImageProcessor crop() { taken(guard); return super.crop(); }

		@Override public ImageProcessor duplicate() { taken(guard); return super.duplicate(); }

		@Override public ImageProcessor resize(int width, int height) { taken(guard); return super.resize(width, height); }

		@Override public BufferedImage getBufferedImage() { taken(guard); return super.getBufferedImage(); }

		@Override public FloatProcessor toFloat(int channel, FloatProcessor fp) { taken(guard); return super.toFloat(channel, fp); }
	}

	public static class Floats extends FloatProcessor implements Plane {
		private Guard guard;

		Floats(int width, int height, float[] pixels, ColorModel cm, boolean guarded) {
			super(width, height, pixels, cm);
			if (guarded) guard = new Guard(this);
		}

		@Override public final Guard guard() { return guard; }
		@Override public final void free() { guard = null; }

		@Override public final Object raw() { return super.getPixels(); }

		@Override public Object getPixels() { return array(this, super.getPixels()); }

		/** With a guard of its own, as it is given other pixels by itself, and marked by the array that it has now: another thread's step may come between. */
		@Override public Object clone() { Floats c = (Floats) super.clone(); if (c.guard != null) comes(c.guard = new Guard(c), c.raw()); return c; }

		@Override public void setPixels(Object pixels) { Lost is = comes(guard, pixels); super.setPixels(pixels); given(guard, is); }

		@Override public void setCalibrationTable(float[] table) { super.setCalibrationTable(table); taken(guard); }

		@Override public Object getPixelsCopy() { taken(guard); return super.getPixelsCopy(); }

		@Override public int getPixel(int x, int y) { taken(guard); return super.getPixel(x, y); }

		@Override public int[] getPixel(int x, int y, int[] values) { taken(guard); return super.getPixel(x, y, values); }

		@Override public float getPixelValue(int x, int y) { taken(guard); return super.getPixelValue(x, y); }

		@Override public double getInterpolatedPixel(double x, double y) { taken(guard); return super.getInterpolatedPixel(x, y); }

		@Override public int[] getHistogram() { taken(guard); return super.getHistogram(); }

		@Override public void snapshot() { by(guard, "ij.plugin.filter.PlugInFilterRunner"); super.snapshot(); }

		@Override public void resetMinAndMax() { taken(guard); super.resetMinAndMax(); }

		/** ImageJ reads the array for it by a method that cannot be overridden here: saving as BMP, an automatic threshold. */
		@Override public ImageProcessor convertToByte(boolean doScaling) { taken(guard); return super.convertToByte(doScaling); }

		@Override public double getMinThreshold() { by(guard, "ij.plugin.filter.ThresholdToSelection"); return super.getMinThreshold(); }

		@Override public ImageProcessor crop() { taken(guard); return super.crop(); }

		@Override public ImageProcessor duplicate() { taken(guard); return super.duplicate(); }

		@Override public ImageProcessor resize(int width, int height) { taken(guard); return super.resize(width, height); }

		@Override public BufferedImage getBufferedImage() { taken(guard); return super.getBufferedImage(); }

		@Override public FloatProcessor toFloat(int channel, FloatProcessor fp) { taken(guard); return super.toFloat(channel, fp); }
	}

	public static final class Colors extends ColorProcessor implements Plane {
		private Guard guard;

		Colors(int width, int height, int[] pixels) {
			super(width, height, pixels);
			guard = new Guard(this);
		}

		@Override public final Guard guard() { return guard; }
		@Override public final void free() { guard = null; }

		@Override public final Object raw() { return super.getPixels(); }

		@Override public Object getPixels() { return array(this, super.getPixels()); }

		/** With a guard of its own, as it is given other pixels by itself, and marked by the array that it has now: another thread's step may come between. */
		@Override public Object clone() { Colors c = (Colors) super.clone(); if (c.guard != null) comes(c.guard = new Guard(c), c.raw()); return c; }

		@Override public void setPixels(Object pixels) { Lost is = comes(guard, pixels); super.setPixels(pixels); given(guard, is); }

		@Override public void setCalibrationTable(float[] table) { super.setCalibrationTable(table); taken(guard); }

		@Override public Object getPixelsCopy() { taken(guard); return super.getPixelsCopy(); }

		@Override public int getPixel(int x, int y) { taken(guard); return super.getPixel(x, y); }

		@Override public int[] getPixel(int x, int y, int[] values) { taken(guard); return super.getPixel(x, y, values); }

		@Override public float getPixelValue(int x, int y) { taken(guard); return super.getPixelValue(x, y); }

		@Override public double getInterpolatedPixel(double x, double y) { taken(guard); return super.getInterpolatedPixel(x, y); }

		@Override public int[] getHistogram() { taken(guard); return super.getHistogram(); }

		@Override public void snapshot() { by(guard, "ij.plugin.filter.PlugInFilterRunner"); super.snapshot(); }

		@Override public ImageProcessor crop() { taken(guard); return super.crop(); }

		@Override public ImageProcessor duplicate() { taken(guard); return super.duplicate(); }

		@Override public ImageProcessor resize(int width, int height) { taken(guard); return super.resize(width, height); }

		@Override public BufferedImage getBufferedImage() { taken(guard); return super.getBufferedImage(); }

		@Override public FloatProcessor toFloat(int channel, FloatProcessor fp) { taken(guard); return super.toFloat(channel, fp); }
	}
}
