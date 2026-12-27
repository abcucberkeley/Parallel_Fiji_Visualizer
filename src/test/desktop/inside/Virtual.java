package edu.abc.berkeley;

import java.awt.Frame;
import java.awt.Scrollbar;
import java.awt.Window;
import java.awt.event.AdjustmentEvent;
import java.awt.event.KeyEvent;
import java.io.File;
import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.*;
import java.util.stream.Stream;

import ij.*;
import ij.gui.ScrollbarWithLabel;
import ij.gui.StackWindow;
import ij.measure.ResultsTable;
import ij.plugin.Duplicator;
import ij.plugin.ZProjector;
import ij.plugin.frame.SyncWindows;
import ij.process.ImageProcessor;
import ij.process.ShortProcessor;

/** Virtual stacks: every way to move in them, and files that change, vanish or are damaged while they are open. */
final class Virtual extends Beside {
	private static final int W = 400, H = 350, N = 60;
	/** The salt of the planes in a file that takes another's place. */
	private static final int NEW = 1000;

	/** ImageJ's own virtual stack, over planes in memory: ImageJ treats virtual stacks in ways of their own, which must not be taken for the plugin's. */
	private static final class Planes extends VirtualStack {
		private final ImageStack from;

		Planes(ImageStack from) { this.from = from; setColorModel(from.getColorModel()); }

		@Override public int size() { return from == null ? 0 : from.size(); }
		@Override public int getSize() { return size(); }
		@Override public int getWidth() { return from.getWidth(); }
		@Override public int getHeight() { return from.getHeight(); }
		@Override public int getBitDepth() { return from.getBitDepth(); }
		@Override public String getSliceLabel(int n) { return from.getSliceLabel(n); }
		@Override public Object getPixels(int n) { return getProcessor(n).getPixels(); }
		@Override public ImageProcessor getProcessor(int n) {
			ImageProcessor ip = from.getProcessor(n).duplicate();
			if (getColorModel() != null) ip.setColorModel(getColorModel()); // (a LUT chosen since included, as in ImageJ's)
			return ip;
		}
	}

	/** b's planes in ImageJ's own virtual stack, with the settings of a, the plugin's. */
	private static ImagePlus beside(ImagePlus a, ImagePlus b) throws Exception {
		ImageStack s = new ImageStack(b.getWidth(), b.getHeight(), a.getStack().getColorModel());
		for (int k = 1; k <= b.getStackSize(); k++) s.addSlice(a.getStack().getSliceLabel(k), b.getStack().getPixels(k));
		ImagePlus i = new ImagePlus("b", new Planes(s));
		i.setCalibration(a.getCalibration());
		i.setDimensions(a.getNChannels(), a.getNSlices(), a.getNFrames());
		i.setOpenAsHyperStack(a.isHyperStack());
		i.setDisplayRange(a.getDisplayRangeMin(), a.getDisplayRangeMax());
		i.show();
		i.setDisplayRange(a.getDisplayRangeMin(), a.getDisplayRangeMax());
		i.updateAndDraw();
		flush();
		return i;
	}

	static void all() throws Exception {
		System.setProperty("pfv.forceVirtual", "true");
		deep();
		for (String f : new String[] { "s8.tif", "s32.tif", "hyper.tif", "hyper8.tif", "c4_32.tif", "time.tif" }) views(f, open(f), new ij.io.Opener().openTiff(DIR.getPath() + File.separator, f));
		views("h.zarr", open("h.zarr"), TestFiles.zarr());
		views("f.zarr", open("f.zarr"), TestFiles.zarr32());
		views("lzw.tif", open("lzw.tif"), TestFiles.lzw());
	}

