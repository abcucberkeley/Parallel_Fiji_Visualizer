package edu.abc.berkeley;

import java.awt.image.ColorModel;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.Locale;
import java.util.Properties;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.function.Supplier;
import ij.CompositeImage;
import ij.IJ;
import ij.ImagePlus;
import ij.ImageStack;
import ij.ParallelVirtualStack;
import ij.Prefs;
import ij.WindowManager;
import ij.gui.GenericDialog;
import ij.io.FileInfo;
import ij.measure.Calibration;
import ij.process.ImageProcessor;
import ij.io.FileOpener;

/**
 * Opens a TIFF file: the pixels with cpp-tiff ({@link TiffImage}), as a
 * virtual stack when they do not fit in memory, and the calibration,
 * hyperstack dimensions, LUTs and labels from ImageJ's own reading of the
 * file's metadata.
 */
public class PRT {
	private ImagePlus imp;
	private static boolean showConflictMessage = true;
	/** ImageJ's description of a file of up to this many directories is read after the pixels, not beside them. */
	static final int DIRECTORIES_AT_ONCE = 256;
	
	/** The Log's line for a stack whose file holds held of its claimed slices. */
	public static String endsEarly(String name, long held, long claimed) {
		return name + ": opened " + held + " of " + claimed + " slices; the file ends early (is it damaged or still being written?)";
	}

	/** Whether a file name has a TIFF extension: .tif or .tiff, in any case. */
	public static boolean isTiff(String name) {
		String n = name.toLowerCase(Locale.ROOT);
		return n.endsWith(".tif") || n.endsWith(".tiff");
	}

	public PRT(String fileName, boolean showImage){
		this(fileName, showImage, null);
	}

	/**
	 * Opens the file with described, what TiffImage.open said of it a moment
	 * ago (null, or another file's: it is asked here).
	 */
	public PRT(String fileName, boolean showImage, TiffImage described){
		this(fileName, showImage, described, false);
	}

	/** Opens and shows a file dropped on the plugin's window: a large one with its first plane at once, if the user has set that. */
	static PRT dropped(String fileName) {
		return new PRT(fileName, true, null, Opening.isWanted());
	}

	private PRT(String fileName, boolean showImage, TiffImage described, boolean early){
		File f = new File(fileName);
		// Metadata (ImageJ's IFD scan and cpp-tiff's) can take seconds on a
		// many-slice tiff; show life before the size is known
		ProgressEstimator.starting("Reading " + f.getName());
		TiffImage tiff = described != null && described.path.equals(fileName) ? described : TiffImage.open(fileName);
		// An ImageJ stack whose file ends early opens the slices it holds
		if(tiff.slices < tiff.claimedSlices) FolderPrefetch.log(endsEarly(f.getName(), tiff.slices, tiff.claimedSlices));
		// ImageJ's description of the file (cpp-tiff's sizes are the ones the
		// pixels are read with). ImageJ reads every directory of a plain stack
		// (~3 ms per 1000 slices), so for a deep one, and for the first file, it does on
		// its own thread while cpp-tiff reads the pixels; for others a thread costs
		// more, and it does after them: a file they cannot be read of fails at once
		FutureTask<FileInfo[]> imageJInfo = new FutureTask<FileInfo[]>(() -> scan(fileName, tiff));
		boolean beside = tiff.directories() > DIRECTORIES_AT_ONCE || ImageJDescription.asked.get() == 0;
		Thread metadata = beside ? startReading(imageJInfo) : null;

		int planes = (int)tiff.planes();
		// -Dpfv.forceVirtual=true opens every image as a virtual stack (how the tests reach it with small files)
		boolean forced = Boolean.getBoolean("pfv.forceVirtual");
		if(early && !forced && openEarly(f, tiff, planes, () -> metadata != null ? read(imageJInfo, metadata, fileName, tiff) : read(fileName, tiff))) return;
		// The heap for the planes, claimed until the image is shown (ImageJ
		// counts it then): files opened at once count each other's
		HeapFit.Claim heap = forced ? null : HeapFit.claim(planes, tiff.bytesPerPlane());
		try {
			Object[] pixels = null;
			if(heap != null) {
				try {
					pixels = tiff.read(0, planes, "Reading "+f.getName());
				}
				catch(HeapFit.DoesNotFit e) {
					// The heap ran short after all (memory in use the plugin
					// cannot see): the planes are dropped, and it opens virtual
					heap.release();
				}
			}
			if(pixels == null && !forced) FolderPrefetch.log(HeapFit.virtualMessage(f.getName(), planes, tiff.bytesPerPlane(), heap != null));
			// The heap is fullest now. Where the description, or making the image
			// with it, runs out of memory, both are tried again after a collection,
			// then without the pixels (the virtual stack reads them as they are
			// shown). Last, the image is opened without the description, as one
			// of a damaged file that asks for more than the heap: with its pixels
			FileInfo[] info = null;
			boolean isRead = false, dropped = false;
			ImagePlus imp = null;
			for(int attempt = 0; imp == null; attempt++) {
				try {
					if(attempt == 2 && pixels != null) {
						pixels = null;
						dropped = true;
					}
					if(attempt == 1 || attempt == 2) HeapFit.collect();
					if(attempt == 3) {
						info = null;
						if(dropped) pixels = readAgain(tiff, planes, "Reading "+f.getName());
					}
					else if(!isRead) {
						info = attempt == 0 && metadata != null ? read(imageJInfo, metadata, fileName, tiff) : read(fileName, tiff);
						isRead = true;
					}
					imp = image(f, tiff, info != null && info.length > 0 ? info[0] : null, pixels);
				}
				catch(OutOfMemoryError e) {
					if(attempt == 3) throw e;
				}
				if(imp != null && attempt == 3) FolderPrefetch.log(withoutMetadata(f.getName()));
			}
			if(dropped && pixels == null) FolderPrefetch.log(HeapFit.virtualMessage(f.getName(), planes, tiff.bytesPerPlane(), true));
			this.imp = imp;
			if(showImage) imp.show();
		}
		finally {
			if(heap != null) heap.release();
		}
	}

