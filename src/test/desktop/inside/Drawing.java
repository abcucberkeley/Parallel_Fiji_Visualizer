package edu.abc.berkeley;

import java.awt.*;
import java.awt.event.AdjustmentEvent;
import java.awt.event.AdjustmentListener;
import java.awt.event.ItemEvent;
import java.awt.event.ItemListener;
import java.awt.event.KeyEvent;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.List;
import java.util.Vector;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import ij.IJ;
import ij.ImagePlus;
import ij.gui.GenericDialog;
import ij.gui.OvalRoi;
import ij.plugin.frame.ContrastAdjuster;
import ij.process.ImageProcessor;

/** What is on the screen: slices and channels, ranges, LUTs, thresholds, zoom, overlays, drawing in the image, play. */
final class Drawing extends Beside {
	/** Channels and bits of the files c<channels>_<bits>.tif. */
	static final int[][] COMPOSITES = { { 2, 8 }, { 3, 16 }, { 7, 8 }, { 4, 32 }, { 7, 16 } };

	/** Puts texts in the number fields of the next dialog. */
	static Consumer<Window> fields(String... v) {
		return w -> {
			Vector<?> f = ((GenericDialog) w).getNumericFields();
			for (int k = 0; k < v.length; k++) ((TextField) f.get(k)).setText(v[k]);
		};
	}

	/** Presses a button of the window B&C. Its Auto counts how often it was pressed in a row: once for each image. */
	private static void contrast(String button, boolean again) throws Exception {
		Window w = window("B&C");
		if (button.equals("Auto") && !again) of("autoThreshold").setInt(Modifier.isStatic(of("autoThreshold").getModifiers()) ? null : w, 0);
		adjust(w, button.equals("Set"), () -> press(button(w, button)));
		Thread.sleep(150);
	}

	/**
	 * Has the window B&C do something. Its thread is woken for that by a notify, which does nothing while the thread is still at
	 * work on what came before: the press is then lost, or done with the next. So this waits until the thread waits, and until it
	 * has done what it was asked, or its dialog has come; if that does not happen though it waits, it is asked once more.
	 */
	private static void adjust(Window w, boolean dialog, Runnable ask) throws Exception {
		for (int k = 0; k < 2; k++) {
			until(5000, () -> waits(w));
			int before = answered;
			ask.run();
			flush();
			BooleanSupplier done = () -> dialog ? answered > before : waits(w) && !asked(w);
			if (until(3000, done) || !waits(w) && until(15000, done)) {
				until(5000, () -> !dialogOpen() && waits(w));
				flush();
				return;
			}
			note("the window B&C", "it did not do what it was asked" + (k == 0 ? ", so it was asked once more" : ""));
		}
		if (dialog) throw new NoDialog();
		throw new Exception("the window B&C did not do what it was asked, twice");
	}

	private static Field of(String name) throws Exception {
		Field f = ContrastAdjuster.class.getDeclaredField(name);
		f.setAccessible(true);
		return f;
	}

	/** Whether the thread of the window B&C waits for something to do. */
	private static boolean waits(Window w) {
		try {
			Thread t = (Thread) of("thread").get(w);
			boolean in = false;
			for (StackTraceElement e : t.getStackTrace()) {
				if (e.getMethodName().equals("doUpdate")) return false;
				if (e.getClassName().equals("java.lang.Object") && e.getMethodName().startsWith("wait")) in = true;
			}
			return in && t.getState() == Thread.State.WAITING;
		}
		catch (Exception e) { throw new IllegalStateException(e); }
	}

	/** Whether it has been asked for something that it has not begun with. */
	private static boolean asked(Window w) {
		try {
			for (String f : new String[] { "doReset", "doAutoAdjust", "doSet", "doApplyLut" }) if (of(f).getBoolean(w)) return true;
			for (String f : new String[] { "minSliderValue", "maxSliderValue", "brightnessValue", "contrastValue" }) if (of(f).getInt(w) >= 0) return true;
			return false;
		}
		catch (Exception e) { throw new IllegalStateException(e); }
	}

	private static void contrast(String button) throws Exception { contrast(button, false); }

