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
import java.util.Random;
import java.util.concurrent.atomic.AtomicReference;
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
 * places are sound ones of other slices. Two things tell a change, the file's
 * state and its directories' links: tests of the first use an order in which
 * the links of the slices read are the same ({@link #turned}), tests of the
 * second a state that never changes ({@link #freeze}).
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

	/**
	 * The slices between the second and the last in two runs, the second put
	 * before the first. The header, the first directory, the last one and all
	 * within the runs link as before: for most slices only the file's state
	 * tells that they are others now.
	 */
	private static int[] turned(int n) {
		int[] order = forwards(n);
		int h = n / 2;
		for (int i = 2; i < n - 1; i++) order[i] = i <= n - h ? i + h - 2 : i - (n - h - 1);
		return order;
	}

	/** Overwrites f in place with a walk to its third directory and beyond cut off (which the links of slices 1 and 2 show: see {@link #assertNotWalked}). */
	private static void cutLinks(File f) throws IOException {
		Chain c = new Chain(f);
		c.set(c.links.get(2), 0);
		Files.write(f.toPath(), c.bytes());
	}

	/** Puts bytes in f's place, as a save does: a new file, renamed. */
	private void replace(File f, byte[] bytes) throws IOException {
		File beside = file();
		Files.write(beside.toPath(), bytes);
		// (later by more than a step of any clock, which is all that tells where there is no key)
		if (f.exists()) Files.setLastModifiedTime(beside.toPath(), FileTime.fromMillis(Files.getLastModifiedTime(f.toPath()).toMillis() + 2000));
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

	/** Every plane, to and fro so that none comes from a block kept, and first ones whose links {@link #turned} leaves. */
	private static void assertPlanes(String what, Object[] expected, ParallelVirtualStack s, int[] order) {
		assertEquals(what, expected.length, s.getSize());
		int per = expected.length / order.length;
		for (int k = 0; k < order.length; k++) {
			int i = (10 + 17 * k) % order.length;
			for (int c = 0; c < per; c++) assertPlane(what + ", slice " + i + ", sample " + c, expected[order[i] * per + c], s.getPixels(i * per + c + 1));
		}
	}

	/** Every slice from from on, once the links were cut. */
	private static void assertNotWalked(String what, Object[] expected, ParallelVirtualStack s, int[] order, int from) {
		int per = expected.length / order.length;
		for (int i = from; i < order.length; i++)
			for (int c = 0; c < per; c++) assertPlane(what + ", slice " + i + ", sample " + c, expected[order[i] * per + c], s.getPixels(i * per + c + 1));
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
			assertNotWalked((String) kind[0], expected((Layout) kind[2]), s, forwards(SLICES), 3);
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
			assertNotWalked((String) kind[0], expected((Layout) kind[2]), s, forwards(SLICES), 16);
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
		int[] some = { 69999, 0, 65535, 3, 65536, 40000, 65537 };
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

	/** What is said of a file that is not the one opened any more, instead of that it may be damaged. */
	private static final String CHANGED = " has changed since it was opened: open it again", GONE = " cannot be read any more: since it was opened it was moved, renamed or deleted";

	private static void assertFails(ParallelVirtualStack s, int n) {
		assertFails(s, n, "damaged");
	}

	private static void assertFails(ParallelVirtualStack s, int n, String text) {
		try {
			s.getPixels(n);
			fail("read plane " + n);
		}
		catch (RuntimeException e) {
			assertTrue(e.toString(), String.valueOf(e.getMessage()).contains(text));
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
				byte[] before = Files.readAllBytes(f.toPath()), other = new Chain(f).order(turned(SLICES)).bytes();
				replace(f, other);
				assertPlanes(kind[0] + ", replaced", expected, s, turned(SLICES));
				replace(f, before);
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
		assertNotWalked("not walked", expected(l), s, backwards(SLICES), 3);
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
		Files.write(f.toPath(), new Chain(f).order(turned(SLICES)).bytes());
		Files.setLastModifiedTime(f.toPath(), time);
		assertPlanes("in place", expected(l), s, turned(SLICES));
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
		byte[] forwards = Files.readAllBytes(f.toPath()), other = new Chain(f).order(turned(SLICES)).bytes();
		freeze();
		ParallelVirtualStack s = open(f);
		for (int k = 0; k < 2; k++) {
			assertPlanes("just written", expected(l), s, forwards(SLICES));
			Files.write(f.toPath(), other);   // in the same step of the clock
			assertPlanes("written over at once", expected(l), s, turned(SLICES));
			Files.write(f.toPath(), forwards);
		}
		// Seen for a while: described once more, and then no longer walked
		TiffImage.seenMillis = 0;
		assertPlane("seen for a while", TiffFixture.plane(l, 5), s.getPixels(6));
		cutLinks(f);
		assertNotWalked("not walked", expected(l), s, forwards(SLICES), 3);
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
			if (age == 3600000) assertNotWalked("an hour old", expected(l), s, forwards(SLICES), 3);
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
		Files.write(f.toPath(), new Chain(f).order(turned(SLICES)).bytes());
		assertPlanes("not told, changed", expected(l), s, turned(SLICES));
	}

	/** The file replaced right before or right after each of the looks in turn: on opening, before a read, during one and after it. */
	@Test
	public void aRenameBetweenLookAndRead() throws Exception {
		final Layout l = gray();
		final int[] turned = turned(SLICES);
		for (int at = 1; at <= 7; at++)
			for (int way = 0; way < 4; way++) {
				final boolean key = way % 2 == 0, seen = way > 1;
				final File f = TiffFixture.write(file(), l);
				Files.setLastModifiedTime(f.toPath(), FileTime.fromMillis(System.currentTimeMillis() - 100000));
				final byte[] other = new Chain(f).order(turned).bytes();
				final int[] looks = { 0 };
				final int when = at;
				TiffImage.looked = state -> {
					if (++looks[0] == when) {
						put(f, other);
						if (seen) state = TiffImage.state(f.getPath());
					}
					return key ? state : noKey(state);
				};
				ParallelVirtualStack s = open(f);
				for (int z : new int[] { 10, 25, 30 }) {
					boolean before = looks[0] < when;
					Object plane = s.getPixels(z + 1);
					String what = "replaced " + (seen ? "before" : "after") + " look " + when + (key ? "" : ", without a key") + ", slice " + z;
					// (look 1 is the opening's; then each read has one before it and one after)
					if (looks[0] < when || (before && when % 2 == 1 && !seen)) assertPlane(what, TiffFixture.plane(l, z), plane);
					else assertPlane(what, TiffFixture.plane(l, turned[z]), plane);
				}
			}
	}

	/** replace, from a look. */
	private void put(File f, byte[] bytes) {
		try {
			replace(f, bytes);
		}
		catch (IOException e) {
			throw new AssertionError(e);
		}
	}

	/** A changed file that is replaced again while it is described: the places found are not the new one's. */
	@Test
	public void aRenameDuringTheSecondDescription() throws Exception {
		Layout l = gray();
		final File f = TiffFixture.write(file(), l);
		final byte[] forwards = Files.readAllBytes(f.toPath());
		ParallelVirtualStack s = open(f);
		assertPlane("first", TiffFixture.plane(l, 3), s.getPixels(4));
		replace(f, new Chain(f).order(turned(SLICES)).bytes());
		final int[] looks = { 0 };
		TiffImage.looked = state -> {
			if (++looks[0] != 2) return state;   // (1: before the file is described)
			put(f, forwards);
			return TiffImage.state(f.getPath());
		};
		assertPlane("replaced twice", TiffFixture.plane(l, 10), s.getPixels(11));
		assertPlane("replaced twice", TiffFixture.plane(l, 25), s.getPixels(26));
	}

	/** Each state must be seen for a while itself, however long the one before it was. */
	@Test
	public void aNewStateIsSeenAnew() throws Exception {
		TiffImage.seenMillis = 50;
		Layout l = gray();
		File f = TiffFixture.write(file(), l);
		byte[] forwards = Files.readAllBytes(f.toPath());
		final AtomicReference<List<Object>> state = new AtomicReference<List<Object>>(Arrays.<Object>asList(1L, FileTime.fromMillis(System.currentTimeMillis())));
		TiffImage.looked = real -> state.get();
		ParallelVirtualStack s = open(f);
		Thread.sleep(100);
		assertPlane("seen for a while", TiffFixture.plane(l, 5), s.getPixels(6));
		// (a slow machine may see this state for a while too, but only after its first look)
		Files.write(f.toPath(), new Chain(f).order(turned(SLICES)).bytes());
		state.set(Arrays.<Object>asList(1L, FileTime.fromMillis(System.currentTimeMillis() + 1000)));
		assertPlane("changed", TiffFixture.plane(l, turned(SLICES)[10]), s.getPixels(11));
		Files.write(f.toPath(), forwards);   // in the same step of the clock
		assertPlane("changed again at once", TiffFixture.plane(l, 25), s.getPixels(26));
	}

	/** Replaced by a stack of fewer or more slices, whose places are then kept, as many as it has. */
	@Test
	public void fewerOrMoreSlices() throws Exception {
		for (int n : new int[] { 2, SLICES - 1, SLICES + 1, 2 * SLICES }) {
			Layout l = gray();
			File f = TiffFixture.write(file(), l);
			ParallelVirtualStack s = open(f);
			s.getPixels(9);
			Layout other = gray().size(13, 7, n);
			replace(f, Files.readAllBytes(TiffFixture.write(file(), other).toPath()));
			freeze();
			assertPlane(n + " slices", TiffFixture.plane(other, 1), s.getPixels(2));
			if (n == 2) {
				assertFails(s, 21, CHANGED);
				assertPlane(n + " slices", TiffFixture.plane(other, 0), s.getPixels(1));
				continue;
			}
			cutLinks(f);
			for (int z = 3; z < Math.min(n, SLICES); z++) assertPlane(n + " slices, not walked, slice " + z, TiffFixture.plane(other, z), s.getPixels(z + 1));
			if (n < SLICES) assertFails(s, SLICES, CHANGED);
		}
	}

	/** Replaced by a stack of as many pixels a slice, its sides swapped: it cannot be shown in this one, and fails instead of showing scrambled. */
	@Test
	public void swappedSides() throws Exception {
		File f = TiffFixture.write(file(), gray());
		ParallelVirtualStack s = open(f);
		s.getPixels(9);
		replace(f, Files.readAllBytes(TiffFixture.write(file(), gray().size(7, 13, SLICES)).toPath()));
		for (int n : new int[] { 11, 1, SLICES }) assertFails(s, n, CHANGED);
	}

	/** Written over by what is no TIFF: the read says so as it did, and the file is read again once it is back. */
	@Test
	public void noTiffAnyMore() throws Exception {
		for (Object[] kind : kinds()) {
			File f = (File) kind[1];
			ParallelVirtualStack s = open(f);
			s.getPixels(9);
			byte[] whole = Files.readAllBytes(f.toPath()), noise = new byte[whole.length];
			new Random(5).nextBytes(noise);
			replace(f, noise);
			for (int n : new int[] { 21, 1, SLICES }) assertFails(s, n, CHANGED);
			replace(f, whole);
			assertPlanes(kind[0] + ", back", expected((Layout) kind[2]), s, forwards(SLICES));
		}
	}

	// --- A change that the file's state does not show: its links do ---

	private static final int W = 48, H = 40;

	private static short[] noise(int file, int z) {
		short[] p = new short[W * H];
		Random r = new Random(file * 1000L + z);
		for (int i = 0; i < p.length; i++) p[i] = (short) (100 + r.nextInt(file == 0 ? 60 : 90) + z);
		return p;
	}

	private byte[] lzw(int file, int n) throws IOException {
		Object[] planes = new Object[n];
		for (int z = 0; z < n; z++) planes[z] = noise(file, z);
		File f = file();
		new ParallelWriteNative().parallelWriteTiff(f.getPath(), planes, W, H, n, 16);
		return Files.readAllBytes(f.toPath());
	}

	/**
	 * An uncompressed stack as other programs lay one out. 0: the directories
	 * first; 1: each slice's data, then its directory; 2: the first directory,
	 * all data, the other directories, 128 bytes each (30 of them are as long
	 * as a slice: with one slice less, each is where the 30th after it was).
	 * With reversed, the last slice is stored first.
	 */
	private static byte[] plain(int file, int n, int layout, boolean reversed) {
		final int ifd = 128, bytes = W * H * 2;
		int[] at = new int[n], data = new int[n];
		for (int z = 0; z < n; z++) {
			int i = reversed ? n - 1 - z : z;
			at[z] = layout == 0 ? 8 + i * ifd : layout == 1 ? 8 + i * (bytes + ifd) + bytes : i == 0 ? 8 : 8 + ifd + n * bytes + (i - 1) * ifd;
			data[z] = layout == 0 ? 8 + n * ifd + i * bytes : layout == 1 ? 8 + i * (bytes + ifd) : 8 + ifd + i * bytes;
		}
		ByteBuffer b = ByteBuffer.allocate(8 + n * (ifd + bytes)).order(ByteOrder.LITTLE_ENDIAN);
		b.put((byte) 'I').put((byte) 'I').putShort((short) 42).putInt(at[0]);
		for (int z = 0; z < n; z++) {
			int[][] entries = { { 256, 4, W }, { 257, 4, H }, { 258, 3, 16 }, { 259, 3, 1 }, { 262, 3, 1 }, { 273, 4, data[z] }, { 277, 3, 1 }, { 278, 4, H }, { 279, 4, bytes } };
			b.position(at[z]);
			b.putShort((short) entries.length);
			for (int[] e : entries) b.putShort((short) e[0]).putShort((short) e[1]).putInt(1).putInt(e[2]);
			b.putInt(z + 1 < n ? at[z + 1] : 0);
			b.position(data[z]);
			for (short v : noise(file, z)) b.putShort(v);
		}
		return b.array();
	}

	/** Every slice of the file that took first's place is that file's, or an error where it has none, whatever the blocks. */
	private void assertLinksTell(String what, byte[] first, byte[] then, int slices) throws IOException {
		final int n = 60;
		for (int block : new int[] { 1, 16 }) {
			File f = file();
			Files.write(f.toPath(), first);
			freeze();
			ParallelVirtualStack s = open(f);
			s.setMaxBlockPlanes(block);
			assertEquals(what, n, s.getSize());
			replace(f, then);
			for (int k = 0; k < n; k++) {
				int z = k * 37 % n;
				if (z < (block == 1 ? slices : slices / 16 * 16)) assertPlane(what + ", blocks of " + block + ", slice " + z, noise(1, z), s.getPixels(z + 1));
				else if (z >= slices) assertFails(s, z + 1);
			}
			TiffImage.looked = null;
		}
	}

	@Test
	public void theLinksTellWhatTheLooksDoNot() throws Exception {
		final int n = 60;
		for (int layout = 0; layout < 3; layout++) {
			byte[] first = plain(0, n, layout, false);
			String what = "layout " + layout;
			assertLinksTell(what + ", links reversed", first, plain(1, n, layout, true), n);
			for (int slices : new int[] { n - 1, n, n + 1, 50, 70 }) assertLinksTell(what + ", " + slices + " slices", first, plain(1, slices, layout, false), slices);
			assertLinksTell(what + " to LZW", first, lzw(1, n), n);
			assertLinksTell("LZW to " + what, lzw(0, n), plain(1, n, layout, false), n);
		}
		for (int slices : new int[] { n - 1, n, 70 }) assertLinksTell("LZW, " + slices + " slices", lzw(0, n), lzw(1, slices), slices);
	}

	/** In every byte order and size of links; the new places are then kept, though the looks say nothing changed. */
	@Test
	public void theLinksOfEveryKind() throws Exception {
		for (Object[] kind : kinds()) {
			File f = (File) kind[1];
			Object[] expected = expected((Layout) kind[2]);
			freeze();
			ParallelVirtualStack s = open(f);
			replace(f, new Chain(f).order(backwards(SLICES)).bytes());
			assertPlanes(kind[0] + ", replaced", expected, s, backwards(SLICES));
			cutLinks(f);
			assertNotWalked(kind[0] + ", not walked", expected, s, backwards(SLICES), 3);
		}
	}

	/** Changes that only the links of the slices read, or of the one before them, show. */
	@Test
	public void theLinksOfTheSlicesRead() throws Exception {
		Layout l = gray();
		int[] swapped = forwards(SLICES);
		swapped[20] = 25;
		swapped[25] = 20;
		for (int[] order : new int[][] { swapped, turned(SLICES) })
			for (int[] block : new int[][] { { 16, 32 }, { 2, 3 }, { 20, 21 }, { 19, 20 }, { SLICES - 2, SLICES - 1 } }) {
				File f = TiffFixture.write(file(), l);
				freeze();
				TiffImage t = TiffImage.open(f.getPath());
				replace(f, new Chain(f).order(order).bytes());
				Object[] planes = t.readBlock(block[0], block[1], null);
				for (int z = block[0]; z < block[1]; z++)
					assertPlane((order == swapped ? "swapped" : "turned") + ", block " + block[0] + ", slice " + z, TiffFixture.plane(l, order[z]), planes[z - block[0]]);
				TiffImage.looked = null;
			}
	}

	/**
	 * The description of an opened file does not say whether its places hold:
	 * the first block read by them finds out, for a file replaced since behind
	 * a state that stayed the same as for one whose links never held.
	 */
	@Test
	public void theFirstBlockChecksThePlaces() throws Exception {
		ParallelReadNative r = new ParallelReadNative();
		for (Object[] kind : kinds()) {
			Object[] expected = expected((Layout) kind[2]);
			int per = expected.length / SLICES;
			int[] order = backwards(SLICES);
			for (boolean circular : new boolean[] { false, true }) {
				File f = file();
				Files.copy(((File) kind[1]).toPath(), f.toPath());
				Chain c = new Chain(f);
				if (circular) {
					c.set(c.links.get(SLICES), c.places.get(7));
					Files.write(f.toPath(), c.bytes());
				}
				int n = ParallelReadNative.TIFF_FIELDS;
				assertEquals(n + SLICES, r.getTiffInfoAndPlacesUnchecked(f.getPath()).length);
				assertEquals(circular ? n : n + SLICES, r.getTiffInfoAndPlaces(f.getPath()).length);
				for (int z : new int[] { 0, 1, 20, SLICES - 1 }) {
					byte[] first = c.bytes().clone();
					Files.write(f.toPath(), first);
					freeze();
					TiffImage t = TiffImage.open(f.getPath());
					String what = kind[0] + (circular ? ", circular" : "") + ", slice " + z;
					if (circular) assertPlane(what, expected[z * per], t.readBlock(z * per, (z + 1) * per, null)[0]);
					replace(f, new Chain((File) kind[1]).order(order).bytes());
					assertPlane(what + ", replaced", expected[order[z] * per], t.readBlock(z * per, (z + 1) * per, null)[0]);
					TiffImage.looked = null;
				}
			}
		}
	}

	/** A slice that cannot be read, in a file that stays as it was, does not cost the others their places. */
	@Test
	public void aDamagedSliceIsNoChange() throws Exception {
		Layout l = gray();
		File f = TiffFixture.write(file(), l);
		Chain c = new Chain(f);
		c.b.putInt(c.entry(25, 273) + 8, 0x7ffffff0);   // (where its pixels start)
		Files.write(f.toPath(), c.bytes());
		freeze();
		ParallelVirtualStack s = open(f);
		assertPlane("before it", TiffFixture.plane(l, 5), s.getPixels(6));
		assertFails(s, 26);
		cutLinks(f);
		for (int z : new int[] { 10, 30 }) assertPlane("not walked, slice " + z, TiffFixture.plane(l, z), s.getPixels(z + 1));
	}

	/** Whatever lies at an old place, the most entries a count can say included, is no reason to fail or to take memory. */
	@Test
	public void anythingAtAnOldPlace() throws Exception {
		for (boolean big : new boolean[] { false, true })
			for (long count : new long[] { -1, Long.MAX_VALUE, 0, 65535, 65536, 1L << 60 }) {
				Layout l = gray().bigTiff(big, big ? 16 : 4);
				File f = TiffFixture.write(file(), l);
				Chain c = new Chain(f);
				freeze();
				ParallelVirtualStack s = open(f);
				// Slice 5 is dropped, and its directory written over
				c.set(c.links.get(5), c.places.get(6));
				int at = (int) (long) c.places.get(5);
				if (big) c.b.putLong(at, count);
				else c.b.putShort(at, (short) count);
				Files.write(f.toPath(), c.bytes());
				for (int z : new int[] { 5, 4, 5, 6 }) assertPlane("count " + count + ", slice " + z, TiffFixture.plane(l, z < 5 ? z : z + 1), s.getPixels(z + 1));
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
			if (++looks[0] == 4) put(f, other);   // the look before the second read (the first, of slice 0, needs no place)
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
			else assertFails(s, z + 1, CHANGED);
		}
		// Fewer directories
		Files.write(f.toPath(), whole);
		cutLinks(f);
		assertPlane("two directories", TiffFixture.plane(l, 1), s.getPixels(2));
		assertFails(s, 21, CHANGED);
		// Gone, and back
		assertTrue(f.delete());
		assertFails(s, 11, GONE);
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
			s.getPixels(6);
			fail("shown scrambled");
		}
		catch (IllegalStateException e) {
			assertTrue(e.getMessage(), e.getMessage().contains("has changed since it was opened"));
		}
	}

	/** The description scripts get stays 14 numbers; the natives refuse a shorter one, and places that are not the file's. */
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
				assertTrue(e.getMessage(), e.getMessage().contains(n < ParallelReadNative.TIFF_FIELDS ? "Invalid TIFF description" : "no longer where they were"));
			}
		long[] many = places.clone();
		for (long directories : new long[] { -1, 1048577, Long.MAX_VALUE }) {
			many[ParallelReadNative.TIFF_DIRECTORIES] = directories;
			try {
				r.parallelReadTiffUINT16(f.getPath(), many, 0, 1, null);
				fail("read as " + directories + " directories");
			}
			catch (RuntimeException e) {
				assertTrue(e.getMessage(), e.getMessage().contains("Invalid TIFF description"));
			}
		}
		for (Layout one : new Layout[] { gray().size(5, 4, 1), new Layout(16, 1, 1).size(5, 4, 3) })
			assertEquals(ParallelReadNative.TIFF_FIELDS, r.getTiffInfoAndPlaces(TiffFixture.write(file(), one).getPath()).length);
	}
}
