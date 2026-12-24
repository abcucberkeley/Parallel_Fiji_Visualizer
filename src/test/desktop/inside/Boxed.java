package edu.abc.berkeley;

import java.awt.Checkbox;
import java.io.File;
import java.util.function.Consumer;

import ij.*;
import ij.gui.GenericDialog;
import ij.io.FileSaver;
import ij.io.Opener;
import ij.plugin.FolderOpener;
import ij.process.ShortProcessor;

/**
 * Folders opened as virtual stacks: with the dialog's box (boxed), beside the same folder in memory, whose planes are compared
 * with ImageJ's or with those written; and because they do not fit in Fiji's memory (tooBig, in a Fiji with a small heap).
 */
final class Boxed extends Beside {
	private static final int ZARRS = 4, W = 2048, H = 1024, FILES = 12, EACH = 25;

	private static ImageStack written(int zarr) { return TestFiles.image(500, 400, 16, 1, 7 + zarr, 1).getStack(); }

	static void boxed() throws Exception {
		if (!has("FolderPlanes")) { skip("folders with the dialog's virtual box", "not in this jar"); return; }
		brighter();
		File zarrs = new File(DIR, "zarrs");
		if (!zarrs.exists()) {
			zarrs.mkdir();
			for (int k = 0; k < ZARRS; k++) {
				// (as many planes in each, of another picture)
				ImageStack s = written(k), t = new ImageStack(s.getWidth(), s.getHeight());
				for (int z = 1; z <= 7; z++) t.addSlice(s.getProcessor(k + z));
				PWZ.write(new ImagePlus("z", t), new File(zarrs, "z_" + k + ".zarr"));
			}
		}
		for (String f : new String[] { "numbered", "stacks", "cameras", "zarrs" }) {
			ImagePlus m = opened(f, false), v = opened(f, true), own = null;
			check(f + " with the virtual box", "a virtual stack beside one in memory", v.getStack().isVirtual() && !m.getStack().isVirtual(), "virtual " + v.getStack().isVirtual() + " and " + m.getStack().isVirtual());
			if (f.equals("zarrs")) {
				ImageStack all = new ImageStack(500, 400);
				for (int k = 0; k < ZARRS; k++) for (int z = 1; z <= 7; z++) all.addSlice(written(k).getProcessor(k + z));
				own = new ImagePlus("written", all);
			}
			else if (!f.equals("cameras")) own = new FolderOpener().openFolder(new File(DIR, f).getPath()); // (ImageJ sorts these otherwise: see Folders)
			if (own != null) check(f + ", every plane of every file", f.equals("zarrs") ? "as written: " + own.getStackSize() : "ImageJ's " + own.getStackSize(), equalPlanes(v, own), v.getStackSize() + " planes, equal " + equalPlanes(v, own));
			String wrong = "";
			for (int k = 1; k <= v.getStackSize() && wrong.isEmpty(); k++) if (!eq(named(f, v.getStack().getSliceLabel(k)), v.getStack().getPixels(k))) wrong = "plane " + k + ", \"" + v.getStack().getSliceLabel(k) + "\", is another";
			check(f + ": the labels", "each names the file, and the slice in it, whose plane it is", wrong.isEmpty(), wrong.isEmpty() ? labels(v).replaceAll("^(.{80}).*", "$1...") : wrong);
			// Beside it ImageJ's own virtual stack of the same files, or, as that shows one plane of each, the folder in memory where
			// they hold several. (With the box one channel is shown at a time, with the display range of the first file)
			ImageStack beside = m.getStack();
			if (f.equals("numbered") || f.equals("cameras")) {
				VirtualStack own2 = new VirtualStack(m.getWidth(), m.getHeight(), null, new File(DIR, f).getPath());
				for (int k = 1; k <= v.getStackSize(); k++) own2.addSlice(v.getStack().getSliceLabel(k).split("\n")[0]);
				beside = own2;
			}
			ImagePlus r = new ImagePlus(m.getTitle(), beside);
			r.setCalibration(m.getCalibration());
			r.setDimensions(m.getNChannels(), m.getNSlices(), m.getNFrames());
			r.setOpenAsHyperStack(m.isHyperStack());
			edt(m::hide);
			r.show();
			flush();
			for (ImagePlus i : new ImagePlus[] { r, v }) edt(() -> { i.setDisplayRange(100, 2500); i.updateAndDraw(); });
			place(v, r);
			same(f + " with the box", v, r, PIXELS | SHOWN);
			step(f + " with the box");
			int n = r.getStackSize();
			for (int at : new int[] { n, n / 2, 2 }) both(f + " with the box, slice " + at, v, r, SHOWN, i -> edt(() -> i.setSlice(at)));
			both(f + " with the box, wheel", v, r, SHOWN, i -> { wheel(i, 1); Thread.sleep(300); });
			makes(f + " with the box, Duplicate", v, r, PIXELS | SHOWN, i -> run(i, "Duplicate...", "duplicate"));
			close(v, r);
		}
	}

