package edu.abc.berkeley;

import java.awt.AWTEvent;
import java.awt.Component;
import java.awt.EventQueue;
import java.awt.GraphicsEnvironment;
import java.awt.Window;
import java.awt.event.ActionEvent;
import java.awt.event.AdjustmentEvent;
import java.awt.event.ItemEvent;
import java.awt.event.KeyEvent;
import java.awt.event.MouseEvent;
import java.awt.event.MouseWheelEvent;
import java.awt.event.PaintEvent;
import java.io.PrintWriter;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import javax.swing.SwingUtilities;
import javax.swing.Timer;

import ij.CompositeImage;
import ij.IJ;
import ij.ImagePlus;
import ij.ImageStack;
import ij.Macro;
import ij.ParallelVirtualStack;
import ij.WindowManager;
import ij.gui.ImageWindow;
import ij.gui.StackWindow;
import ij.macro.Interpreter;
import ij.process.ImageProcessor;

/**
 * What ImageJ's images show at a slice of a virtual stack that cannot be read,
 * and what the user is told. ImageJ's setSlice has the new slice number before it
 * reads the slice: the exception would leave the image with the pixels of the
 * slice before under that number, for whoever measures next, and end the thread
 * of the window's slider or be lost in the event thread. So the window's own steps get an
 * empty plane that says so; for every other caller the image is given it, and
 * the exception goes on. Each stack has one of these; a step that succeeds
 * calls nothing here but hasEmpty.
 */
public final class FailedStep {
	private static final String OPENING = Opening.class.getName(), ROIS = "ij.plugin.frame.RoiManager";
	private static final String STAYS = "\n \nThe window may still show the plane before, under the new slice number: do not measure in it.";
	private static final String EMPTY = "\n \nThe window shows an empty plane in its place, or what could be read beside the damage: do not measure in it."
		+ "\nThe Log has the reason. Go to another slice and back to read this one again.";
	private static final String ENDED = "\nThe macro that came to it was ended.",
		GOES_ON = "\nThe macro that came to it goes on, as others run beside it: do not use what it measures from here on.";

	private final Set<String> told = new HashSet<String>();
	/** The failure whose reason was the last line for the Log, until its caller has it (see endWaiting). */
	private final ThreadLocal<Throwable> logged = new ThreadLocal<Throwable>();

	/** While this thread has ImageJ's image finish a step (TRUE), a plane that cannot be read is an empty one; while a slice is tried again (FALSE), its failure is nobody's step. */
	private static final ThreadLocal<Boolean> FINISHES = new ThreadLocal<Boolean>();

	/**
	 * Slice n of the stack could not be read from the file, because of e. The
	 * empty plane that empty makes, for who only shows it: the image's window by
	 * its own steps, and ImageJ's composite as such a window draws it. Null for
	 * every other caller, who is to get e: a macro, a script, a command or a
	 * plugin never takes an empty plane for data. But before that, on the caller's
	 * thread and with the image's lock that ImageJ's setSlice has, the image is
	 * given the empty plane, as if the step had come to its end. Who only read the
	 * slice has changed no image, and nothing is done.
	 */
	public ImageProcessor instead(ParallelVirtualStack stack, int n, int plane, String file, Throwable e, Supplier<ImageProcessor> unread) {
		boolean steps = false;
		try {
			Supplier<ImageProcessor> empty = () -> UnreadPlane.empty(unread.get(), new Lost(stack, n, plane, file, e, false));
			Boolean finishes = FINISHES.get();
			// (Opening's own reads: the step tells. Of a slice tried again: Lost.again does)
			if (ProgressEstimator.isQuietThread() || Boolean.FALSE.equals(finishes)) return null;
			StackTraceElement[] trace = trace();
			String asks = asks(trace);
			// (of an image that turned virtual, see Opening, ImageJ takes the plane at each drawing: it has the empty one.
			// So also as a macro has it go to the slice where it is, which else reads nothing, see asked)
			if (asks.equals("ij.ImagePlus.updateAndDraw")) {
				ImagePlus imp = of(stack, n, false, false);
				return imp == null || finishes == null && has(trace, "ij.ImagePlus", "setSlice") && !isTheWindows(trace, false) ? null : (ImageProcessor) get(ImagePlus.class, imp, "ip");
			}
			boolean stacks = asks.equals("ij.ImagePlus.setStack");
			// (nobody else is to ask on this thread meanwhile: whoever did would take it for data)
			if (finishes != null && !asks.startsWith("ij.ImagePlus.") && !asks.startsWith("ij.CompositeImage.")) return null;
			if (finishes != null) return stacks ? inRangeOf(of(stack, n, false, true), empty.get()) : empty.get();
			if (aroundOurs(trace)) {
				step(file, e, trace, () -> UnreadPlane.empty(unread.get(), new Lost(stack, n, plane, file, e, true)));
				return null;
			}
			boolean sets = asks.equals("ij.CompositeImage.setup"), composite = sets || asks.equals("ij.CompositeImage.updateImage");
			steps = composite || stacks || asks.equals("ij.ImagePlus.setSlice");
			if (!steps) return null;
			ImagePlus imp = of(stack, n, composite, stacks);
			// (it makes its channels from the first place's planes, and then reads those of the place where it is)
			if (sets && imp != null && (imp.getZ() != 1 || imp.getT() != 1)) return empty.get();
			if (stacks && imp != null && passes(imp, stack, n, trace)) return inRangeOf(imp, empty.get());
			String why = why(file, e);
			if (isTheWindows(trace, composite)) {
				ImageProcessor ip = stacks ? inRangeOf(imp, empty.get()) : empty.get();
				keeps(imp);
				log(why, false);
				tell(imp, n, file, why, false);
				return ip;
			}
			if (stacks) {
				if (imp == null) return null; // (one that is just being made)
				finishStack(imp, stack, n, trace);
				// (without its lock it cannot be told which of two has asked)
				if (!imp.isLocked() && windowsOf(stack) > 1) left(stack, n, file, e);
			}
			else if (imp == null || !finish(imp, stack, n, composite, trace, empty)) {
				// (one that a script made and never showed: only its processor is known)
				ImageProcessor its = composite || imp != null ? null : UnreadPlane.handedBy();
				if (its != null) give(its, UnreadPlane.raw(empty.get()));
				left(stack, n, file, e);
				return null;
			}
			unlocks(imp, trace);
			if (commandsRun(trace) >= 0) return null; // (see OfCommand, which logs it)
			boolean dropped = isDropped(trace);
			if (log(why, dropped)) logged.set(e);
			if (mayTell(imp, trace)) tell(imp, n, file, why, dropped && mayComeAgain(trace));
			return null;
		}
		catch (Throwable none) {
			// (no memory for the empty plane, say)
			if (steps) left(stack, n, file, e);
			return null;
		}
	}

	/**
	 * Whether Delete Slice shows slice n, which moved up, only on its way: to the one before, or, as the window
	 * is made anew for a hyperstack's other dimensions, to the first. Else the window stays at it: after the
	 * last one was deleted, or with Add Slice, which adds nothing to a virtual stack.
	 */
	private static boolean passes(ImagePlus imp, ParallelVirtualStack stack, int n, StackTraceElement[] trace) {
		String editor = "ij.plugin.StackEditor";
		if (n < 2) return false;
		if (!has(trace, editor, "deleteHyperstackChannelSliceOrFrame")) return has(trace, editor, "deleteSlice") && n == stack.deleted();
		return imp.getWindow() instanceof StackWindow && (imp.isDisplayedHyperStack() || imp instanceof CompositeImage) && !((StackWindow) imp.getWindow()).validDimensions();
	}

