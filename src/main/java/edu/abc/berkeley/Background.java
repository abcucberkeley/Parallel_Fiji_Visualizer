package edu.abc.berkeley;

import java.awt.EventQueue;
import java.awt.event.MouseWheelEvent;
import java.awt.event.MouseWheelListener;
import java.lang.reflect.InvocationTargetException;
import java.util.Arrays;

import ij.IJ;
import ij.ImagePlus;
import ij.WindowManager;
import ij.gui.ImageWindow;
import ij.gui.StackWindow;

/**
 * Runs the plugin window's reads and saves on threads of their own. On
 * Swing's event thread, which runs the window's buttons and drops, they would
 * freeze Fiji until done, their progress bars included (Swing redraws them on
 * that thread).
 */
final class Background {

	private Background() {
	}

	/**
	 * Runs task on a new thread (see reported). ImageJ keeps a table of each
	 * thread's current image. An image shown while a macro runs in batch mode is
	 * noted there for the thread that shows it, which ImageJ undoes only for the
	 * macro's own: with this one ended, the image stayed in memory until Fiji was
	 * closed. (Not in reported, whose tasks also run on the event thread: there
	 * the entry can be a command's that waits for its dialog.)
	 */
	static Thread run(String name, Runnable task) {
		Runnable reported = reported(task);
		Thread t = new Thread(() -> {
			try {
				reported.run();
			}
			finally {
				WindowManager.setTempCurrentImage(null);
			}
		}, name);
		t.start();
		return t;
	}

	/**
	 * Runs task and shows anything it throws in a dialog:
	 * these threads have no other exception handler, so without this a
	 * failure (e.g. natives that cannot load) dies silently in the console.
	 */
	static Runnable reported(Runnable task) {
		return () -> {
			try {
				task.run();
			}
			catch (Throwable e) {
				ProgressEstimator.clearStarting();
				e.printStackTrace();
				String msg = e.getMessage() != null ? e.getMessage() : e.toString();
				IJ.error("Parallel Fiji Visualizer", msg);
			}
		};
	}

	/**
	 * Saves imp with write, on a new thread (see run). The image is locked
	 * meanwhile, as ImageJ locks the images its commands work on, so that it
	 * is neither changed nor closed (which empties its stack) while it is
	 * written. An image another command or save has locked is not saved.
	 */
	static Thread save(ImagePlus imp, String fileName, Runnable write) {
		return run("PFV save " + fileName, () -> {
			imageFirst(imp);
			if (!imp.lockSilently()) {
				IJ.error("Parallel Fiji Visualizer", "\"" + imp.getTitle() + "\" was not saved as " + fileName
					+ ": another command or save is using it. Save it again once that has finished.");
				return;
			}
			try {
				write.run();
			}
			catch (RuntimeException e) {
				// (ImageJ shows no message for a command that was cancelled)
				if (!Opening.isRead(imp) || !Opening.isCancelled(e)) throw e;
				IJ.error("Parallel Fiji Visualizer", "\"" + imp.getTitle() + "\" was not saved as " + fileName
					+ ": it was closed, or could not be read, before all of it was there.");
			}
			finally {
				try {
					imageFirst(imp); // (a command that began before may have given it another window)
				}
				finally {
					imp.unlock(); // (without memory for that too)
				}
			}
		});
	}

	/**
	 * Has the mouse wheel over imp's window take the image's lock before the
	 * window's, as all commands do that lock or unlock the image. ImageJ's own
	 * listener takes the window's first: a turn of the wheel and a save that
	 * begins or ends could each wait for the other, for good. (To take the
	 * window's first for the save instead would do the same between the save
	 * and a command.) An image shown while it is read has such a listener
	 * already (see Opening).
	 */
	private static void imageFirst(ImagePlus imp) {
		ImageWindow w = imp.getWindow();
		if (!hasImageJsWheel(w)) return;
		try {
			// (on the event thread, as no turn of the wheel is under way there then)
			EventQueue.invokeAndWait(() -> {
				// (as in inImageJsPlace: if a tool has just taken ImageJ's out to put its own in, ours would come beside that)
				synchronized (w) {
					if (!hasImageJsWheel(w)) return; // (another save was first)
					inImageJsPlace((StackWindow) w, e -> wheel((StackWindow) w, e));
				}
			});
		}
		catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
		catch (InvocationTargetException e) {
			e.printStackTrace(); // (the save goes on, as it did without this)
		}
	}

	/** The class of the listener that Fiji's tools with a wheel of their own (fiji.tool.AbstractTool) put in the place of ImageJ's. */
	static final String TOOLS_WHEEL = "fiji.tool.AbstractTool$MouseWheelProxyIfNotConsumed";

	/**
	 * Has the wheel over w go to wheel where it went to ImageJ's window, by
	 * itself or from a tool of Fiji's. The other listeners stay where they are:
	 * those after it look where the image is once ImageJ has made its step, and
	 * a tool's own comes before it. All with the window's lock, which its list
	 * of listeners has too: a tool can start on a thread of its own, and would
	 * find the list half changed. Nothing here asks for the image's lock, which
	 * comes before the window's (see imageFirst). A window that is in the list
	 * twice has ours twice: VIB's Scrollable StackWindow makes a step at every
	 * second call only.
	 */
	static void inImageJsPlace(StackWindow w, MouseWheelListener wheel) {
		MouseWheelListener its = new MouseWheelProxyIfNotConsumed(wheel);
		synchronized (w) {
			if (!hasImageJsWheel(w)) w.addMouseWheelListener(its);
			else for (MouseWheelListener l : w.getMouseWheelListeners()) {
				w.removeMouseWheelListener(l);
				w.addMouseWheelListener(isImageJs(w, l) ? its : l);
			}
		}
	}

	/**
	 * What takes the wheel to ImageJ's window in place of ImageJ's listener. A
	 * tool of Fiji's that is started later looks for the window or for a class
	 * whose name ends as this one's, and puts that after its own listener. One
	 * of another name it would leave, and add ImageJ's again: each turn of the
	 * wheel would move two slices. So this too leaves alone what a tool has
	 * used (a line's width, by the wheel with Ctrl).
	 */
	static final class MouseWheelProxyIfNotConsumed implements MouseWheelListener {
		private final MouseWheelListener wheel;

		MouseWheelProxyIfNotConsumed(MouseWheelListener wheel) {
			this.wheel = wheel;
		}

		@Override
		public void mouseWheelMoved(MouseWheelEvent e) {
			if (!e.isConsumed()) wheel.mouseWheelMoved(e);
		}
	}

	private static boolean isImageJs(ImageWindow w, MouseWheelListener l) {
		return l == w || l.getClass().getName().equals(TOOLS_WHEEL);
	}

	private static boolean hasImageJsWheel(ImageWindow w) {
		return w instanceof StackWindow && Arrays.stream(w.getMouseWheelListeners()).anyMatch(l -> isImageJs(w, l));
	}

	private static void wheel(StackWindow window, MouseWheelEvent e) {
		ImagePlus imp = window.getImagePlus();
		if (imp == null || zooms(window, e)) window.mouseWheelMoved(e);
		else synchronized (imp) {
			window.mouseWheelMoved(e);
		}
	}

	/** Whether that turn of the wheel zooms, which takes no lock of the image and is to wait for none. */
	static boolean zooms(StackWindow window, MouseWheelEvent e) {
		return IJ.shiftKeyDown() || e.isControlDown() && !window.isHyperStack();
	}
}
