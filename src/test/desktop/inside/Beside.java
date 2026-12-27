package edu.abc.berkeley;

import java.awt.*;
import java.awt.datatransfer.DataFlavor;
import java.awt.datatransfer.Transferable;
import java.awt.dnd.DnDConstants;
import java.awt.dnd.DropTarget;
import java.awt.dnd.DropTargetDropEvent;
import java.awt.event.ActionEvent;
import java.awt.event.KeyEvent;
import java.awt.event.MouseEvent;
import java.awt.event.MouseWheelEvent;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.FileOutputStream;
import java.io.PrintStream;
import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.util.*;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.zip.CRC32;

import javax.imageio.ImageIO;
import javax.swing.*;

import ij.*;
import ij.gui.*;
import ij.io.Opener;
import ij.macro.Interpreter;
import ij.plugin.frame.PlugInDialog;
import ij.plugin.frame.PlugInFrame;
import ij.process.ImageProcessor;
import ij.process.LUT;

/**
 * The plugin's image beside ImageJ's own of the same file, in a real Fiji: both get the same action, then the pictures on the
 * screen, every pixel, the labels and the settings are compared. So what is ImageJ's own way is not taken for the plugin's fault.
 * Nothing here uses the real mouse; ByHand, outside Fiji, does. Each group is a class of its own and runs in a Fiji of its own.
 */
abstract class Beside {
	/** Runs a group and writes its results, one line each (see BesideGroup, which reads them). */
	static void run(String group, File results, File files) {
		try {
			out = new PrintStream(new FileOutputStream(results), true, "UTF-8");
			Beside.results = results;
			DIR = files;
			robot = new Robot();
			SCREEN = Toolkit.getDefaultToolkit().getScreenSize();
			dialogs();
			if (group.startsWith("start")) Starts.start(group.substring(5));
			else if (group.equals("toobig")) {
				plugin(true);
				Boxed.tooBig();
			}
			else {
				TestFiles.make();
				plugin(!group.equals("folder"));
				if (group.equals("draw")) Drawing.stacks();
				else if (group.equals("composites")) Drawing.composites();
				else if (group.equals("dup")) Copies.all();
				else if (group.equals("virtual")) Virtual.all();
				else if (group.equals("changed")) Virtual.changed();
				else if (group.equals("folder")) Folders.all();
				else if (group.equals("boxed")) Boxed.boxed();
				else if (group.equals("save")) Saves.all();
				else if (group.equals("commands")) Saves.imageJs();
				else if (group.equals("other")) Others.all();
				else if (group.equals("lost")) Lost.all();
				else check("group", "a group of this name", false, group);
			}
		}
		catch (Throwable e) {
			e.printStackTrace();
			check("the group's end", "it runs to its end", false, e + " " + brief(e.getStackTrace()));
		}
		line("END");
	}

	static PrintStream out;
	static File results, DIR;
	static Robot robot;
	static Dimension SCREEN;
	/** The plugin's window. */
	static Window pfv;
	private static double since = now();

	// ---- results ----

	static synchronized void line(String... parts) {
		StringBuilder b = new StringBuilder();
		for (String p : parts) b.append(p.replaceAll("\\s*[\\r\\n]+\\s*", " / ").replace('\t', ' ')).append('\t');
		out.println(b.append('.'));
	}

	static void check(String name, String expected, boolean ok, String found) {
		String photo = ok ? "" : photo(name);
		double t = now();
		line(ok ? "ok" : "FAIL", name, expected, found.length() > 1500 ? found.substring(0, 1500) + "..." : found, String.format(Locale.ROOT, "%.1f", (t - since) / 1000), photo);
		since = t;
	}

	static void note(String name, String found) { line("note", name, "", found, "0", ""); }

	/** What this jar or system does not offer to try. */
	static void skip(String name, String why) { line("skip", name, "", why, "0", ""); }

