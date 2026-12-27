package edu.abc.berkeley;

import java.awt.Dimension;
import java.awt.Rectangle;
import java.awt.event.KeyEvent;
import java.awt.image.BufferedImage;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.*;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** What a user does with the plugin, done with the real mouse and keyboard. */
final class ByHand {
	static final String[] GROUPS = { "mouse", "quitnow", "replaced", "manager", "firstplane", "together", "arrows", "times" };
	static final String PFV = "Parallel Fiji Visualizer";

	static final Pictures HYPER = new Pictures(320, 240, 3, 20, 5, 0), STACK = new Pictures(300, 220, 1, 30, 1, 0), TIME = new Pictures(280, 200, 1, 1, 12, 0),
		ZARR = new Pictures(300, 200, 2, 9, 4, 0), FOLDER = new Pictures(260, 180, 1, 16, 1, 0), BIG = new Pictures(1024, 768, 1, 30, 20, 0),
		OTHER = new Pictures(300, 200, 1, 10, 1, 1),
		LONG = new Pictures(480, 360, 2, 60, 27, 0); // (1.1 GB: images from 1 GB on can show their first plane at once)

	private final Desk desk;
	private final Hand hand;
	private Fiji fiji;

	ByHand(Desk desk) { this.desk = desk; hand = desk.hand; }

	void run(String group) throws Exception {
		if (group.equals("mouse")) mouse();
		else if (group.equals("quitnow")) quitNow();
		else if (group.equals("replaced")) replaced();
		else if (group.equals("firstplane")) firstPlane();
		else if (group.equals("together")) together();
		else if (group.equals("arrows")) arrows();
		else if (group.equals("times")) times();
		else manager();
	}

	// ---- what the steps are made of ----

	private boolean start(String name) {
		boolean ok = desk.step("Fiji starts", "Fiji's window", () -> { fiji = desk.start(name); return desk.about + ", plugin " + fiji.ask("jar"); });
		if (!ok && desk.fiji != null) desk.fiji.kill();
		return ok;
	}

	/** A step after which Fiji must have said nothing but what matches allowed (null: nothing at all); afterwards everything is closed. */
	private boolean step(String name, String expected, String allowed, Desk.Step s) {
		boolean ok = desk.step(name, expected, () -> {
			String found = s.run();
			hand.away();
			List<String> heard = heard();
			if (allowed != null) heard.removeIf(x -> x.matches("(?s).*(" + allowed + ").*"));
			if (!heard.isEmpty()) throw new Wrong(expected + ", and no message", String.join(" / ", heard));
			if (found.startsWith(KNOWN)) throw new Skipped(found);
			if (found.startsWith(LATE)) throw new Skipped("nothing was being read any more: " + found);
			return found;
		});
		try {
			if (!ok) {
				hand.release();
				hand.key(KeyEvent.VK_ESCAPE);
				// (a file dialog of the system's closes by the hand only; its field for a path takes the first key)
				for (int k = 0; k < 4 && fiji.ask("windows").contains("java.awt.FileDialog"); k++) { hand.key(KeyEvent.VK_ESCAPE); Thread.sleep(700); }
			}
			fiji.ask("close");
			fiji.ask("clear log");
			heard();
		}
		catch (Exception e) {
			// Fiji hangs or is gone: the other steps get a new one
			if (fiji != null) fiji.kill();
			desk.step(name + ": Fiji goes on", "it answers", () -> { throw new Wrong("it answers", e.toString()); });
			if (start("again" + System.nanoTime() / 1_000_000_000)) window();
		}
		return ok;
	}

	/** How the step "one of five that is no image" begins what it found if a window had the fault that Desk names as known. */
	private static final String KNOWN = "known: a window stayed white until the next paint (macOS 15 on GitHub's machines, also with earlier releases)";
	/** How a step begins what it found if it came too late for what its name says. */
	private static final String LATE = "closed when it had been read";

	/** Whether the plugin has a class: what came with this release is not tried with the last one, and must not be missing in this one. */
	private boolean has(String type) throws Exception {
		if (fiji.ask("has", type).equals("true")) return true;
		if (desk.jar.equals("new")) throw new Wrong("the class " + type + " in this jar", "it is not there");
		return false;
	}

	/** Dialogs, lines of the Log, ImageJ's windows "Exception" and errors of Java that came since the last call. */
	private List<String> heard() throws Exception {
		List<String> l = new ArrayList<String>();
		for (String s : (fiji.ask("said") + fiji.ask("log")).split("\n")) if (!s.trim().isEmpty()) l.add(s);
		String thrown = fiji.ask("exceptions").trim();
		if (!thrown.isEmpty()) l.add("[Exception] " + thrown);
		String printed = fiji.printed();
		if (printed.contains("edu.abc.berkeley") && (printed.contains("Exception") || printed.contains("Error"))) l.add("printed: " + printed.substring(Math.max(0, printed.indexOf("edu.abc.berkeley") - 400)));
		return l;
	}

	/** Puts the plugin's window where no image covers it: at the lower right. */
	private void window() {
		desk.step("the plugin's window", "it opens", () -> {
			if (!fiji.has(PFV)) fiji.ask("command", PFV);
			Fiji.until("the plugin's window", 30, () -> fiji.has(PFV));
			arrange();
			return "it is there";
		});
	}

	private void arrange() throws Exception {
		Dimension s = Hand.screen();
		fiji.ask("place", PFV, "" + (s.width - 500), "" + (s.height - 310), "490", "230");
	}

	private Rectangle target() throws Exception {
		focus(PFV);
		Rectangle r = fiji.place("bounds", PFV);
		return new Rectangle(r.x + r.width / 2 - 10, r.y + r.height / 2 - 10, 20, 20);
	}

	private void drop(File... f) throws Exception { drop(null, f); }

	private void drop(Runnable atOnce, File... f) throws Exception {
		Rectangle r = target();
		String said = hand.drop(Arrays.asList(f), r.x + 10, r.y + 10, atOnce);
		if (!said.equals("taken")) throw new Wrong("the plugin's window takes what is dropped", said);
	}

	/** Waits for n images more than before, and for the plugin's threads to end; the new ones. */
	private List<Fiji.Image> come(List<Fiji.Image> before, int n) throws Exception {
		Set<String> old = before.stream().map(i -> i.id).collect(Collectors.toSet());
		Fiji.until(n + " new image" + (n == 1 ? "" : "s"), 90, () -> fiji.images().size() >= before.size() + n);
		Fiji.until("the end of the plugin's reading", 60, () -> !busy());
		List<Fiji.Image> l = fiji.images();
		l.removeIf(i -> old.contains(i.id));
		if (l.size() != n) throw new Wrong(n + " new images", l.toString());
		return l;
	}

	private boolean busy() throws Exception { return fiji.ask("alive", "PFV open").equals("true") || fiji.ask("alive", "PFV import").equals("true") || fiji.ask("alive", "PFV save").equals("true"); }

	private Fiji.Image open(File f) throws Exception {
		List<Fiji.Image> before = fiji.images();
		drop(f);
		return come(before, 1).get(0);
	}

	private Fiji.Image again(Fiji.Image i) throws Exception {
		for (Fiji.Image j : fiji.images()) if (j.id.equals(i.id)) return j;
		throw new Wrong("the image \"" + i.title + "\"", "it is gone");
	}

	/** Size, axes and every pixel, and that the screen shows the plane the sliders say. */
	private String check(Fiji.Image i, Pictures p) throws Exception {
		String want = p.width + "x" + p.height + " " + p.channels + "/" + p.slices + "/" + p.frames, is = i.size + " " + i.axes;
		if (!is.equals(want)) throw new Wrong(want, is);
		String pixels = fiji.ask("pixels", i.id, p.toString());
		if (!pixels.equals("right")) throw new Wrong("every pixel of " + i.title + " right", pixels);
		show(i);
		return i + ", every pixel right, " + shows(i, p);
	}

	/** Puts an image's window at the upper left, above the others. */
	private void show(Fiji.Image i) throws Exception {
		if (fiji.has(CONSOLE)) consoleAway();
		fiji.ask("place", "#" + i.id, "10", "110");
		focus("#" + i.id);
	}

	private static final String CONSOLE = "Console";

	/** Today's Fiji opens its Console for the first error message, over the images or not: to the lower left, below them. False if it was there. */
	private boolean consoleAway() throws Exception {
		int y = Hand.screen().height - 200;
		if (Math.abs(fiji.place("bounds", CONSOLE).y - y) < 60) return false; // (a system may shift it a little)
		fiji.ask("place", CONSOLE, "10", "" + y, "400", "130");
		return true;
	}

	private int clicks;

	/** Brings a window before the others and gives it the keyboard, by a click on its title: a Mac takes the first click on another program's window for no more than that. */
	private void focus(String window) throws Exception {
		for (int k = 0; k < 3; k++) {
			fiji.ask("front", window);
			Thread.sleep(200);
			Rectangle r = fiji.place("bounds", window);
			// (never twice in the same place: a double click on a title makes the window as large as the screen. On Windows the
			// buttons take the right 146 pixels and the icon the left 32: of the smallest images' windows, 226 wide, 48 are left.
			// In a narrower one 70 would be the button that puts it away)
			boolean other = clicks++ % 2 == 0;
			int right = Math.min(70, r.width - 146 - 6), left = Math.max(38, right - 22);
			if (Hand.WINDOWS && right < left + 8) throw new Wrong("a window with a title to click on", window + " at " + r + ": too narrow, place it wider");
			hand.click(r.x + (Hand.WINDOWS ? other ? right : left : r.width / 2 + (other ? 20 : -20)), r.y + 12);
			if (Fiji.came(2, () -> fiji.ask("focused", window).equals("true"))) break;
			if (k == 2) desk.note("a window that did not get the keyboard", window + " at " + r);
		}
		Thread.sleep(150);
	}

