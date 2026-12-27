//package edu.abc.berkeley;

package ij.plugin;
import java.awt.*;
import java.io.*;
import java.awt.event.*;
import java.awt.image.ColorModel;
import java.util.*;
import java.util.function.Supplier;

import edu.abc.berkeley.EarlyFolder;
import edu.abc.berkeley.FastPlanes;
import edu.abc.berkeley.FolderListing;
import edu.abc.berkeley.FolderPlanes;
import edu.abc.berkeley.FolderPrefetch;
import edu.abc.berkeley.PRT;
import edu.abc.berkeley.PRZ;
import edu.abc.berkeley.ProgressEstimator;
import edu.abc.berkeley.SeriesLayout;
import edu.abc.berkeley.TiffImage;
import edu.abc.berkeley.ZarrImage;
import edu.abc.berkeley.ZarrMetadata;
import ij.*;
import ij.io.*;
import ij.gui.*;
import ij.process.*;
import ij.measure.Calibration;
import ij.util.*;
import ij.plugin.frame.Recorder;

/** Implements the File/Import/Image Sequence command, which
	opens a folder of images as a stack. */
public class ParallelFolderOpener implements PlugIn {
	private static final int MAX_SEPARATE = 40;
	private static final String DIR_KEY = "import.sequence.dir";
	private static final String[] types = {"default", "16-bit", "32-bit", "RGB"};
	private static String[] excludedTypes = {".txt", ".lut", ".roi", ".pty", ".hdr", ".java", ".ijm", ".py", ".js", ".bsh", ".xml", ".json", ".mat", ".csv", ".log"};
	private static boolean staticSortFileNames = true;
	private static boolean staticOpenAsVirtualStack;
	private boolean convertToRGB;
	private boolean sortFileNames = true;
	private boolean sortByMetaData = true;
	private boolean openAsVirtualStack;
	private String directory;
	private boolean directorySet;
	private String filter;
	private String legacyRegex;
	private FileInfo fi;
	private String info1;
	private ImagePlus image;
	private boolean saveImage;
	private long t0;
	private int stackWidth, stackHeight;
	private int bitDepth;
	private int defaultBitDepth;
	private int nFiles = 0;
	private int start = 1;
	private int step = 1;
	private double scale = 100.0;
	private boolean openAsSeparateImages;
	/** Open as a hyperstack when the file names describe channels x time points. */
	private boolean detectHyperstack = true;
	
	// PFV: what the files opened so far tell (see addFiles)
	private int width, height;
	private ImageStack stack;
	private double min, max;
	private Calibration cal;
	private boolean allSameCalibration;
	private Overlay overlay;
	private int count;
	private boolean dicomImages;
	// Matt: the TIFF whose description told the size, and its path until
	// its Info has been looked at (see isDicom)
	private TiffImage described;
	private String infoOf;
	private int firstZ;
	private boolean uniformZ;
	// PFV: the slices there were before each file, and how many files were
	// taken when memory ran short
	private int[] before;
	private int reached;
	/** PFV: a large folder is shown once its first file is read, and is then being read. */
	private boolean showsEarly;
	private EarlyFolder early;
	private boolean isShown;

	
	/** Opens the images in the specified directory as a stack. Displays
		directory chooser and options dialogs if the argument is null. */
	public static ImagePlus open(String path, String rPath) {
		return open(path, null, rPath);
	}
	
	/*
	/** Opens the images in the specified directory as a stack. Opens
		the images as a virtual stack if the 'options' string contains
		'virtual' or 'use'. Add ' file=abc' to the options string to only open
		images with, for example, 'abc' in their name. Add ' noMetaSort' to
		disable sorting of DICOM stacks by series number (0020,0011).
		Displays directory chooser and options dialogs if the the 'path'
		argument is null. */
	public static ImagePlus open(String path, String options, String rPath) {
		ParallelFolderOpener fo = new ParallelFolderOpener();
		fo.saveImage = true;
		fo.setOptions(options);
		fo.run(path, rPath);
		return fo.image;
	}

	/**
	 * PFV: opens a folder dropped on the plugin's window, after its dialog. A
	 * large one is shown here, once its first file is read, if the user has set
	 * that (see EarlyFolder), and null is returned. The arguments are those of
	 * open(path, options, rPath).
	 */
	public static ImagePlus dropped(String path, String options, String rPath) {
		ParallelFolderOpener fo = new ParallelFolderOpener();
		fo.saveImage = true;
		fo.showsEarly = EarlyFolder.isWanted();
		fo.setOptions(options);
		fo.run(path, rPath);
		return fo.image;
	}

	/** Opens the images in the specified directory as a widthxheight stack.
 		Opens the images as a virtual stack if the 'options' string contains
		'virtual' or 'use'. Add ' file=abc' to the options string to only open
		images with, for example, 'abc' in their name. Add ' noMetaSort' to
		disable sorting of DICOM stacks by series number (0020,0011).
	*/
	public static ImagePlus open(String path, int width, int height, String options) {
		ParallelFolderOpener fo = new ParallelFolderOpener();
		fo.saveImage = true;
		fo.stackWidth = width;
		fo.stackHeight = height;
		fo.setOptions(options);
		fo.run(path);
		return fo.image;
	}
	
	private void setOptions(String options) {
		if (options==null)
			return;
		openAsVirtualStack = options.contains("virtual") || options.contains("use");
		if (options.contains("noMetaSort")) 
			sortByMetaData = false;
		if (options.contains("nohyperstack"))
			detectHyperstack = false;
		bitDepth = (int)Tools.getNumberFromList(options,"bitdepth=",0);
		filter = Macro.getValue(options, "filter", "");
		this.start = (int)Tools.getNumberFromList(options,"start=",1);
		this.step = (int)Tools.getNumberFromList(options,"step=",1);
		this.scale = Tools.getNumberFromList(options,"scale=",100);
	}

	/** Opens the images in the specified directory as a stack. Displays
		directory chooser and options dialogs if the argument is null. */
	public ImagePlus openFolder(String path) {
		saveImage = true;
		run(path);
		return image;
	}
	