	/** The ROI Manager takes the image's lock to measure, as a filter does (see isFilters), and has no way to give it back after an exception: nobody could move the image any more. */
	private static void unlocks(ImagePlus imp, StackTraceElement[] trace) {
		if (leavesLocked(imp, trace)) imp.unlock();
	}

	/**
	 * The same for the others that have the processor of imp. ImageJ's unlock() takes the image's monitor, and another thread can have that of one of
	 * these, say in its updateAndDraw, whose listener reads imp and waits for that of imp: so this thread must not wait for it while it has imp's.
	 * Whoever called may have that (ImageJ's setSlice does): then another thread waits for it.
	 */
	private static void unlocks(List<ImagePlus> others, ImagePlus imp, StackTraceElement[] trace) {
		if (others.isEmpty()) return; // (the usual case, which so makes no object where memory has run out)
		for (ImagePlus i : others) {
			try {
				if (!leavesLocked(i, trace)) continue;
				Thread owner = Thread.currentThread();
				if (Thread.holdsLock(imp)) UNLOCKS.execute(() -> givesBack(i, owner));
				else i.unlock();
			}
			catch (Throwable none) {
				// (no memory for the thread, say: the error that is on its way matters more, and so do the other images)
			}
		}
	}

	/** One thread for all of them, which ends when there are none for a second: it may have to wait for an image's monitor, and has none meanwhile. */
	private static final ThreadPoolExecutor UNLOCKS = new ThreadPoolExecutor(1, 1, 1, TimeUnit.SECONDS, new LinkedBlockingQueue<Runnable>(), r -> {
		Thread t = new Thread(r, "PFV unlock");
		t.setDaemon(true);
		return t;
	});
	static {
		UNLOCKS.allowCoreThreadTimeOut(true);
	}

	/** What the owner's own unlock() does, which goes back by one lock(): from another thread it would take all, also those of a thread that has locked the image since. */
	private static void givesBack(ImagePlus imp, Thread owner) {
		try {
			synchronized (imp) {
				if (!imp.isLocked() || get(ImagePlus.class, imp, "lockingThread") != owner) return;
				Object count = get(ImagePlus.class, imp, "lockedCount");
				if (count instanceof Integer && (Integer) count > 1) put(ImagePlus.class, imp, "lockedCount", (Integer) count - 1);
				else imp.unlock();
			}
		}
		catch (Throwable none) {
			// (out of memory again, say: the thread goes on to the next image)
		}
	}

	/** Whether this thread has locked the image for one of these, which leaves it so after an exception. */
	private static boolean leavesLocked(ImagePlus imp, StackTraceElement[] trace) {
		if (!imp.isLocked() || imp.isLockedByAnotherThread()) return false;
		if (isFilters(trace)) return true;
		// (the public multiMeasure takes none: the script or plugin that calls it may have locked the image itself)
		String entered = "";
		for (StackTraceElement f : trace) if (f.getClassName().equals(ROIS)) entered = f.getMethodName();
		if (entered.equals("multiMeasure")) return false;
		// (those that take it, addRoi in ImageJ 1.54f. Not select: a plugin that calls it may have locked the image itself)
		for (String m : new String[] { "measure", "multiMeasure", "multiPlot", "drawOrFill", "addRoi" })
			if (has(trace, ROIS, m)) return true;
		return false;
	}

	/**
	 * Whether ImageJ drops the failure: that of the ROI Manager's Measure, by its button or for a script or macro that waits
	 * for it, of its other buttons (Multi Measure with a row for each slice has a thread of its own), and of a plugin's own
	 * button or key, or whatever else of it the event thread calls. Rows, a plot or files are only missing then: so the Log
	 * has a line each time, not once for each cause, and see mayComeAgain. (Not as a window is painted, whose canvas may be
	 * a plugin's: that drops none.)
	 */
	private static boolean isDropped(StackTraceElement[] trace) {
		if (has(trace, ROIS, "measure") || has(trace, ROIS + "$MultiMeasureRunner", "run")) return true;
		return EventQueue.isDispatchThread() && (has(trace, ROIS, "actionPerformed") || has(trace, ROIS, "multiMeasure") || !(EventQueue.getCurrentEvent() instanceof PaintEvent) && Arrays.stream(trace).anyMatch(FailedStep::isAnothers));
	}

	/** Whether it is neither Java's, nor ImageJ's, nor this plugin's: ImageJ's own steps have none such on the way. */
	private static boolean isAnothers(StackTraceElement f) {
		for (String s : new String[] { "java.", "javax.", "sun.", "jdk.", "com.sun.", "com.apple.", "ij." }) if (f.getClassName().startsWith(s)) return false;
		return !isOurs(f);
	}

	/** Not for a command or a macro, whose failure ImageJ shows itself; and in batch mode a message would stop what runs. */
	private static boolean mayTell(ImagePlus imp, StackTraceElement[] trace) {
		return !has(trace, "ij.Executer", null) && isSeen(imp, trace);
	}

	private static boolean isSeen(ImagePlus imp, StackTraceElement[] trace) {
		return !GraphicsEnvironment.isHeadless() && imp.getWindow() != null && !has(trace, "ij.macro.Interpreter", null) && !Interpreter.isBatchMode();
	}

	/** Once for each cause, whichever file it is, or again; not if the image's window is closed by then. */
	private void tell(ImagePlus imp, int n, String file, String why, boolean again) {
		String cause = why.replace(file, "");
		if (!isNew(cause) && !again) return;
		WeakReference<ImagePlus> its = imp == null ? null : new WeakReference<ImagePlus>(imp);
		show(n, "Slice " + n + ": " + why + EMPTY, () -> {
			if (its == null || isInWindow(its.get())) return true;
			synchronized (told) {
				told.remove(key(cause));
			}
			return false;
		});
	}

	/**
	 * Whether the message on what ImageJ drops may come though it was there before: none is open, and the ROI Manager
	 * works or a hand has pressed something. (The ROI Manager's button is not told by its event: after a dialog, as Multi
	 * Measure's, Java names another one, or none once that was collected as garbage.) Whatever else a plugin does on the event thread (a listener on
	 * the window, invokeLater, a timer) can come of the closing itself, and would bring message after message.
	 */
	private static boolean mayComeAgain(StackTraceElement[] trace) {
		if (open.get() > 0) return false;
		return has(trace, ROIS, "measure") || has(trace, ROIS, "multiMeasure") || has(trace, ROIS + "$MultiMeasureRunner", "run") || has(trace, ROIS, "actionPerformed") || isByHand(EventQueue.getCurrentEvent(), trace);
	}

	/** Not the mouse's coming and moving, nor a key's release: a message that goes away under the pointer, or by Enter, brings them. (But a Swing button works as the space bar is released.) */
	private static boolean isByHand(AWTEvent e, StackTraceElement[] trace) {
		if (e instanceof ActionEvent || e instanceof ItemEvent || e instanceof AdjustmentEvent || e instanceof MouseWheelEvent || e instanceof KeyEvent && has(trace, "javax.swing.AbstractButton", "fireActionPerformed")) return true;
		int id = e == null ? 0 : e.getID();
		return id == KeyEvent.KEY_PRESSED || id == MouseEvent.MOUSE_PRESSED || id == MouseEvent.MOUSE_RELEASED || id == MouseEvent.MOUSE_CLICKED;
	}

	/** Whether one of ImageJ's filters asks that a script runs by IJ.runPlugIn: it has locked the image by then, and does not unlock it after an exception. (IJ.run does, also when it was not locked yet.) */
	private static boolean isFilters(StackTraceElement[] trace) {
		String runner = "ij.plugin.filter.PlugInFilterRunner";
		if (has(trace, "ij.Executer", null)) return false;
		for (int i = 1; i < trace.length; i++) if (trace[i].getClassName().equals(runner)) return trace[i].getMethodName().equals("processOneImage") || trace[i - 1].getMethodName().equals("snapshot");
		return false;
	}

