package edu.abc.berkeley;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.IntConsumer;

import org.junit.After;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import ij.ImagePlus;
import ij.ImageStack;
import ij.VirtualStack;
import ij.process.ImageProcessor;
import ij.process.ShortProcessor;

/**
 * A virtual stack's save reads the next run of planes while one is written:
 * the same files, the same failures as one after the other, and only with the
 * memory it takes.
 */
public class RunBuffersTest {

	@Rule
	public TemporaryFolder tmp = new TemporaryFolder();

	@BeforeClass
	public static void nativesRequired() {
		Natives.required();
	}

	@After
	public void defaults() {
		ParallelWriteNative.setRunBytes(0);
		RunBuffers.availableForTests = null;
		RunBuffers.losesWritersForTests.set(0);
		for (Thread t : Thread.getAllStackTraces().keySet())
			assertTrue("a writing thread is left", !t.getName().equals("PFV save writer") || !t.isAlive());
	}

	private static RunBuffers two() {
		return RunBuffers.allocate(10, 16, 1, true);
	}

	/** The write of a run does not end before the next run is being filled: it would wait for ever if they took turns. */
	@Test
	public void theNextRunIsFilledWhileOneIsWritten() throws Exception {
		final int n = 5;
		CountDownLatch[] filling = new CountDownLatch[n + 1];
		for (int i = 0; i <= n; i++) filling[i] = new CountDownLatch(1);
		List<String> written = new ArrayList<>();
		Thread caller = Thread.currentThread();
		try (RunBuffers runs = two()) {
			ParallelWriteNative.PlaneBuffer[] of = new ParallelWriteNative.PlaneBuffer[n];
			for (int i = 0; i < n; i++) {
				final int k = i;
				runs.next(b -> {
					assertEquals("the image is used on the save's thread only", caller, Thread.currentThread());
					of[k] = b;
					assertTrue("a buffer filled again before it is written", k == 0 || of[k - 1] != b);
					filling[k].countDown();
				}, b -> {
					try {
						assertTrue("run " + (k + 1) + " is not filled meanwhile", k == n - 1 || filling[k + 1].await(60, TimeUnit.SECONDS));
					}
					catch (InterruptedException e) {
						throw new IllegalStateException(e);
					}
					assertEquals(of[k], b);
					written.add("run " + k);
				});
			}
			runs.finish();
		}
		assertEquals(Arrays.asList("run 0", "run 1", "run 2", "run 3", "run 4"), written);
	}

	/** Fills and writes 4 runs, failing where told; what is thrown, and the runs written. */
	private static String outcome(boolean overlap, int fillFails, int writeFails) {
		List<Integer> written = new ArrayList<>();
		String thrown = "nothing";
		try (RunBuffers runs = RunBuffers.allocate(10, 16, 1, overlap)) {
			for (int i = 0; i < 4; i++) {
				final int k = i;
				runs.next(b -> {
					if (k == fillFails) throw new IllegalStateException("fill " + k);
				}, b -> {
					if (k == writeFails) throw new UnsatisfiedLinkError("write " + k);
					written.add(k);
				});
			}
			runs.finish();
		}
		catch (IllegalStateException | UnsatisfiedLinkError e) {
			thrown = e.getMessage();
		}
		return thrown + ", written " + written;
	}

	@Test
	public void failuresAreThoseOfOneAfterTheOther() {
		for (int fill = 0; fill <= 4; fill++)
			for (int write = 0; write <= 4; write++)
				assertEquals("fill " + fill + ", write " + write, outcome(false, fill, write), outcome(true, fill, write));
	}

	@Test
	public void anInterruptIsKeptAndTheSaveGoesOn() {
		Thread.currentThread().interrupt();
		assertEquals("nothing, written [0, 1, 2, 3]", outcome(true, 4, 4));
		assertTrue(Thread.interrupted());
	}

	// ---- Saves ------------------------------------------------------------

	private static short[] plane(int n) {
		short[] p = new short[300];
		for (int i = 0; i < p.length; i++) p[i] = (short) (n * 1009 + i * 7);
		return p;
	}