	/** Shows the image with its first plane, and then reads it (see Opening); false if it is to be opened as without that. */
	private boolean openEarly(File f, TiffImage tiff, int planes, Supplier<FileInfo[]> described) {
		Opening opening = Opening.begin(tiff.width, tiff.height, planes, tiff.bytesPerPlane(), () -> new ParallelVirtualStack(tiff));
		if(opening == null) return false;
		tiff.wholeFollows = true;
		try {
			return opening.open(() -> {
				FileInfo[] info = described.get();
				return this.imp = image(f, tiff, info != null && info.length > 0 ? info[0] : null, null, opening.stack);
			}, () -> tiff.readAll("Reading "+f.getName()), f.getName());
		}
		finally {
			tiff.wholeFollows = false;
		}
	}

	/** The image of tiff: its planes pixels, or a virtual stack when they are null; fi is ImageJ's description, or null. */
	private ImagePlus image(File f, TiffImage tiff, FileInfo fi, Object[] pixels) {
		return image(f, tiff, fi, pixels, null);
	}

	/** The same, or of one being opened, whose stack is opened (else null). */
	private ImagePlus image(File f, TiffImage tiff, FileInfo fi, Object[] pixels, ImageStack opened) {
		boolean isVirtual = pixels == null && opened == null;
		FileOpener fo = new FileOpener(null);
		ColorModel cm = fi != null ? fo.createColorModel(fi) : null;
		ImageStack stack;
		ImagePlus imp;
		if(opened != null) {
			stack = opened;
			if(cm != null) stack.setColorModel(cm);
			imp = Opening.image(f.getName(), stack);
		}
		else if(!isVirtual) {
			stack = FastPlanes.stack(tiff.width, tiff.height, cm);
			for(Object p : pixels) stack.addSlice(null, p);
			imp = FolderPrefetch.newImage(f.getName(), stack);
		}
		else {
			// Planes are read in blocks as they are shown, each with its own progress
			ProgressEstimator.clearStarting();
			ParallelVirtualStack pVStack = new ParallelVirtualStack(tiff);
			if(cm != null) pVStack.setColorModel(cm);
			stack = pVStack;
			imp = FolderPrefetch.newImage(f.getName(), pVStack);
		}

		if(fi != null) {
			if (fi.info!=null)
				imp.setProperty("Info", fi.info);
			if (fi.properties!=null)
				imp.setProperties(fi.properties);
			imp.setFileInfo(fi);
			if (fi.sliceLabels!=null && fi.sliceLabels.length<=stack.size()) {
				for (int i=0; i<fi.sliceLabels.length; i++)
					stack.setSliceLabel(fi.sliceLabels[i], i+1);
			}
			try {
				// Calibration and hyperstack dimensions; signed 16-bit data,
				// shifted natively, is mapped back here
				setCalibration(imp, fi, fo);
			}
			catch(Exception e){
				System.out.println(e);
			}
		}
		else {
			FileInfo fileInfo = new FileInfo();
			// (with a separator at its end, as ImageJ writes it: it tells
			// by this path that a virtual stack is saved over its own file)
			fileInfo.directory = IJ.addSeparator(f.getAbsoluteFile().getParent());
			fileInfo.fileName = f.getName();
			imp.setFileInfo(fileInfo);
			if(tiff.isSigned() && tiff.bits == 16) imp.getLocalCalibration().setSigned16BitCalibration();
		}
		if(tiff.isSigned() && tiff.bits == 8) {
			// Map the shifted signed bytes back to their real values
			imp.getLocalCalibration().setFunction(Calibration.STRAIGHT_LINE, new double[]{-128.0,1.0}, "gray value");
		}

		// Several samples per pixel (16-bit or float color, say): one channel
		// each, which ImageJ shows as a composite like the color they are
		boolean samplesAsChannels = tiff.channels() > 1 && imp.getNChannels() == 1;
		if(samplesAsChannels) {
			imp.setDimensions(tiff.channels(), (int)tiff.slices, 1);
			imp.setOpenAsHyperStack(true);
		}
		// Composites draw every channel at once; virtual stacks stay hyperstacks
		// that show one channel at a time, like zarrs too large for memory
		if(!isVirtual) {
			if(samplesAsChannels && tiff.channels() <= CompositeImage.MAX_CHANNELS) return Opening.composite(imp, IJ.COMPOSITE);
			if(fi != null) return makeComposite(imp, fi);
		}
		return imp;
	}
	
