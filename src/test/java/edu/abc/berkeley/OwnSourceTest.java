package edu.abc.berkeley;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;

import org.junit.After;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import ij.IJ;
import ij.ImagePlus;
import ij.ImageStack;
import ij.VirtualStack;
import ij.io.FileInfo;
import ij.io.FileSaver;
import ij.plugin.ParallelFolderOpener;
import ij.process.ShortProcessor;

/**
 * A virtual stack saved over what it is read from, however that is spelled:
 * the save is refused and every byte stays, where the file or array would
 * otherwise be emptied or overwritten while planes of it are still to be read.
 */
public class OwnSourceTest {

	private static final String FORCE_VIRTUAL = "pfv.forceVirtual";

	@Rule
	public TemporaryFolder tmp = new TemporaryFolder();

	@BeforeClass
	public static void natives() {
		Natives.required();
	}

	@After
	public void asBefore() {
		System.clearProperty(FORCE_VIRTUAL);
		ImageJTiffWriter.minBytes = ImageJTiffWriter.MIN_BYTES;
	}

	private static ImagePlus image(int w, int h, int n) {
		ImageStack stack = new ImageStack(w, h);
		for (int z = 0; z < n; z++) {
			short[] p = new short[w * h];
			for (int i = 0; i < p.length; i++) p[i] = (short) (31 * i + 977 * z);
			stack.addSlice("s" + z, p);
		}
		return new ImagePlus("image", stack);
	}

	private static ImagePlus open(File f, boolean virtual) {
		if (virtual) System.setProperty(FORCE_VIRTUAL, "true");
		try {
			ImagePlus imp = f.isDirectory() ? new PRZ(f.getPath(), false).getImp() : new PRT(f.getPath(), false).getImp();
			assertEquals(virtual, imp.getStack().isVirtual());
			return imp;
		}
		finally {
			System.clearProperty(FORCE_VIRTUAL);
		}
	}

	private static List<short[]> planes(ImagePlus imp) {
		List<short[]> planes = new ArrayList<short[]>();
		for (int i = 1; i <= imp.getStackSize(); i++) planes.add(((short[]) imp.getStack().getPixels(i)).clone());
		return planes;
	}

	private static void assertSamePlanes(String what, List<short[]> expected, ImagePlus imp) {
		assertEquals(what, expected.size(), imp.getStackSize());
		for (int i = 0; i < expected.size(); i++) assertArrayEquals(what + ", plane " + i, expected.get(i), (short[]) imp.getStack().getPixels(i + 1));
	}

	/** Every file under f by its path, and its bytes. */
	private static Map<String, byte[]> bytes(File f) throws IOException {
		Map<String, byte[]> all = new TreeMap<String, byte[]>();
		try (Stream<Path> files = Files.walk(f.toPath())) {
			for (Path p : (Iterable<Path>) files::iterator) if (Files.isRegularFile(p)) all.put(p.toString(), Files.readAllBytes(p));
		}
		return all;
	}

	private static void save(ImagePlus imp, File target, boolean zarr) {
		if (zarr) PWZ.write(imp, target);
		else PWT.write(imp, target.getPath());
	}

	private static void assertRefused(String what, ImagePlus imp, File target, File source, boolean zarr) throws IOException {
		Map<String, byte[]> before = bytes(source);
		String[] beside = source.getParentFile().list();
		try {
			save(imp, target, zarr);
			fail(what + ": saved over its own source");
		}
		catch (RuntimeException e) {
			assertTrue(what + ": " + e.getMessage(), String.valueOf(e.getMessage()).startsWith("Could not save " + target.getName() + ": the image is a virtual stack"));
		}
		Map<String, byte[]> after = bytes(source);
		assertEquals(what, before.keySet(), after.keySet());
		for (String name : before.keySet()) assertArrayEquals(what + ": " + name, before.get(name), after.get(name));
		assertEquals(what + ": files beside it", beside.length, source.getParentFile().list().length);
	}

	/** Other ways to name f: through its folder's parent, with other capitals where they name the same file, through a link where one can be made. */
	private List<File> spellings(File f) throws IOException {
		List<File> all = new ArrayList<File>();
		all.add(f);
		all.add(new File(new File(new File(f.getParentFile(), ".."), f.getParentFile().getName()), f.getName()));
		File capitals = new File(f.getParentFile(), f.getName().toUpperCase(Locale.ROOT));
		if (capitals.exists()) all.add(capitals);
		Path link = new File(tmp.newFolder(), "link" + f.getName()).toPath();
		try {
			all.add(Files.createSymbolicLink(link, f.toPath()).toFile());
		}
		catch (IOException | UnsupportedOperationException e) {
			// (Windows lets few users make one)
		}
		return all;
	}

