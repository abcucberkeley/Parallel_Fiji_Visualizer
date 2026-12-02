package edu.abc.berkeley;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.junit.Assume.assumeTrue;

import java.io.Closeable;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import ij.ImagePlus;
import ij.ImageStack;
import ij.VirtualStack;
import ij.process.ImageProcessor;
import ij.process.ShortProcessor;

/**
 * A save writes under a hidden name and renames it when complete. On
 * Windows another program (a virus scanner, the indexer, a sync helper) can
 * hold the file, or a file in the folder, open for a moment, and the rename
 * is refused meanwhile: it is retried. A rename that still fails keeps the
 * complete save under its hidden name and says where it is, rather than
 * deleting it; a save that fails before the rename removes its part, as it
 * always did.
 *
 * The tests that hold files open run on Windows only (elsewhere an open file
 * does not stop a rename); the others run everywhere.
 */
public class RenameRetryTest {

	private static final boolean WINDOWS = System.getProperty("os.name").startsWith("Windows");

	private static final int W = 32, H = 24;

	@Rule
	public TemporaryFolder tmp = new TemporaryFolder();

	private final long retryMillis = PWT.renameRetryMillis;

	@After
	public void restore() {
		PWT.renameRetryMillis = retryMillis;
		ParallelWriteNative.setRunBytes(0);
		Thread.interrupted();
	}

	private static void windowsOnly() {
		assumeTrue("an open file stops a rename on Windows only", WINDOWS);
	}

	private static byte[] bytes(String s) {
		return s.getBytes(StandardCharsets.UTF_8);
	}

	/** A part folder holding a file a.txt. */
	private File partFolder(File target) throws IOException {
		File part = PWT.partOf(target);
		assertTrue(part.mkdir());
		Files.write(new File(part, "a.txt").toPath(), bytes("folder content"));
		return part;
	}

	private File partFile(File target) throws IOException {
		File part = PWT.partOf(target);
		Files.write(part.toPath(), bytes("file content"));
		return part;
	}

	/** Opens file as another program would: java.io shares reading and writing, not deletion (or renaming). */
	private static FileInputStream hold(File file) throws IOException {
		return new FileInputStream(file);
	}

	/** Closes c after ms on a thread of its own. */
	private static Thread closeAfter(Closeable c, long ms) {
		Thread t = new Thread(() -> {
			try {
				Thread.sleep(ms);
				c.close();
			}
			catch (Exception e) {
				throw new RuntimeException(e);
			}
		});
		t.start();
		return t;
	}

	@Test
	public void aFileHeldInAPartFolderForAMomentIsWaitedFor() throws Exception {
		windowsOnly();
		File target = new File(tmp.getRoot(), "out.zarr");
		File part = partFolder(target);
		Thread release = closeAfter(hold(new File(part, "a.txt")), 300);
		PWT.moveIntoPlace(part, target);
		release.join();
		assertFalse(part.exists());
		assertArrayEquals(bytes("folder content"), Files.readAllBytes(new File(target, "a.txt").toPath()));
	}

	@Test
	public void aPartFileHeldForAMomentIsWaitedFor() throws Exception {
		windowsOnly();
		File target = new File(tmp.getRoot(), "out.tif");
		File part = partFile(target);
		Thread release = closeAfter(hold(part), 300);
		PWT.moveIntoPlace(part, target);
		release.join();
		assertFalse(part.exists());
		assertArrayEquals(bytes("file content"), Files.readAllBytes(target.toPath()));
	}

	/** Held for longer than the retries: the part is kept, and the error names it. */
	private static void assertKept(File part, File target, File held, String content, File contentFile) throws Exception {
		PWT.renameRetryMillis = 1000;
		long start = System.nanoTime();
		try (FileInputStream in = hold(held)) {
			PWT.moveIntoPlace(part, target);
			fail("renamed " + part + " although it was held");
		}
		catch (PWT.PartKept e) {
			assertTrue(e.getMessage(), e.getMessage().contains(part.getPath()));
		}
		long ms = (System.nanoTime() - start) / 1000000;
		assertTrue("gave up after " + ms + " ms", ms >= 900 && ms < 5000);
		assertTrue(part.exists());
		assertArrayEquals(bytes(content), Files.readAllBytes(contentFile.toPath()));
	}