	public PRT(String fileName){
		this(fileName,true);
	}

	/** The file that tiff describes as a virtual stack, whatever the heap has room for; nothing is said in the Log. */
	static ImagePlus virtual(TiffImage tiff) {
		FileInfo[] info = read(tiff.path, tiff);
		return new PRT().image(new File(tiff.path), tiff, info != null && info.length > 0 ? info[0] : null, null);
	}

	private PRT() {}

	/** Whether a file starts with the BigTIFF header ("II" 43 0 or "MM" 0 43). */
	public static boolean isBigTiff(String path) {
		try (RandomAccessFile f = new RandomAccessFile(path, "r")) {
			byte[] h = new byte[4];
			f.readFully(h);
			return (h[0] == 'I' && h[1] == 'I' && h[2] == 43 && h[3] == 0) || (h[0] == 'M' && h[1] == 'M' && h[2] == 0 && h[3] == 43);
		}
		catch(IOException e) {
			return false;
		}
	}

	/** The Log's line for an image whose description could not be read for want of memory (a damaged file can ask for any amount). */
	static String withoutMetadata(String name) {
		return name + ": opened without its metadata (channels, calibration, labels, Info): Fiji's memory was too short to read it, or the file is damaged";
	}

	/** The pixels, or null when they do not fit any more. */
	private static Object[] readAgain(TiffImage tiff, int planes, String what) {
		try {
			return tiff.read(0, planes, what);
		}
		catch(HeapFit.DoesNotFit e) {
			return null;
		}
	}

	/** Runs the scan on a thread of its own; null if there is none to be had. */
	private static Thread startReading(FutureTask<FileInfo[]> scan) {
		Thread t = new Thread(() -> { if(!losesForTests) scan.run(); }, "PFV TIFF metadata");
		t.setDaemon(true);
		try {
			t.start();
			return t;
		}
		catch(OutOfMemoryError e) {
			return null;
		}
	}

	/** How often, in ms, the open waiting for the scan's thread looks whether it was lost. */
	static volatile long lookEvery = 1000;
	/** For tests: the scan's thread ends without a word. */
	static volatile boolean losesForTests = false;
	/** For tests: called with the file each time its description is about to be read. */
	static volatile Consumer<String> readsForTests = null;

