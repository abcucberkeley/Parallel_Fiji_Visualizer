package edu.abc.berkeley;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.awt.Color;
import java.awt.Rectangle;
import java.io.File;
import java.lang.reflect.Array;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import ij.ImagePlus;
import ij.ImageStack;
import ij.ParallelVirtualStack;
import ij.gui.OvalRoi;
import ij.plugin.Duplicator;
import ij.process.ImageProcessor;
import ij.process.LUT;

/** Copies of whole planes in a row are ImageJ's in every respect, and the arrays made ahead for them are in nobody's way. */
public class SparePlanesTest {

	private static final int W = 421, H = 323;
	private static final long LIMIT = HeapFit.spareLimit;

	@Rule
	public TemporaryFolder tmp = new TemporaryFolder();

	@Before
	public void ready() {
		FastDrawing.cores = 4;
		FastPlanes.checked = FastDrawing.compiled = SparePlanes.checked = false;
		FastDrawing.prepare();
		assertTrue("this ImageJ copies like SparePlanes", SparePlanes.checked);
		SparePlanes.drop();
		// (a slow machine's pauses do not end a row)
		SparePlanes.pause = 600_000_000_000L;
		// (and small planes will do)
		SparePlanes.firstBytes = 0;
		room();
	}

	/**
	 * Drops the arrays made ahead and makes the room that others need: garbage
	 * counts as in use, so in the suite's heap of 512 MB none are made any more
	 * once the tests before, or a few rounds of one, have left enough of it.
	 */
	private static void room() {
		HeapFit.collect();
		long most = Math.min(SparePlanes.MOST, HeapFit.spareLimit / HeapFit.needed(1, 4L * W * H));
		assertEquals("arrays there is room for" + heap(), most, HeapFit.spare(SparePlanes.MOST, 4L * W * H));
	}

	/** What the heap holds, for a message. */
	private static String heap() {
		Runtime rt = Runtime.getRuntime();
		long used = rt.totalMemory() - rt.freeMemory(), max = rt.maxMemory();
		return String.format(" (%d MB in use, garbage included, %d claimed, room %d of at most %d)", used >> 20, HeapFit.claimed() >> 20,
			(max - used - HeapFit.claimed() - max / 8) >> 20, max >> 20);
	}

	@After
	public void asBefore() throws Exception {
		SparePlanes.pause = 0;
		SparePlanes.drop();
		HeapFit.heapForTests = -1;
		HeapFit.spareLimit = LIMIT;
		FastDrawing.cores = Runtime.getRuntime().availableProcessors();
		FastPlanes.checked = FastDrawing.compiled = SparePlanes.checked = false;
		SparePlanes.pause = 1_000_000_000L;
		SparePlanes.firstBytes = 8 << 20;
	}

	private static Object plane(Random r, int bits, int n) {
		Object p = bits == 8 ? new byte[n] : bits == 16 ? new short[n] : (Object) new float[n];
		if (r == null) return p; // blank
		int base = r.nextInt(50);
		for (int i = 0; i < n; i++) {
			int v = base + r.nextInt(70);
			if (bits == 8) ((byte[]) p)[i] = (byte) v;
			else if (bits == 16) ((short[]) p)[i] = (short) v;
			else ((float[]) p)[i] = v * 0.7f - 9;
		}
		return p;
	}

	/** n planes, in ImageJ's stack and in the plugin's: [0] and [1]. */
	private static ImageStack[] stacks(int seed, int bits, int n) {
		ImageStack[] s = { new ImageStack(W, H, null), FastPlanes.stack(W, H, null) };
		for (int k = 0; k < 2; k++) {
			Random r = new Random(seed);
			for (int i = 0; i < n; i++) s[k].addSlice("s" + i, plane(r, bits, W * H));
		}
		return s;
	}

	private static int made() {
		// (written under a lock that this thread has taken since)
		SparePlanes.heap();
		return SparePlanes.madeForTests;
	}

	private static void same(String at, ImageProcessor a, ImageProcessor b) {
		assertSame(at, a.getClass(), b.getClass());
		assertTrue(at, FastDrawing.same(a, b));
	}

