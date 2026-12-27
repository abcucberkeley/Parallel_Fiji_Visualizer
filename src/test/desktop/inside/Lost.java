package edu.abc.berkeley;

import java.io.File;
import java.nio.file.Files;

import ij.IJ;
import ij.ImagePlus;
import ij.ImageStack;
import ij.io.FileSaver;
import ij.measure.ResultsTable;
import ij.plugin.ParallelFolderOpener;
import ij.process.ShortProcessor;

/**
 * The window rests at a slice that cannot be read, in this Fiji's own ImageJ and ImageJ2: who takes its pixels is refused, or gets
 * the slice once the file is back; who only shows them is not refused. ImageJ has no counterpart: it shows zeros. The scripts are run
 * by Fiji, as the plugin takes what is in its package (this class) for its own.
 */
final class Lost extends Beside {
	private static final int N = 40, AT = 21;
	/** The ways of PFV_Desktop_Lost.groovy that take pixels, and those that only show them. */
	private static final String[] TAKE = { "the processor", "the mean", "a pixel", "a copy", "ImageJ2's dataset", "ImageJ2's display", "ImgLib2's image", "ImgLib2's image of the slice", "a script in the Script Editor", "a macro in the Script Editor" },
		SHOW = { "only the image's size", "its picture", "a lookup table", "the display range", "the Script Editor, for the size" };

	static void all() throws Exception {
		if (!has("UnreadPlane")) { skip("a slice that cannot be read, taken for data", "up to 1.8.2 who worked on the slice shown got the empty plane's zeros"); return; }
		System.setProperty("pfv.forceVirtual", "true");
		for (String kind : new String[] { "a folder", "a TIFF" }) for (boolean back : new boolean[] { false, true }) {
			String when = kind + (back ? ", the file is back: " : ", the file is gone: ");
			for (String way : TAKE) check(when + way, back ? "" + AT : "refused", tries(kind, back, way), back);
			if (!back) for (String way : SHOW) check(when + way, "ok", tries(kind, false, way), true);
			for (String way : new String[] { "Measure", "a macro's mean" }) check(when + way, back ? "" + AT : "refused", tries(kind, back, way), back);
		}
	}

	private static void check(String name, String expected, String found, boolean isValue) throws Exception {
		check(name, expected, isValue ? found.replace(".0", "").equals(expected) : found.matches("refused(.*(cannot be read any more|did not get to its end).*)?"), found);
		said.clear(); // (the plugin's message, which is ByHand's to look at)
	}

	private static int made;

	/** Slice n holds n in every pixel. The window comes to slice AT by the wheel. */
	private static String tries(String kind, boolean back, String way) throws Exception {
		File d = new File(DIR, "lost" + made++), lost;
		d.mkdir();
		ImagePlus i;
		if (kind.equals("a folder")) {
			for (int n = 1; n <= N; n++) new FileSaver(new ImagePlus("p", plane(n))).saveAsTiff(new File(d, String.format("p%02d.tif", n)).getPath());
			i = ParallelFolderOpener.open(d.getPath(), "virtual", null);
			ImagePlus its = i;
			edt(its::show);
			lost = new File(d, "p" + AT + ".tif");
		}
		else {
			ImageStack s = new ImageStack(300, 200);
			for (int n = 1; n <= N; n++) s.addSlice(plane(n));
			lost = new File(d, "one.tif");
			new FileSaver(new ImagePlus("p", s)).saveAsTiffStack(lost.getPath());
			i = open(lost);
		}
		((ij.ParallelVirtualStack) i.getStack()).setReadAhead(false);
		((ij.ParallelVirtualStack) i.getStack()).setMaxBlockPlanes(1);
		i.setSlice(AT - 1);
		for (int n : new int[] { 1, 5, 9, 13, 30, 33, 36, 39 }) i.getStack().getProcessor(n); // (so that the slice is not held)
		idle();
		byte[] was = Files.readAllBytes(lost.toPath());
		if (!until(10000, lost::delete)) throw new Exception(lost + " cannot be deleted: somebody keeps it open");
		wheel(i, 1);
		until(10000, () -> !said.isEmpty());
		idle();
		if (i.getCurrentSlice() != AT || said.isEmpty()) throw new Exception("no lost slice at " + i.getCurrentSlice() + ", messages " + said);
		if (back) Files.write(lost.toPath(), was);
		current(i);
		String r;
		if (way.equals("Measure")) {
			IJ.run("Set Measurements...", "mean redirect=None decimal=3");
			IJ.run("Clear Results");
			IJ.doCommand("Measure");
			Thread.sleep(300);
			idle();
			ResultsTable t = ResultsTable.getResultsTable();
			r = t.size() == 0 ? "refused" : "" + t.getValue("Mean", 0);
		}
		else if (way.startsWith("a macro's")) r = String.valueOf(IJ.runMacro("return \"\" + getValue(\"Mean\");")).replace("[aborted]", "refused");
		else {
			System.setProperty("pfv.desktop.way", way);
			System.clearProperty("pfv.desktop.script");
			IJ.doCommand("PFV Desktop Lost");
			r = until(60000, () -> System.getProperty("pfv.desktop.script") != null) ? System.getProperty("pfv.desktop.script") : "no answer within 60 s";
		}
		idle();
		if (i.isLocked()) r += ", and the image is locked";
		if (i.getCurrentSlice() != AT) r += ", and the window is at slice " + i.getCurrentSlice();
		close(i);
		return r;
	}

	private static ShortProcessor plane(int n) {
		ShortProcessor ip = new ShortProcessor(300, 200);
		ip.set(n);
		return ip;
	}
}