	/** Who asks. On the event thread only what the event at hand has called: while a dialog is open, all other events run within the button's handler that shows it. */
	private static StackTraceElement[] trace() {
		StackTraceElement[] all = new Throwable().getStackTrace();
		for (int i = 1; i < all.length; i++) if (all[i].getClassName().equals("java.awt.EventQueue") && all[i].getMethodName().equals("dispatchEvent")) return Arrays.copyOfRange(all, 1, i);
		return Arrays.copyOfRange(all, 1, all.length);
	}

	private static boolean isInWindow(ImagePlus imp) {
		return imp != null && imp.getWindow() != null && !imp.getWindow().isClosed();
	}

	/** The method that asks the stack for the plane: the first in the trace that is not the plugin's. */
	private static String asks(StackTraceElement[] trace) {
		for (StackTraceElement f : trace)
			if (!isOurs(f)) return f.getClassName() + "." + f.getMethodName();
		return "";
	}

	private static boolean isOurs(StackTraceElement f) {
		return f.getClassName().startsWith("edu.abc.berkeley.") || f.getClassName().equals("ij.ParallelVirtualStack");
	}

	/**
	 * The image with this stack that the calling thread moves to slice n, or whose
	 * channels it reads: it has its lock. ImageJ's setStack (stacks) does not take that, so it is one
	 * that a command of this thread has locked, or else one that nobody has. Null if it is
	 * not found: one that was never shown and is not the plugin's own.
	 */
	private ImagePlus of(ImageStack stack, int n, boolean composite, boolean stacks) {
		ImagePlus free = null;
		for (ImagePlus imp : with(stack)) {
			if (composite ? !(imp instanceof CompositeImage) : !Integer.valueOf(n).equals(get(ImagePlus.class, imp, "currentSlice"))) continue;
			if (stacks ? imp.isLocked() && !imp.isLockedByAnotherThread() : Thread.holdsLock(imp)) return imp;
			if (stacks && !imp.isLocked()) free = imp;
		}
		return free;
	}

	/** The images with this stack that can be found. */
	private Set<ImagePlus> with(ImageStack stack) {
		Set<ImagePlus> all = images();
		all.removeIf(imp -> Opening.source((ImageStack) get(ImagePlus.class, imp, "stack")) != stack);
		return all;
	}

	/** The images that can be found, those with a window first, in the order that they were shown. */
	private Set<ImagePlus> images() {
		Set<ImagePlus> all = new LinkedHashSet<ImagePlus>();
		for (Window w : Window.getWindows()) if (w instanceof ImageWindow && !((ImageWindow) w).isClosed()) all.add(((ImageWindow) w).getImagePlus());
		for (int id : Interpreter.getBatchModeImageIDs()) all.add(Interpreter.getBatchModeImage(id));
		all.add(WindowManager.getTempCurrentImage());
		for (WeakReference<ImagePlus> r : made) all.add(r.get());
		all.remove(null);
		return all;
	}

	private int windowsOf(ImageStack stack) {
		int windows = 0;
		for (ImagePlus imp : with(stack)) if (imp.getWindow() != null) windows++;
		return windows;
	}

	/** The images that the plugin has made of the stack: a script's may never be shown. */
	private final List<WeakReference<ImagePlus>> made = new CopyOnWriteArrayList<WeakReference<ImagePlus>>();

	public void isShownBy(ImagePlus imp) {
		made.add(new WeakReference<ImagePlus>(imp));
	}

	/**
	 * What ImageJ's setSlice, or a composite's drawing, would have done with an empty plane: by the thread that
	 * has the image's lock for it, and in ImageJ's order, so that nothing waits that would not have without this.
	 */
	private boolean finish(ImagePlus imp, ParallelVirtualStack stack, int n, boolean composite, StackTraceElement[] trace, Supplier<ImageProcessor> empty) throws ReflectiveOperationException {
		FINISHES.set(Boolean.TRUE);
		try {
			// (setSliceWithoutUpdate takes this back only after a step that succeeds: no later one would draw the image)
			if ((has(trace, "ij.ImagePlus", "setSliceWithoutUpdate") || has(trace, "ij.ImagePlus", "setPositionWithoutUpdate")) && !put(ImagePlus.class, imp, "noUpdateMode", false)) return false;
			if (imp.getWindow() == null) {
				// Nobody looks at it, and at the slice where it is ImageJ's setSlice reads nothing: who tries again would
				// take an empty plane for the slice. So the step has not been made: each next one reads, or fails, again.
				if (composite) return allChannels(imp);
				int before = get(ImagePlus.class, imp, "ip") == null ? 0 : UnreadPlane.leftSlice();
				if (before > 0 && put(ImagePlus.class, imp, "currentSlice", before)) {
					at(imp, before);
					return true;
				}
			}
			if (composite) {
				if (!allChannels(imp)) return false; // (some are the new ones, some the old)
				keeps(imp);
			}
			else {
				if (!give(imp, n, UnreadPlane.raw(empty.get()))) return false;
				keeps(imp);
				if (imp.getWindow() instanceof StackWindow) ((StackWindow) imp.getWindow()).updateSliceSelector();
			}
			// (setPosition notes it only after its step)
			if (has(trace, "ij.ImagePlus", "setPosition")) at(imp, (Integer) get(ImagePlus.class, imp, "currentSlice"));
			if (imp.getWindow() != null) imp.updateAndRepaintWindow();
			else if (composite) imp.updateImage();
			else imp.updateAndDraw();
			return true;
		}
		finally {
			FINISHES.remove();
		}
	}

	/** Notes the channel, slice and frame of slice n as the image's. */
	private static void at(ImagePlus imp, int n) {
		int[] at = imp.convertIndexToPosition(n);
		if (imp instanceof Opening.Shown) ((Opening.Shown) imp).at(at);
		else imp.updatePosition(at[0], at[1], at[2]);
	}

	/** The empty plane in the image's display range: ImageJ's setStack takes the plane's own for all slices. */
	private static ImageProcessor inRangeOf(ImagePlus imp, ImageProcessor empty) {
		ImageProcessor ip = (ImageProcessor) get(ImagePlus.class, imp, "ip");
		if (ip != null && ip.getBitDepth() == empty.getBitDepth() && ip.getBitDepth() != 24) empty.setMinAndMax(ip.getMin(), ip.getMax());
		return empty;
	}

	/** ImageJ's setStack to its end, with an empty plane: slices were taken out of the stack, and the image would keep one of them under the number of the slice that moved up. */
	private void finishStack(ImagePlus imp, ImageStack stack, int n, StackTraceElement[] trace) {
		FINISHES.set(Boolean.TRUE);
		try {
			imp.setStack(null, stack);
			keeps(imp);
			// (what Delete Slice notes last; a plugin that sets the same stack again has changed nothing)
			if (has(trace, "ij.plugin.StackEditor", null)) imp.changes = true;
		}
		finally {
			FINISHES.remove();
		}
	}

	/** Has the composite read all its channels at its next drawing, as ImageJ does when its mode is changed. (With the new channels it draws into a new picture, but keeps showing the one it has.) */
	private static boolean allChannels(ImagePlus imp) {
		return put(CompositeImage.class, imp, "cip", null) && put(ImagePlus.class, imp, "img", null);
	}

	/** Gives an image's processor other pixels, as ImageJ's setSlice does: the array it had stays as it is, for who still has it. */
	private static void give(ImageProcessor ip, Object pixels) {
		ip.setPixels(pixels);
		ip.setSnapshotPixels(null); // (or Undo would bring back the slice before)
	}

