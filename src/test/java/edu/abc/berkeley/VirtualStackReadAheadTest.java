package edu.abc.berkeley;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.File;
import java.lang.ref.WeakReference;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.IntFunction;
import java.util.function.IntPredicate;
import java.util.function.Supplier;

import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import ij.ImagePlus;
import ij.ParallelVirtualStack;
import ij.plugin.Duplicator;

/**
 * The virtual stack reads the block after the current one (before it, when
 * scrolling back) in the background: every plane stays what it was without
 * reading ahead, in any order of requests and after slices are deleted; a
 * request for the block under way waits for it instead of reading it again;
 * reads never overlap; a read ahead is left out when the heap is short and
 * stops for good when it runs out; and no thread outlives its read.
 */
public class VirtualStackReadAheadTest {

	private static final int W = 6, H = 5;
	/** The stack's read-ahead threads (TiffReadAhead's are "PFV read-ahead ...") */
	private static final String THREAD = "PFV block read-ahead";
	/** t, c, z, y, x */
	private static final long[] SHAPE = { 2, 2, 7, H, W };
	private static final int TIFF_SLICES = 13;

	@Rule
	public TemporaryFolder tmp = new TemporaryFolder();

	@BeforeClass
	public static void nativesRequired() {
		Natives.required();
	}

	private ZarrImage zarr() throws Exception {
		File dir = new File(tmp.getRoot(), "ahead.zarr");
		if (!dir.exists()) ZarrFixture.writeV3(dir, SHAPE, new long[] { 1, 1, 2, H, W }, 'C', new String[] { "t", "c", "z", "y", "x" });
		return ZarrImage.open(dir);
	}

	private TiffImage tiff() throws Exception {
		File f = new File(tmp.getRoot(), "ahead.tif");
		if (!f.exists()) TiffFixture.write(f, W, H, TIFF_SLICES, 1, false);
		return TiffImage.open(f.getPath());
	}

	/** Plane n (1-based, czt order) as the files hold it. */
	private static short[] expected(boolean zarr, int n) {
		if (!zarr) return TiffFixture.plane(W, H, n - 1, 0);
		int c = (n - 1) % 2, z = (n - 1) / 2 % 7, t = (n - 1) / 14;
		return ZarrFixture.plane(SHAPE, ZarrAxisOrder.roles("tczyx"), c, z, t);
	}

	/**
	 * A stack whose reads are counted and checked never to overlap, optionally
	 * gated (each read ahead waits for a permit, to keep it under way while
	 * the test asks for planes), short of heap, or out of memory in the reads
	 * ahead.
	 */
	private static final class Probe {
		final AtomicInteger inFlight = new AtomicInteger(), overlaps = new AtomicInteger();
		final AtomicInteger onRequest = new AtomicInteger(), ahead = new AtomicInteger(), aheadOffThread = new AtomicInteger();
		volatile Semaphore aheadPermits;                // null: reads ahead go at once
		final Semaphore aheadEntered = new Semaphore(0);  // a permit per read ahead begun
		volatile boolean heapShort, aheadOutOfMemory;

		ParallelVirtualStack stack(ZarrImage zarr) {
			return new ParallelVirtualStack(zarr, 0, 0, 0, W, H, (int) SHAPE[2]) {
				@Override
				protected Object[] readBox(int c0, int c1, int z0, int z1, int t0, int t1, boolean showProgress) {
					return probe(showProgress, () -> super.readBox(c0, c1, z0, z1, t0, t1, showProgress));
				}

				@Override
				protected long freeHeapBytes() {
					// The heap as the test sets it, not as earlier tests left it
					return heapShort ? 0 : Long.MAX_VALUE / 4;
				}
			};
		}

		ParallelVirtualStack stack(TiffImage tiff) {
			return new ParallelVirtualStack(tiff) {
				@Override
				protected Object[] readBox(int c0, int c1, int z0, int z1, int t0, int t1, boolean showProgress) {
					return probe(showProgress, () -> super.readBox(c0, c1, z0, z1, t0, t1, showProgress));
				}

				@Override
				protected long freeHeapBytes() {
					// The heap as the test sets it, not as earlier tests left it
					return heapShort ? 0 : Long.MAX_VALUE / 4;
				}
			};
		}

		interface Read {
			Object[] run();
		}

		Object[] probe(boolean onRequestRead, Read read) {
			if (inFlight.incrementAndGet() > 1) overlaps.incrementAndGet();
			try {
				if (onRequestRead) onRequest.incrementAndGet();
				else {
					ahead.incrementAndGet();
					if (!Thread.currentThread().getName().equals(THREAD)) aheadOffThread.incrementAndGet();
					if (aheadOutOfMemory) throw new OutOfMemoryError("test");
					aheadEntered.release();
					Semaphore permits = aheadPermits;
					if (permits != null && !permits.tryAcquire(60, TimeUnit.SECONDS)) throw new IllegalStateException("the test never let the read ahead go");
				}
				return read.run();
			}
			catch (InterruptedException e) {
				throw new IllegalStateException(e);
			}
			finally {
				inFlight.decrementAndGet();
			}
		}
	}

	private static short[] pixels(ParallelVirtualStack stack, int n) {
		return (short[]) stack.getProcessor(n).getPixels();
	}

	private static List<Thread> readersAlive() {
		List<Thread> alive = new ArrayList<Thread>();
		for (Thread t : Thread.getAllStackTraces().keySet())
			if (t.getName().equals(THREAD) && t.isAlive()) alive.add(t);
		return alive;
	}

	/** Waits (up to 30 s) for every read-ahead thread of the stacks to end; true if they did. */
	private static boolean readersEnd() throws InterruptedException {
		long until = System.currentTimeMillis() + 30000;
		while (System.currentTimeMillis() < until) {
			List<Thread> alive = readersAlive();
			if (alive.isEmpty()) return true;
			for (Thread t : alive) t.join(100);
		}
		return readersAlive().isEmpty();
	}

	/**
	 * The scroll of PluginReadTest.zarrVirtualStackBlockCache with reading
	 * ahead (blocks {1,2} {3,4} {5,6} {7,...} of one channel): only the first
	 * block and the one after the jump at the end are read on request, the
	 * others ahead of the scroll, once each but for {1,2}, pushed out by
	 * {7,8} and read again (behind) on the way back.
	 */
	@Test
	public void scrollingReadsEachBlockOnceAhead() throws Exception {
		for (boolean isZarr : new boolean[] { true, false }) {
			Probe probe = new Probe();
			ParallelVirtualStack stack = isZarr ? probe.stack(zarr()) : probe.stack(tiff());
			stack.setMaxBlockPlanes(2);
			// Slices of channel 0, time point 0 (zarr), or the first six (TIFF)
			int[] order         = { 1, 2, 3, 4, 5, 6,   6, 5, 4, 3, 2, 1,   5 };
			int[] expectedReads = { 1, 2, 3, 3, 4, 4,   4, 4, 5, 5, 5, 5,   6 };
			for (int i = 0; i < order.length; i++) {
				int n = isZarr ? 1 + 2 * (order[i] - 1) : order[i];
				assertArrayEquals("slice " + n, expected(isZarr, n), pixels(stack, n));
				assertEquals("block reads after step " + i + " (slice " + n + ")", expectedReads[i], stack.getBlockReads());
				// Scrolling slower than the reads: each read ahead ends before the next plane is asked for
				assertTrue("read-ahead threads still running", readersEnd());
			}
			assertEquals("reads ahead", 4, probe.ahead.get());
			assertEquals("reads that overlapped", 0, probe.overlaps.get());
			assertEquals("reads ahead not on the read-ahead thread", 0, probe.aheadOffThread.get());
			assertEquals("reads on request", 2, probe.onRequest.get());
		}
	}

