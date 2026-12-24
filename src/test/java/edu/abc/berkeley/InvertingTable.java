package edu.abc.berkeley;

import static org.junit.Assert.assertEquals;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Vector;

import ij.ImagePlus;
import ij.Prefs;
import ij.macro.Interpreter;
import ij.measure.Calibration;
import ij.measure.Measurements;

/**
 * ImageJ's "Use inverting lookup table", switched on from the image shown at
 * index from on, until this is closed. show() then inverts the tables of 8-bit
 * images as it makes their windows, which a test without any does here, as
 * the image is given to ImageJ's list of a macro's images.
 */
final class InvertingTable implements AutoCloseable {

	/** The optical density of the images of {@link #files}, whether their table is inverted or not. */
	private static final double DENSITY = -Math.log10(200 / 255.0);

	private final boolean before = Prefs.useInvertingLut;
	private final Field images = Interpreter.class.getDeclaredField("imageTable");

	InvertingTable(int from) throws Exception {
		Method invert = ImagePlus.class.getDeclaredMethod("invertLookupTable");
		invert.setAccessible(true);
		images.setAccessible(true);
		Prefs.useInvertingLut = from == 0;
		images.set(null, new Vector<ImagePlus>() {
			private static final long serialVersionUID = 1L;

			@Override
			public synchronized boolean add(ImagePlus imp) {
				if (Prefs.useInvertingLut && imp.getBitDepth() == 8 && !imp.isInvertedLut()) {
					try {
						invert.invoke(imp);
					}
					catch (ReflectiveOperationException e) {
						throw new RuntimeException(e);
					}
				}
				super.add(imp);
				if (size() == from) Prefs.useInvertingLut = true;
				return true;
			}
		});
	}

	/** n 8-bit TIFFs of one plane or three, without ImageJ's description. */
	static List<File> files(File folder, int n) {
		List<File> files = new ArrayList<File>();
		for (int k = 0; k < n; k++) {
			byte[][] s = new byte[1 + k % 2 * 2][40 * 30];
			for (byte[] plane : s) Arrays.fill(plane, (byte) 200);
			files.add(new File(folder, "gel" + k + ".tif"));
			new ParallelWriteNative().parallelWriteTiff(files.get(k).getPath(), s, 40, 30, s.length, 8);
		}
		return files;
	}

	/** Each of the images measures the density of its file: one whose calibration was made before its table was inverted would not. */
	static void assertDensities(List<ImagePlus> shown, int inverted) {
		int n = 0;
		for (ImagePlus imp : shown) {
			if (imp.isInvertedLut()) n++;
			imp.getCalibration().setFunction(Calibration.UNCALIBRATED_OD, null, "Uncalibrated OD");
			assertEquals(imp.getTitle(), DENSITY, imp.getStatistics(Measurements.MEAN).mean, 0.01);
		}
		assertEquals("inverted", inverted, n);
	}

	@Override
	public void close() throws Exception {
		Prefs.useInvertingLut = before;
		images.set(null, null);
	}
}
