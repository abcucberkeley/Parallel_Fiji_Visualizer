package edu.abc.berkeley;

import java.awt.EventQueue;
import java.util.HashSet;
import java.util.Set;

import ij.IJ;

/**
 * Says why when a window's step comes to a plane of a virtual stack that
 * cannot be read. ImageJ does not: the exception ends the thread that follows
 * the window's slider, or is lost in the event thread, and all the user sees is
 * a slider that no longer moves the image. The exception goes on as it is. One
 * for each stack; nothing here is called by a step that succeeds.
 */
public final class FailedStep {
	private final Set<String> told = new HashSet<String>();

	/** After a plane of the file could not be read, because of e: a message, once for each cause, if a window's slider or the wheel asked for it. */
	public void tell(String file, Throwable e) {
		try {
			if (!isTheWindows()) return;
			String why = why(file, e);
			if (isNew(why)) show(why + "\n \nThe window may still show the plane before, under the new slice number: do not measure in it."
				+ "\nIts slider may not move the image any more. Open the file again.");
		}
		catch (Throwable none) {
			// (no memory for the message either: the caller throws e)
		}
	}

	/**
	 * The same of one file of a folder's stack. True if the window asked for
	 * the plane, which then is to show an empty one in its place: the other
	 * files can still be shown. The Log names each such file.
	 */
	public boolean tellOfOne(String file, Throwable e) {
		try {
			if (!isTheWindows()) return false;
			String why = why(file, e);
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
	 * Whether the slider's thread or the wheel of ImageJ's window asked for the
	 * plane, with nothing but ImageJ's own way there between: with a macro, a
	 * command or a plugin on the way, that one gets the exception and tells.
	 */
	private static boolean isTheWindows() {
		boolean window = false;
		for (StackTraceElement f : new Throwable().getStackTrace()) {
			String c = f.getClassName(), m = f.getMethodName();
			if (c.equals("ij.gui.StackWindow")) window |= m.equals("run") || m.equals("mouseWheelMoved");
			else if (!isOnTheWay(c)) return false;
		}
		return window;
	}

	private static boolean isOnTheWay(String c) {
		return c.equals(FailedStep.class.getName()) || c.equals("ij.ParallelVirtualStack") || c.equals("ij.ImagePlus") || c.equals("ij.CompositeImage") || c.equals("ij.gui.ImageWindow")
			|| c.startsWith("java.") || c.startsWith("javax.swing.") || c.startsWith("sun.") || c.startsWith("jdk.internal.");   // (the event thread)
	}
}
