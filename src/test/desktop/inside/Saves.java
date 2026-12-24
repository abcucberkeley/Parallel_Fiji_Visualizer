package edu.abc.berkeley;

import java.io.File;
import java.nio.file.Files;
import java.util.Arrays;

import ij.IJ;
import ij.ImagePlus;
import ij.Prefs;
import ij.WindowManager;
import ij.io.Opener;
import ij.measure.Calibration;

/** The plugin's two buttons to save, and what ImageJ's own saves and commands make of the plugin's image. */
final class Saves extends Beside {
	static void all() throws Exception {
		Prefs.useJFileChooser = true;
		for (String f : new String[] { "s8.tif", "s16.tif", "s32.tif", "hyper.tif", "hyper8.tif", "hyper32.tif", "c7_16.tif", "time.tif", "one.tif", "lzw.tif", "h.zarr" }) {
			ImagePlus a = open(f);
			File zarr = new File(DIR, "saved_" + f + ".zarr"), tiff = new File(DIR, "saved_" + f + ".tif");
			save("Save as Zarr", a, zarr);
			ImagePlus b = open(zarr);
			compare(f + " saved as Zarr", a, b, false, false);
			made(f + " saved as Zarr", b);
			save("Save as Tiff", a, tiff);
			ImagePlus c = open(tiff);
			// (an image that is not from ImageJ's TIFF is saved in the plugin's own form, which keeps the planes in one row and which ImageJ alone need not open)
			boolean own = f.equals("lzw.tif") || f.equals("h.zarr");
			compare(f + " saved as Tiff", a, c, true, own);
			made(f + " saved as Tiff", c);
			said.clear();
			ImagePlus d = new Opener().openTiff(DIR.getPath() + File.separator, tiff.getName());
			idle();
			if (own && d == null) note(f + " saved as Tiff: ImageJ alone does not open it", said.toString());
			else compare(f + " saved as Tiff, read by ImageJ", a, d, !own, own);
			said.clear();
			close(a, b, c);
			step("saved " + f);
			delete(zarr);
			delete(tiff);
		}
	}

	private static void save(String button, ImagePlus i, File f) throws Exception {
		current(i);
		choose = f;
		pressPfv(button);
		until(8000, () -> alive("PFV save") || f.exists());
		Thread.sleep(200);
		until(60000, () -> !alive("PFV save"));
		idle();
		String[] left = DIR.list((x, n) -> n.contains("tmp") || n.contains("part") || n.startsWith("."));
		check(button + " " + f.getName(), "the file, and nothing left beside it", f.exists() && left.length == 0, (f.exists() ? "written" : "not written") + ", left " + Arrays.toString(left));
	}

	private static String scale(ImagePlus i) {
		Calibration c = i.getCalibration();
		return c.pixelWidth + " " + c.pixelHeight + " " + c.pixelDepth + " " + c.getUnit() + " " + c.frameInterval;
	}

	private static void compare(String name, ImagePlus a, ImagePlus b, boolean calibrated, boolean row) throws Exception {
		if (b == null) { check(name, "an image", false, "none: " + said); return; }
		String want = (row ? "1/" + a.getStackSize() + "/1" : a.getNChannels() + "/" + a.getNSlices() + "/" + a.getNFrames()) + " " + a.getBitDepth() + " bits", is = b.getNChannels() + "/" + b.getNSlices() + "/" + b.getNFrames() + " " + b.getBitDepth() + " bits";
		boolean planes = equalPlanes(a, b), scale = scale(a).equals(scale(b));
		check(name, want + ", every plane, " + scale(a), is.equals(want) && planes && (scale || !calibrated), is + ", " + (planes ? "every plane" : "PLANES DIFFER") + ", " + scale(b));
		if (!scale && !calibrated) note(name + ": the scale is not kept", scale(a) + " became " + scale(b));
	}

	static void delete(File f) {
		File[] l = f.listFiles();
		if (l != null) for (File x : l) delete(x);
		f.delete();
	}

	/** ImageJ's own saves and commands, on the plugin's image and on ImageJ's. */
	static void imageJs() throws Exception {
		for (String f : new String[] { "s8.tif", "s16.tif", "s32.tif", "hyper.tif", "hyper8.tif" }) {
			ImagePlus[] p = pair(f);
			ImagePlus a = p[0], b = p[1];
			for (String[] s : new String[][] { { "Tiff", ".tif" }, { "ZIP", ".zip" }, { "Raw data", ".raw" }, { "PNG", ".png" }, { "Jpeg", ".jpg" }, { "Gif", ".gif" }, { "LUT", ".lut" } })
				if (!s[0].equals("Gif") || a.getBitDepth() == 8) saveAs(f, a, b, s[0], s[1]);
			sequence(f, a, b);
			said.clear();
			step(f + ", ImageJ's saves");
			commands(f, a, b);
			closeAll();
		}
	}

	private static void saveAs(String f, ImagePlus a, ImagePlus b, String format, String extension) throws Exception {
		File x = new File(DIR, "ija" + extension), y = new File(DIR, "ijb" + extension);
		// (Save As names the image after the file, and the file holds the image's name: the same for both. TIFF: the image itself, others a copy)
		String ta = a.getTitle(), tb = b.getTitle();
		ImagePlus ca = format.equals("Tiff") ? a : a.duplicate(), cb = format.equals("Tiff") ? b : b.duplicate();
		ca.setTitle("t");
		cb.setTitle("t");
		IJ.saveAs(ca, format, x.getPath());
		IJ.saveAs(cb, format, y.getPath());
		a.setTitle(ta);
		b.setTitle(tb);
		boolean ok;
		if (format.equals("ZIP")) ok = equalPlanes(new Opener().openZip(x.getPath()), new Opener().openZip(y.getPath())); // (it holds the time)
		else ok = x.exists() && y.exists() && Arrays.equals(Files.readAllBytes(x.toPath()), Files.readAllBytes(y.toPath()));
		check(f + ", ImageJ's Save As " + format, "the file it writes of its own image, " + y.length() + " bytes", ok, x.length() + " bytes");
		delete(x);
		delete(y);
	}