	/**
	 * Clicks on a part of one of Fiji's windows, again if the click did not get there: a system may keep one that comes while it
	 * changes windows, or for the corner of a window, by which it is made larger. Then nearer to the part's upper right. False
	 * if none got there.
	 */
	private boolean click(Rectangle r) throws Exception {
		for (double part : new double[] { 0.5, 0.75, 0.9 }) {
			int before = Integer.parseInt(fiji.ask("presses")), x = r.x + (int) (r.width * part), y = r.y + (int) (r.height * (1 - part));
			hand.click(x, y);
			if (Fiji.came(2, () -> Integer.parseInt(fiji.ask("presses")) > before)) return true;
			desk.note("a click at " + x + "," + y, "it did not reach Fiji");
		}
		return false;
	}

	/** Reads the picture on the screen until it is that of the image's position; not in 5 s: wrong. */
	private String shows(Fiji.Image i, Pictures p) throws Exception {
		String[] last = { "", "" };
		Fiji.Test right = () -> {
			int[] at = again(i).position();
			last[0] = expected(p, at, i.kind.equals("virtual"));
			Rectangle canvas = fiji.place("canvas", i.id);
			// (a photo of what is not on the screen is black)
			last[1] = canvas.intersects(new Rectangle(Hand.screen())) ? Pictures.read(hand.photo(canvas), p.channels) : "nothing: the window is minimised or off the screen, its image at " + canvas.x + "," + canvas.y;
			return last[0].equals(last[1]);
		};
		if (Fiji.came(5, right)) return "the screen shows it";
		if (fiji.has(CONSOLE) && fiji.place("bounds", CONSOLE).intersects(fiji.place("canvas", i.id)) && consoleAway()) {
			desk.note("Fiji's Console over an image", "moved away from \"" + i.title + "\"");
			focus("#" + i.id);
			if (Fiji.came(5, right)) return "the screen shows it";
		}
		boolean white = white(i);
		if (white) {
			// (brings no paint to a window that is in front already)
			String photo = desk.photo("white or covered");
			fiji.ask("front", "#" + i.id);
			if (Fiji.came(2, right)) throw new Wrong("the screen shows " + last[0] + " (z,t of each channel)", "a covered window: the image came when its window was brought to the front (before that: " + photo + ")");
		}
		if (white) throw painted(i, p, last[0]);
		throw new Wrong("the screen shows " + last[0] + " (z,t of each channel)", last[1]);
	}

	/** Whether nothing but white is where an image belongs: a failure of its own kind, see Desk. */
	private boolean white(Fiji.Image i) throws Exception {
		Rectangle c = fiji.place("canvas", i.id);
		return c.width > 0 && c.height > 0 && c.intersects(new Rectangle(Hand.screen())) && white(hand.photo(c));
	}

	private static boolean white(BufferedImage b) {
		for (int y = 0; y < b.getHeight(); y++) for (int x = 0; x < b.getWidth(); x++) {
			int rgb = b.getRGB(x, y);
			if (Math.min(rgb >> 16 & 255, Math.min(rgb >> 8 & 255, rgb & 255)) < 250) return false;
		}
		return true;
	}

	/** A window in front of the others that is white where its image belongs. */
	private static final class White extends Wrong {
		private static final long serialVersionUID = 1;

		/** Whether all of it, its line of text too, came when Java was asked to paint it again. */
		final boolean came;

		White(String expected, String found, boolean came) { super(expected, found); this.came = came; }
	}

	/** What the rest of a white window shows, and whether its picture comes when Java is asked to paint it again. */
	private White painted(Fiji.Image i, Pictures p, String want) throws Exception {
		String photo = desk.photo("white window");
		Rectangle w = fiji.place("bounds", "#" + i.id), c = fiji.place("canvas", i.id);
		// (the line of text above the picture)
		Rectangle text = new Rectangle(c.x, c.y - 14, Math.min(c.width, w.width - 20), 10);
		StringBuilder b = new StringBuilder("a white window: ").append(white(hand.photo(text)) ? "its line of text is missing too" : "its line of text is there");
		boolean came = false;
		for (String part : new String[] { "canvas", "window" }) {
			fiji.ask("paint", i.id, part);
			came = Fiji.came(3, () -> Pictures.read(hand.photo(fiji.place("canvas", i.id)), p.channels).equals(want) && !white(hand.photo(text)));
			b.append("; after a repaint of the ").append(part).append(came ? " all of it came" : " it is still not whole");
			if (came) break;
		}
		return new White("the screen shows " + want + " (z,t of each channel)", b + " (before that: " + photo + ")", came);
	}

	/** (a virtual stack shows one channel at a time, others all together) */
	private static String expected(Pictures p, int[] at, boolean one) {
		StringBuilder b = new StringBuilder();
		for (int c = 1; c <= p.channels; c++) b.append(c > 1 ? " " : "").append(one && c != at[0] ? "dark" : at[1] + "," + at[2] + (p.edition == 1 ? "'" : ""));
		return b.toString();
	}

	/** Drags the knob of a slider to a value, which the eye sees before the hand lets go; seen is called at every step. */
	private void slide(Fiji.Image i, String axis, int to, int steps, int pause, Runnable seen) throws Exception {
		int[] s = Fiji.numbers(fiji.ask("slider", i.id, axis)); // x y width height value visible minimum maximum
		int arrow = Hand.MAC ? 0 : s[3];
		double unit = (s[2] - 2.0 * arrow) / (s[7] - s[6]);
		int from = (int) (s[0] + arrow + (s[4] - s[6] + s[5] / 2.0) * unit), x = (int) (s[0] + arrow + (to - s[6] + s[5] / 2.0) * unit), y = s[1] + s[3] / 2;
		hand.drag(from, y, x, y, steps, pause, seen, () -> Integer.signum(Fiji.numbers(fiji.ask("slider", i.id, axis))[4] - to));
	}

	/** Plays through time and stops again, by the button beside the slider; Skipped if no click gets there, but ImageJ's own command plays. */
	private String play(Fiji.Image i, Pictures p) throws Exception {
		boolean byMouse = click(fiji.place("play", i.id, "t"));
		if (!byMouse) fiji.ask("command", "Start Animation [\\]");
		Set<String> seen = new TreeSet<String>();
		if (!Fiji.came(10, () -> { seen.add(again(i).at); return seen.size() >= 4; })) throw new Wrong("4 positions within 10 s", seen.toString());
		if (byMouse) click(fiji.place("play", i.id, "t")); else fiji.ask("command", "Start Animation [\\]");
		Fiji.until("the end of play", 5, () -> { String a = again(i).at; Thread.sleep(700); return a.equals(again(i).at); });
		String found = "seen " + seen.size() + " positions, stopped at " + again(i).at + ", " + shows(i, p);
		if (!byMouse) throw new Skipped("not checked by mouse: no click on the button reached Fiji; played by ImageJ's own command: " + found);
		return found;
	}

	private String slid(Fiji.Image i, Pictures p, String axis, int to, int steps, int pause) throws Exception {
		Rectangle canvas = fiji.place("canvas", i.id);
		List<String> seen = new ArrayList<String>();
		int k = "czt".indexOf(axis), was = again(i).position()[k];
		slide(i, axis, to, steps, pause, () -> { BufferedImage b = hand.photo(canvas); seen.add(Pictures.read(b, p.channels)); });
		int[] at = { 0 };
		if (!Fiji.came(5, () -> (at[0] = again(i).position()[k]) == to)) throw new Wrong(axis + " from " + was + " to " + to, axis + " " + at[0]);
		shows(i, p);
		// Every picture on the way is one whole plane, the same in every channel
		Map<String, Integer> bad = new TreeMap<String, Integer>();
		for (String s : seen) if (s.matches(".*(torn|unreadable).*") || !s.contains(",") || !i.kind.equals("virtual") && new HashSet<String>(Arrays.asList(s.split(" "))).size() > 1) bad.merge(s, 1, Integer::sum);
		if (!bad.isEmpty()) throw new Wrong("whole pictures while the slider moves", seen.size() + " photos, of them " + bad);
		return axis + " " + was + " to " + at[0] + ", " + seen.size() + " photos on the way with " + new HashSet<String>(seen).size() + " different planes, all whole";
	}

	/** The place of a window's button to close it. */
	private Rectangle closeButton(String window) throws Exception {
		Rectangle r = fiji.place("bounds", window);
		int bar = Math.max(20, Fiji.numbers(fiji.ask("insets", window))[1]);
		return Hand.MAC ? new Rectangle(r.x + 7, r.y + 7, 14, 14) : new Rectangle(r.x + r.width - (Hand.WINDOWS ? 30 : 20), r.y + (window.equals("#ImageJ") ? 10 : bar / 2 - 5), 10, 10);
	}

	private void press(String window, String button) throws Exception {
		focus(window);
		click(fiji.place("button", window, button));
	}

