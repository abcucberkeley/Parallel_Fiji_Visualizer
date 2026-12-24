package edu.abc.berkeley;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.junit.Assume.assumeTrue;

import java.io.File;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;

import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import ij.ImagePlus;
import ij.plugin.ParallelFolderOpener;

/**
 * Folders as only Windows has them: with paths of more than 260 characters,
 * which Java opens and other programs, cpp-tiff in Java's process included,
 * only where both the system and the program allow it; and with junctions.
 */
public class WindowsFolderTest {

	private static final int W = 20, H = 10, LIMIT = 260;

	@Rule
	public TemporaryFolder tmp = new TemporaryFolder();

	@BeforeClass
	public static void windowsOnly() {
		assumeTrue("such folders are on Windows only", System.getProperty("os.name").startsWith("Windows"));
		Natives.required();
	}

	private static String name(char c, int length) {
		char[] name = new char[length];
		Arrays.fill(name, c);
		return new String(name);
	}

	/** A folder whose path has this many characters, or a few more. */
	private File folder(int length) throws Exception {
		File dir = tmp.getRoot();
		while (dir.getPath().length() < length) dir = new File(dir, name('d', Math.max(3, Math.min(100, length - dir.getPath().length() - 1))));
		Files.createDirectories(dir.toPath());
		return dir;
	}

	/** A plain TIFF of one slice, which the plugin reads in Java. */
	private static File plain(File f) throws Exception {
		return TiffFixture.write(f, W, H, 1, 1, false);
	}

	/** Whether cpp-tiff opens the file: no path of more than 260 characters where the system or java.exe does not allow it. */
	private static boolean nativesOpen(File f) {
		try {
			return new ParallelReadNative().getTiffInfo(f.getPath())[0] > 0;
		}
		catch (RuntimeException e) {
			return false;
		}
	}

	private static void assertPlane(ImagePlus imp, int slice) {
		assertArrayEquals("slice " + slice, TiffFixture.plane(W, H, 0, 0), (short[]) imp.getStack().getPixels(slice));
	}

	/** The folder opens with so many slices, or, where opens is false, fails with an error: its message, else null. */
	private static String assertOpens(File dir, int slices, boolean opens) {
		ImagePlus imp;
		try {
			imp = ParallelFolderOpener.open(dir.getPath(), "", null);
		}
		catch (RuntimeException e) {
			assertFalse("not opened: " + e, opens);
			return String.valueOf(e.getMessage());
		}
		if (!opens) fail("opened: " + imp);
		assertNotNull(imp);
		assertEquals("slices", slices, imp.getStackSize());
		for (int n = 1; n <= slices; n++) assertPlane(imp, n);
		return null;
	}

	/**
	 * Plain TIFFs whose own names take their paths past 260 characters open in
	 * a folder where one file, which tells the images' size, has a shorter path. By
	 * its code, 1.7.0 read them with cpp-tiff alone, and failed on the
	 * first one wherever that cannot open them. A compressed one is read so still.
	 */
	@Test
	public void longFileNames() throws Exception {
		File dir = folder(200);
		plain(new File(dir, "a.tif"));
		for (char c = 'b'; c < 'e'; c++) assertTrue(plain(new File(dir, name(c, 90) + ".tif")).getPath().length() > LIMIT);
		assertTrue(nativesOpen(new File(dir, "a.tif")));
		assertOpens(dir, 4, true);

		File z = TiffFixture.writeZstd(new File(dir, name('z', 90) + ".tif"), W, H, 1, H / 2);
		boolean natives = nativesOpen(z);
		System.out.println("Compressed TIFFs with paths of more than 260 characters open here: " + natives);
		String error = assertOpens(dir, 5, natives);
		if (!natives) assertTrue("names the file: " + error, error.contains(".tif"));
	}

	/**
	 * In a folder whose own path is that long, no file has a shorter one: cpp-tiff
	 * is asked for the images' size, so the folder opens only where that opens
	 * its files, plain or not, as by its code in 1.7.0; the error names no file. A plain file opened by itself opens anywhere.
	 */
	@Test
	public void aLongFolder() throws Exception {
		File dir = folder(LIMIT + 20), first = null;
		for (int k = 0; k < 4; k++) first = plain(new File(dir, "f" + k + ".tif"));
		boolean natives = nativesOpen(first);
		System.out.println("Folders with paths of more than 260 characters open here: " + natives);
		assertOpens(dir, 4, natives);

		ImagePlus imp = new PRT(first.getPath(), false).getImp();
		assertNotNull(imp);
		assertPlane(imp, 1);
	}

	/**
	 * A junction to a folder that is gone is left out of the folder it is in, whatever its
	 * name. By its code, 1.7.0 took it for a file, and one named as a TIFF failed the folder.
	 */
	@Test
	public void aBrokenJunction() throws Exception {
		File dir = tmp.newFolder("images"), gone = tmp.newFolder("gone");
		for (int k = 0; k < 3; k++) plain(new File(dir, "f" + k + ".tif"));
		File[] links = { new File(dir, "link"), new File(dir, "a.tif"), new File(dir, "z.tif") };
		for (File link : links) {
			Process p = new ProcessBuilder("cmd", "/c", "mklink", "/J", link.getPath(), gone.getPath()).redirectErrorStream(true).inheritIO().start();
			assertTrue(p.waitFor(60, TimeUnit.SECONDS));
			assertEquals("mklink", 0, p.exitValue());
		}
		assertTrue(gone.delete());
		try {
			assertEquals("the listing names them", 6, dir.list().length);
			String[] files = FolderListing.of(dir.getPath()).withoutSubfolders();
			Arrays.sort(files);
			assertArrayEquals(new String[] { "f0.tif", "f1.tif", "f2.tif" }, files);
			assertOpens(dir, 3, true);
		}
		finally {
			for (File link : links) Files.deleteIfExists(link.toPath());
		}
	}
}