	/** A copy into an array made ahead asks as ImageJ's does whether the plane is one that cannot be read. So do the ways that read the array itself. */
	@Test
	public void anEmptyPlaneIsNotCopied() {
		for (int bits : new int[] { 8, 16, 32 }) {
			room();
			ImageStack s = stacks(bits, bits, 20)[1];
			ImageProcessor lost = FastPlanes.processor(W, H, plane(null, bits, W * H), null, 20);
			UnreadPlane.empty(lost, new UnreadPlane.Lost() {
				@Override
				public void taken(UnreadPlane.Guard by) {
					throw new IllegalStateException("lost");
				}

				@Override
				public void left(UnreadPlane.Guard by) { }
			});
			for (int n = 1; n <= 12; n++) s.getProcessor(n).crop();
			Runnable[] take = bits == 8 ? new Runnable[] { lost::crop, lost::isBinary } : new Runnable[] { lost::crop, lost::resetMinAndMax, () -> lost.convertToByte(true) };
			for (int k = 0; k < take.length; k++) try {
				take[k].run();
				fail(bits + " bits, way " + k + ": the empty plane is taken");
			}
			catch (IllegalStateException e) {
				assertEquals("lost", e.getMessage());
			}
		}
	}

	/** Planes changed between two copies (before, and after, their own), planes just drawn, and every setting a processor has. */
	@Test
	public void copiesArePlanesAsTheyAreThen() {
		for (int bits : new int[] { 8, 16, 32 }) {
			int before = made();
			ImageStack[] s = stacks(bits, bits, 40);
			List<ImageProcessor> x = new ArrayList<ImageProcessor>(), y = new ArrayList<ImageProcessor>();
			for (int i = 1; i <= 40; i++) {
				if (i % 10 == 1) room();
				String at = bits + " bits, plane " + i;
				ImageProcessor[] c = new ImageProcessor[2], again = new ImageProcessor[2];
				for (int k = 0; k < 2; k++) {
					// the next planes, whose arrays are there already, and one copied before
					for (int j : new int[] { i, Math.min(40, i + 1), Math.min(40, i + 7), Math.max(1, i - 1) }) {
						ImageProcessor ip = s[k].getProcessor(j);
						ip.set(i, i % 60);
						ip.setf(W * H - 1, 3 + i);
					}
					ImageProcessor ip = s[k].getProcessor(i);
					switch (i % 9) {
						case 1: ip.setMinAndMax(7, 90 + i); break;
						case 2:
							ip.setColorModel(LUT.createLutFromColor(Color.magenta));
							ip.updateComposite(new int[W * H], 1 + i % 7);
							break;
						case 3: ip.setThreshold(20, 60, ImageProcessor.RED_LUT); ip.createImage(); break;
						case 4: ip.setInterpolationMethod(ImageProcessor.BILINEAR); ip.setLineWidth(4); ip.setSliceNumber(77); break;
						case 5: ip.setCalibrationTable(new float[bits == 8 ? 256 : 65536]); ip.invertLut(); break;
						case 6: ip.snapshot(); ip.add(5); ip.createImage(); break;
						case 7: ip.setMinAndMax(12, 70); ip.createImage(); ip.setPixels(plane(new Random(i), bits, W * H)); break;
						case 8:
							// drawn into since the display range of the blank plane was found
							ip.setPixels(plane(null, bits, W * H));
							ip.resetMinAndMax();
							ip.createImage();
							ip.setf(5, 200);
							break;
						default: ip.createImage(); ip.updateComposite(new int[W * H], 5);
					}
					c[k] = ip.crop();
					if (k == 1) assertFalse(at, c[k].getPixels() == ip.getPixels());
					// (the one before, copied a moment ago and changed since)
					again[k] = s[k].getProcessor(Math.max(1, i - 1)).crop();
				}
				same(at, c[0], c[1]);
				same(at + ", the one before again", again[0], again[1]);
				x.add(c[0]);
				y.add(c[1]);
			}
			// Every copy has an array of its own, and still is what it was
			Map<Object, Boolean> arrays = new IdentityHashMap<Object, Boolean>();
			for (int i = 0; i < 40; i++) {
				same(bits + " bits, plane " + (i + 1) + " at the end", x.get(i), y.get(i));
				arrays.put(y.get(i).getPixels(), true);
			}
			assertEquals(40, arrays.size());
			// (80 copies, but for the first three after each room())
			assertTrue("arrays made ahead: " + (made() - before) + heap(), made() - before >= 68);
		}
	}

