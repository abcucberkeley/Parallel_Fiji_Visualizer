package edu.abc.berkeley;

import java.awt.AWTEvent;
import java.awt.Component;
import java.awt.EventQueue;
import java.awt.GraphicsEnvironment;
import java.awt.Window;
import java.awt.event.MouseWheelEvent;
import java.io.PrintWriter;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import javax.swing.SwingUtilities;
import javax.swing.Timer;

import ij.IJ;
import ij.ImagePlus;
import ij.ImageStack;
import ij.Macro;
import ij.ParallelVirtualStack;
import ij.WindowManager;
import ij.gui.ImageWindow;
import ij.gui.StackWindow;
import ij.macro.Interpreter;

/**
 * Says why when a window's step comes to a plane of a virtual stack that
 * cannot be read. ImageJ does not: the exception ends the thread that follows
 * the window's slider, or is lost in the event thread, and all the user sees is
 * a slider that no longer moves the image (that of an image that was shown while
 * it was read, see Opening, does). The exception goes on as it is. One for each
 * stack; nothing here is called by a step that succeeds.
 */
public final class FailedStep {
	private static final String OPENING = Opening.class.getName();
	private static final String STAYS = "\n \nThe window may still show the plane before, under the new slice number: do not measure in it.";

	private final Set<String> told = new HashSet<String>();

	/**
	 * After slice n of the stack could not be read from the file, because of e,
	 * which goes to the caller: a message, once for each cause, if a window's slider
	 * or the wheel asked for it. Else, or of the same cause again, see left.
	 */
	public void tell(ImageStack stack, int n, String file, Throwable e) {
		try {
			String why = why(file, e);
			if (!isTheWindows(false) || !isNew(why)) {
				left(stack, n, file, e);
				return;
			}
			String then = isOpenings() ? "The slider still goes to other planes. If they fail too, open the file again."
				: "Its slider may not move the image any more. Open the file again.";
			show(n, why + STAYS + "\n" + then);
		}
		catch (Throwable none) {
			// (no memory for the message either: the caller throws e)
		}
	}

	/**
	 * The same of slice n, one file of a folder's stack. True if the window asked for
	 * the plane, or a key or Play did for it, which then is to show an empty one in
	 * its place: the other files can still be shown. The Log names each such file.
	 * Else e is to be thrown as toCaller gives it.
	 */
	public boolean tellOfOne(int n, String file, Throwable e) {
		try {
			if (!isTheWindows(true)) return false;
			String why = why(file, e);
			if (!logOnce(why)) return true;
			if (isNew(why)) show(n, why + "\n \nThe window shows an empty plane in its place: do not measure in it."
				+ "\nThe Log lists other files of which this is so. The rest of the folder can be shown.");
			return true;
		}
		catch (Throwable none) {
			return false;
		}
	}

	private static String why(String file, Throwable e) {
		String is = e.getMessage() != null ? e.getMessage() : e.toString();
		if (e instanceof OutOfMemoryError) is = "Not enough memory to read the plane: " + is;
		return is.contains(file) ? is : file + ": " + is;
	}

	/** A line for the Log; false if it is there. */
	private boolean logOnce(String why) {
		synchronized (told) {
			if (!told.add("Log: " + why)) return false;
		}
		FolderPrefetch.logUnlocked(why);
		return true;
	}

	private boolean isNew(String why) {
		synchronized (told) {
			// (a Zarr's errors name the chunk's file, another one a few planes on)
			return told.add(why.replaceAll("[0-9]+", ""));
		}
	}

