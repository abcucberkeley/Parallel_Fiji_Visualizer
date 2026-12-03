package edu.abc.berkeley;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import ij.ImagePlus;
import ij.ImageStack;
import ij.process.ByteProcessor;
import ij.process.FloatProcessor;
import ij.process.ShortProcessor;

/**
 * On Windows a child process inherits every inheritable file handle the
 * process has open when it starts, and holds it until it exits; until
 * cpp-zarr 1.8.2, cpp-zarr's files were opened so, without sharing their
 * deletion, and while a child held one it could be neither renamed nor
 * removed. Fiji starts such children (reg.exe at startup), and so can other
 * plugins, on threads of their own while a save runs. Zarr saves made for
 * 30 s while two threads each start a short child process (reg.exe, as Fiji
 * does) 20 ms after the last one exited, about 1,000 children in all,
 * succeed, and leave no temporary file in the arrays they write: for 15 s
 * new arrays, and for 15 s saves over arrays saved before, in place.
 * (Before the saves wrote their chunks under their own names and retried
 * their metadata, about one new array's save failed so per 110 children
 * started, small saves and big alike: several failures expected here. With
 * the chunks renamed into place as before, this test saw 59 failed saves in
 * 1,607. A save in place still renames each chunk into place: with
 * cpp-zarr 1.8.1, 21 to 44 of about 1,600 saves in place failed here.)
 *
 * Windows only: elsewhere an open file stops no rename.
 */
public class ChildProcessSaveTest {

	private static final boolean WINDOWS = System.getProperty("os.name").startsWith("Windows");

	/** What a saved array holds: its metadata, and chunk files under their names (0/1/2) */
	private static final Pattern SAVED = Pattern.compile("\\.zarray|\\.zattrs|\\d+(/\\d+)*");

	@Rule
	public TemporaryFolder tmp = new TemporaryFolder();

	@BeforeClass
	public static void windowsWithNatives() {
		assumeTrue("an open file stops a rename on Windows only", WINDOWS);
		Natives.required();
	}

	private static ImagePlus image(int bits, int w, int h, int c, int z, int t, long seed) {
		ImageStack s = new ImageStack(w, h);
		Random r = new Random(seed);
		for (int n = 0; n < c * z * t; n++) {
			if (bits == 8) {
				byte[] p = new byte[w * h];
				r.nextBytes(p);
				s.addSlice(new ByteProcessor(w, h, p, null));
			}
			else if (bits == 16) {
				short[] p = new short[w * h];
				for (int i = 0; i < p.length; i++) p[i] = (short) r.nextInt(65536);
				s.addSlice(new ShortProcessor(w, h, p, null));
			}
			else {
				float[] p = new float[w * h];
				for (int i = 0; i < p.length; i++) p[i] = (float) r.nextGaussian() * 1000f;
				s.addSlice(new FloatProcessor(w, h, p));
			}
		}
		ImagePlus imp = new ImagePlus("image", s);
		imp.setDimensions(c, z, t);
		return imp;
	}

	/** Every file under dir, by its path relative to dir ('/' between names). */
	private static List<String> files(File dir) throws IOException {
		List<String> names = new ArrayList<>();
		Path root = dir.toPath();
		try (Stream<Path> all = Files.walk(root)) {
			for (Path p : (Iterable<Path>) all::iterator)
				if (Files.isRegularFile(p)) names.add(root.relativize(p).toString().replace(File.separatorChar, '/'));
		}
		return names;
	}

	private static void assertSamePlanes(String what, ImagePlus expected, ImagePlus read) {
		assertEquals(what + ": planes", expected.getStackSize(), read.getStackSize());
		for (int n = 1; n <= expected.getStackSize(); n++) {
			Object a = expected.getStack().getPixels(n), b = read.getStack().getPixels(n);
			if (a instanceof byte[]) assertArrayEquals(what + ": plane " + n, (byte[]) a, (byte[]) b);
			else if (a instanceof short[]) assertArrayEquals(what + ": plane " + n, (short[]) a, (short[]) b);
			else assertArrayEquals(what + ": plane " + n, (float[]) a, (float[]) b, 0f);
		}
	}

	/** Removes a saved array, waiting up to 2 s for a child that inherited one of its files to exit. */
	private static boolean remove(File dir) throws InterruptedException {
		for (int i = 0; i < 100; i++) {
			if (PWZ.deleteTree(dir)) return true;
			Thread.sleep(20);
		}
		return false;
	}