	private static int photos;
	private static String photo(String name) {
		if (photos++ >= 15) return "";
		String f = results.getName().replace(".steps.txt", "_") + photos + "_" + name.replaceAll("[^A-Za-z0-9]+", "_") + ".png";
		try { ImageIO.write(robot.createScreenCapture(new Rectangle(SCREEN)), "png", new File(results.getParentFile(), f)); }
		catch (Exception e) { return e.toString(); }
		return f;
	}

	private static int logged;
	/** Ends a step: new lines of the Log and dialogs that nobody asked for are written down. */
	static void step(String name) {
		String log = IJ.getLog();
		if (log == null) logged = 0;
		else {
			if (log.length() < logged) logged = 0;
			if (!log.substring(logged).trim().isEmpty()) note(name + ": the Log", log.substring(logged).trim());
			logged = log.length();
		}
		if (!said.isEmpty()) note(name + ": dialogs", said.toString());
		said.clear();
	}

	// ---- waiting ----

	static double now() { return System.nanoTime() / 1e6; }

	static boolean until(long ms, BooleanSupplier ok) throws InterruptedException {
		for (double end = now() + ms; now() < end; Thread.sleep(10)) if (ok.getAsBoolean()) return true;
		return ok.getAsBoolean();
	}

	static void edt(Runnable r) throws Exception { EventQueue.invokeAndWait(r); }

	static void flush() throws Exception {
		for (int i = 0; i < 3; i++) { edt(() -> { }); Toolkit.getDefaultToolkit().sync(); }
	}

	static boolean alive(String thread) { return DeskPlugin.alive(thread); }

	/** Whether a command of ImageJ's or a task of the plugin's runs. */
	static boolean busy() {
		for (Thread t : Thread.getAllStackTraces().keySet()) {
			String n = t.getName();
			if (t == Thread.currentThread() || n.contains("AWT-EventQueue")) continue;
			if (n.startsWith("Run$_") && !n.endsWith("DeskPlugin") || n.endsWith("...") || n.equals("Macro$") || n.startsWith("PFV open") || n.startsWith("PFV save") || n.startsWith("PFV import")) return true;
		}
		return false;
	}

	/** Until no command runs, a dialog that has come is answered, and the event thread has done what it had to. */
	static void idle() throws Exception {
		if (!until(60000, () -> !busy())) check("commands end", "within 60 s", false, DeskPlugin.threads().replaceAll("(?s)^(.{1000}).*", "$1"));
		until(5000, () -> !answering);
		flush();
	}

	/** idle, and time for what ImageJ does later on threads of its own, such as looking at the range of a new image: its commands race with that. */
	static void calm() throws Exception { idle(); Thread.sleep(250); flush(); }

	static String brief(StackTraceElement[] s) {
		StringBuilder b = new StringBuilder();
		int k = 0;
		for (StackTraceElement e : s) if (k < 6 && !e.getClassName().startsWith("java")) { b.append(k == 0 ? "" : " < ").append(e); k++; }
		return b.toString();
	}

	// ---- the plugin ----

	/** Whether this plugin draws and copies with several threads (from 1.8.0 on). */
	static boolean isNew() { return has("FastDrawing"); }

	private static final Set<String> MISSING = new HashSet<String>();

	/** Whether the plugin has a class: what came with later releases is not tried with an earlier one, and must not be missing in this one. */
	static boolean has(String type) {
		try { Class.forName("edu.abc.berkeley." + type); return true; }
		catch (ClassNotFoundException e) {
			if (results != null && results.getName().endsWith("_new.steps.txt") && MISSING.add(type)) check("the class " + type, "it is in this jar", false, "it is not there");
			return false;
		}
	}

	static Object field(String type, String name) {
		try {
			Field f = Class.forName("edu.abc.berkeley." + type).getDeclaredField(name);
			f.setAccessible(true);
			return f.get(null);
		}
		catch (Exception e) { return null; }
	}

	static void plugin(boolean warm) throws Exception {
		IJ.doCommand("Parallel Fiji Visualizer");
		check("the plugin's window", "it opens within 20 s", until(20000, () -> window("Parallel Fiji Visualizer") != null), "");
		pfv = window("Parallel Fiji Visualizer");
		edt(() -> pfv.setLocation(20, SCREEN.height - 200));
		if (warm) ready();
	}

