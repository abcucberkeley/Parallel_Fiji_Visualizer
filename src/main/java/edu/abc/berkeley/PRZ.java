package edu.abc.berkeley;

import java.io.File;
import java.util.List;

import ij.IJ;
import ij.ImagePlus;
import ij.ImageStack;
import ij.ParallelVirtualStack;
import ij.io.FileInfo;
import ij.plugin.HyperStackConverter;

/**
 * Opens a Zarr array, or an OME-Zarr image, as an ImageJ image: a hyperstack
 * when it has several channels or time points, and a virtual stack when it
 * does not fit in memory. {@link ZarrImage} finds the array and its axes.
 */
public class PRZ {
	private ImagePlus imp;

	/**
	 * Opens the window [start, end) of the image in the folder fileName: X is
	 * its rows (y), Y its columns (x) and Z its planes, as in the plugin's
	 * (rows, columns, planes) arrays, and an end of -1 is the end of the image.
	 * Every channel and time point is read.
	 */
	public PRZ(String fileName, long startX, long startY, long startZ, long endX, long endY, long endZ, boolean showImage){
		this(fileName, startX, startY, startZ, endX, endY, endZ, showImage, false);
	}

	/** Opens and shows a Zarr dropped on the plugin's window: a large one with its first plane at once, if the user has set that. */
	static PRZ dropped(String fileName) {
		return new PRZ(fileName, 0, 0, 0, -1, -1, -1, true, Opening.isWanted());
	}

	private PRZ(String fileName, long startX, long startY, long startZ, long endX, long endY, long endZ, boolean showImage, boolean early){
		File f = new File(fileName);
		ZarrImage zarr = ZarrImage.open(f);
		long y0 = startX, y1 = endX == -1 ? zarr.height() : endX;
		long x0 = startY, x1 = endY == -1 ? zarr.width() : endY;
		long z0 = startZ, z1 = endZ == -1 ? zarr.depth() : endZ;
		if(x0 < 0 || y0 < 0 || z0 < 0 || x1 > zarr.width() || y1 > zarr.height() || z1 > zarr.depth() || x0 >= x1 || y0 >= y1 || z0 >= z1)
			throw new IllegalArgumentException("The window to read lies outside " + f.getName());
		long w = x1-x0, h = y1-y0, d = z1-z0, c = zarr.channels(), t = zarr.frames();

		// ImageJ shows at most 32 bits per pixel: wider types become float
		int tBits = zarr.displayBits();
		long planeCount = d*c*t, bytesPerPlane = w*h*(tBits/8);
		// -Dpfv.forceVirtual=true opens every image as a virtual stack (how the tests reach it with small files)
		boolean forced = Boolean.getBoolean("pfv.forceVirtual");
		if(early && !forced) {
			// (see Opening; where it cannot be shown early, nothing has happened yet)
			List<Object> found = zarr.state();
			Opening opening = Opening.begin((int)w, (int)h, planeCount, bytesPerPlane, () -> new ParallelVirtualStack(zarr, x0, y0, z0, (int)w, (int)h, (int)d));
			if(opening != null && opening.open(() -> this.imp = image(f, zarr, x0, y0, z0, w, h, d, null, opening.stack),
				() -> {
					Object[] planes = zarr.read(new long[] { x0, y0, z0, 0, 0 }, new long[] { x1, y1, z1, c, t }, "Reading "+f.getName());
					if(ZarrImage.differ(found, zarr.state())) TiffImage.logChanged(zarr.title, ZarrImage.CHANGED);
					return planes;
				}, zarr.title)) return;
		}
		// The heap for the planes, claimed until the image is shown (ImageJ
		// counts it then): files opened at once count each other's
		HeapFit.Claim heap = forced ? null : HeapFit.claim(planeCount, bytesPerPlane);
		try {
			Object[] planes = null;
			if(heap != null) {
				try {
					planes = zarr.read(new long[] { x0, y0, z0, 0, 0 }, new long[] { x1, y1, z1, c, t }, "Reading "+f.getName());
				}
				catch(HeapFit.DoesNotFit e) {
					// The heap ran short after all (memory in use the plugin
					// cannot see): the planes are dropped, and it opens virtual
					heap.release();
				}
			}
			if(planes == null && !forced) FolderPrefetch.log(HeapFit.virtualMessage(zarr.title, planeCount, bytesPerPlane, heap != null));
			ImagePlus imp = image(f, zarr, x0, y0, z0, w, h, d, planes);
			this.imp = imp;
			if(showImage) imp.show();
		}
		finally {
			if(heap != null) heap.release();
		}
	}

