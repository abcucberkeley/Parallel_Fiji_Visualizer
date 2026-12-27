package sc.fiji.timelapse;

import fiji.tool.AbstractTrackingTool;
import ij.ImagePlus;
import ij.process.ImageProcessor;

/** In place of Fiji's class of this name: it makes no use of the processor. */
public final class LOI_Interpolator_Tool extends AbstractTrackingTool {
	public final StringBuffer seen = new StringBuffer();

	@Override
	protected void optimizeRoi(ImageProcessor ip) {
		seen.append(ip == null ? "none " : "one ");
	}

	@Override
	public void sliceChanged(ImagePlus image) {
		super.sliceChanged(image);
	}
}