	private static void sameImage(String at, ImagePlus a, ImagePlus b) {
		assertEquals(at, a.getStackSize(), b.getStackSize());
		assertSame(at, a.getStack().getClass(), b.getStack().getClass());
		assertEquals(at, a.getDisplayRangeMin(), b.getDisplayRangeMin(), 0);
		assertEquals(at, a.getDisplayRangeMax(), b.getDisplayRangeMax(), 0);
		for (int i = 1; i <= a.getStackSize(); i++) {
			assertEquals(at, a.getStack().getSliceLabel(i), b.getStack().getSliceLabel(i));
			same(at + ", plane " + i, a.getStack().getProcessor(i), b.getStack().getProcessor(i));
		}
	}

	/** ImageJ's Duplicate, whole and of a selection, of one type after another. */
	@Test
	public void duplicates() {
		for (int bits : new int[] { 8, 16, 32 }) for (int roi = 0; roi < 3; roi++) {
			ImageStack[] s = stacks(bits + 1, bits, 21);
			ImagePlus[] d = new ImagePlus[2];
			room();
			int before = made();
			for (int k = 0; k < 2; k++) {
				ImagePlus imp = new ImagePlus("i", s[k]);
				if (roi == 1) imp.setRoi(new Rectangle(0, 0, W, H - 1));
				if (roi == 2) imp.setRoi(new OvalRoi(0, 0, W, H));
				d[k] = new Duplicator().run(imp);
			}
			sameImage(bits + " bits, selection " + roi, d[0], d[1]);
			// (all but the first three planes, and none too many)
			assertEquals("arrays made ahead" + heap(), roi == 1 ? 0 : 18, made() - before);
		}
	}

	/** Part of a plane, or one with a mask, is ImageJ's to copy, also in the middle of a row. */
	@Test
	public void partsOfAPlane() {
		for (int bits : new int[] { 8, 16, 32 }) {
			ImageStack[] s = stacks(3, bits, 24);
			for (int i = 1; i <= 24; i++) {
				ImageProcessor[] c = new ImageProcessor[2];
				for (int k = 0; k < 2; k++) {
					ImageProcessor ip = s[k].getProcessor(i);
					if (i % 6 == 5) ip.setRoi(new Rectangle(1, 0, W - 1, H));
					if (i % 6 == 4) ip.setRoi(new Rectangle(0, 2, W, 100));
					if (i % 6 == 3) ip.setRoi(new OvalRoi(0, 0, W, H));
					c[k] = ip.crop();
				}
				same(bits + " bits, plane " + i, c[0], c[1]);
			}
			ImageProcessor masked = s[1].getProcessor(1);
			masked.setRoi(new OvalRoi(0, 0, W, H));
			assertNotNull(masked.getMask());
			assertNull(SparePlanes.next(masked, masked.getPixels(), 9));
		}
	}

	/** Two images duplicated at once: neither gets the other's planes or arrays. */
	@Test
	public void twoAtOnce() throws Exception {
		for (int[] bits : new int[][] { { 16, 16 }, { 8, 32 }, { 16, 32 } }) for (int round = 0; round < 3; round++) {
			final ImageStack[][] s = { stacks(round, bits[0], 45), stacks(round + 50, bits[1], 45) };
			final ImagePlus[] made = new ImagePlus[2];
			final CyclicBarrier start = new CyclicBarrier(2);
			final List<Throwable> failed = Collections.synchronizedList(new ArrayList<Throwable>());
			Thread[] t = new Thread[2];
			room();
			int before = made();
			for (int k = 0; k < 2; k++) {
				final int which = k;
				t[k] = new Thread(() -> {
					try {
						start.await();
						made[which] = new Duplicator().run(new ImagePlus("i", s[which][1]));
					}
					catch (Throwable e) {
						failed.add(e);
					}
				});
				t[k].start();
			}
			for (Thread x : t) x.join();
			assertTrue(failed.toString(), failed.isEmpty());
			assertTrue("no arrays made ahead" + heap(), made() > before);
			Map<Object, Boolean> arrays = new IdentityHashMap<Object, Boolean>();
			for (int k = 0; k < 2; k++) {
				sameImage(Arrays.toString(bits) + " round " + round, new Duplicator().run(new ImagePlus("i", s[k][0])), made[k]);
				for (int i = 1; i <= 45; i++) arrays.put(made[k].getStack().getPixels(i), true);
			}
			assertEquals(90, arrays.size());
		}
	}

	private static void crops(ImageStack s, int n) {
		for (int i = 1; i <= n; i++) s.getProcessor(i).crop();
	}

