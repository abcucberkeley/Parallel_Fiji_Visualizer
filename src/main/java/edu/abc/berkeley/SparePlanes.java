package edu.abc.berkeley;

import java.awt.Color;
import java.awt.Rectangle;
import java.lang.ref.SoftReference;
import java.lang.reflect.Array;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.UnaryOperator;

import ij.ImageStack;
import ij.process.ImageProcessor;
import ij.process.LUT;

/**
 * Arrays for the copies of whole planes, made ahead. ImageJ's Duplicate copies
 * an image plane by plane, getProcessor(i).crop(), and most of that time is
 * the heap's new memory, which its one thread is the first to touch. So once a
 * thread has copied several planes in a row, several cores make the arrays of
 * the next ones, no more than the stack has planes left. Only the arrays: a
 * plane's pixels are copied when it is asked for, so that no copy is out of
 * date.
 * <p>
 * They must not cost anyone else the heap. They are few, in all threads
 * together, and fewer or none when it is tight (HeapFit.spareLimit, spare);
 * HeapFit counts them, and has them dropped before it says that something does
 * not fit; they are held softly, so that the JVM frees them before it lets any
 * allocation fail; and they are dropped once their thread has copied no plane
 * for a second.
 */
final class SparePlanes {
	/** The copy in a row, and the bytes copied in it (settable for tests), from which on arrays are made ahead: before, ImageJ copies. For less it takes longer to have other cores come. */
	static final int FIRST = 4;
	static volatile long firstBytes = 8 << 20;
	/** The most arrays made at once. */
	static final int MOST = 16;

	/** The time without a copy that ends a row (settable for tests) */
	static volatile long pause = 1_000_000_000L;
	/** Whether the copies are those of this ImageJ (see prepare) */
	static volatile boolean checked;
	/** For tests: the arrays made ahead so far (guarded by ROWS) */
	static int madeForTests;

	/** One thread's copies, one after the other, of planes of one type and size. Guarded by ROWS, but for what only its thread uses. */
	private static final class Row {
		Class<?> type;
		int length, copies;
		long last;
		/** The arrays not used yet: the first left of these. */
		SoftReference<Object[]> spares;
		int left;
		/** drops, when the row began. */
		int since;

		void drop() {
			spares = null;
			left = copies = 0;
		}
	}

	private static final ThreadLocal<Row> ROW = new ThreadLocal<Row>();
	/** The rows that have, or lately had, arrays made ahead. */
	private static final List<Row> ROWS = new ArrayList<Row>();
	/** Counts the calls of drop(): what is being made meanwhile is not kept. */
	private static volatile int drops;
	/** The heap for the arrays being made. Guarded by ROWS. */
	private static long making;
	/** Drops the arrays of rows that have ended; null when there are none. Guarded by ROWS. */
	private static Thread watcher;

	private SparePlanes() { }

	/** An array for the copy of ip's plane, pixels, to be filled whole; null when ImageJ is to copy it. after: the planes its stack has after it. */
	static Object next(ImageProcessor ip, Object pixels, int after) {
		if (!checked || pixels == null) return null;
		int n = ip.getWidth() * ip.getHeight();
		Rectangle roi = ip.getRoi();
		if (roi.x != 0 || roi.y != 0 || roi.width != ip.getWidth() || roi.height != ip.getHeight() || ip.getMask() != null) return null;
		Row row = ROW.get();
		if (row == null) ROW.set(row = new Row());
		int want;
		synchronized (ROWS) {
			long now = System.nanoTime();
			if (row.type != pixels.getClass() || row.length != n || row.since != drops || now - row.last >= pause) row.drop();
			row.since = drops;
			row.type = pixels.getClass();
			row.length = n;
			row.last = now;
			row.copies++;
			if (row.left > 0) {
				Object[] spares = row.spares.get();
				if (spares != null) {
					Object a = spares[--row.left];
					spares[row.left] = null;
					return a;
				}
				// The heap ran short: ImageJ's copies for a while
				row.drop();
			}
			if (row.copies < FIRST || row.copies * bytes(pixels.getClass().getComponentType(), n) < firstBytes) return null;
			// (no more than were copied so far, as the copies may end before the stack does)
			want = Math.min(Math.min(MOST, row.copies), after + 1);
		}
		return want < 2 || FastDrawing.cores < 2 ? null : make(row, pixels.getClass().getComponentType(), n, want);
	}

	/** Makes up to want arrays, keeps them for row but for one, and returns that; null when the heap is too tight. */
	private static Object make(Row row, final Class<?> type, final int n, int want) {
		final long each = HeapFit.needed(1, bytes(type, n));
		final int fits = HeapFit.spare(want, bytes(type, n)), count, before;
		synchronized (ROWS) {
			// (of all threads' arrays together)
			count = (int) Math.min(fits, (HeapFit.spareLimit - heap() - making) / each);
			if (count < 2) return null;
			before = drops;
			making += count * each;
		}
		try {
			final Object[] made = new Object[count];
			final AtomicInteger next = new AtomicInteger();
			HeapFit.fromAllCores(Math.min(FastDrawing.cores, count), () -> {
				for (int k; (k = next.getAndIncrement()) < count && drops == before;) made[k] = Array.newInstance(type, n);
			}, () -> next.set(count));
			// (fewer when they were dropped meanwhile, or when Java ended a core's work without a word: see HeapFit)
			int left = 0;
			for (int k = 0; k < count; k++) {
				Object a = made[k];
				made[k] = null;
				if (a != null) made[left++] = a;
			}
			if (left == 0) return null;
			Object a = made[--left];
			made[left] = null;
			SoftReference<Object[]> spares = new SoftReference<Object[]>(made);
			synchronized (ROWS) {
				madeForTests += left + 1;
				if (left > 0 && drops == before && watched(row)) {
					row.spares = spares;
					row.left = left;
				}
			}
			return a;
		}
		catch (OutOfMemoryError e) {
			return null; // ImageJ's copy needs one array only
		}
		finally {
			synchronized (ROWS) {
				// (drop() has done it otherwise, also for a thread that Java ended without this: see HeapFit)
				if (drops == before) making -= count * each;
			}
		}
	}