	@Test
	public void aPartFolderHeldTooLongIsKept() throws Exception {
		windowsOnly();
		File target = new File(tmp.getRoot(), "out.zarr");
		File part = partFolder(target);
		assertKept(part, target, new File(part, "a.txt"), "folder content", new File(part, "a.txt"));
		assertFalse(target.exists());
	}

	@Test
	public void aPartFileHeldTooLongIsKept() throws Exception {
		windowsOnly();
		File target = new File(tmp.getRoot(), "out.tif");
		File part = partFile(target);
		assertKept(part, target, part, "file content", part);
		assertFalse(target.exists());
	}

	/** An interrupted save stops waiting at once, and the thread stays interrupted. */
	@Test
	public void anInterruptStopsTheRetries() throws Exception {
		windowsOnly();
		File target = new File(tmp.getRoot(), "out.tif");
		File part = partFile(target);
		long start = System.nanoTime();
		try (FileInputStream in = hold(part)) {
			Thread.currentThread().interrupt();
			PWT.moveIntoPlace(part, target);
			fail("renamed " + part + " although it was held");
		}
		catch (PWT.PartKept e) {
			assertTrue("the interrupt was lost", Thread.interrupted());
		}
		long ms = (System.nanoTime() - start) / 1000000;
		assertTrue("waited " + ms + " ms", ms < 2000);
		assertTrue(part.exists());
	}

	/** A folder in the way is no program holding a file: it fails at once (everywhere), the part kept. */
	@Test
	public void aFolderInTheWayFailsAtOnceAndKeepsThePart() throws Exception {
		File target = new File(tmp.getRoot(), "out.tif");
		assertTrue(target.mkdir());
		Files.write(new File(target, "b.txt").toPath(), bytes("in the way"));
		File part = partFile(target);
		long start = System.nanoTime();
		try {
			PWT.moveIntoPlace(part, target);
			fail("renamed " + part + " over a folder");
		}
		catch (PWT.PartKept e) {
			assertTrue(e.getMessage(), e.getMessage().contains(part.getPath()));
		}
		long ms = (System.nanoTime() - start) / 1000000;
		assertTrue("waited " + ms + " ms", ms < 1000);
		assertArrayEquals(bytes("file content"), Files.readAllBytes(part.toPath()));
	}

	/** A part that is gone is no save to keep: the rename's own error. */
	@Test
	public void aMissingPartIsNotKept() throws Exception {
		File target = new File(tmp.getRoot(), "out.tif");
		try {
			PWT.moveIntoPlace(PWT.partOf(target), target);
			fail("renamed a part that is not there");
		}
		catch (PWT.PartKept e) {
			fail(e.getMessage());
		}
		catch (IOException e) {
			// (as before)
		}
	}

	/** The message names the kept part as it is, not as the file chosen (as naming does for other errors). */
	@Test
	public void namingLeavesAKeptPartsMessage() {
		File target = new File(tmp.getRoot(), "out.tif"), part = PWT.partOf(target);
		RuntimeException kept = new RuntimeException("kept as " + part, new PWT.PartKept("kept as " + part, new IOException()));
		assertTrue(PWT.naming(kept, part, target) == kept);
		RuntimeException other = new RuntimeException("cannot write " + part);
		assertEquals("cannot write " + target, PWT.naming(other, part, target).getMessage());
	}

	// Through the saves

	private static short[] plane(int n) {
		short[] p = new short[W * H];
		for (int i = 0; i < p.length; i++) p[i] = (short) (n * 1009 + i * 3 + 1);
		return p;
	}

	private static ImagePlus stack(int planes) {
		ImageStack stack = new ImageStack(W, H);
		for (int n = 0; n < planes; n++) stack.addSlice(new ShortProcessor(W, H, plane(n), null));
		return new ImagePlus("saved", stack);
	}

	/** A virtual stack of the planes of stack(planes) that calls onPlane before giving plane n (from 1). */
	private interface OnPlane {
		void at(int n) throws Exception;
	}