	/** Writes a file's path in a file dialog, as each system's own takes it, and confirms. */
	private void choose(String title, File f) throws Exception {
		Fiji.until("the file dialog \"" + title + "\"", 20, () -> fiji.has(title));
		Thread.sleep(1200); // (a dialog of the system's says nothing when it is ready for keys)
		String window = Arrays.stream(fiji.ask("windows").split("\n")).filter(w -> w.contains("\t" + title + "\t")).findFirst().get();
		if (window.startsWith("java.awt.FileDialog")) {
			if (Hand.MAC) goTo(title, f);
			else {
				// Linux: a / opens the field for a path
				if (!Hand.WINDOWS) { hand.type("/"); Thread.sleep(1000); hand.type(f.getPath().substring(1)); }
				else hand.type(f.getPath());
				Thread.sleep(500);
				desk.photo("file dialog");
				hand.key(KeyEvent.VK_ENTER);
				for (int k = 0; k < 3 && !Fiji.came(3, () -> !fiji.has(title)); k++) hand.key(KeyEvent.VK_ENTER);
			}
		}
		else {
			hand.click(fiji.place("field", title));
			hand.key(Hand.MAC ? KeyEvent.VK_META : KeyEvent.VK_CONTROL, KeyEvent.VK_A);
			hand.type(f.getPath());
			hand.key(KeyEvent.VK_ENTER);
		}
		Fiji.until("the file dialog \"" + title + "\" closes", 10, () -> !fiji.has(title));
	}

	/**
	 * A Mac's file dialog: Command, Shift and G open its field for a path, and the path is typed once the field is there. (Before,
	 * its first letters are lost; and Command and V paste nothing here, as Java's file dialog has no Edit menu.) The first Enter goes there, the next closes the dialog.
	 * macOS 26 does not always say that the field is there, and once lost the letter after the first slash: a dialog that stays has its path typed again.
	 */
	private void goTo(String title, File f) throws Exception {
		for (int k = 0; k < 3; k++) {
			hand.key(KeyEvent.VK_META, KeyEvent.VK_SHIFT, KeyEvent.VK_G);
			String field = Fiji.came(6, () -> MacQuestion.sheets(fiji.ask("pid")) > 0) ? "" : ", its field for a path not seen";
			Thread.sleep(1500);
			hand.type(f.getPath());
			Thread.sleep(1200);
			desk.photo("file dialog" + field);
			hand.key(KeyEvent.VK_ENTER);
			if (!field.isEmpty()) {
				for (int n = 0; n < 3 && !Fiji.came(3, () -> !fiji.has(title)); n++) hand.key(KeyEvent.VK_ENTER);
				if (Fiji.came(3, () -> !fiji.has(title))) return;
				if (k < 2) for (int n = 0; n <= f.getPath().length(); n++) hand.key(KeyEvent.VK_BACK_SPACE);
				continue;
			}
			if (Fiji.came(4, () -> !fiji.has(title) || MacQuestion.sheets(fiji.ask("pid")) == 0)) break;
			hand.key(KeyEvent.VK_ESCAPE); // (closes the field only)
			Thread.sleep(700);
		}
		for (int k = 0; k < 3 && !Fiji.came(3, () -> !fiji.has(title)); k++) hand.key(KeyEvent.VK_ENTER);
	}

	private File file(String name) { return new File(desk.files, name); }

	private File tiff(String name, Pictures p) throws Exception {
		File f = file(name);
		if (!f.exists()) p.tiff(f);
		return f;
	}

	/** Quits as a user does, and looks at what is left in the temporary folder. */
	private void quit(String when) {
		desk.step("Fiji quits " + when, "Fiji ends within 15 s with exit value 0, and the plugin leaves nothing in the temporary folder" + (Hand.WINDOWS ? " but its libraries" : ""), () -> {
			focus("#ImageJ");
			return leave(closeButton("#ImageJ"));
		});
		if (fiji.process.isAlive()) fiji.kill();
	}

	private String leave(Rectangle close) throws Exception {
		if (Hand.MAC) hand.key(KeyEvent.VK_META, KeyEvent.VK_Q); else hand.click(close);
		double s = fiji.ended(15);
		if (s < 0) throw new Wrong("Fiji ends within 15 s", "it still runs");
		// (a crash ends Fiji too)
		if (fiji.crash() != null) throw new Wrong("Fiji ends without a crash", fiji.crash() + ", " + fiji.exit());
		if (fiji.process.exitValue() != 0) throw new Wrong("exit value 0", fiji.exit());
		return String.format(Locale.ROOT, "ended after %.1f s, %s, %s", s, fiji.exit(), left());
	}

	/** The plugin's files in Fiji's temporary folder; wrong if there are any that must not be. Windows does not delete libraries in use. */
	private String left() throws Exception {
		List<String> l;
		try (Stream<Path> w = Files.walk(fiji.tmp.toPath())) { l = w.filter(Files::isRegularFile).map(p -> fiji.tmp.toPath().relativize(p).toString()).filter(p -> p.matches("(?i).*(cpp(Tiff|Zarr)|Parallel(Read|Write)C|start-up|libgomp).*")).collect(Collectors.toList()); }
		List<String> bad = l.stream().filter(p -> !Hand.WINDOWS || !p.endsWith(".dll")).collect(Collectors.toList());
		if (!bad.isEmpty()) throw new Wrong("nothing of the plugin's in the temporary folder", bad.toString());
		return l.isEmpty() ? "nothing left in the temporary folder" : l.size() + " libraries left in the temporary folder";
	}

	// ---- the groups ----

	private void mouse() throws Exception {
		File hyper = tiff("hyper.tif", HYPER), stack = tiff("stack.tif", STACK), time = tiff("time.tif", TIME), big = tiff("big.tif", BIG), zarr = file("named.zarr"), folder = file("series");
		if (!zarr.exists()) ZARR.zarr(zarr);
		if (!folder.exists()) FOLDER.folder(folder);
		if (!start("")) return;
		desk.step("the menu entry", "Plugins > " + PFV + " opens the plugin's window, and Fiji says nothing", () -> {
			MenuByHand menu = new MenuByHand(desk, fiji);
			String how = menu.choose("Plugins", PFV);
			if (Hand.MAC && !Fiji.came(8, () -> fiji.has(PFV))) {
				hand.key(KeyEvent.VK_ESCAPE);
				hand.key(KeyEvent.VK_ESCAPE);
				how += "; that opened nothing, so chosen by the Mac's System Events" + menu.byTheSystem("Plugins", PFV);
			}
			String did = how;
			if (!Fiji.came(30, () -> fiji.has(PFV))) throw new Wrong("the plugin's window within 30 s", "it did not come (" + did + ")");
			Thread.sleep(1500);
			List<String> h = heard();
			if (!h.isEmpty()) throw new Wrong("no message", h.toString());
			return how;
		});
		hand.key(KeyEvent.VK_ESCAPE);
		window();
		step("a TIFF dropped", "hyper.tif as it was written", null, () -> check(open(hyper), HYPER));
		step("sliders", "each moves, and every picture on the way is a whole one", null, () -> {
			Fiji.Image i = open(hyper);
			show(i);
			return slid(i, HYPER, "z", 15, 8, 0) + "; " + slid(i, HYPER, "z", 3, 40, 25) + "; " + slid(i, HYPER, "t", 4, 15, 10) + "; " + slid(i, HYPER, "t", 1, 5, 0) + "; " + slid(i, HYPER, "c", 3, 10, 10);
		});
		step("wheel", "3 steps move a stack by 3 slices, and 2 a hyperstack by 2 channels", null, () -> {
			Fiji.Image i = open(stack);
			show(i);
			hand.moveTo(170, 250);
			hand.wheel(3);
			int[] z = { 0 };
			if (!Fiji.came(5, () -> (z[0] = again(i).position()[1]) == 4)) throw new Wrong("slice 4", "slice " + z[0]);
			shows(i, STACK);
			hand.wheel(-2);
			if (!Fiji.came(5, () -> (z[0] = again(i).position()[1]) == 2)) throw new Wrong("slice 2 after 2 back", "slice " + z[0]);
			shows(i, STACK);
			Fiji.Image h = open(hyper);
			show(h);
			hand.moveTo(170, 250);
			hand.wheel(2);
			if (!Fiji.came(5, () -> again(h).at.equals("3/1/1"))) throw new Wrong("channel 3", again(h).at);
			return "slices 1 to 4 to 2, channel 1 to 3, " + shows(h, HYPER);
		});
		step("play", "the picture moves until play is pressed again", null, () -> {
			Fiji.Image i = open(hyper);
			show(i);
			return play(i, HYPER);
		});
		step("several files at once", "three images", null, () -> {
			List<Fiji.Image> before = fiji.images();
			drop(stack, zarr, time);
			StringBuilder b = new StringBuilder();
			for (Fiji.Image i : come(before, 3)) b.append(check(i, i.title.startsWith("stack") ? STACK : i.title.startsWith("time") ? TIME : ZARR)).append("; ");
			return b.toString();
		});
		step("a folder dropped", "a dialog, and after OK its 16 files as one stack", "\\[Import Image Sequence\\].*", () -> {
			List<Fiji.Image> before = fiji.images();
			drop(folder);
			Fiji.until("the dialog \"Import Image Sequence\"", 30, () -> fiji.has("Import Image Sequence"));
			letItShow(300);
			click(fiji.place("button", "Import Image Sequence", "OK"));
			return check(come(before, 1).get(0), FOLDER);
		});
		step("a Zarr folder dropped", "named.zarr as it was written", null, () -> check(open(zarr), ZARR));
		step("Import from Text List", "its three images, in its order", null, () -> {
			File list = file("list.txt");
			Pictures.text(list, time.getPath() + "\n" + zarr.getPath() + "\n" + stack.getPath() + "\n");
			List<Fiji.Image> before = fiji.images();
			press(PFV, "Import from Text List");
			choose("Select a file", list);
			List<Fiji.Image> l = come(before, 3);
			String order = l.stream().map(i -> i.title).collect(Collectors.joining(", "));
			if (!order.startsWith("time") || !order.contains(", named") || !order.contains(", stack") || order.indexOf("named") > order.indexOf("stack")) throw new Wrong("time.tif, named.zarr, stack.tif", order);
			return order + "; " + check(l.get(0), TIME) + "; " + check(l.get(1), ZARR) + "; " + check(l.get(2), STACK);
		});
		for (String kind : new String[] { "Tiff", "Zarr" }) step("Save as " + kind, "the file, which opens again as the same image", "^\\[Save", () -> {
			File to = file("saved_" + desk.jar + (kind.equals("Tiff") ? ".tif" : ".zarr"));
			delete(to);
			Fiji.Image i = open(hyper);
			show(i);
			Rectangle c = fiji.place("canvas", i.id);
			hand.click(c.x + 5, c.y - 6);  // (the user's choice of the current image; above the picture, where a click selects nothing)
			press(PFV, "Save as " + kind);
			choose(kind.equals("Tiff") ? "Save" : "Save as Zarr", to);
			Fiji.until("the file", 60, () -> to.exists() && !busy());
			String[] beside = desk.files.list((d, n) -> n.startsWith(to.getName()) && !n.equals(to.getName()) || n.startsWith("."));
			if (beside.length > 0) throw new Wrong("nothing left beside the file", Arrays.toString(beside));
			fiji.ask("close");
			Fiji.Image j = open(to);
			String found = check(j, HYPER);
			if (kind.equals("Tiff") && !fiji.ask("scale", j.id).contains("0.5")) throw new Wrong("the pixel size 0.5 um", fiji.ask("scale", j.id));
			return found;
		});
		step("an image closed while another loads", "the other opens, right", null, () -> {
			Fiji.Image i = open(stack);
			show(i);
			Rectangle close = closeButton("#" + i.id);
			List<Fiji.Image> before = fiji.images();
			String when = dropAndClick(big, close);
			Fiji.until("the first image closed", 10, () -> fiji.images().stream().noneMatch(x -> x.id.equals(i.id)));
			before.clear();
			return when + "; " + pixels(come(before, 1).get(0), BIG);
		});
		step("the plugin's window closed while an image loads", "the image opens, right", null, () -> {
			Rectangle close = closeButton(PFV);
			List<Fiji.Image> before = fiji.images();
			String when = dropAndClick(big, close);
			Fiji.until("the plugin's window closed", 10, () -> !fiji.has(PFV));
			return when + "; " + pixels(come(before, 1).get(0), BIG);
		});
		window();
		step("after it all", "a TIFF opens as before", null, () -> check(open(hyper), HYPER));
		quit("later");
	}

