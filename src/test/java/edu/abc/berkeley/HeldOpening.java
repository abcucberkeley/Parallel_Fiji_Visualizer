package edu.abc.berkeley;

import static org.junit.Assert.assertTrue;

import java.awt.EventQueue;
import java.io.File;
import java.io.IOException;
import java.util.Arrays;
import java.util.TreeMap;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;

import ij.ImagePlus;
import ij.ImageStack;
import ij.Macro;
import ij.Prefs;
import ij.io.FileInfo;
import ij.io.FileSaver;
import ij.process.ImageProcessor;
import ij.process.LUT;

/**
 * An image that opens with its first plane (see Opening), its whole read held
 * until go(): what is done "while it is read" has all the time it needs.
 */
final class HeldOpening {
	static final String WAITS = "waits", CANCELLED = "cancelled";
	private static final ExecutorService POOL = Executors.newCachedThreadPool(r -> {
		Thread t = new Thread(r, "a script");
		t.setDaemon(true);
		return t;
	});

	private final CountDownLatch go = new CountDownLatch(1);
	/** The opening thread's work. */
	final Future<Object> opened;
	final ImagePlus imp;
	/** The whole read's progress, about half of it after 10 s. */
	private volatile ProgressEstimator progress;

	/** Opens the file as one dropped on the plugin's window; fails (or null) is what the whole read throws. windows: with ImageJ's window. */
	HeldOpening(String path, Throwable fails, boolean windows) throws Exception {
		this(path, fails, windows ? ImagePlus::show : i -> { });
	}

	/** The same, shown by shows on the event thread. */
	HeldOpening(String path, Throwable fails, Consumer<ImagePlus> shows) throws Exception {
		Opening.least = 1;
		Prefs.set(Opening.KEY, true);
		CompletableFuture<ImagePlus> shown = new CompletableFuture<ImagePlus>();
		Opening.showsForTests = i -> {
			shows.accept(i);
			shown.complete(i);
		};
		Opening.beforeRead = () -> {
			progress = ProgressEstimator.begin("test", 400_000_000L, 1, "Reading the test");
			try {
				go.await(60, TimeUnit.SECONDS);
			}
			catch (InterruptedException e) {
				throw new RuntimeException(e);
			}
			finally {
				progress.abort();
			}
			if (fails instanceof Error) throw (Error) fails;
			if (fails != null) throw (RuntimeException) fails;
		};
		opened = later(() -> open(path));
		for (int k = 0; !shown.isDone() && k < 10000; k++) {
			if (opened.isDone()) throw new AssertionError("not opened with its first plane: " + within(opened, 1));
			Thread.sleep(2);
		}
		imp = shown.get(1, TimeUnit.SECONDS);
		settle();
	}

	/** As a file dropped on the plugin's window. */
	static ImagePlus open(String path) {
		return new File(path).isDirectory() ? PRZ.dropped(path).getImp() : PRT.dropped(path).getImp();
	}

	/** As without the setting. */
	static ImagePlus today(String path) {
		return new File(path).isDirectory() ? new PRZ(path, false).getImp() : new PRT(path, false).getImp();
	}

	static void asOutsideTests() {
		Opening.least = 1L << 30;
		Opening.beforeRead = Opening.beforePlane = Opening.beforeThread = null;
		Opening.showsForTests = null;
		Prefs.set(Opening.KEY, (String) null);
		HeapFit.heapForTests = -1;
		// (after jumps a thread waits a while and then reads ahead, also of an image that was closed: the next test would count its planes)
		long end = System.nanoTime() + 20_000_000_000L;
		while (reads()) {
			assertTrue("the images' threads have ended", System.nanoTime() < end);
			LockSupport.parkNanos(2_000_000);
		}
	}

	/** Whether a thread still reads planes for a step, or ahead. */
	private static boolean reads() {
		// (not by getAllStackTraces: see DroppedTest)
		ThreadGroup all = Thread.currentThread().getThreadGroup();
		while (all.getParent() != null) all = all.getParent();
		Thread[] threads = new Thread[all.activeCount() + 1000];
		return Arrays.stream(threads, 0, all.enumerate(threads)).anyMatch(t -> t.getName().equals("PFV wheel") || t.getName().equals("PFV block read-ahead"));
	}

	/** Lets the whole read begin, and waits for the opening's end: what it gives, or its error. */
	Object go() {
		go.countDown();
		Object end = within(opened, 30000);
		assertTrue("the opening ends", end != WAITS);
		return end;
	}

	/** What the read has the status line say now, or null. */
	String says() throws Exception {
		return says(progress);
	}

	static String says(ProgressEstimator progress) throws Exception {
		String[] says = { null };
		EventQueue.invokeAndWait(() -> says[0] = progress.tick());
		return says[0];
	}

