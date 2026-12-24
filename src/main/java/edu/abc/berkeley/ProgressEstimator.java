package edu.abc.berkeley;

import java.util.function.DoubleSupplier;
import java.util.function.Supplier;

import javax.swing.Timer;

import ij.IJ;
import ij.Prefs;

/**
 * Drives the ImageJ progress bar for an operation whose true progress is not
 * observable. The duration is estimated from the operation size, the machine's
 * throughput learned from previous runs (persisted in the ImageJ preferences),
 * and how much of the machine the operation can actually use: an image with
 * fewer slices/chunks than cores runs at a proportionally lower rate.
 * Observed rates are normalized back to full parallelism before learning, so
 * small and large images calibrate the same number. The estimate can be raised
 * by a real observation when one is available (e.g. counting the chunk files a
 * zarr write has produced so far).
 * <p>
 * The estimate is displayed on an easing curve that approaches 95% and only
 * reaches 100% when {@link #finish()} is called, so the bar may pace wrongly
 * but it never claims completion early. The worker thread is never observed or
 * blocked: a Swing timer reads the clock ten times a second, so the estimator
 * cannot affect read/write speed.
 */
public final class ProgressEstimator {

	private static final int TICK_MS = 100;
	/** Widest status text that still leaves room for the progress bar beside it. */
	private static final int MAX_STATUS_CHARS = 40;
	private static final double CAP = 0.95;
	/** Chosen so the bar reaches ~85% when exactly the estimated time has elapsed. */
	private static final double EASE = 2.25;
	/** Fixed per-operation cost (dialogs, JNI, file open, thread spin-up). */
	private static final double OVERHEAD_SECONDS = 0.2;
	private static final int CORES = Runtime.getRuntime().availableProcessors();
	/** First-run default scales with the machine; learned rates replace it quickly. */
	private static final double DEFAULT_MBPS = Math.min(2000.0, Math.max(100.0, 20.0 * CORES));
	private static final double EWMA_WEIGHT = 0.3;

	// --- Batch context: a folder of files opened one after another -----------
	// The folder opener declares the batch; every estimator started inside it
	// ends its status with "i/N" and maps its own progress onto the slice of
	// the bar that belongs to file i, so the bar spans the whole folder.
	private static int batchTotal = 0;
	private static int batchIndex = 0;

	/** Begin a batch of {@code total} operations. */
	public static synchronized void beginBatch(final int total) {
		batchTotal = Math.max(0, total);
		batchIndex = 0;
	}

	/** About to start item {@code index} (1-based) of the batch. */
	public static synchronized void batchItem(final int index) {
		batchIndex = index;
		if (batchTotal > 0) {
			IJ.showStatus("!" + index + "/" + batchTotal);
			IJ.showProgress((index - 1) / (double) batchTotal);
		}
	}

	/** The batch is over: hide the bar and release the status line. */
	public static synchronized void endBatch() {
		batchTotal = 0;
		batchIndex = 0;
		IJ.showProgress(1.0);
		IJ.showStatus("");
	}

	// Files a folder's opener reads ahead on other threads show no progress of
	// their own: the bar counts the files as the opener takes them (batchItem)
	private static final ThreadLocal<Boolean> QUIET = ThreadLocal.withInitial(() -> Boolean.FALSE);

	/** From now on, operations on the calling thread show no progress. */
	static void quietInThisThread() {
		QUIET.set(Boolean.TRUE);
	}

	/** What work gives, whose operations show no progress. */
	static <T> T quietly(Supplier<T> work) {
		boolean before = QUIET.get();
		QUIET.set(Boolean.TRUE);
		try {
			return work.get();
		}
		finally {
			QUIET.set(before);
		}
	}

	/** Whether operations on the calling thread show no progress: a folder's reader threads. */
	static boolean isQuietThread() {
		return QUIET.get();
	}

	/** An image whose planes are read behind its first one (see Opening): it says in more places how far that is. */
	interface Follower {
		/** The operation begins. */
		void begins(ProgressEstimator operation);

		/** The operation is at progress (0-1): what the status line is to say in place of the operation's text, or null. On the event thread, ten times a second. */
		String at(double progress);
	}

	private static final ThreadLocal<Follower> FOLLOWER = new ThreadLocal<Follower>();
	/** The operation whose follower has the status line, which the others then leave alone. */
	private static volatile ProgressEstimator speaks;

