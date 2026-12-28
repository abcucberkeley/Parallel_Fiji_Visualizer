package fiji.tool;

import java.awt.Scrollbar;
import java.awt.event.AdjustmentEvent;
import java.awt.event.AdjustmentListener;
import java.awt.event.MouseWheelEvent;
import java.awt.event.MouseWheelListener;

import ij.ImageListener;
import ij.ImagePlus;
import ij.process.ImageProcessor;

/** In place of Fiji's class of this name, as AbstractTool: by it Fiji's tools follow an image. It asks for the processor only to see whether that is another one. */
public final class SliceObserver implements ImageListener, MouseWheelListener, AdjustmentListener {
	private final ImagePlus image;
	private ImageProcessor ip;
	private int slice;
	/** The slices it saw the image come to. */
	public final StringBuffer seen = new StringBuffer();
	/** The tool that it tells of them, if any. */
	public AbstractTrackingTool tool;

	public SliceObserver(ImagePlus image, Scrollbar slider) {
		this.image = image;
		ImagePlus.addImageListener(this);
		notifyIfChanged();
		image.getWindow().addMouseWheelListener(this);
		slider.addAdjustmentListener(this);
	}

	/** Tells the tool, as at a new slice. */
	public void tell() {
		tool.sliceChanged(image);
	}

	private void notifyIfChanged() {
		ImageProcessor now = image.getProcessor();
		int at = image.getCurrentSlice();
		if (now != ip || at != slice) seen.append(at).append(' ');
		ip = now;
		slice = at;
	}

	@Override
	public void imageUpdated(ImagePlus imp) {
		if (imp == image) notifyIfChanged();
	}

	@Override
	public void mouseWheelMoved(MouseWheelEvent e) {
		notifyIfChanged();
	}

	@Override
	public void adjustmentValueChanged(AdjustmentEvent e) {
		notifyIfChanged();
	}

	@Override
	public void imageOpened(ImagePlus imp) {}

	@Override
	public void imageClosed(ImagePlus imp) {
		if (imp == image) ImagePlus.removeImageListener(this);
	}
}
