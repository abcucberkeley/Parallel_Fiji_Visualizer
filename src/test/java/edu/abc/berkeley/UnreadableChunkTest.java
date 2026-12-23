package edu.abc.berkeley;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.junit.Assume.assumeNoException;
import static org.junit.Assume.assumeTrue;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;

import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import ij.ImagePlus;

/**
 * Zarr chunk files that open but cannot be read whole, read through PRZ: a
 * folder in a chunk file's place, a file whose read fails, a file cut short.
 * Each read fails with an error that names the chunk file and shows no
 * pixels, and reads after it, on the same thread, read right. Through
 * cpp-zarr 1.8.3 the reader did not look at its read of a chunk file: a
 * folder, which Linux and macOS open for reading, failed on most Linux file
 * systems with "Read error: std::bad_alloc" (it has no size there, or a huge
 * one; where it has a small one, the thread's previous chunk was decoded in
 * its place) and left the thread's buffer so that its next read crashed,
 * Fiji with it; and a file whose read fails decoded the bytes the thread had
 * read before, another chunk's (other pixels with no error, or a decoder's
 * error). And a damaged blosc chunk, after which other arrays read wrong.
 */
public class UnreadableChunkTest {

	private static final boolean WINDOWS = System.getProperty("os.name").startsWith("Windows");

	@Rule
	public TemporaryFolder tmp = new TemporaryFolder();

	@BeforeClass
	public static void nativesRequired() {
		Natives.required();
	}

	// (z, y, x): four chunks along x, each a zstd frame of fewer bytes than a
	// page (the size of the files of sysfs used below)
	private static final long[] SHAPE = { 2, 16, 64 }, CHUNKS = { 2, 16, 16 };
	private static final String ZYX = "{\"_ARRAY_DIMENSIONS\": [\"z\", \"y\", \"x\"]}";
	/** The chunk made unreadable: the second along x. */
	private static final String KEY = "0/0/1";

	private File array(String name) throws IOException {
		return ZarrFixture.writeV2Zstd(new File(tmp.getRoot(), name), SHAPE, CHUNKS, ZYX);
	}

	private static File chunk(File dir) {
		return new File(dir, KEY.replace('/', File.separatorChar));
	}

	/** dir reads as the fixture wrote it. */
	private static void assertReads(File dir) {
		ImagePlus imp = new PRZ(dir.getPath(), false).getImp();
		assertNotNull("no image", imp);
		assertEquals("slices", SHAPE[0], imp.getStackSize());
		int[] axes = ZarrAxisOrder.roles("zyx");
		for (int z = 0; z < SHAPE[0]; z++)
			assertArrayEquals("z" + z, ZarrFixture.plane(SHAPE, axes, 0, z, 0), (short[]) imp.getStack().getPixels(z + 1));
	}

	/**
	 * A read of dir fails with an error that names its chunk file KEY
	 * (cpp-zarr names it as the array's path, "/", the empty folder of a v2
	 * array's chunks, "/" and the key), followed by what unless it is null.
	 * Returns the error.
	 */
	private static String assertFails(File dir, String what) {
		ImagePlus imp;
		try {
			imp = new PRZ(dir.getPath(), false).getImp();
		}
		catch (RuntimeException e) {
			String msg = String.valueOf(e.getMessage());
			assertTrue(msg, msg.startsWith("Reading the Zarr failed: "));
			assertTrue(msg, msg.contains(dir.getPath()));
			assertTrue(msg, msg.contains("/" + KEY + (what == null ? "" : " " + what)));
			return msg;
		}
		fail("the read did not fail" + (imp == null ? ", and gave no image" : ""));
		return null;
	}

	/** Runs steps on a thread of its own whose native reads use at most threads threads; what it throws is thrown again. */
	private static void onThread(int threads, Callable<Void> steps) throws Exception {
		FutureTask<Void> task = new FutureTask<Void>(() -> {
			ParallelReadNative.limitThreads(threads);
			return steps.call();
		});
		Thread t = new Thread(task, "unreadable chunk read");
		t.start();
		try {
			task.get();
		}
		catch (ExecutionException e) {
			if (e.getCause() instanceof Exception) throw (Exception) e.getCause();
			if (e.getCause() instanceof Error) throw (Error) e.getCause();
			throw e;
		}
	}

	/**
	 * A folder in a chunk file's place fails the read, twice, with 4 threads
	 * and with 1, after a read that gave the threads their buffers; and an
	 * array read after it reads right (through cpp-zarr 1.8.3 that read
	 * crashed on Linux). On Windows, which opens no folder as a file, the
	 * open fails, as it always did.
	 */
	@Test
	public void aFolderInAChunkFilesPlaceFailsTheRead() throws Exception {
		File good = array("good.zarr"), bad = array("bad.zarr");
		File folder = chunk(bad);
		Files.delete(folder.toPath());
		assertTrue(new File(folder, "in").mkdirs());
		String what = WINDOWS ? "could not be opened (Permission denied)" : "could not be opened (Is a directory)";
		for (int threads : new int[] { 4, 1 })
			onThread(threads, () -> {
				assertReads(good);
				// (the second read of a thread is the one that found the first's leftovers)
				for (int again = 0; again < 2; again++) assertFails(bad, what);
				assertReads(good);
				return null;
			});
		deleteTree(folder);
		Files.copy(chunk(good).toPath(), folder.toPath());
		for (int threads : new int[] { 4, 1 })
			onThread(threads, () -> {
				assertReads(bad);
				return null;
			});
	}

