package edu.abc.berkeley;

import java.io.File;
import java.util.List;
import java.util.Set;
import java.util.zip.CRC32;

import ij.IJ;
import ij.ImagePlus;
import ij.WindowManager;
import ij.gui.OvalRoi;
import ij.gui.Overlay;
import ij.io.Opener;
import ij.measure.ResultsTable;
import ij.plugin.Orthogonal_Views;
import ij.plugin.frame.RoiManager;

/** Other plugins on the plugin's image: Bio-Formats, Orthogonal Views, projections, the ROI Manager, and a script (ImageJ2's view of it). */
final class Others extends Beside {
	static void all() throws Exception {
		for (String f : new String[] { "hyper.tif", "s16.tif", "s8.tif", "s32.tif", "c4_32.tif" }) {
			ImagePlus[] p = pair(f);
			ImagePlus a = p[0], b = p[1];
			bioFormats(f, p);
			orthogonal(f, p);
			for (String m : new String[] { "Average Intensity", "Max Intensity", "Min Intensity", "Sum Slices", "Standard Deviation", "Median" })
				makes(f + ", Z Project " + m, a, b, ALL, i -> run(i, "Z Project...", "projection=[" + m + "]" + (i.getNFrames() > 1 ? " all" : "")));
			regions(f, p);
			script(f, p);
			closeAll();
			closeTools();
		}
	}

	private static void bioFormats(String f, ImagePlus[] p) throws Exception {
		ImagePlus[] r = new ImagePlus[2];
		for (int k = 0; k < 2; k++) {
			File o = new File(DIR, "bf" + k + ".ome.tif");
			o.delete();
			current(p[k]);
			run(p[k], "Bio-Formats Exporter", "save=[" + o + "] export compression=Uncompressed");
			idle();
			if (!o.exists()) throw new Exception("Bio-Formats wrote no file");
			r[k] = new Opener().openTiff(DIR.getPath() + File.separator, o.getName());
		}
		check(f + ", Bio-Formats' exporter", "the planes it writes of ImageJ's image", equalPlanes(r[0], r[1]), r[0] + ", " + r[1]);
		Set<Integer> before = ids();
		IJ.run("Bio-Formats Importer", "open=[" + new File(DIR, "bf0.ome.tif") + "] color_mode=Default view=Hyperstack stack_order=XYCZT");
		idle();
		List<ImagePlus> l = since(before);
		check(f + ", read again by Bio-Formats", "the plugin's planes", l.size() == 1 && equalPlanes(l.get(0), p[0]), l.toString());
		close(l.toArray(new ImagePlus[0]));
		new File(DIR, "bf0.ome.tif").delete();
		new File(DIR, "bf1.ome.tif").delete();
		said.clear();
		step(f + ", Bio-Formats");
	}

	private static void orthogonal(String f, ImagePlus[] p) throws Exception {
		String[] seen = { "", "" };
		for (int k = 0; k < 2; k++) {
			current(p[k]);
			Set<Integer> before = ids();
			run(p[k], "Orthogonal Views", "");
			until(5000, () -> Orthogonal_Views.getInstance() != null && since(before).size() >= 2);
			Thread.sleep(900);
			for (int turn = 0; turn < 2; turn++) {
				if (turn == 1) { edt(() -> Orthogonal_Views.getInstance().setCrossLoc(200, 300, 3)); Thread.sleep(700); }
				idle();
				for (ImagePlus v : since(before)) {
					CRC32 c = new CRC32();
					add(c, v.getProcessor().getPixels());
					seen[k] += v.getWidth() + "x" + v.getHeight() + " " + Long.toHexString(c.getValue()) + "; ";
				}
			}
			run(p[k], "Orthogonal Views", "");
			Thread.sleep(600);
			idle();
			close(since(before).toArray(new ImagePlus[0]));
		}
		check(f + ", Orthogonal Views", seen[1], seen[0].length() > 20 && seen[0].equals(seen[1]), seen[0]);
		for (ImagePlus i : p) { i.setOverlay((Overlay) null); i.deleteRoi(); }
		place(p[0], p[1]);
		same(f + ", after Orthogonal Views", p[0], p[1], ALL);
		step(f + ", Orthogonal Views");
	}

	private static void regions(String f, ImagePlus[] p) throws Exception {
		String[] table = new String[2], shown = new String[2];
		IJ.run("Set Measurements...", "area mean standard min integrated median stack redirect=None decimal=6");
		for (int k = 0; k < 2; k++) {
			RoiManager m = RoiManager.getRoiManager();
			m.reset();
			current(p[k]);
			p[k].setRoi(20, 30, 300, 200);
			m.addRoi(p[k].getRoi());
			p[k].setRoi(new OvalRoi(200, 100, 220, 260));
			m.addRoi(p[k].getRoi());
			IJ.run("Clear Results");
			IJ.runMacro("selectImage(" + p[k].getID() + "); roiManager('select', newArray(0, 1)); roiManager('multi-measure measure_all');");
			idle();
			ResultsTable t = ResultsTable.getResultsTable();
			StringBuilder b = new StringBuilder();
			for (int row = 0; row < t.size(); row++) b.append(t.getRowAsString(row)).append('\n');
			table[k] = b.toString();
			m.runCommand(p[k], "Show All");
			Thread.sleep(300);
			idle();
			shown[k] = Integer.toHexString(crc(picture(p[k])));
			m.runCommand(p[k], "Show None");
			p[k].deleteRoi();
			p[k].setOverlay((Overlay) null);
		}
		check(f + ", Multi Measure", "ImageJ's table, " + table[1].length() + " letters", table[0].length() > 100 && table[0].equals(table[1]), table[0].equals(table[1]) ? "the same" : table[0].substring(0, Math.min(300, table[0].length())) + " and " + table[1].substring(0, Math.min(300, table[1].length())));
		check(f + ", regions shown", shown[1], shown[0].equals(shown[1]), shown[0]);
		RoiManager.getRoiManager().close();
		step(f + ", regions");
	}

	/** PFV_Desktop_Script.groovy sums the pixels as ImageJ2 and ImgLib2 see them. */
	private static void script(String f, ImagePlus[] p) throws Exception {
		String[] is = new String[2];
		for (int k = 0; k < 2; k++) {
			System.clearProperty("pfv.desktop.script");
			current(p[k]);
			if (WindowManager.getCurrentImage() != p[k]) throw new Exception("not the current image");
			IJ.doCommand("PFV Desktop Script");
			until(60000, () -> System.getProperty("pfv.desktop.script") != null);
			idle();
			is[k] = String.valueOf(System.getProperty("pfv.desktop.script"));
		}
		check(f + ", a script", is[1], is[0].startsWith("dataset") && is[0].equals(is[1]), is[0]);
		step(f + ", script");
	}
}