	/** ImageJ's description of the file, or null of one it cannot read. OutOfMemoryError if the heap was too full to tell. */
	private static FileInfo[] read(String fileName, TiffImage tiff) {
		try {
			return scan(fileName, tiff);
		}
		catch(RuntimeException | LinkageError e) {
			return null;
		}
		catch(OutOfMemoryError e) {
			return outOfMemory(e);
		}
	}

	/** Throws e, unless the file asked for an array longer than Java's can be: then it is damaged, and has no description. */
	private static FileInfo[] outOfMemory(OutOfMemoryError e) {
		if(String.valueOf(e.getMessage()).contains("array size exceeds")) return null;
		throw e;
	}

	private static FileInfo[] scan(String fileName, TiffImage tiff) {
		Consumer<String> test = readsForTests;
		if(test != null) test.accept(fileName);
		return ImageJDescription.read(fileName, tiff.directories());
	}

	/**
	 * What the scan on the thread gives, as read does. The thread can be lost
	 * while the heap is full (see FolderPrefetch's Reading) and then never
	 * says that it is done: the file is read here.
	 */
	private static FileInfo[] read(FutureTask<FileInfo[]> scan, Thread thread, String fileName, TiffImage tiff) {
		while(true) {
			try {
				return scan.get(lookEvery, TimeUnit.MILLISECONDS);
			}
			catch(TimeoutException e) {
				// (a thread that has ended has done the scan before)
				if(!thread.isAlive() && !scan.isDone()) return read(fileName, tiff);
			}
			catch(InterruptedException e) {
				Thread.currentThread().interrupt();
				return null;
			}
			catch(ExecutionException e) {
				if(e.getCause() instanceof OutOfMemoryError) return outOfMemory((OutOfMemoryError) e.getCause());
				return null;
			}
		}
	}

	public ImagePlus getImp() {
		return this.imp;
	}
	
	private ImagePlus makeComposite(ImagePlus imp, FileInfo fi) {
		int c = imp.getNChannels();
		boolean composite = c>1 && fi.description!=null && fi.description.indexOf("mode=")!=-1;
		if (c>1 && (imp.getOpenAsHyperStack()||composite) && !imp.isComposite() && imp.getType()!=ImagePlus.COLOR_RGB) {
			int mode = IJ.COLOR;
			if (fi.description!=null) {
				if (fi.description.indexOf("mode=composite")!=-1)
					mode = IJ.COMPOSITE;
				else if (fi.description.indexOf("mode=gray")!=-1)
					mode = IJ.GRAYSCALE;
			}
			return Opening.composite(imp, mode);
		}
		return imp;
	}

