package edu.abc.berkeley;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.UnaryOperator;

import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import edu.abc.berkeley.TiffFixture.Layout;
import ij.ParallelVirtualStack;

/**
 * The directories of a TIFF open as a virtual stack are walked once, and never
 * read from where they were in another file: one that was saved over,
 * replaced, cut short or is still growing. That no walk is made shows by
 * links cut after the opening, which stop any walk, while the test hides the
 * change ({@link TiffImage#looked}); that old places are not used, by a file of
 * the same size with its slices in another order, whose directories at the old
 * places are sound ones of other slices.
 */
public class DirectoryPlacesTest {

	private static final int SLICES = 40;
	private static final long SEEN = TiffImage.seenMillis, PAST = TiffImage.pastMillis;

	@Rule
	public TemporaryFolder tmp = new TemporaryFolder();

	@BeforeClass
	public static void natives() {
		Natives.required();
	}

	/** The files here are seconds old: their states are relied on at once unless a test says otherwise. */
	@Before
	public void relyAtOnce() {
		TiffImage.seenMillis = 0;
	}

	@After
	public void asBefore() {
		TiffImage.seenMillis = SEEN;
		TiffImage.pastMillis = PAST;
		TiffImage.looked = null;
	}

	// --- Files ---

	private int files;

	private File file() {
		return new File(tmp.getRoot(), "places" + files++ + ".tif");
	}

	private static Layout gray() {
		return new Layout(16, 1, 1).size(13, 7, SLICES).oneBlock(false);
	}

	/** Every kind of file cpp-tiff reads by its directories: name, file, layout. */
	private List<Object[]> kinds() throws IOException {
		List<Object[]> all = new ArrayList<Object[]>();
		for (ByteOrder order : new ByteOrder[] { ByteOrder.LITTLE_ENDIAN, ByteOrder.BIG_ENDIAN })
			for (boolean big : new boolean[] { false, true })
				for (int[] type : new int[][] { { 16, 1, 1 }, { 16, 2, 1 }, { 8, 1, 3 }, { 16, 1, 3 }, { 32, 3, 1 } }) {
					Layout l = new Layout(type[0], type[1], type[2]).size(13, 7, SLICES).oneBlock(false).order(order).bigTiff(big, big ? 16 : 4);
					l.rowsPerStrip = 3;
					all.add(new Object[] { l.toString(), TiffFixture.write(file(), l), l });
				}
		Layout planar = new Layout(16, 1, 3).size(21, 9, SLICES), tiled = new Layout(16, 1, 1).size(37, 20, SLICES);
		all.add(new Object[] { "planar", TiffSlabTest.writeSeparate(file(), planar, true, 0), planar });
		all.add(new Object[] { "tiled", TiffSlabTest.writeSeparate(file(), tiled, false, 16), tiled });
		Layout lzw = new Layout(16, 1, 1).size(301, 203, SLICES);
		File f = file();
		new ParallelWriteNative().parallelWriteTiff(f.getPath(), expected(lzw), lzw.width, lzw.height, lzw.slices, lzw.bits);
		all.add(new Object[] { "the plugin's own, LZW", f, lzw });
		return all;
	}

	private static Object[] expected(Layout l) {
		Object[] planes = new Object[l.planes()];
		for (int n = 0; n < planes.length; n++) planes[n] = TiffFixture.plane(l, n);
		return planes;
	}

	/** The bytes of a TIFF, and where its links are: links[d] leads to directory d (links[0] is the header's), the last to none. */
	private static final class Chain {
		final ByteBuffer b;
		final boolean big;
		final List<Integer> links = new ArrayList<Integer>();
		final List<Long> places = new ArrayList<Long>();

		Chain(File f) throws IOException {
			byte[] all = Files.readAllBytes(f.toPath());
			b = ByteBuffer.wrap(all).order(all[0] == 'I' ? ByteOrder.LITTLE_ENDIAN : ByteOrder.BIG_ENDIAN);
			big = b.getShort(2) == 43;
			int link = big ? 8 : 4;
			links.add(link);
			for (long at; (at = get(link)) != 0;) {
				places.add(at);
				link = (int) at + (big ? 8 + 20 * (int) b.getLong((int) at) : 2 + 12 * b.getShort((int) at));
				links.add(link);
			}
		}