	private static void contrast(String min, String max) throws Exception {
		answers.add(fields(min, max));
		try { contrast("Set"); }
		finally { answers.clear(); }
	}

	private static void play(ImagePlus i, int ms) throws Exception {
		IJ.doCommand("Start Animation [\\]");
		Thread.sleep(ms);
		IJ.doCommand("Stop Animation");
		Thread.sleep(500);
	}

	static void stacks() throws Exception {
		if (isNew()) {
			String type = new PRT(new java.io.File(DIR, "s16.tif").getPath(), false).getImp().getStack().getProcessor(1).getClass().getName();
			check("the plugin's own drawing in use", "FastDrawing$Shorts", type.endsWith("FastDrawing$Shorts"), type);
		}
		else skip("the plugin's own drawing in use", "not in this jar");
		for (int bits = 8; bits <= 32; bits *= 2) {
			String f = bits + " bits, ";
			ImagePlus[] p = pair("s" + bits + ".tif");
			ImagePlus a = p[0], b = p[1];
			int max = bits == 8 ? 255 : 3000;
			for (int k = 2; k <= 5; k++) { int n = k; both(f + "slice " + k, a, b, SHOWN, i -> i.setSlice(n)); }
			both(f + "key <", a, b, SHOWN, i -> key(i, KeyEvent.VK_COMMA, '<'));
			both(f + "key > twice", a, b, SHOWN, i -> { i.setSlice(1); key(i, KeyEvent.VK_PERIOD, '>'); key(i, KeyEvent.VK_PERIOD, '>'); });
			both(f + "wheel", a, b, SHOWN, i -> { wheel(i, 1); wheel(i, 1); });
			both(f + "played, then slice 2", a, b, SHOWN, i -> { play(i, 1000); i.setSlice(2); });
			ranges(f, a, b, max);
			for (String l : new String[] { "Fire", "Invert LUT", "Grays", "3-3-2 RGB", "Grays" }) both(f + "LUT " + l, a, b, SHOWN, i -> run(i, l, ""));
			thresholds(f, p, max);
			zoom(f, a, b);
			changes(f, a, b, bits, max);
			closeTools();
			close(a, b);
		}
	}

	private static void ranges(String f, ImagePlus a, ImagePlus b, int max) throws Exception {
		Window w = tool("Brightness/Contrast...", "B&C");
		both(f + "B&C Auto", a, b, SHOWN, i -> contrast("Auto"));
		both(f + "B&C Auto twice", a, b, SHOWN, i -> { contrast("Auto"); contrast("Auto", true); });
		both(f + "B&C Set", a, b, SHOWN, i -> contrast("30", "" + max / 2));
		both(f + "B&C Reset", a, b, SHOWN, i -> contrast("Reset"));
		both(f + "B&C slider", a, b, SHOWN, i -> {
			Scrollbar m = (Scrollbar) of("maxSlider").get(w);
			for (int v : new int[] { 200, 120, 60 }) {
				adjust(w, false, () -> EventQueue.invokeLater(() -> { m.setValue(v); ((AdjustmentListener) w).adjustmentValueChanged(new AdjustmentEvent(m, AdjustmentEvent.ADJUSTMENT_VALUE_CHANGED, AdjustmentEvent.TRACK, v)); }));
			}
		});
		both(f + "with B&C open, next slice", a, b, SHOWN, i -> i.setSlice(4));
	}