	/** Gives the image's processor the pixels of slice n, with what else ImageJ's setSlice does. */
	private static boolean give(ImagePlus imp, int n, Object pixels) {
		ImageProcessor ip = (ImageProcessor) get(ImagePlus.class, imp, "ip");
		if (ip == null) return false;
		give(ip, pixels);
		try {
			ImageProcessor.class.getMethod("setSliceNumber", int.class).invoke(ip, n);
		}
		catch (ReflectiveOperationException e) {
			// (ImageJ before 1.54g has none)
		}
		if (imp.getDisplayMode() == IJ.COMPOSITE && imp.getC() > 0 && imp.getC() <= imp.getNChannels()) ip.setLut(((CompositeImage) imp).getChannelLut(imp.getC()));
		return true;
	}

	// --- The same slice asked for again ---

	/** What an empty plane stands for: slice n of the stack, which was that plane of its image. */
	private final class Lost implements UnreadPlane.Lost {
		private final WeakReference<ParallelVirtualStack> stack;
		private final int n, plane;
		private final String file, why;
		/** Shown by the image of a stack that a plugin has around this one, and that may give out other pixels than the file's: they are not read for it. */
		private final boolean around;
		/** Until when nobody tries again (System.nanoTime) after a read that took more than a second to fail: three times as long as it took. A disk that cannot be reached can take a minute to say so, on the event thread and with the image's lock. */
		private volatile long until = System.nanoTime();

		Lost(ParallelVirtualStack stack, int n, int plane, String file, Throwable e, boolean around) {
			this.stack = new WeakReference<ParallelVirtualStack>(stack);
			this.n = n;
			this.plane = plane;
			this.file = file;
			this.around = around;
			why = why(file, e);
		}

		@Override
		public void taken(UnreadPlane.Guard by) {
			if (FINISHES.get() != null || ProgressEstimator.isQuietThread()) return;
			StackTraceElement[] trace = trace();
			if (!takesData(trace)) return;
			ImagePlus imp = null;
			// (also one whose stack a plugin has around this one, or that a plugin gave the processor: the ROI Manager locks that as well)
			for (ImagePlus i : images()) if (processors(i).contains(by.get()) && (imp == null || !isOfStack(imp) && isOfStack(i))) imp = i;
			List<ImagePlus> others = new ArrayList<ImagePlus>();
			try {
				again(by, imp, trace, others);
			}
			finally {
				unlocks(others, imp, trace);
			}
		}

		private boolean isOfStack(ImagePlus imp) {
			ImageStack its = (ImageStack) get(ImagePlus.class, imp, "stack");
			return its != null && Opening.source(its) == stack.get();
		}

		/** Whether the image is at its z and time: a composite gets the other channels of its new place only as it is drawn there. */
		private boolean isAt(ImagePlus imp) {
			// (its fields: its methods ask for the stack's size, and so for this)
			Object channels = get(ImagePlus.class, imp, "nChannels"), at = get(ImagePlus.class, imp, "currentSlice");
			return channels != null && at != null && (n - 1) / (Integer) channels == ((Integer) at - 1) / (Integer) channels;
		}

		@Override
		public void left(UnreadPlane.Guard by) {
			empties.removeIf(r -> r.get() != null && processors(r.get()).contains(by.get()) && emptyOf(r.get()) == null);
		}

		/**
		 * Has the processor's plane read again, and shown; or the caller gets the exception. As ImageJ's own step has it, from the read to the
		 * drawing: another thread's step must not come between. Every error goes out by the one catch here, whether something was read or not:
		 * a run(...) and a macro's roiManager("Measure") have to end by each, and what ImageJ drops is to be told. So an Error goes out as an
		 * exception: ImageJ takes an OutOfMemoryError for its own, in run(...) and in commands as Scale, writes "Out of memory" to the Log and lets
		 * the macro go on, unless that has a thread of ImageJ's own.
		 * The others that have the processor too are for the caller to unlock.
		 */
		private void again(UnreadPlane.Guard by, ImagePlus imp, StackTraceElement[] trace, List<ImagePlus> others) {
			synchronized (imp != null ? imp : by) {
				ImageProcessor ip = by.get();
				if (by.empty != this || ip == null) return;
				ParallelVirtualStack its = stack.get();
				// (who presses the ROI Manager's Measure, say, would see nothing happen else: also as that, or a plugin's button, has a run(...) measure,
				// which hands the exception on to them, see OfCommand. Asked before, as a macro's end is that of its batch mode)
				boolean dropped = isDropped(trace), tells = imp != null && (dropped && commandsRun(trace) >= 0 ? isSeen(imp, trace) : (dropped || has(trace, ROIS, "multiMeasure")) && mayTell(imp, trace));
				boolean anew = mayComeAgain(trace);
				Object pixels;
				long from = System.nanoTime();
				boolean waits = around || from - until < 0;
				RuntimeException gone = new IllegalStateException(why + (waits ? " (Go to another slice and back to read it again.)" : ""));
				FINISHES.set(Boolean.FALSE);
				try {
					if (its == null || waits) throw gone;
					pixels = its.again(plane, gone);
				}
				catch (RuntimeException | Error still) {
					long to = System.nanoTime();
					// (gone: nothing was read)
					if (still != gone && to - from > 1_000_000_000L) until = to + 3 * (to - from);
					// (each that has the processor: which one ImageJ has locked cannot be told)
					if (imp != null) {
						unlocks(imp, trace);
						for (ImagePlus i : images()) if (i != imp && processors(i).contains(ip)) others.add(i);
					}
					String is = still == gone ? why : why(file, still);
					// (ThreadDeath: ImageJ stops the thread)
					Throwable lost = still instanceof Error && !(still instanceof ThreadDeath) ? new IllegalStateException(is, still) : still;
					if (dropped && log(is, true)) logged.set(lost);
					Throwable e = out(file, lost);
					if (tells) tell(imp, isOfStack(imp) ? n : (Integer) get(ImagePlus.class, imp, "currentSlice"), file, is, anew && open.get() == 0);
					if (e instanceof Error) throw (Error) e;
					throw (RuntimeException) e;
				}
				finally {
					FINISHES.remove();
				}
				give(ip, pixels);
				if (imp == null) return;
				if (imp instanceof CompositeImage) allChannels(imp);
				imp.updateAndRepaintWindow();
			}
		}
	}

	/** The image's processors: ImageJ's own of the slice, and a composite's of the channels. */
	static List<Object> processors(ImagePlus imp) {
		List<Object> all = new ArrayList<Object>();
		all.add(get(ImagePlus.class, imp, "ip"));
		Object[] channels = imp instanceof CompositeImage ? (Object[]) get(CompositeImage.class, imp, "cip") : null;
		if (channels != null) all.addAll(Arrays.asList(channels));
		return all;
	}

	/** That of them which has an empty plane, or null. */
	private static UnreadPlane.Guard emptyOf(ImagePlus imp) {
		for (Object ip : processors(imp)) {
			UnreadPlane.Guard by = UnreadPlane.emptyOf((ImageProcessor) ip);
			if (by != null) return by;
		}
		return null;
	}

	/** The images that came to an empty plane last, or are about to: a step of the window's is noted here before ImageJ has put the plane into the image. */
	private final List<WeakReference<ImagePlus>> empties = new CopyOnWriteArrayList<WeakReference<ImagePlus>>();

	private void keeps(ImagePlus imp) {
		if (imp == null) return;
		empties.add(new WeakReference<ImagePlus>(imp));
		// (anew: another thread may just be about to forget that one, as the image had gone on for a moment)
		int last = empties.size() - 1;
		for (WeakReference<ImagePlus> r : empties.subList(0, Math.max(0, last))) if (r.get() == imp || r.get() == null) empties.remove(r);
	}