	private static ImagePlus virtual(int planes, OnPlane onPlane) {
		ImageStack stack = new VirtualStack(W, H, null, null) {
			@Override
			public int getSize() {
				return planes;
			}

			@Override
			public int getBitDepth() {
				return 16;
			}

			@Override
			public ImageProcessor getProcessor(int n) {
				try {
					onPlane.at(n);
				}
				catch (RuntimeException e) {
					throw e;
				}
				catch (Exception e) {
					throw new RuntimeException(e);
				}
				return new ShortProcessor(W, H, plane(n - 1), null);
			}
		};
		return new ImagePlus("virtual", stack);
	}

	/** The hidden parts in folder. */
	private static List<File> parts(File folder) {
		List<File> parts = new ArrayList<>();
		File[] all = folder.listFiles();
		if (all != null) for (File f : all) if (f.getName().startsWith(".") && f.getName().endsWith(".part")) parts.add(f);
		return parts;
	}

	private static File onlyPart(File folder) {
		List<File> parts = parts(folder);
		assertEquals("parts in " + folder + ": " + parts, 1, parts.size());
		return parts.get(0);
	}

	private static void assertSamePlanes(ImagePlus expected, ImagePlus read) {
		assertNotNull("nothing read back", read);
		assertEquals("planes", expected.getStackSize(), read.getStackSize());
		for (int n = 1; n <= expected.getStackSize(); n++)
			assertArrayEquals("plane " + n, (short[]) expected.getStack().getPixels(n), (short[]) read.getStack().getPixels(n));
	}

	/** The save of a TIFF over a folder fails at the rename; the TIFF is kept under its hidden name, complete. */
	@Test
	public void aTiffWhoseRenameFailsIsKept() throws Exception {
		Natives.required();
		PWT.renameRetryMillis = 1000;
		ImagePlus imp = stack(3);
		File file = new File(tmp.getRoot(), "saved.tif");
		assertTrue(file.mkdir());
		Files.write(new File(file, "b.txt").toPath(), bytes("in the way"));
		File folder = file.getParentFile();
		try {
			PWT.write(imp, file.getPath());
			fail("saved over a folder");
		}
		catch (RuntimeException e) {
			File part = onlyPart(folder);
			assertTrue(e.getMessage(), e.getMessage().contains(part.getPath()));
			File copy = new File(folder, "copy.tif");
			Files.copy(part.toPath(), copy.toPath());
			assertSamePlanes(imp, new PRT(copy.getPath(), false).getImp());
		}
	}

	/** The save of a Zarr array over a file fails at the rename; the array is kept under its hidden name, complete. */
	@Test
	public void aZarrWhoseRenameFailsIsKept() throws Exception {
		Natives.required();
		PWT.renameRetryMillis = 1000;
		ImagePlus imp = stack(3);
		File dir = new File(tmp.getRoot(), "saved.zarr");
		Files.write(dir.toPath(), bytes("in the way"));
		try {
			PWZ.write(imp, dir);
			fail("saved over a file");
		}
		catch (RuntimeException e) {
			File part = onlyPart(tmp.getRoot());
			assertTrue(e.getMessage(), e.getMessage().contains(part.getPath()));
			File copy = new File(tmp.getRoot(), "copy.zarr");
			Files.move(part.toPath(), copy.toPath());
			assertSamePlanes(imp, new PRZ(copy.getPath(), false).getImp());
		}
	}

	/** Windows: a TIFF saved over a file another program holds open is kept under its hidden name; the old file stays. */
	@Test
	public void aTiffSavedOverAHeldFileIsKept() throws Exception {
		windowsOnly();
		Natives.required();
		PWT.renameRetryMillis = 1000;
		ImagePlus imp = stack(3);
		File file = new File(tmp.getRoot(), "saved.tif");
		Files.write(file.toPath(), bytes("saved before"));
		try (FileInputStream in = hold(file)) {
			PWT.write(imp, file.getPath());
			fail("replaced a file held open");
		}
		catch (RuntimeException e) {
			File part = onlyPart(tmp.getRoot());
			assertTrue(e.getMessage(), e.getMessage().contains(part.getPath()));
			File copy = new File(tmp.getRoot(), "copy.tif");
			Files.copy(part.toPath(), copy.toPath());
			assertSamePlanes(imp, new PRT(copy.getPath(), false).getImp());
		}
		assertArrayEquals(bytes("saved before"), Files.readAllBytes(file.toPath()));
	}

