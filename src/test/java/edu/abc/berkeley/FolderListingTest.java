package edu.abc.berkeley;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import ij.IJ;
import ij.ImagePlus;

/**
 * A folder's names, kinds and sizes ({@link FolderListing}) are, both ways it
 * can be listed, what asking for each name gives.
 */
public class FolderListingTest {

	@Rule
	public TemporaryFolder tmp = new TemporaryFolder();

	/** The names that are not subfolders as 1.8.0 found them: each asked for by itself. */
	private static String[] oneByOne(File dir) {
		List<String> kept = new ArrayList<String>();
		for (String name : dir.list()) {
			File f = new File(dir, name);
			if (!f.isDirectory() || ZarrMetadata.isImage(f)) kept.add(name);
		}
		return kept.toArray(new String[0]);
	}

	private static void assertAsOneByOne(File dir) {
		for (boolean atOnce : new boolean[] { false, true }) {
			FolderListing l = FolderListing.of(dir.getPath(), atOnce);
			String[] names = l.withoutSubfolders();
			assertArrayEquals(oneByOne(dir), names);
			for (String name : names) {
				File f = new File(dir, name);
				if (f.length() > 0 && f.isFile() && !Files.isSymbolicLink(f.toPath())) assertEquals(name, f.length(), l.size(name));
				else assertTrue(name, l.size(name) == -1 || l.size(name) == f.length());
			}
		}
	}

	private static boolean link(File link, File to) {
		try {
			Files.createSymbolicLink(link.toPath(), to.toPath());
			return true;
		}
		catch (IOException | UnsupportedOperationException e) {
			return false; // (Windows allows links to administrators only)
		}
	}

	/** Files, subfolders, Zarr images and groups, links to each of them and to nothing. */
	private File folder(String name) throws Exception {
		File dir = tmp.newFolder(name);
		for (int k = 0; k < 30; k++) {
			Files.write(new File(dir, "file" + k + ".tif").toPath(), new byte[37 * k]);
			assertTrue(new File(dir, "sub" + k + ".tif").mkdir());
			ZarrFixture.writeV2(new File(dir, "zarr" + k), new long[] { 4, 4, 1 }, new long[] { 4, 4, 1 }, 'F', null);
			File group = new File(dir, "group" + k);
			assertTrue(group.mkdir());
			Files.write(new File(group, ".zgroup").toPath(), "{\"zarr_format\": 2}".getBytes(StandardCharsets.UTF_8));
			for (String to : new String[] { "file" + k + ".tif", "sub" + k + ".tif", "zarr" + k, "nothing" }) link(new File(dir, "to " + to + " " + k), new File(dir, to));
		}
		return dir;
	}

	@Test
	public void kindsAndSizes() throws Exception {
		File dir = folder("kinds");
		assertAsOneByOne(dir);
		assertAsOneByOne(tmp.newFolder("empty"));
		for (String path : new String[] { dir.getPath() + File.separator, dir.getPath() + "/", dir.getParent() + "/./kinds" }) assertAsOneByOne(new File(path));
		// The folder itself a link
		File link = new File(tmp.getRoot(), "link");
		if (link(link, dir)) assertAsOneByOne(link);
	}

	/** Names beyond ASCII, and (on Linux) one that is no text at all. */
	@Test
	public void oddNames() throws Exception {
		File dir = tmp.newFolder("odd");
		for (String name : new String[] { "a.tif", "\u00e9t\u00e9.tif", "e\u0301.tif", "\u4e2d\u6587.tif", " b .tif", "c'd;$.tif", "\ud83d\ude00.tif" }) {
			try {
				Files.write(new File(dir, name).toPath(), new byte[5]);
			}
			catch (IOException | RuntimeException e) {
				// not a name here
			}
			assertAsOneByOne(dir);
		}
		if (!IJ.isLinux()) return;
		Process p = new ProcessBuilder("sh", "-c", "printf 12345 > \"$(printf 'x\\377y.tif')\"").directory(dir).start();
		assertEquals(0, p.waitFor());
		boolean there = false;
		for (String name : dir.list()) there |= name.startsWith("x");
		assertTrue(there);
		assertAsOneByOne(dir);
	}

	/** What cannot be listed gives null, as File.list. */
	@Test
	public void noFolder() throws Exception {
		File f = tmp.newFile("file.tif");
		for (boolean atOnce : new boolean[] { false, true }) {
			assertNull(FolderListing.of(f.getPath(), atOnce));
			assertNull(FolderListing.of(new File(tmp.getRoot(), "missing").getPath(), atOnce));
			assertNull(FolderListing.of("", atOnce));
		}
	}

