package edu.abc.berkeley;

import java.awt.EventQueue;
import java.lang.reflect.Field;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import ij.IJ;
import ij.Macro;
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
	 * A macro or script that asked by a command ends (see endCaller).
	 */
	public boolean tellOfOne(String file, Throwable e) {
		try {
			String why = why(file, e);
			if (!isTheWindows(true)) {
				endCaller(why);
				return false;
			}
			synchronized (told) {
				if (!told.add("Log: " + why)) return true;
			}
			FolderPrefetch.log(why);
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

	/**
	 * ImageJ's run(...) shows the exception of the command it runs, and returns: a
	 * macro or script would go on, and measure the plane shown before as this
	 * one. So the one that this thread runs is ended. A macro quietly (the
	 * exception is shown) and by itself: Interpreter.abort() would take the one
	 * started last, and could stop the threads of all. A script or plugin as when a
	 * dialog is canceled, by the exception that its run(...) then ends in, if
	 * ImageJ's window is open. ImageJ marks that for all threads: where
	 * another one is in a run(...) too, it is left alone, and so is this one.
	 * Where the plane's exception comes to the caller itself, nothing is done.
	 */
	private static void endCaller(String why) {
		StackTraceElement[] here = new Throwable().getStackTrace();
		int run = commandsRun(here);
		if (run < 0) return; // (none, or a command of the user's own)
		boolean others = false, othersRun = false, othersMacroRuns = false;
		for (Map.Entry<Thread, StackTraceElement[]> t : Thread.getAllStackTraces().entrySet()) {
			if (t.getKey() == Thread.currentThread()) continue;
			boolean macro = has(t.getValue(), "ij.macro.Interpreter", null), runs = has(t.getValue(), "ij.IJ", "run");
			others |= macro;
			othersRun |= runs;
			othersMacroRuns |= macro && runs;
		}
		if (has(here, "ij.macro.Interpreter", null)) {
			Interpreter its = othersMacroRuns ? null : runningCommand();
			if (its == null && !others) its = Interpreter.getInstance();
			if (its != null) {
				its.setIgnoreErrors(true);
				its.abort(why);
			}
		}
		if (othersRun || here[run + 1].getClassName().equals("ij.macro.Functions")) return;
		try {
			Macro.abort();
		}
		catch (RuntimeException canceled) {
			// (thrown to a macro's thread; the plane's own exception goes there)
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

	/** The macro whose run(...) is under way, which ImageJ keeps to itself; null if there is none, or it cannot be told. */
	private static Interpreter runningCommand() {
		try {
			Field its = IJ.class.getDeclaredField("macroInterpreter");
			its.setAccessible(true);
			return (Interpreter) its.get(null);
		}
		catch (ReflectiveOperationException | RuntimeException e) {
			return null;
		}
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
		// (not ProgressEstimator, through which Opening reads a plane itself: while the image is read a failure there is none yet)
		if (c.equals(OPENING) || c.equals(OPENING + "$Image") || c.equals(OPENING + "$Composite") || c.equals(OPENING + "$Planes")) return true;
		return c.equals(FailedStep.class.getName()) || c.equals("ij.ParallelVirtualStack") || c.equals("ij.ImagePlus") || c.equals("ij.CompositeImage") || c.equals("ij.gui.ImageWindow")
			|| c.startsWith("java.") || c.startsWith("javax.swing.") || c.startsWith("sun.") || c.startsWith("jdk.internal.");   // (the event thread)
	}
}