	/** n planes of 20 x 15 pixels, in memory or virtual (atPlane is then called as each is read). */
	private static ImagePlus image(int n, IntConsumer atPlane) {
		if (atPlane == null) {
			ImageStack stack = new ImageStack(20, 15);
			for (int i = 1; i <= n; i++) stack.addSlice(null, plane(i));
			return new ImagePlus("image", stack);
		}
		return new ImagePlus("virtual", new VirtualStack(20, 15, null, null) {
			@Override
			public int getSize() {
				return n;
			}

			@Override
			public int getBitDepth() {
				return 16;
			}

			@Override
			public ImageProcessor getProcessor(int i) {
				atPlane.accept(i);
				return new ShortProcessor(20, 15, plane(i), null);
			}
		});
	}

	@Test
	public void tiffsReadAheadAreTheSameFile() throws Exception {
		File one = new File(tmp.getRoot(), "one.tif"), two = new File(tmp.getRoot(), "two.tif");
		// (runs of half as many planes, in the memory of one, where there is no other)
		for (int planes : new int[] { 1, 2, 3, 8, 40, -2, -3, -8, -40 }) {
			RunBuffers.availableForTests = () -> planes > 0 ? Long.MAX_VALUE : 0;
			ParallelWriteNative.setRunBytes(Math.abs(planes) * 600);
			int before = RunBuffers.overlapped;
			PWT.write(image(41, null), one.getPath());
			assertEquals("an image in memory is written run by run", before, RunBuffers.overlapped);
			PWT.write(image(41, n -> { }), two.getPath());
			assertEquals("a virtual stack is read ahead", before + 1, RunBuffers.overlapped);
			assertArrayEquals(Files.readAllBytes(one.toPath()), Files.readAllBytes(two.toPath()));
		}
		ParallelWriteNative.setRunBytes(41 * 600);
		int before = RunBuffers.overlapped;
		PWT.write(image(41, n -> { }), two.getPath());
		assertEquals("one run has nothing to read ahead", before, RunBuffers.overlapped);
	}

	/** Runs of a single plane, which cannot be halved, are read ahead only where a second buffer has room. */
	@Test
	public void aSecondBufferNeedsFreeMemory() throws Exception {
		ParallelWriteNative.setRunBytes(1);
		long both = 2 * 600;
		for (long free : new long[] { both - 1, both }) {
			RunBuffers.availableForTests = () -> free;
			int before = RunBuffers.overlapped;
			PWT.write(image(60, n -> { }), new File(tmp.getRoot(), free + ".tif").getPath());
			assertEquals(free + " bytes free", free == both ? 1 : 0, RunBuffers.overlapped - before);
		}
	}

	private static File part(File folder) {
		for (File f : folder.listFiles()) if (f.getName().endsWith(".part")) return f;
		throw new AssertionError("no part in " + folder);
	}

	/** A write that fails while the next run is read fails the save, which leaves nothing. */
	@Test
	public void aFailedWriteLeavesNothing() throws Exception {
		ParallelWriteNative.setRunBytes(1);
		RunBuffers.availableForTests = () -> Long.MAX_VALUE;
		File folder = tmp.getRoot();
		// The part becomes a folder, which no later run can be appended to
		// (not on Windows, which removes no file that is being written)
		if (PWT.WINDOWS) return;
		ImagePlus tiff = image(30, n -> {
			if (n != 4) return;
			File part = part(folder);
			for (int i = 0; i < 1000 && !part.isDirectory(); i++) {
				part.delete();
				part.mkdir();
			}
		});
		assertSaveFails(() -> PWT.write(tiff, new File(folder, "failed.tif").getPath()));
	}

	private void assertSaveFails(Runnable save) {
		try {
			save.run();
			fail("the save did not fail");
		}
		catch (RuntimeException e) {
			// as it should
		}
		assertEquals("what the failed save left", 0, tmp.getRoot().list().length);
	}

	/** The writing thread ends without its last lines, as with the heap full: the save fails, says why and leaves no file. */
	@Test(timeout = 60000)
	public void aLostWriterFailsTheSave() {
		ImagePlus imp = image(60, n -> { });
		ParallelWriteNative.setRunBytes(7 * 600);
		RunBuffers.availableForTests = () -> Long.MAX_VALUE;
		RunBuffers.losesWritersForTests.set(1);
		try {
			PWT.write(imp, new File(tmp.getRoot(), "lost.tif").getPath());
			fail("saved without its writer");
		}
		catch (RuntimeException e) {
			assertTrue(e.getMessage(), e.getMessage().contains("ended early"));
		}
		assertEquals("files left", 0, tmp.getRoot().list().length);
	}
}