	void setCalibration(ImagePlus imp, FileInfo fi, FileOpener fo) {
		if (fi.fileType==FileInfo.GRAY16_SIGNED) {
			if (IJ.debugMode) IJ.log("16-bit signed");
			imp.getLocalCalibration().setSigned16BitCalibration();
		}
		Properties props = fo.decodeDescriptionString(fi);
		Calibration cal = imp.getCalibration();
		boolean calibrated = false;
		if (fi.pixelWidth>0.0 && fi.unit!=null) {
			if (Prefs.convertToMicrons && fi.pixelWidth<=0.0001 && fi.unit.equals("cm")) {
				fi.pixelWidth *= 10000.0;
				fi.pixelHeight *= 10000.0;
				if (fi.pixelDepth!=1.0)
					fi.pixelDepth *= 10000.0;
				fi.unit = "um";
			}
			cal.pixelWidth = fi.pixelWidth;
			cal.pixelHeight = fi.pixelHeight;
			cal.pixelDepth = fi.pixelDepth;
			cal.setUnit(fi.unit);
			calibrated = true;
		}

		if (fi.valueUnit!=null) {
			if (imp.getBitDepth()==32)
				cal.setValueUnit(fi.valueUnit);
			else {
				int f = fi.calibrationFunction;
				if ((f>=Calibration.STRAIGHT_LINE && f<=Calibration.EXP_RECOVERY && fi.coefficients!=null)
						|| f==Calibration.UNCALIBRATED_OD) {
					boolean zeroClip = props!=null && props.getProperty("zeroclip", "false").equals("true");	
					cal.setFunction(f, fi.coefficients, fi.valueUnit, zeroClip);
					calibrated = true;
				}
			}
		}

		if (calibrated)
			checkForCalibrationConflict(imp, cal);

		if (fi.frameInterval!=0.0)
			cal.frameInterval = fi.frameInterval;

		if (props==null)
			return;

		cal.xOrigin = getDouble(props,"xorigin");
		cal.yOrigin = getDouble(props,"yorigin");
		cal.zOrigin = getDouble(props,"zorigin");
		cal.setInvertY(getBoolean(props, "inverty"));
		cal.info = props.getProperty("info");		

		cal.fps = getDouble(props,"fps");
		cal.loop = getBoolean(props, "loop");
		cal.frameInterval = getDouble(props,"finterval");
		cal.setTimeUnit(props.getProperty("tunit", "sec"));
		cal.setYUnit(props.getProperty("yunit"));
		cal.setZUnit(props.getProperty("zunit"));

		double displayMin = getDouble(props,"min");
		double displayMax = getDouble(props,"max");
		if (!(displayMin==0.0&&displayMax==0.0)) {
			int type = imp.getType();
			ImageProcessor ip = imp.getProcessor();
			if (type==ImagePlus.GRAY8 || type==ImagePlus.COLOR_256)
				ip.setMinAndMax(displayMin, displayMax);
			else if (type==ImagePlus.GRAY16 || type==ImagePlus.GRAY32) {
				if (ip.getMin()!=displayMin || ip.getMax()!=displayMax)
					ip.setMinAndMax(displayMin, displayMax);
			}
		}

		if (getBoolean(props, "8bitcolor"))
			imp.setTypeToColor256(); // set type to COLOR_256

		int stackSize = imp.getStackSize();
		if (stackSize>1) {
			int channels = (int)getDouble(props,"channels");
			int slices = (int)getDouble(props,"slices");
			int frames = (int)getDouble(props,"frames");
			if (channels==0) channels = 1;
			if (slices==0) slices = 1;
			if (frames==0) frames = 1;
			//IJ.log("setCalibration: "+channels+"  "+slices+"  "+frames);
			if (channels*slices*frames==stackSize) {
				imp.setDimensions(channels, slices, frames);
				if (getBoolean(props, "hyperstack"))
					imp.setOpenAsHyperStack(true);
			}
		}
	}
	void checkForCalibrationConflict(ImagePlus imp, Calibration cal) {
		// One question at a time when a folder's files are opened at once
		synchronized(PRT.class) {
			checkForCalibrationConflictNow(imp, cal);
		}
	}

	private void checkForCalibrationConflictNow(ImagePlus imp, Calibration cal) {
		Calibration gcal = imp.getGlobalCalibration();
		if  (gcal==null || !showConflictMessage || IJ.isMacro())
			return;
		if (cal.pixelWidth==gcal.pixelWidth && cal.getUnit().equals(gcal.getUnit()))
			return;
		GenericDialog gd = new GenericDialog(imp.getTitle());
		gd.addMessage("The calibration of this image conflicts\nwith the current global calibration.");
		gd.addCheckbox("Disable_Global Calibration", true);
		gd.addCheckbox("Disable_these Messages", false);
		gd.showDialog();
		if (gd.wasCanceled()) return;
		boolean disable = gd.getNextBoolean();
		if (disable) {
			imp.setGlobalCalibration(null);
			imp.setCalibration(cal);
			WindowManager.repaintImageWindows();
		}
		boolean dontShow = gd.getNextBoolean();
		if (dontShow) showConflictMessage = false;
	}
	private Double getNumber(Properties props, String key) {
		String s = props.getProperty(key);
		if (s!=null) {
			try {
				return Double.valueOf(s);
			} catch (NumberFormatException e) {}
		}	
		return null;
	}

	private double getDouble(Properties props, String key) {
		Double n = getNumber(props, key);
		return n!=null?n.doubleValue():0.0;
	}

	private boolean getBoolean(Properties props, String key) {
		String s = props.getProperty(key);
		return s!=null&&s.equals("true")?true:false;
	}

}