	/** The image in the folder f, which zarr describes, as a virtual stack, whatever the heap has room for; nothing is said in the Log. */
	static ImagePlus virtual(File f, ZarrImage zarr) {
		return image(f, zarr, 0, 0, 0, zarr.width(), zarr.height(), zarr.depth(), null);
	}

	/** The window's image: its planes, or a virtual stack when they are null. */
	private static ImagePlus image(File f, ZarrImage zarr, long x0, long y0, long z0, long w, long h, long d, Object[] planes) {
		return image(f, zarr, x0, y0, z0, w, h, d, planes, null);
	}

	/** The same, or of one being opened, whose stack is opened (else null). */
	private static ImagePlus image(File f, ZarrImage zarr, long x0, long y0, long z0, long w, long h, long d, Object[] planes, ImageStack opened) {
		long c = zarr.channels(), t = zarr.frames();
		ImagePlus imp;
		if(opened != null) {
			imp = Opening.image(zarr.title, opened);
			// (as HyperStackConverter does it for planes in ImageJ's order)
			if(c > 1 || t > 1) {
				imp.setDimensions((int)c, (int)d, (int)t);
				if(c > 1) imp = Opening.composite(imp, c <= 7 ? IJ.COMPOSITE : IJ.COLOR);
				imp.setOpenAsHyperStack(true);
			}
			name(imp, f);
		}
		else if(planes != null) {
			ImageStack stack = FastPlanes.stack((int)w, (int)h, null);
			stack.setBitDepth(zarr.displayBits());
			for(Object plane : planes) stack.addSlice(null, plane);
			final ImagePlus planar = FolderPrefetch.newImage(zarr.title, stack);
			imp = planar;
			// The planes are in ImageJ's czt order
			if(c > 1 && c <= 7 && FolderPrefetch.opensDropped()) {
				// (what toHyperStack makes of planes in that order)
				planar.setDimensions((int)c, (int)d, (int)t);
				imp = Opening.composite(planar, IJ.COMPOSITE);
				imp.setOpenAsHyperStack(true);
			}
			else if(c > 1 || t > 1) imp = FolderPrefetch.newImage(() -> HyperStackConverter.toHyperStack(planar, (int)c, (int)d, (int)t, "xyczt", c <= 7 ? "Composite" : "Color"));
			name(imp, f);
		}
		else {
			ParallelVirtualStack pVStack = new ParallelVirtualStack(zarr, x0, y0, z0, (int)w, (int)h, (int)d);
			imp = FolderPrefetch.newImage(zarr.title, pVStack);
			pVStack.isShownBy(imp);
			if(c > 1 || t > 1) {
				imp.setDimensions((int)c, (int)d, (int)t);
				imp.setOpenAsHyperStack(true);
			}
		}
		zarr.calibrate(imp);
		return imp;
	}

	/** Notes where the image is from. */
	private static void name(ImagePlus imp, File f) {
		FileInfo fileInfo = imp.getOriginalFileInfo();
		if (fileInfo == null) {
		    fileInfo = new FileInfo(); // Create a new FileInfo if none exists
		}
		fileInfo.directory = f.getParent();
		fileInfo.fileName = f.getName();
		imp.setFileInfo(fileInfo);
	}

	// Open the entire image
	public PRZ(String fileName, boolean showImage){
		this(fileName, 0, 0, 0, -1, -1, -1, showImage);
	}

	// Open the entire image and always show the image after
	public PRZ(String fileName){
		this(fileName, 0, 0, 0, -1, -1, -1, true);
	}

	public ImagePlus getImp() {
		return this.imp;
	}


}