	/** Whether an image may show an empty plane of the stack's. */
	public boolean hasEmpty() {
		return !empties.isEmpty();
	}

	/** Forgets the images that show one no more: by the thread that has the image's lock, as another thread cannot tell whether a step is under way. ImageJ's own step asks for the stack's size: so none stays for long. */
	private boolean shows() {
		for (WeakReference<ImagePlus> r : empties) {
			ImagePlus imp = r.get();
			if (imp == null || Thread.holdsLock(imp) && emptyOf(imp) == null) empties.remove(r);
		}
		return hasEmpty();
	}

	/**
	 * Whether who asks a processor for its pixels takes them for data, and must not have
	 * an empty plane: a macro, a command, a script or plugin (also one that ImageJ tells of each
	 * change of the image) and the ROI Manager's Measure.
	 * Not ImageJ's image itself, for its next step and its picture, nor who only shows it: the window
	 * with the mouse over it, and ImageJ's own that set its contrast or follow the image. ImageJ's commands take the processor also for its colors and range:
	 * so they are asked once they take pixels. Who else takes it (a script, a
	 * plugin's filter, a macro's getPixel) can read it in ways that nobody sees.
	 */
	private static boolean takesData(StackTraceElement[] trace) {
		// (a thread of ImageJ's own begins in Java's Thread; from outside Java, as MATLAB and Python can call, there is nobody before ImageJ's method)
		StackTraceElement first = trace[trace.length - 1];
		boolean outside = !first.getClassName().startsWith("java.") && !isOurs(first);
		int k = 0;
		while (k < trace.length && (isOurs(trace[k]) || trace[k].getClassName().startsWith("ij.process."))) k++;
		boolean handed = k < trace.length && trace[k].getClassName().equals("ij.ImagePlus") && trace[k].getMethodName().equals("getProcessor");
		for (; k < trace.length; k++) {
			String c = trace[k].getClassName();
			if (!c.equals("ij.ImagePlus") && !c.equals("ij.CompositeImage") && !c.equals("ij.ImageStack") && !c.startsWith("ij.process.") && !isOurs(trace[k])) break;
			if (SHOWS.contains(trace[k].getMethodName())) return false;
		}
		if (k == trace.length) return outside;
		String by = trace[k].getClassName();
		if (handed && (LOOKS.contains(by) || by.equals(TRACKING) && trace[k].getMethodName().equals("sliceChanged") && k + 1 < trace.length && TRACKS.contains(trace[k + 1].getClassName()))) return false;
		if (handed && by.startsWith("ij.") && !READS.contains(by) && !(by.equals("ij.macro.Functions") && trace[k].getMethodName().equals("getProcessor") && trace[k + 1].getMethodName().equals("getPixel"))
			&& !(by.equals("ij.plugin.filter.PlugInFilterRunner") && has(trace, "ij.IJ", "runUserPlugIn"))) return false;
		for (; k < trace.length; k++) {
			String c = trace[k].getClassName();
			if (c.equals("ij.gui.ImageCanvas") || c.equals("ij.gui.ImageWindow") || c.equals("ij.gui.StackWindow") || c.equals("ij.gui.Toolbar") || c.startsWith("ij.plugin.frame.") && !c.startsWith(ROIS)) return false;
			if (c.startsWith(ROIS) || c.startsWith("ij.macro.") || c.equals("ij.Executer")) return true;
			if (!c.startsWith("ij.") && !isOurs(trace[k]) && !c.startsWith("java.") && !c.startsWith("javax.") && !c.startsWith("sun.") && !c.startsWith("jdk.") && !c.startsWith("net.imagej.legacy.")) return true;
		}
		return outside;
	}

	/**
	 * Classes of Fiji's that ask for the processor and take no pixels. The first does so before each of ImageJ2's commands and
	 * scripts, whether that wants an image or not: it is they who take them. The others follow an image, for a tool say, and only
	 * look whether it is another processor: also at each turn of the wheel before ImageJ's window has it, which would never leave the slice.
	 */
	private static final Set<String> LOOKS = new HashSet<String>(Arrays.asList("net.imagej.legacy.plugin.ActiveImagePlusPreprocessor", "fiji.tool.SliceObserver", "fiji.util.CurrentSlice"));

	/**
	 * Fiji's tools of this class are handed the processor by its sliceChanged, which these three call from their own, and make no use of it. Another
	 * plugin's tool can read it, also by the methods that nobody sees: if it has no sliceChanged of its own, that of the class is called by SliceObserver.
	 */
	private static final String TRACKING = "fiji.tool.AbstractTrackingTool";
	private static final Set<String> TRACKS = new HashSet<String>(Arrays.asList("sc.fiji.timelapse.LOI_Interpolator_Tool", "sc.fiji.timelapse.Peak_Counter_Tool", "selection.Select_Points"));

	/** ImageJ's commands that read the processor they are handed by methods that cannot be overridden (get, getf, getInterpolatedValue), or by createMask. */
	private static final Set<String> READS = new HashSet<String>(Arrays.asList("ij.plugin.Thresholder", "ij.plugin.Straightener", "ij.plugin.Binner", "ij.plugin.PNM_Writer", "ij.gui.ProfilePlot", "ij.gui.Line"));

	/** What ImageJ's image does with its processor's pixels for itself. */
	private static final Set<String> SHOWS = new HashSet<String>(Arrays.asList("setSlice", "getStack", "getImageStack", "setStack", "setProcessor", "setImage", "updateAndDraw", "updateImage", "getImage", "getFileInfo", "setup"));

	/** Whether a stack that a plugin has around this one makes the step: its image is none of this one's. */
	private static boolean aroundOurs(StackTraceElement[] trace) {
		int k = 0;
		while (k < trace.length && isOurs(trace[k])) k++;
		if (k == trace.length || trace[k].getClassName().startsWith("ij.")) return false;
		while (k < trace.length && !trace[k].getClassName().startsWith("ij.")) k++;
		return k < trace.length && trace[k].getClassName().equals("ij.ImagePlus") && trace[k].getMethodName().equals("setSlice");
	}

	/** The image of such a stack, if it is shown: who has its lock makes the step. Its window would keep the picture before under the new slice number, without a word. */
	private void step(String file, Throwable e, StackTraceElement[] trace, Supplier<ImageProcessor> empty) {
		for (Window w : Window.getWindows()) {
			ImagePlus imp = w instanceof ImageWindow ? ((ImageWindow) w).getImagePlus() : null;
			if (imp == null || !Thread.holdsLock(imp)) continue;
			ImageProcessor ip = (ImageProcessor) get(ImagePlus.class, imp, "ip");
			ImageProcessor plane = empty.get();
			boolean same = ip instanceof UnreadPlane.Plane && ip.getClass().getSuperclass() == plane.getClass().getSuperclass() && ip.getWidth() == plane.getWidth() && ip.getHeight() == plane.getHeight();
			if (same) {
				give(ip, UnreadPlane.raw(plane));
				if (imp.getWindow() instanceof StackWindow) ((StackWindow) imp.getWindow()).updateSliceSelector();
				imp.updateAndRepaintWindow();
			}
			String why = why(file, e);
			log(why, false);
			int at = imp.getCurrentSlice();
			if (!mayTell(imp, trace)) return;
			if (same) tell(imp, at, file, why, isDropped(trace) && mayComeAgain(trace));
			// (each time: each such picture is a wrong one. ImageJ's setSlice reads only when it comes from another slice, so no message brings the next)
			else if (open.get() == 0) show(at, "Slice " + at + ": " + why + STAYS, () -> isInWindow(imp));
			return;
		}
	}