	public void run(String arg) {
		run(arg,null);
	}

	public void run(String arg, String path) {
		boolean isMacro = Macro.getOptions()!=null;
		if (!directorySet)
			directory = null;
		if (arg!=null && !arg.equals("")) {
			directory = arg;
		} else {
			if (!isMacro) {
				sortFileNames = staticSortFileNames;
				openAsVirtualStack = staticOpenAsVirtualStack;
			}
			arg = null;
			String title = "Open Image Sequence...";
			String macroOptions = Macro.getOptions();
			if (macroOptions!=null) {
				directory = Macro.getValue(macroOptions, title, null);
				if (directory!=null) {
					directory = OpenDialog.lookupPathVariable(directory);
					File f = new File(directory);
					if (!f.isDirectory() && (f.exists()||directory.lastIndexOf(".")>directory.length()-5))
						directory = f.getParent();
				}
				legacyRegex = Macro.getValue(macroOptions, "or", "");
				if (legacyRegex.equals(""))
					legacyRegex = null;
			}
		}
		if(path != null) {
			directory = path;
			directorySet = true;
		}
		if (arg==null) {
			if (!showDialog()) return;
		}
		File file = new File(directory);
		// PFV: the names, with the sizes and kinds where the system tells them too
		FolderListing listing = FolderListing.of(directory);
		if (listing==null) {
			String parent = file.getParent();
			file = new File(parent);
			listing = FolderListing.of(parent);
			if (listing!=null)
				directory = parent;
			else {
				IJ.error("File>Import>Image Sequence", "Directory not found: "+directory);
				return;
			}
		}
		//remove subdirectories from list (Matt: but Zarr images)
		String[] list = listing.withoutSubfolders();

		String title = directory;
		if (title.endsWith(File.separator) || title.endsWith("/"))
			title = title.substring(0, title.length()-1);
		int index = title.lastIndexOf(File.separatorChar);
		if (index!=-1)
			title = title.substring(index + 1);
		else {
			index = title.lastIndexOf("/");
			if (index!=-1)
				title = title.substring(index + 1);
		}
		if (title.endsWith(":"))
			title = title.substring(0, title.length()-1);
		
		
		list = trimFileList(list);
		if (list==null) return;
		if (IJ.debugMode) IJ.log("FolderOpener: "+directory+" ("+list.length+" files)");
		width = height = 0;
		described = null;
		infoOf = null;
		dicomImages = false;
		before = new int[0];
		reached = 0;
		early = null;
		isShown = false;
		startOver();
		IJ.resetEscape();		
		if (this.nFiles==0)
			this.nFiles = list.length;
		ZarrImage describedZarr = null;
		SeriesLayout layout = null;
		// Matt: why the first TIFF the check below passed by could not be
		// opened, thrown if no file tells the size
		RuntimeException unopened = null;
		// PFV: the files as planes that are read as they are shown (null: they are
		// opened one after another, below)
		FolderPlanes planes = null;
		// (makes them, where the files allow it)
		Supplier<FolderPlanes> asPlanes = null;
		try {
			for (int i=0; i<list.length; i++) {
				Opener opener = new Opener();
				opener.setSilentMode(true);
				IJ.redirectErrorMessages(true);
				//ImagePlus imp = opener.openImage(directory, list[i]);
				ImagePlus imp = null;
				String cFile = directory+File.separator+list[i]; 
				// Matt: TIFFs and Zarrs are not opened here, as their descriptions
				// give what is needed (the pixels are read once, in the loop below):
				// the size and the bit depth PRT/PRZ would open them with
				if(PRT.isTiff(cFile)) {
					TiffImage tiff;
					try {
						tiff = TiffImage.open(cFile);
					}
					catch(RuntimeException e) {
						// Matt: the next file tells the size instead (this one may
						// be filtered out). If the loop below opens it, the folder
						// fails on it, naming it. A virtual stack whose first file
						// is a stack of several slices skips it, unless it is that
						// first file (PRT opens it); one of single planes adds it
						// as a slice, which fails when shown
						IJ.redirectErrorMessages(false);
						if (unopened==null) unopened = e;
						continue;
					}
					IJ.redirectErrorMessages(false);
					described = tiff;
					infoOf = cFile;
					width = tiff.width;
					height = tiff.height;
					if (this.bitDepth==0) {
						this.bitDepth = tiff.displayBits();
						this.defaultBitDepth = bitDepth;
					}
					break;
				}
				else if(ZarrMetadata.isZarr(new File(cFile))) {
					ZarrImage zarr = ZarrImage.open(new File(cFile));
					IJ.redirectErrorMessages(false);
					describedZarr = zarr;
					width = (int)zarr.width();
					height = (int)zarr.height();
					if (this.bitDepth==0) {
						this.bitDepth = zarr.displayBits();
						this.defaultBitDepth = bitDepth;
					}
					break;
				}
				else imp = opener.openImage(directory, list[i]);
				IJ.redirectErrorMessages(false);
				if (imp!=null) {
					width = imp.getWidth();
					height = imp.getHeight();
					if (this.bitDepth==0) {
						this.bitDepth = imp.getBitDepth();
						this.defaultBitDepth = bitDepth;
					}
					String info = (String)imp.getProperty("Info");
					if (info!=null && info.contains("7FE0,0010"))
						dicomImages = true;
					break;
				}
			}
			if (width==0 && unopened!=null)
				throw unopened;
			if (width==0) {
				IJ.error("Sequence Reader", "This folder does not appear to contain\n"
				+ "any TIFF, JPEG, BMP, DICOM, GIF, FITS or PGM files.\n \n"
				+ "   \""+directory+"\"");
				return;
			}
			String pluginName = "Sequence Reader";
			if (legacyRegex!=null)
				pluginName += "(legacy)";
			list = getFilteredList(list, filter, pluginName);
			
			
			if (list==null)
				return;
			IJ.showStatus("");
			t0 = System.currentTimeMillis();
			if (infoOf!=null && !sortFileNames && !IJ.isMacOSX()) {
				dicomImages = isDicom(infoOf);
				infoOf = null;
			}
			if (sortFileNames || dicomImages || IJ.isMacOSX())
				list = SeriesLayout.sortNumerically(list); // PFV: StringSorter's order, sooner

			if (this.nFiles<1)
				this.nFiles = list.length;
			if (this.start<1 || this.start>list.length)
				this.start = 1;
			if (this.start+this.nFiles-1>list.length)
				this.nFiles = list.length-this.start+1;
			//Matt
			if(openAsSeparateImages) {
				Opener tOpener = new Opener();
				tOpener.setSilentMode(true);
				for (int i=this.start-1; i<list.length; i++) {
					String cFile = directory+File.separator+list[i]; 
					if(PRT.isTiff(cFile)) {
						PRT prt = new PRT(cFile, true, described); // PFV: described once
					}
					else if(ZarrMetadata.isZarr(new File(cFile))) {
						PRZ prz = new PRZ(cFile);
					}
					else {
						ImagePlus tImp = tOpener.openImage(directory, list[i]);
						if(tImp == null) {
							IJ.log(directory + list[i] + " cannot be opened. Skipping");
							continue;
						}
						tImp.show();
					}
				}
				
				return;
			}
			int counter = 0;
			
			// Matt
			/*
			for (int i=this.start-1; i<list.length; i++) {
				if ((counter++%this.step)!=0)
					continue;
				Opener opener = new Opener();
				opener.setSilentMode(true);
				IJ.redirectErrorMessages(true);
				if ("RoiSet.zip".equals(list[i])) {
					IJ.open(directory+list[i]);
					imp = null;
				} else if (!openAsVirtualStack||stack==null) {
					//imp = opener.openImage(directory, list[i]);
					String cFile = directory+File.separator+list[i]; 
					if(cFile.endsWith(".tif")) {
						PRT prt = new PRT(cFile,false);
						imp = prt.getImp();
					}
					else if(cFile.endsWith(".zarr")) {
						PRZ prz = new PRZ(cFile,false);
						imp = prz.getImp();
					}
					else imp = opener.openImage(directory, list[i]);
					stackSize = imp!=null?imp.getStackSize():1;
				}
				IJ.redirectErrorMessages(false);
			
			if (imp!=null && stack==null) {
				width = imp.getWidth();
				height = imp.getHeight();
				if (stackWidth>0 && stackHeight>0) {
					width = stackWidth;
					height = stackHeight;
				}
				if (bitDepth==0) bitDepth = imp.getBitDepth();
				fi = imp.getOriginalFileInfo();
				ImageProcessor ip = imp.getProcessor();
				min = ip.getMin();
				max = ip.getMax();
				cal = imp.getCalibration();
				if (convertToRGB) bitDepth = 24;
				ColorModel cm = imp.getProcessor().getColorModel();
				if (openAsVirtualStack) {
					if (stackSize>1) {
						stack = new FileInfoVirtualStack();
						fileInfoStack = true;
					} else {
						if (stackWidth>0 && stackHeight>0)
							stack = new VirtualStack(stackWidth, stackHeight, cm, directory);
						else
							stack = new VirtualStack(width, height, cm, directory);
					}
				}  else if (this.scale<100.0)						
					stack = FastPlanes.stack((int)(width*this.scale/100.0), (int)(height*this.scale/100.0), cm);
				else
					stack = FastPlanes.stack(width, height, cm);
				if (bitDepth!=0)
					stack.setBitDepth(bitDepth);
				info1 = (String)imp.getProperty("Info");
			}
			if (imp==null) continue;
			else break;
			}
			counter = 0;
			*/
			
			
			// Matt: the files actually opened (start/count/step applied), so the
			// hyperstack layout can be detected and the files reordered time
			// point outer, channel inner before anything is read
			ArrayList<String> selected = new ArrayList<String>();
			for (int i=this.start-1, k=0; i<list.length && selected.size()<this.nFiles; i++, k++) {
				if (k%this.step==0) selected.add(list[i]);
			}
			String[] files = selected.toArray(new String[0]);
			if (detectHyperstack && !openAsSeparateImages) {
				layout = SeriesLayout.detect(files);
				if (layout!=null) files = layout.order;
			}
			// Matt: slice labels carry only what tells the files apart, so the
			// window subtitle (60 characters at most) shows the tile/time point
			// of the current slice instead of a shared prefix
			String[] labels = SeriesLayout.distinguishingNames(files);
			// PFV: TIFFs and Zarrs of one size and type, shown as they are, need not be opened
			// one by one for a virtual stack, and are one if they do not fit in memory
			before = new int[files.length];
			if (scale==100.0 && !convertToRGB && !(stackWidth>0 && stackHeight>0) && !dicomImages && !openAsSeparateImages) {
				final TiffImage known = described;
				final FolderListing sizes = openAsVirtualStack ? listing : null;
				final SeriesLayout grid = layout;
				final String folder = directory;
				final int bits = bitDepth;
				final String[] names = files;
				asPlanes = () -> FolderPlanes.of(folder, names, openAsVirtualStack ? names : labels, known, grid, bits, !openAsVirtualStack, sizes);
			}
			if (asPlanes!=null && openAsVirtualStack)
				planes = asPlanes.get();
			else if (asPlanes!=null && (FolderPlanes.exceedMemory(described, files.length) || FolderPlanes.exceedMemory(describedZarr, files.length))) {
				planes = asPlanes.get();
				if (planes!=null && !planes.exceedMemory()) planes = null;
				if (planes!=null) planes.sayVirtual(false);
			}
			if (planes!=null) planes.say(0);
			else if (openAsVirtualStack) FolderPlanes.sayZarrsAreBlank(directory, files);
			// Matt: small TIFFs and Zarrs are read several at a time, ahead of
			// this loop, which still takes them one by one in order
			FolderPrefetch prefetch = openAsVirtualStack || planes!=null ? null : FolderPrefetch.start(directory, files, described, listing);
			// PFV: a large folder dropped on the window is shown once its first file is read
			if (showsEarly && asPlanes!=null && planes==null && !openAsVirtualStack)
				early = EarlyFolder.begin(described, describedZarr, files.length, asPlanes, prefetch);
			if (early==null) ProgressEstimator.beginBatch(files.length);
			FolderPrefetch.keepVirtual();
			try {
				if (early!=null) {
					addFiles(files, labels, prefetch, 0, 1);
					isShown = !IJ.escapePressed() && openEarly(title, list[0], files, labels, prefetch);
					if (!isShown) {
						early = null;
						startOver();
						ProgressEstimator.beginBatch(files.length);
					}
				}
				if (planes==null && !isShown)
					addFiles(files, labels, prefetch, 0, files.length);
			} finally {
				if (prefetch!=null) prefetch.close();
				ProgressEstimator.endBatch();
			}
			
		} catch(OutOfMemoryError e) {
			if (early!=null) stack = null; // (it was not shown, and holds nothing but the first file)
			early = null;
			// PFV: the whole folder as a virtual stack, not a part of it in memory
			if (asPlanes!=null && !openAsVirtualStack)
				planes = FolderPlanes.afterShortage(stack, asPlanes);
			FolderPrefetch.endVirtual(planes==null);
			if (planes!=null) {
				IJ.redirectErrorMessages(false);
				planes.say(reached);
				planes.sayVirtual(true);
			} else {
				if (stack!=null) stack.trim();
				int whole = reached;
				while (whole>0 && before[whole]>(stack!=null ? stack.size() : 0)) whole--;
				if (before.length>0)
					IJ.log(title + ": opened in part only, as Fiji's memory ran short: " + (before.length-whole) + " of its " + before.length + " files are missing or incomplete");
				IJ.outOfMemory("FolderOpener");
				IJ.redirectErrorMessages(false);
			}
		} finally {
			IJ.redirectErrorMessages(false); // PFV: also after a file that cannot be described
			FolderPrefetch.endVirtual(true);
		}
		if (planes!=null) {
			stack = null;
			allSameCalibration = true;
			// PFV: the first file tells the rest, as of ImageJ's virtual stacks
			ImagePlus one = planes.takeFirst();
			fi = one.getOriginalFileInfo();
			info1 = (String)one.getProperty("Info");
			cal = one.getCalibration();
			min = one.getProcessor().getMin();
			max = one.getProcessor().getMax();
			stack = new ParallelVirtualStack(planes);
			stack.setColorModel(one.getProcessor().getColorModel());
		}
		if (stack!=null && stack.size()>0 && !isShown) {
			
			/*
			String cFile = directory+File.separator+list[0];
			ImagePlus imp2 = null;
			if(cFile.endsWith(".tif")) {
				PRT prt = new PRT(cFile,false);
				imp2 = prt.getImp();
			}
			else if(cFile.endsWith(".zarr")) {
				PRZ prz = new PRZ(cFile,false);
				imp2 = prz.getImp();
			}
			else imp2 = new ImagePlus(title, stack);
			*/
			
			ImagePlus imp2 = image(title, list[0], layout, planes);
			if (arg==null && !saveImage) {
				String time = (System.currentTimeMillis()-t0)/1000.0 + " seconds";
				if (openAsSeparateImages && imp2.getStackSize()<=MAX_SEPARATE)
					openAsSeparateImages(imp2);
				else
					imp2.show(time);
				if (stack.isVirtual()) {
					overlay = stack.getProcessor(1).getOverlay();
					if (overlay!=null)
						imp2.setOverlay(overlay);
				}
			}
			if (saveImage)
				image = imp2;
			if (openAsSeparateImages && imp2.getStackSize()>MAX_SEPARATE)
				IJ.error("Import>Image Sequence", "A maximum of "+MAX_SEPARATE+" images can be opened separately.");
		}
		IJ.showProgress(1.0);
		if (Recorder.record) {
			String options = openAsVirtualStack?"virtual":"";
			if (bitDepth!=defaultBitDepth)
				options = options + " bitdepth=" + bitDepth;				
			if (filter!=null && filter.length()>0) {
				if (filter.contains(" "))
					filter = "["+filter+"]";
				options = options + " filter=" + filter;
			}
			if (start!=1)
				options = options + " start=" + start;				
			if (step!=1)
				options = options + " step=" + step;				
			if (scale!=100)
				options = options + " scale=" + scale;				
			if (!sortByMetaData)
				options = options + " noMetaSort";
			if (!detectHyperstack)
				options = options + " nohyperstack";
			String dir = Recorder.fixPath(directory);
   			Recorder.recordCall("imp = FolderOpener.open(\""+dir+"\", \""+options+"\");");
		}
	}
	
