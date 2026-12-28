package edu.abc.berkeley;

import java.awt.image.ColorModel;

import ij.ImageStack;
import ij.process.ImageProcessor;

/**
 * Hands out the processors that draw with every core (FastDrawing). ImageJ
 * draws a plane with one thread (its pixels to 8 bits, and those into a
 * composite's colors: 84 ms a step of the slider for four channels of 2048 x
 * 2048), but it draws the processors that an image's stack hands out, and the
 * plugin makes the stack.
 * <p>
 * A class by itself, as every open loads it: FastDrawing's are loaded by the
 * start-up thread, and never where that does not run.
 */
public final class FastPlanes {
	/** Planes of fewer pixels are ImageJ's alone. */
	static final int LARGE = 1 << 17;

	/** Whether FastDrawing draws what this ImageJ draws (see its prepare): until that is known, ImageJ's processors are handed out. */
	static volatile boolean checked;
	/** Whether this ImageJ's stacks number their processors (1.54p does, 1.54f does not); known once checked. */
	static boolean numbered;

	private FastPlanes() { }

	/** An empty stack in memory: ImageJ's, but that its large planes draw with every core. */
	public static ImageStack stack(int width, int height, ColorModel cm) {
		return isLarge(width, height) ? new Stack(width, height, cm, false) : new ImageStack(width, height, cm);
	}

	/** The processor of a plane of 8, 16 or 32 bits that draws with every core, or null where ImageJ's is to be used. after: the planes its stack has after it. */
	public static ImageProcessor processor(int width, int height, Object pixels, ColorModel cm, int after) {
		if (!checked || !isLarge(width, height)) return null;
		ImageProcessor ip = FastDrawing.empty(width, height, pixels, cm, false, true);
		if (ip == null) return null;
		ip.setPixels(pixels);
		FastDrawing.after(ip, after);
		return ip;
	}

	/** Whether stack is one of stack()'s, whose planes are in memory. */
	public static boolean isStack(ImageStack stack) {
		return stack instanceof Stack;
	}

	private static boolean isLarge(int width, int height) {
		return (long) width * height >= LARGE;
	}

	/**
	 * ImageStack, but for the class of the processors. They are made as
	 * ImageStack makes them; the display range, which it keeps to itself, is
	 * noted where it is set.
	 * <p>
	 * Public, as the processors are: a script calls their methods by
	 * reflection, which Java refuses for a class it cannot see.
	 */
	public static class Stack extends ImageStack {
		private final boolean own;
		/** Its image may turn virtual yet, and then come to a plane that cannot be read (see UnreadPlane). */
		volatile boolean early;
		private double min = Double.MAX_VALUE, max;
		/** Whether min and max are the stack's. */
		private boolean known = true;

		/** own: every plane's processor draws by FastDrawing's loops, whatever its size and also before they are checked. */
		Stack(int width, int height, ColorModel cm, boolean own) {
			super(width, height, cm);
			this.own = own;
		}

		/** Of size planes, none of them there yet (see Opening). */
		Stack(int width, int height, int size) {
			super(width, height, size);
			own = false;
			early = true;
		}

		@Override
		public void update(ImageProcessor ip) {
			super.update(ip);
			if (ip != null) range(ip);
		}

		@Override
		public void addSlice(String sliceLabel, ImageProcessor ip) {
			boolean first = getSize() == 0;
			super.addSlice(sliceLabel, ip);
			if (!first) return;
			// (of an image converted to the stack's type or size, the range is the converted one's)
			if (ip.getBitDepth() == getBitDepth() && ip.getWidth() == getWidth() && ip.getHeight() == getHeight()) range(ip);
			else known = false;
		}

		private void range(ImageProcessor ip) {
			min = ip.getMin();
			max = ip.getMax();
			known = true;
		}

		@Override
		public ImageProcessor getProcessor(int n) {
			boolean early = this.early; // (once: another thread ends it)
			if (!(own || checked || early) || !known || n < 1 || n > getSize()) return super.getProcessor(n);
			Object pixels = getPixels(n);
			ImageProcessor ip = own || checked ? FastDrawing.empty(getWidth(), getHeight(), pixels, getColorModel(), own, early) : null;
			if (ip != null) {
				ip.setPixels(pixels);
				FastDrawing.after(ip, getSize() - n);
			}
			else if (early) ip = UnreadPlane.processor(getWidth(), getHeight(), pixels, getColorModel());
			else return super.getProcessor(n);
			if (min != Double.MAX_VALUE) ip.setMinAndMax(min, max);
			if (cTable != null) ip.setCalibrationTable(cTable);
			if (numbered) ip.setSliceNumber(n);
			return ip;
		}
	}
}