	/** Arrays are made ahead from the fourth copy in a row on, few at first. */
	@Test
	public void onlyForCopiesInARow() {
		ImageStack s = stacks(1, 16, 40)[1], t = stacks(1, 8, 4)[1];
		int before = made();
		crops(s, 3);
		assertEquals("three copies", before, made());
		// Another type begins a row anew, and so does the first again
		for (int i = 0; i < 6; i++) {
			crops(t, 1);
			crops(s, 3);
		}
		assertEquals("types in turn", before, made());
		// Nor does a plane of another size get an array of this one's
		ImageStack wide = FastPlanes.stack(W + 1, H, null);
		wide.addSlice(null, new short[(W + 1) * H]);
		for (int i = 0; i < 6; i++) {
			assertEquals((W + 1) * H, Array.getLength(wide.getProcessor(1).crop().getPixels()));
			crops(s, 3);
		}
		assertEquals("sizes in turn", before, made());
		// Dropping them ends every row, also one that has none yet
		SparePlanes.drop();
		crops(s, 3);
		SparePlanes.drop();
		crops(s, 3);
		assertEquals("dropped after three copies", before, made());
		crops(t, 1);
		crops(s, 4);
		assertEquals(before + 4, made());
		assertEquals(HeapFit.needed(3, 2L * W * H), SparePlanes.heap());
		crops(s, 3);
		assertEquals(0, SparePlanes.heap());
		crops(s, 1);
		assertEquals(before + 4 + 8, made());
		crops(s, 40);
		assertTrue(SparePlanes.heap() <= HeapFit.needed(SparePlanes.MOST - 1, 2L * W * H));
		// Small planes: once the row has copied some MB
		SparePlanes.drop();
		SparePlanes.firstBytes = 30 * 2L * W * H;
		before = made();
		crops(s, 29);
		assertEquals(before, made());
		crops(s, 1);
		assertTrue(made() > before);
		SparePlanes.firstBytes = 0;
		// Before the loops are compiled, and with one core, ImageJ copies
		SparePlanes.drop();
		before = made();
		FastDrawing.compiled = false;
		crops(s, 10);
		FastDrawing.compiled = true;
		FastDrawing.cores = 1;
		crops(s, 10);
		assertEquals(before, made());
	}

	/** A second without a copy drops them, and the thread that does ends. */
	@Test
	public void droppedAfterTheRow() throws Exception {
		ImageStack s = stacks(1, 16, 12)[1];
		SparePlanes.pause = 300_000_000L;
		boolean kept = false;
		// (again where this thread was held up so long that they were dropped already)
		for (int i = 0; i < 20 && !kept; i++) {
			crops(s, 5);
			kept = SparePlanes.heap() > 0;
		}
		assertTrue(kept);
		long until = System.nanoTime() + 30_000_000_000L;
		while ((SparePlanes.heap() > 0 || watcher()) && System.nanoTime() < until) Thread.sleep(10);
		assertEquals(0, SparePlanes.heap());
		assertFalse("its thread lives on", watcher());
	}

	private static boolean watcher() {
		for (Thread t : Thread.getAllStackTraces().keySet()) if (t.getName().equals("PFV spare planes")) return true;
		return false;
	}

	/** They count in the heap, and make way for an image that fits without them. */
	@Test
	public void inNobodysWay() {
		ImageStack s = stacks(1, 16, 12)[1];
		long bytes = 1 << 20, need = HeapFit.needed(10, bytes) + HeapFit.headroom(10, bytes);
		crops(s, 4);
		assertTrue(SparePlanes.heap() > 0);
		// Enough for both: they stay
		HeapFit.heapForTests = HeapFit.held() + HeapFit.claimed() + HeapFit.tracked() + need + SparePlanes.heap();
		assertTrue(HeapFit.fits(10, bytes));
		assertTrue(SparePlanes.heap() > 0);
		// One byte less: they go, and the image fits
		HeapFit.heapForTests--;
		assertTrue(HeapFit.fits(10, bytes));
		assertEquals(0, SparePlanes.heap());
		// None are made while the heap is tight
		HeapFit.heapForTests = 0;
		int before = made();
		crops(s, 12);
		assertEquals(before, made());
		HeapFit.heapForTests = -1;
		// A collection finds them garbage
		crops(s, 4);
		assertTrue(SparePlanes.heap() > 0);
		HeapFit.collect();
		assertEquals(0, SparePlanes.heap());
	}