	/**
	 * Windows: a Zarr save whose array has a file held open (opened while the
	 * second channel is fetched, after the first one's chunks are written) is
	 * kept under its hidden name.
	 */
	@Test
	public void aZarrWithAHeldFileIsKept() throws Exception {
		windowsOnly();
		Natives.required();
		PWT.renameRetryMillis = 1000;
		ParallelWriteNative.setRunBytes((long) W * H * 2);
		final File folder = tmp.getRoot();
		final List<FileInputStream> held = new ArrayList<>();
		// 2 channels of 3 planes: a run per channel
		ImagePlus imp = virtual(6, n -> {
			if (n != 2 || !held.isEmpty()) return;
			try (Stream<Path> files = Files.walk(onlyPart(folder).toPath())) {
				Path chunk = files.filter(p -> p.toFile().isFile() && !p.getFileName().toString().startsWith(".")).findFirst().orElse(null);
				assertNotNull("no chunk written before the second channel", chunk);
				held.add(hold(chunk.toFile()));
			}
		});
		imp.setDimensions(2, 3, 1);
		File dir = new File(folder, "saved.zarr");
		try {
			PWZ.write(imp, dir);
			fail("renamed an array with a file held open");
		}
		catch (RuntimeException e) {
			assertEquals("files held", 1, held.size());
			File part = onlyPart(folder);
			assertTrue(e.getMessage(), e.getMessage().contains(part.getPath()));
			held.get(0).close();
			File copy = new File(folder, "copy.zarr");
			Files.move(part.toPath(), copy.toPath());
			ImagePlus expected = stack(6);
			expected.setDimensions(2, 3, 1);
			assertSamePlanes(expected, new PRZ(copy.getPath(), false).getImp());
		}
		finally {
			for (FileInputStream in : held) in.close();
		}
		assertFalse(dir.exists());
	}

	/** A TIFF save that fails before the rename (a plane cannot be read) removes its part, as before. */
	@Test
	public void aTiffSaveThatFailsRemovesItsPart() throws Exception {
		Natives.required();
		ParallelWriteNative.setRunBytes((long) W * H * 2);
		final File folder = tmp.getRoot();
		final boolean[] partSeen = new boolean[1];
		ImagePlus imp = virtual(4, n -> {
			if (n < 3) return;
			partSeen[0] = !parts(folder).isEmpty();
			throw new IllegalStateException("plane " + n + " cannot be read");
		});
		File file = new File(folder, "saved.tif");
		try {
			PWT.write(imp, file.getPath());
			fail("saved an image whose plane cannot be read");
		}
		catch (IllegalStateException e) {
			// (its own error)
		}
		assertTrue("the save failed before it wrote its part", partSeen[0]);
		assertEquals(new ArrayList<File>(), parts(folder));
		assertFalse(file.exists());
	}

	/** A Zarr save that fails before the rename removes its part, as before. */
	@Test
	public void aZarrSaveThatFailsRemovesItsPart() throws Exception {
		Natives.required();
		ParallelWriteNative.setRunBytes((long) W * H * 2);
		final File folder = tmp.getRoot();
		final boolean[] partSeen = new boolean[1];
		ImagePlus imp = virtual(6, n -> {
			if (n < 2) return;
			partSeen[0] = !parts(folder).isEmpty();
			throw new IllegalStateException("plane " + n + " cannot be read");
		});
		imp.setDimensions(2, 3, 1);
		File dir = new File(folder, "saved.zarr");
		try {
			PWZ.write(imp, dir);
			fail("saved an image whose plane cannot be read");
		}
		catch (IllegalStateException e) {
			// (its own error)
		}
		assertTrue("the save failed before it wrote its part", partSeen[0]);
		assertEquals(new ArrayList<File>(), parts(folder));
		assertFalse(dir.exists());
	}
}