	private static void deep() throws Exception {
		ImagePlus d = open("deep.tif");
		check("deep.tif opens", "a virtual stack of " + TestFiles.DEEP, d.getStack().isVirtual() && d.getStackSize() == TestFiles.DEEP, d.getStack().getClass().getName() + " " + d.getStackSize());
		d.setDisplayRange(0, 12000);
		d.updateAndDraw();
		calm(); // (a step of the slider before the window's thread waits for one is lost, in ImageJ's own StackWindow)
		for (int n : new int[] { 300, 600, 1, 599, 2, 200, 201, 202, 199, 400, 17, 500, 501, 60, 61, 62, 63, 550 }) {
			slide(d, n);
			until(20000, () -> d.getCurrentSlice() == n);
			short[] right = TestFiles.deepPlane(TestFiles.DEEP_W, TestFiles.DEEP_H, n - 1);
			ImagePlus r = new ImagePlus("r", new ShortProcessor(TestFiles.DEEP_W, TestFiles.DEEP_H, right, null));
			r.setDisplayRange(0, 12000);
			r.show();
			place(d, r);
			boolean ok = until(5000, () -> eq(d.getProcessor().getPixels(), right)), seen = Arrays.equals(picture(d), picture(r));
			check("deep.tif, slider to " + n, "its plane, on the screen too", ok && seen, "pixels " + ok + ", screen " + seen);
			close(r);
		}
		Set<Integer> before = ids();
		run(d, "Duplicate...", "title=d duplicate range=300-330");
		calm();
		List<ImagePlus> l = since(before);
		boolean ok = l.size() == 1 && l.get(0).getStackSize() == 31;
		for (int k = 1; ok && k <= 31; k++) ok = eq(l.get(0).getStack().getPixels(k), TestFiles.deepPlane(TestFiles.DEEP_W, TestFiles.DEEP_H, 298 + k));
		check("deep.tif, a part duplicated", "planes 300 to 330", ok, l.toString());
		closeAll();
		step("deep.tif");
	}

	/** Every way to look at a virtual stack, beside ImageJ's of the same planes. */
	private static void views(String f, ImagePlus a, ImagePlus from) throws Exception {
		check(f + " opens", "a virtual stack", a.getStack().isVirtual(), a.getStack().getClass().getName());
		ImagePlus b = beside(a, from);
		place(a, b);
		same(f + " virtual", a, b, SHOWN | PIXELS);
		int c = a.getNChannels(), z = a.getNSlices(), t = a.getNFrames();
		Random r = new Random(5);
		for (int k = 0; k < 6; k++) {
			int cc = 1 + r.nextInt(c), zz = k == 0 ? z : 1 + r.nextInt(z), tt = k == 0 ? t : 1 + r.nextInt(t);
			both(f + " at " + cc + "," + zz + "," + tt, a, b, SHOWN, i -> i.setPosition(cc, zz, tt));
		}
		both(f + ", range", a, b, SHOWN, i -> { i.setDisplayRange(10, 180); i.updateAndDraw(); });
		both(f + ", LUT", a, b, SHOWN, i -> run(i, "Fire", ""));
		if (c == 1) both(f + ", threshold", a, b, SHOWN, i -> IJ.setThreshold(i, 40, 120, "Red"));
		both(f + ", threshold off", a, b, SHOWN, i -> IJ.resetThreshold(i));
		makes(f + ", duplicate", a, b, SHOWN | PIXELS, i -> run(i, "Duplicate...", "title=d duplicate"));
		makes(f + ", max projection", a, b, SHOWN | PIXELS, i -> run(i, "Z Project...", "projection=[Max Intensity]" + (t > 1 ? " all" : "")));
		close(a, b);
	}

	/** Moves a slider as the mouse does: by an event, not by a call from here, as the plugin looks at who asks for a plane. */
	private static void slide(ImagePlus i, String axis, int to) throws Exception {
		ScrollbarWithLabel s = bar(i, axis);
		Field f = ScrollbarWithLabel.class.getDeclaredField("bar");
		f.setAccessible(true);
		edt(() -> s.setValue(to));
		post(new AdjustmentEvent((Scrollbar) f.get(s), AdjustmentEvent.ADJUSTMENT_VALUE_CHANGED, AdjustmentEvent.TRACK, to));
	}

	private static void slide(ImagePlus i, int to) throws Exception { slide(i, "z", to); }

	// ---- files that change ----

	static void changed() throws Exception {
		System.setProperty("pfv.forceVirtual", "true");
		for (boolean rename : new boolean[] { true, false }) for (String how : new String[] { "one directory, larger size", "one directory, other size", "one directory, same size", "one directory, by an ImageJ TIFF", "one directory, by a deep one", "ImageJ TIFF, larger size", "ImageJ TIFF, 32 bits",
			"ImageJ TIFF, other size", "ImageJ TIFF, same size", "ImageJ TIFF, other type", "ImageJ TIFF, fewer slices", "deep, same size", "deep, other size", "deep, fewer slices", "deep, by an ImageJ TIFF", "ImageJ TIFF, by a deep one" }) replaced(how, rename);
		for (String how : new String[] { "one directory, larger size", "one directory, other size", "ImageJ TIFF, larger size", "deep, other size" }) for (String way : new String[] { "slider", "wheel", "key" }) moved(how, way);
		if (!isNew()) { skip("files that are gone or damaged", "not in this jar: up to 1.7.0 nothing said why a slider stopped"); return; }
		unreadable("gone");
		unreadable("damaged");
		for (String mode : new String[] { "Color", "Composite" }) madeComposite(mode);
		synced();
		for (String kind : new String[] { "a TIFF that is gone", "a damaged Zarr" }) commanded(kind);
	}