	/** At most a quarter of the room, without the claims and an eighth of the heap, and at most the limit. */
	@Test
	public void fewInATightHeap() {
		// (arrays that have no region of G1 for themselves; 400 are 40 MB, and what other threads use meanwhile moves the room a little)
		long bytes = 100_000, each = HeapFit.needed(1, bytes), claimed = 800 * each;
		int all = 1_000_000;
		// (of the maximum as it was first: Java 8's parallel collector moves it by a few percent as it goes)
		assertEquals(Math.min(HeapFit.MAX_HEAP / 16, 512L << 20), HeapFit.spareLimit);
		HeapFit.heapForTests = 1L << 50;
		assertEquals("the limit", LIMIT / each, HeapFit.spare(all, bytes));
		assertEquals("as many as wanted", 3, HeapFit.spare(3, bytes));
		HeapFit.spareLimit = Long.MAX_VALUE;
		HeapFit.Claim c = HeapFit.claim(1, claimed);
		assertNotNull(c);
		try {
			Runtime rt = Runtime.getRuntime();
			long used = rt.totalMemory() - rt.freeMemory(), room = 1600 * each + claimed;
			HeapFit.heapForTests = (used + room) * 8 / 7;
			assertEquals("a quarter", 400, HeapFit.spare(all, bytes), 40);
		}
		finally {
			c.release();
		}
		assertEquals("the claim given back", 600, HeapFit.spare(all, bytes), 40);
	}

	/** The limit holds for all threads that copy, together. */
	@Test
	public void fewForAllThreads() throws Exception {
		final ImageStack s = stacks(1, 16, 40)[1];
		HeapFit.spareLimit = HeapFit.needed(6, 2L * W * H);
		for (int round = 0; round < 20; round++) {
			room();
			final CyclicBarrier fourth = new CyclicBarrier(8);
			final List<Throwable> failed = Collections.synchronizedList(new ArrayList<Throwable>());
			Thread[] t = new Thread[8];
			for (int k = 0; k < t.length; k++) {
				t[k] = new Thread(() -> {
					try {
						crops(s, 3);
						fourth.await();
						crops(s, 1);
					}
					catch (Throwable e) {
						failed.add(e);
					}
				});
				t[k].start();
			}
			for (Thread x : t) x.join();
			assertTrue(failed.toString(), failed.isEmpty());
			assertTrue("no arrays held" + heap(), SparePlanes.heap() > 0);
			assertTrue("held: " + SparePlanes.heap() + " of " + HeapFit.spareLimit, SparePlanes.heap() <= HeapFit.spareLimit);
		}
		// And what was being made is no longer counted
		SparePlanes.drop();
		int before = made();
		crops(s, 4);
		assertEquals(4, made() - before);
	}

	/** A virtual stack's planes too, and no more arrays than it has planes left. */
	@Test
	public void ofAVirtualStack() throws Exception {
		Natives.required();
		File dir = new File(tmp.getRoot(), "v.zarr");
		long[] shape = { 1, 1, 10, H, W };
		ZarrFixture.writeV3Zstd(dir, shape, new long[] { 1, 1, 10, H, W }, new String[] { "t", "c", "z", "y", "x" });
		ParallelVirtualStack s = new ParallelVirtualStack(ZarrImage.open(dir), 0, 0, 0, W, H, 10);
		s.setReadAhead(false);
		int before = made();
		for (int i = 1; i <= 10; i++)
			assertArrayEquals(ZarrFixture.plane(shape, ZarrAxisOrder.roles("tczyx"), 0, i - 1, 0), (short[]) s.getProcessor(i).crop().getPixels());
		assertEquals("all but the first three", 7, made() - before);
		assertEquals(0, SparePlanes.heap());
	}

