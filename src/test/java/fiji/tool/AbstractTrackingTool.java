package fiji.tool;

import ij.ImagePlus;
import ij.process.ImageProcessor;

/** In place of Fiji's class of this name, as AbstractTool: when the image has jumped over slices it asks for the processor for a tool's method, whether that reads it or not. */
public abstract class AbstractTrackingTool {
	/** Called with a processor, or not at all at a slice that gives an error. */
	protected abstract void optimizeRoi(ImageProcessor ip);

	public void sliceChanged(ImagePlus image) {
		optimizeRoi(image.getProcessor());
	}
}