	private static final File victim() { return new File(DIR, "victim.tif"); }

	/** Writes a TIFF of the kind that how begins with, or, for its successor, the one that how describes. */
	private static void write(File f, String how, boolean successor) throws IOException {
		int w = !successor ? W : how.contains("other size") ? 330 : how.contains("larger") ? 440 : W, n = successor && how.contains("fewer") ? 20 : N, salt = successor ? NEW : 0;
		boolean deep = how.startsWith("deep"), one = how.startsWith("one");
		if (successor && how.contains("by an ImageJ")) deep = one = false;
		if (successor && how.contains("by a deep")) { deep = true; one = false; }
		if (deep) TestFiles.deep(f, w, H, n, salt);
		else if (one) TestFiles.oneDirectory(f, w, H, n, salt);
		else TestFiles.imageJ(f, w, H, n, salt, successor && how.contains("other type") ? 8 : successor && how.contains("32 bits") ? 32 : 16);
	}

	/** Opens the victim, then puts another file in its place; null if the system does not let it. */
	private static ImagePlus openThenReplace(String name, String how, boolean rename) throws Exception {
		File f = victim(), g = new File(DIR, "next.tif");
		remove(f);
		write(f, how, false);
		Thread.sleep(1100); // (so that the time of the last change differs, which some systems keep in seconds)
		ImagePlus i = open(f);
		place(i, null);
		i.setSlice(2);
		idle();
		said.clear();
		write(g, how, true);
		try {
			if (rename) rename(g, f);
			else { Files.write(f.toPath(), Files.readAllBytes(g.toPath())); Files.delete(g.toPath()); }
			return i;
		}
		catch (IOException e) {
			if (!IJ.isWindows()) throw e;
			if (rename) check(name, "Windows lets the open file be replaced within 10 s", false, e.toString());
			else skip(name, "Windows does not let the file be written over while it is open: " + e);
			close(i);
			return null;
		}
	}

	/** Gives an open file or folder another name. Windows refuses that while somebody reads it: refused for 10 s, the plugin keeps it locked. */
	private static void rename(File from, File to) throws Exception {
		for (int k = 0; ; k++) try { Files.move(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING); return; }
			catch (IOException e) { if (!IJ.isWindows() || k == 20) throw e; Thread.sleep(500); }
	}

	/** Deletes a file that no open image needs any more. */
	private static void remove(File f) throws Exception {
		if (!until(10000, () -> { System.gc(); return f.delete() || !f.exists(); })) throw new IOException(f.getName() + " cannot be deleted though its image is closed");
	}

	/** Which plane an image shows: "old 5", "new 5", "empty" (but for the line of text at its top), "blank" or "?". */
	private static String shown(ImagePlus i) { return shown(i.getProcessor()); }

	private static String shown(ImageProcessor ip) {
		Object p = ip.getPixels();
		int k = TestFiles.which(p, W, H, 0, N);
		if (k > 0) return "old " + k;
		k = TestFiles.which(p, W, H, NEW, N);
		if (k > 0) return "new " + k;
		if (p instanceof short[]) { boolean blank = true; for (short v : (short[]) p) blank &= v == 0; if (blank) return "blank"; }
		for (int i = ip.getPixelCount() / 4; i < ip.getPixelCount(); i++) if (ip.getf(i) != 0) return "?";
		return "empty";
	}

	/** Whether the window is dark below the text of an empty slice. */
	private static boolean isDark(ImagePlus i) throws Exception {
		int[] p = picture(i);
		for (int k = p.length / 4; k < p.length; k++) if ((p[k] & 0xf8f8f8) != 0) return false;
		return p.length > 1;
	}

