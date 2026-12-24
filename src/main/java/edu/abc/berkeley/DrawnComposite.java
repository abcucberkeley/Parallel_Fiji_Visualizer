package edu.abc.berkeley;

import java.awt.Image;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import ij.CompositeImage;
import ij.IJ;
import ij.ImagePlus;
import ij.process.ImageProcessor;
import ij.process.LUT;

/**
 * ImageJ's image whose channels are shown together, of a file dropped with
 * others: a reader draws it ahead (see {@link #drawAhead}), and show() uses that
 * picture. ImageJ's show() asks for the picture, makes the window and has it
 * drawn once more for it. With one thread that shows every image, that took as
 * long as all the rest. Otherwise it is what its superclass is.
 */
final class DrawnComposite extends CompositeImage {
	/** For tests: whether the picture was used. */
	volatile boolean isUsed;
	/** The picture drawn ahead and what it shows, for the first drawing after it. */
	private Image drawn;
	private int channel, slice, frame;
	private double min, max;
	private List<Object> colors;
	/** The thread that is in show(), and it alone may use the picture: what others change is to be seen. */
	private Thread showing;
	/** Whether listeners may hear of changes, and whether there was one that they are still to hear of. */
	private boolean told, changed;

	DrawnComposite(ImagePlus imp, int mode) {
		super(imp, mode);
	}

	/** Draws the image, which no other thread knows yet, for the window that is made next. */
	void drawAhead() {
		try {
			drawFirst();
		}
		finally {
			tell();
		}
	}

	private synchronized void drawFirst() {
		Image picture = getImage();
		ImageProcessor ip = getProcessor();
		if (picture == null || ip == null) return;
		channel = getChannel();
		slice = getSlice();
		frame = getFrame();
		min = ip.getMin();
		max = ip.getMax();
		colors = colors();
		drawn = picture;
	}

	/** What else the picture depends on: the channels' tables and ranges, which of them are shown, and how they are put together. */
	private List<Object> colors() {
		List<Object> colors = new ArrayList<Object>();
		// (their values: the objects are changed in place, and Java 8's equals does not look at a table's colors)
		for (LUT lut : getLuts()) colors.addAll(Arrays.<Object>asList(lut.min, lut.max, Arrays.toString(lut.getBytes())));
		colors.add(Arrays.toString(getActiveChannels()));
		colors.add(getProp("CompositeProjection"));
		return colors;
	}

	/**
	 * A change of an image that is still being read, or drawn ahead, is told after that:
	 * a listener that sets the range then, on its own thread, would leave
	 * a picture of one range with the numbers of another.
	 */
	@Override
	protected void notifyListeners(int id) {
		synchronized (this) {
			if (!told && id == UPDATED) {
				changed = true;
				return;
			}
		}
		super.notifyListeners(id);
	}

	private void tell() {
		boolean tell;
		synchronized (this) {
			tell = changed;
			told = true;
			changed = false;
		}
		if (tell) super.notifyListeners(UPDATED);
	}

	@Override
	public void show(String status) {
		tell(); // (if it was not drawn ahead)
		synchronized (this) {
			showing = Thread.currentThread();
		}
		try {
			super.show(status);
		}
		finally {
			synchronized (this) {
				showing = null;
				drawn = null;
			}
		}
	}

	@Override
	public synchronized void updateImage() {
		boolean use = isDrawn();
		drawn = null; // (once: what changes the pixels after that has the image drawn too)
		if (use) isUsed = true;
		else super.updateImage();
	}

	/** Whether the picture is what drawing the image would make now. */
	private boolean isDrawn() {
		return drawn != null && showing == Thread.currentThread() && img == drawn && getMode() == IJ.COMPOSITE && ip != null
			&& getChannel() == channel && getSlice() == slice && getFrame() == frame && ip.getMin() == min && ip.getMax() == max
			&& colors().equals(colors);
	}
}