	private static void thresholds(String f, ImagePlus[] p, int max) throws Exception {
		ImagePlus a = p[0], b = p[1];
		for (String m : new String[] { "Red", "Black & White", "Over/Under" }) both(f + "threshold " + m, a, b, SHOWN, i -> IJ.setThreshold(i, 30, max / 4, m));
		both(f + "thresholded, other slice", a, b, SHOWN, i -> i.setSlice(1));
		both(f + "auto threshold", a, b, SHOWN, i -> IJ.setAutoThreshold(i, "Otsu dark"));
		both(f + "threshold reset", a, b, SHOWN, i -> IJ.resetThreshold(i));
		// The Threshold window takes the threshold away from an image that it leaves for another: it is opened for each anew
		String[] seen = new String[2];
		for (int n = 0; n < 2; n++) {
			ImagePlus i = p[n];
			current(i);
			Window w = tool("Threshold...", "Threshold");
			Thread.sleep(900);
			StringBuilder x = new StringBuilder();
			for (int slice : new int[] { 1, 3 }) {
				i.setSlice(slice);
				Thread.sleep(500);
				idle();
				x.append(settings(i).replaceAll(".* threshold ", "threshold ")).append(", screen ").append(Integer.toHexString(crc(picture(i)))).append("; ");
			}
			seen[n] = x.toString();
			closeTool(w);
			idle();
			IJ.resetThreshold(i);
		}
		check(f + "Threshold window", "as ImageJ's own image: " + seen[1], seen[0].equals(seen[1]), seen[0]);
		both(f + "Threshold window closed", a, b, SHOWN, i -> IJ.resetThreshold(i));
	}

	private static void zoom(String f, ImagePlus a, ImagePlus b) throws Exception {
		// (how much larger a window gets goes by its place on the screen: the same for both, and one where it does not fit twice as large)
		edt(() -> a.getWindow().setLocation(b.getWindow().getLocation()));
		idle();
		// (to 100 %: at 75 % ImageJ rounds the part shown up or down, by when its window tells it of its size)
		both(f + "zoomed in", a, b, SHOWN, i -> { for (int k = 0; k < 6 && i.getCanvas().getMagnification() < 1; k++) run(i, "In [+]", ""); });
		both(f + "zoomed in, other slice", a, b, SHOWN, i -> i.setSlice(3));
		place(a, b);
		both(f + "zoomed to a part", a, b, SHOWN, i -> edt(() -> { i.getCanvas().setSourceRect(new Rectangle(500, 400, i.getCanvas().getWidth() / 4, i.getCanvas().getHeight() / 4)); i.repaintWindow(); }));
		both(f + "zoomed to a part, other slice", a, b, SHOWN, i -> i.setSlice(5));
		place(a, b);
		edt(() -> a.getWindow().setLocation(b.getWindow().getLocation()));
		idle();
		both(f + "zoomed out", a, b, SHOWN, i -> { run(i, "Out [-]", ""); run(i, "Out [-]", ""); });
		place(a, b);
	}

	private static void changes(String f, ImagePlus a, ImagePlus b, int bits, int max) throws Exception {
		both(f + "selection", a, b, SHOWN, i -> i.setRoi(new OvalRoi(300, 400, 700, 500)));
		both(f + "overlay", a, b, SHOWN, i -> { run(i, "Add Selection...", ""); i.setRoi(200, 200, 900, 300); run(i, "Add Selection...", ""); });
		both(f + "overlay, next slice", a, b, SHOWN, i -> i.setSlice(2));
		both(f + "Invert in the selection", a, b, ALL, i -> run(i, "Invert", "slice"));
		both(f + "Invert undone", a, b, ALL, i -> run(i, "Undo", ""));
		both(f + "Invert the stack", a, b, ALL, i -> { i.deleteRoi(); run(i, "Invert", "stack"); });
		if (bits < 32) both(f + "B&C Apply", a, b, ALL, i -> { i.setRoi(100, 100, 900, 700); i.setDisplayRange(40, max / 2); run(i, "Apply LUT", "slice"); i.deleteRoi(); });
		both(f + "drawn by a macro", a, b, ALL, i -> IJ.runMacro("selectImage(" + i.getID() + "); setColor(200); fillRect(100, 100, 600, 300); setLineWidth(9); drawLine(0, 0, 1100, 900); updateDisplay();"));
		both(f + "a processor kept by a plugin", a, b, ALL, i -> {
			ImageProcessor ip = i.getProcessor();
			ip.setRoi(50, 50, 400, 400);
			ip.setValue(90);
			ip.fill();
			ip.resetRoi();
			ip.smooth();
			i.updateAndDraw();
		});
	}

	static void composites() throws Exception {
		for (int[] c : COMPOSITES) composite("c" + c[0] + "_" + c[1], c[0]);
		composite("edge", 2);
		composite("small", 2);
	}

