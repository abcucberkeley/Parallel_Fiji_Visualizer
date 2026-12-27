package edu.abc.berkeley;

import java.awt.*;
import java.awt.event.KeyEvent;
import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.lang.management.ManagementFactory;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.*;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.function.IntConsumer;

import javax.swing.AbstractButton;
import javax.swing.JLabel;
import javax.swing.JList;
import javax.swing.JTextField;
import javax.swing.text.JTextComponent;

import ij.*;
import ij.gui.*;
import ij.measure.ResultsTable;
import ij.plugin.PlugIn;
import ij.plugin.frame.RoiManager;
import ij.text.TextWindow;

/**
 * Inside Fiji: answers the questions of the program outside (Fiji.ask), one line each, on a local socket: where a button or a
 * slider is on the screen, which images are open and whether their pixels are right, what Fiji said. It does nothing a user
 * would do. The command "group" starts one of Beside's groups instead, which need no hand from outside.
 */
public class DeskPlugin implements PlugIn {
	/** Titles and texts of the messages that came, until they are asked for. */
	static final Queue<String> SAID = new ConcurrentLinkedQueue<String>();

	/** How often a mouse button was pressed on a part of Fiji's windows. */
	private static volatile int presses;

	/** When each image's window came, in the milliseconds of the system's clock, which the program outside has too. */
	private static final Queue<Long> OPENED = new ConcurrentLinkedQueue<Long>();