	/** PFV: nothing is known of the files yet. */
	private void startOver() {
		stack = null;
		min = Double.MAX_VALUE;
		max = -Double.MAX_VALUE;
		allSameCalibration = true;
		overlay = null;
		count = 0;
		firstZ = -1;
		uniformZ = true;
	}

	/**
	 * PFV: shows the image, whose first file has been added, and adds the
	 * others; false if it cannot be shown yet.
	 */
	private boolean openEarly(String title, String name, String[] files, String[] labels, FolderPrefetch prefetch) {
		return early.open(() -> image(title, name, null, null), () -> {
			isShown = true;
			try {
				addFiles(files, labels, prefetch, 1, files.length);
				early.finish(min, max, allSameCalibration);
			}
			catch (OutOfMemoryError e) {
				IJ.redirectErrorMessages(false);
				// (what was read ahead makes room for the virtual stack)
				if (prefetch!=null) prefetch.close();
				FolderPrefetch.endVirtual(false);
				early.say(reached);
				throw e;
			}
		});
	}

	/**
	 * Opens files from to to (exclusive) and adds their images to the stack,
	 * which the first of them makes.
	 */
	private void addFiles(String[] files, String[] labels, FolderPrefetch prefetch, int from, int to) {
		ImagePlus imp = null;
		int stackSize = 1;
		boolean fileInfoStack = false;
		// open images as stack
		for (int i=from; i<to; i++) {
			ProgressEstimator.batchItem(i+1);
			reached = i;
			before[i] = stack!=null ? stack.size() : 0;
			Opener opener = new Opener();
			opener.setSilentMode(true);
			IJ.redirectErrorMessages(true);
			boolean opened = false; // Matt: by PRT, PRZ or ImageJ's opener here
			if ("RoiSet.zip".equals(files[i])) {
				IJ.open(directory+files[i]);
				imp = null;
			} else if (!openAsVirtualStack||stack==null) {
				opened = true;
				//imp = opener.openImage(directory, list[i]);
				String cFile = directory+File.separator+files[i];
				try {
					if(prefetch!=null && prefetch.handles(i)) {
						imp = prefetch.take(i);
					}
					else if(PRT.isTiff(cFile)) {
						PRT prt = PRT.openDescribed(cFile, described); // PFV: described once
						imp = prt.getImp();
					}
					else if(ZarrMetadata.isZarr(new File(cFile))) {
						PRZ prz = new PRZ(cFile,false);
						imp = prz.getImp();
					}
					else imp = opener.openImage(directory, files[i]);
				}
				catch(RuntimeException e) {
					// Matt: a TIFF's failure names the file (a read that fails,
					// such as of a last plane still being written, does not)
					// (and errors go to dialogs again, as after an open)
					IJ.redirectErrorMessages(false);
					String m = e.getMessage()!=null ? e.getMessage() : e.toString();
					if (!PRT.isTiff(cFile) || m.contains(files[i])) throw e;
					throw new RuntimeException(files[i]+": "+m, e);
				}
				stackSize = imp!=null?imp.getStackSize():1;
				if (imp!=null) {
					if (firstZ<0) firstZ = stackSize;
					else if (stackSize!=firstZ) uniformZ = false;
				}
			}
			IJ.redirectErrorMessages(false);
			if (imp!=null && stack==null) {
				width = imp.getWidth();
				height = imp.getHeight();
				if (stackWidth>0 && stackHeight>0) {
					width = stackWidth;
					height = stackHeight;
				}
				if (bitDepth==0) bitDepth = imp.getBitDepth();
				fi = imp.getOriginalFileInfo();
				ImageProcessor ip = imp.getProcessor();
				min = ip.getMin();
				max = ip.getMax();
				cal = imp.getCalibration();
				if (convertToRGB) bitDepth = 24;
				ColorModel cm = imp.getProcessor().getColorModel();
				if (openAsVirtualStack) {
					if (stackSize>1) {
						stack = new FileInfoVirtualStack();
						fileInfoStack = true;
					} else {
						if (stackWidth>0 && stackHeight>0)
							stack = new VirtualStack(stackWidth, stackHeight, cm, directory);
						else
							stack = new VirtualStack(width, height, cm, directory);
					}
				}  else if (early!=null)
					stack = early.stack(cm);
				else if (this.scale<100.0)
					stack = FastPlanes.stack((int)(width*this.scale/100.0), (int)(height*this.scale/100.0), cm);
				else
					stack = FastPlanes.stack(width, height, cm);
				if (bitDepth!=0)
					stack.setBitDepth(bitDepth);
				info1 = (String)imp.getProperty("Info");
			}
			if (imp==null)
				continue;
			if (imp.getWidth()!=width || imp.getHeight()!=height) {
				if (stackWidth>0 && stackHeight>0) {
					ImagePlus imp2 = FolderPrefetch.newImage(imp::createImagePlus);
					ImageProcessor ip = imp.getProcessor();
					ImageProcessor ip2 = ip.createProcessor(width,height);
					ip2.insert(ip, 0, 0);
					imp2.setProcessor(ip2);
					imp = imp2;
				} else {
					IJ.log(files[i] + ": wrong size; "+width+"x"+height+" expected, "+imp.getWidth()+"x"+imp.getHeight()+" found");
					continue;
				}
			}
			String label = labels[i];
			if (stackSize==1) {
				String info = (String)imp.getProperty("Info");
				if (info!=null) {
					if (useInfo(info))
						label += "\n" + info;
				} else if (imp.getStackSize()>0) {
					String sliceLabel = sliceLabel(imp, imp.getStack(), 1);
					if (useInfo(sliceLabel))
						label =  sliceLabel;
				}
			}
			if (Math.abs(imp.getCalibration().pixelWidth-cal.pixelWidth)>0.0000000001)
				allSameCalibration = false;
			ImageStack inputStack = imp.getStack();
			Overlay overlay2 = imp.getOverlay();
			if (overlay2!=null && !openAsVirtualStack) {
				if (overlay==null)
					overlay = new Overlay();
				for (int j=0; j<overlay2.size(); j++) {
					Roi roi = overlay2.get(j);
					int position = roi.getPosition();
					if (position==0)
						roi.setPosition(count+1);
					overlay.add(roi);
				}
			}
			if (openAsVirtualStack) {
				if (fileInfoStack)
					//Matt
					openAsFileInfoStack((FileInfoVirtualStack)stack, directory+File.separator+files[i], !opened);
				else
					((VirtualStack)stack).addSlice(files[i]);
			} else {
				// PFV: the plane a file's virtual stack shows (null: the file is in memory)
				if (early!=null) early.file(files[i], stackSize, imp.getBitDepth());
				ImageProcessor shown = inputStack instanceof ParallelVirtualStack ? imp.getProcessor() : null;
				for (int slice=1; slice<=stackSize; slice++) {
					int bitDepth2 = imp.getBitDepth();
					String label2 = label;
					ImageProcessor ip = null;
					if (stackSize>1) {
						String sliceLabel = sliceLabel(imp, inputStack, slice);
						if (sliceLabel!=null && sliceLabel.length()<=15)
							label2 += ":"+sliceLabel;
						else if (label2!=null && !label2.equals(""))
							label2 += ":"+slice;
					}
					ip = inputStack.getProcessor(slice);
					if (shown!=null)
						showAsInMemory(ip, shown);
					if (convertToRGB) {
						ip = ip.convertToRGB();
						bitDepth2 = 24;
					}
					if (bitDepth2!=bitDepth) {
						if (infoOf!=null && bitDepth==16 && bitDepth2==32 && this.scale==100) {
							dicomImages = isDicom(infoOf);
							infoOf = null;
						}
						if (dicomImages && bitDepth==16 && bitDepth2==32 && this.scale==100) {
							ip = ip.convertToFloat();
							bitDepth = 32;
							ImageStack stack2 = FastPlanes.stack(width, height, stack.getColorModel());
							for (int n=1; n<=stack.size(); n++) {
								ImageProcessor ip2 = stack.getProcessor(n);
								ip2 = ip2.convertToFloat();
								ip2.subtract(32768);
								String sliceLabel = stack.getSliceLabel(n);
								stack2.addSlice(sliceLabel, ip2.convertToFloat());
							}
							stack = stack2;
						}
					}
					if (this.scale<100.0)
						ip = ip.resize((int)(width*this.scale/100.0), (int)(height*this.scale/100.0));
					if (ip.getMin()<min) min = ip.getMin();
					if (ip.getMax()>max) max = ip.getMax();
					// PFV: the stack keeps the array, which the image may fill
					// with its next plane (an image of another plugin's reader)
					if (stackSize>1 && !ParallelVirtualStack.givesOwnArrays(inputStack))
						ip = ip.duplicate();
					if (early!=null)
						early.add(label2, ip);
					else
						stack.addSlice(label2, ip);
				}
			}
			count++;
			// (one that is on the screen already is closed instead)
			if (!isShown && IJ.escapePressed())
				{IJ.beep(); break;}
		}  // open images as stack
	}