	void close() throws Exception {
		imp.changes = false;
		imp.close();
		if (imp.getWindow() == null) imp.flush();
		settle();
	}

	/** The event thread has done all it was given. */
	static void settle() throws Exception {
		EventQueue.invokeAndWait(() -> { });
	}

	static <T> Future<T> later(Callable<T> work) {
		return POOL.submit(work);
	}

	/** What work gives within ms, WAITS, CANCELLED, or its exception. */
	static Object within(Future<?> work, long ms) {
		try {
			return work.get(ms, TimeUnit.MILLISECONDS);
		}
		catch (TimeoutException e) {
			return WAITS;
		}
		catch (ExecutionException e) {
			Throwable t = e.getCause();
			return t instanceof RuntimeException && Macro.MACRO_CANCELED.equals(t.getMessage()) ? CANCELLED : t;
		}
		catch (InterruptedException e) {
			throw new RuntimeException(e);
		}
	}

	// --- Images ---

	/** 16-bit planes with a pattern of their own; the first pixel is the plane's place from 0. */
	static ImagePlus made(int planes, int width, int height) {
		ImageStack s = new ImageStack(width, height);
		for (int z = 0; z < planes; z++) {
			short[] p = new short[width * height];
			for (int i = 0; i < p.length; i++) p[i] = (short) (100 + (i * 31 + z * 17) % 251 + i / width);
			p[0] = (short) z;
			s.addSlice("plane " + z, p);
		}
		return new ImagePlus("made", s);
	}

	/** Writes planes of a stack, or if channels > 1 of a hyperstack with two time points: ImageJ's TIFF ("ij"), an LZW TIFF ("lzw") or a Zarr ("zarr"). */
	static String write(File dir, String kind, int channels, int planes, int width, int height) throws IOException {
		ImagePlus imp = made(planes, width, height);
		if (channels > 1) {
			imp.setDimensions(channels, planes / channels / 2, 2);
			imp.setOpenAsHyperStack(true);
		}
		File f = new File(dir, kind + channels + (kind.equals("zarr") ? ".zarr" : ".tif"));
		if (kind.equals("ij")) assertTrue(new FileSaver(imp).saveAsTiffStack(f.getPath()));
		else if (kind.equals("lzw")) PWT.write(imp, f.getPath());
		else PWZ.write(imp, f);
		return f.getPath();
	}

	/** The plane's place from 0, by its first pixel. */
	static int id(ImageProcessor ip) {
		return ((short[]) ip.getPixels())[0];
	}

	/** The image's size and pixels. */
	static String sum(ImagePlus imp) {
		long h = 0;
		ImageStack s = imp.getStack();
		for (int n = 1; n <= s.getSize(); n++) {
			Object p = s.getPixels(n);
			h = 31 * h + (p instanceof short[] ? Arrays.hashCode((short[]) p) : p instanceof byte[] ? Arrays.hashCode((byte[]) p) : p instanceof float[] ? Arrays.hashCode((float[]) p) : Arrays.hashCode((int[]) p));
		}
		return Arrays.toString(imp.getDimensions()) + " " + imp.getBitDepth() + " " + h;
	}

	/** Everything about the image but its pixels and its class. */
	static String about(ImagePlus imp) {
		StringBuilder b = new StringBuilder();
		b.append(imp.getTitle()).append(' ').append(Arrays.toString(imp.getDimensions())).append(' ').append(imp.getBitDepth()).append(' ').append(imp.getType())
			.append(" hyper ").append(imp.isHyperStack()).append(imp.getOpenAsHyperStack()).append(" composite ").append(imp.isComposite()).append(imp.getDisplayMode())
			.append(" range ").append(imp.getDisplayRangeMin()).append('-').append(imp.getDisplayRangeMax()).append(" at ").append(imp.getCurrentSlice())
			.append(" calibration ").append(imp.getCalibration()).append(imp.getCalibration().getCTable() == null).append(imp.getLocalCalibration().getUnits());
		for (LUT l : imp.getLuts()) b.append(" lut ").append(l.min).append('-').append(l.max).append(':').append(Arrays.hashCode(l.getBytes()));
		if (imp.getProperties() != null) b.append(" properties ").append(new TreeMap<Object, Object>(imp.getProperties()));
		FileInfo fi = imp.getOriginalFileInfo();
		if (fi != null) b.append(" file ").append(fi.directory).append(fi.fileName).append(' ').append(fi.nImages).append(' ').append(fi.width).append(' ').append(fi.fileType);
		ImageStack s = imp.getStack();
		b.append(" stack ").append(s.isVirtual()).append(s.getSize()).append(s.getColorModel()).append(" labels");
		for (int n = 1; n <= s.getSize(); n++) b.append(' ').append(s.getSliceLabel(n));
		return b.toString();
	}
}