	/**
	 * Random walks (steps of one or two planes either way, within a channel
	 * and time point), jumps and channel switches, over blocks of 1, 2 and 4
	 * planes: every plane equals the file's and the stack's without reading
	 * ahead, also after slices are deleted from the view; reads never overlap.
	 */
	@Test
	public void randomOrdersReadTheSamePlanes() throws Exception {
		for (boolean isZarr : new boolean[] { true, false }) {
			for (int blockPlanes : new int[] { 1, 2, 3, 4 }) {
				for (boolean deleted : new boolean[] { false, true }) {
					Probe probe = new Probe();
					ParallelVirtualStack ahead = isZarr ? probe.stack(zarr()) : probe.stack(tiff());
					ParallelVirtualStack plain = isZarr ? new ParallelVirtualStack(zarr(), 0, 0, 0, W, H, (int) SHAPE[2]) : new ParallelVirtualStack(tiff());
					plain.setReadAhead(false);
					List<Integer> planes = new ArrayList<Integer>();
					for (int n = 1; n <= ahead.getSize(); n++) planes.add(n);
					if (deleted) {
						// Slices deleted from the view: the image's own planes are read ahead
						for (int n : new int[] { 9, 4, 1 }) {
							ahead.deleteSlice(n);
							plain.deleteSlice(n);
							planes.remove(n - 1);
						}
					}
					int size = ahead.getSize(), step = isZarr ? 2 : 1;
					ahead.setMaxBlockPlanes(blockPlanes);
					plain.setMaxBlockPlanes(blockPlanes);
					Random random = new Random(blockPlanes * 31 + (isZarr ? 7 : 0) + (deleted ? 1 : 0));
					int s = 1;
					for (int i = 0; i < 150; i++) {
						int r = random.nextInt(20);
						if (r == 0) s = 1 + random.nextInt(size);                         // a jump
						else if (r == 1 && isZarr) s = s % 2 == 0 ? s - 1 : Math.min(size, s + 1);  // the other channel
						else s += (r % 2 == 0 ? 1 : -1) * step * (r < 15 ? 1 : 2);        // scrolling
						s = Math.max(1, Math.min(size, s));
						String what = (isZarr ? "zarr" : "tiff") + ", blocks of " + blockPlanes + (deleted ? ", slices deleted" : "") + ", step " + i + ", slice " + s;
						short[] p = pixels(ahead, s);
						assertArrayEquals(what, expected(isZarr, planes.get(s - 1)), p);
						assertArrayEquals(what + " without reading ahead", pixels(plain, s), p);
					}
					assertEquals("reads that overlapped", 0, probe.overlaps.get());
					assertTrue("nothing was read ahead", ahead.getBlockReads() > probe.onRequest.get());
				}
			}
		}
		assertTrue("read-ahead threads still running", readersEnd());
	}

	/** pixels(stack, n) on a thread of its own, its result or error in the references. */
	private static Thread request(final ParallelVirtualStack stack, final int n, final AtomicReference<short[]> result, final AtomicReference<Throwable> error) {
		Thread t = new Thread(() -> {
			try {
				result.set(pixels(stack, n));
			}
			catch (Throwable e) {
				error.set(e);
			}
		}, "request for plane " + n);
		t.setDaemon(true);
		t.start();
		return t;
	}

	/** Lets the next read ahead go and checks that the request then ends with the right plane. */
	private static void release(Probe probe, Thread request, AtomicReference<short[]> result, AtomicReference<Throwable> error, int n) throws Exception {
		probe.aheadPermits.release();
		request.join(60000);
		assertFalse("the request for plane " + n + " did not end", request.isAlive());
		if (error.get() != null) throw new AssertionError("the request for plane " + n + " failed", error.get());
		assertArrayEquals("plane " + n, expected(false, n), result.get());
	}

	/**
	 * A request for the block being read ahead waits for that read, and a
	 * request elsewhere waits for it too rather than reading beside it. The
	 * reads ahead are held on permits, so nothing depends on how fast the
	 * machine is: a request is checked to be still waiting while one is held.
	 */
	@Test
	public void requestsWaitForTheReadUnderWay() throws Exception {
		Probe probe = new Probe();
		probe.aheadPermits = new Semaphore(0);
		ParallelVirtualStack stack = probe.stack(tiff());
		stack.setMaxBlockPlanes(4);   // {1-4} {5-8} {9-12} {13}
		try {
			pixels(stack, 1);
			pixels(stack, 2);             // reads 5-8 ahead
			assertTrue("5-8 was not read ahead", probe.aheadEntered.tryAcquire(60, TimeUnit.SECONDS));
			assertEquals(2, stack.getBlockReads());

			// Plane 5, in the block being read, waits for that read
			AtomicReference<short[]> result = new AtomicReference<short[]>();
			AtomicReference<Throwable> error = new AtomicReference<Throwable>();
			Thread wants5 = request(stack, 5, result, error);
			wants5.join(300);
			assertTrue("the request for plane 5 did not wait for the read ahead of 5-8", wants5.isAlive());
			assertEquals("5-8 was read on request beside the read ahead", 1, probe.onRequest.get());
			release(probe, wants5, result, error, 5);
			assertEquals("5-8 was read again", 1, probe.onRequest.get());
			// 1-4 on request, 5-8 ahead, and now 9-12 ahead (from 2 to 5 is scrolling)
			assertTrue("9-12 was not read ahead", probe.aheadEntered.tryAcquire(60, TimeUnit.SECONDS));
			assertEquals(3, stack.getBlockReads());

			// Plane 13, outside it, waits for the read of 9-12 too, then is read on request
			result.set(null);
			Thread wants13 = request(stack, 13, result, error);
			wants13.join(300);
			assertTrue("the request for plane 13 did not wait for the read ahead of 9-12", wants13.isAlive());
			assertEquals("13 was read beside the read ahead", 1, probe.onRequest.get());
			release(probe, wants13, result, error, 13);
			assertEquals(4, stack.getBlockReads());
			assertEquals(2, probe.onRequest.get());

			// Both 9-12 (read ahead) and 13 are held now
			for (int n = 13; n >= 9; n--) assertArrayEquals(expected(false, n), pixels(stack, n));
			assertEquals("planes held were read again", 2, probe.onRequest.get());
			assertEquals("reads that overlapped", 0, probe.overlaps.get());
		}
		finally {
			probe.aheadPermits.release(1000);   // the read behind 9-12, started on the way back, may go
		}
		assertTrue("read-ahead threads still running", readersEnd());
		assertEquals("reads that overlapped", 0, probe.overlaps.get());
	}

