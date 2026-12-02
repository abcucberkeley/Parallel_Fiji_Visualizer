package edu.abc.berkeley;

import java.io.File;
import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.NotDirectoryException;
import java.nio.file.StandardCopyOption;
import java.util.Locale;
import java.util.Random;

import javax.swing.JFileChooser;

import ij.IJ;
import ij.ImagePlus;
import ij.ImageStack;
import ij.ParallelVirtualStack;
import ij.WindowManager;
import ij.io.FileInfo;
import ij.io.FileSaver;
import ij.io.SaveDialog;

public class PWT {

	/**
	 * Save as Tiff: asks where to save the current image, on Swing's event
	 * thread (the button's), then saves it on a thread of its own.
	 */
	PWT(){
		ImagePlus cImagePlus = WindowManager.getCurrentImage();
		if(cImagePlus == null) {
			IJ.noImage();
			return;
		}
		JFileChooser chooser = new JFileChooser();
		chooser.setApproveButtonText("Save");
		chooser.setDialogTitle("Save");
		File f = null;
		int returnValue = chooser.showDialog(null,"Save");
		if(returnValue == JFileChooser.APPROVE_OPTION) {
			f = chooser.getSelectedFile() ;
		}
		if(f == null) return;
		save(cImagePlus, tiffFile(f));
	}

	/** Saves imp to file on a thread of its own, the image locked meanwhile (see Background.save). */
	static Thread save(ImagePlus imp, File file) {
		return Background.save(imp, file.getName(), () -> write(imp, file.getPath()));
	}

	/**
	 * The file chosen, named .tif in case users didn't name it correctly: any
	 * other extension is replaced, as ImageJ names the files it saves. Only
	 * the name changes, never the folders it is in.
	 */
	static File tiffFile(File f) {
		String name = f.getName(), lower = name.toLowerCase(Locale.ROOT);
		if(lower.endsWith(".tif") || lower.endsWith(".tiff")) return f;
		return new File(f.getParentFile(), SaveDialog.setExtension(name, ".tif"));
	}

	/**
	 * Writes imp to the TIFF fileName, on the calling thread. A virtual
	 * stack's read-ahead is off meanwhile (see pauseReadAhead).
	 */
	static void write(ImagePlus cImagePlus, String fileName) {
		ImageStack stack = cImagePlus.getImageStack();
		boolean paused = pauseReadAhead(stack);
		try {
			writeTiff(cImagePlus, stack, fileName);
		}
		finally {
			if (paused) ((ParallelVirtualStack) stack).setReadAhead(true);
		}
	}

	private static void writeTiff(ImagePlus cImagePlus, ImageStack cImageStack, String fileName) {
		// Special case for ImageJ images
		FileInfo info = cImagePlus.getOriginalFileInfo();
		if(info!=null) {
			if(info.description!=null) {
				if(info.description.contains("ImageJ")) {
					saveWithImageJ(cImagePlus, fileName);
					return;
				}
			}
		}

		// RGB images: cpp-tiff's writer is grayscale-only, use ImageJ's writer
		if(cImagePlus.getType() == ImagePlus.COLOR_RGB) {
			saveWithImageJ(cImagePlus, fileName);
			return;
		}

		// May need to get bits another way
		int bits = cImageStack.getBitDepth();
		int x = cImageStack.getWidth();
		int y = cImageStack.getHeight();
		int z = cImageStack.getSize();
		if(bits != 8 && bits != 16 && bits != 32) throw new RuntimeException("Unsupported bit depth for TIFF writing (expected 8, 16 or 32)");
		final long planeElems = (long)x*y, planeBytes = planeElems*(bits/8);
		final long totalBytes = planeBytes*z;
		final File outFile = new File(fileName).getAbsoluteFile();
		// (a folder there could not be replaced by the file: refused before
		// anything is written, rather than after)
		if(outFile.isDirectory()) throw new RuntimeException("Could not save " + outFile.getName()
			+ ": a folder of that name is in the way; choose another name");
		// Written under a name of its own beside the file, which becomes the
		// file only once complete: a save that fails leaves the folder as it
		// was, a file of that name included
		final File part = partOf(outFile);
		// The heuristic estimate is raised by the real growth of the output file.
		ProgressEstimator progress = ProgressEstimator.begin("writeTiff", totalBytes,
			z, "Writing "+outFile.getName(), () -> part.length() / (double)totalBytes);
		boolean kept = false;
		try {
			makeFolders(outFile);
			// Runs of slices, each copied to native memory and written (the
			// first as a new file, the others appended to it): the image is not
			// held twice, and a virtual stack's planes are read as they go.
			int perRun = (int)Math.max(1, Math.min(z, ParallelWriteNative.tiffRunBytes() / planeBytes));
			try (ParallelWriteNative.PlaneBuffer run = ParallelWriteNative.PlaneBuffer.allocate(planeElems, bits, perRun, 1)) {
				perRun = run.planes;
				for(int first = 0; first < z; first += perRun) {
					int n = Math.min(perRun, z - first);
					run.put(cImageStack, first + 1, 1, n, 0, 1);
					run.natives.writeTiffPlanes(part.getPath(), run.address(), run.capacity(), x, y, n, bits, first > 0, z);
				}
			}
			moveIntoPlace(part, outFile);
			progress.finish();
		}
		catch(PartKept e) {
			kept = true;
			throw new RuntimeException(e.getMessage(), e);
		}
		catch(IOException e) {
			throw new RuntimeException("Could not save " + outFile.getName() + ": " + e, e);
		}
		catch(RuntimeException e) {
			throw naming(e, part, outFile);
		}
		finally {
			progress.abort();
			// After a failure (the writers have closed it by now: Windows deletes
			// no open file), unless the part is complete and only its rename failed
			if(!kept && part.exists() && !part.delete()) IJ.log("Could not remove the incomplete " + part);
		}
	}