	/** PFV: the image with the stack, and with what the files tell; name is its label if it is a single plane. */
	private ImagePlus image(String title, String name, SeriesLayout layout, FolderPlanes planes) {
		ImagePlus imp2 = early!=null ? early.image(title) : FolderPrefetch.newImage(title, stack);

		// (PFV: of a virtual stack of 8-bit files the first one's too, as in memory)
		if (imp2.getType()==ImagePlus.GRAY16 || imp2.getType()==ImagePlus.GRAY32 || planes!=null && imp2.getBitDepth()==8 && (min!=0 || max!=255))
			imp2.getProcessor().setMinAndMax(min, max);
		if (fi==null)
			fi = new FileInfo();
		fi.fileFormat = FileInfo.UNKNOWN;
		fi.fileName = "";
		fi.directory = directory;
		imp2.setFileInfo(fi); // saves FileInfo of the first image
		imp2.setOverlay(overlay);
		if (stack instanceof VirtualStack) {
			Properties props = ((VirtualStack)stack).getProperties();
			if (props!=null)
				imp2.setProperty("FHT", props.get("FHT"));
		}
		if (allSameCalibration) {
			// use calibration from first image
			if (this.scale!=100.0 && cal.scaled()) {
				cal.pixelWidth /= this.scale/100.0;
				cal.pixelHeight /= this.scale/100.0;
			}
			if (cal.pixelWidth!=1.0 && cal.pixelDepth==1.0)
				cal.pixelDepth = cal.pixelWidth;
			imp2.setCalibration(cal);
		}
		if (info1!=null && info1.lastIndexOf("7FE0,0010")>0) { //DICOM
			if (sortByMetaData)
				stack = DicomTools.sort(stack);
			imp2.setStack(stack);
			double voxelDepth = DicomTools.getVoxelDepth(stack);
			if (voxelDepth>0.0) {
				if (IJ.debugMode) IJ.log("DICOM voxel depth set to "+voxelDepth+" ("+cal.pixelDepth+")");
				cal.pixelDepth = voxelDepth;
				imp2.setCalibration(cal);
			}
			if (imp2.getType()==ImagePlus.GRAY16 || imp2.getType()==ImagePlus.GRAY32) {
				imp2.getProcessor().setMinAndMax(min, max);
				imp2.updateAndDraw();
			}
		}
		if (imp2.getStackSize()==1) {
			imp2.setProperty("Label", name);
			if (info1!=null)
				imp2.setProperty("Info", info1);
		}
		// Matt: the file names described a channels x frames grid, so show
		// the stack as a hyperstack with channel and frame sliders. The
		// slices were added file by file (z fastest, then channel, then
		// time point), which is ImageJ's "xyzct" order; files that differ
		// only in other tokens (tiles) sit one after another along z.
		if (early!=null)
			imp2 = early.hyperstack(imp2); // (its planes are in this order already)
		else if (layout!=null && uniformZ && firstZ>0) {
			int zSlices = layout.filesPerCell*firstZ;
			if (!stack.isVirtual() && stack.size()==layout.channels*zSlices*layout.frames) {
				String mode = layout.channels<=7 ? "Composite" : "Color";
				final ImagePlus planar = imp2;
				final int channels = layout.channels, frames = layout.frames;
				imp2 = FolderPrefetch.newImage(() -> HyperStackConverter.toHyperStack(planar, channels, zSlices, frames, "xyzct", mode));
				imp2.setTitle(title);
			} else if (stack.isVirtual() && firstZ==1 && layout.filesPerCell==1 && stack.size()==layout.channels*layout.frames) {
				imp2.setDimensions(layout.channels, 1, layout.frames);
				imp2.setOpenAsHyperStack(true);
			}
		}
		// PFV: the same for planes that are read in this order already
		if (planes!=null && planes.isHyperstack && !openAsVirtualStack) {
			final ImagePlus planar = imp2;
			final FolderPlanes grid = planes;
			imp2 = FolderPrefetch.newImage(() -> HyperStackConverter.toHyperStack(planar, grid.channels, grid.depth, grid.frames, "xyczt", grid.channels<=7 ? "Composite" : "Color"));
			if (imp2.isComposite() && bitDepth!=24 && min<=max && !(bitDepth==8 && min==0 && max==255)) {
				// (the composite took the channels' ranges from the stack, which has none)
				LUT[] luts = imp2.getLuts();
				for (LUT lut : luts) {
					lut.min = min;
					lut.max = max;
				}
				((CompositeImage)imp2).setLuts(luts);
			}
		} else if (planes!=null && planes.isHyperstack) {
			imp2.setDimensions(planes.channels, planes.depth, planes.frames);
			imp2.setOpenAsHyperStack(true);
		}
		if (stack instanceof ParallelVirtualStack) ((ParallelVirtualStack)stack).isShownBy(imp2);
		return imp2;
	}

