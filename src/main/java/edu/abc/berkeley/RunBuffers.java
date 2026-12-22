package edu.abc.berkeley;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

import edu.abc.berkeley.ParallelWriteNative.PlaneBuffer;

/**
 * The runs of planes of a TIFF save: each is filled from the image, then written.
 * With one buffer, one after the other. With two (a virtual stack's save, a
 * third or more of which is reading), a run is filled while the one before it
 * is written: the calling thread, which alone uses the image, fills, and one
 * thread that lives as long as the save writes, one run at a time and in
 * order. A save fails as with one buffer: with the first failure in the order
 * of the runs, a run's filling before its writing, and never with a write
 * still under way.
 */
final class RunBuffers implements AutoCloseable {

	/** Planes of a run */
	final int planes;
	private final PlaneBuffer[] buffers;
	private int filled = 0;
	private Thread writer;
	/** The save's thread, which started the writer */
	private Thread saver;
	// (guarded by this object's lock)
	private Runnable writing;      // the write under way or about to be, or null
	private Throwable failure;     // of a write, until thrown
	private boolean closing = false;

	private RunBuffers(int planes, PlaneBuffer... buffers) {
		this.planes = planes;
		this.buffers = buffers;
	}

	/**
	 * Buffers for runs of planes planes, or of fewer when there is not that much
	 * native memory; two with overlap, if there is the memory for a second as
	 * large.
	 */
	static RunBuffers allocate(long planeElems, int bits, int planes, boolean overlap) {
		PlaneBuffer first = PlaneBuffer.allocate(planeElems, bits, planes, 1);
		if (!overlap || first.planes < planes) return new RunBuffers(first.planes, first);
		PlaneBuffer second = null;
		boolean done = false;
		try {
			second = PlaneBuffer.allocate(planeElems, bits, planes, 1);
			done = true;
		}
		catch (RuntimeException e) {
			// not enough native memory: one will do
			done = true;
		}
		finally {
			if (!done) first.close();
		}
		if (second != null && second.planes == first.planes) {
			overlapped++;
			return new RunBuffers(first.planes, first, second);
		}
		if (second != null) second.close();
		return new RunBuffers(first.planes, first);
	}

	/** For tests: what roomFor takes for the free memory, or null for the system's. */
	static volatile LongSupplier availableForTests;
	/** For tests: at so many writes the writing thread ends without a word. */
	static final AtomicInteger losesWritersForTests = new AtomicInteger();
	/** How long a wait of one thread for the other lasts, in ms, before it looks whether that one is alive. */
	private static final long LOOK_MILLIS = 500;

	/** For tests: the saves that had two buffers. */
	static volatile int overlapped;

	/**
	 * Whether bytes of native memory are free beyond doubt: beside all that
	 * Java's heap may still grow by, and 1 GB for the rest of the system.
	 */
	static boolean roomFor(long bytes) {
		LongSupplier test = availableForTests;
		if (test != null) return test.getAsLong() >= bytes;
		Runtime r = Runtime.getRuntime();
		return TiffReadAhead.available() >= bytes + (r.maxMemory() - r.totalMemory()) + (1L << 30);
	}

	/** Fills the next run with fill, on this thread, and has it written with write. */
	void next(Consumer<PlaneBuffer> fill, Consumer<PlaneBuffer> write) {
		final PlaneBuffer buffer = buffers[filled % buffers.length];
		if (buffers.length == 1) {
			fill.accept(buffer);
			write.accept(buffer);
			return;
		}
		try {
			fill.accept(buffer);
		}
		catch (RuntimeException | Error e) {
			// (the run before comes first: its failure, if it has one)
			finish();
			throw e;
		}
		finish();
		filled++;
		if (writer == null && !startWriter()) {
			write.accept(buffer);
			return;
		}
		synchronized (this) {
			writing = () -> write.accept(buffer);
			notifyAll();
		}
	}

	/** Whether the writing thread started; without one, the runs are written on the save's own. */
	private boolean startWriter() {
		Thread t = new Thread(this::work, "PFV save writer");
		t.setDaemon(true);
		saver = Thread.currentThread();
		try {
			t.start();
		}
		catch (OutOfMemoryError e) {
			return false;
		}
		writer = t;
		return true;
	}

	private void work() {
		while (true) {
			Runnable write;
			synchronized (this) {
				while (writing == null && !closing) {
					if (!saver.isAlive()) return;
					try {
						wait(LOOK_MILLIS);
					}
					catch (InterruptedException e) {
						// (nothing interrupts it: only the save ends it)
					}
				}
				if (writing == null) return;
				write = writing;
			}
			if (losesWritersForTests.get() > 0 && losesWritersForTests.getAndDecrement() > 0) return;
			Throwable failed = null;
			try {
				write.run();
			}
			catch (Throwable e) {
				failed = e;
			}
			synchronized (this) {
				writing = null;
				failure = failed;
				notifyAll();
			}
		}
	}

	/** Waits for the write under way, if any (also when interrupted, as a write in this thread would go on), and throws its failure. */
	void finish() {
		Throwable failed;
		synchronized (this) {
			awaitWrite();
			failed = failure;
			failure = null;
		}
		if (failed instanceof Error) throw (Error) failed;
		if (failed != null) throw (RuntimeException) failed;
	}

	/**
	 * Until no write is under way. With the heap full Java can end the writing
	 * thread without its last lines ("failed reallocation of scalar replaced
	 * objects"): a write it leaves behind has failed.
	 */
	private void awaitWrite() {
		boolean interrupted = false;
		while (writing != null) {
			if (!writer.isAlive()) {
				writing = null;
				failure = new IllegalStateException("The thread that writes the image ended early (Fiji's memory may have run short)");
				break;
			}
			try {
				wait(LOOK_MILLIS);
			}
			catch (InterruptedException e) {
				interrupted = true;
			}
		}
		if (interrupted) Thread.currentThread().interrupt();
	}

	/** Waits for the write under way, ends the writing thread and frees the buffers. */
	@Override
	public void close() {
		synchronized (this) {
			awaitWrite();
			closing = true;
			notifyAll();
		}
		boolean interrupted = false;
		while (writer != null && writer.isAlive()) {
			try {
				writer.join();
			}
			catch (InterruptedException e) {
				interrupted = true;
			}
		}
		if (interrupted) Thread.currentThread().interrupt();
		for (PlaneBuffer b : buffers) b.close();
	}
}