	/** A macro or plugin asks for planes of a file that is another one now: none may be a mixture of both. */
	private static void replaced(String how, boolean rename) throws Exception {
		String name = (rename ? "replaced: " : "written over: ") + how;
		ImagePlus i = openThenReplace(name, how, rename);
		if (i == null) return;
		StringBuilder b = new StringBuilder();
		for (int s : new int[] { 40, 3, 60 }) {
			Throwable[] thrown = { null };
			Thread u = new Thread(() -> { try { i.setSlice(s); } catch (Throwable t) { thrown[0] = t; } });
			u.start();
			u.join(20000);
			Thread.sleep(200);
			idle();
			b.append(s).append(" shows ").append(shown(i)).append(thrown[0] == null ? "" : " (" + thrown[0].getMessage() + ")").append("; ");
		}
		// (1.7.0 showed mixtures for some of these: its own fault, mended since)
		check(name, "whole planes of the old or the new file, or an error", !b.toString().contains("?;") && !b.toString().contains("? ("), b.toString());
		close(i);
		step(name);
	}

	private static List<String> messages() {
		List<String> m = new ArrayList<String>();
		for (String s : said) if (s.contains("The window shows an empty plane") || s.contains("The window may still show") || s.contains("The window stays")) m.add(s);
		return m;
	}

	private static Set<Window> open() {
		Set<Window> l = new HashSet<Window>();
		for (Window x : Window.getWindows()) if (x.isVisible()) l.add(x);
		return l;
	}

	/** The windows that came since, without Fiji's Console: today's Fiji opens it by itself, as the error goes on to ImageJ, which prints it. */
	private static String opened(Set<Window> before) {
		StringBuilder b = new StringBuilder();
		for (Window x : open()) if (!before.contains(x) && x instanceof Frame && !((Frame) x).getTitle().equals("Console")) b.append(((Frame) x).getTitle()).append("; ");
		return b.toString();
	}

	private static String thrown() throws Exception {
		String[] s = { "" };
		edt(() -> s[0] = DeskPlugin.exceptions());
		return s[0];
	}

	/** As a user meets it: the slider, the wheel or a key moves in a file that is another one now. */
	private static void moved(String how, String way) throws Exception {
		String name = "replaced: " + how + ", then the " + way;
		ImagePlus i = openThenReplace(name, how, true);
		if (i == null) return;
		current(i);
		Set<Window> before = open();
		if (way.equals("slider")) slide(i, 45);
		else // (as far as the slider: the first planes are held, and those after them may have been read ahead)
			for (int k = 0; k < 43; k++) if (way.equals("key")) key(i, KeyEvent.VK_PERIOD, '>'); else wheel(i, 1);
		Thread.sleep(900);
		idle();
		String is = shown(i), windows = opened(before);
		List<String> m = messages();
		if (isNew()) {
			// (planes that were read before the change, or whole ones of the new file, have no message)
			boolean told = m.size() == 1 && m.get(0).contains("has changed since it was opened") && is.equals("empty") && isDark(i) || m.isEmpty() && !way.equals("key") && is.startsWith("new");
			check(name, "no mixture, no window of an error, and one message that the file has changed, with an empty slice", told && windows.isEmpty(), "shows " + is + ", messages " + m + ", windows " + windows + ", " + cut(thrown()));
		}
		else skip(name, "not in this jar; shows " + is + ", messages " + said + ", windows " + windows);
		close(i);
		closeTools();
		step(name);
	}

	// ---- a Zarr that is damaged or gone ----

	/** A hyperstack Zarr of 2 channels, 6 slices and 5 time points, opened. */
	private static ImagePlus zarr(File d) throws Exception {
		Saves.delete(d);
		ImageStack s = new ImageStack(W, H);
		for (int k = 0; k < N; k++) s.addSlice("", TestFiles.deepPlane(W, H, k));
		ImagePlus i = new ImagePlus("z", s);
		i.setDimensions(2, 6, 5);
		i.setOpenAsHyperStack(true);
		PWZ.write(i, d);
		ImagePlus o = open(d);
		place(o, null);
		current(o);
		idle();
		return o;
	}

	/** Damages the chunks of the third time point; how many. */
	private static int damage(File d) throws IOException {
		int n = 0;
		try (Stream<java.nio.file.Path> w = Files.walk(d.toPath())) {
			for (Object x : w.toArray()) {
				java.nio.file.Path p = (java.nio.file.Path) x;
				if (!Files.isRegularFile(p) || p.getFileName().toString().startsWith(".") || !p.toString().matches(".*[/\\\\.]2")) continue;
				Files.write(p, new byte[] { 1, 2, 3 });
				n++;
			}
		}
		return n;
	}