	/**
	 * PFV: the label the image's slice has when the image is in memory. A file
	 * that opened as a virtual stack for want of memory has the labels only in
	 * its description, as ParallelVirtualStack keeps none.
	 */
	private static String sliceLabel(ImagePlus imp, ImageStack stack, int slice) {
		if (!(stack instanceof ParallelVirtualStack)) return stack.getSliceLabel(slice);
		FileInfo info = imp.getOriginalFileInfo();
		String[] labels = info!=null ? info.sliceLabels : null;
		return labels!=null && labels.length<=stack.getSize() && slice<=labels.length ? labels[slice-1] : null;
	}

	/**
	 * PFV: gives a virtual stack's plane what ImageJ's stack in memory gives
	 * each of its planes: the display range and calibration table of the plane
	 * the image shows. (The folder's range, and its conversions to another
	 * type, go by them.)
	 */
	private static void showAsInMemory(ImageProcessor ip, ImageProcessor shown) {
		if (!(ip instanceof ColorProcessor))
			ip.setMinAndMax(shown.getMin(), shown.getMax());
		if (shown.getCalibrationTable()!=null)
			ip.setCalibrationTable(shown.getCalibrationTable());
	}

	private void openAsSeparateImages(ImagePlus imp) {
		VirtualStack stack = (VirtualStack)imp.getStack();
		String dir = stack.getDirectory();
		for (int n=1; n<=stack.size(); n++)
			IJ.open(dir+stack.getFileName(n));	
	}
	