	/** Drops a file, and clicks somewhere the next moment; whether the plugin was still reading then. */
	private String dropAndClick(File f, Rectangle where) throws Exception {
		String[] when = { "" };
		drop(() -> {
			try { Fiji.came(1, () -> busy()); hand.click(where); when[0] = busy() ? "closed while it was read" : LATE; }
			catch (Exception e) { when[0] = e.toString(); }
		}, f);
		if (!when[0].startsWith("closed")) throw new Wrong("a click the moment the reading begins", when[0]);
		return when[0];
	}

	private String pixels(Fiji.Image i, Pictures p) throws Exception {
		String s = fiji.ask("pixels", i.id, p.toString());
		if (!s.equals("right")) throw new Wrong("every pixel of " + i.title + " right", s);
		return i + ", every pixel right";
	}

	/** Fiji quit while the plugin gets ready, at three moments of it. */
	private void quitNow() throws Exception {
		boolean ended = false;
		for (int wait : new int[] { 0, 100, 300 }) {
			ended = start("" + wait);
			if (!ended) continue;
			desk.step("Fiji quits " + (wait == 0 ? "the moment" : wait + " ms after") + " the plugin's window is there", "Fiji ends within 15 s with exit value 0, and the plugin leaves nothing in the temporary folder" + (Hand.WINDOWS ? " but its libraries" : ""), () -> {
				focus("#ImageJ");
				Rectangle close = closeButton("#ImageJ");
				fiji.ask("command", PFV);
				Fiji.until("the plugin's window", 30, () -> fiji.has(PFV));
				Thread.sleep(wait);
				String start = fiji.ask("alive", "PFV start-up").equals("true") ? "the start-up thread at work; " : "the start-up thread done; ";
				return start + leave(close);
			});
			if (fiji.process.isAlive()) fiji.kill();
		}
		if (!Hand.WINDOWS || !ended) return;
		// Windows keeps libraries in use: the next start, more than five minutes later, removes them
		File[] l = fiji.tmp.listFiles((d, n) -> n.startsWith("nativelib-loader"));
		if (l == null || l.length == 0) return;
		for (File f : l) {
			for (File g : f.listFiles()) g.setLastModified(System.currentTimeMillis() - 3_600_000);
			f.setLastModified(System.currentTimeMillis() - 3_600_000);
		}
		if (!start("300")) return; // (the same temporary folder)
		desk.step("the libraries left are removed by the next start", "the old folders are gone", () -> {
			fiji.ask("command", PFV);
			Fiji.until("the old folders gone", 30, () -> Arrays.stream(l).noneMatch(File::exists));
			return l.length + " gone";
		});
		quit("again");
	}

	private void replaced() throws Exception {
		if (!start("")) return;
		fiji.ask("set", "pfv.forceVirtual", "true");
		window();
		step("a virtual stack", "hyper.tif opens virtually, (V) in its title, and its sliders move it", null, () -> {
			Fiji.Image i = open(tiff("hyper.tif", HYPER));
			if (!i.kind.equals("virtual") || !i.windowTitle.contains("(V)")) throw new Wrong("a virtual stack, its title with (V)", i + ", \"" + i.windowTitle + "\"");
			show(i);
			return shows(i, HYPER) + "; " + slid(i, HYPER, "z", 15, 30, 15) + "; " + slid(i, HYPER, "t", 5, 10, 15);
		});
		for (boolean inPlace : new boolean[] { true, false }) step("the file " + (inPlace ? "saved over" : "replaced") + " while open", "a message that it has changed; dropped again, the new image opens", "has changed since", () -> {
			File f = file("victim.tif"), g = file("next.tif");
			HYPER.tiff(f);
			OTHER.tiff(g);
			Fiji.Image i = open(f);
			show(i);
			change(() -> {
				if (inPlace) Files.write(f.toPath(), Files.readAllBytes(g.toPath()));
				else Files.move(g.toPath(), f.toPath(), StandardCopyOption.REPLACE_EXISTING);
				return "";
			});
			String m = message(i, "has changed since");
			return m + "; dropped again: " + check(open(f), OTHER);
		});
		step("the file renamed while open", "a message that it was moved, renamed or deleted", "moved, renamed or deleted", () -> {
			File f = file("victim.tif"), g = file("renamed.tif");
			Files.deleteIfExists(g.toPath());
			HYPER.tiff(f);
			Fiji.Image i = open(f);
			show(i);
			change(() -> Files.move(f.toPath(), g.toPath()).toString());
			return message(i, "moved, renamed or deleted");
		});
		step("after it all", "a TIFF opens as before", null, () -> check(open(tiff("hyper.tif", HYPER)), HYPER));
		quit("later");
	}

	/** Changes an open file. Windows refuses that while somebody reads it: refused for 10 s, the plugin keeps the file locked. */
	private static void change(Desk.Step s) throws Exception {
		for (int k = 0; ; k++) try { s.run(); return; }
			catch (java.io.IOException e) {
				if (!Hand.WINDOWS) throw e;
				if (k == 20) throw new Wrong("Windows lets the open file be changed within 10 s", e.toString());
				Thread.sleep(500);
			}
	}

	/** So long before a dialog is answered. (macOS: Java itself crashes, in its drawing thread, if a dialog of ImageJ's is closed as soon as it shows) */
	private static void letItShow(int ms) throws InterruptedException {
		Thread.sleep(Hand.MAC ? 800 : ms);
	}

	/** Moves the time slider to the end, and answers the message that must come with a click on OK. */
	private String message(Fiji.Image i, String about) throws Exception {
		slide(i, "t", HYPER.frames, 10, 10, null);
		Fiji.until("the message", 15, () -> fiji.ask("windows").matches("(?s).*Dialog\\t" + PFV + "\\t.*"));
		letItShow(400);
		String said = fiji.ask("said").trim();
		if (!said.contains(about)) throw new Wrong("a message with \"" + about + "\"", said);
		click(fiji.place("button", "?" + PFV, "OK"));
		Fiji.until("the message closed by its OK", 10, () -> !fiji.ask("windows").matches("(?s).*Dialog\\t" + PFV + "\\t.*"));
		return said.replaceAll("^\\[[^]]*\\] ", "").replaceAll(" / .*", "");
	}

	/** A drag from the system's own file manager. */
	private void manager() throws Exception {
		if (!Hand.WINDOWS && !Hand.MAC) { desk.step("a drag from the file manager", "", () -> { throw new Skipped("no file manager here"); }); return; }
		File alone = file("alone");
		Files.createDirectories(alone.toPath());
		File f = new File(alone, "hyper.tif");
		if (!f.exists()) HYPER.tiff(f);
		if (!start("")) return;
		window();
		step("a TIFF dragged from " + (Hand.MAC ? "Finder" : "Explorer"), "hyper.tif as it was written", null, () -> {
			List<Fiji.Image> before = fiji.images();
			Rectangle to = target();
			Rectangle icon = FileManager.show(alone, f.getName());
			desk.photo("file manager");
			if (!Hand.MAC) to = target(); // (on a Mac Finder stays in front: a press on a window behind only brings it forward)
			hand.drag(icon.x + icon.width / 2, icon.y + icon.height / 2, to.x + 10, to.y + 10, 80, 15, null, null);
			Fiji.Image i = come(before, 1).get(0);
			FileManager.close(); // (on a Mac it lies over the image)
			return check(i, HYPER);
		});
		quit("later");
	}

