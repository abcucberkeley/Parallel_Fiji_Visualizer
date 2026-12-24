package edu.abc.berkeley;

import java.io.File;
import java.io.PrintWriter;
import java.util.List;
import java.util.Set;

import ij.ImagePlus;
import ij.Prefs;
import ij.plugin.FolderOpener;

/** Folders and text lists, the first of the session and later ones, and several files dropped at once. */
final class Folders extends Beside {
	static void all() throws Exception {
		// (the first at once, while the plugin still gets ready)
		numbered("the first folder");
		numbered("the same folder again");
		for (String f : new String[] { "cameras", "stacks" }) {
			ImagePlus a = open(f), b = new FolderOpener().openFolder(new File(DIR, f).getPath());
			made("folder " + f, a);
			// (the plugin sorts what the names tell into channels, time points and cameras, ImageJ by name)
			int there = 0;
			for (int k = 1; k <= b.getStackSize(); k++) {
				boolean found = false;
				for (int m = 1; !found && m <= a.getStackSize(); m++) found = eq(b.getStack().getPixels(k), a.getStack().getPixels(m));
				if (found) there++;
			}
			check("folder " + f, "each of ImageJ's " + b.getStackSize() + " planes once", there == b.getStackSize() && a.getStackSize() == there, there + " found in " + a.getStackSize());
			closeAll();
			step("folder " + f);
		}
		ready();
		textList();
		List<ImagePlus> l = drop(3, new File(DIR, "c3_16.tif"), new File(DIR, "h.zarr"), new File(DIR, "cameras"));
		until(20000, () -> ids().size() == 3);
		check("three dropped at once", "three images", since(java.util.Collections.<Integer>emptySet()).size() == 3, l.toString());
		for (ImagePlus i : since(java.util.Collections.<Integer>emptySet())) made("dropped at once, " + i.getTitle(), i);
		closeAll();
		step("three at once");
	}

	private static void numbered(String name) throws Exception {
		ImagePlus a = open("numbered"), b = new FolderOpener().openFolder(new File(DIR, "numbered").getPath());
		b.show();
		check(name, "ImageJ's 25 planes in its order", a.getStackSize() == 25 && equalPlanes(a, b), a.getStackSize() + " planes, equal " + equalPlanes(a, b));
		String ra = a.getDisplayRangeMin() + "-" + a.getDisplayRangeMax(), rb = b.getDisplayRangeMin() + "-" + b.getDisplayRangeMax();
		check(name + ": the display range", rb, ra.equals(rb), ra);
		String[] la = labels(a).split("\\|"), lb = labels(b).split("\\|");
		boolean ends = la.length == lb.length;
		for (int k = 0; ends && k < la.length; k++) ends = lb[k].endsWith(la[k]);
		check(name + ": the labels", "ImageJ's or their ends: " + lb[0], ends, la[0]);
		made(name, a);
		close(a, b);
		step(name);
	}

	private static void textList() throws Exception {
		File list = new File(DIR, "beside_list.txt");
		try (PrintWriter w = new PrintWriter(list, "UTF-8")) {
			for (int k : new int[] { 3, 1, 12, 2, 20 }) w.println(new File(DIR, "numbered/img_" + k + ".tif"));
			w.println(new File(DIR, "h.zarr"));
			w.println(list); // (not an image: it is passed over)
			w.println(new File(DIR, "cameras/CamA_ch0_stack0000_488nm_0000000msec.tif"));
		}
		Prefs.useJFileChooser = true;
		String want = "img_3.tif, img_1.tif, img_12.tif, img_2.tif, img_20.tif, h.zarr, CamA_ch0_stack0000_488nm_0000000msec.tif, ";
		for (int round = 1; round <= 2; round++) {
			Set<Integer> before = ids();
			choose = list;
			pressPfv("Import from Text List");
			until(60000, () -> ids().size() >= before.size() + 7);
			Thread.sleep(300);
			idle();
			List<ImagePlus> l = since(before);
			StringBuilder o = new StringBuilder();
			for (ImagePlus i : l) o.append(i.getTitle()).append(", ");
			check("text list, " + round, want, o.toString().equals(want), o.toString());
			for (ImagePlus i : l) {
				made("text list, " + round + ", " + i.getTitle() + " as made", i);
				if (!i.getTitle().startsWith("img")) continue;
				ImagePlus r = byImageJ("numbered" + File.separator + i.getTitle());
				place(i, r);
				same("text list, " + round + ", " + i.getTitle(), i, r, ALL);
				close(r);
			}
			closeAll();
			step("text list, " + round);
		}
	}
}
