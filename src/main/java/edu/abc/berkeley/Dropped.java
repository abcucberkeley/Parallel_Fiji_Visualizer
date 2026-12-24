package edu.abc.berkeley;

import java.awt.EventQueue;
import java.awt.KeyboardFocusManager;
import java.awt.Window;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import ij.IJ;
import ij.ImagePlus;
import ij.Prefs;
import ij.gui.ImageWindow;
import ij.plugin.ParallelFolderOpener;

/**
 * Opens what was dropped on the plugin's window. TIFFs and Zarrs dropped
 * together, unless they are big, are read several at a time by a few readers
 * ({@link FolderPrefetch#startDropped}), as those of a text list are: with a
 * thread for each, none of 200 could be seen before all were read. Each image
 * is shown once it is read, in the order dropped unless a file before it takes
 * longer. Every item is opened by itself: one that fails says so in a dialog
 * of its own, and the others open.
 */
final class Dropped {

	private Dropped() {
	}

	/** Opens the files and folders on threads of their own, and returns at once. */
	static void open(List<File> files) {
		if (files.size() == 1) open(files.get(0));
		// (the storage is asked for each of them, which may take long on a network drive)
		else Background.run("PFV open", () -> openAll(files));
	}

	/** Opens a single item, on a thread of its own, unless it is none for the plugin: then a line in the Log says so. */
	private static void open(File file) {
		String unsuitable = unsuitable(file);
		if (unsuitable != null) IJ.log(unsuitable);
		else if (isImage(file)) openAlone(file.getPath());
		else openFolder(file.getPath());
	}

	private static void openAll(List<File> files) {
		int n = files.size();
		String[] unsuitable = new String[n];
		boolean[] image = new boolean[n];
		RuntimeException[] failed = new RuntimeException[n];
		FolderPrefetch.lookUp(n, i -> {
			try {
				unsuitable[i] = unsuitable(files.get(i));
				image[i] = unsuitable[i] == null && isImage(files.get(i));
			}
			catch (RuntimeException e) {
				failed[i] = e;
			}
		});
		List<String> images = new ArrayList<String>();
		for (int i = 0; i < n; i++) {
			if (failed[i] != null) fail(failed[i], files.get(i).getName());
			else if (unsuitable[i] != null) IJ.log(unsuitable[i]);
			else if (image[i]) images.add(files.get(i).getPath());
			else openFolder(files.get(i).getPath());
		}
		openTogether(images.toArray(new String[0]));
	}

	/** For tests: called with each image of a drop just before it is shown. */
	static volatile Consumer<ImagePlus> showsForTests;

	/** Gives ImageJ's menu bar to the window in front, if that has none and ImageJ would give it to one that came to the front now; the image is the last one shown, which could not take it so far. Not final for tests. */
	static volatile Consumer<ImagePlus> menuBar = last -> {
		last.setIJMenuBar(true);
		if (IJ.isMacOSX()) EventQueue.invokeLater(() -> {
			Window front = KeyboardFocusManager.getCurrentKeyboardFocusManager().getActiveWindow();
			// (one just closed can still be Java's active window, and would take the bar with it)
			if (front instanceof ImageWindow && front.isShowing() && Prefs.setIJMenuBar && !IJ.isMacro()) ImageWindow.setImageJMenuBar((ImageWindow) front);
		});
	};