	/**
	 * Saves with ImageJ's FileSaver, which reads a virtual stack's planes one
	 * by one. A file it could not complete is removed, unless it was there
	 * before (ImageJ refuses to save a virtual stack over its own file).
	 */
	private static void saveWithImageJ(ImagePlus imp, String fileName) {
		File file = new File(fileName);
		boolean existed = file.exists();
		if(new FileSaver(imp).saveAsTiff(fileName)) return;
		if(!existed && file.exists() && !file.delete()) IJ.log("Could not remove the incomplete " + file);
		throw new RuntimeException("ImageJ could not save " + file.getName() + " (see its message)");
	}

	/**
	 * Turns the read-ahead of a ParallelVirtualStack off for a save, which
	 * reads its planes in runs rather than as scrolling does: reads ahead
	 * would read planes the save is not after, and one still under way when
	 * the save ends would hold the file, which Windows then neither replaces
	 * nor deletes. Returns whether it did; the switch has no getter, and only
	 * tests ever turn it off, so the save turns it on again after.
	 */
	static boolean pauseReadAhead(ImageStack stack) {
		if(!(stack instanceof ParallelVirtualStack)) return false;
		((ParallelVirtualStack) stack).setReadAhead(false);
		return true;
	}

	/**
	 * The name a save writes file under until it is complete: temporary
	 * (and hidden, where a leading dot hides files), beside it (so the
	 * rename stays on one file system), and of this save alone.
	 */
	static File partOf(File file) {
		File f = file.getAbsoluteFile();
		return new File(f.getParentFile(), "." + f.getName() + "." + Long.toHexString(PART_IDS.nextLong() & Long.MAX_VALUE) + ".part");
	}

	private static final Random PART_IDS = new Random();

	/**
	 * e, or for a message that names the part a save writes (as the natives'
	 * do when they cannot pass its path on), the same message naming the file
	 * the user chose instead: the part is temporary, and its name means
	 * nothing to them.
	 */
	static RuntimeException naming(RuntimeException e, File part, File file) {
		String msg = e.getMessage();
		if(msg == null || part.equals(file) || !msg.contains(part.getPath())) return e;
		return new RuntimeException(msg.replace(part.getPath(), file.getPath()), e);
	}

	/** Makes the folders file is to go in, as cpp-tiff did for the files it wrote. */
	static void makeFolders(File file) throws IOException {
		File parent = file.getAbsoluteFile().getParentFile();
		if(parent != null) Files.createDirectories(parent.toPath());
	}