	/**
	 * ImageJ's setSlice and setPosition do nothing at the slice where the image is: a macro that is
	 * started again there would measure the empty plane. But they ask the stack for its size, or
	 * whether it is virtual, on their way: then the slice is read again, and shown, or the caller
	 * gets the exception as the first time. Not for the window's own steps, which only show it.
	 * The ROI Manager's Multi Measure too asks for the size, before its first step, which
	 * would read nothing if the window rests at the first slice.
	 */
	public void asked(ParallelVirtualStack stack) {
		if (FINISHES.get() != null) return;
		if (!shows()) return;
		StackTraceElement[] trace = trace();
		int k = 0;
		while (k < trace.length && (isOurs(trace[k]) || trace[k].getClassName().equals("ij.ImageStack"))) k++; // (its size(), see Opening.Planes)
		boolean draws = false, again = false, position = false, all = false;
		if (k + 1 < trace.length && takesPictures(trace, k)) all = again = true;
		else if (k + 1 < trace.length && trace[k].getMethodName().equals("getStackSize")) {
			int by = k + 1;
			// (an image that was shown while it was read, see Opening, has a getCurrentSlice of its own before ImageJ's)
			while (by < trace.length - 1 && trace[by].getMethodName().equals("getCurrentSlice")) by++;
			String c = trace[by].getClassName(), m = trace[by].getMethodName();
			position = by > k + 1 && c.equals("ij.gui.StackWindow") && m.equals("setPosition");
			all = by == k + 1 && c.equals(ROIS) && m.equals("multiMeasure");
			again = position || all;
		}
		for (int i = k; !again && i < trace.length; i++) {
			String c = trace[i].getClassName(), m = trace[i].getMethodName();
			if (!c.equals("ij.ImagePlus") && !c.equals("ij.CompositeImage") && !isOurs(trace[i])) break;
			draws |= m.equals("updateAndRepaintWindow");
			if (c.equals("ij.ImagePlus") && m.equals("setSlice")) {
				if (!draws) return;
				again = true;
			}
		}
		if (!again || isTheWindows(trace, false)) return;
		if ((position || all) && windowsOf(stack) > 1) return; // (which one asks cannot be told)
		for (WeakReference<ImagePlus> r : empties) {
			ImagePlus imp = r.get();
			if (imp == null || (position ? to(imp) != imp.getCurrentSlice() : !all && !Thread.holdsLock(imp))) continue;
			List<ImagePlus> others = new ArrayList<ImagePlus>();
			try {
				synchronized (imp) {
					UnreadPlane.Guard by = emptyOf(imp);
					if (by != null && (by.get() == get(ImagePlus.class, imp, "ip") || ((Lost) by.empty).isAt(imp))) ((Lost) by.empty).again(by, imp, trace, others);
				}
			}
			finally {
				unlocks(others, imp, trace);
			}
			return;
		}
	}

	/** ImageJ's commands that take the image's picture of each place, the first one from the window: nobody sees that they do. They ask for the size before. */
	private static boolean takesPictures(StackTraceElement[] trace, int k) {
		while (k < trace.length && trace[k].getClassName().equals("ij.ImagePlus")) k++;
		return k < trace.length && (trace[k].getClassName().equals("ij.plugin.RGBStackConverter") || trace[k].getClassName().equals("ij.plugin.filter.AVI_Writer"));
	}

	/** Where the image's window is to go, whose setPosition is under way: the image itself may not have noted it yet (see Opening). */
	private static int to(ImagePlus imp) {
		Object[] at = new Object[3];
		for (int i = 0; i < 3; i++) at[i] = get(StackWindow.class, imp.getWindow(), new String[] { "c", "z", "t" }[i]);
		for (Object i : at) if (i == null) return imp.getStackIndex(imp.getC(), imp.getZ(), imp.getT());
		return imp.getStackIndex((Integer) at[0], (Integer) at[1], (Integer) at[2]);
	}

	private static String why(String file, Throwable e) {
		String is = e.getMessage() != null ? e.getMessage() : e.toString();
		if (e instanceof OutOfMemoryError) is = "Not enough memory to read the plane: " + is;
		return is.contains(file) ? is : file + ": " + is;
	}

	/** A line for the Log; false if it is there and not to come again. */
	private boolean log(String why, boolean again) {
		synchronized (told) {
			if (!told.add("Log: " + why) && !again) return false;
		}
		FolderPrefetch.logUnlocked(why);
		return true;
	}

	private boolean isNew(String why) {
		synchronized (told) {
			return told.add(key(why));
		}
	}

	private static String key(String cause) {
		// (a Zarr's errors name the chunk's file, another one a few planes on)
		return cause.replaceAll("[0-9]+", "");
	}

	/** Later, as the step holds the image's lock and the message waits for the user. And not by IJ.error, which would abort a macro that has nothing to do with it. */
	private void show(int n, String message, Supplier<Boolean> stillThere) {
		toldAt.put(n, System.nanoTime());
		open.incrementAndGet();
		boolean asked = false;
		try {
			EventQueue.invokeLater(() -> {
				try {
					if (stillThere.get()) IJ.showMessage("Parallel Fiji Visualizer", message);
				}
				finally {
					open.decrementAndGet();
					// (not if left has forgotten it meanwhile: that is to be told next)
					toldAt.replace(n, System.nanoTime());
				}
			});
			asked = true;
		}
		finally {
			// (no memory for it: or no other message would ever come)
			if (!asked) {
				open.decrementAndGet();
				toldAt.remove(n);
			}
		}
	}

	// --- The picture before, which a window keeps ---

	/** The slices whose exception went to the caller since the last look at the windows, and their files' errors. */
	private final Map<Integer, String> lost = new TreeMap<Integer, String>();
	private boolean looks;
	/** The messages that are asked for or open, on any stack. */
	private static final AtomicInteger open = new AtomicInteger();
	/** When a message on a slice was last there (System.nanoTime): who asks for it on and on has one in 10 s. */
	private final Map<Integer, Long> toldAt = new ConcurrentHashMap<Integer, Long>();

	/**
	 * For the image that was to go to slice n of the stack and could not be given the empty
	 * plane, as it was not found, there was no memory for that, or ImageJ's fields are not
	 * those known here: it has the new slice number, and keeps the picture before. So a little later,
	 * when the caller may have gone on to another slice, the windows are looked
	 * at, and a message says so if one is at it still; not once for each cause, as
	 * each such picture is wrong. Whether the window does have another's is not
	 * asked: the message says that it may. Nothing waits for it.
	 */
	private void left(ImageStack stack, int n, String file, Throwable e) {
		boolean mine = false;
		try {
			if (GraphicsEnvironment.isHeadless()) return;
			// (ImageJ's setSlice reads only when it comes from another slice: the picture is another wrong
			// one than that told of, also within the 10 s. Not so for CompositeImage, which reads at each
			// drawing until it has all channels: box after box would come)
			if (has(new Throwable().getStackTrace(), "ij.ImagePlus", "setSlice")) toldAt.remove(n);
			synchronized (lost) {
				lost.put(n, why(file, e));
				if (looks) return;
				looks = mine = true;
			}
			WeakReference<ImageStack> its = new WeakReference<ImageStack>(stack);
			new Timer(200, t -> {
				boolean done = false;
				try {
					done = look(its);
				}
				catch (Throwable again) {
					// (Swing would never call it again)
				}
				if (done) ((Timer) t.getSource()).stop();
			}).start();
		}
		catch (Throwable none) {
			// (no memory for it: the caller throws e, and the next failure starts another timer)
			if (mine) synchronized (lost) {
				looks = false;
			}
		}
	}