	/** With the heap short, nothing is read ahead; every block is still read when asked for. */
	@Test
	public void nothingIsReadAheadWhenTheHeapIsShort() throws Exception {
		for (boolean isZarr : new boolean[] { true, false }) {
			Probe probe = new Probe();
			probe.heapShort = true;
			ParallelVirtualStack stack = isZarr ? probe.stack(zarr()) : probe.stack(tiff());
			stack.setMaxBlockPlanes(2);
			int planes = isZarr ? 7 : TIFF_SLICES;
			for (int z = 1; z <= planes; z++) {
				int n = isZarr ? 1 + 2 * (z - 1) : z;
				assertArrayEquals("plane " + n, expected(isZarr, n), pixels(stack, n));
			}
			assertEquals("reads ahead", 0, probe.ahead.get());
			assertEquals("block reads", (planes + 1) / 2, stack.getBlockReads());
		}
	}

	/** A read ahead that runs out of heap is dropped quietly, and no more are tried. */
	@Test
	public void aReadAheadOutOfMemoryEndsReadingAhead() throws Exception {
		Probe probe = new Probe();
		probe.aheadOutOfMemory = true;
		ParallelVirtualStack stack = probe.stack(tiff());
		stack.setMaxBlockPlanes(2);
		for (int n = 1; n <= TIFF_SLICES; n++)
			assertArrayEquals("plane " + n, expected(false, n), pixels(stack, n));
		for (int n = TIFF_SLICES; n >= 1; n--)
			assertArrayEquals("plane " + n, expected(false, n), pixels(stack, n));
		assertEquals("reads ahead tried", 1, probe.ahead.get());
		assertTrue("read-ahead threads still running", readersEnd());
	}

	/**
	 * Closing an image whose stack is reading ahead leaves no thread behind,
	 * and the stack becomes garbage: the thread does not hold on to it.
	 */
	@Test
	public void noThreadOutlivesTheImage() throws Exception {
		// More slices than the block of 16 read on opening
		String path = new File(tmp.getRoot(), "closed.tif").getPath();
		TiffFixture.write(new File(path), W, H, 40, 1, false);
		System.setProperty("pfv.forceVirtual", "true");
		ImagePlus imp;
		try {
			imp = new PRT(path, false).getImp();
		}
		finally {
			System.clearProperty("pfv.forceVirtual");
		}
		ParallelVirtualStack stack = (ParallelVirtualStack) imp.getStack();
		stack.setMaxBlockPlanes(2);
		// 19-20 and 21-22 read on request, 23-24 ahead
		for (int n = 20; n <= 24; n++) {
			imp.setSlice(n);
			assertArrayEquals("plane " + n, expected(false, n), (short[]) imp.getProcessor().getPixels());
		}
		assertTrue("nothing was read ahead", stack.getBlockReads() >= 4);
		WeakReference<ParallelVirtualStack> ref = new WeakReference<ParallelVirtualStack>(stack);
		stack = null;
		imp.close();
		imp = null;
		assertTrue("read-ahead threads still running", readersEnd());
		for (int i = 0; i < 500 && ref.get() != null; i++) {
			System.gc();
			Thread.sleep(20);
		}
		assertNull("the closed image's stack is still reachable", ref.get());
	}

	/** Without reading ahead the stack reads as it always did: only the blocks asked for, no threads. */
	@Test
	public void readAheadCanBeTurnedOff() throws Exception {
		assertTrue("read-ahead threads still running", readersEnd());
		Probe probe = new Probe();
		ParallelVirtualStack stack = probe.stack(tiff());
		stack.setReadAhead(false);
		stack.setMaxBlockPlanes(2);
		List<Integer> order = new ArrayList<Integer>();
		for (int n = 1; n <= TIFF_SLICES; n++) order.add(n);
		Collections.reverse(order);
		for (int n : order) assertArrayEquals("plane " + n, expected(false, n), pixels(stack, n));
		assertEquals("reads ahead", 0, probe.ahead.get());
		assertEquals("block reads", 7, stack.getBlockReads());
		assertFalse("a read-ahead thread was started", !readersAlive().isEmpty());
	}

	// --- The boxes read, on images described but not stored ---

	/**
	 * A stack of c channels, z slices and t time points of w x w 16-bit
	 * planes whose reads are listed and give planes marked with their number,
	 * in a heap of any size; reads of more than most planes run out of it.
	 */
	private final class Boxes {
		final int w, c, z;
		final List<int[]> boxes = Collections.synchronizedList(new ArrayList<int[]>());   // c0, c1, z0, z1, t0, t1, on request
		final List<WeakReference<Object>> planes = Collections.synchronizedList(new ArrayList<WeakReference<Object>>());
		final ParallelVirtualStack stack;
		volatile int most = Integer.MAX_VALUE, broken = -1;   // the planes that fit in the heap; a plane that cannot be read
		volatile boolean gone = true;   // it is as if its file were gone; else damaged
		volatile int mostAfter = Integer.MAX_VALUE;   // the planes that fit once a damaged one was met
		volatile long pause = 100;
		final Semaphore pauseTaken = new Semaphore(0);   // a permit per thread that has taken the pause

		Boxes(int w, int c, int z, int t, long heap) throws Exception {
			this(w, c, z, t, heap, z);
		}

		Boxes(int w, final int c, final int z, int t, final long heap, int slicesPerChunk) throws Exception {
			this.w = w;
			this.c = c;
			this.z = z;
			File dir = tmp.newFolder();
			ZarrFixture.writeV2ZstdMetadata(dir, new long[] { t, c, z, w, w }, new long[] { 1, 1, slicesPerChunk, w, w }, "{\"_ARRAY_DIMENSIONS\": [\"t\", \"c\", \"z\", \"y\", \"x\"]}");
			final int n = w * w;
			stack = new ParallelVirtualStack(ZarrImage.open(dir), 0, 0, 0, w, w, z) {
				@Override
				protected Object[] readBox(int c0, int c1, int z0, int z1, int t0, int t1, boolean showProgress) {
					boxes.add(new int[] { c0, c1, z0, z1, t0, t1, showProgress ? 1 : 0 });
					Object[] p = new Object[(c1 - c0) * (z1 - z0) * (t1 - t0)];
					if (p.length > most) throw new OutOfMemoryError("test");
					int bc = broken % c, bz = broken / c % z, bt = broken / c / z;
					if (broken >= 0 && bc >= c0 && bc < c1 && bz >= z0 && bz < z1 && bt >= t0 && bt < t1) {
						if (!gone) most = Math.min(most, mostAfter);
						throw gone ? new IllegalStateException("a chunk that cannot be read") : new RuntimeException("a damaged chunk");
					}
					int i = 0;
					for (int ti = t0; ti < t1; ti++)
						for (int zi = z0; zi < z1; zi++)
							for (int ci = c0; ci < c1; ci++) {
								short[] plane = new short[n];
								plane[0] = (short) (ci + c * (zi + z * ti));
								planes.add(new WeakReference<Object>(plane));
								p[i++] = plane;
							}
					return p;
				}

				@Override
				protected long pauseMillis() {
					long taken = pause;
					pauseTaken.release();
					return taken;
				}

				@Override
				protected long maxHeapBytes() {
					return heap;
				}

				@Override
				protected long freeHeapBytes() {
					return Long.MAX_VALUE / 4;
				}
			};
			ask(0, 0, 0);
		}

		void ask(int ci, int zi, int ti) {
			int i = ci + c * (zi + z * ti);
			assertEquals("c" + ci + " z" + zi + " t" + ti, (short) i, pixels(stack, i + 1)[0]);
		}