		long get(int link) {
			return big ? b.getLong(link) : b.getInt(link) & 0xFFFFFFFFL;
		}

		void set(int link, long to) {
			if (big) b.putLong(link, to);
			else b.putInt(link, (int) to);
		}

		/** Makes the directories follow one another in this order. */
		Chain order(int[] order) {
			set(links.get(0), places.get(order[0]));
			for (int i = 0; i < order.length; i++) set(links.get(order[i] + 1), i + 1 < order.length ? places.get(order[i + 1]) : 0);
			return this;
		}

		/** The value field of directory d's entry e (classic, 4 bytes a value). */
		int entry(int d, int tag) {
			int at = (int) (long) places.get(d);
			for (int e = 0; e < b.getShort(at); e++) if (b.getShort(at + 2 + 12 * e) == tag) return at + 2 + 12 * e;
			throw new IllegalArgumentException("no tag " + tag);
		}

		byte[] bytes() {
			return b.array();
		}
	}

	/** The first slice (whose size the file goes by), then the others, last to first. */
	private static int[] backwards(int n) {
		int[] order = new int[n];
		for (int i = 1; i < n; i++) order[i] = n - i;
		return order;
	}

	/** Overwrites f in place with a walk to its third directory and beyond cut off. */
	private static void cutLinks(File f) throws IOException {
		Chain c = new Chain(f);
		c.set(c.links.get(2), 0);
		Files.write(f.toPath(), c.bytes());
	}

	/** Puts bytes in f's place, as a save does: a new file, renamed. */
	private void replace(File f, byte[] bytes) throws IOException {
		File beside = file();
		Files.write(beside.toPath(), bytes);
		Files.move(beside.toPath(), f.toPath(), StandardCopyOption.REPLACE_EXISTING);
	}

	// --- Stacks ---

	/** f as a virtual stack that reads a slice at a time, when it is asked for. */
	private static ParallelVirtualStack open(File f) {
		ParallelVirtualStack s = new ParallelVirtualStack(TiffImage.open(f.getPath()));
		s.setReadAhead(false);
		s.setMaxBlockPlanes(1);
		return s;
	}

	/** Every plane, back and forth, so that none comes from a block kept. */
	private static void assertPlanes(String what, Object[] expected, ParallelVirtualStack s, int[] order) {
		assertEquals(what, expected.length, s.getSize());
		int per = expected.length / order.length;
		for (int k = 0; k < order.length; k++) {
			int i = k % 2 == 0 ? k / 2 : order.length - 1 - k / 2;
			for (int c = 0; c < per; c++) assertPlane(what + ", slice " + i + ", sample " + c, expected[order[i] * per + c], s.getPixels(i * per + c + 1));
		}
	}

	private static void assertPlane(String what, Object expected, Object actual) {
		assertTrue(what, Arrays.deepEquals(new Object[] { expected }, new Object[] { actual }));
	}

	private static int[] forwards(int n) {
		int[] order = new int[n];
		for (int i = 0; i < n; i++) order[i] = i;
		return order;
	}

	/** The file looks as it did at the first look, whatever happens to it: a clock too coarse to tell. */
	private static void freeze() {
		TiffImage.looked = new UnaryOperator<List<Object>>() {
			private List<Object> first;

			@Override
			public List<Object> apply(List<Object> state) {
				return first != null ? first : (first = state);
			}
		};
	}

	/** Only size and time of change can be told, as on Windows. */
	private static List<Object> noKey(List<Object> state) {
		return state == null ? null : Arrays.asList(state.get(0), state.get(1));
	}

	// --- No walk ---

	@Test
	public void blocksAreReadWithoutAWalk() throws Exception {
		for (Object[] kind : kinds()) {
			File f = (File) kind[1];
			freeze();
			ParallelVirtualStack s = open(f);
			cutLinks(f);
			assertPlanes((String) kind[0], expected((Layout) kind[2]), s, forwards(SLICES));
		}
	}