	/** On the event thread, and without the image's lock, which a reader may have for long, and ImageJ's of its list of windows. False to look again later. */
	private boolean look(WeakReference<ImageStack> its) {
		// (one message at a time; and in batch mode an image has its window only at the end)
		if (its.get() != null && (open.get() > 0 || Interpreter.isBatchMode())) return false;
		Map<Integer, String> now;
		synchronized (lost) {
			now = new TreeMap<Integer, String>(lost);
			lost.clear();
			looks = false;
		}
		ImageStack stack = its.get();
		if (stack == null) return true;
		try {
			tellWhoStays(stack, now);
			return true;
		}
		catch (Throwable again) {
			// (no memory, say)
			synchronized (lost) {
				now.forEach(lost::putIfAbsent);
				looks = true;
			}
			return false;
		}
	}

	private void tellWhoStays(ImageStack stack, Map<Integer, String> now) {
		for (Window w : Window.getWindows()) {
			if (!(w instanceof ImageWindow) || ((ImageWindow) w).isClosed()) continue;
			ImagePlus imp = ((ImageWindow) w).getImagePlus();
			if (imp == null || imp.getWindow() != w || Opening.source((ImageStack) get(ImagePlus.class, imp, "stack")) != stack) continue;
			for (Map.Entry<Integer, String> e : now.entrySet()) {
				Long at = toldAt.get(e.getKey());
				if (!isAt(imp, e.getKey()) || at != null && System.nanoTime() - at < 10_000_000_000L) continue;
				log(e.getValue(), false);
				show(e.getKey(), "Slice " + e.getKey() + ": " + e.getValue() + STAYS, () -> true);
			}
		}
	}

	/** Whether the image is at slice n, or a composite at its z and t: it reads every channel there. */
	private static boolean isAt(ImagePlus imp, int n) {
		int channels = imp.getDisplayMode() == IJ.COMPOSITE ? imp.getNChannels() : 1;
		return (n - 1) / channels == (imp.getCurrentSlice() - 1) / channels;
	}

	/** e, the failure of a plane, for who asked for it: if that is a command of a run(...), so that it ends the caller too. A macro whose roiManager("Measure") it is ends here. */
	public Throwable toCaller(String file, Throwable e) {
		// (of a slice tried again: Lost.again sees to it)
		return Boolean.FALSE.equals(FINISHES.get()) ? e : out(file, e);
	}

	private Throwable out(String file, Throwable e) {
		try {
			StackTraceElement[] trace = trace();
			endWaiting(trace, why(file, e), logged.get() == e);
			if (e instanceof RuntimeException && !(e instanceof OfCommand) && commandsRun(trace) >= 0) return new OfCommand(why(file, e), (RuntimeException) e, told, logged.get() == e);
		}
		catch (Throwable none) {
			// (no memory for it: e itself)
		}
		finally {
			logged.remove();
		}
		return e;
	}

	/**
	 * ImageJ's run(...) shows the exception of the command it runs, and returns: a
	 * macro or script would go on, and measure the plane shown before as this
	 * one. ImageJ's own way to end them is a mark for all threads, which could
	 * cancel what another one runs. But it asks this exception for its text, on
	 * the thread and at the place of the run(...): there it goes on to the script
	 * or plugin that called it, as from any other method.
	 * <p>
	 * A macro is ended quietly instead, while ImageJ shows the exception: one that
	 * came to its interpreter could have ImageJ stop the threads of all macros. If it
	 * cannot be told from others that run, it goes on, and the Log says so.
	 */
	private static final class OfCommand extends RuntimeException {
		private static final long serialVersionUID = 1L;
		private final String why;
		private final RuntimeException e;
		private final Set<String> told;
		private boolean isLogged;

		OfCommand(String why, RuntimeException e, Set<String> told, boolean isLogged) {
			super(e.getMessage(), e);
			this.why = why;
			this.e = e;
			this.told = told;
			this.isLogged = isLogged;
			setStackTrace(e.getStackTrace());
		}

		@Override
		public String toString() {
			return e.toString();
		}

		@Override
		public void printStackTrace(PrintWriter w) {
			if (goesOn()) throw this;
			e.printStackTrace(w);
		}

		/** Whether ImageJ's run(...) asks, for a script or plugin that called it. */
		private boolean goesOn() {
			try {
				StackTraceElement[] here = new Throwable().getStackTrace();
				int run = here[2].getClassName().equals("ij.Executer") ? commandsRun(here) : -1;
				if (run < 0) return false; // (it only prints, or runs a command of the user's own)
				// (called from outside Java, as MATLAB can, it has nobody before it)
				boolean macro = run + 1 < here.length && here[run + 1].getClassName().equals("ij.macro.Functions");
				String then = !macro ? "" : endMacro(why, Thread.currentThread()) ? ENDED : GOES_ON;
				if (!isLogged) FolderPrefetch.log(why + then);
				else if (macro) FolderPrefetch.log(then.substring(1));
				isLogged = true;
				synchronized (told) {
					told.add("Log: " + why); // (see log)
				}
				if (!macro) {
					// (what run(...) does at its end)
					Macro.setOptions(null);
					set("macroRunning", false);
					// (and run(imp, ...): or imp stays this thread's current image, whichever is
					// chosen next. In batch mode that before it is not known: it stays)
					if (here[run - 1].getClassName().equals("ij.IJ") && !Interpreter.isBatchMode()) WindowManager.setTempCurrentImage(null);
				}
				return !macro;
			}
			catch (Throwable none) {
				return false;
			}
		}
	}

	/**
	 * A macro's roiManager("Measure") waits while the event thread measures, and ImageJ
	 * drops what fails there: the macro would go on without the rest of the rows, and
	 * could measure the empty slice. So it is ended, as by a run(...). If several wait, it
	 * cannot be told whose measurement this is: then none is, and the Log says so. A
	 * script or plugin that waits is not touched: ImageJ has no way to tell it.
	 * The line has the reason too, unless that is the line just before (isLogged).
	 */
	private void endWaiting(StackTraceElement[] trace, String why, boolean isLogged) {
		int k = 0;
		while (k < trace.length && !(trace[k].getClassName().equals(ROIS) && trace[k].getMethodName().equals("measure"))) k++;
		if (k + 1 >= trace.length || !trace[k + 1].getClassName().startsWith(ROIS + "$") || !EventQueue.isDispatchThread()) return;
		int waiting = 0;
		Thread macro = null;
		for (Map.Entry<Thread, StackTraceElement[]> t : Thread.getAllStackTraces().entrySet()) {
			StackTraceElement[] its = t.getValue();
			int i = 0;
			while (i < its.length && !(its[i].getClassName().equals("java.awt.EventQueue") && its[i].getMethodName().equals("invokeAndWait"))) i++;
			while (i < its.length && its[i].getClassName().equals("java.awt.EventQueue")) i++;
			if (i >= its.length || !its[i].getClassName().equals(ROIS) || !its[i].getMethodName().equals("runCommand")) continue;
			while (i < its.length && its[i].getClassName().equals(ROIS)) i++;
			waiting++;
			if (i < its.length && its[i].getClassName().equals("ij.macro.Functions")) macro = t.getKey();
		}
		if (macro == null) return;
		String then = waiting == 1 && endMacro(why, macro) ? ENDED : GOES_ON;
		synchronized (told) {
			told.add("Log: " + why); // (see log)
		}
		FolderPrefetch.logUnlocked(isLogged ? then.substring(1) : why + then);
	}

	/** Ends the macro whose run(...) or roiManager(...) the thread is in, and no other; false if it cannot be told. */
	private static boolean endMacro(String why, Thread thread) {
		Interpreter its = macroOf(thread);
		if (its == null) return false;
		its.setIgnoreErrors(true);
		try {
			its.abort(why);
		}
		catch (RuntimeException e) {
			// (it is marked as ended before it draws what it has changed in an image, which can fail as well)
		}
		finally {
			// (or a for (;;) would go round for ever: it ends by the errors that it makes now, which are not shown)
			its.setIgnoreErrors(false);
		}
		return true;
	}