	/** Waits for the end of the thread with which the plugin gets ready. */
	static void ready() throws Exception {
		if (!isNew()) { skip("the plugin gets ready", "not in this jar"); return; }
		until(8000, () -> alive("PFV start-up") || Boolean.TRUE.equals(field("SparePlanes", "checked")));
		until(30000, () -> !alive("PFV start-up"));
		String is = "compiled " + field("FastDrawing", "compiled") + ", copies checked " + field("SparePlanes", "checked");
		check("the plugin gets ready", "its fast drawing compiled, its copies checked", is.equals("compiled true, copies checked true"), is);
	}

	private static final class Drop extends DropTargetDropEvent {
		private static final long serialVersionUID = 1;
		private final transient List<File> files;

		Drop(DropTarget t, List<File> files) {
			super(t.getDropTargetContext(), new Point(10, 10), DnDConstants.ACTION_COPY, DnDConstants.ACTION_COPY);
			this.files = files;
		}
		@Override public void acceptDrop(int action) { }
		@Override public void rejectDrop() { }
		@Override public void dropComplete(boolean ok) { }
		@Override public Transferable getTransferable() {
			return new Transferable() {
				@Override public DataFlavor[] getTransferDataFlavors() { return new DataFlavor[] { DataFlavor.javaFileListFlavor }; }
				@Override public boolean isDataFlavorSupported(DataFlavor f) { return DataFlavor.javaFileListFlavor.equals(f); }
				@Override public Object getTransferData(DataFlavor f) { return files; }
			};
		}
	}

	/** Gives files to the plugin's window as a drop does; the images that open. */
	static List<ImagePlus> drop(int images, File... f) throws Exception {
		Set<Integer> before = ids();
		said.clear();
		DropTarget t = ((JFrame) pfv).getDropTarget();
		EventQueue.invokeLater(() -> t.drop(new Drop(t, Arrays.asList(f))));
		until(60000, () -> ids().size() >= before.size() + images || !said.isEmpty() && !busy());
		idle();
		return since(before);
	}

	static ImagePlus open(File f) throws Exception {
		List<ImagePlus> l = drop(1, f);
		if (l.isEmpty()) throw new Exception(f.getName() + " did not open: " + said);
		return l.get(0);
	}

	static ImagePlus open(String name) throws Exception { return open(new File(DIR, name)); }

	/** ImageJ's image of a file, by its own reader. */
	static ImagePlus byImageJ(String name) throws Exception {
		ImagePlus i = new Opener().openTiff(DIR.getPath() + File.separator, name);
		i.show();
		flush();
		return i;
	}

	// ---- windows and dialogs ----

	static Window window(String title) {
		for (Window w : Window.getWindows()) if (w.isVisible() && DeskPlugin.title(w).equals(title)) return w;
		return null;
	}

	static <T extends Component> T find(Container c, Class<T> type, Predicate<T> is) {
		for (Component x : c.getComponents()) {
			if (type.isInstance(x) && is.test(type.cast(x))) return type.cast(x);
			T t = x instanceof Container ? find((Container) x, type, is) : null;
			if (t != null) return t;
		}
		return null;
	}

	static Button button(Container c, String label) { return find(c, Button.class, b -> b.getLabel().trim().equals(label)); }

	static void press(Component b) {
		if (b instanceof AbstractButton) EventQueue.invokeLater(((AbstractButton) b)::doClick);
		else post(new ActionEvent(b, ActionEvent.ACTION_PERFORMED, ((Button) b).getActionCommand()));
	}

	static void pressPfv(String button) { press(find(((JFrame) pfv).getContentPane(), JButton.class, b -> b.getText().equals(button))); }

	static void post(AWTEvent e) { Toolkit.getDefaultToolkit().getSystemEventQueue().postEvent(e); }

	/** A dialog that did not come, though it was asked for: there is nothing to compare then. */
	static final class NoDialog extends Exception {
		private static final long serialVersionUID = 1;
	}

