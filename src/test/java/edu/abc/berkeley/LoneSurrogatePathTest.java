package edu.abc.berkeley;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.junit.Assume.assumeTrue;

import java.io.File;
import java.util.Arrays;

import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import edu.abc.berkeley.TiffFixture.Layout;
import ij.ImagePlus;
import ij.ImageStack;
import ij.process.ShortProcessor;

/**
 * Paths holding a lone surrogate (half of a UTF-16 pair on its own), which
 * Windows file names can hold but which have no UTF-8. The natives pass such
 * a path to cpp-tiff and cpp-zarr as its 8.3 short form when that has none,
 * and refuse it otherwise with a message saying what to do. Windows only:
 * elsewhere Java names files in bytes and cannot make such a name.
 */
public class LoneSurrogatePathTest {

	@Rule
	public TemporaryFolder tmp = new TemporaryFolder();

	@BeforeClass
	public static void windowsOnly() {
		assumeTrue("file names hold lone surrogates on Windows only", System.getProperty("os.name").startsWith("Windows"));
		Natives.required();
	}

	private static final int W = 21, H = 11, PLANES = 5;

	/** Has s a UTF-16 unit of a surrogate pair without its other half? */
	private static boolean hasLoneSurrogate(String s) {
		for (int i = 0; i < s.length(); i++) {
			char c = s.charAt(i);
			if (Character.isHighSurrogate(c) && i + 1 < s.length() && Character.isLowSurrogate(s.charAt(i + 1))) i++;
			else if (Character.isSurrogate(c)) return true;
		}
		return false;
	}

	/** A file in a folder whose name has a lone surrogate reads through its short name, where the volume keeps one. */
	@Test
	public void readsThroughTheShortName() throws Exception {
		File dir = new File(tmp.getRoot(), "a\uD83Db");
		assertTrue("cannot make " + dir, dir.mkdir());
		Layout l = new Layout(16, 1, 1).size(W, H, PLANES).oneBlock(false);
		File f = TiffFixture.write(new File(dir, "stack.tif"), l);
		String s = ParallelReadNative.shortPathName(f.getPath());
		assumeTrue("the volume keeps no 8.3 short name for " + f + " (" + s + ")", s != null && !hasLoneSurrogate(s));
		ImagePlus imp = new PRT(f.getPath(), false).getImp();
		assertNotNull("nothing read from " + f, imp);
		assertEquals("planes", PLANES, imp.getStackSize());
		for (int n = 0; n < PLANES; n++)
			assertArrayEquals("plane " + n, (short[]) TiffFixture.plane(l, n), (short[]) imp.getStack().getPixels(n + 1));
	}

	/** A file not made yet has no short name: a save to a name with a lone surrogate is refused and leaves nothing behind. */
	@Test
	public void savesAreRefused() throws Exception {
		File dir = tmp.newFolder("saves");
		File f = new File(dir, "s\uD83D.tif");
		ImageStack stack = new ImageStack(W, H);
		for (int z = 0; z < PLANES; z++) stack.addSlice(new ShortProcessor(W, H));
		try {
			PWT.write(new ImagePlus("saved", stack), f.getPath());
			fail("saved " + f + ", whose name has no UTF-8");
		}
		catch (RuntimeException e) {
			String msg = String.valueOf(e.getMessage());
			assertTrue("the message says what to do: " + msg, msg.contains("Rename the folder or file, or move the file"));
		}
		String[] left = dir.list();
		assertNotNull(left);
		assertEquals("files left behind", Arrays.asList(), Arrays.asList(left));
	}
}
