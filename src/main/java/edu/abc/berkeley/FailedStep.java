package edu.abc.berkeley;

import java.awt.EventQueue;
import java.util.HashSet;
import java.util.Set;

import ij.IJ;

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
			if (!isTheWindows()) return;
			String is = e.getMessage() != null ? e.getMessage() : e.toString();
			if (e instanceof OutOfMemoryError) is = "Not enough memory to read the plane: " + is;
			String why = is.contains(file) ? is : file + ": " + is;
			synchronized (told) {
				// (a Zarr's errors name the chunk's file, another one a few planes on)
				if (!told.add(why.replaceAll("[0-9]+", ""))) return;
			}
			String then = isOpenings() ? "The slider still goes to other planes. If they fail too, open the file again."
				: "Its slider may not move the image any more. Open the file again.";
			// Later, as the step holds the image's lock and the message waits for the user.
			// And not by IJ.error, which would abort a macro that has nothing to do with it
			EventQueue.invokeLater(() -> IJ.showMessage("Parallel Fiji Visualizer",
				why + "\n \nThe window may still show the plane before, under the new slice number: do not measure in it."
					+ "\n" + then));
		}
		catch (Throwable none) {
			// (no memory for the message either: the caller throws e)
		}
	}

	/**
	 * Whether the slider's thread or the wheel of ImageJ's window asked for the
	 * plane, with nothing but ImageJ's own way there between, or that of an image
	 * that was shown while it was read (see Opening): with a macro, a command or
	 * a plugin on the way, that one gets the exception and tells.
	 */
	private static boolean isTheWindows() {
		boolean window = false;
		for (StackTraceElement f : new Throwable().getStackTrace()) {
			String c = f.getClassName(), m = f.getMethodName();
			if (c.equals("ij.gui.StackWindow")) window |= m.equals("run") || m.equals("mouseWheelMoved");
			else if (c.equals(OPENING + "$Steps")) window |= m.equals("run"); // (the wheel's own thread)
			else if (!isOnTheWay(c)) return false;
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