	/** How many dialogs have been answered. */
	static volatile int answered;
	/** Whether a dialog has come that is not answered yet: what it says is not in said before. */
	private static volatile boolean answering;
	/** What the dialogs said since the last step. */
	static final Queue<String> said = new ConcurrentLinkedQueue<String>();
	/** What to do in the next dialogs before their OK is pressed. */
	static final Queue<Consumer<Window>> answers = new ConcurrentLinkedQueue<Consumer<Window>>();
	/** The file to choose in the next file dialog. */
	static volatile File choose;

	/** Answers every dialog that comes. (UpdateQuestion puts away Fiji's own about updates.) */
	private static void dialogs() {
		Thread t = new Thread(() -> {
			Set<Window> seen = Collections.newSetFromMap(new WeakHashMap<Window, Boolean>());
			while (true) try {
				for (Window w : Window.getWindows()) {
					if (!w.isVisible()) { seen.remove(w); continue; }
					if (!(w instanceof Dialog) || w instanceof PlugInDialog || !seen.add(w)) continue;
					answering = true;
					// (macOS: Java itself crashes if a dialog of ImageJ's is closed as soon as it shows)
					Thread.sleep(IJ.isMacOSX() ? 800 : 200);
					if (!DeskPlugin.title(w).contains("updates available")) answer(w);
					answering = false;
				}
				Thread.sleep(40);
			}
			catch (InterruptedException e) { return; }
			catch (RuntimeException e) { answering = false; note("dialogs", e.toString()); }
		}, "beside dialogs");
		t.setDaemon(true);
		t.start();
	}

	private static void answer(Window w) {
		JFileChooser files = find(w, JFileChooser.class, x -> true);
		if (files != null) {
			File f = choose;
			EventQueue.invokeLater(() -> { files.setSelectedFile(f); files.approveSelection(); });
			return;
		}
		said.add("[" + DeskPlugin.title(w) + "] " + DeskPlugin.textOf(w).replace('\n', ' ').trim());
		Consumer<Window> a = w instanceof GenericDialog ? answers.poll() : null;
		if (a != null) a.accept(w);
		answered++;
		Component b = w instanceof GenericDialog ? ((GenericDialog) w).getButtons()[0] : button(w, "OK");
		if (b == null) b = button(w, "Yes");
		if (b == null) b = find(w, Button.class, x -> true);
		if (b == null) b = find(w, JButton.class, x -> x.getText() != null && x.getText().matches("OK|Close|No|Never|Cancel|Remind me later"));
		if (b != null) press(b); else EventQueue.invokeLater(w::dispose);
	}

	static boolean dialogOpen() {
		for (Window w : Window.getWindows()) if (w.isVisible() && w instanceof GenericDialog) return true;
		return false;
	}

	/** Opens a tool's window (B&C, Channels and the like) out of the way: what it is asked to do needs no mouse. */
	static Window tool(String command, String title) throws Exception {
		IJ.doCommand(command);
		if (!until(8000, () -> window(title) != null)) throw new Exception("the window \"" + title + "\" did not come");
		Window w = window(title);
		edt(() -> w.setLocation(SCREEN.width - 220, SCREEN.height - 160));
		return w;
	}

	static void closeTool(Window w) throws Exception {
		edt(() -> { if (w instanceof PlugInFrame) ((PlugInFrame) w).close(); else if (w instanceof PlugInDialog) ((PlugInDialog) w).close(); });
	}

	static void closeTools() throws Exception {
		for (Window w : Window.getWindows()) if (w.isVisible() && w != IJ.getInstance() && w != pfv) closeTool(w);
		Thread.sleep(150);
		idle();
	}

	// ---- images ----

	static Set<Integer> ids() {
		Set<Integer> s = new TreeSet<Integer>();
		for (int i : DeskPlugin.ids()) s.add(i);
		return s;
	}