	/** An image of 1 GB that shows its first plane at once, and is used, played and closed while it is read; and the same file without that setting. */
	private void firstPlane() throws Exception {
		if (!start("")) return;
		boolean[] there = { false };
		desk.step("the class for the first plane at once", "it is in this jar", () -> {
			there[0] = has("Opening");
			if (!there[0]) throw new Skipped("not in this jar");
			return "it is";
		});
		if (!there[0]) { fiji.kill(); return; }
		File tiff = tiff("long.tif", LONG), zarr = file("long.zarr");
		if (!zarr.exists()) LONG.zarr(zarr);
		window();
		String box = "Show the first plane while the rest is read";
		step("the setting on", "a click on its box in the plugin's window sets it", null, () -> set(box, true));
		for (File f : new File[] { tiff, zarr }) {
			String name = f == tiff ? "a TIFF of 1.1 GB" : "a Zarr of 1.1 GB";
			step(name + ", used while it is read", "its first plane at once, then every slider, wheel and play, each picture a whole one; read to its end, every pixel as written", null, () -> {
				Fiji.Image i = held(f);
				String found = shows(i, LONG) + "; " + slid(i, LONG, "z", 45, 10, 0) + "; " + slid(i, LONG, "z", 7, 40, 25) + "; " + slid(i, LONG, "t", 20, 15, 10) + "; " + slid(i, LONG, "c", 2, 6, 10);
				hand.moveTo(170, 250);
				hand.wheel(-1);
				if (!Fiji.came(5, () -> again(i).position()[0] == 1)) throw new Wrong("channel 1 by the wheel", again(i).at);
				found += "; the wheel to channel 1, " + shows(i, LONG);
				if (fiji.ask("reading", i.id).equals("false")) throw new Wrong("the image is still being read", "it is not");
				return found + "; read to its end: " + whole(i);
			});
			step(name + ", played while it is read", "play goes through time and stops; read to its end, every pixel as written", null, () -> {
				Fiji.Image i = held(f);
				String found = play(i, LONG);
				return found + "; read to its end: " + whole(i);
			});
			step(name + ", closed while it is read", "it closes at once, the read ends, and it opens again", null, () -> {
				Fiji.Image i = held(f);
				Rectangle close = closeButton("#" + i.id);
				hand.click(close);
				Fiji.until("the image closed", 10, () -> fiji.images().isEmpty());
				fiji.ask("go");
				Fiji.until("the end of the read", 60, () -> !busy());
				if (!fiji.images().isEmpty()) throw new Wrong("no image", fiji.images().toString());
				return "closed; again, without a halt: " + check(open(f), LONG);
			});
		}
		step("the setting off", "a click on its box takes it back", null, () -> set(box, false));
		for (File f : new File[] { tiff, zarr }) step((f == tiff ? "a TIFF" : "a Zarr") + " of 1.1 GB without the setting", "it opens once it is read, every pixel as written", null, () -> {
			boolean[] early = { false };
			List<Fiji.Image> before = fiji.images();
			drop(f);
			Fiji.until("the image", 90, () -> { for (Fiji.Image x : fiji.images()) early[0] |= x.kind.equals("being read"); return fiji.images().size() > before.size(); });
			if (early[0]) throw new Wrong("no image before it is read", "one that is being read");
			Fiji.Image i = come(before, 1).get(0);
			return check(i, LONG) + "; " + slid(i, LONG, "z", 45, 10, 0) + "; " + slid(i, LONG, "t", 20, 15, 10);
		});
		quit("later");
		// (2 GB that no other group needs)
		delete(tiff);
		delete(zarr);
	}

	private String set(String box, boolean on) throws Exception {
		press(PFV, box);
		Fiji.until("the preference " + on, 5, () -> fiji.ask("preference", "pfv.firstPlane").equals(on ? "true" : "false"));
		return "pfv.firstPlane is " + on;
	}

	/** Drops a file whose read is held after its first plane; its image, being read. */
	private Fiji.Image held(File f) throws Exception {
		List<Fiji.Image> before = fiji.images();
		fiji.ask("hold");
		drop(f);
		Fiji.until("the image before it is read", 30, () -> fiji.images().size() > before.size());
		Fiji.Image i = fiji.images().get(before.size());
		if (!i.kind.equals("being read")) throw new Wrong("an image that is being read", i.toString());
		Fiji.until("\"loading\" in the window's title", 5, () -> again(i).windowTitle.contains("(loading"));
		show(i);
		return i;
	}

	/** Lets the read go on, and looks at the whole image where it stands. */
	private String whole(Fiji.Image i) throws Exception {
		fiji.ask("go");
		Fiji.until("the end of the read", 90, () -> fiji.ask("reading", i.id).equals("false") && !busy());
		Fiji.until("the window's title without \"loading\"", 5, () -> !again(i).windowTitle.contains("(loading"));
		return check(again(i), LONG);
	}

	/** Thirty files dropped at once: TIFFs and Zarrs, told apart by their numbers of slices; and one that cannot be opened among others. */
	private void together() throws Exception {
		File[] f = new File[30];
		Pictures[] p = new Pictures[30];
		for (int k = 0; k < 30; k++) {
			p[k] = new Pictures(200, 150, 1, k + 2, 1, 0);
			f[k] = file(String.format(k % 4 == 3 ? "drop_%02d.zarr" : "drop_%02d.tif", k));
			if (!f[k].exists()) { if (k % 4 == 3) p[k].zarr(f[k]); else p[k].tiff(f[k]); }
		}
		if (!start("")) return;
		window();
		String[] order = { "" };
		step("30 files dropped at once", "30 images, every pixel of each as written", null, () -> {
			List<Fiji.Image> before = fiji.images();
			drop(f);
			List<Fiji.Image> l = come(before, 30);
			order[0] = l.stream().map(i -> i.title.replaceAll("\\D", "")).collect(Collectors.joining(" "));
			for (int k = 0; k < 30; k++) {
				String name = f[k].getName();
				Optional<Fiji.Image> i = l.stream().filter(x -> x.title.startsWith(name.substring(0, 7))).findFirst();
				if (!i.isPresent()) throw new Wrong(name, "not among " + l);
				if (k == 0 || k == 3 || k == 29) check(i.get(), p[k]);
				else {
					String is = fiji.ask("pixels", i.get().id, p[k].toString());
					if (!is.equals("right")) throw new Wrong("every pixel of " + name + " right", is);
				}
			}
			return "all right, in the order " + order[0];
		});
		String in = java.util.stream.IntStream.range(0, 30).mapToObj(k -> String.format("%02d", k)).collect(Collectors.joining(" "));
		desk.step("the order of the 30", "as dropped, but for at most 3 that took long to read: " + in, () -> {
			if (!has("Dropped")) throw new Skipped("not in this jar, which opens each as it comes: " + order[0]);
			// (the longest run of them that is in order)
			int[] n = Arrays.stream(order[0].split(" ")).mapToInt(Integer::parseInt).toArray(), run = new int[n.length];
			for (int i = 0; i < n.length; i++) { run[i] = 1; for (int j = 0; j < i; j++) if (n[j] < n[i]) run[i] = Math.max(run[i], run[j] + 1); }
			if (Arrays.stream(run).max().getAsInt() < 27) throw new Wrong("at least 27 in order", order[0]);
			return order[0];
		});
		step("one of five that is no image", "the other four, and one message about it", "cannot be opened as a TIFF", () -> {
			File bad = file("drop_bad.tif");
			Pictures.text(bad, "this is no TIFF");
			List<Fiji.Image> before = fiji.images();
			drop(f[0], f[1], bad, f[3], f[4]);
			Fiji.until("four images", 60, () -> fiji.images().size() >= before.size() + 4);
			Fiji.until("the message", 15, () -> fiji.ask("windows").matches("(?s).*Dialog\\t" + PFV + "\\t.*"));
			letItShow(400);
			click(fiji.place("button", "?" + PFV, "OK"));
			List<Fiji.Image> l = come(before, 4);
			String known = "";
			for (int k : new int[] { 0, 1, 3, 4 }) {
				String name = f[k].getName();
				try { check(l.stream().filter(x -> x.title.startsWith(name.substring(0, 7))).findFirst().orElseThrow(() -> new Wrong(name, l.toString())), p[k]); }
				catch (White w) {
					// (known of a Mac only, see Desk: one window of the four, its pixels right, as check has looked at them before)
					if (!Hand.MAC || !w.came || !known.isEmpty()) throw w;
					known = KNOWN + ": " + name + ", " + w.getMessage();
				}
			}
			return known.isEmpty() ? l.size() + " images, all right, and a message" : known + "; the other three right, and a message";
		});
		menuBar(f, p);
		quit("later");
	}