	/** Blocks of several slices, read by every core. */
	@Test
	public void wholeBlocksAreReadWithoutAWalk() throws Exception {
		for (Object[] kind : kinds()) {
			File f = (File) kind[1];
			freeze();
			ParallelVirtualStack s = new ParallelVirtualStack(TiffImage.open(f.getPath()));
			s.setReadAhead(false);
			cutLinks(f);
			assertPlanes((String) kind[0], expected((Layout) kind[2]), s, forwards(SLICES));
		}
	}

	@Test(timeout = 120000)
	public void moreThan65536Directories() throws Exception {
		Layout l = new Layout(16, 1, 1).size(3, 2, 70000).oneBlock(false);
		File f = TiffFixture.write(file(), l);
		freeze();
		ParallelVirtualStack s = open(f);
		assertEquals(70000, s.getSize());
		byte[] whole = Files.readAllBytes(f.toPath());
		cutLinks(f);
		int[] some = { 69999, 0, 65535, 2, 65536, 40000, 65537, 1 };
		for (int z : some) assertPlane("slice " + z, TiffFixture.plane(l, z), s.getPixels(z + 1));
		// and after a change, walked again
		TiffImage.looked = null;
		Files.write(f.toPath(), whole);
		replace(f, new Chain(f).order(backwards(70000)).bytes());
		for (int z : some) assertPlane("slice " + z + ", replaced", TiffFixture.plane(l, z == 0 ? 0 : 70000 - z), s.getPixels(z + 1));
	}

	/** Links that lead back end the stack, at once, where they did before; the slices are read. */
	@Test(timeout = 60000)
	public void circularLinks() throws Exception {
		for (int back : new int[] { 0, 7, SLICES - 1 }) {
			Layout l = gray();
			File f = TiffFixture.write(file(), l);
			Chain c = new Chain(f);
			c.set(c.links.get(SLICES), c.places.get(back));
			Files.write(f.toPath(), c.bytes());
			ParallelVirtualStack s = open(f);
			assertEquals("back to " + back, new ParallelReadNative().getTiffInfo(f.getPath())[ParallelReadNative.TIFF_SLICES], s.getSize());
			assertPlanes("back to " + back, expected(l), s, forwards(SLICES));
			replace(f, c.order(backwards(SLICES)).bytes());
			assertPlanes("replaced", expected(l), s, backwards(SLICES));
		}
	}

	/** Sub-images hung on the slices are none; one among the slices, of another size, fails alone. */
	@Test
	public void imagesThatAreNoSlices() throws Exception {
		Layout l = gray();
		File f = TiffFixture.write(file(), l);
		Chain c = new Chain(f);
		for (int d = 0; d < SLICES; d++) {
			// Its sample format (unsigned, the default) makes way for SubIFDs: the directory of another slice
			int e = c.entry(d, 339);
			c.b.putShort(e, (short) 330).putShort(e + 2, (short) 4).putInt(e + 4, 1).putInt(e + 8, (int) (long) c.places.get((d + 9) % SLICES));
		}
		Files.write(f.toPath(), c.bytes());
		assertPlanes("sub-images", expected(l), open(f), forwards(SLICES));
		c.b.putInt(c.entry(5, 256) + 8, 6);
		replace(f, c.bytes());
		for (long seen : new long[] { 0, SEEN }) {   // by the places, and walked
			TiffImage.seenMillis = seen;
			ParallelVirtualStack s = open(f);
			assertEquals(SLICES, s.getSize());
			for (int z = 0; z < SLICES; z++) {
				if (z != 5) assertPlane("slice " + z, TiffFixture.plane(l, z), s.getPixels(z + 1));
				else assertFails(s, 6);
			}
		}
	}

	private static void assertFails(ParallelVirtualStack s, int n) {
		try {
			s.getPixels(n);
			fail("read plane " + n);
		}
		catch (RuntimeException e) {
			assertTrue(e.toString(), String.valueOf(e.getMessage()).contains("damaged"));
		}
	}

	// --- A file that changes ---

