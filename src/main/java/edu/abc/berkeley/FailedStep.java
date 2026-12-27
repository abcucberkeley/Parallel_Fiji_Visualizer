package edu.abc.berkeley;

import java.awt.EventQueue;
import java.io.PrintWriter;
import java.lang.reflect.Field;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import ij.IJ;
import ij.Macro;
import ij.WindowManager;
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

	private final Set<String> told = new HashSet<String>();

	/** After a plane of the file could not be read, because of e: a message, once for each cause, if a window's slider or the wheel asked for it. */
	public void tell(String file, Throwable e) {
		try {
			if (!isTheWindows(false)) return;
			String why = why(file, e);
			String then = isOpenings() ? "The slider still goes to other planes. If they fail too, open the file again."
				: "Its slider may not move the image any more. Open the file again.";
			if (isNew(why)) show(why + "\n \nThe window may still show the plane before, under the new slice number: do not measure in it."
				+ "\n" + then);
		}
		catch (Throwable none) {
			// (no memory for the message either: the caller throws e)
		}
	}

	/**
	 * The same of one file of a folder's stack. True if the window asked for
	 * the plane, or a key or Play did for it, which then is to show an empty one in
	 * its place: the other files can still be shown. The Log names each such file.
	 * Else e is to be thrown as toCaller gives it.
	 */
	public boolean tellOfOne(String file, Throwable e) {
		try {
			if (!isTheWindows(true)) return false;
			String why = why(file, e);
			synchronized (told) {
				if (!told.add("Log: " + why)) return true;
			}
			FolderPrefetch.logUnlocked(why);
			if (isNew(why)) show(why + "\n \nThe window shows an empty plane in its place: do not measure in it."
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

	private boolean isNew(String why) {
		synchronized (told) {
			// (a Zarr's errors name the chunk's file, another one a few planes on)
			return told.add(why.replaceAll("[0-9]+", ""));
		}
	}

	/** Later, as the step holds the image's lock and the message waits for the user. And not by IJ.error, which would abort a macro that has nothing to do with it. */
	private static void show(String message) {
		EventQueue.invokeLater(() -> IJ.showMessage("Parallel Fiji Visualizer", message));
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
		try {
			Field f = IJ.class.getDeclaredField(field);
			f.setAccessible(true);
			return f.get(null);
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
	 * or for a folder's also a key or Play (ImageJ's Animator), with nothing but
	 * ImageJ's own way there between: with a macro, another command or a plugin
	 * on the way, that one gets the exception and tells.
	 */
	private static boolean isTheWindows(boolean ofAFolder) {
		boolean window = false;
		for (StackTraceElement f : new Throwable().getStackTrace()) {
			String c = f.getClassName(), m = f.getMethodName();
			if (c.equals("ij.gui.StackWindow")) window |= m.equals("run") || m.equals("mouseWheelMoved");
			else if (c.equals(OPENING + "$Steps")) window |= m.equals("run"); // (the wheel's own thread)
			else if (ofAFolder && c.equals("ij.plugin.Animator")) window = true;
			else if (!isOnTheWay(c) && !(ofAFolder && (c.equals("ij.IJ") || c.equals("ij.Executer")))) return false;
		}
		return window;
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
		// (not ProgressEstimator, through which Opening reads a plane itself: while the image is read a failure there is none yet)
		if (c.equals(OPENING) || c.equals(OPENING + "$Image") || c.equals(OPENING + "$Composite") || c.equals(OPENING + "$Planes")) return true;
		return c.equals(FailedStep.class.getName()) || c.equals("ij.ParallelVirtualStack") || c.equals("ij.ImagePlus") || c.equals("ij.CompositeImage") || c.equals("ij.gui.ImageWindow")
			|| c.startsWith("java.") || c.startsWith("javax.swing.") || c.startsWith("sun.") || c.startsWith("jdk.internal.");   // (the event thread)
	}
}