	/**
	 * A Mac has one menu bar, at the top of the screen, and ImageJ moves its own to the window in front: whether it is there too
	 * while one of eight dropped files takes long, as one on a slow network drive does. The fifth is held here until the eyes
	 * have looked. Three times, as it could be there by chance.
	 */
	private void menuBar(File[] f, Pictures[] p) {
		step("the menu bar while the fifth of eight is awaited", "ImageJ's menu bar on the image in front, while it is awaited and afterwards; then all eight, every pixel as written", null, () -> {
			// (DESK_AS_MAC: ImageJ elsewhere told that this is a Mac, to try this step; it then moves its bar as there)
			boolean as = System.getenv("DESK_AS_MAC") != null;
			if (!Hand.MAC && !as) throw new Skipped("only a Mac has one menu bar for all windows");
			if (!has("Dropped")) throw new Skipped("not in this jar, which reads each file on a thread of its own");
			if (as) fiji.ask("as on a Mac");
			String found = "";
			for (int round = 1; round <= 3; round++) {
				fiji.ask("close");
				Fiji.until("no image", 10, () -> fiji.images().isEmpty());
				fiji.ask("hold file", "4");
				try {
					drop(Arrays.copyOf(f, 8));
					// (with one reader the three after it wait too)
					Fiji.until("the four images before it", 60, () -> fiji.images().size() >= 4);
					for (int n = 0, now; (now = fiji.images().size()) != n; n = now) Thread.sleep(1500);
					List<Fiji.Image> l = fiji.images();
					if (l.size() > 7) throw new Wrong("the fifth awaited", l.toString());
					found += (round > 1 ? "; " : "") + l.size() + " open: " + bar(l, "while the fifth is awaited");
				}
				finally { fiji.ask("go"); }
				List<Fiji.Image> l = come(Collections.emptyList(), 8);
				found += ", then " + bar(l, "after all eight came");
				for (int k = 0; k < 8; k++) {
					String name = f[k].getName();
					Fiji.Image i = l.stream().filter(x -> x.title.startsWith(name.substring(0, 7))).findFirst().orElseThrow(() -> new Wrong(name, "not among " + l));
					String is = fiji.ask("pixels", i.id, p[k].toString());
					if (!is.equals("right")) throw new Wrong("every pixel of " + name + " right", is);
				}
			}
			return found;
		});
	}

	/** That ImageJ's menu bar is on the image in front, by ImageJ itself; if another program is in front, as after a drag from it, the newest image is clicked on first, once. */
	private String bar(List<Fiji.Image> l, String when) throws Exception {
		String[] is = { "" };
		Fiji.Test image = () -> (is[0] = fiji.ask("menu bar")).startsWith("image\t");
		String how = "";
		if (!Fiji.came(1, image)) {
			how = " (after a click on it; before that in front: " + is[0].split("\t")[0] + ")";
			Rectangle r = fiji.place("bounds", "#" + l.get(l.size() - 1).id);
			hand.click(r.x + r.width / 2 - 20, r.y + 12);
			Fiji.until("an image in front", 5, image);
		}
		boolean there = Fiji.came(2, () -> (is[0] = fiji.ask("menu bar")).startsWith("image\ttrue"));
		String[] s = is[0].split("\t", -1);
		String all = s[2] + how + (Hand.MAC ? ", on the screen: " + screenBar() : "");
		if (Hand.MAC || !there) desk.photo("menu bar " + when); // (now: that of a failed step comes when the fifth is no longer held)
		if (!there && !s[4].equals("true")) throw new Wrong("ImageJ moves its menu bar to the window in front " + when, "its setting for that is off (ImageJ turns it off when a move takes over 2 s): this says nothing of the plugin");
		if (!there) throw new Wrong("ImageJ's menu bar on the image in front " + when, l.size() + " images open, none on " + all + "; ImageJ has it on: " + (s[3].isEmpty() ? "no window" : s[3]));
		return "the bar on " + all;
	}

	/** The menus at the top of a Mac's screen for Fiji, by its System Events: told beside the result, which goes by ImageJ. */
	private String screenBar() {
		try {
			return MenuByHand.run("osascript", "-e", "tell application \"System Events\" to get name of every menu bar item of menu bar 1 of (first process whose unix id is " + fiji.ask("pid") + ")");
		}
		catch (Exception e) { return "not told (" + (e instanceof Wrong ? ((Wrong) e).found : e.toString()) + ")"; }
	}

	/** What times() measured: for each jar and each case the calls, as seconds until the first window, the last one and the end of all reading; the first of each start apart. */
	private static final Map<String, Map<String, List<double[]>>> FIRST = new TreeMap<>(), LATER = new TreeMap<>();

	/**
	 * How long a user waits, with this jar and the last release's: from the drop to the first window and to the last. Only told, never
	 * wrong for being slow. Desk starts each jar twice: this one, the last release's twice, this one. The machine is shared: a small
	 * difference means nothing.
	 */
	private void times() throws Exception {
		Pictures small = new Pictures(256, 256, 1, 10, 1, 0);
		// (GitHub's virtual Macs can lose their window system, and the job with it, while so many windows open: it crashes in Apple's
		// graphics driver for virtual machines, with every version of the plugin. The fewer windows, the rarer; not known of a real Mac)
		File[] f = new File[Hand.MAC ? 60 : 200];
		for (int k = 0; k < f.length; k++) f[k] = tiff(String.format("many_%03d.tif", k), small);
		File tiff = tiff("long.tif", LONG), zarr = file("long.zarr");
		if (!zarr.exists()) LONG.zarr(zarr);
		if (!start("" + desk.turn)) return;
		window();
		String box = "Show the first plane while the rest is read";
		boolean early = has("Opening");
		if (early) step("the setting off", "first planes are not shown early", null, () -> fiji.ask("preference", "pfv.firstPlane").equals("true") ? set(box, false) : "it is off");
		rounds("20 TIFFs of 1.3 MB dropped together", 20, 5, Arrays.copyOf(f, 20));
		rounds(f.length + " TIFFs of 1.3 MB dropped together", f.length, 1, f);
		for (int on = 0; on < (early ? 2 : 1); on++) {
			if (on == 1) step("the setting on", "a click on its box sets it", null, () -> set(box, true));
			for (File x : new File[] { tiff, zarr }) rounds((x == tiff ? "a TIFF" : "a Zarr") + " of 1.1 GB, first plane " + (on == 1 ? "on" : "off"), 1, 3, x);
			if (on == 1) step("the setting off again", "a click on its box takes it back", null, () -> set(box, false));
		}
		quit("later");
	}

	/** Drops the files that often; the first of several calls is kept apart. */
	private void rounds(String name, int n, int calls, File... f) {
		step(name, n + " image" + (n == 1 ? "" : "s") + "; seconds", null, () -> {
			List<double[]> all = new ArrayList<>();
			for (int k = 0; k < calls; k++) {
				double[] s = timed(n, f);
				all.add(s);
				(calls > 1 && k == 0 ? FIRST : LATER).computeIfAbsent(desk.jar, x -> new LinkedHashMap<>()).computeIfAbsent(name, x -> new ArrayList<>()).add(s);
			}
			return told(n, all, false) + (calls > 1 ? " s, the first call of this start first" : " s");
		});
	}

	private static String told(int n, List<double[]> calls, boolean median) {
		StringBuilder b = new StringBuilder();
		for (int what = 0; what < 3; what++) {
			if (n == 1 && what == 1) continue;
			b.append(what == 0 ? n == 1 ? "window after " : "first window after " : what == 1 ? "; last window after " : "; all read after ");
			int w = what;
			double[] s = calls.stream().mapToDouble(c -> c[w]).toArray();
			if (median) {
				Arrays.sort(s);
				b.append(String.format(Locale.ROOT, "%.2f (%.2f to %.2f)", (s[(s.length - 1) / 2] + s[s.length / 2]) / 2, s[0], s[s.length - 1]));
			}
			else b.append(Arrays.stream(s).mapToObj(x -> String.format(Locale.ROOT, "%.2f", x)).collect(Collectors.joining(", ")));
		}
		return b.toString();
	}

	/** The medians of both starts of each jar, for the table. */
	static void medians(Desk desk) {
		for (String jar : LATER.keySet()) LATER.get(jar).forEach((name, calls) -> {
			desk.jar = jar;
			int n = name.matches("\\d+ .*") ? Integer.parseInt(name.substring(0, name.indexOf(' '))) : 1;
			List<double[]> first = FIRST.getOrDefault(jar, Collections.emptyMap()).get(name);
			desk.row(name + ", medians", "ok", "seconds from the drop", "median (least to most) of " + calls.size() + ": " + told(n, calls, true) + " s" + (first == null ? "" : "; the first call of each start: " + told(n, first, false) + " s"), 0, "");
		});
	}

	/** Drops files that make n images, and closes them again: seconds until the first window, the last one, and the end of all reading. */
	private double[] timed(int n, File... f) throws Exception {
		long[] at = { 0, 0 };
		fiji.ask("forget opened");
		drop(() -> at[0] = System.currentTimeMillis(), f);
		Fiji.until(n + " windows", 150, () -> fiji.ask("opened").split(" ").length >= n && !fiji.ask("opened").isEmpty());
		Fiji.until("the end of the reading", 90, () -> { boolean end = fiji.ask("being read").equals("false") && !busy(); at[1] = System.currentTimeMillis(); return end; });
		long[] t = Arrays.stream(fiji.ask("opened").trim().split(" ")).mapToLong(Long::parseLong).sorted().toArray();
		if (t.length != n) throw new Wrong(n + " images", t.length + "");
		// (a few at a time: 200 at once could keep Fiji from answering)
		Fiji.until("all images closed", 60, () -> fiji.ask("close some").equals("0"));
		return new double[] { (t[0] - at[0]) / 1e3, (t[n - 1] - at[0]) / 1e3, (Math.max(at[1], t[n - 1]) - at[0]) / 1e3 };
	}

