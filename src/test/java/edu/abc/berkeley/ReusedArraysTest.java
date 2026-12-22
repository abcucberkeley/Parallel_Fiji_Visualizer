package edu.abc.berkeley;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;

import java.io.File;
import java.lang.reflect.Method;
import java.nio.file.Files;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import ij.IJ;
import ij.ImagePlus;
import ij.ImageStack;
import ij.VirtualStack;
import ij.plugin.ParallelFolderOpener;
import ij.plugin.PlugIn;
import ij.process.ByteProcessor;
import ij.process.FloatProcessor;
import ij.process.ImageProcessor;
import ij.process.ShortProcessor;

/**
 * Stacks that fill the array they gave for one plane with the next: one array
 * for every plane, or a pool of two or three in turn, virtual or not. The
 * planes that are saved, or put in a folder's stack, are the right ones.
 */
public class ReusedArraysTest {

	@Rule
	public TemporaryFolder tmp = new TemporaryFolder();

	private boolean saves;

	@Before
	@After
	public void defaults() {
		if (saves) ParallelWriteNative.setRunBytes(0);
		RunBuffers.availableForTests = null;
	}

	/** Value i of plane n (1-based) */
	private static float value(int bits, int n, int i) {
		return bits == 8 ? (n * 37 + i * 11) % 251 + 1 : bits == 16 ? (n * 1009 + i * 7) % 65000 + 1 : n * 1009 + i * 0.25f;
	}

	/** The arrays given in turn, each filled with the plane asked for. */
	private static final class Pool {
		final int bits;
		final ImageProcessor[] arrays;
		int turn = 0;

		Pool(int bits, int w, int h, int arrays) {
			this.bits = bits;
			this.arrays = new ImageProcessor[arrays];
			for (int i = 0; i < arrays; i++)
				this.arrays[i] = bits == 8 ? new ByteProcessor(w, h) : bits == 16 ? new ShortProcessor(w, h) : new FloatProcessor(w, h);
		}

		ImageProcessor plane(int n) {
			ImageProcessor ip = arrays[turn++ % arrays.length];
			for (int i = 0; i < ip.getPixelCount(); i++) ip.setf(i, value(bits, n, i));
			return ip;
		}
	}

	private static ImageStack reusing(int bits, int w, int h, int planes, int arrays, boolean virtual) {
		Pool pool = new Pool(bits, w, h, arrays);
		if (virtual) return new VirtualStack(w, h, null, null) {
			@Override
			public int getSize() {
				return planes;
			}

			@Override
			public int getBitDepth() {
				return bits;
			}

			@Override
			public ImageProcessor getProcessor(int n) {
				return pool.plane(n);
			}
		};
		return new ImageStack(w, h) {
			@Override
			public int getSize() {
				return planes;
			}

			@Override
			public int size() {
				return planes;
			}

			@Override
			public int getBitDepth() {
				return bits;
			}

			@Override
			public ImageProcessor getProcessor(int n) {
				return pool.plane(n);
			}

			@Override
			public Object getPixels(int n) {
				return pool.plane(n).getPixels();
			}

			@Override
			public String getSliceLabel(int n) {
				return null;
			}

			@Override
			public void setPixels(Object pixels, int n) { }

			// (ImagePlus takes no stack without a first one)
			@Override
			public Object[] getImageArray() {
				Object[] all = new Object[planes];
				for (int i = 0; i < planes; i++) all[i] = pool.arrays[i % arrays].getPixels();
				return all;
			}
		};
	}

	private static void assertPlanes(String what, int bits, int planes, ImagePlus read) {
		assertNotNull(what + ": nothing read back", read);
		assertEquals(what + ": planes", planes, read.getStackSize());
		for (int n = 1; n <= planes; n++) {
			ImageProcessor ip = read.getStack().getProcessor(n);
			for (int i = 0; i < ip.getPixelCount(); i++)
				if (ip.getf(i) != value(bits, n, i)) assertEquals(what + ": plane " + n + ", pixel " + i, value(bits, n, i), ip.getf(i), 0f);
		}
	}

	private interface Save {
		void to(ImagePlus imp, String what) throws Exception;
	}