	/** In a small heap as many planes can be copied as by ImageJ's code, whatever the collector, and copies with none kept do not fail. */
	@Test
	public void asManyFitInASmallHeap() throws Exception {
		File bin = new File(System.getProperty("java.home"), "bin"), java = new File(bin, "java.exe").isFile() ? new File(bin, "java.exe") : new File(bin, "java");
		for (String gc : new String[] { "-XX:+UseG1GC", "-XX:+UseParallelGC" }) for (String side : new String[] { "400", "800" }) {
			// (a Java for each: what was copied before moves the limit; and up to three each, of which ours must
			// not all be below all of ImageJ's: the parallel collector divides one heap in different ways from one
			// Java to the next, so that ImageJ's own copies differ by 3 planes of 123)
			int[] fit = { Integer.MAX_VALUE, 0 };
			// (G1's limit differs by a plane too; and of planes that share a region, each of the 4 cores can
			// leave one with room for two)
			int less = side.equals("400") ? 8 : 2;
			for (int run = 0; run == 0 || run < 3 && fit[1] < fit[0] - less; run++) for (int k = 0; k < 2; k++) {
				File log = new File(tmp.getRoot(), "small.log");
				Process child = new ProcessBuilder(java.getPath(), "-Xmx160m", gc, "-Djava.awt.headless=true", "-cp", System.getProperty("java.class.path"), SmallHeap.class.getName(), side, k == 0 ? "ImageJ" : "ahead")
					.redirectErrorStream(true).redirectOutput(log).start();
				boolean ended = child.waitFor(120, TimeUnit.SECONDS);
				if (!ended) child.destroyForcibly().waitFor();
				String out = gc + " " + side + "\n" + new String(Files.readAllBytes(log.toPath()), StandardCharsets.UTF_8);
				assertTrue("did not end in 120 s: " + out, ended);
				assertEquals(out, 0, child.exitValue());
				int n = Integer.parseInt(out.replaceAll("(?s).*FIT (\\d+).*", "$1"));
				fit[k] = k == 0 ? Math.min(fit[k], n) : Math.max(fit[k], n);
			}
			assertTrue(gc + " " + side + ": " + Arrays.toString(fit), fit[1] >= fit[0] - less);
		}
	}

	/** The Java process of the test above: whether the arrays are given up for others, how many copies fit, then copies dropped at once, many times the heap. */
	public static final class SmallHeap {
		public static void main(String[] args) {
			int side = Integer.parseInt(args[0]);
			boolean ahead = args[1].equals("ahead");
			FastDrawing.cores = 4;
			FastDrawing.prepare();
			boolean ok = SparePlanes.checked;
			SparePlanes.checked = ahead;
			SparePlanes.pause = 600_000_000_000L;
			ImageStack s = FastPlanes.stack(side, side, null);
			Object plane = new short[side * side];
			for (int i = 0; i < 3500; i++) s.addSlice(null, plane);
			Object[] held = new Object[2000];
			int n = 0;
			try {
				while (n < held.length) held[n++] = s.getProcessor(n).crop().getPixels();
			}
			catch (OutOfMemoryError e) {
				n--;
			}
			Arrays.fill(held, null);
			// Another's allocation fails only once the arrays made ahead are gone. (After the count: the parallel collector
			// divides a heap that was full once otherwise, and up to 15 % fewer planes fit, ImageJ's copies too)
			for (int i = 1; ahead && SparePlanes.heap() == 0 && i < 100; i++) s.getProcessor(i).crop();
			if (ahead) ok &= SparePlanes.heap() > 0;
			try {
				for (int i = 0; i < held.length; i++) held[i] = new short[side * side];
				ok = false;
			}
			catch (OutOfMemoryError e) {
				// (looked at below: there is no room to do it here)
			}
			Arrays.fill(held, null);
			ok &= SparePlanes.heap() == 0;
			for (int i = 0; i < 1500; i++) if (Array.getLength(s.getProcessor(i + 1).crop().getPixels()) != side * side) ok = false;
			ok &= made() > 0 == ahead;
			System.out.println("FIT " + n + ", made ahead " + made() + (ok ? "" : ", FAILED"));
			System.out.flush();
			Runtime.getRuntime().halt(ok ? 0 : 1);
		}
	}

	/** An ImageJ whose copies differ keeps its own. */
	@Test
	public void imageJsUnlessChecked() {
		SparePlanes.checked = false;
		ImageStack[] s = stacks(9, 16, 20);
		int before = made();
		sameImage("not checked", new Duplicator().run(new ImagePlus("i", s[0])), new Duplicator().run(new ImagePlus("i", s[1])));
		assertEquals(before, made());
		assertArrayEquals((short[]) s[0].getPixels(20), (short[]) s[1].getPixels(20));
		// A copy that has one thing of another processor, or the range of its own pixels, is found
		SparePlanes.prepare();
		assertTrue(SparePlanes.checked);
		SparePlanes.prepare(ip -> {
			ImageProcessor c = ip.crop();
			c.setLineWidth(2);
			return c;
		});
		assertFalse(SparePlanes.checked);
		SparePlanes.prepare(ip -> {
			ImageProcessor c = ip.crop();
			if (ip.getMin() == 0 && ip.getMax() == 0) c.resetMinAndMax();
			return c;
		});
		assertFalse(SparePlanes.checked);
		crops(s[1], 20);
		assertEquals(before, made());
	}
}
