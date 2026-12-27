package edu.abc.berkeley;

import java.awt.*;
import java.awt.datatransfer.DataFlavor;
import java.awt.datatransfer.Transferable;
import java.awt.dnd.*;
import java.awt.event.InputEvent;
import java.awt.event.KeyEvent;
import java.awt.image.BufferedImage;
import java.io.File;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import javax.imageio.ImageIO;
import javax.swing.*;

/** The user's hand and eyes, outside Fiji: the real mouse and keyboard, files held as a file manager holds them, photos of the screen. */
final class Hand {
	static final String OS = System.getProperty("os.name").toLowerCase();
	static final boolean MAC = OS.startsWith("mac"), WINDOWS = OS.startsWith("windows");

	private final Robot robot;
	/** What mouseWheel must be given for one step of the wheel towards the user (found by calibrate). */
	private int notch = 1;
	private boolean dragged;

	Hand() throws Exception {
		robot = new Robot();
		robot.setAutoDelay(8);
	}

	static Dimension screen() { return Toolkit.getDefaultToolkit().getScreenSize(); }

	BufferedImage photo(Rectangle r) { return robot.createScreenCapture(r); }

	void photo(File f) {
		try { ImageIO.write(photo(new Rectangle(screen())), "png", f); }
		catch (Exception e) { System.out.println("no photo: " + e); }
	}

	void away() { robot.mouseMove(screen().width / 2, screen().height - 75); }

	void moveTo(int x, int y) { robot.mouseMove(x, y); robot.delay(120); }

	void click(int x, int y) {
		moveTo(x, y);
		press();
		robot.delay(60);
		release();
		robot.delay(120);
	}

	void click(Rectangle r) { click(r.x + r.width / 2, r.y + r.height / 2); }

	void press() { robot.mousePress(InputEvent.BUTTON1_DOWN_MASK); }

	void release() { robot.mouseRelease(InputEvent.BUTTON1_DOWN_MASK); }

	/** What the hand is asked before it lets go: whether what it drags is where it should be (0), or lies before (-1) or beyond that (1). */
	interface Aim { int off() throws Exception; }

	/** Drags what is at x, y; seen is called after each of the steps, aim corrects the end to the right or left (both may be null). */
	void drag(int x, int y, int toX, int toY, int steps, int pause, Runnable seen, Aim aim) throws Exception {
		moveTo(x, y);
		press();
		robot.delay(200);
		for (int k = 1; k <= steps; k++) {
			robot.mouseMove(x + (toX - x) * k / steps, y + (toY - y) * k / steps);
			if (pause > 0) robot.delay(pause);
			if (seen != null) seen.run();
		}
		robot.delay(250);
		int off = 0;
		for (int k = 0, at = toX; aim != null && k < 80 && (off = aim.off()) != 0; k++) {
			robot.mouseMove(at -= off, toY);
			robot.delay(60);
		}
		release();
	}

	/** Turns the wheel by a number of notches, towards the user if positive. */
	void wheel(int notches) {
		for (int k = 0; k < Math.abs(notches); k++) {
			robot.mouseWheel(notches > 0 ? notch : -notch);
			robot.delay(150);
		}
	}

	/** Finds how much this system's mouseWheel needs for one step: a Mac counts it in smaller units than Windows, and may turn it round. */
	String calibrate() throws Exception {
		JWindow w = new JWindow();
		double[] turned = { 0 };
		int[] steps = { 0 };
		w.addMouseWheelListener(e -> { turned[0] += e.getPreciseWheelRotation(); steps[0] += e.getWheelRotation(); });
		w.setBounds(60, 300, 200, 200);
		w.setAlwaysOnTop(true);
		EventQueue.invokeAndWait(() -> w.setVisible(true));
		robot.delay(500);
		moveTo(150, 400);
		StringBuilder found = new StringBuilder();
		int right = 0;
		for (int amount : new int[] { 1, 2, 3, 5, 10, 20, 40, -1, -2, -3, -5, -10, -20, -40 }) {
			turned[0] = steps[0] = 0;
			robot.mouseWheel(amount);
			robot.delay(400);
			found.append(' ').append(amount).append(" gives ").append(steps[0]).append(" (").append(turned[0]).append(')');
			if (steps[0] >= 1) { right = amount; break; }
		}
		EventQueue.invokeAndWait(w::dispose);
		if (right != 0) notch = right;
		return "mouseWheel" + found;
	}