	/** Every bit depth, 3D and hyperstack, virtual or not, with one array and pools of two and three. */
	private void each(int w, int h, int[][] shapes, Save save) throws Exception {
		Natives.required();
		saves = true;
		for (int bits : new int[] { 8, 16, 32 })
			for (int[] czt : shapes)
				for (boolean virtual : new boolean[] { true, false })
					for (int arrays = 1; arrays <= 3; arrays++) {
						ImageStack stack = reusing(bits, w, h, czt[0] * czt[1] * czt[2], arrays, virtual);
						assertEquals(virtual, stack.isVirtual());
						ImagePlus imp = new ImagePlus("reused", stack);
						imp.setDimensions(czt[0], czt[1], czt[2]);
						save.to(imp, bits + " bits, " + czt[0] + " x " + czt[1] + " x " + czt[2] + (virtual ? ", virtual, " : ", not virtual, ")
							+ arrays + " array(s)");
					}
	}

	/** Saved in one run, in several, and in several with the next read while one is written. */
	@Test
	public void tiffsHaveTheRightPlanes() throws Exception {
		each(13, 9, new int[][] { { 1, 23, 1 }, { 2, 4, 3 } }, (imp, what) -> {
			long planeBytes = 13 * 9 * imp.getBitDepth() / 8;
			for (long runBytes : new long[] { 0, 7 * planeBytes })
				for (long free : new long[] { 0, Long.MAX_VALUE }) {
					ParallelWriteNative.setRunBytes(runBytes);
					RunBuffers.availableForTests = () -> free;
					File file = new File(tmp.getRoot(), "a.tif");
					PWT.write(imp, file.getPath());
					assertPlanes(what + ", runs of " + runBytes, imp.getBitDepth(), imp.getStackSize(), new PRT(file.getPath(), false).getImp());
				}
		});
	}

	/** Saved in one run, and in runs of one chunk row of one channel and time point. */
	@Test
	public void zarrsHaveTheRightPlanes() throws Exception {
		int[] saved = { 0 };
		each(13, 9, new int[][] { { 1, 300, 1 }, { 2, 4, 3 } }, (imp, what) -> {
			for (long runBytes : new long[] { 0, 1 }) {
				ParallelWriteNative.setRunBytes(runBytes);
				File dir = new File(tmp.getRoot(), "a" + saved[0]++ + ".zarr");
				PWZ.write(imp, dir);
				ImagePlus read = new PRZ(dir.getPath(), false).getImp();
				assertPlanes(what + ", runs of " + runBytes, imp.getBitDepth(), imp.getStackSize(), read);
				assertEquals(what, imp.getNChannels() + " " + imp.getNSlices() + " " + imp.getNFrames(),
					read.getNChannels() + " " + read.getNSlices() + " " + read.getNFrames());
			}
		});
	}

	/** Stands in for a plugin of the user's that reads a format ImageJ does not know. */
	public static final class Reader extends ImagePlus implements PlugIn {
		static boolean virtual;

		@Override
		public void run(String path) {
			setStack("read", reusing(16, 6, 5, 7, 1, virtual));
			setFileInfo(new ij.io.FileInfo());
		}
	}

	/** A folder's stack keeps the planes of its files: not the arrays that a file's stack goes on filling. */
	@Test
	public void foldersKeepTheRightPlanes() throws Exception {
		Method set = IJ.class.getDeclaredMethod("setClassLoader", ClassLoader.class);
		set.setAccessible(true);
		set.invoke(null, new ClassLoader(getClass().getClassLoader()) {
			@Override
			public Class<?> loadClass(String name) throws ClassNotFoundException {
				return name.equals("HandleExtraFileTypes") ? Reader.class : super.loadClass(name);
			}
		});
		try {
			for (boolean virtual : new boolean[] { true, false }) {
				Reader.virtual = virtual;
				File dir = tmp.newFolder();
				for (String name : new String[] { "a.unknown", "b.unknown" })
					Files.write(new File(dir, name).toPath(), new byte[200]);
				ImagePlus imp = ParallelFolderOpener.open(dir.getPath(), "nohyperstack", null);
				assertNotNull("the folder did not open", imp);
				assertEquals(14, imp.getStackSize());
				assertFalse(imp.getStack().isVirtual());
				for (int n = 1; n <= 14; n++) {
					short[] expected = (short[]) reusing(16, 6, 5, 7, 1, true).getPixels((n - 1) % 7 + 1);
					assertArrayEquals((virtual ? "virtual" : "not virtual") + ", plane " + n, expected, (short[]) imp.getStack().getPixels(n));
				}
			}
		}
		finally {
			IJ.resetClassLoader();
		}
	}
}