	private static ImagePlus byImageJsCommand(String folder) throws Exception {
		java.util.Set<Integer> before = ids();
		IJ.run("Image Sequence...", "select=[" + new File(DIR, folder) + File.separator + "] dir=[" + new File(DIR, folder) + File.separator + "] sort use");
		idle();
		java.util.List<ImagePlus> l = since(before);
		if (l.size() != 1) throw new Exception("ImageJ's Image Sequence opened " + l);
		return l.get(0);
	}

	/**
	 * Files each brighter than the one before, all saved with one display range: what is made of their virtual stack by that range
	 * (RGB, 8 bits, an AVI) must keep the steps from file to file, as with ImageJ's own.
	 */
	private static void brighter() throws Exception {
		File dir = new File(DIR, "brighter");
		if (!dir.exists()) {
			dir.mkdir();
			for (int k = 0; k < 4; k++) {
				short[] p = new short[300 * 200];
				for (int n = 0; n < p.length; n++) p[n] = (short) (300 + 800 * k + n % 300 * 2 + n / 300);
				ImagePlus i = new ImagePlus("b", new ShortProcessor(300, 200, p, null));
				i.setDisplayRange(100, 4000);
				if (!new FileSaver(i).saveAsTiff(new File(dir, "b_" + k + ".tif").getPath())) throw new java.io.IOException("could not write " + dir);
			}
		}
		for (String to : new String[] { "AVI", "RGB Color", "8-bit" }) {
			String name = "4 files of one display range with the box, " + to;
			ImagePlus v = opened("brighter", true), r = byImageJsCommand("brighter");
			check(name + ": opened", "two virtual stacks of 4 slices", v.getStack().isVirtual() && r.getStack().isVirtual() && v.getStackSize() == 4 && r.getStackSize() == 4, v + " and " + r);
			place(v, r);
			if (!to.equals("AVI")) both(name, v, r, PIXELS | SHOWN, i -> run(i, to, ""));
			if (!to.equals("8-bit")) {
				ImagePlus[] film = new ImagePlus[2];
				for (int n = 0; n < 2; n++) {
					File f = new File(DIR, "brighter_" + n + ".avi");
					f.delete();
					run(n == 0 ? v : r, "AVI... ", "compression=None frame=7 save=[" + f + "]");
					idle();
					film[n] = ij.plugin.AVI_Reader.open(f.getPath(), false);
				}
				String frames = "";
				for (int k = 1; k <= 4 && film[0] != null && film[1] != null; k++) frames += (k > 1 ? ", " : "") + mean(film[0], k) + " for " + mean(film[1], k);
				check(name + (to.equals("AVI") ? "" : ", then AVI") + ": every frame", "ImageJ's 4 frames", film[1] != null && film[1].getStackSize() == 4 && equalPlanes(film[0], film[1]), "their means: " + frames);
			}
			close(v, r);
			step(name);
		}
	}

	private static String mean(ImagePlus i, int k) { return k > i.getStackSize() ? "none" : String.format(java.util.Locale.ROOT, "%.1f", i.getStack().getProcessor(k).getStatistics().mean); }