	@Test
	public void anImageJTiffIsNotEmptied() throws Exception {
		File f = new File(tmp.newFolder("tiffs"), "stack.tif");
		assertTrue(IJ.saveAsTiff(image(300, 200, 40), f.getPath()));
		// By ImageJ's writer, and by the plugin's
		for (long minBytes : new long[] { ImageJTiffWriter.MIN_BYTES, 0 }) {
			ImageJTiffWriter.minBytes = minBytes;
			for (File target : spellings(f)) assertRefused(target + ", from " + minBytes + " bytes", open(f, true), target, f, false);
			// Another file, also one that exists, is written
			File other = new File(f.getParentFile(), "other.tif");
			Files.write(other.toPath(), new byte[9]);
			save(open(f, true), other, false);
			assertSamePlanes("another file", planes(open(f, false)), open(other, false));
			assertTrue(other.delete());
			// An image in memory may replace its file
			List<short[]> planes = planes(open(f, false));
			save(open(f, false), f, false);
			assertSamePlanes("from memory", planes, open(f, false));
		}
	}

	/** A TIFF that is not ImageJ's is written beside its file, which it replaces once complete: that is no loss. */
	@Test
	public void aPlainTiffReplacesItsFile() throws Exception {
		File f = TiffFixture.write(new File(tmp.newFolder("tiffs"), "plain.tif"), 40, 30, 50, 1, false);
		List<short[]> planes = planes(open(f, false));
		ImagePlus virtual = open(f, true);
		save(virtual, f, false);
		assertSamePlanes("the file", planes, open(f, false));
		assertSamePlanes("the stack still open", planes, virtual);
	}

	/** ImageJ's own Save As refuses a virtual stack's own file by its path, which the plugin gives as ImageJ does. */
	@Test
	public void imageJRefusesAFileThePluginSaved() throws Exception {
		File f = new File(tmp.newFolder("tiffs"), "saved.tif");
		save(image(300, 200, 40), f, false);
		byte[] before = Files.readAllBytes(f.toPath());
		assertFalse("saved over its own file", new FileSaver(open(f, true)).saveAsTiff(f.getPath()));
		assertArrayEquals(before, Files.readAllBytes(f.toPath()));
	}

	@Test
	public void aZarrArrayIsNotOverwritten() throws Exception {
		File dir = tmp.newFolder("arrays");
		long[] shape = { 40, 60, 50 }, chunks = { 8, 32, 32 };
		String axes = "{\"_ARRAY_DIMENSIONS\": [\"z\", \"y\", \"x\"]}";
		File v2 = ZarrFixture.writeV2(new File(dir, "array.zarr"), shape, chunks, 'C', axes);
		for (File target : spellings(v2)) assertRefused(target.getPath(), open(v2, true), target, v2, true);
		File own = new File(dir, "own.zarr");
		save(image(50, 60, 40), own, true);
		assertRefused("saved by the plugin", open(own, true), own, own, true);
		// The folder of its group, where the new chunks would go among the level's
		File group = new File(dir, "group.zarr");
		assertTrue(group.mkdir());
		ZarrFixture.writeV2Group(group, "{\"multiscales\": [{\"version\": \"0.4\", \"axes\": [{\"name\": \"z\"}, {\"name\": \"y\"}, {\"name\": \"x\"}],"
			+ " \"datasets\": [{\"path\": \"0\"}]}]}");
		File level = ZarrFixture.writeV2(new File(group, "0"), shape, chunks, 'C', null);
		assertRefused("its group", open(group, true), group, group, true);
		assertRefused("its level", open(group, true), level, group, true);
		// Another array's folder, and one of an image in memory, are written in place as before
		List<short[]> planes = planes(open(v2, false));
		save(open(v2, true), own, true);
		assertSamePlanes("another array", planes, open(own, false));
		save(open(own, false), own, true);
		assertSamePlanes("from memory", planes, open(own, false));
		save(open(v2, true), new File(dir, "new.zarr"), true);
		assertSamePlanes("a new array", planes, open(new File(dir, "new.zarr"), false));
	}