	@Override
	public void run(String arg) {
		ImagePlus.addImageListener(new ImageListener() {
			@Override
			public void imageOpened(ImagePlus i) { OPENED.add(System.currentTimeMillis()); }
			@Override
			public void imageClosed(ImagePlus i) { }
			@Override
			public void imageUpdated(ImagePlus i) { }
		});
		Toolkit.getDefaultToolkit().addAWTEventListener(e -> { if (e.getID() == java.awt.event.MouseEvent.MOUSE_PRESSED) presses++; }, AWTEvent.MOUSE_EVENT_MASK);
		Thread t = new Thread(() -> {
			try (ServerSocket server = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))) {
				File port = new File(System.getenv("DESK_PORT")), part = new File(port.getPath() + ".part");
				Files.write(part.toPath(), String.valueOf(server.getLocalPort()).getBytes("US-ASCII"));
				Files.move(part.toPath(), port.toPath(), StandardCopyOption.ATOMIC_MOVE);
				while (true) {
					Socket s = server.accept();
					Thread one = new Thread(() -> serve(s), "desk answer");
					one.setDaemon(true);
					one.start();
				}
			}
			catch (Exception e) { e.printStackTrace(); }
		}, "desk");
		t.setDaemon(true);
		t.start();
		Thread watch = new Thread(DeskPlugin::watch, "desk watch");
		watch.setDaemon(true);
		watch.start();
	}

	private static void serve(Socket socket) {
		try (Socket s = socket; Writer w = new OutputStreamWriter(s.getOutputStream(), "UTF-8")) {
			String[] q = new BufferedReader(new InputStreamReader(s.getInputStream(), "UTF-8")).readLine().split("\t", -1);
			String a;
			try { a = "+" + answer(q[0], Arrays.copyOfRange(q, 1, q.length)); }
			catch (Throwable e) { a = "-" + e; }
			w.write(a);
		}
		catch (Exception e) { e.printStackTrace(); }
	}

	/** Puts away Fiji's welcome, which lies over the images, and keeps what every dialog says (UpdateQuestion puts away the one about updates). */
	private static void watch() {
		Set<Window> seen = Collections.newSetFromMap(new WeakHashMap<Window, Boolean>());
		while (true) try {
			for (Window w : Window.getWindows()) {
				if (!w.isShowing()) { seen.remove(w); continue; }
				if (seen.contains(w)) continue;
				String text = title(w).isEmpty() || w instanceof Dialog ? textOf(w) : "";
				if (title(w).contains("updates available")) continue;
				if (text.contains("Welcome to Fiji")) {
					System.out.println("desk: put away Fiji's welcome");
					EventQueue.invokeLater(w::dispose);
					Thread.sleep(300);
					continue;
				}
				// (the welcome's text comes later than its window, which has no title)
				if (!title(w).isEmpty() || w instanceof Dialog) seen.add(w);
				if (w instanceof Dialog && !(w instanceof FileDialog)) SAID.add("[" + title(w) + "] " + text.trim());
			}
			Thread.sleep(50);
		}
		catch (InterruptedException e) { return; }
		catch (RuntimeException e) { System.out.println("desk: " + e); }
	}

	// ---- the questions ----

	private static String answer(String q, String[] a) throws Exception {
		switch (q) {
		case "about": return "ImageJ " + IJ.getFullVersion() + ", Java " + System.getProperty("java.version") + " " + System.getProperty("os.arch") + ", " + System.getProperty("os.name") + " "
			+ System.getProperty("os.version") + ", heap " + (Runtime.getRuntime().maxMemory() >> 20) + " MB, " + Runtime.getRuntime().availableProcessors() + " cores, screen "
			+ Toolkit.getDefaultToolkit().getScreenSize().width + "x" + Toolkit.getDefaultToolkit().getScreenSize().height;
		case "pid": return ManagementFactory.getRuntimeMXBean().getName().replaceAll("@.*", "");
		case "ready": return String.valueOf(IJ.getInstance() != null && IJ.getInstance().isShowing());
		case "asked": return System.getProperty("desk.asked", "false");
		case "jar": return new File(ParallelFijiVisualizer.class.getProtectionDomain().getCodeSource().getLocation().toURI()).getName();
		case "has": return String.valueOf(Beside.has(a[0]));
		case "preference": return Prefs.get(a[0], "not set");
		case "hold": hold(); return "";
		case "hold file": holdFile(number(a[0])); return "";
		case "go": gate.countDown(); return "";
		case "first planes from": { Field f = Class.forName("edu.abc.berkeley.Opening").getDeclaredField("least"); f.setAccessible(true); f.set(null, Long.parseLong(a[0])); return ""; }
		case "plugin": new Thread(() -> IJ.runPlugIn(a[0], ""), "desk plugin").start(); return "";
		// (between two of the rows by which Pictures.read knows a plane)
		case "rois": return edt(() -> { RoiManager m = new RoiManager(); for (String slice : a) { Roi r = new Roi(20, 36, 60, 16); r.setPosition(number(slice)); m.addRoi(r); } return ""; });
		case "roi": return edt(() -> row(number(a[0])));
		case "measured": { ResultsTable t = ResultsTable.getResultsTable(); return t.size() + "\t" + (t.size() == 0 ? "" : t.getRowAsString(t.size() - 1).replace('\t', ' ')); }
		// (without what it measured, or ImageJ would ask for it as it quits)
		case "no rois": return edt(() -> { RoiManager m = RoiManager.getInstance(); if (m != null) { m.reset(); m.close(); } ResultsTable.getResultsTable().reset(); for (Window w : Window.getWindows()) if (w instanceof TextWindow && title(w).equals("Results")) ((TextWindow) w).close(false); return ""; });
		case "tool": return Toolbar.getToolName();
		case "as on a Mac": { Field f = IJ.class.getDeclaredField("isMac"); f.setAccessible(true); f.set(null, true); Prefs.setIJMenuBar = true; return ""; }
		case "menu bar": return edt(DeskPlugin::menuBar);
		case "opened": { StringBuilder b = new StringBuilder(); for (long t : OPENED) b.append(t).append(' '); return b.toString(); }
		case "forget opened": OPENED.clear(); return "";
		case "being read": for (int id : ids()) if (reading(WindowManager.getImage(id))) return "true"; return "false";
		case "close some": return edt(() -> { int[] l = ids(); for (int k = 0; k < Math.min(20, l.length); k++) { ImagePlus i = WindowManager.getImage(l[k]); i.changes = false; i.close(); } return String.valueOf(ids().length); });
		case "reading": return String.valueOf(reading(image(a[0])));
		case "set": System.setProperty(a[0], a[1]); return "";
		case "threads": return threads();
		case "alive": return String.valueOf(alive(a[0]));
		case "log": return IJ.getLog() == null ? "" : IJ.getLog();
		case "clear log": if (IJ.getLog() != null) IJ.log("\\Clear"); return "";
		case "said": { StringBuilder b = new StringBuilder(); for (String s; (s = SAID.poll()) != null;) b.append(s).append('\n'); return b.toString(); }
		case "windows": return edt(DeskPlugin::windows);
		case "bounds": return edt(() -> rect(window(a[0]).getBounds()));
		case "insets": return edt(() -> { Insets i = window(a[0]).getInsets(); return i.left + " " + i.top + " " + i.right + " " + i.bottom; });
		case "front": return edt(() -> { window(a[0]).toFront(); return ""; });
		case "focused": return edt(() -> String.valueOf(window(a[0]).isFocused()));
		case "presses": return edt(() -> String.valueOf(presses));
		case "place": return edt(() -> { Window w = window(a[0]); w.setBounds(number(a[1]), number(a[2]), a.length > 3 ? number(a[3]) : w.getWidth(), a.length > 4 ? number(a[4]) : w.getHeight()); w.validate(); w.toFront(); return ""; });
		case "button": return edt(() -> on(find(window(a[0]), a[1])));
		case "ticked": return edt(() -> String.valueOf(((Checkbox) find(window(a[0]), a[1])).getState()));
		case "field": return edt(() -> on(field(window(a[0]))));
		case "menu": return menu(a[0], a[1]);
		case "command": EventQueue.invokeLater(() -> IJ.doCommand(a[0])); return "";
		case "images": return edt(DeskPlugin::images);
		case "canvas": return edt(() -> on(image(a[0]).getCanvas()));
		case "paint": return edt(() -> { ImagePlus i = image(a[0]); if (a[1].equals("canvas")) i.getCanvas().repaint(); else i.getWindow().repaint(); return ""; });
		// (a line, and the slider at once at a slice that a hand cannot be sure to hit)
		case "line": return edt(() -> { image(a[0]).setRoi(new Line(20, 20, 80, 60)); return ""; });
		case "jump": return edt(() -> { for (Component c : bar(image(a[0]), "z").getComponents()) if (c instanceof Scrollbar) { ((Scrollbar) c).setValue(number(a[1])); c.dispatchEvent(new java.awt.event.AdjustmentEvent((Scrollbar) c, java.awt.event.AdjustmentEvent.ADJUSTMENT_VALUE_CHANGED, java.awt.event.AdjustmentEvent.TRACK, number(a[1]))); } return ""; });
		case "slider": return edt(() -> slider(image(a[0]), a[1]));
		case "play": return edt(() -> { for (Component c : bar(image(a[0]), a[1]).getComponents()) if (!(c instanceof Scrollbar)) return on(c); return ""; });
		case "shown": return edt(() -> shown(image(a[0]), Pictures.of(a[1])));
		case "cut": return edt(() -> cut(image(a[0]), Pictures.of(a[1]), number(a[2])));
		case "pixels": return pixels(image(a[0]), Pictures.of(a[1]));
		case "scale": return image(a[0]).getCalibration().toString();
		case "exceptions": return edt(DeskPlugin::exceptions);
		case "close": return edt(() -> { for (int id : ids()) { ImagePlus i = WindowManager.getImage(id); i.changes = false; i.close(); } for (Window w : Window.getWindows()) if (w.isShowing() && (w instanceof Dialog || isException(w))) w.dispose(); return ""; });
		case "group": new Thread(() -> Beside.run(a[0], new File(a[1]), new File(a[2])), "beside").start(); return "";
		default: throw new IllegalArgumentException("no such question: " + q);
		}
	}

	/** ImageJ's window for an error that nobody caught. */
	static boolean isException(Window w) { return w instanceof TextWindow && title(w).equals("Exception"); }

	/** What ImageJ's windows "Exception" say. */
	static String exceptions() {
		StringBuilder b = new StringBuilder();
		for (Window w : Window.getWindows()) if (w.isShowing() && isException(w)) b.append(((TextWindow) w).getTextPanel().getText()).append('\n');
		return b.toString();
	}

	private static volatile CountDownLatch gate = new CountDownLatch(0);

	/** The next image that shows its first plane at once is not read to its end before "go": there is time to use it meanwhile. */
	private static void hold() throws Exception {
		CountDownLatch g = gate = new CountDownLatch(1);
		Field f = Class.forName("edu.abc.berkeley.Opening").getDeclaredField("beforeRead");
		f.setAccessible(true);
		f.set(null, (Runnable) () -> {
			try { g.await(180, TimeUnit.SECONDS); }
			catch (InterruptedException e) { throw new RuntimeException(e); }
		});
	}

	/** The file at this index of those dropped together next is not read before "go"; asked of the others too, but only this one waits. */
	private static void holdFile(int index) throws Exception {
		CountDownLatch g = gate = new CountDownLatch(1);
		Field f = Class.forName("edu.abc.berkeley.FolderPrefetch").getDeclaredField("readsForTests");
		f.setAccessible(true);
		f.set(null, (IntConsumer) i -> {
			if (i == index) try { g.await(180, TimeUnit.SECONDS); }
			catch (InterruptedException e) { throw new RuntimeException(e); }
		});
	}

	/** The window in front: "image" or its class, or "none" if another program's is; whether ImageJ's menu bar is on it; its title; and which windows have the bar. */
	private static String menuBar() {
		Window front = KeyboardFocusManager.getCurrentKeyboardFocusManager().getActiveWindow();
		MenuBar bar = Menus.getMenuBar();
		StringBuilder on = new StringBuilder();
		for (Frame f : Frame.getFrames()) if (f.isShowing() && bar != null && f.getMenuBar() == bar) on.append(on.length() > 0 ? ", " : "").append(f.getTitle());
		return (front == null ? "none" : front instanceof ImageWindow ? "image" : front.getClass().getName()) + "\t" + (bar != null && front instanceof Frame && ((Frame) front).getMenuBar() == bar) + "\t"
			+ (front == null ? "" : title(front)) + "\t" + on + "\t" + Prefs.setIJMenuBar;
	}

	/** Whether the image shows its first planes while the others are being read. (Its getStack waits for them all.) */
	static boolean reading(ImagePlus i) {
		try {
			Method m = Class.forName("edu.abc.berkeley.Opening").getDeclaredMethod("isRead", ImagePlus.class);
			m.setAccessible(true);
			return (Boolean) m.invoke(null, i);
		}
		catch (ReflectiveOperationException e) { return false; }
	}

	private static int number(String s) { return Integer.parseInt(s); }

	interface Ask { String get() throws Exception; }

	/** On the event thread, which must answer within 15 seconds. */
	private static String edt(Ask what) throws Exception {
		FutureTask<String> f = new FutureTask<String>(what::get);
		EventQueue.invokeLater(f);
		return f.get(15, TimeUnit.SECONDS);
	}

	static String threads() {
		StringBuilder b = new StringBuilder();
		for (Map.Entry<Thread, StackTraceElement[]> t : Thread.getAllStackTraces().entrySet()) {
			b.append('"').append(t.getKey().getName()).append("\" ").append(t.getKey().getState()).append('\n');
			for (StackTraceElement e : t.getValue()) b.append("\tat ").append(e).append('\n');
		}
		return b.toString();
	}

	static boolean alive(String name) {
		for (Thread t : Thread.getAllStackTraces().keySet()) if (t.getName().startsWith(name)) return true;
		return false;
	}

	static String title(Window w) {
		String t = w instanceof Frame ? ((Frame) w).getTitle() : w instanceof Dialog ? ((Dialog) w).getTitle() : "";
		return t == null ? "" : t;
	}

	private static String rect(Rectangle r) { return r.x + " " + r.y + " " + r.width + " " + r.height; }

	private static String on(Component c) {
		Point p = c.getLocationOnScreen();
		return rect(new Rectangle(p.x, p.y, c.getWidth(), c.getHeight()));
	}

	/** Where a row of the ROI Manager's list is. */
	private static String row(int k) throws Exception {
		Field f = RoiManager.class.getDeclaredField("list");
		f.setAccessible(true);
		JList<?> list = (JList<?>) f.get(RoiManager.getInstance());
		Rectangle r = list.getCellBounds(k, k);
		Point p = list.getLocationOnScreen();
		return rect(new Rectangle(p.x + r.x, p.y + r.y, Math.min(r.width, 60), r.height));
	}

	/** One line a window: its class, title and place. */
	private static String windows() {
		StringBuilder b = new StringBuilder();
		for (Window w : Window.getWindows())
			if (w.isShowing()) b.append(w.getClass().getName()).append('\t').append(title(w)).append('\t').append(rect(w.getBounds())).append('\n');
		return b.toString();
	}

	/** By its title; "#ImageJ" is Fiji's main window, "#" and a number an image's, and "?" before a title means a dialog of that title. */
	private static Window window(String title) {
		if (title.equals("#ImageJ")) return IJ.getInstance();
		if (title.startsWith("#")) return image(title.substring(1)).getWindow();
		boolean dialog = title.startsWith("?");
		for (Window w : Window.getWindows()) if (w.isShowing() && (dialog ? w instanceof Dialog && title(w).equals(title.substring(1)) : title(w).equals(title))) return w;
		throw new IllegalArgumentException("no window \"" + title + "\"");
	}

	private static Component find(Container in, String label) {
		for (Component c : in.getComponents()) {
			String s = c instanceof Button ? ((Button) c).getLabel() : c instanceof Checkbox ? ((Checkbox) c).getLabel() : c instanceof AbstractButton ? ((AbstractButton) c).getText() : null;
			if (s != null && s.trim().equals(label) && c.isShowing()) return c;
			if (c instanceof Container) try { return find((Container) c, label); } catch (IllegalArgumentException e) { /* not in this one */ }
		}
		throw new IllegalArgumentException("no button \"" + label + "\"");
	}

	/** The text field for the file's name in a Swing file dialog: the lowest one. */
	private static Component field(Container in) {
		Component best = null;
		for (Component c : in.getComponents()) {
			Component f = c instanceof JTextField && c.isShowing() ? c : c instanceof Container ? field((Container) c) : null;
			if (f != null && (best == null || f.getLocationOnScreen().y > best.getLocationOnScreen().y)) best = f;
		}
		return best;
	}

	static String textOf(Container in) {
		StringBuilder b = new StringBuilder();
		for (Component c : in.getComponents()) {
			String s = null;
			if (c instanceof MultiLineLabel) try {
				Field f = MultiLineLabel.class.getDeclaredField("lines");
				f.setAccessible(true);
				s = String.join(" / ", (String[]) f.get(c));
			}
			catch (Exception e) { s = e.toString(); }
			else if (c instanceof Label) s = ((Label) c).getText();
			else if (c instanceof JLabel) s = ((JLabel) c).getText();
			else if (c instanceof TextComponent) s = ((TextComponent) c).getText();
			else if (c instanceof JTextComponent) s = ((JTextComponent) c).getText();
			else if (c instanceof Container) s = textOf((Container) c);
			if (s != null && !s.isEmpty()) b.append(s).append(' ');
		}
		return b.toString();
	}

	/**
	 * Where a command stands in a menu: the menu's number in the bar, the item's in the menu, the number of items before it that
	 * are not separators; on Linux, where Java draws menus itself, also the places on the screen of the menu, of the item and, if
	 * it is a menu itself, of its first item (each once it is drawn).
	 */
	private static String menu(String menu, String item) throws Exception {
		MenuBar bar = Menus.getMenuBar();
		for (int m = 0; m < bar.getMenuCount(); m++) if (bar.getMenu(m).getLabel().equals(menu)) {
			int before = 0;
			for (int i = 0; i < bar.getMenu(m).getItemCount(); i++) {
				String label = bar.getMenu(m).getItem(i).getLabel();
				if (label.equals(item)) return m + " " + i + " " + before + " " + (IJ.isLinux() ? drawn(bar.getMenu(m)) + " " + drawn(bar.getMenu(m).getItem(i)) + " " + drawn(first(bar.getMenu(m).getItem(i))) : "");
				if (!label.equals("-")) before++;
			}
		}
		throw new IllegalArgumentException("no " + menu + " > " + item);
	}

	private static MenuItem first(MenuItem i) { return i instanceof Menu ? ((Menu) i).getItem(0) : i; }

	private static String drawn(MenuItem item) throws Exception {
		Field f = MenuComponent.class.getDeclaredField("peer");
		f.setAccessible(true);
		Object peer = f.get(item);
		Rectangle r = (Rectangle) call(peer, "sun.awt.X11.XMenuItemPeer", "getBounds");
		Object holder = call(peer, "sun.awt.X11.XMenuItemPeer", "getContainer");
		if (r == null || holder == null) return "0 0 0 0";
		Point at = (Point) call(holder, "sun.awt.X11.XBaseMenuWindow", "getLocationOnScreen");
		return rect(new Rectangle(at.x + r.x, at.y + r.y, r.width, r.height));
	}

	private static Object call(Object on, String type, String name) throws Exception {
		Method m = Class.forName(type).getDeclaredMethod(name);
		m.setAccessible(true);
		return m.invoke(on);
	}

	static int[] ids() { int[] l = WindowManager.getIDList(); return l == null ? new int[0] : l; }

	/** One line an image, in the order of opening: id, title, size, channels/slices/frames, position, bits, virtual or not, class of the window. */
	private static String images() {
		StringBuilder b = new StringBuilder();
		for (int id : ids()) {
			ImagePlus i = WindowManager.getImage(id);
			b.append(id).append('\t').append(i.getTitle()).append('\t').append(i.getWidth() + "x" + i.getHeight()).append('\t').append(i.getNChannels() + "/" + i.getNSlices() + "/" + i.getNFrames())
				.append('\t').append(i.getC() + "/" + i.getZ() + "/" + i.getT()).append('\t').append(i.getBitDepth()).append('\t').append(reading(i) ? "being read" : i.getStack().isVirtual() ? "virtual" : "in memory")
				.append('\t').append(i.getWindow() == null ? "" : i.getWindow().getTitle()).append('\n');
		}
		return b.toString();
	}

	private static ImagePlus image(String id) {
		ImagePlus i = WindowManager.getImage(number(id));
		if (i == null) throw new IllegalArgumentException("image " + id + " is closed");
		return i;
	}

	/** The slider for c, z or t; for a plain stack its only one. */
	static ScrollbarWithLabel bar(ImagePlus i, String axis) throws Exception {
		for (String name : new String[] { axis + "Selector", "zSelector", "cSelector", "tSelector" }) {
			Field f = StackWindow.class.getDeclaredField(name);
			f.setAccessible(true);
			Object s = f.get(i.getWindow());
			if (s != null) return (ScrollbarWithLabel) s;
			if (i.isHyperStack()) break;
		}
		throw new IllegalArgumentException("no slider " + axis);
	}

	/** Its place, then its value, visible amount, minimum and maximum. */
	private static String slider(ImagePlus i, String axis) throws Exception {
		for (Component c : bar(i, axis).getComponents()) if (c instanceof Scrollbar) {
			Scrollbar s = (Scrollbar) c;
			return on(s) + " " + s.getValue() + " " + s.getVisibleAmount() + " " + s.getMinimum() + " " + s.getMaximum();
		}
		throw new IllegalArgumentException("no slider " + axis);
	}

	/** What the window holds for its slice, without reading the file again: the slice's number, then the number of the plane that it is, "empty with a text", or "another". */
	private static String shown(ImagePlus i, Pictures p) {
		Object is = i.getProcessor().getPixels();
		String what = "another";
		for (int n = 1; n <= p.planes(); n++) if (Arrays.equals((short[]) is, p.plane(n))) what = "" + n;
		int black = 0;
		for (short s : (short[]) is) if (s == 0) black++;
		int all = p.width * p.height;
		if (black < all && black > 0.8 * all) what = "empty with a text";
		return i.getCurrentSlice() + "\t" + what;
	}

	/** The window's slice, and whether it holds plane n of p at its upper left, cut at its own edges and black beyond the plane's: "right", or the first pixel that is another. */
	private static String cut(ImagePlus i, Pictures p, int n) {
		short[] is = (short[]) i.getProcessor().getPixels(), plane = p.plane(n);
		String what = "right";
		for (int k = 0, w = i.getWidth(); k < is.length && what.equals("right"); k++) {
			int x = k % w, y = k / w, want = x < p.width && y < p.height ? plane[y * p.width + x] : 0;
			if (is[k] != want) what = is[k] + " at " + x + "," + y + " for " + want;
		}
		return i.getCurrentSlice() + "\t" + what;
	}

	/** "right", or which plane is wrong. */
	private static String pixels(ImagePlus i, Pictures p) {
		if (i.getWidth() != p.width || i.getHeight() != p.height || i.getStackSize() != p.planes()) return "other size: " + i.getWidth() + "x" + i.getHeight() + ", " + i.getStackSize() + " planes";
		for (int n = 1; n <= p.planes(); n++) {
			Object is = i.getStack().getPixels(n);
			if (!(is instanceof short[]) || !Arrays.equals((short[]) is, p.plane(n))) return "plane " + n + " is wrong";
		}
		return "right";
	}
}