	void key(int... codes) {
		for (int c : codes) robot.keyPress(c);
		robot.delay(40);
		for (int k = codes.length; k-- > 0;) robot.keyRelease(codes[k]);
		robot.delay(80);
	}

	/** Types text on a US keyboard. */
	void type(String s) {
		String shifted = "~!@#$%^&*()_+{}|:\"<>?", plain = "`1234567890-=[]\\;',./";
		for (char c : s.toCharArray()) {
			int at = shifted.indexOf(c);
			boolean shift = at >= 0 || Character.isUpperCase(c);
			char k = at >= 0 ? plain.charAt(at) : c;
			int code = k == '`' ? KeyEvent.VK_BACK_QUOTE : k == '\'' ? KeyEvent.VK_QUOTE : KeyEvent.getExtendedKeyCodeForChar(Character.toUpperCase(k));
			if (shift) robot.keyPress(KeyEvent.VK_SHIFT);
			robot.keyPress(code);
			robot.keyRelease(code);
			if (shift) robot.keyRelease(KeyEvent.VK_SHIFT);
		}
		robot.delay(150);
	}

	/** Drags files from a window of this program to x, y and drops them, and does then at once what atOnce says (may be null); what the system said of the drop. */
	String drop(List<File> files, int x, int y, Runnable atOnce) throws Exception {
		JWindow w = new JWindow();
		JLabel tile = new JLabel(files.size() == 1 ? files.get(0).getName() : files.size() + " files", SwingConstants.CENTER);
		tile.setOpaque(true);
		tile.setBackground(Color.YELLOW);
		w.add(tile);
		int tx = 20, ty = screen().height - 170;
		w.setBounds(tx, ty, 170, 60);
		w.setAlwaysOnTop(true);
		boolean[] began = { false }, taken = { false };
		CountDownLatch under = new CountDownLatch(1), ended = new CountDownLatch(1);
		DragSource source = new DragSource();
		source.addDragSourceMotionListener(e -> under.countDown());
		source.createDefaultDragGestureRecognizer(tile, DnDConstants.ACTION_COPY, g -> {
			began[0] = true;
			g.startDrag(DragSource.DefaultCopyDrop, new Held(files), new DragSourceAdapter() {
				@Override
				public void dragDropEnd(DragSourceDropEvent e) { taken[0] = e.getDropSuccess(); ended.countDown(); }
			});
		});
		EventQueue.invokeAndWait(() -> w.setVisible(true));
		robot.delay(400);
		// The first drag of a program can take Java more than the second that a drag takes here. A button let go before the
		// system carries the files is a release that it never sees: it holds them for ever. So move on once it does, as a hand
		// does that sees them hang on the pointer.
		moveTo(tx + 60, ty + 30);
		press();
		robot.delay(200);
		long pressed = System.nanoTime();
		int from = tx + 60;
		for (int k = 0; under.getCount() > 0 && ended.getCount() > 0 && System.nanoTime() - pressed < 10_000_000_000L; k++) {
			from = tx + 70 + k % 40;
			robot.mouseMove(from, ty + 30);
			robot.delay(20);
		}
		long ms = (System.nanoTime() - pressed) / 1_000_000;
		if (ms > 500 || !dragged) System.out.println("note " + (dragged ? "a" : "the first") + " drag was under way " + (under.getCount() > 0 ? "not even " : "") + "after " + ms + " ms");
		dragged = true;
		for (int k = 1; k <= 40; k++) {
			robot.mouseMove(from + (x - from) * k / 40, ty + 30 + (y - ty - 30) * k / 40);
			robot.delay(8);
		}
		robot.delay(250);
		release();
		if (atOnce != null) atOnce.run();
		boolean over = ended.await(15, TimeUnit.SECONDS);
		if (!over) key(KeyEvent.VK_ESCAPE);
		EventQueue.invokeAndWait(w::dispose);
		return !began[0] ? "the drag did not start" : !over ? "the drag did not end" : taken[0] ? "taken" : "not taken";
	}

	private static final class Held implements Transferable {
		private final List<File> files;

		Held(List<File> files) { this.files = files; }

		@Override
		public DataFlavor[] getTransferDataFlavors() { return new DataFlavor[] { DataFlavor.javaFileListFlavor }; }

		@Override
		public boolean isDataFlavorSupported(DataFlavor f) { return Arrays.asList(getTransferDataFlavors()).contains(f); }

		@Override
		public Object getTransferData(DataFlavor f) { return files; }
	}
}