	private static void openTogether(String[] paths) {
		FolderPrefetch ahead = FolderPrefetch.startDropped(paths);
		int together = 0;
		for (int i = 0; i < paths.length; i++) {
			if (ahead != null && ahead.handles(i)) together++;
			else openAlone(paths[i]);
		}
		if (ahead == null) return;
		ProgressEstimator.beginBatch(together);
		ImagePlus last = null;
		// On a Mac show() waits 25 ms for a window to get ImageJ's menu bar, and
		// moving that makes its menus anew: 0.9 s among 200 windows, and after a
		// move of over 2 s ImageJ makes no more until it is started again. As
		// with ImageJ's commands that show several images, only the last one's
		// gets it at once, and the one in front after a second without another
		// image; the others' do when they are next used
		ScheduledThreadPoolExecutor timer = null;
		try {
			timer = new ScheduledThreadPoolExecutor(1, r -> {
				Thread t = new Thread(r, "PFV menu bar");
				t.setDaemon(true);
				return t;
			});
			timer.setRemoveOnCancelPolicy(true);
			for (int k = 1; k <= together; k++) {
				if (Prefs.useInvertingLut) {
					// (switched on meanwhile: see FolderPrefetch.startList)
					ahead.close();
					for (int i = 0; i < paths.length; i++) if (ahead.isLeft(i)) openAlone(paths[i]);
					break;
				}
				ProgressEstimator.batchItem(k);
				String name = null;
				Future<?> noOther = null;
				try {
					ImagePlus before = last;
					// (this setting of ImageJ's is off on other systems)
					if (before != null && Prefs.setIJMenuBar) {
						try {
							noOther = timer.schedule(() -> menuBar.accept(before), 1, TimeUnit.SECONDS);
						}
						catch (OutOfMemoryError e) {
							// (no thread to be had: the window in front goes without, and the next file is opened)
						}
					}
					int next = ahead.next();
					name = ahead.name(next);
					ImagePlus imp = ahead.take(next);
					if (noOther != null) noOther.cancel(false);
					if (k < together) imp.setIJMenuBar(false);
					Consumer<ImagePlus> test = showsForTests;
					if (test != null) test.accept(imp);
					imp.show();
					if (last != null) last.setIJMenuBar(true);
					last = imp;
				}
				catch (RuntimeException | Error e) {
					// (or each file that is no image would move it)
					if (noOther != null) noOther.cancel(false);
					fail(e, name);
				}
			}
		}
		finally {
			if (timer != null) timer.shutdownNow();
			if (last != null) menuBar.accept(last);
			ahead.close();
			ProgressEstimator.endBatch();
		}
	}

	/**
	 * Shows a failure as Background does: on a thread of its own, as the dialog
	 * waits for the user and the files after this one do not. If it does not
	 * say which file it is (name, or null), as when the memory is full, that is said.
	 */
	private static void fail(Throwable e, String name) {
		Background.run("PFV open", () -> {
			String why = String.valueOf(e.getMessage() != null ? e.getMessage() : e);
			if (name != null && !why.contains(name)) throw new RuntimeException(name + " was not opened: " + why, e);
			if (e instanceof Error) throw (Error) e;
			throw (RuntimeException) e;
		});
	}

	/** Opens a TIFF or Zarr on a thread of its own. */
	private static void openAlone(String path) {
		Background.run("PFV open", () -> {
			if (new File(path).isDirectory()) PRZ.dropped(path);
			else PRT.dropped(path);
		});
	}

	/** Opens a folder of images as one, after its dialog: a large one is shown once its first file is read, if the user has set that. */
	private static void openFolder(String path) {
		Background.run("PFV open", () -> {
			ImagePlus nStack = ParallelFolderOpener.dropped(null, null, path);
			if (nStack != null) nStack.show();
		});
	}

	/** The Log's line for an item that is not opened, or null. */
	private static String unsuitable(File file) {
		String path = file.getPath();
		if (!Files.isReadable(Paths.get(path)))
			return "Permission Denied for " + (file.isDirectory() ? "folder" : "file") + ":\"" + path + "\". Please check your permissions.";
		if (file.isDirectory()) return null;
		// (in any case: Windows gives paths longer than 256 characters short names like X~1.TIF)
		if (!PRT.isTiff(path)) return path + " is not a TIFF file (.tif or .tiff) or a Zarr folder.";
		return file.isFile() ? null : path + " is not a file.";
	}

	/** Whether a suitable item is a TIFF or a Zarr: a folder is one by its metadata, whatever its name, and one named .zarr without any gets PRZ's message saying so. */
	private static boolean isImage(File file) {
		return !file.isDirectory() || ZarrMetadata.isZarr(file) || file.getPath().toLowerCase(Locale.ROOT).endsWith(".zarr");
	}
}