	/** The images that are not in before, in the order of opening. */
	static List<ImagePlus> since(Set<Integer> before) {
		List<ImagePlus> l = new ArrayList<ImagePlus>();
		for (int i : DeskPlugin.ids()) if (!before.contains(i)) l.add(WindowManager.getImage(i));
		return l;
	}

	static void run(ImagePlus i, String command, String options) { IJ.run(i, command, options); }

	static void current(ImagePlus i) throws Exception {
		if (i.getWindow() == null) return;
		edt(() -> { WindowManager.setCurrentWindow(i.getWindow()); i.getWindow().toFront(); i.getWindow().requestFocus(); });
		Thread.sleep(60);
		flush();
		if (WindowManager.getCurrentImage() != i) edt(() -> WindowManager.setCurrentWindow(i.getWindow()));
	}

	/**
	 * Shows two images side by side at the same size, wholly on the screen; either may be null. Done again if a window's size comes
	 * late from the system: ImageJ then takes the part it shows from the canvas, rounded down, 2 rows of 5 where 5 are 1 pixel high.
	 */
	static void place(ImagePlus a, ImagePlus b) throws Exception {
		for (int k = 0; k < 5; k++) {
			placeOnce(a, b);
			if (whole(a) && whole(b)) return;
		}
		note("two images side by side", "ImageJ still shows only a part after 5 tries: " + (whole(a) ? b : a));
	}

	private static boolean whole(ImagePlus i) {
		return i == null || i.getCanvas().getSrcRect().equals(new Rectangle(0, 0, i.getWidth(), i.getHeight()));
	}

	private static void placeOnce(ImagePlus a, ImagePlus b) throws Exception {
		int w = Math.min(1000, SCREEN.width / 2 - 50), h = Math.min(1000, SCREEN.height - 330);
		for (ImagePlus i : new ImagePlus[] { a, b }) if (i != null) {
			int x = i == a ? 10 : 10 + SCREEN.width / 2;
			edt(() -> {
				ImageCanvas c = i.getCanvas();
				// (whole pixels both ways, or ImageJ now and then cuts a row off the part it shows)
				int iw = i.getWidth(), ih = i.getHeight(), cw = (int) (iw * Math.min(1, Math.min((double) w / iw, (double) h / ih))), whole = cw;
				while (whole > cw * 3 / 4 && (long) whole * ih % iw != 0) whole--;
				if ((long) whole * ih % iw == 0) cw = whole;
				double m = (double) cw / iw;
				c.setSize(cw, (int) (ih * m + 1e-6));
				c.setSourceRect(new Rectangle(0, 0, i.getWidth(), i.getHeight()));
				c.setMagnification(m);
				i.getWindow().pack();
				i.getWindow().setLocation(x, 30);
				i.getWindow().toFront();
				i.repaintWindow();
			});
		}
		robot.mouseMove(SCREEN.width - 3, SCREEN.height / 2); // (away from the images, and from a Mac's Dock)
		flush();
		Thread.sleep(100);
	}

	/** An image by the plugin and ImageJ's own of the same file, side by side and compared. */
	static ImagePlus[] pair(String file) throws Exception {
		ImagePlus a = open(file), b = byImageJ(file);
		place(a, b);
		same(file + " opened", a, b, ALL);
		step(file + " opened");
		return new ImagePlus[] { a, b };
	}

	static void close(ImagePlus... l) throws Exception {
		for (ImagePlus i : l) if (i != null) {
			i.changes = false;
			i.unlock();
			edt(i::close);
		}
		idle();
		System.gc();
	}

	static void closeAll() throws Exception { for (int id : ids()) close(WindowManager.getImage(id)); }

	static ScrollbarWithLabel bar(ImagePlus i, String axis) throws Exception { return DeskPlugin.bar(i, axis); }

	static void key(ImagePlus i, int code, char c) throws Exception {
		post(new KeyEvent(i.getCanvas(), KeyEvent.KEY_PRESSED, System.currentTimeMillis(), 0, code, c));
		Thread.sleep(120);
	}