		/** The boxes read since the last call, as text. */
		String read() {
			StringBuilder s = new StringBuilder();
			synchronized (boxes) {
				for (int[] b : boxes) s.append(b[6] == 1 ? "" : "ahead ").append("c").append(b[0]).append("-").append(b[1] - 1)
					.append(" z").append(b[2]).append("-").append(b[3] - 1).append(" t").append(b[4]).append("-").append(b[5] - 1).append("; ");
				boxes.clear();
			}
			return s.toString();
		}

		int alive() throws InterruptedException {
			int alive = Integer.MAX_VALUE;
			for (int i = 0; i < 5; i++) {
				System.gc();
				Thread.sleep(10);
				int now = 0;
				synchronized (planes) {
					for (WeakReference<Object> p : planes) if (p.get() != null) now++;
				}
				alive = Math.min(alive, now);
			}
			return alive;
		}
	}

	/** The first jump reads a block, as the start of a scroll does; more in a row a plane each, and its block once the user stays. */
	@Test
	public void jumpsInARowReadSinglePlanes() throws Exception {
		Boxes b = new Boxes(4, 1, 256, 1, 1L << 30);
		assertEquals("c0-0 z0-15 t0-0; ", b.read());
		b.ask(0, 100, 0);
		assertEquals("c0-0 z96-111 t0-0; ", b.read());
		b.ask(0, 200, 0);
		assertTrue("read-ahead threads still running", readersEnd());
		assertEquals("c0-0 z200-200 t0-0; ahead c0-0 z192-207 t0-0; ", b.read());
		b.ask(0, 201, 0);   // held; scrolling on reads ahead at once
		assertTrue("read-ahead threads still running", readersEnd());
		assertEquals("ahead c0-0 z208-223 t0-0; ", b.read());

		// With nothing read ahead no block would follow: blocks as before
		b = new Boxes(4, 1, 256, 1, 1L << 30);
		b.stack.setReadAhead(false);
		b.read();
		b.ask(0, 100, 0);
		b.ask(0, 200, 0);
		b.ask(0, 50, 0);
		assertEquals("c0-0 z96-111 t0-0; c0-0 z192-207 t0-0; c0-0 z48-63 t0-0; ", b.read());
	}

	/** One plane of a time point takes its chunks whole: a step in time reads that one, and the runs grow with the travel. */
	@Test
	public void stepsInTimeStartSmall() throws Exception {
		Boxes b = new Boxes(4, 1, 256, 40, 1L << 30);
		b.ask(0, 100, 0);
		b.read();
		b.ask(0, 100, 1);
		assertTrue("read-ahead threads still running", readersEnd());
		assertEquals("c0-0 z100-100 t1-1; ", b.read());
		for (int t = 2; t < 20; t++) {
			b.ask(0, 100, t);
			assertTrue("read-ahead threads still running", readersEnd());
		}
		assertEquals("c0-0 z100-100 t2-3; ahead c0-0 z100-100 t4-7; ahead c0-0 z100-100 t8-15; ahead c0-0 z100-100 t16-31; ahead c0-0 z100-100 t32-39; ", b.read());
	}

	/** However small the heap, no more is kept than the rule says: three blocks, or two of every channel within an eighth of the heap. */
	@Test
	public void keepsWithinItsShareOfTheHeap() throws Exception {
		final int w = 32;
		final long eighth = w * w * 2;   // a heap whose eighth holds one plane, times:
		//            channels, planes in an eighth of the heap, planes kept at most
		for (int[] s : new int[][] { { 3, 1, 3 }, { 3, 2, 6 }, { 2, 4, 12 }, { 3, 24, 48 }, { 40, 24, 48 }, { 7, 100, 100 }, { 4, 1000, 144 }, { 40, 1000, 272 }, { 1, 1000, 48 } }) {
			Boxes b = new Boxes(w, s[0], 64, 2, 8 * eighth * s[1]);
			String what = s[0] + " channels, " + s[1] + " planes in an eighth of the heap: ";
			// One channel with its block read ahead, then all of them
			for (int z = 0; z < 20; z++) b.ask(0, z, 1);
			assertTrue("read-ahead threads still running", readersEnd());
			for (int c = 0; c < s[0]; c++) b.ask(c, 19, 1);
			assertTrue("read-ahead threads still running", readersEnd());
			int first = b.alive();
			for (int c = 0; c < s[0]; c++) b.ask(c, 20, 1);
			first = Math.max(first, b.alive());
			assertTrue(what + first + " planes kept after one channel, then all", first <= s[2] + 1);
			for (int z = 0; z < 64; z++) {
				for (int c = 0; c < s[0]; c++) b.ask(c, z, 0);
				b.ask(0, 0, 0);
				if (z % 21 != 20) continue;
				assertTrue("read-ahead threads still running", readersEnd());
				int alive = b.alive();
				assertTrue(what + alive + " planes kept after slice " + z, alive <= s[2] + 1);   // and plane 1
			}
		}
	}

	/** Planes that take whole regions of the heap (G1's, for arrays of more than half a one) are counted by those. */
	@Test
	public void largePlanesAreCountedAsTheHeapTheyTake() throws Exception {
		int w = (int) Math.sqrt((HeapFit.REGION > 0 ? HeapFit.REGION : 1 << 21) / 4) + 2;   // 16-bit planes of just over half a region
		long need = HeapFit.needed(1, 2L * w * w);
		Boxes b = new Boxes(w, 8, 64, 1, 8 * 64 * need);
		for (int z = 0; z < 24; z++) {
			for (int c = 0; c < 8; c++) b.ask(c, z, 0);
			settled();
		}
		int alive = b.alive();
		assertTrue(alive + " planes kept, of 64 an eighth of the heap takes", alive <= 64 + 1);   // and plane 1
		assertTrue("the channels were not read together: " + b.boxes.size() + " reads", b.boxes.size() < 24);
	}

	/** A plane held is one array however often it is asked for, though two blocks hold it, and keeps the user's changes. */
	@Test
	public void aPlaneHeldTwiceIsOneArray() throws Exception {
		// Read alone after jumps or steps in time, then with the block around it (after a stay, or for the slice beside it)
		int[][][] ways = { { { 60, 0 }, { 120, 0 }, { 200, 0 } }, { { 200, 0 }, { 200, 1 }, { 200, 2 } } };
		for (int[][] way : ways) {
			Boxes b = new Boxes(4, 1, 256, 8, 1L << 30);
			for (int[] zt : way) {
				b.ask(0, zt[0], zt[1]);
				if (zt != way[2]) continue;
				int n = 1 + zt[0] + 256 * zt[1];
				Object shown = b.stack.getPixels(n);
				((short[]) shown)[5] = 77;
				settled();
				b.ask(0, zt[0] + 1, zt[1]);
				settled();
				for (int i = 0; i < 6; i++) {
					assertSame("request " + i + " for the plane", shown, b.stack.getPixels(n));
					settled();
				}
				b.ask(0, zt[0] + 2, zt[1]);
				settled();
				ImagePlus imp = new ImagePlus("held", b.stack);
				for (int i = 0; i < 4; i++) {
					ImagePlus copy = new Duplicator().run(imp, n, n);
					assertEquals("the change in duplicate " + i, 77, ((short[]) copy.getProcessor().getPixels())[5]);
					settled();
				}
			}
		}
	}