	private static void composite(String f, int channels) throws Exception {
		ImagePlus[] p = pair(f + ".tif");
		ImagePlus a = p[0], b = p[1];
		String[] names = { "composite", "color", "grayscale", "composite again" };
		int[] modes = { IJ.COMPOSITE, IJ.COLOR, IJ.GRAYSCALE, IJ.COMPOSITE };
		for (int m = 0; m < 4; m++) {
			String n = f + ", " + names[m];
			int mode = modes[m];
			both(n, a, b, SHOWN, i -> i.setDisplayMode(mode));
			for (int z = 2; z <= 3; z++) { int to = z; both(n + ", slice " + z, a, b, SHOWN, i -> i.setPosition(1 + to % channels, to, 1)); }
			for (int k = 1; k <= Math.min(3, channels); k++) { int to = k; both(n + ", channel " + k, a, b, SHOWN, i -> i.setPosition(to, 2, 1)); }
			both(n + ", range", a, b, SHOWN, i -> { i.setDisplayRange(20, 700); i.updateAndDraw(); });
		}
		for (String mode : new String[] { "Max", "Min", "Invert" })
			both(f + ", composite by " + mode, a, b, SHOWN, i -> { i.setProp("CompositeProjection", mode); i.updateAndDraw(); i.setPosition(1, 3, 1); });
		both(f + ", composite by sum", a, b, SHOWN, i -> { i.setProp("CompositeProjection", null); i.updateAndDraw(); });

		Window w = tool("Channels Tool...", "Channels");
		both(f + ", Channels: 2 off", a, b, SHOWN, i -> tick(w, "Channel 2", false));
		both(f + ", 2 off, slice 1", a, b, SHOWN, i -> i.setPosition(1, 1, 1));
		both(f + ", Channels: 2 on", a, b, SHOWN, i -> tick(w, "Channel 2", true));
		for (String mode : new String[] { "Color", "Grayscale", "Composite" }) both(f + ", Channels: " + mode, a, b, SHOWN, i -> {
			Choice ch = find(w, Choice.class, q -> true);
			edt(() -> { ch.select(mode); ((ItemListener) w).itemStateChanged(new ItemEvent(ch, ItemEvent.ITEM_STATE_CHANGED, mode, ItemEvent.SELECTED)); });
			Thread.sleep(200);
		});
		tool("Brightness/Contrast...", "B&C");
		both(f + ", B&C Auto", a, b, SHOWN, i -> contrast("Auto"));
		both(f + ", B&C Set", a, b, SHOWN, i -> contrast("30", "150"));
		both(f + ", LUT Fire", a, b, SHOWN, i -> { i.setPosition(2, 2, 1); run(i, "Fire", ""); });
		both(f + ", threshold in grayscale", a, b, SHOWN, i -> { i.setDisplayMode(IJ.GRAYSCALE); IJ.setThreshold(i, 20, 90, "Red"); });
		both(f + ", back to composite", a, b, SHOWN, i -> { IJ.resetThreshold(i); i.setDisplayMode(IJ.COMPOSITE); });
		both(f + ", played, then slice 2", a, b, SHOWN, i -> { play(i, 900); i.setPosition(1, 2, 1); });
		both(f + ", Invert", a, b, ALL, i -> run(i, "Invert", "stack"));
		// (kept, as ImageJ, when it is to close the original, now and then copies a first slice with one channel of all, of its own images too)
		makes(f + ", Stack to RGB", a, b, ALL, i -> { i.setPosition(1, 2, 1); run(i, "Stack to RGB", "slices keep"); });
		closeTools();
		close(a, b);
	}

	private static void tick(Window w, String box, boolean on) throws Exception {
		Checkbox c = find(w, Checkbox.class, q -> q.getLabel().equals(box));
		edt(() -> { c.setState(on); ((ItemListener) w).itemStateChanged(new ItemEvent(c, ItemEvent.ITEM_STATE_CHANGED, box, on ? ItemEvent.SELECTED : ItemEvent.DESELECTED)); });
		Thread.sleep(200);
	}
}
