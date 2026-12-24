package edu.abc.berkeley;

import java.awt.EventQueue;
import java.awt.image.ColorModel;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

import ij.CompositeImage;
import ij.ImagePlus;
import ij.ImageStack;
import ij.ParallelVirtualStack;
import ij.Prefs;
import ij.io.FileInfo;
import ij.measure.Calibration;
import ij.process.ImageProcessor;
import ij.process.LUT;

/**
 * A folder dropped on the plugin's window whose image is shown once its first
 * file is read, while the others are (see {@link Opening}): for folders that
 * {@link FolderPlanes} can show, as its size and labels are known then. The
 * folder's opener makes the image as it makes any other, and gives the planes
 * in its own order.
 * <p>
 * What only the last file tells is set at the end, as far as the user has not
 * changed it: the display range, which is that of all files, and no calibration
 * if the files have different ones.
 */
public final class EarlyFolder {
	private final FolderPlanes planes;
	private final Opening opening;
	/** The files and planes given so far. */
	private int files, given;
	/**
	 * The files' first planes, by which HeapFit counts all of a file, until the
	 * read is over: the image has none that the user had seen before.
	 */
	private final List<Object> firsts = new ArrayList<Object>();
	private boolean isFirst;
	/** The planes of the file that are still to be given, and whether one that was given had been read before, for a step. */
	private int left;
	private boolean seen;
	private ImagePlus imp;
	/** The image's calibration and its channels' display ranges as it was shown (null: they do not go by the files' ranges). */
	private Calibration calibration;
	private double[][] shown;

	private EarlyFolder(FolderPlanes planes, Opening opening) {
		this.planes = planes;
		this.opening = opening;
	}

	/** Whether the user has set that images dropped on the plugin's window open this way. */
	public static boolean isWanted() {
		return Opening.isWanted();
	}

	/**
	 * The image of a folder of so many files like the one described (a TIFF or
	 * a Zarr, the other null), or null where it is to be opened as without
	 * this: a small one, one that describe has no planes for, or one that does
	 * not fit in the heap together with the planes shown early. What describe
	 * finds is told prefetch (or null), which reads the files ahead.
	 */
	public static EarlyFolder begin(TiffImage tiff, ZarrImage zarr, int files, Supplier<FolderPlanes> describe, FolderPrefetch prefetch) {
		if (files < 2 || FolderPlanes.bytes(tiff, zarr) * files < Opening.least) return null;
		FolderPlanes planes = describe.get();
		if (prefetch != null) prefetch.known = planes;
		// (ImageJ has no RGB hyperstacks, and inverts every plane of the others before it shows one)
		if (planes == null || planes.bits == 24 && planes.isHyperstack || planes.bits == 8 && Prefs.useInvertingLut) return null;
		Opening opening = Opening.beginInTurn(planes.width, planes.height, planes.planes, planes.bytesPerPlane(), () -> new ParallelVirtualStack(planes));
		if (opening == null) return null;
		planes.takeFirst(); // (it has planes in memory, and the opener opens the first file itself)
		planes.besideWhole();
		return new EarlyFolder(planes, opening);
	}

	/** The image's stack, with these colors. */
	public ImageStack stack(ColorModel cm) {
		opening.stack.setColorModel(cm);
		for (int i = 0; i < planes.planes; i++) opening.stack.setSliceLabel(planes.label(i), i + 1);
		return opening.stack;
	}

	/** The next file, whose slices follow. Throws if it is not as it was described. */
	public void file(String name, int slices, int bits) {
		planes.check(files++, name, slices, bits);
		isFirst = slices > 1;
		left = slices;
		seen = false;
	}

	/** The next plane, in the files' order. Throws once the user has closed the image. */
	public void add(String label, ImageProcessor ip) {
		if (given == 0) opening.stack.update(ip); // (the range of the stack's processors, as of one that is added first)
		if (isFirst) firsts.add(ip.getPixels());
		isFirst = false;
		seen |= opening.arrive(planes.place(given++) + 1, ip.getPixels(), label);
		if (--left == 0 && seen) planes.sayIfChanged(files - 1);
	}