	/** HeapFit counts every plane the stack holds, also of a block that shows another's array for its first, until it is dropped. */
	@Test
	public void theHeapHeldIsCountedUntilItIsDropped() throws Exception {
		File dir = tmp.newFolder();
		ZarrFixture.writeV3(dir, new long[] { 1, 1, 128, H, W }, new long[] { 1, 1, 16, H, W }, 'C', new String[] { "t", "c", "z", "y", "x" });
		long before = counted(), block = HeapFit.needed(16, 2 * W * H), plane = HeapFit.needed(1, 2 * W * H);
		ParallelVirtualStack stack = new ParallelVirtualStack(ZarrImage.open(dir), 0, 0, 0, W, H, 128) {
			@Override
			protected long freeHeapBytes() {
				return Long.MAX_VALUE / 4;
			}

			@Override
			protected long pauseMillis() {
				return 60000;   // the block around plane 81 is read when 82 is asked for, not before
			}
		};
		for (int n : new int[] { 1, 41, 81 }) pixels(stack, n);   // the last alone, after two jumps
		stack.setReadAhead(false);
		pixels(stack, 82);
		settled();
		assertEquals("block reads", 4, stack.getBlockReads());
		assertEquals("plane 81 and the block around it", block + plane, counted() - before);
		pixels(stack, 1);
		pixels(stack, 17);
		assertEquals("the two blocks after them", 2 * block, counted() - before);
		assertEquals(128, stack.getSize());
		stack = null;
		assertEquals("dropped", 0, counted() - before);
	}

	/** What HeapFit counts of the plugin's planes, the garbage of this test and those before it collected. */
	private static long counted() throws InterruptedException {
		long counted = Long.MAX_VALUE;
		for (int i = 0; i < 5; i++) {
			System.gc();
			Thread.sleep(10);
			HeapFit.collect();
			counted = Math.min(counted, HeapFit.tracked());
		}
		return counted;
	}

	/** Blocks that do not fit in the heap are halved for good, down to one plane; one plane that does not fit is an error. */
	@Test
	public void requestsOutOfMemoryReadSmallerBlocks() throws Exception {
		for (int most : new int[] { 20, 6, 3, 1 }) {
			Boxes b = new Boxes(4, 3, 64, 1, 1L << 30);
			b.stack.setReadAhead(false);
			b.most = most;
			for (int z = 0; z < 64; z++)
				for (int c = 0; c < 3; c++) b.ask(c, z, 0);
			b.read();
			b.ask(1, 10, 0);
			for (int c = 0; c < 3; c++) b.ask(c, 40, 0);
			assertFalse("nothing was read", b.boxes.isEmpty());
			for (int[] box : b.boxes) assertTrue("a read of more than the " + most + " planes that fit", (box[1] - box[0]) * (box[3] - box[2]) <= most);
			b.most = 0;
			try {
				b.ask(1, 25, 0);
			}
			catch (OutOfMemoryError e) {
				b.most = most;
				b.ask(1, 25, 0);
				continue;
			}
			throw new AssertionError("a plane that does not fit was read");
		}
	}

	/** Taking back a limit of the block's size takes back none that the heap has set since. */
	@Test
	public void aLimitOfTheHeapStays() throws Exception {
		Boxes b = new Boxes(1, 1, 128, 1, 1L << 30);
		b.stack.setReadAhead(false);
		b.stack.setMaxBlockPlanes(4);
		assertEquals(4, planesAt(b, 16));
		b.stack.liftMaxBlockPlanes();
		assertEquals(16, planesAt(b, 32));
		b.most = 8;
		assertEquals(8, planesAt(b, 64));
		b.most = 128;
		b.stack.liftMaxBlockPlanes();
		assertEquals(8, planesAt(b, 96));
	}

	/** How many planes are read at once for the one at z. */
	private static int planesAt(Boxes b, int z) {
		b.boxes.clear();
		b.ask(0, z, 0);
		int[] box = b.boxes.get(b.boxes.size() - 1);
		return box[3] - box[2];
	}

	private static void settled() throws InterruptedException {
		assertTrue("read-ahead threads still running", readersEnd());
	}

	/** Only the channels asked for are read: two of four in one read, two far apart one by one. */
	@Test
	public void onlyTheChannelsAskedForAreRead() throws Exception {
		Boxes b = new Boxes(4, 4, 64, 1, 1L << 30);
		b.read();
		for (int z = 32; z < 64; z++)
			for (int c = 1; c < 3; c++) {
				b.ask(c, z, 0);
				settled();
			}
		assertEquals("c1-1 z32-47 t0-0; c2-2 z32-47 t0-0; ahead c1-2 z48-63 t0-0; ", b.read());

		// From the slice first shown on: channel 0, asked for on opening, is not read ahead with them
		b = new Boxes(4, 4, 64, 1, 1L << 30);
		b.read();
		for (int z = 0; z < 32; z++)
			for (int c = 1; c < 3; c++) {
				b.ask(c, z, 0);
				settled();
			}
		assertEquals("c1-1 z0-15 t0-0; c2-2 z0-15 t0-0; ahead c1-2 z16-31 t0-0; ahead c1-2 z32-47 t0-0; ", b.read());

		b = new Boxes(4, 40, 64, 1, 1L << 30);
		b.read();
		for (int z = 32; z < 64; z++)
			for (int c = 0; c < 40; c += 39) {
				b.ask(c, z, 0);
				settled();
			}
		assertEquals("c0-0 z32-47 t0-0; c39-39 z32-47 t0-0; c0-0 z48-63 t0-0; c39-39 z48-63 t0-0; ", b.read());
	}

	/** Two channels of planes too large to keep two whole blocks of both: a whole block of each, no slice read twice. */
	@Test
	public void twoChannelsOfLargePlanesReadWholeBlocks() throws Exception {
		final int w = 32;
		Boxes b = new Boxes(w, 2, 64, 1, 8L * 24 * w * w * 2);
		for (int z = 0; z < 64; z++)
			for (int c = 0; c < 2; c++) {
				b.ask(c, z, 0);
				settled();
			}
		// Two of four, from the slice first shown on
		Boxes f = new Boxes(w, 4, 64, 1, 8L * 24 * w * w * 2);
		f.read();
		for (int z = 0; z < 64; z++)
			for (int c = 1; c < 3; c++) {
				f.ask(c, z, 0);
				settled();
			}
		assertEquals("reads of two channels of four", 8, f.boxes.size());
		StringBuilder expected = new StringBuilder();
		for (int z = 0; z < 64; z += 16)
			for (int c = 0; c < 2; c++) expected.append("c" + c + "-" + c + " z" + z + "-" + (z + 15) + " t0-0; ");
		assertEquals(expected.toString(), b.read());
	}

	/** Pixels changed in slice 1 go when its block does, as any other slice's, however often it was asked for. */
	@Test
	public void sliceOneIsDroppedLikeTheOthers() throws Exception {
		Boxes b = new Boxes(4, 1, 256, 1, 1L << 30);
		for (int i = 0; i < 4; i++) {
			for (int z = 90; z < 200; z++) b.ask(0, z, 0);
			settled();
			b.ask(0, 0, 0);
		}
		pixels(b.stack, 1)[5] = 77;
		assertEquals("a change was lost at once", 77, pixels(b.stack, 1)[5]);
		for (int z = 90; z < 200; z++) b.ask(0, z, 0);
		settled();
		assertEquals("a change stayed", 0, pixels(b.stack, 1)[5]);
	}