	/** The plane that a label names: as written, or by ImageJ, which hands the TIFFs of the plugin's own writer to Bio-Formats. */
	private static Object named(String folder, String label) {
		String[] of = label.split("[:\n]");
		int slice = of.length > 1 && of[1].matches("\\d+") ? Integer.parseInt(of[1]) : 1;
		if (folder.equals("zarrs")) { int k = of[0].charAt(2) - '0'; return written(k).getPixels(k + slice); }
		ImagePlus i = new Opener().openImage(new File(DIR, folder).getPath() + File.separator, of[0]);
		return i == null || slice > i.getStackSize() ? null : i.getStack().getPixels(slice);
	}

	private static ImagePlus opened(String folder, boolean virtual) throws Exception {
		Consumer<java.awt.Window> tick = w -> {
			for (Object c : ((GenericDialog) w).getCheckboxes()) if (((Checkbox) c).getLabel().equals("Use virtual stack")) ((Checkbox) c).setState(virtual);
		};
		answers.add(tick);
		return open(folder);
	}

	static void tooBig() throws Exception {
		if (!has("FolderPlanes")) { skip("a folder bigger than Fiji's memory", "not in this jar"); return; }
		long heap = Runtime.getRuntime().maxMemory(), bytes = 2L * W * H * EACH * FILES;
		check("a Fiji with little memory", "less than the " + (bytes >> 20) + " MB of the folder", heap < bytes, (heap >> 20) + " MB");
		for (boolean zarr : new boolean[] { false, true }) {
			File dir = new File(DIR, zarr ? "bigzarrs" : "bigtiffs");
			dir.mkdir();
			try {
				for (int k = 0; k < FILES; k++) {
					String name = String.format("part_%02d", k);
					if (!zarr) { TestFiles.imageJ(new File(dir, name + ".tif"), W, H, EACH, k * EACH, 16); continue; }
					ImageStack s = new ImageStack(W, H);
					for (int z = 0; z < EACH; z++) s.addSlice(new ShortProcessor(W, H, TestFiles.deepPlane(W, H, k * EACH + z), null));
					PWZ.write(new ImagePlus("z", s), new File(dir, name + ".zarr"));
				}
				tooBig(dir);
			}
			finally {
				closeAll();
				delete(dir);
			}
		}
	}

	private static void tooBig(File dir) throws Exception {
		String name = dir.getName();
		ImagePlus v = open(dir);
		int n = FILES * EACH;
		check(name + " opened", n + " planes, a virtual stack", v.getStack().isVirtual() && v.getStackSize() == n, v.getStackSize() + " planes, virtual " + v.getStack().isVirtual());
		String log = String.valueOf(IJ.getLog());
		check(name + ": the Log", "a line that it is opened as a virtual stack", log.contains(name + ": opened as a virtual stack"), log);
		int wrong = 0, first = 0;
		for (int k = 1; k <= Math.min(n, v.getStackSize()); k++) if (!eq(v.getStack().getPixels(k), TestFiles.deepPlane(W, H, k - 1))) { wrong++; if (first == 0) first = k; }
		check(name + ": every plane", "as written", wrong == 0, wrong == 0 ? n + " planes right" : wrong + " wrong, the first " + first);
		// On the screen beside ImageJ's image of the same plane
		ImagePlus one = new ImagePlus("one", new ShortProcessor(W, H, TestFiles.deepPlane(W, H, 0), null));
		one.show();
		for (int at : new int[] { 1, n, n / 2, n / 2 + 1, 26 }) {
			edt(() -> {
				v.setSlice(at);
				v.setDisplayRange(0, 6000);
				v.updateAndDraw();
				one.setProcessor(new ShortProcessor(W, H, TestFiles.deepPlane(W, H, at - 1), null));
				one.setDisplayRange(0, 6000);
				one.updateAndDraw();
			});
			place(v, one);
			check(name + ", slice " + at + " on the screen", "as ImageJ draws the plane written", java.util.Arrays.equals(picture(v), picture(one)), "slice " + v.getCurrentSlice());
		}
		step(name);
	}

	private static void delete(File f) {
		File[] in = f.listFiles();
		if (in != null) for (File x : in) delete(x);
		f.delete();
	}
}