	/** Replaced by one of the same size, the slices elsewhere: with all that can be told, and as where there are no file keys. */
	@Test
	public void aReplacedFileIsWalkedAgain() throws Exception {
		for (boolean key : new boolean[] { true, false })
			for (Object[] kind : kinds()) {
				File f = (File) kind[1];
				Object[] expected = expected((Layout) kind[2]);
				if (!key) TiffImage.looked = DirectoryPlacesTest::noKey;
				ParallelVirtualStack s = open(f);
				assertPlanes(kind[0] + "", expected, s, forwards(SLICES));
				byte[] before = Files.readAllBytes(f.toPath()), other = new Chain(f).order(backwards(SLICES)).bytes();
				FileTime time = Files.getLastModifiedTime(f.toPath());
				replace(f, other);
				if (!key) Files.setLastModifiedTime(f.toPath(), FileTime.fromMillis(time.toMillis() + 2000));   // the step of a FAT's clock
				assertPlanes(kind[0] + ", replaced", expected, s, backwards(SLICES));
				replace(f, before);
				if (!key) Files.setLastModifiedTime(f.toPath(), FileTime.fromMillis(time.toMillis() + 4000));
				assertPlanes(kind[0] + ", and back", expected, s, forwards(SLICES));
				TiffImage.looked = null;
			}
	}

	/** After a change the new places are kept in turn. */
	@Test
	public void theNewPlacesAreKept() throws Exception {
		Layout l = gray();
		File f = TiffFixture.write(file(), l);
		ParallelVirtualStack s = open(f);
		s.getPixels(9);
		replace(f, new Chain(f).order(backwards(SLICES)).bytes());
		freeze();
		assertPlane("replaced", TiffFixture.plane(l, SLICES - 20), s.getPixels(21));
		cutLinks(f);
		assertPlanes("not walked", expected(l), s, backwards(SLICES));
	}

	/** Written over in place, its time of change set back: where the system tells the time of any change. */
	@Test
	public void aTimeSetBackDoesNotHideAChange() throws Exception {
		Assume.assumeTrue(tmp.getRoot().toPath().getFileSystem().supportedFileAttributeViews().contains("unix"));
		Layout l = gray();
		File f = TiffFixture.write(file(), l);
		FileTime time = Files.getLastModifiedTime(f.toPath());
		ParallelVirtualStack s = open(f);
		s.getPixels(9);
		Thread.sleep(50);
		Files.write(f.toPath(), new Chain(f).order(backwards(SLICES)).bytes());
		Files.setLastModifiedTime(f.toPath(), time);
		assertPlanes("in place", expected(l), s, backwards(SLICES));
	}

	/**
	 * A file changed just now may be changed again without its times telling:
	 * its places are not relied on until it has been seen as it is for a while,
	 * or its times are long past.
	 */
	@Test
	public void aFileJustChangedIsWalked() throws Exception {
		TiffImage.seenMillis = SEEN;
		Layout l = gray();
		File f = TiffFixture.write(file(), l);
		byte[] forwards = Files.readAllBytes(f.toPath()), other = new Chain(f).order(backwards(SLICES)).bytes();
		freeze();
		ParallelVirtualStack s = open(f);
		for (int k = 0; k < 2; k++) {
			assertPlanes("just written", expected(l), s, forwards(SLICES));
			Files.write(f.toPath(), other);   // in the same step of the clock
			assertPlanes("written over at once", expected(l), s, backwards(SLICES));
			Files.write(f.toPath(), forwards);
		}
		// Seen for a while: described once more, and then no longer walked
		TiffImage.seenMillis = 0;
		assertPlane("seen for a while", TiffFixture.plane(l, 5), s.getPixels(6));   // (21 is among the planes kept)
		cutLinks(f);
		assertPlanes("not walked", expected(l), s, forwards(SLICES));
	}

	/** A file whose times are long past is relied on from its opening on; one whose time is ahead, or not told, is not. */
	@Test
	public void theTimesOfAnOldFileAreRelied() throws Exception {
		TiffImage.seenMillis = SEEN;
		Layout l = gray();
		for (final long age : new long[] { 3600000, 5000, -3600000, Long.MAX_VALUE }) {
			File f = TiffFixture.write(file(), l);
			final FileTime time = FileTime.fromMillis(age == Long.MAX_VALUE ? 0 : System.currentTimeMillis() - age);
			TiffImage.looked = state -> Arrays.<Object>asList(1L, time);
			ParallelVirtualStack s = open(f);
			cutLinks(f);
			if (age == 3600000) assertPlanes("an hour old", expected(l), s, forwards(SLICES));
			else assertFails(s, 21);
		}
	}