	/** A block that cannot be read ahead is not tried again before a plane of it is asked for. */
	@Test
	public void aBlockThatCannotBeReadIsTriedAheadOnce() throws Exception {
		for (int c : new int[] { 1, 3 }) {
			Boxes b = new Boxes(4, c, 64, 1, 1L << 30);
			b.broken = c * 40;
			for (int z = 0; z < 32; z++)
				for (int ci = 0; ci < c; ci++) {
					b.ask(ci, z, 0);
					settled();
				}
			String all = " c0-" + (c - 1);
			assertEquals((c == 1 ? "c0-0 z0-15 t0-0; " : "c0-0 z0-15 t0-0; c1-1 z0-15 t0-0; c2-2 z0-15 t0-0; ")
				+ "ahead" + all + " z16-31 t0-0; ahead" + all + " z32-47 t0-0; ", b.read());
		}
	}

	/** Channels held already are not read again with the others. */
	@Test
	public void channelsHeldAreNotReadAgain() throws Exception {
		Boxes b = new Boxes(4, 3, 64, 1, 1L << 30);
		for (int z = 0; z < 15; z++) {
			b.ask(0, z, 0);
			settled();
		}
		for (int c = 0; c < 3; c++) b.ask(c, 15, 0);
		settled();
		b.read();
		b.stack.setReadAhead(false);
		b.ask(0, 16, 0);
		assertEquals("", b.read());
		b.ask(1, 16, 0);
		b.ask(2, 16, 0);
		assertEquals("c1-2 z16-31 t0-0; ", b.read());
	}

	/** The block planned around a plane jumped to is not read once the user has moved on. */
	@Test
	public void movingOnCancelsThePlannedRead() throws Exception {
		Boxes b = new Boxes(4, 1, 256, 1, 1L << 30);
		b.pause = 60000;   // longer than readersEnd() waits: the thread ends in time only if it is told to
		b.ask(0, 100, 0);
		b.ask(0, 200, 0);
		assertFalse("nothing was planned", readersAlive().isEmpty());
		assertTrue("the thread never took its pause", b.pauseTaken.tryAcquire(60, TimeUnit.SECONDS));
		b.read();
		b.pause = 0;       // of a read planned from here on
		b.ask(0, 104, 0);   // held
		settled();
		assertFalse("the block around the plane left was read", b.read().contains("z192-207"));
	}

	/** At the last z the first block of the next time point is read ahead, for commands that walk the stack. */
	@Test
	public void walkingReadsOnIntoTheNextTimePoint() throws Exception {
		for (int c : new int[] { 1, 3 }) {
			Boxes b = new Boxes(4, c, 24, 4, 1L << 30);
			for (int t = 0; t < 4; t++)
				for (int z = 0; z < 24; z++)
					for (int ci = 0; ci < c; ci++) {
						b.ask(ci, z, t);
						settled();
					}
			int onRequest = 0;
			for (int[] box : b.boxes) onRequest += box[6];
			assertEquals(c + " channels: reads on request: " + b.read(), c, onRequest);
		}
	}

	/** Two threads asking at once, a composite's walk and a time slider or the same walk elsewhere: the planes of the file, one read at a time. */
	@Test
	public void twoThreadsAtOnce() throws Exception {
		final Probe probe = new Probe();
		final ParallelVirtualStack stack = probe.stack(zarr());
		stack.setMaxBlockPlanes(4);
		final AtomicReference<Throwable> error = new AtomicReference<Throwable>();
		Thread[] threads = new Thread[2];
		for (int i = 0; i < 2; i++) {
			final int who = i;
			threads[i] = new Thread(() -> {
				try {
					for (int round = 0; round < 30; round++)
						for (int k = 1; k <= 28; k++) {
							int n = who == 0 ? k : round % 2 == 0 ? 29 - k : 1 + (k * 14 + k / 2) % 28;
							assertArrayEquals("plane " + n, expected(true, n), pixels(stack, n));
						}
				}
				catch (Throwable e) {
					error.set(e);
				}
			});
			threads[i].start();
		}
		for (Thread t : threads) {
			t.join(120000);
			assertFalse("a request did not end", t.isAlive());
		}
		if (error.get() != null) throw new AssertionError(error.get());
		assertTrue("read-ahead threads still running", readersEnd());
		assertEquals("reads that overlapped", 0, probe.overlaps.get());
	}

	/** The thread of a read ahead that ended without its last lines, as with the heap full: it is forgotten, and no more is read ahead. */
	@Test(timeout = 60000)
	public void aLostReadAheadIsNotWaitedFor() throws Exception {
		for (boolean isZarr : new boolean[] { true, false }) {
			Probe probe = new Probe();
			ParallelVirtualStack stack = isZarr ? probe.stack(zarr()) : probe.stack(tiff());
			stack.setMaxBlockPlanes(2);
			Thread lost = new Thread(() -> { });
			lost.start();
			lost.join();
			java.lang.reflect.Field under = ParallelVirtualStack.class.getDeclaredField("aheadThread");
			under.setAccessible(true);
			under.set(stack, lost);
			for (int n = 1; n <= stack.getSize(); n++)
				assertArrayEquals("plane " + n, expected(isZarr, n), (short[]) stack.getPixels(n));
			assertEquals("reads ahead after one was lost", 0, probe.ahead.get());
		}
	}

	// --- A damaged part of a single file ---

	private static final int SLICES = 40;
	private static final int[] TCZYX = ZarrAxisOrder.roles("tczyx"), ZYX = ZarrAxisOrder.roles("zyx");

	/** (t, c, z, y, x) with a chunk for so many slices. */
	private File chunked(String name, int t, int c, int z, int slices) throws Exception {
		return ZarrFixture.writeV2Zstd(new File(tmp.getRoot(), name), new long[] { t, c, z, H, W }, new long[] { 1, 1, slices, H, W }, "{\"_ARRAY_DIMENSIONS\": [\"t\", \"c\", \"z\", \"y\", \"x\"]}");
	}

	private static void damage(File dir, String chunk) throws Exception {
		File f = new File(dir, chunk);
		assertTrue(chunk, f.isFile());
		Files.write(f.toPath(), new byte[] { 1, 2, 3, 4, 5, 6, 7, 8, 9 });
	}

	/** Asks for the planes in this order: lost ones fail, and each other one is as the file has it. */
	private static void assertLost(String what, ParallelVirtualStack stack, List<Integer> order, IntPredicate lost, IntFunction<short[]> plane) {
		for (int n : order) {
			short[] p;
			try {
				p = pixels(stack, n);
			}
			catch (RuntimeException e) {
				assertTrue(what + ", slice " + n + ": " + e, lost.test(n) && String.valueOf(e.getMessage()).length() > 10);
				continue;
			}
			assertFalse(what + ", slice " + n + " was read", lost.test(n));
			assertArrayEquals(what + ", slice " + n, plane.apply(n), p);
		}
	}