	/** Later, as the step holds the image's lock and the message waits for the user. And not by IJ.error, which would abort a macro that has nothing to do with it. */
	private void show(int n, String message) {
		toldAt.put(n, System.nanoTime());
		open.incrementAndGet();
		boolean asked = false;
		try {
			EventQueue.invokeLater(() -> {
				try {
					IJ.showMessage("Parallel Fiji Visualizer", message);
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
	 * The exception for slice n of the stack goes to the caller, whoever that is: a
	 * macro, a plugin, another window or a thread of theirs. ImageJ's image has the
	 * new slice number by then, and keeps the picture before. So a little later,
	 * when the caller may have gone on to another slice, the windows are looked
	 * at, and a message says so if one is at it still; not once for each cause, as
	 * each such picture is wrong. Whether the window does have another's is not
	 * asked: the message says that it may. Nothing waits for it. Opening's own
	 * reads ahead of a step are quiet: the step tells.
	 */
	public void left(ImageStack stack, int n, String file, Throwable e) {
		try {
			if (GraphicsEnvironment.isHeadless() || ProgressEstimator.isQuietThread()) return;
			// (ImageJ's setSlice reads only when it comes from another slice: the picture is another wrong
			// one than that told of, also within the 10 s. Not so for CompositeImage, which reads at each
			// drawing until it has all channels: box after box would come)
			if (has(new Throwable().getStackTrace(), "ij.ImagePlus", "setSlice")) toldAt.remove(n);
			synchronized (lost) {
				lost.put(n, why(file, e));
				if (looks) return;
				looks = true;
			}
			WeakReference<ImageStack> its = new WeakReference<ImageStack>(stack);
			new Timer(200, t -> {
				if (look(its)) ((Timer) t.getSource()).stop();
			}).start();
		}
		catch (Throwable none) {
			// (no memory for it: the caller throws e, and the next failure starts another timer)
			synchronized (lost) {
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
		for (Window w : Window.getWindows()) {
			if (!(w instanceof ImageWindow) || ((ImageWindow) w).isClosed()) continue;
			ImagePlus imp = ((ImageWindow) w).getImagePlus();
			if (imp == null || imp.getWindow() != w || Opening.source((ImageStack) get(ImagePlus.class, imp, "stack")) != stack) continue;
			for (Map.Entry<Integer, String> e : now.entrySet()) {
				Long at = toldAt.get(e.getKey());
				if (!isAt(imp, e.getKey()) || at != null && System.nanoTime() - at < 10_000_000_000L) continue;
				if (stack instanceof ParallelVirtualStack && ((ParallelVirtualStack) stack).isFolder()) logOnce(e.getValue());
				show(e.getKey(), e.getValue() + STAYS);
				return true;
			}
		}
		return true;
	}

	/** Whether the image is at slice n, or a composite at its z and t: it reads every channel there. */
	private static boolean isAt(ImagePlus imp, int n) {
		int channels = imp.getDisplayMode() == IJ.COMPOSITE ? imp.getNChannels() : 1;
		return (n - 1) / channels == (imp.getCurrentSlice() - 1) / channels;
	}

	/** e, the failure of a file of a folder's stack, for who asked for the plane: if that is a command of a run(...), so that it ends the caller too. */
	public static RuntimeException toCaller(String file, RuntimeException e) {
		try {
			if (!(e instanceof OfCommand) && commandsRun(new Throwable().getStackTrace()) >= 0) return new OfCommand(why(file, e), e);
		}
		catch (Throwable none) {
			// (no memory for it: e itself)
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
		private boolean isLogged;

		OfCommand(String why, RuntimeException e) {
			super(e.getMessage(), e);
			this.why = why;
			this.e = e;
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
				boolean macro = here[run + 1].getClassName().equals("ij.macro.Functions");
				String then = !macro ? "" : endMacro(why) ? "\nThe macro that came to it was ended."
					: "\nThe macro that came to it goes on, as others run beside it: do not use what it measures from here on.";
				if (!isLogged) FolderPrefetch.log(why + then);
				else if (macro) FolderPrefetch.log(then.substring(1));
				isLogged = true;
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

	/** Ends the macro whose run(...) this thread is in, and no other; false if it cannot be told. */
	private static boolean endMacro(String why) {
		Interpreter its = macroOfThisThread();
		if (its == null) return false;
		its.setIgnoreErrors(true);
		its.abort(why);
		// (or a for (;;) would go round for ever: it ends by the errors that it makes now, which are not shown)
		its.setIgnoreErrors(false);
		return true;
	}

	/**
	 * The interpreter of the run(...) that this thread is in. ImageJ keeps only that
	 * of the last run(...), or of the last macro started. So between two looks at it,
	 * which must agree, no other thread's macro may be where it sets it; and
	 * the last run(...) must be this thread's. Several times, as another one could come
	 * and go just between. Null if it cannot be told.
	 */
	private static Interpreter macroOfThisThread() {
		Interpreter its = null;
		for (int k = 0; k < 4; k++) {
			Object command = get("macroInterpreter"), last = Interpreter.getInstance();
			boolean others = false, othersCommand = false;
			for (Map.Entry<Thread, StackTraceElement[]> t : Thread.getAllStackTraces().entrySet()) {
				if (t.getKey() == Thread.currentThread() || !has(t.getValue(), "ij.macro.Interpreter", null)) continue;
				others = true;
				othersCommand |= has(t.getValue(), "ij.IJ", "run") || has(t.getValue(), "ij.IJ", "getImage");
			}
			Object now = null;
			if (command != null && !othersCommand && get("macroInterpreter") == command && get("previousThread") == Thread.currentThread()) now = command;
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
		try {
			Field f = c.getDeclaredField(field);
			f.setAccessible(true);
			return f.get(of);
		}
		catch (ReflectiveOperationException | RuntimeException e) {
			return null;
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
		for (; k < trace.length - 1 && trace[k].getClassName().equals("ij.IJ"); k++) run = k;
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
	 * or for a folder's also a key or Play (ImageJ's Animator), or a click in the
	 * ROI Manager's list, with nothing but ImageJ's own way there between: with a
	 * macro, another command or a plugin on the way, that one gets the exception.
	 */
	private static boolean isTheWindows(boolean ofAFolder) {
		boolean window = false;
		for (StackTraceElement f : new Throwable().getStackTrace()) {
			String c = f.getClassName(), m = f.getMethodName();
			if (c.equals("ij.gui.StackWindow")) window |= m.equals("run") || m.equals("mouseWheelMoved");
			else if (m.equals("mouseWheelMoved") && isTurned(c)) window = true;
			else if (c.equals(OPENING + "$Steps")) window |= m.equals("run"); // (the wheel's own thread)
			else if (ofAFolder && c.equals("ij.plugin.Animator")) window = true;
			// (that it went to a ROI's slice: not its Measure and Multi Measure, which go through the slices on the
			// same thread, and would take an empty plane for data)
			else if (c.equals("ij.plugin.frame.RoiManager")) window |= m.equals("valueChanged");
			else if (!isOnTheWay(c) && !(ofAFolder && (c.equals("ij.IJ") || c.equals("ij.Executer")))) return false;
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

	/** Whether the step is one of an image that was shown while it was read, by a thread of ours: the next movement starts another. */
	private static boolean isOpenings() {
		for (StackTraceElement f : new Throwable().getStackTrace())
			if (f.getClassName().equals(OPENING + "$Steps")) return true;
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
		return c.equals(FailedStep.class.getName()) || c.equals("ij.ParallelVirtualStack") || c.equals("ij.ImagePlus") || c.equals("ij.CompositeImage") || c.equals("ij.gui.ImageWindow")
			|| c.startsWith("java.") || c.startsWith("javax.swing.") || c.startsWith("sun.") || c.startsWith("jdk.internal.");   // (the event thread)
	}
}