	/** The arrow keys and Play over the files of a folder's virtual stack that are gone or damaged since it was opened: an empty slice each, and the others as they are. */
	private void arrows() throws Exception {
		Pictures p = new Pictures(260, 180, 1, 60, 1, 0);
		if (!start("")) return;
		window();
		String none = "\\[(Import Image Sequence|" + PFV + "\\] .*(cannot be read|The window shows an empty plane))|plane_0(39|49)\\.tif";
		step("the right arrow to a file that is gone", "an empty slice with the file's name, one message and one line in the Log; then the next slice, and back", none, () -> {
			Fiji.Image i = holed(p, false);
			near(i, p, 39);
			String said = arrow(i, p, KeyEvent.VK_RIGHT, 40, "empty with a text", true);
			arrow(i, p, KeyEvent.VK_RIGHT, 41, "41", false);
			arrow(i, p, KeyEvent.VK_LEFT, 40, "empty with a text", false);
			lines("plane_039.tif", 1);
			return said;
		});
		step("the right arrow to a damaged file", "the same", none, () -> {
			Fiji.Image i = holed(p, true);
			near(i, p, 49);
			String said = arrow(i, p, KeyEvent.VK_RIGHT, 50, "empty with a text", true);
			arrow(i, p, KeyEvent.VK_RIGHT, 51, "51", false);
			arrow(i, p, KeyEvent.VK_LEFT, 50, "empty with a text", false);
			lines("plane_049.tif", 1);
			return said;
		});
		step("Play over a file that is gone", "it goes on to the slices after it", none, () -> {
			Fiji.Image i = holed(p, false);
			near(i, p, 38);
			front(i);
			hand.key(KeyEvent.VK_BACK_SLASH);
			boolean on = Fiji.came(20, () -> { int at = again(i).position()[1]; return at > 41 || at < 38; });
			String at = again(i).at;
			boolean told = Fiji.came(5, () -> fiji.ask("windows").matches("(?s).*Dialog\\t" + PFV + "\\t.*"));
			if (told) {
				letItShow(300);
				hand.click(fiji.place("button", "?" + PFV, "OK"));
				Fiji.until("the message closed", 5, () -> !fiji.ask("windows").matches("(?s).*Dialog\\t" + PFV + "\\t.*"));
			}
			front(i);
			hand.key(KeyEvent.VK_BACK_SLASH);
			noException();
			if (!on) throw new Wrong("beyond slice 41 within 20 s", "at " + at);
			if (!told) throw new Wrong("a message why", "none");
			lines("plane_039.tif", 1);
			return "it came to " + at;
		});
		step("a file of another shape", "one portrait among landscapes is shown cut to the first one's size, as ImageJ's own virtual stack does, and nothing is said", "\\[Import Image Sequence\\].*", () -> {
			Pictures tall = new Pictures(p.height, p.width, 1, 60, 1, 0);
			File folder = file("shapes"), other = file("shapes_tall"), one = new File(folder, "plane_039.tif");
			delete(folder);
			delete(other);
			p.folder(folder);
			tall.folder(other);
			long length = one.length();
			Files.copy(new File(other, one.getName()).toPath(), one.toPath(), StandardCopyOption.REPLACE_EXISTING);
			if (one.length() != length) throw new Wrong("a file as long as the others, " + length, "" + one.length());
			Fiji.Image i = virtual(folder);
			if (!i.size.equals(p.width + "x" + p.height)) throw new Wrong(p.width + "x" + p.height, i.size);
			near(i, p, 39);
			for (int key : new int[] { KeyEvent.VK_RIGHT, KeyEvent.VK_LEFT }) {
				front(i);
				hand.key(key);
				String[] s = { "", "" };
				if (!Fiji.came(5, () -> (s[0] = fiji.ask("cut", i.id, tall.toString(), "40")).equals("40\tright"))) throw new Wrong("slice 40, its picture: right", "slice " + s[0].replace("\t", ", its picture: "));
				if (!Fiji.came(5, () -> {
					Rectangle c = fiji.place("canvas", i.id);
					int w = c.width * tall.width / p.width;
					s[1] = Pictures.read(hand.photo(new Rectangle(c.x, c.y, w, c.height)), 1) + ", beside it " + Pictures.read(hand.photo(new Rectangle(c.x + w + 2, c.y, c.width - w - 2, c.height)), 1);
					return s[1].equals("40,1, beside it dark");
				})) throw new Wrong("the screen shows 40,1, beside it dark", s[1]);
				if (key == KeyEvent.VK_RIGHT) arrow(i, p, key, 41, "41", false);
			}
			quiet("at the end");
			return "slice 40 of 60 cut, those beside it as written";
		});
		step("a BigTIFF of another size", "one that ImageJ cannot open among other files: an empty slice, one message and one line in the Log; then the next slice, and back", none, () -> {
			if (!has("FolderPlanes")) throw new Skipped("not in this jar, whose virtual box is ImageJ's");
			File folder = file("strange");
			delete(folder);
			p.folder(folder);
			new Pictures(170, 200, 1, 60, 1, 0).bigTiff(new File(folder, "plane_039.tif"), 40);
			Fiji.Image i = virtual(folder);
			near(i, p, 39);
			String said = arrow(i, p, KeyEvent.VK_RIGHT, 40, "empty with a text", true);
			arrow(i, p, KeyEvent.VK_RIGHT, 41, "41", false);
			arrow(i, p, KeyEvent.VK_LEFT, 40, "empty with a text", false);
			lines("plane_039.tif", 1);
			return said;
		});
		step("a ROI chosen in the ROI Manager, its slice's file gone", "a click in the list shows the empty slice with one message and one line in the Log; Measure then says so again, also in the Log, measures nothing, and leaves the image free", none, () -> {
			Fiji.Image i = holed(p, false);
			near(i, p, 39);
			try {
				fiji.ask("rois", "39", "40", "41");
				Fiji.until("the ROI Manager", 10, () -> fiji.has("ROI Manager"));
				fiji.ask("place", "ROI Manager", "700", "320", "300", "292"); // (its own 205 leave little of the title on Windows)
				Thread.sleep(500);
				focus("ROI Manager");
				hand.click(fiji.place("roi", "1"));
				String said = comes(i, p, 40, "empty with a text", true);
				press("ROI Manager", "Measure");
				comes(i, p, 40, "empty with a text", true);
				String measured = fiji.ask("measured").replace('\t', ' ');
				if (!measured.startsWith("0")) throw new Wrong("nothing measured in an empty slice", measured);
				focus("ROI Manager");
				hand.click(fiji.place("roi", "2"));
				comes(i, p, 41, "41", false);
				lines("plane_039.tif", 2);
				return said + "; Measure: " + measured;
			}
			finally { fiji.ask("no rois"); }
		});
		step("the wheel in Fiji's Scrollable StackWindow to a file that is gone", "the same as in ImageJ's own window", none, () -> {
			Fiji.Image i = holed(p, false);
			near(i, p, 39);
			fiji.ask("plugin", "Scrollable_StackWindow");
			Fiji.until("its window", 20, () -> fiji.ask("windows").contains("Scrollable_StackWindow$Window\t"));
			show(i);
			String said = wheel(i, p, 1, 40, "empty with a text", true);
			wheel(i, p, 1, 41, "41", false);
			wheel(i, p, -1, 40, "empty with a text", false);
			lines("plane_039.tif", 1);
			return said;
		});
		quit("later");
		tool("LOI Interpolator Tool", () -> fiji.ask("command", "LOI Interpolator Tool"));
		// (in no menu: Stitching starts it so when it has shown its tiles)
		tool("Roi Picker", () -> fiji.ask("plugin", "tools.RoiPicker"));
	}

	/** One of Fiji's two tools with a wheel of their own, which take the place of ImageJ's listener in every window: in a Fiji of its own, as such a tool stays until Fiji quits. */
	private void tool(String name, Desk.Step starts) throws Exception {
		Pictures p = new Pictures(260, 180, 1, 60, 1, 0);
		File stack = tiff("stack.tif", STACK);
		String box = "Show the first plane while the rest is read", none = "\\[(Save|Import Image Sequence|" + PFV + "\\] .*(cannot be read|The window shows an empty plane))|plane_0(39|49)\\.tif";
		if (!start(name.replace(' ', '_'))) return;
		window();
		boolean[] early = { false };
		step(name + ", the setting on", "first planes are shown at once, of small images too", null, () -> {
			if (!has("Opening")) throw new Skipped("not in this jar");
			fiji.ask("first planes from", "1");
			early[0] = true;
			return tick(box, true);
		});
		for (boolean after : new boolean[] { false, true }) step(name + (after ? ", then images" : " started over images"), "each turn of the wheel moves one slice, over an image that was saved" + (early[0] ? " and one shown while it is read" : ""), none, () -> {
			StringBuilder found = new StringBuilder();
			Fiji.Image saved = early[0] ? null : open(stack);
			if (early[0]) {
				tick(box, false);
				saved = open(stack);
				tick(box, true);
			}
			save(saved, file("tool_" + desk.jar + ".tif"));
			Fiji.Image read = early[0] ? held(stack) : null;
			boolean right;
			try {
				if (!after) starts.run();
				started(name);
				right = turns(saved, "saved", found);
				if (read != null) {
					right &= turns(read, "while it is read", found);
					if (fiji.ask("reading", read.id).equals("false")) throw new Wrong("the image is still being read", "it is not");
				}
			}
			finally { if (read != null) fiji.ask("go"); }
			if (read != null) {
				Fiji.until("the end of the read", 60, () -> fiji.ask("reading", read.id).equals("false") && !busy());
				right &= turns(read, "once it is read", found);
			}
			if (!right) throw new Wrong("1 2 3 4 5, and back 4 3 2 1", found.toString());
			return found.toString();
		});
		for (boolean damaged : new boolean[] { false, true }) step(name + ", the wheel to a " + (damaged ? "damaged file" : "file that is gone"), "an empty slice with the file's name, one message and one line in the Log; then the next slice, and back", none, () -> {
			started(name);
			int hole = damaged ? 50 : 40;
			Fiji.Image i = holed(p, damaged);
			slide(i, "z", hole - 6, 20, 10, null);
			int at = again(i).position()[1];
			if (at < hole - 11 || at >= hole) throw new Wrong("a slice shortly before " + hole + " by the slider", "slice " + at);
			is(i, p, at, "" + at);
			while (++at < hole) wheel(i, p, 1, at, "" + at, false);
			quiet("before slice " + hole);
			String said = wheel(i, p, 1, hole, "empty with a text", true);
			wheel(i, p, 1, hole + 1, "" + (hole + 1), false);
			wheel(i, p, -1, hole, "empty with a text", false);
			lines(damaged ? "plane_049.tif" : "plane_039.tif", 1);
			return said;
		});
		step(name + ", a line drawn, over a file that is gone", "the wheel goes over the empty slice and back; a jump of the slider to it and on, with a line on the slice before: the empty slice, then the next, and no error", none, () -> {
			started(name);
			Fiji.Image i = holed(p, false);
			slide(i, "z", 34, 20, 10, null);
			int at = again(i).position()[1];
			while (++at < 40) wheel(i, p, 1, at, "" + at, false);
			fiji.ask("line", i.id);
			String said = wheel(i, p, 1, 40, "empty with a text", true);
			wheel(i, p, 1, 41, "41", false);
			wheel(i, p, -1, 40, "empty with a text", false);
			for (int from : new int[] { 36, 44 }) {
				fiji.ask("jump", i.id, "" + from);
				comes(i, p, from, "" + from, false);
				fiji.ask("line", i.id);
				fiji.ask("jump", i.id, "40");
				comes(i, p, 40, "empty with a text", false);
				wheel(i, p, 1, 41, "41", false);
			}
			lines("plane_039.tif", 1);
			return said;
		});
		if (early[0]) step(name + ", the setting off", "a click on its box takes it back", null, () -> tick(box, false));
		quit("with the " + name);
	}