	/** In one listing nothing more is asked of plain files: what has gone since keeps its name and size. */
	@Test
	public void askedOnce() throws Exception {
		File dir = tmp.newFolder("once");
		for (int k = 0; k < 20; k++) Files.write(new File(dir, k + ".tif").toPath(), new byte[k]);
		FolderListing atOnce = FolderListing.of(dir.getPath(), true), each = FolderListing.of(dir.getPath(), false);
		Files.delete(new File(dir, "7.tif").toPath());
		assertEquals(20, atOnce.withoutSubfolders().length);
		assertEquals(7, atOnce.size("7.tif"));
		// (a name that nothing is behind any more is no subfolder, and is kept too)
		assertEquals(20, each.withoutSubfolders().length);
		assertEquals(-1, each.size("7.tif"));
		assertEquals(8, each.size("8.tif"));
		assertEquals(-1, each.size("no such name"));
	}

	/** A file deleted, or changed, between the listing and its open fails, or opens, as when it is asked for. */
	@Test
	public void deletedMeanwhile() throws Exception {
		Natives.required();
		File dir = tmp.newFolder("deleted");
		String[] names = new String[12];
		for (int i = 0; i < names.length; i++) {
			names[i] = String.format("f%02d.tif", i);
			TiffFixture.write(new File(dir, names[i]), new TiffFixture.Layout(16, 1, 1).size(8, 4, 1));
		}
		List<FolderListing> listings = new ArrayList<FolderListing>(Arrays.asList(null, FolderListing.of(dir.getPath(), true), FolderListing.of(dir.getPath(), false)));
		for (FolderListing l : listings) if (l != null) l.withoutSubfolders();
		Files.delete(new File(dir, names[4]).toPath());
		TiffFixture.write(new File(dir, names[6]), new TiffFixture.Layout(16, 1, 1).size(300, 400, 1));
		List<String> all = new ArrayList<String>();
		for (FolderListing l : listings) {
			StringBuilder said = new StringBuilder();
			try (FolderPrefetch p = FolderPrefetch.start(dir.getPath(), names, null, l, 8, 8L << 30)) {
				assertNotNull(p);
				for (int i = 0; i < names.length; i++) {
					try {
						ImagePlus imp = p.take(i);
						said.append(imp.getTitle()).append(' ').append(imp.getWidth()).append('\n');
					}
					catch (RuntimeException e) {
						said.append(e).append('\n');
					}
				}
			}
			all.add(said.toString());
		}
		assertTrue(all.get(0), all.get(0).contains("f06.tif 300") && all.get(0).contains("Exception"));
		assertEquals(all.get(0), all.get(1));
		assertEquals(all.get(0), all.get(2));
	}

	/** Zarr images, whose folder tells no size, count as large as their metadata says: big ones are not read several at once. */
	@Test
	public void sizesOfZarrs() throws Exception {
		Natives.required();
		for (int side : new int[] { 16, 40000 }) {
			File dir = tmp.newFolder("side" + side);
			for (int k = 0; k < 9; k++) ZarrFixture.writeV2ZstdMetadata(new File(dir, "z" + k + ".zarr"), new long[] { side, side, 1 }, new long[] { 16, 16, 1 }, null);
			for (boolean atOnce : new boolean[] { false, true }) {
				FolderListing l = FolderListing.of(dir.getPath(), atOnce);
				try (FolderPrefetch p = FolderPrefetch.start(dir.getPath(), l.withoutSubfolders(), null, l, 8, 64L << 30)) {
					assertEquals(side + " " + atOnce, side == 16, p != null);
				}
			}
		}
	}

	/** A listing of names in the folder's order is the walk's too, which the first image of an unsorted folder goes by. */
	@Test
	public void orderOfManyNames() throws Exception {
		File dir = tmp.newFolder("order");
		for (int k = 0; k < 700; k++) assertTrue(new File(dir, Integer.toString(k * 7919 % 1000, 36) + "_" + k).createNewFile());
		String[] names = dir.list();
		assertArrayEquals(names, FolderListing.of(dir.getPath(), true).withoutSubfolders());
		assertArrayEquals(names, FolderListing.of(dir.getPath(), false).withoutSubfolders());
	}
}