	/** One after another, back, at random, and each of them first. */
	private static void inAnyOrder(String what, int planes, Supplier<ParallelVirtualStack> open, IntPredicate lost, IntFunction<short[]> plane) throws Exception {
		List<Integer> up = new ArrayList<Integer>();
		for (int n = 1; n <= planes; n++) up.add(n);
		List<Integer> down = new ArrayList<Integer>(up), any = new ArrayList<Integer>(up);
		Collections.reverse(down);
		any.addAll(up);
		Collections.shuffle(any, new Random(182));
		for (boolean ahead : new boolean[] { true, false }) {
			String how = what + (ahead ? "" : ", nothing read ahead");
			ParallelVirtualStack stack = open.get();
			stack.setReadAhead(ahead);
			assertLost(how + ", up", stack, up, lost, plane);
			assertLost(how + ", down after it", stack, down, lost, plane);
			for (List<Integer> order : Arrays.asList(down, any)) {
				stack = open.get();
				stack.setReadAhead(ahead);
				assertLost(how + (order == down ? ", down" : ", at random"), stack, order, lost, plane);
			}
		}
		for (int n : up) assertLost(what + ", slice " + n + " first", open.get(), Arrays.asList(n), lost, plane);
		assertTrue(readersEnd());
	}

	/** One damaged part of a single TIFF or Zarr fails the slices it holds, not the others that would have been read with them. */
	@Test
	public void aDamagedPartOfAFileFailsItsOwnSlicesOnly() throws Exception {
		for (int at : new int[] { 1, 25 }) {
			for (int slices : new int[] { 1, 4 }) {
				File dir = chunked("c" + slices + "_" + at + ".zarr", 1, 1, SLICES, slices);
				damage(dir, "0/0/" + (at - 1) / slices + "/0/0");
				ZarrImage zarr = ZarrImage.open(dir);
				inAnyOrder("a Zarr with " + slices + " slices a chunk, slice " + at + " damaged", SLICES, () -> new ParallelVirtualStack(zarr, 0, 0, 0, W, H, SLICES),
					n -> n >= at && n < at + slices, n -> ZarrFixture.plane(new long[] { 1, 1, SLICES, H, W }, TCZYX, 0, n - 1, 0));
			}
			File f = TiffFixture.writeZstd(new File(tmp.getRoot(), "s" + at + ".tif"), W, H, SLICES, 3);
			byte[] b = Files.readAllBytes(f.toPath());
			Arrays.fill(b, FailedStepTest.strip(b, 2 * (at - 1) + 1), FailedStepTest.strip(b, 2 * (at - 1) + 1) + 8, (byte) 7); // (its second strip)
			Files.write(f.toPath(), b);
			TiffImage tiff = TiffImage.open(f.getPath());
			inAnyOrder("a TIFF, slice " + at + " damaged", SLICES, () -> new ParallelVirtualStack(tiff), n -> n == at, n -> TiffFixture.plane(W, H, n - 1, 0));
		}
	}

	/** So with channels and time points, whichever way blocks are read, and in a window of the image. */
	@Test
	public void aDamagedChunkOfAHyperstackFailsItsOwnSlicesOnly() throws Exception {
		final int c = 3, z = 20, t = 5;
		final long[] shape = { t, c, z, H, W };
		File dir = chunked("hyper.zarr", t, c, z, 1);
		damage(dir, "2/1/9/0/0");
		ZarrImage zarr = ZarrImage.open(dir);
		int lost = 1 + 1 + c * (9 + z * 2);
		inAnyOrder("a hyperstack", c * z * t, () -> new ParallelVirtualStack(zarr, 0, 0, 0, W, H, z), n -> n == lost,
			n -> ZarrFixture.plane(shape, TCZYX, (n - 1) % c, (n - 1) / c % z, (n - 1) / (c * z)));
		// Along time, and along z in one channel
		List<Integer> time = new ArrayList<Integer>(), slices = new ArrayList<Integer>();
		for (int s : new int[] { 8, 9, 10 }) for (int k = 0; k < t; k++) for (int ci = 0; ci < c; ci++) time.add(1 + ci + c * (s + z * k));
		for (int s = 0; s < z; s++) slices.add(1 + 1 + c * (s + z * 2));
		for (List<Integer> order : Arrays.asList(time, slices))
			assertLost(order == time ? "along time" : "along z", new ParallelVirtualStack(zarr, 0, 0, 0, W, H, z), order, n -> n == lost,
				n -> ZarrFixture.plane(shape, TCZYX, (n - 1) % c, (n - 1) / c % z, (n - 1) / (c * z)));
		// A window: columns 1 to 4 and rows 2 to 4 of slices 4 to 18
		int its = 1 + 1 + c * (9 - 3 + 15 * 2);
		inAnyOrder("a window", c * 15 * t, () -> new ParallelVirtualStack(zarr, 1, 2, 3, 4, 3, 15), n -> n == its, n -> {
			short[] whole = ZarrFixture.plane(shape, TCZYX, (n - 1) % c, 3 + (n - 1) / c % 15, (n - 1) / (c * 15)), p = new short[12];
			for (int y = 0; y < 3; y++) System.arraycopy(whole, 1 + W * (2 + y), p, 4 * y, 4);
			return p;
		});
	}

	private static String error(ParallelVirtualStack stack, int n) {
		try {
			pixels(stack, n);
		}
		catch (RuntimeException e) {
			return String.valueOf(e.getMessage());
		}
		return "none";
	}

	/** Of several damaged chunks in a block each slice's error names its own. A file that has changed gives none of its slices for the old one's. */
	@Test
	public void aDamagedSliceNamesItsOwnError() throws Exception {
		File dir = chunked("two.zarr", 1, 1, SLICES, 1);
		damage(dir, "0/0/19/0/0");
		damage(dir, "0/0/24/0/0");
		ParallelVirtualStack stack = new ParallelVirtualStack(ZarrImage.open(dir), 0, 0, 0, W, H, SLICES);
		stack.setReadAhead(false);
		for (int n : new int[] { 25, 20, 25 }) {
			String e = error(stack, n), its = "0/0/" + (n - 1) + "/0/0";
			assertTrue(n + ": " + e, e.replace('\\', '/').contains(its));
		}
		assertEquals("none", error(stack, 21));
		File meta = new File(dir, ".zarray");
		String was = new String(Files.readAllBytes(meta.toPath()), "UTF-8"), now = was.replaceFirst("(\"shape\": *\\[1, *1, *)" + SLICES, "$130");
		assertFalse(was, was.equals(now));
		Files.write(meta.toPath(), now.getBytes("UTF-8"));
		String e = error(stack, 22);
		assertTrue(e, e.contains("two.zarr has changed since it was opened"));
	}

