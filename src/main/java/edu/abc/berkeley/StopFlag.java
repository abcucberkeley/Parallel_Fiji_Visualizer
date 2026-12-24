package edu.abc.berkeley;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.function.Supplier;

/**
 * Ends a read of an image that nobody wants any more (it was closed while it
 * was read, see Opening), from another thread. The natives look at it between
 * the pieces they read an image in: 1 MiB of an ImageJ stack, a slab of
 * another TIFF, a batch of chunks of a Zarr. A read that ends so throws. Reads
 * of threads that are not in {@link #during} have none, and cannot be stopped.
 * <p>
 * It also says which planes a read leaves out, as somebody else has them
 * already ({@link Taker}).
 * <p>
 * The flag is an int in a direct buffer, and a second one says whether there is
 * a taker. The natives ask for the calling thread's when a read begins, and
 * hold the buffer until it returns: so nothing has to be freed, and it can be
 * raised at any time, also when the read is long over.
 */
final class StopFlag {
	private static final ThreadLocal<StopFlag> CURRENT = new ThreadLocal<StopFlag>();

	/** Has some of a read's planes from elsewhere while the read goes on. By any thread. */
	interface Taker {
		/** The array of the read's planes, before they are allocated, and once they all are. */
		void planes(Object[] planes, boolean allocated);

		/** Whether the read is to leave out plane i (0-based): its place in the array is null, or will be. */
		boolean has(int i);
	}

	private final ByteBuffer flag = ByteBuffer.allocateDirect(8).order(ByteOrder.nativeOrder());
	private final Taker taker;
	private volatile boolean raised;

	StopFlag() {
		this(null);
	}

	/** Of a read whose planes taker (or nobody: null) takes: the natives leave out those whose places are null, else an error. */
	StopFlag(Taker taker) {
		this.taker = taker;
		flag.putInt(4, taker == null ? 0 : 1);
	}

	/** Tells the taker the array of the planes that are allocated for the read (see {@link HeapFit#planes}). */
	void planes(Object[] planes, boolean allocated) {
		if (taker != null) taker.planes(planes, allocated);
	}

	boolean leavesOut(int i) {
		return taker != null && taker.has(i);
	}

	/** Has the read end soon (again: nothing). It is not waited for. */
	void raise() {
		if (raised) return;
		raised = true;
		ParallelReadNative.raiseStopFlag(flag);
	}

	boolean isRaised() {
		return raised;
	}

	/** For tests: the natives find it raised when they look at it for the nth time from now on. */
	void raiseAtForTests(int look) {
		flag.putInt(0, -look);
	}

	/** For tests: of the looks {@link #raiseAtForTests} set, those not made yet. */
	int looksLeftForTests() {
		return -flag.getInt(0);
	}

	/** What read gives; its reads on this thread, and the allocation of their planes, end when this is raised. */
	<T> T during(Supplier<T> read) {
		CURRENT.set(this);
		try {
			return read.get();
		}
		finally {
			CURRENT.remove();
		}
	}

	/** The calling thread's, or null. */
	static StopFlag current() {
		return CURRENT.get();
	}

	/** The calling thread's flag, or null: asked for by the natives (see stop_flag.h). */
	private static ByteBuffer currentFlag() {
		StopFlag s = CURRENT.get();
		return s == null ? null : s.flag;
	}
}