	private static void unreadable(String kind) throws Exception {
		String name = "a Zarr " + kind;
		File d = new File(DIR, "victim.zarr"), away = new File(DIR, "away.zarr"), to = new File(DIR, "victim_saved.tif");
		Saves.delete(away);
		ImagePlus i = zarr(d);
		if (kind.equals("damaged")) note(name, damage(d) + " chunks damaged");
		else try { rename(d, away); }
		catch (IOException e) {
			if (!IJ.isWindows()) throw e;
			check(name, "Windows lets the open folder be renamed within 10 s", false, e.toString());
			close(i);
			return;
		}
		said.clear();
		Set<Window> before = open();
		slide(i, "t", 3);
		Thread.sleep(900);
		idle();
		check(name + ", its time slider moved there", "one message, no window of an error", messages().size() == 1 && opened(before).isEmpty(), messages() + ", windows " + opened(before));
		check(name + ", the slice there", "empty, on the screen too", shown(i).equals("empty") && isDark(i), shown(i) + ", dark " + isDark(i));
		if (kind.equals("damaged")) {
			slide(i, "t", 2);
			Thread.sleep(900);
			idle();
			int good = i.getStackIndex(1, i.getSlice(), 2);
			check(name + ", its time slider moved back", "the plane there", i.getFrame() == 2 && shown(i).equals("old " + good), "time point " + i.getFrame() + ", " + shown(i) + " for " + good);
		}

		// What computes or saves gets an error, and makes nothing
		ResultsTable.getResultsTable().reset();
		int bad = i.getStackIndex(1, 2, 3);
		current(i);
		String e = macro("selectImage(" + i.getID() + "); setSlice(" + bad + "); run(\"Measure\");");
		check(name + ", measured by a macro", "an error, no result", e != null && e.startsWith("ended") && ResultsTable.getResultsTable().size() == 0, e + ", " + ResultsTable.getResultsTable().size() + " results");
		e = "none";
		try { PWT.write(i, to.getPath()); } catch (RuntimeException x) { e = "error: " + x.getMessage(); }
		check(name + ", saved", "an error, no file", e.startsWith("error") && !to.exists(), e);
		e = "none";
		try { new Duplicator().run(i); } catch (RuntimeException x) { e = "error: " + x.getMessage(); }
		check(name + ", duplicated", "an error", e.startsWith("error"), e);
		e = "none";
		try { ZProjector.run(i, "max all"); } catch (RuntimeException x) { e = "error: " + x.getMessage(); }
		check(name + ", projected", "an error", e.startsWith("error"), e);
		close(i);
		closeTools();
		if (IJ.getLog() != null) IJ.log("\\Clear");
		Saves.delete(d);
		Saves.delete(away);
		step(name);
	}

	/** ImageJ's own composite over the plugin's stack, moved to the damaged time point. */
	private static void madeComposite(String mode) throws Exception {
		String name = "a damaged Zarr, made " + mode;
		File d = new File(DIR, "victim.zarr");
		ImagePlus o = zarr(d);
		run(o, "Make Composite", "display=" + mode);
		idle();
		ImagePlus i = WindowManager.getCurrentImage();
		damage(d);
		said.clear();
		slide(i, "t", 3);
		Thread.sleep(900);
		idle();
		check(name, "one message", messages().size() == 1, String.valueOf(messages()));
		boolean both = mode.equals("Composite");
		String is = both ? shown(((CompositeImage) i).getProcessor(1)) + " and " + shown(((CompositeImage) i).getProcessor(2)) : shown(i);
		check(name + ", the slice there", "empty, on the screen too", is.equals(both ? "empty and empty" : "empty") && isDark(i), is + ", dark " + isDark(i));
		slide(i, "t", 2);
		Thread.sleep(900);
		idle();
		int good = i.getStackIndex(1, i.getSlice(), 2);
		is = both ? shown(((CompositeImage) i).getProcessor(1)) + " and " + shown(((CompositeImage) i).getProcessor(2)) : shown(i);
		check(name + ", the slider moved back", "the planes there", i.getFrame() == 2 && is.equals("old " + good + (both ? " and old " + (good + 1) : "")), "time point " + i.getFrame() + ", " + is + " for " + good);
		close(i);
		closeTools();
		Saves.delete(d);
		step(name);
	}

