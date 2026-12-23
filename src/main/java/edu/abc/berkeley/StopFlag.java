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
 * The flag is an int in a direct buffer. The natives ask for the calling
 * thread's when a read begins, and hold the buffer until it returns: so
 * nothing has to be freed, and it can be raised at any time, also when the
 * read is long over.
 */
final class StopFlag {
	private static final ThreadLocal<StopFlag> CURRENT = new ThreadLocal<StopFlag>();

	private final ByteBuffer flag = ByteBuffer.allocateDirect(4).order(ByteOrder.nativeOrder());
	private volatile boolean raised;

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
