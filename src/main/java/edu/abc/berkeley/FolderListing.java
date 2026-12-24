package edu.abc.berkeley;

import java.io.File;
import java.io.IOException;
import java.nio.file.FileVisitOption;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * A folder's names with the kinds and sizes of its files, for the folder
 * opener. Windows tells them in one listing, where asking for each file costs
 * an open of it: 0.2 to 0.45 s for 5,000 files of a network drive, and three
 * were asked for a file. Other systems list names alone; there each file is
 * asked once, several at a time ({@link FolderPrefetch#lookUp}).
 * <p>
 * The sizes may be a little old. They tell how many files to read at once and
 * by which thread, never what is read.
 */
public final class FolderListing {
	/** For {@link #sizes}: a folder. */
	private static final long FOLDER = -1;

	private final String directory;
	private final String[] names;
	/** The files' sizes by their names, as far as they are known. */
	private final Map<String, Long> sizes;

	private FolderListing(String directory, String[] names, Map<String, Long> sizes) {
		this.directory = directory;
		this.names = names;
		this.sizes = sizes;
	}

	/** Lists the folder, or null if it cannot be listed, or is none (as {@link File#list}). */
	public static FolderListing of(String directory) {
		return of(directory, File.separatorChar == '\\');
	}

	/** With atOnce, the kinds and sizes come with the names. */
	static FolderListing of(String directory, boolean atOnce) {
		if (atOnce && !directory.isEmpty()) { // (Files takes that for the current folder, File for none)
			FolderListing all = walk(directory);
			if (all != null) return all;
		}
		String[] names = new File(directory).list();
		return names == null ? null : new FolderListing(directory, names, new HashMap<String, Long>());
	}

	/** The folder's one listing, or null if it does not tell the names as File.list would. */
	private static FolderListing walk(String directory) {
		final List<String> names = new ArrayList<String>();
		final Map<String, Long> sizes = new HashMap<String, Long>();
		final boolean[] sure = { true };
		try {
			final Path start = Paths.get(directory);
			Files.walkFileTree(start, EnumSet.noneOf(FileVisitOption.class), 1, new SimpleFileVisitor<Path>() {
				@Override
				public FileVisitResult visitFile(Path p, BasicFileAttributes a) {
					// (a file, or a link to a folder, is not listed but visited itself)
					String name = p.equals(start) ? null : p.getFileName().toString();
					if (name == null || !isAscii(name)) {
						sure[0] = false; // (Java has two ways to make a name of what is no text to it)
						return FileVisitResult.TERMINATE;
					}
					names.add(name);
					// (a link's are not those of what it leads to)
					if (a.isDirectory()) sizes.put(name, FOLDER);
					else if (a.isRegularFile()) sizes.put(name, a.size());
					return FileVisitResult.CONTINUE;
				}
			});
		}
		catch (IOException | RuntimeException e) {
			return null;
		}
		return sure[0] ? new FolderListing(directory, names.toArray(new String[0]), sizes) : null;
	}

	private static boolean isAscii(String s) {
		for (int i = 0; i < s.length(); i++)
			if (s.charAt(i) >= 128) return false;
		return true;
	}

	/**
	 * The names that are not subfolders, in the folder's order; Zarr images are
	 * folders, told apart by their metadata.
	 */
	public String[] withoutSubfolders() {
		final int n = names.length;
		final boolean[] keep = new boolean[n];
		final long[] size = new long[n];
		FolderPrefetch.lookUp(n, i -> {
			Long known = sizes.get(names[i]);
			if (known != null && known != FOLDER) {
				keep[i] = true;
				return;
			}
			// (by File: the first files of a session take Files's look-ups longer, before Java has compiled them)
			File f = new File(directory, names[i]);
			if (known == null && !f.isDirectory()) {
				keep[i] = true;
				size[i] = f.length();
			}
			else keep[i] = ZarrMetadata.isImage(f);
		});
		List<String> kept = new ArrayList<String>(n);
		for (int i = 0; i < n; i++) {
			if (keep[i]) kept.add(names[i]);
			// (0 is also a link to nothing, or a file that has gone)
			if (size[i] > 0) sizes.put(names[i], size[i]);
		}
		return kept.toArray(new String[0]);
	}

	/** The size of the folder's file of this name when it was listed, or -1 if it is no file or that is not known. */
	long size(String name) {
		Long size = sizes.get(name);
		return size == null ? -1 : size;
	}
}