	/** The stack of a folder's files, as ImageJ opens one: none of them is emptied. */
	@Test
	public void aFileOfAFolderIsNotEmptied() throws Exception {
		File dir = tmp.newFolder("folder");
		VirtualStack stack = new VirtualStack(30, 20, null, dir.getPath() + File.separator);
		for (int i = 0; i < 5; i++) {
			assertTrue(IJ.saveAsTiff(new ImagePlus("p", new ShortProcessor(30, 20, (short[]) image(30, 20, i + 1).getStack().getPixels(i + 1), null)), new File(dir, "f" + i + ".tif").getPath()));
			stack.addSlice("f" + i + ".tif");
		}
		ImagePlus imp = new ImagePlus("folder", stack);
		FileInfo first = IJ.openImage(new File(dir, "f0.tif").getPath()).getOriginalFileInfo();
		assertNotNull(first);
		imp.setFileInfo(first);
		for (int i = 0; i < 5; i++) assertRefused("file " + i, imp, new File(dir, "f" + i + ".tif"), dir, false);
		File other = new File(dir, "g.tif");
		save(imp, other, false);
		assertSamePlanes("another file", planes(imp), open(other, false));
	}

	/** A folder's file is the same file under another name: a hard link to it, or what its symbolic link leads to. */
	@Test
	public void aFileOfAFolderIsNotEmptiedThroughALink() throws Exception {
		File dir = tmp.newFolder("linked"), elsewhere = tmp.newFolder("elsewhere");
		for (int i = 0; i < 5; i++) assertTrue(IJ.saveAsTiff(image(30, 20, i + 1), new File(dir, "f" + i + ".tif").getPath()));
		List<File> targets = new ArrayList<File>();
		try {
			targets.add(Files.createLink(new File(elsewhere, "hard.tif").toPath(), new File(dir, "f3.tif").toPath()).toFile());
		}
		catch (IOException | UnsupportedOperationException e) {
			// (not every file system has them)
		}
		File led = new File(elsewhere, "led to.tif");
		assertTrue(IJ.saveAsTiff(image(30, 20, 2), led.getPath()));
		try {
			Files.createSymbolicLink(new File(dir, "f5.tif").toPath(), led.toPath());
			targets.add(led);
		}
		catch (IOException | UnsupportedOperationException e) {
			// (Windows lets few users make one)
		}
		ImagePlus folder = ParallelFolderOpener.open(dir.getPath(), "virtual", null);
		assertTrue(folder.getStack().isVirtual());
		VirtualStack plain = new VirtualStack(30, 20, null, dir.getPath() + File.separator);
		for (String name : new java.util.TreeSet<String>(java.util.Arrays.asList(dir.list()))) plain.addSlice(name);
		ImagePlus ofNames = new ImagePlus("folder", plain);
		ofNames.setFileInfo(folder.getOriginalFileInfo());
		for (ImagePlus imp : new ImagePlus[] { folder, ofNames }) {
			// (the plugin leaves an image of ImageJ's to ImageJ's writer, which writes in place)
			imp.getOriginalFileInfo().description = "ImageJ=1.54f\n";
			for (File target : targets) assertRefused(imp.getStack().getClass() + ", " + target.getName(), imp, target, target, false);
			File other = new File(elsewhere, "other.tif");
			Files.write(other.toPath(), new byte[9]);
			save(imp, other, false);
			assertSamePlanes("another file", planes(imp), open(other, false));
			assertTrue(other.delete());
		}
	}

	/** Stacks that name no file, or one that is gone, are saved wherever asked. */
	@Test
	public void unknownSourcesAreNoReasonToRefuse() throws Exception {
		File target = new File(tmp.newFolder("any"), "a.tif");
		ImagePlus source = image(30, 20, 4);
		for (FileInfo info : new FileInfo[] { null, new FileInfo(), new FileInfo(), new FileInfo() }) {
			ImagePlus imp = new ImagePlus("virtual", new VirtualStack(30, 20, null, null) {
				@Override
				public int getSize() {
					return 4;
				}

				@Override
				public int size() {
					return 4;
				}

				@Override
				public Object getPixels(int n) {
					return source.getStack().getPixels(n);
				}

				@Override
				public ij.process.ImageProcessor getProcessor(int n) {
					return new ShortProcessor(30, 20, (short[]) getPixels(n), null);
				}

				@Override
				public int getBitDepth() {
					return 16;
				}

				@Override
				public String getSliceLabel(int n) {
					return null;
				}
			});
			if (info != null) {
				info.description = "ImageJ=1.54f\n";
				info.fileName = "a.tif";
				if (target.exists()) info.directory = new File(tmp.getRoot(), "gone").getPath();
				imp.setFileInfo(info);
			}
			save(imp, target, false);
			assertSamePlanes("saved", planes(source), open(target, false));
			assertFalse(imp.changes);
		}
	}
}