	/** What work gives, whose operations follower follows. */
	static <T> T followed(Follower follower, Supplier<T> work) {
		FOLLOWER.set(follower);
		try {
			return work.get();
		}
		finally {
			FOLLOWER.remove();
		}
	}

	/** What operations on a quiet thread get: an estimator that shows nothing. */
	private static final ProgressEstimator SILENT = new ProgressEstimator();

	private static synchronized boolean inBatch() {
		return batchTotal > 0;
	}

	private static synchronized String batchSuffix() {
		return batchTotal > 0 ? " " + batchIndex + "/" + batchTotal : "";
	}

	/** An operation's own progress (0-1) placed on the batch bar. */
	private static synchronized double batchProgress(final double p) {
		return batchTotal > 0 ? (batchIndex - 1 + p) / batchTotal : p;
	}

	private final String prefsKey;
	private final String statusText;
	private final long totalBytes;
	private final double parallelFrac;
	private final double estimatedSeconds;
	private final DoubleSupplier observed;
	private final Follower follower;
	private final long startNanos;
	private final Timer timer;
	private boolean done = false;
	private double lastShown = 0.0;

	/**
	 * Purely time-based estimate. {@code parallelUnits} is how many independent
	 * pieces the native code can work on in parallel (slices for tiff, chunks
	 * for zarr); fewer units than cores means a proportionally lower rate.
	 */
	static ProgressEstimator begin(final String opKey, final long totalBytes,
		final long parallelUnits, final String status)
	{
		if (QUIET.get()) return SILENT;
		return new ProgressEstimator(opKey, totalBytes, parallelUnits, status, null);
	}

	/**
	 * Time-based estimate raised by a real observation; {@code observed}
	 * returns the completed fraction (0-1) and is polled on the Swing timer.
	 */
	static ProgressEstimator begin(final String opKey, final long totalBytes,
		final long parallelUnits, final String status, final DoubleSupplier observed)
	{
		if (QUIET.get()) return SILENT;
		return new ProgressEstimator(opKey, totalBytes, parallelUnits, status, observed);
	}

	/** {@link #SILENT}: already done, so finish and abort do nothing. */
	private ProgressEstimator() {
		this.prefsKey = null;
		this.statusText = null;
		this.totalBytes = 0;
		this.parallelFrac = 1.0;
		this.estimatedSeconds = 0;
		this.observed = null;
		this.follower = null;
		this.startNanos = 0;
		this.timer = null;
		this.done = true;
	}

	private ProgressEstimator(final String opKey, final long totalBytes,
		final long parallelUnits, final String status, final DoubleSupplier observed)
	{
		this.prefsKey = "pfv.rate2." + opKey;
		this.totalBytes = totalBytes;
		this.parallelFrac = Math.min(1.0, Math.max(1L, parallelUnits) / (double) CORES);
		this.observed = observed;
		this.follower = FOLLOWER.get();
		final double mbps = Math.max(1.0, Prefs.get(prefsKey, DEFAULT_MBPS));
		this.estimatedSeconds = OVERHEAD_SECONDS + totalBytes / (mbps * parallelFrac * 1e6);
		this.startNanos = System.nanoTime();
		this.statusText = composeStatus(status, totalBytes);
		IJ.showStatus("!" + statusText);
		IJ.showProgress(batchProgress(0.0));
		this.timer = new Timer(TICK_MS, e -> tick());
		if (follower != null) follower.begins(this);
		timer.start();
	}

	/** Shows how far the operation is, by the clock; what it has the status line say, or null. On the event thread. */
	String tick() {
		final double p = progress();
		// (without this estimator's lock: the title of a window takes the window's)
		final String said = follower == null ? null : follower.at(p);
		return show(p, said);
	}

	private synchronized String show(final double p, final String said) {
		if (done) return null;
		if (said != null) speaks = this;
		else if (speaks == this) speaks = null;
		// Re-claim the status line every tick. The "!" priority claim is
		// cooperative and ImageJ silently drops it whenever another thread
		// shows a plain status (hovering the gaps of the toolbar does), so a
		// one-time claim can be lost for the rest of the operation. Setting
		// unchanged text is a no-op, so this neither flickers nor costs.
		final String shows = speaks != null && speaks != this ? null : said != null ? said : statusText;
		if (shows != null) IJ.showStatus("!" + shows);
		if (p > lastShown) {
			lastShown = p;
			IJ.showProgress(batchProgress(p));
		}
		return shows;
	}