	/**
	 * Linux: a chunk file that opens and has a size but cannot be read (a
	 * link to a file of sysfs whose size is a page and whose read fails, as a
	 * file is whose read the storage fails) fails the read, with 1 thread
	 * and with 4, after reads of its other chunks; and once it is put back the
	 * array reads right. Through cpp-zarr 1.8.3 the bytes the thread had read
	 * before were decoded in its place.
	 */
	@Test
	public void aChunkFileThatCannotBeReadFailsTheRead() throws Exception {
		assumeTrue("a file of sysfs is needed", System.getProperty("os.name").startsWith("Linux"));
		Path unreadable = null;
		for (String f : new String[] { "/sys/class/net/lo/phys_port_id", "/sys/class/net/lo/speed" })
			if (unreadable == null && cannotBeRead(Paths.get(f))) unreadable = Paths.get(f);
		assumeTrue("no file of sysfs here that has a size and cannot be read", unreadable != null);
		File dir = array("unreadable.zarr");
		File file = chunk(dir), kept = new File(dir, "kept");
		Files.move(file.toPath(), kept.toPath());
		try {
			Files.createSymbolicLink(file.toPath(), unreadable);
		}
		catch (IOException | UnsupportedOperationException e) {
			assumeNoException("no link can be made here", e);
		}
		// (a folder mounted nosymfollow makes the link but does not follow it)
		assumeTrue("the link is not followed here", Files.isRegularFile(file.toPath()));
		for (int threads : new int[] { 1, 4 })
			onThread(threads, () -> {
				for (int again = 0; again < 2; again++)
					assertFails(dir, "could not be read (it may be damaged, or not match the array's metadata)");
				return null;
			});
		Files.delete(file.toPath());
		Files.move(kept.toPath(), file.toPath());
		for (int threads : new int[] { 1, 4 })
			onThread(threads, () -> {
				assertReads(dir);
				return null;
			});
	}

	/** Whether f is a file of a page whose read fails. */
	private static boolean cannotBeRead(Path f) {
		try {
			if (!Files.isRegularFile(f) || Files.size(f) != 4096) return false;
		}
		catch (IOException e) {
			return false;
		}
		try (FileInputStream in = new FileInputStream(f.toFile())) {
			in.read();
			return false;
		}
		catch (IOException e) {
			return true;
		}
	}

	/**
	 * A chunk file cut short (half of its frame) fails the read with zstd's
	 * error, naming the file, and shows no pixels.
	 */
	@Test
	public void aChunkFileCutShortFailsTheRead() throws Exception {
		File dir = array("short.zarr");
		File file = chunk(dir);
		byte[] whole = Files.readAllBytes(file.toPath());
		Files.write(file.toPath(), Arrays.copyOf(whole, whole.length / 2));
		for (int threads : new int[] { 1, 4 })
			onThread(threads, () -> {
				String msg = assertFails(dir, null);
				assertTrue(msg, msg.contains("Decompression error"));
				return null;
			});
	}

	/** An array of 32 blosc chunks of 256 KB (byte shuffle), and its planes. */
	private static File bloscArray(File dir, short[][] planes, int seed) {
		final int w = 256, h = 256, z = planes.length;
		for (int n = 0; n < z; n++) {
			planes[n] = new short[w * h];
			for (int i = 0; i < w * h; i++) planes[n][i] = (short) (seed + n * 1009 + i * 3);
		}
		new ParallelWriteNative().parallelWriteZarrArray(dir.getPath(), planes, new long[] { h, w, z },
			new long[] { 64, 64, 32 }, new long[] { w, 1, (long) w * h }, "lz4", 16);
		return dir;
	}

	/**
	 * Blosc chunks with one flipped bit in their headers' flags (the bit that
	 * makes them chunks of blosc2's own format) fail the read, and an array
	 * read after it reads right. cpp-zarr 1.7.0 to 1.9.0 keeps each reader
	 * thread's blosc decoder between reads, and such a chunk leaves settings
	 * in it that healthy chunks were then decoded with: other pixels, with no
	 * error, in every array read from then on.
	 */
	@Test
	public void readsAfterADamagedBloscChunkAreRight() throws Exception {
		short[][] planes = new short[64][], others = new short[64][];
		File good = bloscArray(new File(tmp.getRoot(), "healthy.zarr"), planes, 1);
		File bad = bloscArray(new File(tmp.getRoot(), "damaged.zarr"), others, 20011);
		int damaged = 0;
		for (int y = 0; y < 4; y++)
			for (int x = 0; x < 4; x++)
				for (int z = 0; z < 2; z++) {
					Path file = bad.toPath().resolve(y + "/" + x + "/" + z);
					byte[] chunk = Files.readAllBytes(file);
					assertEquals("flags of a byte-shuffled, compressed chunk", 1, chunk[2] & 7);
					chunk[2] ^= 4;
					Files.write(file, chunk);
					damaged++;
				}
		assertEquals(32, damaged);
		for (int threads : new int[] { 1, 4 })
			onThread(threads, () -> {
				assertPlanes("before, " + threads + " threads", planes, good);
				try {
					new PRZ(bad.getPath(), false);
					fail("the read of the damaged array did not fail");
				}
				catch (RuntimeException e) {
					assertTrue(String.valueOf(e.getMessage()), String.valueOf(e.getMessage()).contains("Decompression error"));
				}
				assertPlanes("after, " + threads + " threads", planes, good);
				return null;
			});
	}

	private static void assertPlanes(String when, short[][] planes, File dir) {
		ImagePlus imp = new PRZ(dir.getPath(), false).getImp();
		assertEquals("slices", planes.length, imp.getStackSize());
		for (int n = 0; n < planes.length; n++)
			assertArrayEquals(when + ", plane " + n, planes[n], (short[]) imp.getStack().getPixels(n + 1));
	}

	private static void deleteTree(File f) throws IOException {
		File[] in = f.listFiles();
		if (in != null) for (File g : in) deleteTree(g);
		Files.delete(f.toPath());
	}
}