	/**
	 * Matt: whether a TIFF has DICOM tags in ImageJ's Info (a DICOM series saved
	 * as TIFF keeps them). ImageJ walks every directory of a file to tell, so
	 * it is asked only where the answer matters.
	 */
	private static boolean isDicom(String path) {
		boolean redirecting = IJ.redirectingErrorMessages();
		IJ.redirectErrorMessages(true);
		try {
			FileInfo[] info = PRT.isBigTiff(path) ? null : Opener.getTiffFileInfo(path);
			return info!=null && info.length>0 && info[0].info!=null && info[0].info.contains("7FE0,0010");
		}
		finally {
			IJ.redirectErrorMessages(redirecting);
		}
	}

	public static boolean useInfo(String info) {
		return info!=null && !(info.startsWith("Software")||info.startsWith("ImageDescription"));
	 }
	
	/** Adds the file's images to stack; logs a stack whose file ends early when logShort (PRT has not). */
	private void openAsFileInfoStack(FileInfoVirtualStack stack, String path, boolean logShort) {
		FileInfo[] info = Opener.getTiffFileInfo(path);
		//Matt
		if(info == null) {
			info = new FileInfo[1];
			info[0] = new FileInfo();
			info[0].fileFormat = FileInfo.UNKNOWN;
			File cFile = new File(path); 
			info[0].fileName = cFile.getName();
			info[0].directory = directory;
		}
		if (info==null || info.length==0)
			return;
		int n =info[0].nImages;
		if (info.length==1 && n>1) {
			// Matt: this file's own image size (the first file's FileInfo is
			// empty when it is a BigTIFF, which ImageJ cannot read)
			long size = (long)info[0].width*info[0].height*info[0].getBytesPerPixel();
			// Matt: only the images the file holds whole, as ImageJ's own
			// FileInfoVirtualStack counts them (validateNImages): a stack whose
			// file ends early, or whose images= count is crafted (up to 2^31 - 1
			// from ImageJ's reading of it), adds no image past its end
			long length = new File(path).length(), offset = info[0].getOffset(), step = size + info[0].getGap();
			if (length > 0 && size > 0 && step > 0) {
				long held = length < offset + size ? 0 : (length - offset - size) / step + 1;
				if (held < n) {
					if (logShort) IJ.log(PRT.endsEarly(info[0].fileName, held, n));
					n = (int)held;
				}
			}
			for (int i=0; i<n; i++) {
				FileInfo fi = (FileInfo)info[0].clone();
				fi.nImages = 1;
				fi.longOffset = fi.getOffset() + i*(size + fi.getGap());
				stack.addImage(fi);
			}
		} else {
			FileInfo fi = info[0];
			if (fi.fileType==FileInfo.RGB48) {
				for (int slice=1; slice<=3; slice++) {
					FileInfo fi2 = (FileInfo)fi.clone();
					fi2.sliceNumber = slice;
					stack.addImage(fi2);
				}
			} else
				stack.addImage(fi);
		}
	}
	