	static void wheel(ImagePlus i, int by) throws Exception {
		post(new MouseWheelEvent(i.getWindow(), MouseEvent.MOUSE_WHEEL, System.currentTimeMillis(), 0, 50, 50, 0, false, MouseWheelEvent.WHEEL_UNIT_SCROLL, 1, by));
		Thread.sleep(80);
	}

	// ---- comparing ----

	private static int[] onScreen(ImagePlus i) {
		ImageCanvas c = i.getCanvas();
		Point p = c.getLocationOnScreen();
		BufferedImage b = robot.createScreenCapture(new Rectangle(p.x, p.y, c.getWidth(), c.getHeight()));
		return b.getRGB(0, 0, b.getWidth(), b.getHeight(), null, 0, b.getWidth());
	}

	/** An image's picture on the screen once it no longer changes. */
	static int[] settled(ImagePlus i) throws Exception {
		until(5000, () -> i.getCanvas() != null && i.getCanvas().isShowing()); // (Image > Type of a hyperstack makes its window anew)
		edt(() -> i.getWindow().toFront());
		flush();
		Thread.sleep(50);
		flush();
		int[] s = onScreen(i);
		for (int k = 0; k < 40; k++) {
			Thread.sleep(40);
			flush();
			int[] t = onScreen(i);
			if (Arrays.equals(s, t)) return t;
			s = t;
		}
		return s;
	}

	static int crc(int[] a) {
		CRC32 c = new CRC32();
		add(c, a);
		return (int) c.getValue();
	}

	/** Adds a plane's pixels to a checksum. */
	static void add(CRC32 c, Object p) {
		if (p instanceof byte[]) { c.update((byte[]) p); return; }
		ByteBuffer b = ByteBuffer.allocate(Array.getLength(p) * (p instanceof short[] ? 2 : 4));
		if (p instanceof short[]) b.asShortBuffer().put((short[]) p);
		else if (p instanceof int[]) b.asIntBuffer().put((int[]) p);
		else for (float f : (float[]) p) b.putInt(Float.floatToRawIntBits(f));
		c.update(b.array());
	}

	/** The same type and values. (Float.equals' sense of equal: any NaN is NaN) */
	static boolean eq(Object p, Object q) {
		if (p == null || q == null || p.getClass() != q.getClass()) return false;
		if (p instanceof byte[]) return Arrays.equals((byte[]) p, (byte[]) q);
		if (p instanceof short[]) return Arrays.equals((short[]) p, (short[]) q);
		if (p instanceof int[]) return Arrays.equals((int[]) p, (int[]) q);
		return Arrays.equals((float[]) p, (float[]) q);
	}

	/** Whether all planes of two images are equal. */
	static boolean equalPlanes(ImagePlus a, ImagePlus b) {
		if (a == null || b == null || a.getStackSize() != b.getStackSize()) return false;
		for (int k = 1; k <= a.getStackSize(); k++) if (!eq(a.getStack().getPixels(k), b.getStack().getPixels(k))) return false;
		return true;
	}

	static String settings(ImagePlus i) {
		StringBuilder s = new StringBuilder(i.getWidth() + "x" + i.getHeight() + " c" + i.getNChannels() + " z" + i.getNSlices() + " t" + i.getNFrames() + " " + i.getBitDepth() + " bits, type " + i.getType()
			+ ", hyperstack " + i.isHyperStack() + ", at " + i.getC() + "," + i.getZ() + "," + i.getT() + "/" + i.getCurrentSlice() + ", range " + i.getDisplayRangeMin() + "-" + i.getDisplayRangeMax()
			+ ", calibration " + i.getCalibration() + ", mode " + (i.isComposite() ? i.getDisplayMode() : "-"));
		if (i.getType() != ImagePlus.COLOR_RGB) for (LUT l : i.getLuts()) {
			CRC32 c = new CRC32();
			c.update(l.getBytes());
			s.append(" ").append(Long.toHexString(c.getValue())).append("[").append(l.min).append(",").append(l.max).append("]");
		}
		if (i.isComposite()) s.append(", active ").append(Arrays.toString(((CompositeImage) i).getActiveChannels()));
		ImageProcessor ip = i.getProcessor();
		return s + ", threshold " + ip.getMinThreshold() + "-" + ip.getMaxThreshold() + ", selection " + i.getRoi() + ", overlay " + (i.getOverlay() == null ? 0 : i.getOverlay().size())
			+ ", view " + (i.getCanvas() == null ? "-" : i.getCanvas().getMagnification() + " " + i.getCanvas().getSrcRect());
	}