	private static void sequence(String f, ImagePlus a, ImagePlus b) throws Exception {
		File x = new File(DIR, "seqa"), y = new File(DIR, "seqb");
		x.mkdir();
		y.mkdir();
		run(a, "Image Sequence... ", "dir=[" + x + File.separator + "] format=TIFF name=q");
		run(b, "Image Sequence... ", "dir=[" + y + File.separator + "] format=TIFF name=q");
		String[] nx = x.list(), ny = y.list();
		Arrays.sort(nx);
		Arrays.sort(ny);
		boolean ok = nx.length > 0 && Arrays.equals(nx, ny);
		for (int k = 0; ok && k < nx.length; k++) ok = Arrays.equals(Files.readAllBytes(new File(x, nx[k]).toPath()), Files.readAllBytes(new File(y, ny[k]).toPath()));
		check(f + ", ImageJ's Image Sequence", "the files it writes of its own image, " + ny.length, ok, nx.length + " files");
		delete(x);
		delete(y);
	}

	/** On the image itself, and on a copy (those that change it). ImageJ looks at a new image's range on a thread of its own, hence calm. */
	private static void commands(String f, ImagePlus a, ImagePlus b) throws Exception {
		boolean hyper = a.isHyperStack();
		int bits = a.getBitDepth();
		for (String[] c : new String[][] { { "Z Project...", "projection=[Max Intensity]" }, { "Z Project...", "projection=[Average Intensity]" }, { "Z Project...", "projection=[Standard Deviation]" }, { "Z Project...", "projection=Median" },
			{ "Reslice [/]...", "output=0.3 start=Top avoid" }, { "Scale...", "x=0.5 y=0.5 z=1.0 interpolation=Bilinear average process create title=sc" }, hyper ? new String[] { "Make Substack...", "channels=1-2 slices=2-4 frames=1" } : new String[] { "Make Substack...", "slices=2,4" },
			hyper ? new String[] { "Stack to RGB", "slices keep" } : new String[] { "Make Montage...", "columns=3 rows=2 scale=0.25" } }) makes(f + ", " + c[0] + " " + c[1], a, b, ALL, i -> run(i, c[0], c[1]));
		if (!hyper) makes(f + ", Plot Z-axis Profile", a, b, ALL, i -> run(i, "Plot Z-axis Profile", ""));
		for (String[] c : new String[][] { { "Bin...", "x=2 y=2 z=1 bin=Average" }, { hyper ? "Split Channels" : "Stack to Images", "" }, { "Gaussian Blur...", "sigma=2 stack" }, { "Median...", "radius=1 stack" }, { "Subtract Background...", "rolling=30 stack" }, { "Multiply...", "value=1.3 stack" },
			{ "Flip Vertically", "stack" }, { "Rotate 90 Degrees Right", "" }, { "Enhance Contrast...", "saturated=0.3" }, { "Rotate... ", "angle=12 grid=1 interpolation=Bilinear stack" }, { "Unsharp Mask...", "radius=1 mask=0.60 stack" }, { "Find Edges", "stack" },
			{ bits == 8 ? "16-bit" : "8-bit", "" }, { "Reverse", "" }, { "Convert to Mask", "method=Otsu background=Dark calculate" }, { "Crop", "" } }) {
			if (hyper && c[0].equals("Reverse")) continue;
			makes(f + ", " + c[0] + " " + c[1], a, b, ALL, i -> {
				ImagePlus j = i.duplicate();
				j.setTitle("j");
				j.show();
				calm();
				current(j);
				if (c[0].equals("Crop")) j.setRoi(50, 40, 300, 250);
				run(j, c[0], c[1]);
				// (ImageJ sometimes gives the reversed copy the range of a new image instead of the one set, two of its own images too)
				if (c[0].equals("Reverse")) { idle(); j.setDisplayRange(i.getDisplayRangeMin(), i.getDisplayRangeMax()); j.updateAndDraw(); }
			});
		}
		if (!hyper) both(f + ", a slice added and one deleted", a, b, ALL, i -> {
			i.setSlice(2);
			calm();
			run(i, "Add Slice", "");
			calm();
			i.setSlice(4);
			calm();
			run(i, "Delete Slice", "");
			calm();
		});
		both(f + ", Gaussian Blur on it", a, b, ALL, i -> run(i, "Gaussian Blur...", "sigma=1.5 stack"));
		both(f + ", Image > Type", a, b, ALL, i -> run(i, bits == 16 ? "8-bit" : bits == 8 ? "32-bit" : "16-bit", ""));
		both(f + ", Properties", a, b, ALL, i -> run(i, "Properties...", "unit=nm pixel_width=2 pixel_height=2 voxel_depth=5"));
		String[] r = new String[2];
		for (int k = 0; k < 2; k++) {
			current(k == 0 ? a : b);
			r[k] = IJ.runMacro("s=''; for (n=1; n<=nSlices; n++) { setSlice(n); getStatistics(area, mean, min, max, std); s=s+d2s(getPixel(10+n, 20),4)+' '+d2s(mean,6)+' '+d2s(std,6)+' '+d2s(min,3)+' '+d2s(max,3)+' '+getMetadata('Label')+'|'; } return s;");
		}
		check(f + ", a macro reads the slices", r[1], r[0].length() > 50 && r[0].equals(r[1]), r[0].equals(r[1]) ? "the same" : r[0]);
		step(f + ", commands");
	}
}