	/** What it costs: the block, and the slice alone, which is held then. No read more if the file is gone. */
	@Test
	public void aDamagedBlockCostsOneReadMore() throws Exception {
		Boxes b = new Boxes(4, 1, 64, 1, 1L << 30, 1);
		b.stack.setReadAhead(false);
		b.broken = 20;
		b.read();
		assertEquals("a chunk that cannot be read", error(b.stack, 19));
		assertEquals("gone", "c0-0 z16-31 t0-0; ", b.read());
		b.gone = false;
		b.ask(0, 18, 0);
		b.ask(0, 19, 0);
		assertEquals("damaged", "c0-0 z16-31 t0-0; c0-0 z18-18 t0-0; c0-0 z16-31 t0-0; c0-0 z19-19 t0-0; ", b.read());
		assertEquals("a damaged chunk", error(b.stack, 21));
		assertEquals("the damaged one", "c0-0 z16-31 t0-0; c0-0 z20-20 t0-0; ", b.read());
		for (int z : new int[] { 18, 19, 18 }) b.ask(0, z, 0);
		assertEquals("held", "", b.read());
		b.ask(0, 32, 0);
		b.ask(0, 47, 0);
		assertEquals("the next block", "c0-0 z32-47 t0-0; ", b.read());

		b = new Boxes(4, 2, 64, 1, 1L << 30, 1);
		b.stack.setReadAhead(false);
		for (int z = 0; z < 16; z++) for (int c = 0; c < 2; c++) b.ask(c, z, 0);
		b.broken = 2 * 20;
		b.gone = false;
		b.read();
		b.ask(0, 16, 0);
		assertEquals("two channels", "c0-1 z16-31 t0-0; c0-0 z16-31 t0-0; c0-0 z16-16 t0-0; ", b.read());
		b.ask(1, 16, 0);
		assertEquals("the good one", "c0-1 z16-31 t0-0; c1-1 z16-31 t0-0; ", b.read());
		b.ask(1, 17, 0);
		assertEquals("its block is held", "", b.read());
	}

	/** The part of a chunk read again is all that the block has of it: not one slice alone, and no less where the memory is short. */
	@Test
	public void aChunksPartIsReadWholeOrNotAtAll() throws Exception {
		Boxes b = new Boxes(4, 1, 64, 1, 1L << 30, 17);
		b.stack.setReadAhead(false);
		b.broken = 40;
		b.gone = false;
		b.read();
		b.ask(0, 32, 0);
		assertEquals("two slices of a chunk", "c0-0 z32-47 t0-0; c0-0 z32-33 t0-0; ", b.read());
		b.broken = 20;
		assertEquals("a damaged chunk", error(b.stack, 17));
		assertEquals("one slice of a chunk", "c0-0 z16-31 t0-0; ", b.read());

		b = new Boxes(4, 1, 64, 1, 1L << 30, 10);
		b.stack.setReadAhead(false);
		b.broken = 25;
		b.gone = false;
		b.mostAfter = 2;
		b.read();
		try {
			pixels(b.stack, 18);
			fail("a smaller part of the chunk was read");
		}
		catch (OutOfMemoryError e) {
			assertEquals("test", e.getMessage());
		}
		assertEquals("no memory for the chunk's part", "c0-0 z16-31 t0-0; c0-0 z16-19 t0-0; ", b.read());
	}

	/** A stack whose blocks can be read as they are. */
	private static final class Blocks extends ParallelVirtualStack {
		Blocks(ZarrImage zarr, int from, int w, int h, int z) {
			super(zarr, 0, 0, from, w, h, z);
			setReadAhead(false);
		}

		boolean fails(int z0, int z1) {
			try {
				readBox(0, 1, z0, z1, 0, 1, false);
				return false;
			}
			catch (RuntimeException e) {
				return true;
			}
		}
	}

	/**
	 * A slice whose block cannot be read comes right or not at all, also where it is the only one of its
	 * chunk in the block: of chunks of 1 MB or more a slice alone is decompressed in other pieces than
	 * several, and does not see the damage beside it.
	 */
	@Test
	public void aSliceAloneInItsBlockIsNotReadPastItsChunksDamage() throws Exception {
		final int w = 160, h = 64;
		// Slices a chunk, the image's, where the stack begins, the damaged chunk
		for (int[] c : new int[][] { { 55, 400, 0, 6 }, { 64, 112, 15, 0 } }) {
			final int k = c[0], from = c[2], z = c[1] - from, last = (c[3] + 1) * k - 1 - from;
			assertEquals("the chunk's last slice begins a block", 0, last % 16);
			Random r = new Random(5);
			short[][] planes = new short[c[1]][w * h];
			for (int s = 0; s < planes.length; s++) for (int i = 0; i < w * h; i++) planes[s][i] = (short) (9 * (60 + (int) (30 * Math.sin(i % w / 17.0 + s)) + r.nextInt(12)));
			File dir = new File(tmp.getRoot(), "alone" + k + ".zarr"), chunk = new File(dir, "0/0/" + c[3]);
			new ParallelWriteNative().parallelWriteZarrArray(dir.getPath(), planes, new long[] { h, w, c[1] }, new long[] { h, w, k }, new long[] { w, 1, (long) w * h }, "zstd", 16);
			ZarrImage zarr = ZarrImage.open(dir);
			byte[] was = Files.readAllBytes(chunk.toPath());
			int failed = 0;
			for (int t = 0; t < 40; t++) {
				byte[] b = was.clone();
				Arrays.fill(b, (int) (was.length * (0.85 + 0.00375 * t)), b.length, (byte) 0);
				Files.write(chunk.toPath(), b);
				String what = k + " slices a chunk, zeros from place " + t + " on, slice ";
				Blocks stack = new Blocks(zarr, from, w, h, z);
				for (int n = last - 15; n <= last + 16; n++) {
					short[] p;
					try {
						p = pixels(stack, n);
					}
					catch (RuntimeException e) {
						if (n == last + 1) failed++;
						continue;
					}
					int block = (n - 1) / 16 * 16;
					if (!Arrays.equals(planes[from + n - 1], p)) assertFalse(what + n + " is wrong without an error", stack.fails(block, Math.min(z, block + 16)));
				}
			}
			assertTrue(k + " slices a chunk: its last slice failed " + failed + " times", failed > 0);
		}
	}

	/** A chunk that has lost its end (zeros there, as an interrupted copy leaves it) fails all its slices: one read alone would come as zeros, without an error. */
	@Test
	public void noSliceOfAChunkWithoutItsEndComesWithoutAnError() throws Exception {
		final int w = 256, h = 200, z = 40;
		Random r = new Random(182);
		short[][] planes = new short[z][w * h];
		for (short[] p : planes) for (int i = 0; i < p.length; i++) p[i] = (short) (1000 + i % w + r.nextInt(30));
		for (int slices : new int[] { 4, 10, 16 }) {
			File dir = new File(tmp.getRoot(), "end" + slices + ".zarr");
			new ParallelWriteNative().parallelWriteZarrArray(dir.getPath(), planes, new long[] { h, w, z }, new long[] { h, w, slices }, new long[] { w, 1, (long) w * h }, "zstd", 16);
			int k = 24 / slices;
			File chunk = new File(dir, "0/0/" + k);
			byte[] b = Files.readAllBytes(chunk.toPath());
			Arrays.fill(b, b.length / 2, b.length, (byte) 0);
			Files.write(chunk.toPath(), b);
			ZarrImage zarr = ZarrImage.open(dir);
			inAnyOrder(slices + " slices a chunk", z, () -> new ParallelVirtualStack(zarr, 0, 0, 0, w, h, z), n -> (n - 1) / slices == k, n -> planes[n - 1]);
			// (a window that begins within a chunk: where its 17th slice is the last of the chunk before, it is alone in its block, and fails too)
			inAnyOrder(slices + " slices a chunk, a window", z - 3, () -> new ParallelVirtualStack(zarr, 0, 0, 3, w, h, z - 3), n -> (n + 2) / slices == k || n == 17 && 19 / slices != 20 / slices, n -> planes[n + 2]);
		}
	}
}
