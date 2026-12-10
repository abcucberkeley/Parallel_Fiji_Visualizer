package edu.abc.berkeley;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.junit.Assume.assumeFalse;
import static org.junit.Assume.assumeTrue;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileSystemException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.GroupPrincipal;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.UserPrincipalLookupService;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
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
 * A save writes under a temporary name and renames it when complete. On
 * Windows another program (a virus scanner, the indexer, a sync helper) can
 * hold the file, or a file in the folder, open for a moment, and the rename
 * is refused meanwhile: it is retried. A rename that still fails keeps the
 * complete save under its temporary name and says where it is, rather than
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

	private final long retryMillis = PWT.renameRetryMillis, metadataRetryMillis = PWZ.metadataRetryMillis;

	@After
	public void restore() {
		PWT.renameRetryMillis = retryMillis;
		PWZ.metadataRetryMillis = metadataRetryMillis;
		try {
			ParallelWriteNative.setRunBytes(0);
		}
		catch (LinkageError e) {
			// natives not staged: the test was skipped by Natives.required() before it could change this
		}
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

	/**
	 * part, held for ms, renamed to target; returns what ImageJ's log printed
	 * meanwhile (to System.out, without ImageJ's window).
	 */
	private static String renamedWhileHeld(File part, File target, long ms) throws Exception {
		Thread release = closeAfter(hold(part), ms);
		PrintStream out = System.out;
		ByteArrayOutputStream logged = new ByteArrayOutputStream();
		System.setOut(new PrintStream(logged, true));
		try {
			PWT.moveIntoPlace(part, target);
		}
		finally {
			System.setOut(out);
		}
		release.join();
		assertFalse(part.exists());
		assertArrayEquals(bytes("file content"), Files.readAllBytes(target.toPath()));
		return logged.toString();
	}

	/** ... and a short wait (most are milliseconds) is not said in ImageJ's log, which Fiji would open. */
	@Test
	public void aPartFileHeldForAMomentIsWaitedFor() throws Exception {
		windowsOnly();
		File target = new File(tmp.getRoot(), "out.tif");
		String log = renamedWhileHeld(partFile(target), target, 300);
		assertFalse(log, log.contains("Waiting"));
	}

	/** A wait that lasts WAIT_LOG_MILLIS is said in ImageJ's log, once. */
	@Test
	public void aLongerWaitIsSaidOnce() throws Exception {
		windowsOnly();
		File target = new File(tmp.getRoot(), "out.tif");
		String log = renamedWhileHeld(partFile(target), target, PWT.WAIT_LOG_MILLIS + 500);
		assertTrue(log, log.contains("Waiting (up to 30 s) for another program to let go of " + target));
		assertEquals(log, log.indexOf("Waiting"), log.lastIndexOf("Waiting"));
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

	/**
	 * A kept part's message names the part and the file chosen once each, on
	 * lines of their own, with the system's reason (or for Java's
	 * AccessDeniedException, which gives none, its kind).
	 */
	@Test
	public void aKeptPartsMessage() throws Exception {
		File target = new File(tmp.getRoot(), "out.tif");
		File part = partFile(target);
		String msg = PWT.kept(part, target, new FileSystemException(part.getPath(), target.getPath(), "the reason")).getMessage();
		assertTrue(msg, msg.contains("(the reason)") && msg.contains(part.getPath()) && msg.contains("\n"));
		assertEquals(msg, msg.indexOf(part.getPath()), msg.lastIndexOf(part.getPath()));
		assertFalse(msg, msg.contains("Exception"));
		msg = PWT.kept(part, target, new AccessDeniedException(part.getPath(), target.getPath(), null)).getMessage();
		assertTrue(msg, msg.contains("(access denied)"));
		// (other errors that name the part name the file chosen instead)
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

	/** The parts (temporary files and folders of saves) in folder. */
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

	/** Makes a folder with a file in it at target, as another program might while a save runs. */
	private static void folderInTheWay(File target) throws IOException {
		if (target.exists()) return;
		assertTrue(target.mkdir());
		Files.write(new File(target, "b.txt").toPath(), bytes("in the way"));
	}

	private static void assertInTheWay(File target) throws IOException {
		assertArrayEquals(bytes("in the way"), Files.readAllBytes(new File(target, "b.txt").toPath()));
	}

	/**
	 * A folder that turns up at the TIFF's name while it is saved (as its last
	 * plane is read) stops the rename, everywhere; the TIFF is kept under its
	 * temporary name, complete.
	 */
	@Test
	public void aTiffWhoseRenameFailsIsKept() throws Exception {
		Natives.required();
		PWT.renameRetryMillis = 1000;
		final File folder = tmp.getRoot(), file = new File(folder, "saved.tif");
		ImagePlus imp = virtual(3, n -> {
			if (n == 3) folderInTheWay(file);
		});
		try {
			PWT.write(imp, file.getPath());
			fail("saved over a folder");
		}
		catch (RuntimeException e) {
			File part = onlyPart(folder);
			assertTrue(e.getMessage(), e.getMessage().contains(part.getPath()));
			File copy = new File(folder, "copy.tif");
			Files.copy(part.toPath(), copy.toPath());
			assertSamePlanes(stack(3), new PRT(copy.getPath(), false).getImp());
		}
		assertInTheWay(file);
	}

	/**
	 * A folder that turns up at the array's name while it is saved, with a
	 * file in it, does not give way to the array, everywhere; the array is
	 * kept under its temporary name, complete.
	 */
	@Test
	public void aZarrWhoseRenameFailsIsKept() throws Exception {
		Natives.required();
		PWT.renameRetryMillis = 1000;
		final File folder = tmp.getRoot(), dir = new File(folder, "saved.zarr");
		ImagePlus imp = virtual(3, n -> {
			if (n == 3) folderInTheWay(dir);
		});
		try {
			PWZ.write(imp, dir);
			fail("saved over a folder with a file in it");
		}
		catch (RuntimeException e) {
			File part = onlyPart(folder);
			assertTrue(e.getMessage(), e.getMessage().contains(part.getPath()));
			File copy = new File(folder, "copy.zarr");
			Files.move(part.toPath(), copy.toPath());
			assertSamePlanes(stack(3), new PRZ(copy.getPath(), false).getImp());
		}
		assertInTheWay(dir);
	}

	/** A TIFF to be saved where a folder is: refused before anything is written, the folder untouched. */
	@Test
	public void aTiffOverAFolderIsRefused() throws Exception {
		Natives.required();
		File file = new File(tmp.getRoot(), "saved.tif");
		folderInTheWay(file);
		try {
			PWT.write(stack(3), file.getPath());
			fail("saved over a folder");
		}
		catch (RuntimeException e) {
			assertTrue(e.getMessage(), e.getMessage().contains("in the way"));
		}
		assertInTheWay(file);
		assertEquals(1, file.list().length);
		assertEquals(new ArrayList<File>(), parts(tmp.getRoot()));
	}

	/** A Zarr array to be saved where a file is: refused before anything is written, the file untouched. */
	@Test
	public void aZarrOverAFileIsRefused() throws Exception {
		Natives.required();
		File dir = new File(tmp.getRoot(), "saved.zarr");
		Files.write(dir.toPath(), bytes("in the way"));
		try {
			PWZ.write(stack(3), dir);
			fail("saved over a file");
		}
		catch (RuntimeException e) {
			assertTrue(e.getMessage(), e.getMessage().contains("in the way"));
		}
		assertArrayEquals(bytes("in the way"), Files.readAllBytes(dir.toPath()));
		assertEquals(new ArrayList<File>(), parts(tmp.getRoot()));
	}

	/**
	 * Windows: a read-only file is never let go of, so its rename is not
	 * retried; the part is kept. (A TIFF save refuses a read-only file before
	 * it writes anything, see aReadOnlyTiffIsRefused; this is one made
	 * read-only while the save ran.)
	 */
	@Test
	public void aReadOnlyTargetIsNotWaitedFor() throws Exception {
		windowsOnly();
		File target = new File(tmp.getRoot(), "out.tif");
		Files.write(target.toPath(), bytes("saved before"));
		File part = partFile(target);
		assertTrue(target.setWritable(false));
		long start = System.nanoTime();
		try {
			PWT.moveIntoPlace(part, target);
			fail("replaced a read-only file");
		}
		catch (PWT.PartKept e) {
			assertTrue(e.getMessage(), e.getMessage().contains(part.getPath()));
		}
		finally {
			target.setWritable(true);
		}
		long ms = (System.nanoTime() - start) / 1000000;
		assertTrue("waited " + ms + " ms", ms < 5000);
		assertArrayEquals(bytes("file content"), Files.readAllBytes(part.toPath()));
		assertArrayEquals(bytes("saved before"), Files.readAllBytes(target.toPath()));
	}

	/**
	 * A TIFF to be saved over a file the user may not write (read-only, or
	 * another user's): refused before anything is written, everywhere (on
	 * Linux and macOS the rename would replace it), the file untouched. Not
	 * as the superuser, who may write it.
	 */
	@Test
	public void aReadOnlyTiffIsRefused() throws Exception {
		File file = new File(tmp.getRoot(), "saved.tif");
		Files.write(file.toPath(), bytes("saved before"));
		assertTrue(file.setWritable(false));
		try {
			// (outside the catch below: JUnit's assumption failure is a RuntimeException)
			assumeFalse("the superuser may write a read-only file", file.canWrite());
			try {
				PWT.write(stack(3), file.getPath());
				fail("saved over a read-only file");
			}
			catch (RuntimeException e) {
				assertTrue(e.getMessage(), e.getMessage().startsWith("Could not save saved.tif: the file there cannot be written"));
			}
		}
		finally {
			file.setWritable(true);
		}
		assertArrayEquals(bytes("saved before"), Files.readAllBytes(file.toPath()));
		assertEquals(new ArrayList<File>(), parts(tmp.getRoot()));
	}

	private static void posixOnly() {
		assumeFalse("POSIX permissions and symbolic links (Windows makes links for administrators only)", WINDOWS);
	}

	/** Linux and macOS: a TIFF saved over a file keeps that file's permissions. */
	@Test
	public void aReplacedTiffKeepsItsPermissions() throws Exception {
		posixOnly();
		Natives.required();
		File file = new File(tmp.getRoot(), "saved.tif");
		for (String perms : new String[] { "rw-r-----", "rw-rw----", "rwxrw-r--" }) {
			Files.write(file.toPath(), bytes("saved before"));
			Set<PosixFilePermission> set = PosixFilePermissions.fromString(perms);
			Files.setPosixFilePermissions(file.toPath(), set);
			ImagePlus imp = stack(3);
			PWT.write(imp, file.getPath());
			assertEquals(perms, PosixFilePermissions.toString(Files.getPosixFilePermissions(file.toPath())));
			assertSamePlanes(imp, new PRT(file.getPath(), false).getImp());
		}
		assertEquals(new ArrayList<File>(), parts(tmp.getRoot()));
	}

	/**
	 * Linux and macOS: a TIFF saved over a file keeps its group, where the
	 * user is in it: one of their groups other than the one new files get.
	 * Skipped for a user in no other group.
	 */
	@Test
	public void aReplacedTiffKeepsItsGroup() throws Exception {
		posixOnly();
		Natives.required();
		File file = new File(tmp.getRoot(), "saved.tif");
		Files.write(file.toPath(), bytes("saved before"));
		PosixFileAttributeView view = Files.getFileAttributeView(file.toPath(), PosixFileAttributeView.class);
		GroupPrincipal own = view.readAttributes().group(), other = otherGroup(view, own);
		assumeTrue("the user is in no group but " + own, other != null);
		Files.setPosixFilePermissions(file.toPath(), PosixFilePermissions.fromString("rw-rw----"));
		ImagePlus imp = stack(3);
		PWT.write(imp, file.getPath());
		PosixFileAttributes saved = Files.readAttributes(file.toPath(), PosixFileAttributes.class);
		assertEquals(other, saved.group());
		assertEquals("rw-rw----", PosixFilePermissions.toString(saved.permissions()));
		assertSamePlanes(imp, new PRT(file.getPath(), false).getImp());
	}

	/** One of the user's groups (those `id -Gn` names) but own, set as view's group; null if there is none. */
	private static GroupPrincipal otherGroup(PosixFileAttributeView view, GroupPrincipal own) throws Exception {
		Process id = new ProcessBuilder("id", "-Gn").redirectErrorStream(true).start();
		String names;
		try (java.io.InputStream in = id.getInputStream()) {
			ByteArrayOutputStream b = new ByteArrayOutputStream();
			byte[] buf = new byte[4096];
			for (int n; (n = in.read(buf)) > 0;) b.write(buf, 0, n);
			names = b.toString("UTF-8").trim();
		}
		if (id.waitFor() != 0 || names.isEmpty()) return null;
		UserPrincipalLookupService lookup = FileSystems.getDefault().getUserPrincipalLookupService();
		for (String name : names.split("\\s+")) {
			try {
				GroupPrincipal g = lookup.lookupPrincipalByGroupName(name);
				if (g.equals(own)) continue;
				view.setGroup(g);
				return g;
			}
			catch (IOException e) {
				// (not found, or not settable: the next)
			}
		}
		return null;
	}

	/** Linux and macOS: a TIFF saved to a symbolic link is written to the file it leads to; the link stays. */
	@Test
	public void aTiffIsSavedThroughALink() throws Exception {
		posixOnly();
		Natives.required();
		File data = tmp.newFolder("data"), real = new File(data, "real.tif");
		Files.write(real.toPath(), bytes("saved before"));
		File link = new File(tmp.getRoot(), "link.tif");
		Files.createSymbolicLink(link.toPath(), real.toPath());
		ImagePlus imp = stack(3);
		PWT.write(imp, link.getPath());
		assertTrue(Files.isSymbolicLink(link.toPath()));
		assertEquals(real.toPath(), Files.readSymbolicLink(link.toPath()));
		assertSamePlanes(imp, new PRT(real.getPath(), false).getImp());
		assertEquals(new ArrayList<File>(), parts(tmp.getRoot()));
		assertEquals(new ArrayList<File>(), parts(data));
	}

	/** Linux and macOS: a TIFF to be saved to a link that leads nowhere is refused; nothing is written. */
	@Test
	public void aTiffToADanglingLinkIsRefused() throws Exception {
		posixOnly();
		File data = tmp.newFolder("data"), missing = new File(data, "missing.tif");
		File link = new File(tmp.getRoot(), "link.tif");
		Files.createSymbolicLink(link.toPath(), missing.toPath());
		try {
			PWT.write(stack(3), link.getPath());
			fail("saved through a dangling link");
		}
		catch (RuntimeException e) {
			assertTrue(e.getMessage(), e.getMessage().startsWith("Could not save link.tif: it is a link that leads to no file"));
		}
		assertTrue(Files.isSymbolicLink(link.toPath()));
		assertFalse(missing.exists());
		assertEquals(new ArrayList<File>(), parts(tmp.getRoot()));
		assertEquals(new ArrayList<File>(), parts(data));
	}

	/** Windows: a TIFF saved over a file another program holds open is kept under its temporary name; the old file stays. */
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
	 * kept under its temporary name.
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

	// ---- A Zarr's metadata ------------------------------------------------

	/** A Zarr's metadata (.zarray) held for a moment is written once let go, leaving no temporary file. */
	@Test
	public void zarrMetadataHeldForAMomentIsWaitedFor() throws Exception {
		windowsOnly();
		Natives.required();
		File part = PWT.partOf(new File(tmp.getRoot(), "out.zarr"));
		ParallelWriteNative n = new ParallelWriteNative();
		long[] shape = { 4, 5, 6 }, chunks = { 4, 5, 6 };
		n.writeZarrMetadata(part.getPath(), shape, chunks, "zstd", 16);
		File zarray = new File(part, ".zarray");
		// (cpp-zarr writes it anew under a temporary name and renames that over it:
		// refused while it is open)
		long start = System.nanoTime();
		Thread release = closeAfter(hold(zarray), 300);
		PWZ.writeMetadata(n, part, new long[] { 8, 5, 6 }, chunks, 16);
		long ms = (System.nanoTime() - start) / 1000000;
		release.join();
		assertTrue("written after " + ms + " ms, while it was held", ms >= 250);
		PWZ.removeStrayMetadataTemps(part, new java.util.HashSet<String>(), true);
		assertEquals(java.util.Arrays.asList(".zarray"), java.util.Arrays.asList(part.list()));
		assertTrue(new String(Files.readAllBytes(zarray.toPath()), StandardCharsets.UTF_8).replaceAll("\\s", "").contains("\"shape\":[8,5,6]"));
	}

	/**
	 * An array saved again in place while another program holds its .zarray
	 * open for 3 s is saved once the file is let go, leaving no temporary
	 * file. cpp-zarr (from 1.8.2) waits up to 2 s for such a rename itself;
	 * what holds the file longer is waited for by writeMetadata.
	 */
	@Test
	public void zarrMetadataHeldLongerThanCppZarrWaitsIsWaitedFor() throws Exception {
		windowsOnly();
		Natives.required();
		File dir = new File(tmp.getRoot(), "saved.zarr");
		PWZ.write(stack(3), dir);
		// The same shape, other pixel values
		ImagePlus again = stack(3);
		for (int n = 1; n <= 3; n++) {
			short[] p = (short[]) again.getStack().getPixels(n);
			for (int i = 0; i < p.length; i++) p[i] += 7;
		}
		File zarray = new File(dir, ".zarray");
		FileInputStream held = hold(zarray);
		Thread release;
		long start;
		try {
			// (the hold refuses a rename over the file, as cpp-zarr makes it)
			File probe = tmp.newFile("probe");
			try {
				Files.move(probe.toPath(), zarray.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
				fail("renamed a file over the held .zarray");
			}
			catch (FileSystemException e) {
				// (refused)
			}
			Files.delete(probe.toPath());
			start = System.nanoTime();
			release = closeAfter(held, 3000);
		}
		catch (Exception | AssertionError e) {
			held.close();
			throw e;
		}
		PWZ.write(again, dir);
		long ms = (System.nanoTime() - start) / 1000000;
		release.join();
		System.out.println("RenameRetryTest: saved in place in " + ms + " ms while its .zarray was held for 3000 ms");
		assertTrue("saved after " + ms + " ms, while its .zarray was held", ms >= 2500);
		List<String> left = new ArrayList<>();
		Path root = dir.toPath();
		try (Stream<Path> all = Files.walk(root)) {
			for (Path p : (Iterable<Path>) all::iterator)
				if (Files.isRegularFile(p)) left.add(root.relativize(p).toString().replace(File.separatorChar, '/'));
		}
		java.util.Collections.sort(left);
		assertEquals("no temporary file is left", java.util.Arrays.asList(".zarray", ".zattrs", "0/0/0"), left);
		ImagePlus read = new PRZ(dir.getPath(), false).getImp();
		assertEquals(3, read.getStackSize());
		for (int n = 1; n <= 3; n++)
			assertArrayEquals("plane " + n, (short[]) again.getStack().getPixels(n), (short[]) read.getStack().getPixels(n));
		assertEquals("nothing is left beside the array", java.util.Arrays.asList("saved.zarr"), java.util.Arrays.asList(tmp.getRoot().list()));
	}

	/**
	 * Metadata that cannot be written says so, not that it is missing (as a
	 * read would); a temporary file that cannot be made is not retried, on
	 * Windows either.
	 */
	@Test
	public void zarrMetadataThatCannotBeWrittenSaysSo() throws Exception {
		Natives.required();
		File file = tmp.newFile("not-a-folder");
		long start = System.nanoTime();
		try {
			PWZ.writeMetadata(new ParallelWriteNative(), new File(file, "out.zarr"), new long[] { 4, 5, 6 }, new long[] { 4, 5, 6 }, 16);
			fail("wrote metadata under a file");
		}
		catch (RuntimeException e) {
			assertTrue(e.getMessage(), e.getMessage().startsWith("Could not write the Zarr metadata ("));
			assertFalse(e.getMessage(), e.getMessage().contains("is this a Zarr array"));
			assertFalse("the temporary file is named: " + e.getMessage(), PWZ.metadataRenameFailed(e, new File(file, "out.zarr")));
		}
		long ms = (System.nanoTime() - start) / 1000000;
		assertTrue("failed after " + ms + " ms", ms < 2000);
	}

	/** Only a failed rename onto a .zarray that is not read-only is retried. */
	@Test
	public void onlyAFailedRenameOfTheMetadataIsRetried() throws Exception {
		File out = tmp.newFolder("out.zarr");
		String path = out.getPath();
		assertTrue(PWZ.metadataRenameFailed(new RuntimeException("Could not write the Zarr metadata (" + path + "/.zarray)"), out));
		assertFalse("the temporary file could not be made",
			PWZ.metadataRenameFailed(new RuntimeException("Could not write the Zarr metadata (" + path + "/.zarray01234)"), out));
		assertFalse(PWZ.metadataRenameFailed(new RuntimeException("Zarr error: zarrV3NotWritable:" + path), out));
		assertFalse(PWZ.metadataRenameFailed(new RuntimeException("The path cannot be named on this system"), out));
		assertFalse(PWZ.metadataRenameFailed(new RuntimeException((String) null), out));
		File zarray = new File(out, ".zarray");
		Files.write(zarray.toPath(), bytes("{}"));
		assertTrue("a .zarray that can be replaced", PWZ.metadataRenameFailed(new RuntimeException("Could not write the Zarr metadata (" + path + "/.zarray)"), out));
		assertTrue(zarray.setWritable(false));
		try {
			assumeFalse("the superuser may write a read-only file", zarray.canWrite());
			assertFalse("a read-only .zarray", PWZ.metadataRenameFailed(new RuntimeException("Could not write the Zarr metadata (" + path + "/.zarray)"), out));
		}
		finally {
			zarray.setWritable(true);
		}
	}

	/**
	 * cpp-zarr's temporary metadata files are found by name, and on Windows
	 * removed, but for those there before; elsewhere none is removed (a write
	 * that succeeds leaves none there, and one may be another writer's).
	 */
	@Test
	public void strayMetadataTempsAreRemovedOnWindows() throws Exception {
		File folder = tmp.newFolder("strays.zarr");
		String[] names = { ".zarray", ".zarray12345", ".zarray0123", ".zarray123456", ".zarray54321",
			".zarray0f8e4c2a-1b3d-4e5f-9a7b-6c5d4e3f2a1b", ".zattrs", "0", ".zarray12345.txt",
			// (cpp-zarr 1.8.2's names on Windows: a letter a-z, then 4 of 0-9 and
			// a-z; the upper-case one differs from those in more than case, for
			// file systems that ignore it)
			".zarraya1b2c", ".zarrayz0000", ".zarrayq9r8s", ".zarrayA9Z8Y", ".zarray1abcd", ".zarraya1b2", ".zarraya1b2c3" };
		for (String name : names) Files.write(new File(folder, name).toPath(), bytes(name));
		assertEquals(new java.util.TreeSet<String>(java.util.Arrays.asList(".zarray12345", ".zarray54321", ".zarray0f8e4c2a-1b3d-4e5f-9a7b-6c5d4e3f2a1b",
			".zarraya1b2c", ".zarrayz0000", ".zarrayq9r8s")),
			new java.util.TreeSet<String>(PWZ.strayMetadataTemps(folder)));
		PWZ.removeStrayMetadataTemps(folder, new java.util.HashSet<String>(java.util.Arrays.asList(".zarray54321", ".zarrayq9r8s")), true);
		List<String> left = new ArrayList<>(java.util.Arrays.asList(folder.list()));
		java.util.Collections.sort(left);
		List<String> expected = new ArrayList<>(java.util.Arrays.asList(names));
		if (WINDOWS) expected.removeAll(java.util.Arrays.asList(".zarray12345", ".zarray0f8e4c2a-1b3d-4e5f-9a7b-6c5d4e3f2a1b", ".zarraya1b2c", ".zarrayz0000"));
		java.util.Collections.sort(expected);
		assertEquals(expected, left);
	}

	/** Makes chunk 0/0/0 of the Zarr folder a non-empty folder, where cpp-zarr can write no file. */
	private static void blockFirstChunk(File zarr) throws IOException {
		File chunk = new File(zarr, "0" + File.separator + "0" + File.separator + "0");
		if (chunk.isFile()) Files.delete(chunk.toPath());
		assertTrue(chunk.mkdirs());
		Files.write(new File(chunk, "x").toPath(), bytes("in the way"));
	}

	/**
	 * A chunk a new Zarr save cannot write fails the save with cpp-zarr's
	 * reason, naming the folder chosen (not its part), and leaves no part.
	 * (Its chunks are written under their own names: the open fails.)
	 */
	@Test
	public void aChunkANewZarrSaveCannotWriteSaysWhy() throws Exception {
		Natives.required();
		final File folder = tmp.getRoot();
		// (its part is made, with its metadata, before its planes are read; the
		// image reads one as it is made)
		final boolean[] blocked = new boolean[1];
		ImagePlus imp = virtual(3, n -> {
			List<File> parts = parts(folder);
			if (blocked[0] || parts.isEmpty()) return;
			blockFirstChunk(parts.get(0));
			blocked[0] = true;
		});
		File dir = new File(folder, "saved.zarr");
		try {
			PWZ.write(imp, dir);
			fail("saved over a folder in a chunk's place");
		}
		catch (RuntimeException e) {
			String msg = e.getMessage();
			assertTrue(msg, msg.startsWith("Writing the Zarr failed: "));
			assertTrue(msg, msg.contains("Cannot write to path"));
			assertTrue(msg, msg.contains(dir.getPath()));
			assertFalse(msg, msg.contains(".part"));
		}
		assertTrue("the chunk was blocked", blocked[0]);
		assertEquals(new ArrayList<File>(), parts(folder));
		assertFalse(dir.exists());
	}

	/**
	 * An array saved again in place still writes each chunk under a
	 * temporary name and renames it into place: a chunk in whose place is a
	 * folder fails at the rename.
	 */
	@Test
	public void aZarrSavedInPlaceStillRenamesItsChunks() throws Exception {
		Natives.required();
		File dir = new File(tmp.getRoot(), "saved.zarr");
		PWZ.write(stack(3), dir);
		blockFirstChunk(dir);
		try {
			PWZ.write(stack(3), dir);
			fail("saved over a folder in a chunk's place");
		}
		catch (RuntimeException e) {
			assertTrue(e.getMessage(), e.getMessage().startsWith("Writing the Zarr failed: Cannot move the temporary file into place: "));
			assertTrue(e.getMessage(), e.getMessage().contains(dir.getPath()));
		}
		// (no temporary chunk is left beside it)
		List<String> left = new ArrayList<>(java.util.Arrays.asList(new File(dir, "0" + File.separator + "0").list()));
		java.util.Collections.sort(left);
		assertEquals(java.util.Arrays.asList("0"), left);
	}

	// ---- A chunk that is all zeros now ------------------------------------

	/** An image of stack(planes)'s size whose pixels are all zero. */
	private static ImagePlus zeros(int planes) {
		ImageStack stack = new ImageStack(W, H);
		for (int n = 0; n < planes; n++) stack.addSlice(new ShortProcessor(W, H));
		return new ImagePlus("zeros", stack);
	}

	/** The array's one chunk file (stack(3) is one chunk). */
	private static File onlyChunk(File dir) {
		return new File(dir, "0" + File.separator + "0" + File.separator + "0");
	}

	/**
	 * Saves zeros(3) in place over dir, saved before as stack(3), while its
	 * chunk file cannot be removed (an all-zero chunk is stored as no file):
	 * the save fails, saying which chunk and why, and the chunk file is still
	 * there. Up to cpp-zarr 1.8.2 the save succeeded and left the old chunk
	 * file, so the array went on reading as the image saved before.
	 */
	private static void assertZeroChunkNotRemovedFails(File dir, String why) {
		try {
			PWZ.write(zeros(3), dir);
			fail("saved an all-zero chunk whose old file is still there");
		}
		catch (RuntimeException e) {
			String msg = e.getMessage();
			assertTrue(msg, msg.startsWith("Writing the Zarr failed: Cannot remove the chunk file "));
			// (cpp-zarr names it <array>//0/0/0: the chunk's folders are
			// joined to the array's path through an empty part)
			assertTrue(msg, msg.contains(dir.getPath()));
			assertTrue(msg, msg.contains("/0/0/0 (" + why + "): "));
		}
		assertTrue("the chunk file is still there", onlyChunk(dir).isFile());
	}

	/** Saves zeros(3) in place over dir: it reads as zeros, with no chunk file. */
	private static void assertSavedAsZeros(File dir) {
		ImagePlus zeros = zeros(3);
		PWZ.write(zeros, dir);
		assertFalse("an all-zero chunk is stored as no file", onlyChunk(dir).exists());
		assertSamePlanes(zeros, new PRZ(dir.getPath(), false).getImp());
	}

	/**
	 * Linux and macOS: an array saved in place whose chunk is all zeros now,
	 * where the chunk's old file cannot be removed (its folder is read-only,
	 * so "Permission denied"), fails the save (from cpp-zarr 1.8.3); it is
	 * saved once the folder may be written again. Not as the superuser, who
	 * may write the folder.
	 */
	@Test
	public void aZeroChunkWhoseFileCannotBeRemovedFailsTheSave() throws Exception {
		posixOnly();
		Natives.required();
		File dir = new File(tmp.getRoot(), "saved.zarr");
		ImagePlus before = stack(3);
		PWZ.write(before, dir);
		File folder = onlyChunk(dir).getParentFile();
		assertTrue(folder.setWritable(false));
		try {
			// (outside the catch in assertZeroChunkNotRemovedFails: JUnit's
			// assumption failure is a RuntimeException)
			assumeFalse("the superuser may write a read-only folder", folder.canWrite());
			assertZeroChunkNotRemovedFails(dir, "Permission denied");
		}
		finally {
			folder.setWritable(true);
		}
		assertSamePlanes(before, new PRZ(dir.getPath(), false).getImp());
		assertSavedAsZeros(dir);
	}

	/**
	 * Windows: the same, where the chunk file is read-only. cpp-zarr does not
	 * wait for a read-only file, so the save fails at once, and the reason is
	 * that it may not be removed, not that it is in use (as for a held file
	 * from cpp-zarr 1.8.4, below).
	 */
	@Test
	public void aReadOnlyZeroChunkFailsTheSave() throws Exception {
		windowsOnly();
		Natives.required();
		File dir = new File(tmp.getRoot(), "saved.zarr");
		ImagePlus before = stack(3);
		PWZ.write(before, dir);
		File chunk = onlyChunk(dir);
		assertTrue(chunk.setWritable(false));
		long start = System.nanoTime();
		try {
			assertZeroChunkNotRemovedFails(dir, "Permission denied");
		}
		finally {
			chunk.setWritable(true);
		}
		long ms = (System.nanoTime() - start) / 1000000;
		assertTrue("failed after " + ms + " ms", ms < 2000);
		assertSamePlanes(before, new PRZ(dir.getPath(), false).getImp());
		assertSavedAsZeros(dir);
	}

	/**
	 * Windows: the same, where another program holds the chunk file open
	 * (sharing no deletion) for longer than cpp-zarr waits for it to be let
	 * go (2 s). The file is held until the save has returned, not for a fixed
	 * time, so that the save fails however long it took to reach the
	 * removal (held for a fixed 3 s, a removal begun more than 1 s after the
	 * hold would outlast it, and succeed). The reason says that the file is
	 * in use (from cpp-zarr 1.8.4; up to 1.8.3 it read "Permission denied",
	 * as for a read-only file).
	 */
	@Test
	public void aZeroChunkHeldLongerThanCppZarrWaitsFailsTheSave() throws Exception {
		windowsOnly();
		Natives.required();
		File dir = new File(tmp.getRoot(), "saved.zarr");
		ImagePlus before = stack(3);
		PWZ.write(before, dir);
		long start = System.nanoTime();
		try (FileInputStream held = hold(onlyChunk(dir))) {
			assertZeroChunkNotRemovedFails(dir, "in use: the file is open in another program, or elsewhere in this one");
		}
		long ms = (System.nanoTime() - start) / 1000000;
		System.out.println("RenameRetryTest: a held all-zero chunk failed the save after " + ms + " ms");
		assertTrue("failed after " + ms + " ms, before cpp-zarr's wait was over", ms >= 1900);
		assertSamePlanes(before, new PRZ(dir.getPath(), false).getImp());
		assertSavedAsZeros(dir);
	}

	/**
	 * Windows: a chunk file held open for less than cpp-zarr waits (1 s from
	 * before the save starts, so let go inside the 2 s wait whenever the
	 * removal begins) is removed, and the save succeeds. An unheld save took
	 * about 150 ms, so the hold nearly always overlaps the removal, and the
	 * removal waits for it.
	 */
	@Test
	public void aZeroChunkHeldForAMomentIsRemoved() throws Exception {
		windowsOnly();
		Natives.required();
		File dir = new File(tmp.getRoot(), "saved.zarr");
		PWZ.write(stack(3), dir);
		Thread release = closeAfter(hold(onlyChunk(dir)), 1000);
		try {
			assertSavedAsZeros(dir);
		}
		finally {
			release.join();
		}
	}
}