	/** Where nothing can be told of the file, it is walked for every block, as before. */
	@Test
	public void aFileThatTellsNothingIsWalked() throws Exception {
		Layout l = gray();
		File f = TiffFixture.write(file(), l);
		TiffImage.looked = state -> null;
		ParallelVirtualStack s = open(f);
		assertPlanes("not told", expected(l), s, forwards(SLICES));
		Files.write(f.toPath(), new Chain(f).order(backwards(SLICES)).bytes());
		assertPlanes("not told, changed", expected(l), s, backwards(SLICES));
	}

	/** The file replaced right after each of the looks in turn: on opening, between a read's first look and the read, and after its last. */
	@Test
	public void aRenameBetweenLookAndRead() throws Exception {
		final Layout l = gray();
		for (int at = 1; at <= 7; at++)
			for (final boolean key : new boolean[] { true, false }) {
				final File f = TiffFixture.write(file(), l);
				Files.setLastModifiedTime(f.toPath(), FileTime.fromMillis(System.currentTimeMillis() - 100000));
				final byte[] other = new Chain(f).order(backwards(SLICES)).bytes();
				final int[] looks = { 0 };
				final int when = at;
				TiffImage.looked = state -> {
					if (++looks[0] == when) try {
						replace(f, other);
					}
					catch (IOException e) {
						throw new AssertionError(e);
					}
					return key ? state : noKey(state);
				};
				ParallelVirtualStack s = open(f);
				for (int z : new int[] { 10, 20, 30 }) {
					boolean before = looks[0] < when;
					Object plane = s.getPixels(z + 1);
					Object now = TiffFixture.plane(l, SLICES - z), then = TiffFixture.plane(l, z);
					String what = "replaced at look " + when + (key ? "" : ", without a key") + ", slice " + z;
					// (look 1 is the opening's; then each read has one before it and one after)
					if (looks[0] < when || (before && when % 2 == 1)) assertPlane(what, then, plane);
					else assertPlane(what, now, plane);
				}
			}
	}

	/** The same, by a file that has no directories at the old places: the read by them fails, and is made again. */
	@Test
	public void aRenameThatFailsTheRead() throws Exception {
		Layout l = gray();
		final File f = TiffFixture.write(file(), l);
		final byte[] other = Files.readAllBytes(TiffFixture.write(file(), gray().bigTiff(true, 16)).toPath());
		final int[] looks = { 0 };
		TiffImage.looked = state -> {
			if (++looks[0] == 4) try {   // the look before the second read (the first, of slice 0, needs no place)
				replace(f, other);
			}
			catch (IOException e) {
				throw new AssertionError(e);
			}
			return state;
		};
		assertPlanes("replaced", expected(l), open(f), forwards(SLICES));
	}

	@Test
	public void aFileThatGrowsOrIsCutShort() throws Exception {
		Layout l = gray();
		File f = TiffFixture.write(file(), l);
		byte[] whole = Files.readAllBytes(f.toPath());
		ParallelVirtualStack s = open(f);
		assertPlanes("whole", expected(l), s, forwards(SLICES));
		// Another directory linked on after the last, which is no slice of this stack
		Chain c = new Chain(f);
		int first = (int) (long) c.places.get(0), last = c.links.get(SLICES);
		byte[] grown = Arrays.copyOf(whole, whole.length + 200);
		System.arraycopy(whole, first, grown, whole.length, c.links.get(1) - first);
		Files.write(f.toPath(), grown);
		c = new Chain(f);
		c.set(last, whole.length);
		Files.write(f.toPath(), c.bytes());
		assertEquals(SLICES + 1, new ParallelReadNative().getTiffInfo(f.getPath())[ParallelReadNative.TIFF_SLICES]);
		assertPlanes("grown", expected(l), s, forwards(SLICES));
		// The last 10 slices' pixels gone: they fail, the others are read
		Files.write(f.toPath(), Arrays.copyOf(whole, whole.length - 10 * (int) l.sliceBytes()));
		for (int z : new int[] { 0, 35, 12, 30, 29, 39, 3 }) {
			if (z < 30) assertPlane("cut short, slice " + z, TiffFixture.plane(l, z), s.getPixels(z + 1));
			else assertFails(s, z + 1);
		}
		// Fewer directories
		Files.write(f.toPath(), whole);
		cutLinks(f);
		assertPlane("two directories", TiffFixture.plane(l, 1), s.getPixels(2));
		assertFails(s, 21);
		// Gone, and back
		assertTrue(f.delete());
		assertFails(s, 11);
		Files.write(f.toPath(), whole);
		assertPlanes("back", expected(l), s, forwards(SLICES));
	}

