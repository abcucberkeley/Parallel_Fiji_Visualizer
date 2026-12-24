package edu.abc.berkeley;

import ij.IJ;
import ij.ImagePlus;
import ij.WindowManager;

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
				imp.unlock();
			}
		});
	}
}