	static String labels(ImagePlus i) {
		StringBuilder b = new StringBuilder();
		for (int k = 1; k <= i.getStackSize(); k++) b.append(i.getStack().getSliceLabel(k)).append('|');
		return b.toString();
	}

	static final int SHOWN = 1, PIXELS = 2, LABELS = 4, ALL = 7;

	/** Compares a, the plugin's, with b, ImageJ's: always the settings and the plane shown, and what says. */
	static void same(String name, ImagePlus a, ImagePlus b, int what) throws Exception {
		StringBuilder d = new StringBuilder();
		String sa = settings(a), sb = settings(b);
		if (!sa.equals(sb)) d.append("settings " + sa + " instead of " + sb + "; ");
		if (!eq(a.getProcessor().getPixels(), b.getProcessor().getPixels())) d.append("the plane shown differs; ");
		if ((what & LABELS) != 0 && !labels(a).equals(labels(b))) d.append("labels " + cut(labels(a)) + " instead of " + cut(labels(b)) + "; ");
		if ((what & PIXELS) != 0 && !equalPlanes(a, b)) d.append("the planes differ: " + differences(a, b) + "; ");
		if ((what & SHOWN) != 0 && a.getCanvas() != null) {
			int[] x = settled(a), y = settled(b);
			int n = 0;
			if (x.length != y.length) n = -1;
			else for (int k = 0; k < x.length; k++) if (x[k] != y[k]) n++;
			if (n != 0) d.append(n + " of " + x.length + " pixels on the screen differ; ");
			// (two windows that stay blank are the same too)
			if (flat(x) && varied(b)) d.append("the picture is of one color; ");
		}
		check(name, "as ImageJ's own image", d.length() == 0, d.length() == 0 ? "the same" : d.toString());
	}

	private static boolean flat(int[] x) {
		for (int v : x) if (v != x[0]) return false;
		return true;
	}

	private static int blanks;

	/** As settled, for what is compared without same(): a window that stays blank is equal to no other. */
	static int[] picture(ImagePlus i) throws Exception {
		int[] x = settled(i);
		return flat(x) && varied(i) ? new int[] { ++blanks } : x;
	}

	/** Whether the part of the image that its window shows has more than one color. */
	private static boolean varied(ImagePlus i) {
		BufferedImage b = i.getBufferedImage();
		Rectangle r = i.getCanvas().getSrcRect().intersection(new Rectangle(0, 0, b.getWidth(), b.getHeight()));
		for (int y = r.y; y < r.y + r.height; y++) for (int x = r.x; x < r.x + r.width; x++) if (b.getRGB(x, y) != b.getRGB(r.x, r.y)) return true;
		return false;
	}

	/** Where the pixels of two images differ, and by how much. */
	private static String differences(ImagePlus a, ImagePlus b) {
		if (a.getStackSize() != b.getStackSize()) return a.getStackSize() + " instead of " + b.getStackSize();
		StringBuilder d = new StringBuilder();
		for (int k = 1, told = 0; k <= a.getStackSize() && told < 4; k++) {
			ImageProcessor x = a.getStack().getProcessor(k), y = b.getStack().getProcessor(k);
			int n = 0, first = -1;
			for (int p = 0; p < Math.min(x.getPixelCount(), y.getPixelCount()); p++) if (x.get(p) != y.get(p)) { n++; if (first < 0) first = p; }
			if (n > 0) { told++; d.append("plane " + k + " in " + n + " pixels, first at " + first % x.getWidth() + "," + first / x.getWidth() + ": " + Integer.toHexString(x.get(first)) + " instead of " + Integer.toHexString(y.get(first)) + ". "); }
		}
		return d.toString();
	}