	private synchronized double progress() {
		if (done) return lastShown;
		final double t = (System.nanoTime() - startNanos) / 1e9;
		double p = CAP * (1.0 - Math.exp(-EASE * t / estimatedSeconds));
		if (observed != null) {
			p = Math.max(p, Math.min(CAP, observed.getAsDouble()));
		}
		return Math.max(p, lastShown);
	}

	/** The operation completed: snap to 100% and learn the observed throughput. */
	synchronized void finish() {
		if (done) return;
		done = true;
		timer.stop();
		if (speaks == this) speaks = null;
		releaseBar();
		final double seconds = (System.nanoTime() - startNanos) / 1e9;
		// Tiny operations are too noisy to learn from.
		if (seconds > OVERHEAD_SECONDS + 0.05 && totalBytes > 1_000_000L) {
			// Normalize to the machine's full-parallel rate before learning.
			final double work = seconds - OVERHEAD_SECONDS;
			final double mbpsFull = totalBytes / 1e6 / work / parallelFrac;
			final double learned = (1.0 - EWMA_WEIGHT) * Prefs.get(prefsKey, DEFAULT_MBPS)
				+ EWMA_WEIGHT * mbpsFull;
			Prefs.set(prefsKey, learned);
		}
	}

	/**
	 * The operation did not complete: hide the bar without learning a rate.
	 * No-op after {@link #finish()}, so it is safe in a finally block.
	 */
	synchronized void abort() {
		if (done) return;
		done = true;
		timer.stop();
		if (speaks == this) speaks = null;
		releaseBar();
	}

	/** Hide the bar and release the status line -- unless a batch owns them. */
	private static void releaseBar() {
		if (inBatch()) {
			IJ.showProgress(batchProgress(1.0));
		}
		else {
			IJ.showProgress(1.0); // >= 1 hides the ImageJ progress bar
			IJ.showStatus(""); // release the priority status claimed at start
		}
	}

	/**
	 * Show a sign of life before the operation size is known: on a
	 * many-slice tiff just reading the metadata walks the IFD chain several
	 * times (possibly over a network share) and can take seconds, during
	 * which there would otherwise be no status text and no bar. Replaced by
	 * {@link #begin} once the size is known; if the operation is abandoned
	 * before that, call {@link #clearStarting()}.
	 */
	static void starting(final String status) {
		if (QUIET.get()) return;
		IJ.showStatus("!" + shorten(status + batchSuffix()));
		IJ.showProgress(inBatch() ? batchProgress(0.01) : 0.01);
	}

	/** Hide the {@link #starting} indicator when the operation will not run. */
	static void clearStarting() {
		if (QUIET.get()) return;
		releaseBar();
	}

	/**
	 * The status line of an operation: what it does, its size, and inside a
	 * batch the "i/N" count at the very end, where truncation keeps it.
	 */
	static String composeStatus(final String status, final long totalBytes) {
		return shorten(status + " (" + formatBytes(totalBytes) + ")" + batchSuffix());
	}

	/**
	 * Middle-ellipsize overlong status text. The ImageJ status line is laid
	 * out at its preferred width with the progress bar to its right, so a
	 * long file name widens the line until the bar sits past the window edge.
	 * The middle is dropped because microscope file names carry their meaning
	 * at both ends (scan id ... channel/time + extension), and the size
	 * suffix lives at the very end.
	 */
	static String shorten(final String s) {
		if (s.length() <= MAX_STATUS_CHARS) return s;
		final int keep = MAX_STATUS_CHARS - 3;
		final int head = (keep + 1) / 2;
		final int tail = keep - head;
		return s.substring(0, head) + "..." + s.substring(s.length() - tail);
	}

	private static String formatBytes(final long bytes) {
		if (bytes >= 1L << 30) return String.format("%.1f GB", bytes / (double) (1L << 30));
		if (bytes >= 1L << 20) return String.format("%.1f MB", bytes / (double) (1L << 20));
		return String.format("%d kB", Math.max(1, bytes >> 10));
	}
}