	boolean showDialog() {
		String options = Macro.getOptions();
		if  (options!=null) {  //macro
			String optionsOrig = options;
			options = options.replace("open=", "dir=");
			options = options.replace("file=", "filter=");
			options =  options.replace("starting=","start=");
			options =  options.replace("number=","count=");
			options =  options.replace("increment=","step=");
			options =  options.replace("inc=","step=");
			if (!options.equals(optionsOrig))
				Macro.setOptions(options);
			if (options.contains("convert_to_rgb"))
				this.bitDepth = 24;
		}
		String countStr = "---";
		if (directorySet) {
			File f = new File(directory);
			String[] names = f.list();
			names = (new FolderOpener()).trimFileList(names);
			countStr = ""+names.length;
		} else
			directory = Prefs.get(DIR_KEY, IJ.getDir("downloads")+"stack/");
		GenericDialog gd = new GenericDialog("Import Image Sequence");
		gd.setInsets(5, 0, 0);
		gd.addDirectoryField("Dir:", directory);		
		gd.setInsets(2, 55, 10);
		gd.addMessage("drag and drop target", IJ.font10, Color.darkGray);
		gd.addChoice("Type:", types, bitDepthToType(bitDepth));
		gd.addStringField("Filter:", "", 10);
		gd.setInsets(0,55,0);
		gd.addMessage("enclose regex in parens", IJ.font10, Color.darkGray);
		gd.addNumericField("Start:", this.start, 0, 6, "");
		gd.addStringField("Count:", countStr, 6);
		gd.addNumericField("Step:", this.step, 0, 6, "");
		gd.addNumericField("Scale:", this.scale, 0, 6, "%");
		gd.addCheckbox("Sort names numerically", sortFileNames);
		gd.addCheckbox("Use virtual stack", openAsVirtualStack);
		gd.addCheckbox("Open as hyperstack (channels and frames from file names)", detectHyperstack);
		gd.addCheckbox("Open as separate images", false);		
		gd.addHelp(IJ.URL+"/docs/menus/file.html#seq1");
		gd.showDialog();
		if (gd.wasCanceled())
			return false;
		directory = gd.getNextString();
		Prefs.set(DIR_KEY, directory);
		gd.setSmartRecording(true);
		int index = gd.getNextChoiceIndex();
		bitDepth = typeToBitDepth(types[index]);
		filter = gd.getNextString();
		if (legacyRegex!=null)
			filter = "("+legacyRegex+")";			
		gd.setSmartRecording(true);
		this.start = (int)gd.getNextNumber();
		countStr = gd.getNextString();
		double count = Tools.parseDouble(countStr);
		if (!Double.isNaN(count))
			nFiles = (int)count;
		this.step = (int)gd.getNextNumber();
		if (this.step<1)
			this.step = 1;
		this.scale = gd.getNextNumber();
		if (this.scale<5.0) this.scale = 5.0;
		if (this.scale>100.0) this.scale = 100.0;
		sortFileNames = gd.getNextBoolean();
		if (!sortFileNames)
			sortByMetaData = false;
		openAsVirtualStack = gd.getNextBoolean();
		if (openAsVirtualStack)
			scale = 100.0;
		detectHyperstack = gd.getNextBoolean();
		openAsSeparateImages = gd.getNextBoolean();
		if (openAsSeparateImages)
			openAsVirtualStack = true;
		if (!IJ.macroRunning()) {
			staticSortFileNames = sortFileNames;
			if (!openAsSeparateImages)
				staticOpenAsVirtualStack = openAsVirtualStack;
		}
		return true;
	}
	
