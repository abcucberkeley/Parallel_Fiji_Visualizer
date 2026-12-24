package edu.abc.berkeley;

import java.awt.Checkbox;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.Vector;
import java.util.concurrent.*;

import ij.IJ;
import ij.ImagePlus;
import ij.WindowManager;
import ij.gui.GenericDialog;
import ij.gui.OvalRoi;
import ij.plugin.Duplicator;

/** Duplicate: whole, a part, with a selection, from a macro, several at once; then the copy or the original changed. */
final class Copies extends Beside {
	private static void duplicate(ImagePlus i, String options) { run(i, "Duplicate...", "title=d" + options); }

	private static void byDialog(ImagePlus i) throws Exception {
		answers.add(w -> {
			Vector<?> v = ((GenericDialog) w).getCheckboxes();
			if (v != null) for (Object o : v) if (((Checkbox) o).getLabel().contains("uplicate")) ((Checkbox) o).setState(true);
		});
		IJ.doCommand("Duplicate...");
		if (!until(20000, () -> dialogOpen())) { answers.clear(); throw new NoDialog(); }
		until(20000, () -> !dialogOpen() && !busy());
		answers.clear();
	}

	static void all() throws Exception {
		for (String f : new String[] { "big", "s8", "s32", "one", "hyper", "hyper8", "hyper32", "small", "time" }) {
			ImagePlus[] p = pair(f + ".tif");
			ImagePlus a = p[0], b = p[1];
			String all = a.getStackSize() == 1 ? "" : " duplicate";
			makes(f + " whole", a, b, ALL, i -> duplicate(i, all));
			// (ImageJ proposes a name that goes by how its dialog was last answered: once unseen, so that both get the same)
			if (f.equals("big")) { current(b); Set<Integer> before = ids(); byDialog(b); idle(); close(since(before).toArray(new ImagePlus[0])); }
			makes(f + " by its dialog", a, b, ALL, Copies::byDialog);
			makes(f + ", rectangle", a, b, ALL, i -> { i.setRoi(33, 21, 301, 207); duplicate(i, " duplicate"); });
			makes(f + ", oval", a, b, ALL, i -> { i.setRoi(new OvalRoi(33, 21, 301, 207)); duplicate(i, " duplicate"); });
			makes(f + ", one slice", a, b, ALL, i -> { i.deleteRoi(); duplicate(i, ""); });
			if (f.startsWith("hyper")) {
				makes(f + ", a part", a, b, ALL, i -> duplicate(i, " duplicate channels=2 slices=2-5 frames=2-3"));
				makes(f + ", two channels", a, b, ALL, i -> duplicate(i, " duplicate channels=1-2 slices=3 frames=1-3"));
				makes(f + ", a part with a selection", a, b, ALL, i -> { i.setRoi(10, 20, 400, 200); duplicate(i, " duplicate channels=1-2 slices=1-6 frames=2"); i.deleteRoi(); });
			}
			else if (a.getStackSize() > 3) makes(f + ", a range", a, b, ALL, i -> duplicate(i, " duplicate range=2-4"));
			both(f + ", the original afterwards", a, b, ALL, i -> i.deleteRoi());
			makes(f + ", the original inverted after", a, b, ALL, i -> { duplicate(i, " duplicate"); run(i, "Invert", "stack"); });
			makes(f + ", the copy changed", a, b, ALL, i -> { duplicate(i, " duplicate"); ImagePlus d = WindowManager.getCurrentImage(); if (d != i) { calm(); run(d, "Add...", "value=7 stack"); } });
			both(f + ", the original after the copies changed", a, b, ALL, i -> { });
			close(a, b);
		}
		atOnce();
	}

	private static void atOnce() throws Exception {
		ImagePlus[] p = pair("big.tif"), q = pair("hyper.tif");
		for (int round = 1; round <= 3; round++) {
			makes("two in a row by a macro, " + round, p[0], p[1], ALL, i -> IJ.runMacro("selectImage(" + i.getID() + "); run('Duplicate...', 'title=d1 duplicate'); selectImage(" + i.getID() + "); run('Duplicate...', 'title=d2 duplicate range=5-20');"));
			ExecutorService e = Executors.newFixedThreadPool(4);
			List<Future<ImagePlus>> l = new ArrayList<Future<ImagePlus>>();
			for (int k = 0; k < 4; k++) { ImagePlus from = k % 2 == 0 ? p[0] : q[0]; l.add(e.submit(() -> new Duplicator().run(from))); }
			boolean right = true;
			for (int k = 0; k < 4; k++) right &= equalPlanes(l.get(k).get(120, TimeUnit.SECONDS), k % 2 == 0 ? p[1] : q[1]);
			e.shutdown();
			check("four at once, " + round, "every plane right", right, "" + right);
			Set<Integer> before = ids();
			Thread m = new Thread(() -> duplicate(p[0], "m1 duplicate")), n = new Thread(() -> duplicate(q[0], "m2 duplicate"));
			m.start(); n.start();
			m.join(120000); n.join(120000);
			idle();
			List<ImagePlus> made = since(before);
			right = made.size() == 2;
			for (ImagePlus i : made) right &= equalPlanes(i, i.getTitle().equals("dm1") ? p[1] : q[1]);
			check("two commands at once, " + round, "two images, every plane right", right, made.toString());
			close(made.toArray(new ImagePlus[0]));
			step("at once, " + round);
		}
		closeAll();
	}
}