	/** Sync Windows: the slider of one stack moves another, whose file is gone. */
	private static void synced() throws Exception {
		File f = new File(DIR, "sync_a.tif"), g = new File(DIR, "sync_b.tif");
		TestFiles.imageJ(f, W, H, N, 0, 16);
		TestFiles.imageJ(g, W, H, N, 0, 16);
		ImagePlus a = open(f), b = open(g);
		place(a, b);
		SyncWindows[] s = { null };
		edt(() -> s[0] = new SyncWindows());
		idle();
		Field v = SyncWindows.class.getDeclaredField("vwins");
		v.setAccessible(true);
		v.set(s[0], new Vector<Object>(Arrays.asList(a.getID(), b.getID())));
		current(a);
		slide(a, 5);
		Thread.sleep(900);
		idle();
		check("synced windows", "both at slice 5", a.getCurrentSlice() == 5 && b.getCurrentSlice() == 5, a.getCurrentSlice() + " and " + b.getCurrentSlice());
		said.clear();
		if (g.delete()) {
			slide(a, 45);
			Thread.sleep(900);
			idle();
			check("synced windows, one file gone", "the first at 45 with its plane", a.getCurrentSlice() == 45 && shown(a).equals("old 45"), "at " + a.getCurrentSlice() + ", " + shown(a));
			check("synced windows, one file gone: the other", "at 45 too, empty, with one message", b.getCurrentSlice() == 45 && shown(b).equals("empty") && isDark(b) && messages().size() == 1, "at " + b.getCurrentSlice() + ", " + shown(b) + ", messages " + messages());
		}
		else skip("synced windows, one file gone", "the system does not let the file be deleted while it is open");
		edt(() -> s[0].close());
		close(a, b);
		closeTools();
		f.delete();
		g.delete();
		step("synced windows");
	}

	/** A macro whose command goes to a slice that cannot be read: ImageJ shows the error and would have the macro go on, and measure what is there. */
	private static void commanded(String kind) throws Exception {
		String name = "a macro's Next Slice, " + kind;
		boolean tiff = kind.contains("TIFF");
		File f = new File(DIR, tiff ? "victim_macro.tif" : "victim_macro.zarr"), away = new File(DIR, "away.tif");
		ImagePlus i;
		int n; // (the slice that is lost)
		if (tiff) {
			TestFiles.imageJ(f, W, H, N, 0, 16);
			i = open(f);
			// (or the slice would be read together with the one before it)
			((ij.ParallelVirtualStack) i.getStack()).setReadAhead(false);
			((ij.ParallelVirtualStack) i.getStack()).setMaxBlockPlanes(1);
			place(i, null);
			n = 45;
		}
		else {
			i = zarr(f);
			n = i.getStackIndex(1, 2, 3);
		}
		i.setSlice(n - 1);
		idle();
		// (Next Slice: in a hyperstack that would go to another channel)
		if (!tiff) damage(f);
		else try { Files.move(f.toPath(), away.toPath(), StandardCopyOption.REPLACE_EXISTING); }
		catch (IOException e) {
			if (!IJ.isWindows()) throw e;
			skip(name, "Windows does not let the file be moved while it is open: " + e);
			close(i);
			return;
		}
		said.clear();
		String select = "selectImage(" + i.getID() + "); ", step = tiff ? "run(\"Next Slice [>]\"); " : "Stack.setPosition(1, 2, 3); ", measure = "getStatistics(area, mean); return \"mean \" + mean;";
		for (String m : new String[] { select + step + measure, select + "setSlice(" + n + "); " + measure }) {
			String e = macro(m);
			Thread.sleep(900);
			idle();
			closeTools();
			check(name + (m.contains("Slice(") ? ", and one that goes to it again" : ""), "it ends, the slice is empty, no message of the plugin's", (e == null || !e.startsWith("mean")) && i.getCurrentSlice() == n && shown(i).equals("empty") && messages().isEmpty(), e + ", at " + i.getCurrentSlice() + ", " + shown(i) + ", messages " + messages());
		}
		if (tiff) {
			Files.move(away.toPath(), f.toPath());
			String e = macro(select + "setSlice(" + n + "); " + measure);
			double mean = new ShortProcessor(W, H, TestFiles.deepPlane(W, H, n - 1), null).getStats().mean;
			check(name + ", the file is back", "its plane is measured", ("mean " + mean).equals(e) || e != null && e.startsWith("mean ") && Math.abs(Double.parseDouble(e.substring(5)) - mean) < 1e-3, e + " for " + mean + ", " + shown(i));
		}
		close(i);
		closeTools();
		if (IJ.getLog() != null) IJ.log("\\Clear");
		if (tiff) remove(f);
		else Saves.delete(f);
		step(name);
	}
}