	/**
	 * The interpreter of the macro that the thread is in. ImageJ keeps only that
	 * of the last run(...), or of the last macro started. So between two looks at it,
	 * which must agree, no other thread's macro may be where it sets it; and
	 * the last run(...) must be this thread's. (Another thread that waits is in none: the
	 * last may be long over.) Several times, as another one could come
	 * and go just between. Null if it cannot be told.
	 */
	private static Interpreter macroOf(Thread thread) {
		Interpreter its = null;
		for (int k = 0; k < 4; k++) {
			Object command = get("macroInterpreter"), last = Interpreter.getInstance();
			boolean others = false, othersCommand = false;
			for (Map.Entry<Thread, StackTraceElement[]> t : Thread.getAllStackTraces().entrySet()) {
				if (t.getKey() == thread || !has(t.getValue(), "ij.macro.Interpreter", null)) continue;
				others = true;
				othersCommand |= has(t.getValue(), "ij.IJ", "run") || has(t.getValue(), "ij.IJ", "getImage");
			}
			Object now = null;
			if (thread == Thread.currentThread() && command != null && !othersCommand && get("macroInterpreter") == command && get("previousThread") == thread) now = command;
			else if (!others && Interpreter.getInstance() == last) now = last;
			if (now == null || its != null && now != its) return null;
			its = (Interpreter) now;
		}
		return its;
	}

	/** A field that ImageJ keeps to itself; null if it cannot be read. */
	private static Object get(String field) {
		return get(IJ.class, null, field);
	}

	private static Object get(Class<?> c, Object of, String field) {
		if (of == null && c != IJ.class) return null;
		try {
			Field f = c.getDeclaredField(field);
			f.setAccessible(true);
			return f.get(of);
		}
		catch (ReflectiveOperationException | RuntimeException e) {
			return null;
		}
	}

	private static boolean put(Class<?> c, Object of, String field, Object value) {
		try {
			Field f = c.getDeclaredField(field);
			f.setAccessible(true);
			f.set(of, value);
			return true;
		}
		catch (ReflectiveOperationException | RuntimeException e) {
			return false;
		}
	}

	private static void set(String field, Object value) {
		try {
			Field f = IJ.class.getDeclaredField(field);
			f.setAccessible(true);
			f.set(null, value);
		}
		catch (ReflectiveOperationException | RuntimeException e) {
			// (the next command sets it)
		}
	}

	/** Where in the trace the run(...) is that runs the command under way (its outermost frame), or -1. */
	private static int commandsRun(StackTraceElement[] trace) {
		int k = 0;
		while (k < trace.length && !trace[k].getClassName().equals("ij.Executer")) k++;
		while (k < trace.length && trace[k].getClassName().equals("ij.Executer")) k++;
		int run = -1;
		for (; k < trace.length && trace[k].getClassName().equals("ij.IJ"); k++) run = k;
		return run;
	}

	/** Whether the class is in the trace, in that method if one is given. */
	private static boolean has(StackTraceElement[] trace, String type, String method) {
		for (StackTraceElement f : trace) if (f.getClassName().equals(type) && (method == null || f.getMethodName().equals(method))) return true;
		return false;
	}

	/**
	 * Whether the slider's thread or the wheel of ImageJ's window asked for the
	 * plane, or that of an image that was shown while it was read (see Opening),
	 * or a key or Play (ImageJ's Animator), a click in the ROI Manager's list or with the
	 * point tool that goes on to the next slice, or
	 * Delete Slice, with nothing but ImageJ's own way there between: with a
	 * macro, another command or a plugin on the way, that one gets the exception.
	 * A composite's channels are read only to be shown: also as the window is painted, and
	 * by the threads of the windows that set its contrast, which an exception would end.
	 */
	private static boolean isTheWindows(StackTraceElement[] trace, boolean composite) {
		boolean window = false;
		for (StackTraceElement f : trace) {
			String c = f.getClassName(), m = f.getMethodName();
			if (c.equals("ij.gui.StackWindow")) window |= m.equals("run") || m.equals("mouseWheelMoved");
			else if (m.equals("mouseWheelMoved") && isTurned(c)) window = true;
			else if (c.equals(OPENING + "$Steps")) window |= m.equals("run"); // (the wheel's own thread)
			// (a key and Play have a thread of their own, without a run(...). One that nobody here has called comes from outside
			// Java, as MATLAB's can; the wheel over a hyperstack and the point tool have one too, and their own line)
			else if (c.equals("ij.plugin.Animator") || c.equals("ij.plugin.StackEditor")) window |= commandsRun(trace) < 0;
			else if (c.equals("ij.gui.ImageCanvas") && (composite || window || m.equals("handleRoiMouseDown"))) window = true;
			// (that it went to a ROI's slice: not its Measure and Multi Measure, which go through the slices on the
			// same thread, and would take an empty plane for data)
			else if (c.equals(ROIS)) window |= m.equals("valueChanged");
			else if (composite && (c.equals("ij.plugin.frame.ContrastAdjuster") || c.equals("ij.plugin.frame.ThresholdAdjuster") || c.equals("ij.plugin.frame.Channels"))) window = true;
			else if (!isOnTheWay(c) && !c.equals("ij.IJ") && !c.equals("ij.Executer")) return false;
		}
		return window;
	}

	/**
	 * Whether c is a class of the window that the wheel is turned over now: some
	 * plugins have a stack window of their own (VIB's Scrollable StackWindow, the
	 * Segmentation Editor's, Sync Win's), which makes the step itself, or has
	 * ImageJ's make it and then does more. A plugin's listener that is no such
	 * window gets the exception.
	 */
	private static boolean isTurned(String c) {
		AWTEvent e = EventQueue.getCurrentEvent();
		if (!(e instanceof MouseWheelEvent)) return false;
		// (over the picture the event is the canvas's)
		Component at = ((MouseWheelEvent) e).getComponent();
		Window w = at instanceof Window ? (Window) at : SwingUtilities.getWindowAncestor(at);
		if (!(w instanceof StackWindow)) return false;
		for (Class<?> k = w.getClass(); k != StackWindow.class; k = k.getSuperclass()) if (k.getName().equals(c)) return true;
		return false;
	}

	private static boolean isOnTheWay(String c) {
		// (some builds of Java 8 show the classes made for lambdas too)
		int lambda = c.indexOf("$$Lambda");
		if (lambda > 0) c = c.substring(0, lambda);
		// (Background's listener takes the wheel to ImageJ's window once the image was saved, and that of Fiji's tools once one was started)
		if (c.equals(Background.class.getName()) || c.equals(Background.MouseWheelProxyIfNotConsumed.class.getName()) || c.equals(Background.TOOLS_WHEEL)) return true;
		// (it has the other windows make the step of the one that is moved)
		if (c.equals("ij.plugin.frame.SyncWindows")) return true;
		// (not ProgressEstimator, through which Opening reads a plane itself: while the image is read a failure there is none yet)
		if (c.equals(OPENING) || c.equals(OPENING + "$Image") || c.equals(OPENING + "$Composite") || c.equals(OPENING + "$Planes")) return true;
		return c.equals(FailedStep.class.getName()) || c.equals("ij.ParallelVirtualStack") || c.equals("ij.ImagePlus") || c.equals("ij.CompositeImage") || c.equals("ij.ImageStack") || c.equals("ij.gui.ImageWindow")
			|| c.startsWith("java.") || c.startsWith("javax.swing.") || c.startsWith("sun.") || c.startsWith("jdk.internal.");   // (the event thread)
	}
}