	/** What the plugin made, for the comparison with the last release's: settings, labels and pixels. */
	static void made(String name, ImagePlus a) throws Exception {
		CRC32 c = new CRC32();
		for (int k = 1; k <= a.getStackSize(); k++) add(c, a.getStack().getPixels(k));
		CRC32 l = new CRC32();
		l.update(labels(a).getBytes("UTF-8"));
		line("made", name, "pixels " + Long.toHexString(c.getValue()) + ", labels " + Long.toHexString(l.getValue()) + ", " + settings(a).replaceAll(", view.*", ""));
	}

	static String cut(String s) { return s.substring(0, Math.min(150, s.length())); }

	interface Act { void on(ImagePlus i) throws Exception; }

	/** Does the same to both, each being the current image then, and compares them. */
	static void both(String name, ImagePlus a, ImagePlus b, int what, Act act) throws Exception {
		String none = "";
		for (ImagePlus i : new ImagePlus[] { a, b }) {
			current(i);
			try { act.on(i); }
			catch (NoDialog e) { none += "no dialog for " + (i == a ? "the plugin's" : "ImageJ's") + " image; "; }
			catch (Exception | LinkageError e) { check(name, "no exception", false, (i == a ? "on the plugin's: " : "on ImageJ's: ") + e + " " + brief(e.getStackTrace())); }
			idle();
		}
		if (none.isEmpty()) same(name, a, b, what);
		else check(name, "a dialog for both images", false, none);
		step(name);
	}

	/** A command that makes images: done to both, what they made is compared, and closed. */
	static void makes(String name, ImagePlus a, ImagePlus b, int what, Act act) throws Exception {
		List<List<ImagePlus>> r = new ArrayList<List<ImagePlus>>();
		List<String> dialogs = new ArrayList<String>();
		String none = "";
		for (ImagePlus i : new ImagePlus[] { a, b }) {
			current(i);
			Set<Integer> before = ids();
			said.clear();
			try { act.on(i); }
			catch (NoDialog e) { none += "no dialog for " + (i == a ? "the plugin's" : "ImageJ's") + " image; "; }
			catch (Exception | LinkageError e) { check(name, "no exception", false, (i == a ? "on the plugin's: " : "on ImageJ's: ") + e + " " + brief(e.getStackTrace())); }
			calm();
			r.add(since(before));
			dialogs.add(said.toString().replace(a.getTitle(), "T").replace(b.getTitle(), "T").replaceAll("-\\d+\\.tif", "-N.tif")); // (the second copy gets the next number)
			said.clear();
		}
		if (!none.isEmpty()) {
			check(name, "a dialog for both images", false, none);
			for (List<ImagePlus> l : r) close(l.toArray(new ImagePlus[0]));
			step(name);
			return;
		}
		List<ImagePlus> x = r.get(0), y = r.get(1);
		if (x.isEmpty() || x.size() != y.size()) check(name, "the images that it makes of ImageJ's: " + y, false, x.toString());
		if (!dialogs.get(0).equals(dialogs.get(1))) check(name, "the dialogs that come for ImageJ's: " + dialogs.get(1), false, dialogs.get(0));
		for (int k = 0; k < Math.min(x.size(), y.size()); k++) {
			boolean plot = x.get(k).getWindow() instanceof PlotWindow; // (which draws itself anew for a window of another size)
			if (x.get(k).getWindow() != null && !plot) place(x.get(k), y.get(k));
			same(name + (x.size() > 1 ? ", image " + (k + 1) : ""), x.get(k), y.get(k), plot ? what & ~SHOWN : what);
		}
		for (List<ImagePlus> l : r) close(l.toArray(new ImagePlus[0]));
		step(name);
	}

	/** Runs a macro; what it returns, or the message with which it ends. */
	static String macro(String text) {
		try { return new Interpreter().run(text, ""); }
		catch (Throwable e) { return "ended: " + e.getMessage(); }
	}
}