	/** The image with the stack; the caller gives it what the first file tells. */
	public ImagePlus image(String title) {
		return Opening.image(title, opening.stack);
	}

	/** Makes it a hyperstack, if the files' names tell one. */
	public ImagePlus hyperstack(ImagePlus imp) {
		if (!planes.isHyperstack) return imp;
		imp.setDimensions(planes.channels, planes.depth, planes.frames);
		ImagePlus hyper = planes.channels > 1 ? Opening.composite(imp, planes.channels <= 7 ? CompositeImage.COMPOSITE : CompositeImage.COLOR) : imp;
		hyper.setOpenAsHyperStack(true);
		return hyper;
	}

	/**
	 * Shows the image that make makes, and has rest add the other files. What
	 * fails then closes the image, and is thrown; if the user closes it, rest
	 * ends, and nothing is. If memory runs short, the image goes on as the
	 * folder's virtual stack. False if it cannot be shown so: the folder is to
	 * be opened as without this.
	 */
	public boolean open(Supplier<ImagePlus> make, Runnable rest) {
		return opening.openInTurn(() -> {
			imp = make.get();
			calibration = imp.getCalibration().copy();
			FileInfo fi = imp.getOriginalFileInfo();
			boolean own = imp.isComposite() && fi != null && fi.displayRanges != null && fi.displayRanges.length / 2 == imp.getNChannels();
			if ((planes.bits == 16 || planes.bits == 32) && !own) shown = ranges();
			return imp;
		}, () -> {
			try {
				rest.run();
			}
			finally {
				firsts.clear();
			}
		}, planes.title);
	}

	/** Says in the Log which files, from this one on, end early or are left out: memory ran short while it was read. */
	public void say(int file) {
		planes.say(file);
	}

	// --- What only the last file tells ---
	// (by the thread that opens the image, before commands get it: it waits neither for the event thread nor for the image's lock)

	/**
	 * Every file has been added: gives the image the display range min to max,
	 * and takes the first file's calibration away if not all have the same.
	 */
	public void finish(double min, double max, boolean sameCalibration) {
		planes.checkAll(files); // (the last ones may have been left out, for another size)
		boolean ranged = shown != null && !(min == 0 && max == 0);
		if (ranged) setRange(min, max);
		if (!sameCalibration && imp.getLocalCalibration().equals(calibration)) imp.setCalibration(null);
		EventQueue.invokeLater(() -> {
			if (imp.getProcessor() == null) return; // (closed)
			// (again: a step to another channel may have taken the old range along)
			if (ranged) setRange(min, max);
			imp.updateAndRepaintWindow();
		});
	}

	/** Gives each channel this display range, but where the user has set one. */
	private void setRange(double min, double max) {
		double[][] now = ranges();
		for (int c = 0; c < Math.min(now.length, shown.length); c++) {
			if (!isShown(c, now[c][0], now[c][1])) continue;
			if (imp.isComposite()) {
				LUT lut = ((CompositeImage) imp).getChannelLut(c + 1);
				lut.min = min;
				lut.max = max;
				set(((CompositeImage) imp).getProcessor(c + 1), c, min, max);
			}
			// (all channels begin with the same range)
			set(imp.getProcessor(), c, min, max);
		}
	}

	private void set(ImageProcessor ip, int c, double min, double max) {
		if (ip != null && isShown(c, ip.getMin(), ip.getMax())) ip.setMinAndMax(min, max);
	}

	private boolean isShown(int c, double min, double max) {
		return shown[c][0] == min && shown[c][1] == max;
	}

	private double[][] ranges() {
		if (!imp.isComposite()) return new double[][] { { imp.getDisplayRangeMin(), imp.getDisplayRangeMax() } };
		LUT[] luts = ((CompositeImage) imp).getLuts();
		double[][] ranges = new double[luts.length][];
		for (int c = 0; c < luts.length; c++) ranges[c] = new double[] { luts[c].min, luts[c].max };
		return ranges;
	}
}