	/** Whether this is Windows, where a rename can fail for a moment because another program has the file open. */
	private static final boolean WINDOWS = System.getProperty("os.name", "").startsWith("Windows");

	/** How long, in ms, moveIntoPlace retries a rename that Windows refuses (settable for tests). */
	static volatile long renameRetryMillis = 30000;

	/**
	 * Renames the complete part to file, replacing a file of that name (in one
	 * step where the file system allows: no reader ever sees half a file).
	 *
	 * On Windows a file or folder cannot be renamed while another program (a
	 * virus scanner, the search indexer, a cloud-sync helper) has it, or a file
	 * in it, open without sharing its deletion; such programs open new files
	 * for a moment (a virus scanner may take a while over the many chunk
	 * files of a large Zarr save), so a refused rename is retried, with
	 * growing pauses, for renameRetryMillis. If it still fails, the part
	 * (complete) is kept and PartKept names it: a long save is not lost to a
	 * rename.
	 */
	static void moveIntoPlace(File part, File file) throws IOException {
		long deadline = System.nanoTime() + renameRetryMillis * 1000000L;
		long pause = 50;
		while(true) {
			try {
				moveOnce(part, file);
				return;
			}
			catch(IOException e) {
				long left = (deadline - System.nanoTime()) / 1000000L;
				// (no program lets go of a folder in the way, an empty one was removed
				// before, and a read-only file stays so)
				if(!WINDOWS || !inUse(e) || file.isDirectory() || (file.isFile() && !file.canWrite()) || left <= 0)
					throw kept(part, file, e);
				try {
					Thread.sleep(Math.min(pause, left));
				}
				catch(InterruptedException i) {
					Thread.currentThread().interrupt();
					throw kept(part, file, e);
				}
				pause = Math.min(2*pause, 1000);
			}
		}
	}

	private static void moveOnce(File part, File file) throws IOException {
		try {
			Files.move(part.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE);
		}
		catch(AtomicMoveNotSupportedException e) {
			Files.move(part.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING);
		}
	}

	/**
	 * Whether a failed rename may be another program holding the file for a
	 * moment: Java reports Windows' ERROR_ACCESS_DENIED (a folder with a file
	 * open in it, a file open without delete sharing) as AccessDeniedException,
	 * and ERROR_SHARING_VIOLATION and ERROR_LOCK_VIOLATION as a plain
	 * FileSystemException (whose reason is in the user's language, so it is
	 * not read). The kinds Java names otherwise are no such thing.
	 */
	private static boolean inUse(IOException e) {
		return e instanceof AccessDeniedException || (e instanceof FileSystemException
			&& !(e instanceof NoSuchFileException || e instanceof FileAlreadyExistsException
				|| e instanceof DirectoryNotEmptyException || e instanceof NotDirectoryException
				|| e instanceof AtomicMoveNotSupportedException));
	}

	/**
	 * e, or if the part is still there (complete: its rename, and what makes
	 * way for it, are the save's last step), PartKept naming it, also in
	 * ImageJ's log. Its sentences are on lines of their own, as ImageJ's
	 * dialog shows them.
	 */
	static IOException kept(File part, File file, IOException e) {
		if(!part.exists()) return e;
		PartKept k = new PartKept("The save is complete, but could not be renamed to " + file + " (" + reason(e) + ").\n"
			+ "It is kept under its temporary name, " + part + ",\n"
			+ "which can be renamed to " + file.getName() + ".", e);
		IJ.log(k.getMessage());
		return k;
	}

	/**
	 * Why e failed, without the paths it names (the message names them): the
	 * system's reason, or for an exception that gives none (Java's
	 * AccessDeniedException) its kind, "access denied".
	 */
	private static String reason(IOException e) {
		String r = e instanceof FileSystemException ? ((FileSystemException) e).getReason() : e.getMessage();
		if(r != null) return r;
		String kind = e.getClass().getSimpleName().replaceFirst("Exception$", "");
		return kind.replaceAll("(?<=[a-z])(?=[A-Z])", " ").toLowerCase(Locale.ROOT);
	}

	/** A complete save whose rename failed: its part is kept, not removed, and the message names it. */
	static final class PartKept extends IOException {
		private static final long serialVersionUID = 1L;

		PartKept(String message, IOException cause) {
			super(message, cause);
		}
	}
}
