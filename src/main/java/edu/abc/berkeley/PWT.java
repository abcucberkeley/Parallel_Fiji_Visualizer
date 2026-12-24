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
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFileAttributes;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.swing.JFileChooser;

import ij.IJ;
import ij.ImagePlus;
import ij.ImageStack;
import ij.ParallelVirtualStack;
import ij.VirtualStack;
import ij.WindowManager;
import ij.io.FileInfo;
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
		// (a folder's file also by the writer below, which would leave it whole
		// but replace one of the folder's images by all of them)
		if(cImageStack instanceof ParallelVirtualStack && ((ParallelVirtualStack) cImageStack).fileNames() != null) refuseOwnSource(cImagePlus, new File(fileName));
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
		final File chosen = new File(fileName).getAbsoluteFile();
		// (a folder there could not be replaced by the file: refused before
		// anything is written, rather than after)
		if(chosen.isDirectory()) throw new RuntimeException("Could not save " + chosen.getName()
			+ ": a folder of that name is in the way; choose another name");
		final File outFile = linkTarget(chosen);
		// (the rename below replaces a file whatever its permissions, where
		// Linux and macOS allow it, and ImageJ's writer would fail to open it)
		if(outFile.exists() && !outFile.canWrite()) throw new RuntimeException("Could not save " + chosen.getName()
			+ ": the file there cannot be written (read-only, or another user's); choose another name or make it writable");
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
			// Of a virtual stack, the next run is read while one is written: in
			// memory of its own where that is free beyond doubt, or else in
			// half of this run's. (The more runs, the longer the writing takes:
			// each opens and closes the file. An 8.4 GB stack on network storage
			// took 12-13 s reading and writing in turn, 10-12 s with halves and
			// 8.3-10 s with two whole runs.)
			int perRun = (int)Math.max(1, Math.min(z, ParallelWriteNative.tiffRunBytes() / planeBytes));
			boolean overlap = cImageStack.isVirtual() && z > perRun;
			if(overlap && !RunBuffers.roomFor(2L * perRun * planeBytes)) {
				overlap = perRun > 1;
				if(overlap) perRun /= 2;
			}
			try (RunBuffers runs = RunBuffers.allocate(planeElems, bits, perRun, overlap)) {
				perRun = runs.planes;
				for(int first = 0; first < z; first += perRun) {
					final int from = first, n = Math.min(perRun, z - first);
					runs.next(run -> run.put(cImageStack, from + 1, 1, n, 0, 1),
						run -> run.natives.writeTiffPlanes(part.getPath(), run.address(), run.capacity(), x, y, n, bits, from > 0, z));
				}
				runs.finish();
			}
			keepPermissions(outFile, part);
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
	 * The file a save to file writes: file, or if it is a symbolic link, the
	 * file the link leads to, so that the part is renamed over that file and
	 * the link stays a link (as when the file itself was written). A link that
	 * leads to no file (one missing, a loop, a folder that cannot be entered)
	 * is refused: where it led (a drive or share not there now, a file moved)
	 * is seldom where the save is meant to go.
	 */
	static File linkTarget(File file) {
		Path p = file.toPath();
		if(!Files.isSymbolicLink(p)) return file;
		try {
			return p.toRealPath().toFile();
		}
		catch(IOException e) {
			throw new RuntimeException("Could not save " + file.getName()
				+ ": it is a link that leads to no file (missing, or a loop); choose another name or fix the link", e);
		}
	}

	/**
	 * Gives part the permission bits and, where the user may (a group they are
	 * in), the group of the file it is to replace, on systems with POSIX
	 * permissions; not its owner (only the superuser may give a file away) or
	 * its ACLs. The group first: changing it may clear bits set before. Best
	 * effort: the save goes on without them.
	 */
	static void keepPermissions(File file, File part) {
		if(!file.isFile()) return;
		PosixFileAttributes old;
		PosixFileAttributeView view;
		try {
			old = Files.readAttributes(file.toPath(), PosixFileAttributes.class);
			view = Files.getFileAttributeView(part.toPath(), PosixFileAttributeView.class);
		}
		catch(IOException | UnsupportedOperationException | SecurityException e) {
			return; // (Windows, or a file system without them: the part's own)
		}
		if(view == null) return;
		try {
			view.setGroup(old.group());
		}
		catch(IOException | UnsupportedOperationException | SecurityException e) {
			// (a group the user is not in: the part's own)
		}
		try {
			view.setPermissions(old.permissions());
		}
		catch(IOException | UnsupportedOperationException | SecurityException e) {
			// (the part's own)
		}
	}

	/**
	 * Refuses to save a virtual stack over what its planes are read from, for
	 * a save that writes into target itself rather than beside it: that would
	 * be emptied or overwritten while planes of it are still to be read, and
	 * lost. (ImageJ refuses its own way of writing the file's path only, not
	 * one with other capitals or through a link.) A Zarr array is also refused
	 * a folder it is in, such as its OME-Zarr group's.
	 */
	static void refuseOwnSource(ImagePlus imp, File target) {
		ImageStack stack = imp.getStack();
		if(!stack.isVirtual() || !target.exists()) return;
		boolean own = false;
		if(stack instanceof ParallelVirtualStack && ((ParallelVirtualStack) stack).source() != null)
			own = isOrIsIn(new File(((ParallelVirtualStack) stack).source()), target);
		else {
			FileInfo info = imp.getOriginalFileInfo();
			own = info != null && info.directory != null && !info.directory.isEmpty() && info.fileName != null && !info.fileName.isEmpty()
				&& isOrIsIn(new File(info.directory, info.fileName), target);
			if(!own && stack instanceof VirtualStack) own = isFileOf((VirtualStack) stack, target);
		}
		if(own) refuse(target);
	}

	/** The same for a folder that does not exist yet, but would be in one of the Zarr folders that a folder's stack is read from, perhaps in place of a chunk not stored. */
	static void refuseInFolderOfOwn(ImagePlus imp, File target) {
		ImageStack stack = imp.getStack();
		if(!(stack instanceof ParallelVirtualStack) || ((ParallelVirtualStack) stack).fileNames() == null) return;
		File in = target.getAbsoluteFile().getParentFile();
		while(in != null && !in.exists()) in = in.getParentFile();
		for(String name : in == null ? new String[0] : ((ParallelVirtualStack) stack).fileNames()) {
			File file = new File(((ParallelVirtualStack) stack).getDirectory(), name);
			if(file.isDirectory() && isOrIsIn(in, file)) refuse(target);
		}
	}

	private static void refuse(File target) {
		throw new RuntimeException("Could not save " + target.getName() + ": the image is a virtual stack that is read\n"
			+ "from there as it is shown and saved, and would be lost; choose another name");
	}

	/** Whether target is one of the files of a folder that the stack shows. */
	private static boolean isFileOf(VirtualStack stack, File target) {
		try {
			String folder = stack.getDirectory();
			// (the slices of one file have one name: looked at once)
			Set<String> names = new LinkedHashSet<String>();
			// (every file of a folder the plugin reads, also of slices deleted since: they are read along with others)
			String[] all = stack instanceof ParallelVirtualStack ? ((ParallelVirtualStack) stack).fileNames() : null;
			for(int i = 1, n = all != null ? all.length : stack.getSize(); folder != null && i <= n; i++) {
				String name = all != null ? all[i - 1] : stack.getFileName(i);
				if(name != null && names.add(name) && name.equalsIgnoreCase(target.getName()) && isOrIsIn(new File(folder, name), target)) return true;
			}
			// Under another name it can be one of them too: through a link, symbolic or hard
			String[] files = names.toArray(new String[0]);
			// (of a Zarr folder also the array in it that is read)
			String[] read = stack instanceof ParallelVirtualStack ? ((ParallelVirtualStack) stack).filePaths() : null;
			AtomicBoolean same = new AtomicBoolean();
			FolderPrefetch.lookUp(files.length, i -> {
				if(same.get()) return;
				File file = new File(folder, files[i]);
				if(read != null && file.isDirectory() ? isWithin(file, target) || isWithin(new File(read[i]), target) : isSame(file, target)) same.set(true);
			});
			return same.get();
		}
		catch(RuntimeException e) {
			// (a stack of no files has no names to give)
		}
		return false;
	}

	/** Whether target, which exists, is the Zarr folder, a folder it is in, or one in it. */
	private static boolean isWithin(File zarr, File target) {
		return isOrIsIn(zarr, target) || isOrIsIn(target, zarr);
	}

	private static boolean isSame(File a, File b) {
		try {
			return Files.isSameFile(a.toPath(), b.toPath());
		}
		catch(IOException | RuntimeException e) {
			return false; // (gone, or it cannot be looked at)
		}
	}

	/** Whether target, which exists, is source or a folder that source is in, whatever way either is spelled. */
	private static boolean isOrIsIn(File source, File target) {
		try {
			if(Files.isSameFile(source.toPath(), target.toPath())) return true;
			for(Path p = source.toPath().toRealPath(); p != null; p = p.getParent())
				if(Files.isSameFile(p, target.toPath())) return true;
			return false;
		}
		catch(IOException | RuntimeException e) {
			// (gone, or it cannot be looked at)
			return source.getAbsoluteFile().equals(target.getAbsoluteFile());
		}
	}

	/**
	 * Saves as ImageJ's FileSaver does (see ImageJTiffWriter). A file it could
	 * not complete is removed, unless it was there before.
	 */
	private static void saveWithImageJ(ImagePlus imp, String fileName) {
		File file = new File(fileName);
		refuseOwnSource(imp, file);
		boolean existed = file.exists();
		boolean saved = false;
		try {
			saved = ImageJTiffWriter.saveAsTiff(imp, fileName);
		}
		finally {
			if(!saved && !existed && file.exists() && !file.delete()) IJ.log("Could not remove the incomplete " + file);
		}
		if(saved) return;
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
	static final boolean WINDOWS = System.getProperty("os.name", "").startsWith("Windows");

	/** How long, in ms, moveIntoPlace retries a rename that Windows refuses (settable for tests). */
	static volatile long renameRetryMillis = 30000;

	/**
	 * How long, in ms, retried waits before it says so in ImageJ's log (which
	 * Fiji then opens): other programs mostly hold a file for milliseconds.
	 */
	static final long WAIT_LOG_MILLIS = 1000;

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
		try {
			// (no program lets go of a folder in the way, an empty one was removed
			// before, and a read-only file stays so)
			retried(() -> moveOnce(part, file), file, () -> file.isDirectory() || (file.isFile() && !file.canWrite()));
		}
		catch(IOException e) {
			throw kept(part, file, e);
		}
	}

	/** A step of a save that may throw IOException. */
	interface IOStep {
		void run() throws IOException;
	}

	/** A test, at a failure, of whether waiting cannot help. */
	interface Hopeless {
		boolean now();
	}

	/**
	 * Runs step, which renames or removes file; on Windows, while it is
	 * refused as another program holding a file would refuse it (and hopeless
	 * does not say otherwise), retries it with growing pauses for
	 * renameRetryMillis, saying so once in ImageJ's log when the wait has
	 * lasted WAIT_LOG_MILLIS: a long wait is not silent. Throws its last
	 * failure (at once, if the thread is interrupted, which stays so).
	 */
	static void retried(IOStep step, File file, Hopeless hopeless) throws IOException {
		long start = System.nanoTime(), deadline = start + renameRetryMillis * 1000000L;
		long pause = 50;
		boolean said = false;
		while(true) {
			try {
				step.run();
				return;
			}
			catch(IOException e) {
				long left = (deadline - System.nanoTime()) / 1000000L;
				if(!WINDOWS || !inUse(e) || hopeless.now() || left <= 0) throw e;
				long waited = (System.nanoTime() - start) / 1000000L, sleep = Math.min(pause, left);
				if(!said && waited >= WAIT_LOG_MILLIS) {
					IJ.log("Waiting (up to " + (renameRetryMillis + 999) / 1000 + " s) for another program to let go of " + file);
					said = true;
				}
				// (a try when the wait reaches WAIT_LOG_MILLIS, so that it is said then if still refused)
				if(!said) sleep = Math.min(sleep, Math.max(1, WAIT_LOG_MILLIS - waited));
				try {
					Thread.sleep(sleep);
				}
				catch(InterruptedException i) {
					Thread.currentThread().interrupt();
					throw e;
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