	public static String[] getFilteredList(String[] list, String filter, String title) {
		boolean isRegex = false;
		if (filter!=null && (filter.equals("") || filter.equals("*")))
			filter = null;
		if (list==null || filter==null)
			return list;
		if (title==null) {
			String[] list2 = new String[list.length];
			for (int i=0; i<list.length; i++)
				list2[i] = list[i];
			list = list2;
		}
		if (filter.length()>=2 && filter.startsWith("(")&&filter.endsWith(")")) {
			filter = filter.substring(1,filter.length()-1);
			isRegex = true;
		}
		int filteredImages = 0;
		for (int i=0; i<list.length; i++) {
			if (isRegex && containsRegex(list[i],filter,title!=null&&title.contains("(legacy)")))
				filteredImages++;
			else if (list[i].contains(filter))
				filteredImages++;
			else
				list[i] = null;
		}
		if (filteredImages==0) {
			if (title!=null) {
				if (isRegex)
					IJ.error(title, "None of the file names contain the regular expression '"+filter+"'.");
				else
					IJ.error(title, "None of the "+list.length+" files contain '"+filter+"' in the name.");
			}
			return null;
		}
		String[] list2 = new String[filteredImages];
		int j = 0;
		for (int i=0; i<list.length; i++) {
			if (list[i]!=null)
				list2[j++] = list[i];
		}
		list = list2;
		return list;
	}
	
	public static boolean containsRegex(String name, String regex, boolean legacy) {
		boolean contains = false;
		try {
			if (legacy)
				contains = name.matches(regex);
			else
				contains = name.replaceAll(regex,"").length()!=name.length();
			IJ.showStatus("");
		} catch(Exception e) {
			String msg = e.getMessage();
			int index = msg.indexOf("\n");
			if (index>0)
				msg = msg.substring(0,index);
			IJ.showStatus("Regex error: "+msg);
			contains = true;
		}
		return contains;
	}
	
	private int typeToBitDepth(String type) {
		int depth = 0;
		if (type.equals("16-bit")) depth=16;
		else if (type.equals("32-bit")) depth=32;
		else if (type.equals("RGB")) depth=24;
		return depth;
	}

	private String bitDepthToType(int bitDepth) {
		switch (bitDepth) {
			case 0: return types[0];
			case 16: return types[1];
			case 32: return types[2];
			case 24: return types[3];
		}
		return types[0];
	}

	/** Removes names that start with "." or end with ".db", ".txt", ".lut", "roi", ".pty", ".hdr", ".py", etc. */
	public String[] trimFileList(String[] rawlist) {
		int count = 0;
		for (int i=0; i< rawlist.length; i++) {
			String name = rawlist[i];
			if (name.startsWith(".")||name.equals("Thumbs.db")||excludedFileType(name))
				rawlist[i] = null;
			else
				count++;
		}
		if (count==0) return null;
		String[] list = rawlist;
		if (count<rawlist.length) {
			list = new String[count];
			int index = 0;
			for (int i=0; i< rawlist.length; i++) {
				if (rawlist[i]!=null)
					list[index++] = rawlist[i];
			}
		}
		return list;
	}
	
	/* Returns true if 'name' ends with ".txt", ".lut", ".roi", ".pty", ".hdr", ".java", ".ijm", ".py", ".js" or ".bsh. */
	public static boolean excludedFileType(String name) {
		if (name==null) return true;
		for (int i=0; i<excludedTypes.length; i++) {
			if (name.endsWith(excludedTypes[i]))
				return true;
		}
		return false;
	}
			
	public void openAsVirtualStack(boolean b) {
		openAsVirtualStack = b;
	}
	
	public void sortFileNames(boolean b) {
		sortFileNames = b;
	}
	
	public void sortByMetaData(boolean b) {
		sortByMetaData = b;
	}

	public void setDirectory(String path) {
		directory = path;
		directorySet = true;
	}

	/** Sorts file names containing numerical components.
	* @see ij.util.StringSorter#sortNumerically
	* Author: Norbert Vischer
	*/
	public String[] sortFileList(String[] list) {
		return StringSorter.sortNumerically(list);
	}

} // FolderOpener