	/** Whether the tool is the chosen one, which it stays: without it these steps would say nothing. (Its name can have its class's package before it.) */
	private void started(String tool) throws Exception {
		Fiji.until("the tool \"" + tool + "\"", 20, () -> fiji.ask("tool").endsWith(tool));
		Thread.sleep(500);
	}

	/** The same as set, but for a box that is as it should be, which a step that failed can have left so. */
	private String tick(String box, boolean on) throws Exception {
		return fiji.ask("preference", "pfv.firstPlane").equals("true") == on ? "pfv.firstPlane is " + on : set(box, on);
	}

	/** Saves an image by the plugin's button. */
	private void save(Fiji.Image i, File to) throws Exception {
		delete(to);
		show(i);
		Rectangle c = fiji.place("canvas", i.id);
		hand.click(c.x + 5, c.y - 6);  // (the user's choice of the current image; above the picture, where a click selects nothing)
		press(PFV, "Save as Tiff");
		choose("Save", to);
		Fiji.until("the file", 60, () -> to.exists() && !busy());
	}

	/** Four single turns of the wheel and four back over a stack at its first slice; adds where each led to found, and says whether each moved one slice. */
	private boolean turns(Fiji.Image i, String when, StringBuilder found) throws Exception {
		show(i);
		hand.moveTo(170, 250);
		int[] at = { again(i).position()[1] };
		StringBuilder all = new StringBuilder().append(at[0]);
		for (int k = 0; k < 8; k++) {
			int was = at[0], to = was + (k < 4 ? 1 : -1);
			hand.wheel(k < 4 ? 1 : -1);
			Fiji.came(3, () -> again(i).position()[1] == to);
			Thread.sleep(300); // (one slice too far comes a moment later)
			all.append(' ').append(at[0] = again(i).position()[1]);
		}
		found.append(found.length() > 0 ? "; " : "").append(when).append(": ").append(all);
		if (!all.toString().equals("1 2 3 4 5 4 3 2 1")) return false;
		shows(i, STACK);
		return true;
	}

	/**
	 * Goes to a slice shortly before a file that is no longer as it was: by the slider to about ten before it, then by the right
	 * arrow, each picture looked at. (By the slider alone the hand went over the slice at times, onto that file.)
	 */
	private void near(Fiji.Image i, Pictures p, int slice) throws Exception {
		slide(i, "z", slice - 10, 20, 10, null);
		int at = again(i).position()[1];
		if (Math.abs(at - (slice - 10)) > 5) throw new Wrong("a slice from " + (slice - 15) + " to " + (slice - 5) + " by the slider", "slice " + at);
		is(i, p, at, "" + at);
		front(i);
		while (at < slice) {
			hand.key(KeyEvent.VK_RIGHT);
			is(i, p, ++at, "" + at);
		}
		quiet("before slice " + (slice + 1));
	}

	/** No message, no line of the Log and no window "Exception" up to here. */
	private void quiet(String where) throws Exception {
		noException();
		String said = (fiji.ask("said") + fiji.ask("log")).trim();
		if (!said.isEmpty()) throw new Wrong("nothing said " + where, said);
	}

	/** Drops a folder, opens it with the virtual box, and then takes its 40th file away, or cuts its 50th short. */
	private Fiji.Image holed(Pictures p, boolean damaged) throws Exception {
		File folder = file("holed");
		delete(folder);
		p.folder(folder);
		if (!has("FolderPlanes")) throw new Skipped("not in this jar, whose virtual box is ImageJ's");
		Fiji.Image i = virtual(folder);
		File cut = new File(folder, "plane_049.tif");
		if (!damaged) Files.delete(new File(folder, "plane_039.tif").toPath());
		else Files.write(cut.toPath(), Arrays.copyOf(Files.readAllBytes(cut.toPath()), (int) cut.length() / 2));
		return i;
	}

	/** Drops a folder and opens it with the virtual box. */
	private Fiji.Image virtual(File folder) throws Exception {
		List<Fiji.Image> before = fiji.images();
		drop(folder);
		Fiji.until("the dialog \"Import Image Sequence\"", 30, () -> fiji.has("Import Image Sequence"));
		letItShow(300);
		// (the dialog keeps it from the last time)
		if (fiji.ask("ticked", "Import Image Sequence", "Use virtual stack").equals("false")) {
			Rectangle box = fiji.place("button", "Import Image Sequence", "Use virtual stack");
			hand.click(box.x + 10, box.y + box.height / 2);
			Fiji.until("the box ticked", 5, () -> fiji.ask("ticked", "Import Image Sequence", "Use virtual stack").equals("true"));
		}
		click(fiji.place("button", "Import Image Sequence", "OK"));
		Fiji.Image i = come(before, 1).get(0);
		if (!i.kind.equals("virtual")) throw new Wrong("a virtual stack", i.toString());
		show(i);
		fiji.ask("said"); // (the dialog)
		return i;
	}

	/** A click on the image, which gives it the keyboard. */
	private void front(Fiji.Image i) throws Exception {
		focus("#" + i.id);
		click(fiji.place("canvas", i.id));
		Thread.sleep(200);
	}

	private void is(Fiji.Image i, Pictures p, int slice, String plane) throws Exception {
		String[] s = { "" };
		if (!Fiji.came(5, () -> (s[0] = fiji.ask("shown", i.id, p.toString())).equals(slice + "\t" + plane))) throw new Wrong("slice " + slice + ", its picture: " + plane, "slice " + s[0].replace("\t", ", its picture: "));
		if (plane.matches("\\d+")) shows(i, p);
	}

	/** Presses an arrow key once on the image; whether the plugin then says why, and never ImageJ's window "Exception". */
	private String arrow(Fiji.Image i, Pictures p, int key, int slice, String plane, boolean message) throws Exception {
		front(i);
		hand.key(key);
		return comes(i, p, slice, plane, message);
	}

	/** The same by a turn of the wheel. (No click on the image, where a tool of Fiji's would draw.) */
	private String wheel(Fiji.Image i, Pictures p, int notches, int slice, String plane, boolean message) throws Exception {
		focus("#" + i.id);
		hand.moveTo(170, 250);
		hand.wheel(notches);
		return comes(i, p, slice, plane, message);
	}

	private String comes(Fiji.Image i, Pictures p, int slice, String plane, boolean message) throws Exception {
		boolean told = Fiji.came(message ? 5 : 1, () -> fiji.ask("windows").matches("(?s).*Dialog\\t" + PFV + "\\t.*"));
		noException();
		// (DeskPlugin notes what a message says a moment after it shows)
		String[] says = { fiji.ask("said").trim() };
		if (told) Fiji.came(3, () -> !says[0].isEmpty() || !(says[0] = fiji.ask("said").trim()).isEmpty());
		String said = says[0];
		if (told) {
			letItShow(0);
			hand.click(fiji.place("button", "?" + PFV, "OK"));
		}
		is(i, p, slice, plane);
		if (told != message) throw new Wrong(message ? "a message why" : "no message again", said.isEmpty() ? "none" : said);
		if (message && !said.contains("The window shows an empty plane in its place")) throw new Wrong("that the window shows an empty plane", said);
		return said;
	}

	private void noException() throws Exception {
		if (fiji.has("Exception")) throw new Wrong("no window \"Exception\" of ImageJ's", "there is one");
	}

	private void lines(String file, int n) throws Exception {
		String log = fiji.ask("log");
		long is = Arrays.stream(log.split("\n")).filter(l -> l.contains(file)).count();
		if (is != n) throw new Wrong(n + " line of the Log about " + file, is + ": " + log);
	}

	static void delete(File f) {
		File[] in = f.listFiles();
		if (in != null) for (File x : in) delete(x);
		f.delete();
	}
}