	@Test
	public void zarrSavesSucceedWhileChildProcessesStart() throws Exception {
		List<ImagePlus> small = new ArrayList<>();
		small.add(image(16, 300, 200, 1, 20, 1, 1));
		small.add(image(8, 257, 131, 1, 7, 1, 2));
		small.add(image(32, 128, 96, 1, 5, 1, 3));
		small.add(image(16, 70, 50, 2, 3, 4, 4));
		small.add(image(16, 64, 48, 1, 3, 1, 5));
		// 16 chunks of 8 MB: a file is open longer, and a child more likely to inherit it
		ImagePlus big = image(16, 1024, 1024, 1, 64, 1, 6);

		AtomicInteger spawned = new AtomicInteger();
		Runnable spawn = () -> {
			// As Fiji starts it (any key will do: the child need only run)
			ProcessBuilder reg = new ProcessBuilder("reg", "query", "HKCU\\Software\\Classes\\fiji\\shell\\open\\command", "/ve")
				.redirectErrorStream(true).redirectOutput(new File("NUL"));
			while (!Thread.currentThread().isInterrupted()) {
				try {
					reg.start().waitFor();
					spawned.incrementAndGet();
					Thread.sleep(20);
				}
				catch (InterruptedException e) {
					return;
				}
				catch (IOException e) {
					throw new RuntimeException(e);
				}
			}
		};
		Thread[] spawners = new Thread[2];
		for (int k = 0; k < spawners.length; k++) {
			spawners[k] = new Thread(spawn, "child process spawner " + k);
			spawners[k].setDaemon(true);
			spawners[k].start();
		}

		List<String> failures = new ArrayList<>();
		List<String> strays = new ArrayList<>();
		List<String> mismatches = new ArrayList<>();
		int saves = 0, inPlaceSaves = 0, inPlaceFailures = 0;
		long began = System.nanoTime();
		List<File> arrays = new ArrayList<>();
		List<ImagePlus[]> versions = new ArrayList<>();
		int[] last = new int[small.size()];
		try {
			// New arrays, for the first half
			// (a child lives about as long as tens of small saves take, so they run for a while)
			for (int it = 0; System.nanoTime() - began < 15000000000L; it++) {
				List<ImagePlus> round = new ArrayList<>(small);
				if (it % 10 == 0) round.add(big);
				for (int k = 0; k < round.size(); k++) {
					ImagePlus imp = round.get(k);
					File dir = new File(tmp.getRoot(), "it" + it + "_" + k + ".zarr");
					saves++;
					try {
						PWZ.write(imp, dir);
					}
					catch (RuntimeException e) {
						failures.add(dir.getName() + ": " + e.getMessage());
						continue;
					}
					for (String f : files(dir))
						if (!SAVED.matcher(f).matches()) strays.add(dir.getName() + "/" + f);
					// (the first round, and the big ones, read back)
					if (it == 0 || imp == big) assertSamePlanes(dir.getName(), imp, new PRZ(dir.getPath(), false).getImp());
					// (thousands are saved, so each is removed once checked)
					if (!remove(dir)) strays.add(dir.getName() + " could not be removed");
				}
			}

			// Then, for the second half, each small image saved again and again
			// over its own array, in place, with other pixel values each time
			// (three versions in turn, so that a chunk left from either save
			// before differs from the one saved)
			for (int k = 0; k < small.size(); k++) {
				ImagePlus first = small.get(k);
				ImagePlus[] v = new ImagePlus[3];
				v[0] = first;
				for (int j = 1; j < 3; j++)
					v[j] = image(first.getBitDepth(), first.getWidth(), first.getHeight(), first.getNChannels(),
						first.getNSlices(), first.getNFrames(), 100 * j + k);
				versions.add(v);
				File dir = new File(tmp.getRoot(), "inplace_" + k + ".zarr");
				saves++;
				PWZ.write(first, dir);
				arrays.add(dir);
			}
			long inPlaceBegan = System.nanoTime();
			for (int it = 1; System.nanoTime() - inPlaceBegan < 15000000000L; it++) {
				for (int k = 0; k < small.size(); k++) {
					File dir = arrays.get(k);
					ImagePlus imp = versions.get(k)[it % 3];
					// (PWZ writes in place only into a folder that is not empty)
					String[] in = dir.list();
					assertTrue(dir.getName() + " is a folder with something in it", dir.isDirectory() && in != null && in.length > 0);
					saves++;
					inPlaceSaves++;
					try {
						PWZ.write(imp, dir);
					}
					catch (RuntimeException e) {
						failures.add(dir.getName() + " (in place, " + it + "): " + e.getMessage());
						inPlaceFailures++;
						continue;
					}
					last[k] = it % 3;
					// (every 5th round reads back: a stale chunk shows as the other version's pixels)
					if (it % 5 == 0) {
						try {
							assertSamePlanes(dir.getName() + " (in place, " + it + ")", imp, new PRZ(dir.getPath(), false).getImp());
						}
						catch (AssertionError e) {
							mismatches.add(e.getMessage());
						}
					}
				}
			}
		}
		finally {
			for (Thread t : spawners) t.interrupt();
			for (Thread t : spawners) t.join(5000);
		}
		String summary = saves + " saves (" + inPlaceSaves + " in place) in " + (System.nanoTime() - began) / 1000000 + " ms, "
			+ spawned.get() + " child processes";
		System.out.println("ChildProcessSaveTest: " + summary + "; " + failures.size() + " failed (" + inPlaceFailures + " in place), "
			+ mismatches.size() + " read back other pixels");
		assertTrue("the spawner started children throughout (" + summary + ")", spawned.get() > 100);
		assertEquals("failed saves (" + summary + "), the first: " + failures.subList(0, Math.min(5, failures.size())), 0, failures.size());
		assertEquals("saves in place that read back other pixels", new ArrayList<String>(), mismatches);
		// The last save over each array, always read back (once every save has succeeded)
		for (int k = 0; k < arrays.size(); k++) {
			File dir = arrays.get(k);
			assertSamePlanes(dir.getName() + " (in place, last)", versions.get(k)[last[k]], new PRZ(dir.getPath(), false).getImp());
			for (String f : files(dir))
				if (!SAVED.matcher(f).matches()) strays.add(dir.getName() + "/" + f);
		}
		assertEquals("temporary files left in saved arrays", new ArrayList<String>(), strays);
		// Nor any part left beside them
		List<String> beside = new ArrayList<>(java.util.Arrays.asList(tmp.getRoot().list()));
		java.util.Collections.sort(beside);
		List<String> kept = new ArrayList<>();
		for (File dir : arrays) kept.add(dir.getName());
		assertEquals("nothing is left beside the saved arrays", kept, beside);
	}
}