	private static long bytes(Class<?> type, int n) {
		return (long) n * (type == byte.class ? 1 : type == short.class ? 2 : 4);
	}

	/** Copies all of a plane. */
	static void copy(final Object from, final Object to) {
		int n = Array.getLength(to);
		// (a core for every MB: fewer pixels are copied before another core has come)
		long mb = bytes(to.getClass().getComponentType(), n) >> 20;
		FastDrawing.pieces((int) Math.max(1, Math.min(FastDrawing.cores, mb)), n, (a, b) -> System.arraycopy(from, a, to, a, b - a));
	}

	// --- The heap ---

	/** The heap that the arrays not used yet take. */
	static long heap() {
		synchronized (ROWS) {
			long sum = 0;
			// (no iterators here and below: the heap may be full)
			for (int i = 0; i < ROWS.size(); i++) {
				Row r = ROWS.get(i);
				if (r.left > 0 && r.spares.get() != null) sum += HeapFit.needed(r.left, bytes(r.type.getComponentType(), r.length));
			}
			return sum;
		}
	}

	/** Drops every array not used yet. */
	static void drop() {
		synchronized (ROWS) {
			drops++;
			making = 0;
			for (int i = 0; i < ROWS.size(); i++) ROWS.get(i).drop();
			ROWS.clear();
			ROWS.notifyAll();
		}
	}

	/** Has the watcher look after row; false when there is no thread to be had. ROWS held. */
	private static boolean watched(Row row) {
		if (!ROWS.contains(row)) ROWS.add(row);
		// (with the heap full, Java can end a thread without its finally: it is asked)
		if (watcher != null && watcher.isAlive()) return true;
		Thread t = new Thread(SparePlanes::watch, "PFV spare planes");
		t.setDaemon(true);
		try {
			t.start();
		}
		catch (OutOfMemoryError e) {
			ROWS.remove(row);
			row.drop(); // (ImageJ's copies for a while)
			return false;
		}
		watcher = t;
		return true;
	}

	private static void watch() {
		synchronized (ROWS) {
			try {
				while (!ROWS.isEmpty()) {
					long wait = pause, now = System.nanoTime();
					for (int i = ROWS.size() - 1; i >= 0; i--) {
						Row r = ROWS.get(i);
						long left = r.last + pause - now;
						if (left <= 0) {
							r.drop();
							ROWS.remove(i);
						}
						else wait = Math.min(wait, left);
					}
					if (!ROWS.isEmpty()) ROWS.wait(wait / 1_000_000 + 1);
				}
			}
			catch (InterruptedException e) {
				// (nobody does; the next array made ahead starts another)
			}
			finally {
				watcher = null;
			}
		}
	}

	// --- Whether this ImageJ copies like that ---

	/** Compares copies made here with ImageJ's crop(): with another ImageJ that keeps more, or less, in a copy, it copies every plane itself. */
	static void prepare() {
		prepare(ip -> FastDrawing.copy(ip, Array.newInstance(ip.getPixels().getClass().getComponentType(), ip.getPixelCount())));
	}

	/** The same with the copies that copy makes (another for tests). */
	static void prepare(UnaryOperator<ImageProcessor> copy) {
		try {
			checked = copiesLikeImageJ(copy);
		}
		catch (Throwable e) {
			checked = false;
		}
	}

	private static boolean copiesLikeImageJ(UnaryOperator<ImageProcessor> copy) {
		int w = 24, h = 16;
		for (int bits = 8; bits <= 32; bits *= 2) for (int blank = 0; blank < 2; blank++) {
			Object p = bits == 8 ? new byte[w * h] : bits == 16 ? new short[w * h] : (Object) new float[w * h];
			if (blank == 0) fill(p);
			ImageStack a = new ImageStack(w, h, null), b = new FastPlanes.Stack(w, h, null, true);
			a.addSlice(null, p);
			b.addSlice(null, p);
			ImageProcessor x = a.getProcessor(1), y = b.getProcessor(1);
			if (blank == 1) {
				// (drawn into once its display range is known)
				x.getMin();
				y.getMin();
				fill(p);
			}
			for (int step = 0; step < 4; step++) {
				for (ImageProcessor ip : new ImageProcessor[] { x, y }) {
					if (step == 1) {
						ip.setColorModel(LUT.createLutFromColor(Color.orange));
						ip.setInterpolationMethod(ImageProcessor.BICUBIC);
						ip.setLineWidth(3);
						ip.setSliceNumber(5);
						ip.setCalibrationTable(new float[bits == 8 ? 256 : 65536]);
						ip.setValue(9);
						ip.snapshot();
					}
					else if (step == 2) ip.setMinAndMax(10, 70);
					else if (step == 3) ip.setThreshold(20, 50, ImageProcessor.RED_LUT);
				}
				ImageProcessor u = x.crop(), v = copy.apply(y);
				if (u.getClass() != v.getClass() || !FastDrawing.same(u, v) || !FastDrawing.same(x, y)) return false;
			}
		}
		return true;
	}

	private static void fill(Object p) {
		for (int i = 0; i < Array.getLength(p); i++) Array.setByte(p, i, (byte) (i % 101));
	}
}