	/** Save as Tiff over the stack's own file: the save reads the old file, the stack then the new one, twice over. */
	@Test
	public void savedOverItsOwnFile() throws Exception {
		for (long seen : new long[] { 0, SEEN }) {
			TiffImage.seenMillis = seen;
			for (Object[] kind : kinds()) {
				Layout l = (Layout) kind[2];
				if (l.samples > 1 || l.format == 2) continue;   // (of another type once saved)
				File f = (File) kind[1];
				ParallelVirtualStack s = open(f);
				ij.ImagePlus imp = new ij.ImagePlus(f.getName(), s);
				s.getPixels(SLICES);
				for (int k = 0; k < 2; k++) {
					Object[] planes = expected(l);
					byte[] before = Files.readAllBytes(f.toPath());
					PWT.write(imp, f.getPath());
					if (k == 0 && !((String) kind[0]).contains("LZW")) assertTrue("written anew", !Arrays.equals(before, Files.readAllBytes(f.toPath())));
					assertPlanes(kind[0] + ", saved over", planes, s, forwards(SLICES));
				}
			}
		}
	}

	// --- ImageJ stacks, which need no places, go by the same looks ---

	@Test
	public void anImageJStackSavedOverAtOnceIsNoticed() throws Exception {
		TiffImage.seenMillis = SEEN;
		Layout l = new Layout(16, 1, 1).size(13, 7, SLICES);
		File f = TiffFixture.write(file(), l);
		freeze();
		ParallelVirtualStack s = open(f);
		assertPlanes("ImageJ", expected(l), s, forwards(SLICES));
		TiffFixture.write(f, new Layout(16, 1, 1).size(7, 13, SLICES));   // the same size, in the same step of the clock
		try {
			s.getPixels(6);   // (21 is among the planes kept)
			fail("shown scrambled");
		}
		catch (IllegalStateException e) {
			assertTrue(e.getMessage(), e.getMessage().contains("has changed since it was opened"));
		}
	}

	/** The description scripts get stays 14 numbers; the natives refuse one of another length. */
	@Test
	public void descriptions() throws Exception {
		File f = TiffFixture.write(file(), gray());
		ParallelReadNative r = new ParallelReadNative();
		long[] plain = r.getTiffInfo(f.getPath()), places = r.getTiffInfoAndPlaces(f.getPath());
		assertEquals(ParallelReadNative.TIFF_FIELDS, plain.length);
		assertEquals(ParallelReadNative.TIFF_FIELDS + SLICES, places.length);
		assertArrayEquals(plain, Arrays.copyOf(places, plain.length));
		Chain c = new Chain(f);
		for (int d = 0; d < SLICES; d++) assertEquals("directory " + d, (long) c.places.get(d), places[plain.length + d]);
		for (int n : new int[] { 0, 13, 15, 14 + SLICES - 1, 14 + SLICES + 1 })
			try {
				r.parallelReadTiffUINT16(f.getPath(), Arrays.copyOf(places, n), 0, 1, null);
				fail("read by " + n + " numbers");
			}
			catch (RuntimeException e) {
				assertTrue(e.getMessage(), e.getMessage().contains("Invalid TIFF description"));
			}
		for (Layout one : new Layout[] { gray().size(5, 4, 1), new Layout(16, 1, 1).size(5, 4, 3) })
			assertEquals(ParallelReadNative.TIFF_FIELDS, r.getTiffInfoAndPlaces(TiffFixture.write(file(), one).getPath()).length);
	}
}
