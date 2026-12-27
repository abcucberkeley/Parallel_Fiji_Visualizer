package edu.abc.berkeley;

import java.awt.Component;
import java.awt.EventQueue;
import java.awt.Graphics;
import java.awt.Toolkit;
import java.awt.event.MouseWheelEvent;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import java.util.function.Supplier;

import ij.CompositeImage;
import ij.IJ;
import ij.ImageJ;
import ij.ImagePlus;
import ij.ImageStack;
import ij.Macro;
import ij.ParallelVirtualStack;
import ij.Prefs;
import ij.WindowManager;
import ij.gui.ImageWindow;
import ij.gui.StackWindow;
import ij.process.ImageProcessor;
import ij.process.ImageStatistics;

/**
 * An image that is shown with its first plane while the rest is read behind it
 * (the ImageJ preference {@link #KEY}, off by default).
 * <p>
 * Two reads: the whole image, in one piece as it is read without this, so as
 * fast, by the thread that opens it; and the planes the window shows meanwhile,
 * by a virtual stack of the same file. A plane enters the image's stack once,
 * complete, and stays: with what the user has changed in it. The whole read
 * leaves out the planes that are there: under one lock a plane enters the stack
 * and its place among the whole read's becomes null ({@link StopFlag.Taker}). A
 * thread of that read which has the array of the place already fills it for
 * nothing. So nearly no plane is in the heap twice, and {@link HeapFit} counts
 * none twice: the claim, and then the whole read's allocation, are for every
 * plane, wherever it is, and what the virtual stack reads is not counted.
 * <p>
 * Nothing may compute on an image that is not complete. Two gates see to it.
 * The stack ({@link Planes}) has nothing, not zeros, where a plane is not there
 * yet, and whoever asks for that plane waits for it. The image ({@link Image},
 * {@link Composite}) hands out its stack once all of it is there, so commands,
 * macros and other plugins start with the image they would have had without
 * this; only ImageJ's own window, which asks for sizes, labels and the planes
 * it shows, gets it before. A caller that is not known waits.
 * <p>
 * Nothing may hang. The thread that opens the image waits neither for the event
 * thread nor for the image's lock; every wait looks whether that thread still
 * lives; and a step through the image waits for its plane before it takes the
 * image's lock, but where its caller has that already or is the event thread.
 * <p>
 * No step may change the slice of an image that a command has: see {@link Steps}.
 * <p>
 * Of an image whose planes are in many files (a folder) there is no array of
 * all planes: they are put into the stack as their files are read ({@link
 * #arrive}), but where one is already.
 */
final class Opening implements ProgressEstimator.Follower {
	/** The ImageJ preference: true or false. */
	static final String KEY = "pfv.firstPlane";

	// The smallest image, in bytes, that opens this way (settable for tests); and
	// for tests: run by the opening thread before the whole read, before a plane is
	// read for the window, and before a thread is started for its steps; and shows
	// the image, in place of its show()
	static volatile long least = 1L << 30;
	static volatile Runnable beforeRead, beforePlane, beforeThread;
	static volatile Consumer<ImagePlus> showsForTests;

	/** Whether the user has set that images dropped on the plugin's window open this way. */
	static boolean isWanted() {
		return Prefs.get(KEY, false);
	}

	/** Whether imp is shown and its planes are still being read. */
	static boolean isRead(ImagePlus imp) {
		return imp instanceof Shown && ((Shown) imp).isRead();
	}

	/** The heap that the planes of imp, which is being read, take beyond what is claimed for them. */
	static long unclaimed(ImagePlus imp) {
		ImageStack s = ((Shown) imp).raw();
		Opening o = s instanceof Planes ? ((Planes) s).opening : null;
		return o == null ? 0 : Math.max(0, HeapFit.needed(s.getSize(), o.planeBytes) - o.heap.bytes());
	}

	private enum State {
		/** The image is being made: only the opening thread knows it. */
		MADE,
		/** It is shown, and read behind. */
		READ,
		/** Every plane is there. */
		WHOLE,
		/** The heap ran short: it goes on as the virtual stack its first planes came from. */
		VIRTUAL,
		/** It was closed, or cannot be read. */
		ENDED
	}

	// (all guarded by this, but for what is final)
	private State state = State.MADE;
	private final Thread opener = Thread.currentThread();
	private final HeapFit.Claim heap;
	final Planes stack;
	/** Reads the planes shown before all are there. */
	private ParallelVirtualStack early;
	private final long planeBytes;
	/** The planes that may be in the heap beside the image's. */
	private final int beside;
	/** The planes the whole read fills, from their allocation to its end; null where the stack has the plane. */
	private Object[] dest;
	/** The image could not be shown while it was read: that is tried again afterwards. */
	private boolean showAgain;
	/** The image could not get its virtual stack, as its plane could not be read. */
	private volatile boolean turnsLater;
	/** Ends the whole read when the image is closed. */
	private StopFlag stop = new StopFlag(new StopFlag.Taker() {
		@Override
		public void planes(Object[] planes, boolean allocated) {
			fills(planes, allocated);
		}

		@Override
		public boolean has(int i) {
			return leavesOut(i);
		}
	});
	/** The planes come one after another (see arrive), and so many have. */
	private boolean inTurn;
	private int arrived;
	/** The plane asked for last, the step to it, and how many such steps there were in a row. */
	private int last = 1, lastStep, travelled;
	/** The image, once it is shown, and the name of its file. */
	private volatile ImagePlus image;
	private String name;
	/** The whole read's progress. */
	private volatile ProgressEstimator progress;
	/** Since when something waits for every plane (System.nanoTime), or 0. */
	private long waits;
	/** What the title of the image's window ends in, and the percentage it says (the event thread's). */
	private String mark = "";
	private int percent;

	private Opening(int width, int height, int planes, long planeBytes, int beside, HeapFit.Claim heap, ParallelVirtualStack early) {
		this.stack = new Planes(width, height, planes, this);
		this.planeBytes = planeBytes;
		this.beside = beside;
		this.heap = heap;
		this.early = early;
	}

	/**
	 * The opening of an image of planes of planeBytes, with the heap for it, or
	 * null where it is to be opened as without this: a small image, or one that
	 * does not fit in the heap together with the planes shown early (an eighth
	 * of the heap at most). By the thread that will read it.
	 */
	static Opening begin(int width, int height, long planes, long planeBytes, Supplier<ParallelVirtualStack> source) {
		if (planes < 2 || planes * planeBytes < least) return null;
		long each = HeapFit.needed(1, planeBytes);
		// (what the reader keeps, at least two blocks of up to 8 channels and slice 1's,
		// and arrays of the whole read's that were given up and are not collected yet)
		int beside = (int) Math.min(planes + 17, HeapFit.eighth() / each);
		HeapFit.Claim heap = HeapFit.claim(planes, planeBytes, beside * each);
		if (heap == null) return null;
		Opening o = null;
		try {
			ParallelVirtualStack early = source.get();
			early.setClaimed(true);
			// (room for a second plane beside the first, and what the reader keeps)
			if (early.blockWithin(beside - 2) > 0) o = new Opening(width, height, (int) planes, planeBytes, beside, heap, early);
			return o;
		}
		finally {
			if (o == null) heap.release();
		}
	}

	/**
	 * The same for an image whose planes come one after another (see {@link
	 * #arrive}), by reads that claim their heap themselves.
	 */
	static Opening beginInTurn(int width, int height, long planes, long planeBytes, Supplier<ParallelVirtualStack> source) {
		Opening o = begin(width, height, planes, planeBytes, source);
		if (o == null) return null;
		o.heap.release();
		o.early.setClaimed(false);
		o.inTurn = true;
		o.stop = new StopFlag(); // (nothing is left out)
		return o;
	}

	/**
	 * Opens the image that make makes of the stack, whose first plane is there:
	 * shows it, and reads its planes with read. What fails then closes it, and
	 * is thrown. False if it cannot even be shown: nothing has happened then,
	 * and it is opened as without this, which says what is wrong. By the thread
	 * that began.
	 */
	boolean open(Supplier<ImagePlus> make, Supplier<Object[]> read, String title) {
		try {
			ImagePlus imp;
			Steps steps;
			try {
				stack.getPixels(1);
				imp = make.get();
				// (its window would wait for every plane, to invert them)
				if (Prefs.useInvertingLut && imp.getBitDepth() == 8) return false;
				steps = ((Shown) imp).steps(this);
			}
			catch (RuntimeException | OutOfMemoryError e) {
				return false;
			}
			synchronized (this) {
				state = State.READ;
				image = imp;
				name = title;
			}
			// ImageJ goes back to the slice it began with while it shows an image. On
			// the event thread, no step of the user's can come in between
			showLater(imp);
			try {
				whole(ProgressEstimator.followed(this, () -> {
					if (beforeRead != null) beforeRead.run();
					return stop.during(read);
				}));
			}
			catch (HeapFit.DoesNotFit e) {
				if (goesVirtual(imp)) FolderPrefetch.log(HeapFit.virtualMessage(title, stack.getSize(), planeBytes, true) + LOST);
			}
			catch (RuntimeException | Error e) {
				if (!end()) return true; // (the user has closed it: nobody asks any more)
				EventQueue.invokeLater(() -> {
					imp.changes = false;
					imp.close();
				});
				throw e;
			}
			finally {
				// (an image that has ended keeps them: HeapFit is not to ask it for its stack before it is closed)
				if (!isEnded()) steps.readIsOver();
				EventQueue.invokeLater(this::mark);
			}
			if (showAgain) showLater(imp);
			return true;
		}
		finally {
			synchronized (this) {
				dest = null;
			}
			heap.release();
		}
	}

	/**
	 * The same for an image that {@link #beginInTurn} began: load gives each
	 * plane that is not there yet to {@link #arrive}, and returns when all have
	 * come.
	 */
	boolean openInTurn(Supplier<ImagePlus> make, Runnable load, String title) {
		int planes = stack.getSize();
		return open(make, () -> {
			ProgressEstimator p = ProgressEstimator.begin("folder", planes * planeBytes, planes, "Reading " + title, this::arrived);
			try {
				// (the files' own progress would go from 0 to 1 again and again)
				ProgressEstimator.quietly(() -> {
					load.run();
					return null;
				});
				p.finish();
			}
			catch (HeapFit.DoesNotFit e) {
				throw e;
			}
			catch (OutOfMemoryError e) {
				throw new HeapFit.DoesNotFit("The heap ran short while " + title + " was read");
			}
			finally {
				p.abort();
			}
			return new Object[planes];
		}, title);
	}

	/**
	 * Plane n (1-based) of an image begun in turn has been read, by any thread:
	 * it enters the stack, unless the user has seen the plane already, whose
	 * changes stay. Each plane is given once, an array of the image's type and
	 * size. Gives whether the plane was there already. Throws once the image was
	 * closed, or has become a virtual stack.
	 */
	synchronized boolean arrive(int n, Object pixels, String label) {
		if (state != State.MADE && state != State.READ) throw cancelled();
		boolean there = stack.at(n) != null;
		if (!there) stack.put(pixels, n);
		stack.setSliceLabel(label, n);
		arrived++;
		return there;
	}

	/** The part of the planes that have arrived. */
	private synchronized double arrived() {
		return (double) arrived / stack.getSize();
	}

	private void showLater(ImagePlus imp) {
		EventQueue.invokeLater(Background.reported(() -> {
			try {
				show(imp);
			}
			catch (RuntimeException | Error e) {
				// (then it is read first and shown afterwards, as without this, which says what is wrong)
				synchronized (this) {
					if (state != State.READ) throw e;
					showAgain = true;
				}
			}
		}));
	}

	private void show(ImagePlus imp) {
		synchronized (this) {
			if (state == State.ENDED) return;
		}
		if (imp.getProcessor() == null) return; // (closed since it was read)
		Consumer<ImagePlus> test = showsForTests;
		ImagePlus before = WindowManager.getTempCurrentImage();
		if (test != null) test.accept(imp);
		else imp.show();
		// (while a macro runs in batch mode ImageJ notes the image as this thread's current one,
		// and would undo that for the macro's thread only: see Background.run)
		if (WindowManager.getTempCurrentImage() == imp) WindowManager.setTempCurrentImage(before);
		ImageWindow w = imp.getWindow();
		if (!(w instanceof StackWindow)) return;
		Background.inImageJsPlace((StackWindow) w, e -> ((Shown) imp).wheel((StackWindow) w, e));
		mark();
	}

	// --- The end of the read ---

	/** The whole read allocates its planes, or has: from now on it leaves out those the stack has. */
	private synchronized void fills(Object[] planes, boolean allocated) {
		if (state != State.READ || planes.length != stack.getSize()) return;
		dest = planes;
		if (!allocated) return;
		// (made by a core that looked before the stack had the plane)
		for (int n = 2; n <= planes.length; n++)
			if (stack.at(n) != null) planes[n - 1] = null;
	}

	/** Whether the whole read leaves out plane i (0-based). Not the first, by which HeapFit knows its planes. */
	synchronized boolean leavesOut(int i) {
		return dest != null && i > 0 && stack.at(i + 1) != null;
	}

	/** Puts the planes read into the stack, but where one is already. */
	private synchronized void whole(Object[] planes) {
		if (state != State.READ) return;
		for (int n = 1; n <= planes.length; n++)
			if (stack.at(n) == null && planes[n - 1] == null) throw new IllegalStateException("Plane " + n + " of " + name + " was not read");
		for (int n = 1; n <= planes.length; n++)
			if (stack.at(n) == null) stack.put(planes[n - 1], n);
		state = State.WHOLE;
		stack.opening = null;
		stack.early = false;
		UnreadPlane.free(image);
		notifyAll();
	}

	/** The heap ran short after all: imp gets the virtual stack for its stack; false if it was closed. */
	private boolean goesVirtual(ImagePlus imp) {
		synchronized (this) {
			if (state != State.READ) return false;
			early.setColorModel(stack.getColorModel());
			early.setClaimed(false);
			early.liftMaxBlockPlanes();
			early.isShownBy(imp);
			state = State.VIRTUAL;
			stack.virtual = early;
			// (those that have arrived fill the heap: the virtual stack would have no room for its planes)
			if (inTurn)
				for (int n = 1; n <= stack.getSize(); n++) stack.put(null, n);
			notifyAll();
		}
		// On the event thread, after the image's show(): setStack beside it can end in
		// a deadlock. Until then this stack reads its planes from the virtual one
		EventQueue.invokeLater(turning(imp));
		return true;
	}

	private Runnable turning(ImagePlus imp) {
		return Background.reported(() -> {
			synchronized (imp) {
				if (((Shown) imp).raw() != stack) return; // (closed, or a command gave it another)
				// (a command has its processor, which setStack replaces: once it is unlocked)
				if (imp.isLocked()) return;
				// (closed while a command works on it: this stack goes on for that)
				if (imp.getWindow() != null && imp.getWindow().isClosed()) return;
				try {
					ProgressEstimator.quietly(() -> early.getPixels(imp.getCurrentSlice())); // (see FailedStep)
				}
				catch (RuntimeException | OutOfMemoryError e) {
					// (setStack would fail. This stack goes on, as it reads from the virtual one,
					// and says so itself to whoever comes to such a plane: once, not here too.
					// Again after the next plane that can be read)
					turnsLater = true;
					return;
				}
				ImageProcessor ip = imp.getProcessor();
				double min = ip.getMin(), max = ip.getMax();
				early.update(ip); // (the LUT)
				// (with the range from the start: a command that asks for it just then, as
				// Duplicate does, would find the plane's own, and could leave that in the image)
				early.ranged(min, max, () -> imp.setStack(early));
				imp.setDisplayRange(min, max);
			}
			imp.setTitle(imp.getTitle()); // (its window says "(V)" of a virtual stack)
		});
	}

	/** imp was unlocked: if it turned virtual while a command had it, it gets its virtual stack now. */
	private static void unlocked(ImagePlus imp) {
		if (imp.getStackSize() < 2) return; // (closed)
		ImageStack s = ((Shown) imp).raw();
		Opening o = s instanceof Planes ? ((Planes) s).opening : null;
		if (o != null && o.isVirtual() && !imp.isLocked()) EventQueue.invokeLater(o.turning(imp));
	}

	/** Ends the waits: the image is closed, or cannot be read. False if its read was over. */
	private synchronized boolean end() {
		if (state != State.READ) return false;
		state = State.ENDED;
		early = null;
		stack.virtual = null;
		notifyAll();
		stop.raise();
		return true;
	}

	// --- Waiting ---

	/** As ImageJ ends a command that is cancelled: without a message. */
	private static RuntimeException cancelled() {
		return new RuntimeException(Macro.MACRO_CANCELED);
	}

	static boolean isCancelled(Throwable e) {
		return Macro.MACRO_CANCELED.equals(e.getMessage());
	}

	private synchronized boolean isRead() {
		return state == State.READ;
	}

	private synchronized boolean isEnded() {
		return state == State.ENDED;
	}

	private synchronized boolean isVirtual() {
		return state == State.VIRTUAL;
	}

	/** Waits until every plane is there, or the image has become virtual; throws if it was closed or cannot be read. */
	private void awaitWhole() {
		awaitWhole(null);
	}

	/** The same, but false as soon as leaves (or null) says that the caller has something else to do. */
	private boolean awaitWhole(BooleanSupplier leaves) {
		if (Thread.currentThread() == opener) return true;
		boolean interrupted = false, left = false;
		while (isRead() && !(left = leaves != null && leaves.getAsBoolean())) {
			synchronized (this) {
				if (state != State.READ) break;
				if (waits == 0) waits = System.nanoTime();
				// (with the heap full Java can end a thread without its last lines: see HeapFit)
				if (!opener.isAlive()) end();
				else interrupted |= pause(this, leaves != null ? 50 : 500);
			}
			if (EventQueue.isDispatchThread()) drawProgress();
		}
		if (interrupted) Thread.currentThread().interrupt();
		if (isEnded()) throw cancelled();
		return !left;
	}

	/** Waits on lock, which is held, for a while at most; whether it was interrupted. */
	private static boolean pause(Object lock) {
		return pause(lock, 500);
	}

	private static boolean pause(Object lock, int millis) {
		try {
			lock.wait(millis);
			return false;
		}
		catch (InterruptedException e) {
			return true;
		}
	}

	/**
	 * Plane n (1-based), read for the caller if it is not there. It does not
	 * fail while the image is being read: if this read does (the network, the
	 * heap), the caller waits for the whole read.
	 */
	private Object plane(int n) {
		return plane(n, null);
	}

	/** The same, or null if leaves (or null) said, while the caller waited for the whole read, that it has something else to do. */
	private Object plane(int n, BooleanSupplier leaves) {
		ParallelVirtualStack source;
		int block; // (0: as many as a virtual stack reads)
		boolean alone; // no read of the whole image to wait for
		synchronized (this) {
			Object p = stack.at(n);
			if (p != null) return p;
			if (state == State.ENDED) throw cancelled();
			source = early;
			alone = state != State.READ;
			block = state == State.VIRTUAL ? 0 : block(n);
		}
		Runnable test = beforePlane;
		if (test != null) test.run();
		Object p;
		try {
			synchronized (source) {
				if (block == 0) source.liftMaxBlockPlanes(); // (a step that began before may have set it since)
				else source.setMaxBlockPlanes(block);
				// (the progress bar is the whole read's)
				p = ProgressEstimator.quietly(() -> alone ? source.getPixels(n) : HeapFit.promptly(() -> source.getPixels(n)));
			}
		}
		catch (RuntimeException | OutOfMemoryError e) {
			if (alone) throw e; // (the stack tells: see failed)
			return awaitWhole(leaves) ? plane(n, leaves) : null;
		}
		synchronized (this) {
			Object there = stack.at(n);
			if (there != null) return there;
			if (state == State.ENDED) throw cancelled();
			stack.put(p, n);
			if (dest != null && n > 1) dest[n - 1] = null;
			if (turnsLater) {
				turnsLater = false;
				EventQueue.invokeLater(turning(image));
			}
			return p;
		}
	}

	/**
	 * Plane n, which could not be read because of e: once the image is
	 * virtual, what its virtual stack gives in its place, until the image has that
	 * for its stack; else e is thrown.
	 */
	private ImageProcessor failed(int n, Throwable e) {
		ParallelVirtualStack source = virtual();
		if (source != null && !isCancelled(e)) return source.failed(n, e);
		if (e instanceof Error) throw (Error) e;
		throw (RuntimeException) e;
	}

	/** The stack that an image's planes are read from: its own, or while it is read, and until it has that for its own, the virtual one behind it. */
	static ImageStack source(ImageStack stack) {
		Opening o = stack instanceof Planes ? ((Planes) stack).opening : null;
		if (o == null) return stack;
		synchronized (o) {
			return o.early;
		}
	}

	/** The virtual stack that the image has become, or null. */
	private synchronized ParallelVirtualStack virtual() {
		return state == State.VIRTUAL ? early : null;
	}

	/**
	 * The planes to read at once for plane n: few after a jump, as they slow
	 * the whole read, more while the user travels (a plane seen before is there,
	 * and not asked for here: going back and forth is no travel), and fewer of
	 * large planes, as the user waits for their bytes, or where the heap has room
	 * for few.
	 */
	private int block(int n) {
		int step = n - last;
		travelled = Math.abs(step) <= 16 || step == lastStep ? travelled + 1 : 0;
		last = n;
		lastStep = step;
		int grown = travelled < 8 ? 1 : travelled < 16 ? 2 : 4;
		long planes = Math.max(1, Math.min(4 * grown, (64L << 20) * grown / planeBytes));
		return (int) Math.max(1, Math.min(planes, early.blockWithin(beside - 2)));
	}

	/** Whether imp, whose steps these are, still needs its planes read: it has this stack, and not all of it yet. */
	private boolean reads(ImagePlus imp) {
		return isRead() && ((Shown) imp).raw() == stack;
	}

	/** Waits for plane n, for a step or a drawing of imp; false if leaves (or null) ended that, see plane. */
	private boolean fetch(ImagePlus imp, int n, BooleanSupplier leaves) {
		if (!reads(imp)) return true;
		try {
			return plane(n, leaves) != null;
		}
		catch (IllegalArgumentException e) {
			// (the read has ended meanwhile, and a command that waited for it has taken planes away)
			if (reads(imp)) throw e;
			return true;
		}
		catch (RuntimeException | OutOfMemoryError e) {
			// (the step comes to it all the same, and shows an empty one)
			if (isCancelled(e) || virtual() == null) throw e;
			return true;
		}
	}

	// --- What the user sees of the read ---

	/**
	 * Ends the Log's line on an image that turned virtual. Whether pixels were
	 * changed is not known (a script need not say so, and to compare them with
	 * the file takes heap); the planes changed last can still be among those the
	 * virtual stack keeps.
	 */
	static final String LOST = ". Changes to its pixels, those made before this too, are lost when the plane is read again";

	@Override
	public void begins(ProgressEstimator operation) {
		progress = operation;
	}

	/** Notes how far the read is in the window's title, and says in the status line that a command has waited for it for a second. */
	@Override
	public String at(double part) {
		boolean isLong;
		synchronized (this) {
			isLong = waits != 0 && System.nanoTime() - waits >= 1_000_000_000L;
		}
		if (isEnded()) progress.abort(); // (nobody waits for the rest of a closed image)
		if (!isRead()) return null;
		percent = (int) (100 * (inTurn ? arrived() : part));
		mark();
		return isLong ? ProgressEstimator.shorten("Waiting for " + name + ": " + percent + " %") : null;
	}

	/**
	 * Has the title of the image's window say how much is read, and no more
	 * once the read is over. The image's own title, which macros, the Window
	 * menu and saves go by, stays as it is. On the event thread.
	 */
	private void mark() {
		ImageWindow w = image.getWindow();
		if (w == null || w.isClosed()) return;
		String shown = w.getTitle(), title = shown;
		if (title.endsWith(mark)) title = title.substring(0, title.length() - mark.length());
		// (renamed by another thread between these lines the last time)
		if (!title.startsWith(image.getTitle())) title = image.getTitle();
		mark = isRead() ? " (loading " + percent + " %)" : "";
		if (!shown.equals(title + mark)) w.setTitle(title + mark);
	}

	/** While the event thread itself waits nothing is drawn: it draws the window's title, the status line and the progress bar here. */
	private void drawProgress() {
		ProgressEstimator p = progress;
		if (p == null) return;
		p.tick();
		ImageJ ij = IJ.getInstance();
		if (ij == null) return;
		draw(ij.getStatusBar());
		draw(ij.getProgressBar());
		Toolkit.getDefaultToolkit().sync();
	}

	private static void draw(Component c) {
		Graphics g = c.getGraphics();
		if (g == null) return; // (it is not on the screen)
		c.update(g);
		g.dispose();
	}

	// --- The stack's gate ---

	/**
	 * The image's stack: ImageStack's own methods, but that they wait for the
	 * planes they need (duplicate, crop and convertToFloat ask getProcessor for
	 * one after the other). A place without its plane is null: getVoxel and
	 * setVoxel, which are final, throw there (the image does not let anyone get
	 * that far). While the image is read, the places are only looked at under
	 * the opening's lock; afterwards the volatile field sees to it that another
	 * thread finds the planes' pixels.
	 */
	static final class Planes extends FastPlanes.Stack {
		/** Null once every plane is there. */
		private volatile Opening opening;
		/** The virtual stack behind it, once the image has turned virtual and does not have that for its own yet. */
		private volatile ParallelVirtualStack virtual;

		private Planes(int width, int height, int planes, Opening opening) {
			super(width, height, planes);
			this.opening = opening;
		}

		/** The virtual stack is to know who asks: at a slice that cannot be read the image may keep this one for long (see FailedStep.asked). */
		@Override
		public int getSize() {
			ParallelVirtualStack v = virtual;
			if (v != null) v.getSize();
			return super.getSize();
		}

		/** The plane if it is there, else null. */
		private Object at(int n) {
			return super.getPixels(n);
		}

		private void put(Object pixels, int n) {
			super.setPixels(pixels, n);
		}

		/** Waits for planes first to last (1-based), those there are. */
		private void need(int first, int last) {
			Opening o = opening;
			if (o != null)
				for (int n = Math.max(1, first), e = Math.min(getSize(), last); n <= e; n++) o.plane(n);
		}

		private void needAll() {
			Opening o = opening;
			if (o != null) o.awaitWhole();
		}

		@Override
		public Object getPixels(int n) {
			Opening o = opening;
			if (o == null) return super.getPixels(n);
			try {
				return o.plane(n);
			}
			catch (RuntimeException | OutOfMemoryError e) {
				return o.failed(n, e).getPixels();
			}
		}

		/**
		 * Waits for planes first to last, and has work do its part while none of
		 * them can go again: those that came in turn all do when the heap runs short.
		 */
		private <T> T with(int first, int last, Supplier<T> work) {
			for (Opening o; (o = opening) != null;) {
				need(first, last);
				synchronized (o) {
					boolean there = true;
					for (int n = Math.max(1, first), e = Math.min(getSize(), last); n <= e; n++) there &= at(n) != null;
					if (there) return work.get();
				}
			}
			return work.get();
		}

		@Override
		public ImageProcessor getProcessor(int n) {
			Opening o = opening;
			try {
				return with(n, n, () -> super.getProcessor(n));
			}
			catch (RuntimeException | OutOfMemoryError e) {
				if (o == null) throw e;
				return o.failed(n, e);
			}
		}

		@Override
		public void setPixels(Object pixels, int n) {
			UnreadPlane.handed(pixels, n);
			Opening o = opening;
			synchronized (o != null ? o : this) {
				// (ImageJ's setSlice puts the pixels it shows back into the slice it leaves: into
				// one whose plane could not be read those would be another plane's)
				if (o != null && at(n) == null) return;
				super.setPixels(pixels, n);
			}
		}

		@Override
		public void setProcessor(ImageProcessor ip, int n) {
			Opening o = opening;
			synchronized (o != null ? o : this) {
				if (o != null && at(n) == null) return;
				super.setProcessor(ip, n);
			}
		}

		@Override
		public Object[] getImageArray() {
			// (closing the image empties the array)
			Opening o = opening;
			if (o != null && !o.isEnded()) o.awaitWhole();
			return super.getImageArray();
		}

		// (every way to add a slice comes through this one, or to delete one through the next)
		@Override
		public void addSlice(String sliceLabel, Object pixels) {
			needAll();
			super.addSlice(sliceLabel, pixels);
		}

		@Override
		public void deleteSlice(int n) {
			needAll();
			super.deleteSlice(n);
		}

		@Override
		public void drawSphere(double radius, int xc, int yc, int zc) {
			needAll();
			super.drawSphere(radius, xc, yc, zc);
		}

		@Override
		public float[] getVoxels(int x0, int y0, int z0, int w, int h, int d, float[] voxels) {
			return with(z0 + 1, z0 + d, () -> super.getVoxels(x0, y0, z0, w, h, d, voxels));
		}

		@Override
		public float[] getVoxels(int x0, int y0, int z0, int w, int h, int d, float[] voxels, int channel) {
			return with(z0 + 1, z0 + d, () -> super.getVoxels(x0, y0, z0, w, h, d, voxels, channel));
		}

		@Override
		public void setVoxels(int x0, int y0, int z0, int w, int h, int d, float[] voxels) {
			with(z0 + 1, z0 + d, () -> {
				super.setVoxels(x0, y0, z0, w, h, d, voxels);
				return null;
			});
		}

		@Override
		public void setVoxels(int x0, int y0, int z0, int w, int h, int d, float[] voxels, int channel) {
			with(z0 + 1, z0 + d, () -> {
				super.setVoxels(x0, y0, z0, w, h, d, voxels, channel);
				return null;
			});
		}
	}

	// --- The image's gate ---

	/** The stack an image hands out for its stack s: s to ImageJ's window; to others once it is complete, or the virtual one it has become. */
	private static ImageStack handedOut(ImageStack s, ImageProcessor ip) {
		Opening o = s instanceof Planes ? ((Planes) s).opening : null;
		if (o == null || fromWindow()) return s;
		o.awaitWhole();
		synchronized (o) {
			if (o.state != State.VIRTUAL) return s;
			o.early.update(ip);
			return o.early;
		}
	}

	/**
	 * Whether ImageJ's window or menus ask for an image's stack: for its size,
	 * its labels, whether it is virtual, or the planes shown. (Not a composite
	 * made of the image, which would keep the stack.)
	 */
	private static boolean fromWindow() {
		for (StackTraceElement e : new Throwable().getStackTrace()) {
			String c = e.getClassName(), m = e.getMethodName();
			// (only for a label: the second is Duplicate's dialog, also on the event thread)
			if (c.equals("ij.ImagePlus") && m.equals("getStringProperty") || c.equals("ij.plugin.Duplicator") && m.equals("getNewTitle")) return true;
			if (c.startsWith(Opening.class.getName()) || c.equals("ij.ImagePlus")) continue;
			if (c.equals("ij.CompositeImage")) return !m.equals("<init>");
			return c.equals("ij.gui.ImageWindow") || c.equals("ij.gui.StackWindow") || c.equals("ij.Menus")
				|| c.equals("ij.plugin.Animator"); // (the keys < and >, play, the wheel over a hyperstack: it asks, and uses nothing)
		}
		return false;
	}

	private static boolean fromHeapFit() {
		for (StackTraceElement e : new Throwable().getStackTrace())
			if (e.getClassName().equals(HeapFit.class.getName())) return true;
		return false;
	}

	/** ImageJ's image, or its composite, that opened this way. Without Steps (opened as without this) it is what its superclass is. */
	interface Shown {
		/** Its stack, whether it is complete or not. */
		ImageStack raw();

		/** From now on opening reads it, and its steps are made by what this returns, also after the read. */
		Steps steps(Opening opening);

		/** The mouse wheel over its window. */
		void wheel(StackWindow window, MouseWheelEvent e);

		/** Whether its planes are still being read. */
		boolean isRead();

		/** ImagePlus's getCurrentSlice and updatePosition: the slice shown, and where channel, slice and frame are noted. */
		int shown();

		void at(int[] position);
	}

	/** The image with the title and the stack, numbered in turn. */
	static ImagePlus image(String title, ImageStack stack) {
		ImagePlus imp = FolderPrefetch.newImage(Image::new);
		imp.setStack(title, stack);
		return imp;
	}

	/** new CompositeImage(imp, mode), numbered in turn; of a file dropped with others one that can be drawn ahead. */
	static ImagePlus composite(ImagePlus imp, int mode) {
		ImagePlus made = FolderPrefetch.newImage(() -> imp instanceof Image ? new Composite(imp, mode)
			: mode == IJ.COMPOSITE && FolderPrefetch.opensDropped() ? new DrawnComposite(imp, mode) : new CompositeImage(imp, mode));
		if (!(imp instanceof Image) && imp.getStack() instanceof ParallelVirtualStack) ((ParallelVirtualStack) imp.getStack()).isShownBy(made);
		return made;
	}

	private static final class Image extends ImagePlus implements Shown {
		private volatile Steps steps;

		@Override
		public ImageStack raw() {
			return super.getImageStack();
		}

		@Override
		public Steps steps(Opening opening) {
			return steps = new Steps(this, opening, super::setSlice);
		}

		@Override
		public void wheel(StackWindow window, MouseWheelEvent e) {
			steps.wheel(window, e);
		}

		@Override
		public boolean isRead() {
			Steps s = steps;
			return s != null && s.opening != null;
		}

		@Override
		public ImageStack getStack() {
			Steps.awaitOutside(steps);
			return handedOut(super.getStack(), ip);
		}

		@Override
		public ImageStack getImageStack() {
			Steps.awaitOutside(steps);
			return handedOut(super.getImageStack(), ip);
		}

		@Override
		public ImageProcessor getProcessor() {
			Steps.await(steps);
			return super.getProcessor();
		}

		// (synchronized in ImagePlus, but these wait before they take the lock)
		@Override
		public boolean lock() {
			Steps.await(steps);
			return super.lock();
		}

		@Override
		public boolean lockSilently() {
			Steps.await(steps);
			return super.lockSilently();
		}

		@Override
		public boolean isLocked() {
			// (a slider moved under a command: that step is made once the image is unlocked)
			return super.isLocked() && !(steps != null && Steps.isSliders());
		}

		@Override
		public int shown() {
			return super.getCurrentSlice();
		}

		@Override
		public void at(int[] p) {
			super.updatePosition(p[0], p[1], p[2]);
		}

		@Override
		public void updatePosition(int c, int z, int t) {
			if (!Steps.notesAhead(steps, c, z, t) && !Steps.notesShown(steps)) super.updatePosition(c, z, t);
		}

		@Override
		public void unlock() {
			super.unlock();
			Steps.unlocked(steps);
			unlocked(this);
		}

		@Override
		public double getDisplayRangeMin() {
			Steps.await(steps);
			return super.getDisplayRangeMin();
		}

		@Override
		public double getDisplayRangeMax() {
			Steps.await(steps);
			return super.getDisplayRangeMax();
		}

		// (they take the processor without getProcessor())
		@Override
		public ImageStatistics getRawStatistics() {
			Steps.await(steps);
			return super.getRawStatistics();
		}

		@Override
		public ImageStatistics getStatistics(int mOptions, int nBins, double histMin, double histMax) {
			Steps.await(steps);
			return super.getStatistics(mOptions, nBins, histMin, histMax);
		}

		@Override
		public void setSlice(int n) {
			Steps s = steps;
			if (s == null) super.setSlice(n);
			else s.to(n);
		}

		@Override
		public int getCurrentSlice() {
			int n = Steps.told(steps);
			return n < 0 ? super.getCurrentSlice() : n;
		}

		@Override
		public int getChannel() {
			int n = Steps.told(steps, 0);
			return n < 0 ? super.getChannel() : n;
		}

		@Override
		public int getSlice() {
			int n = Steps.told(steps, 1);
			return n < 0 ? super.getSlice() : n;
		}

		@Override
		public int getFrame() {
			int n = Steps.told(steps, 2);
			return n < 0 ? super.getFrame() : n;
		}

		@Override
		public void setTitle(String title) {
			super.setTitle(title);
			Steps.mark(steps);
		}

		@Override
		public void setIgnoreFlush(boolean ignore) {
			Steps s = steps;
			if (s != null) s.ignoresFlush = ignore;
			super.setIgnoreFlush(ignore);
		}

		@Override
		public void flush() {
			Steps.end(steps);
			super.flush();
		}
	}

	/** The same as Image, for ImageJ's composites, and what drawing one takes. */
	private static final class Composite extends CompositeImage implements Shown {
		private volatile Steps steps;

		Composite(ImagePlus imp, int mode) {
			super(imp, mode);
		}

		@Override
		public ImageStack raw() {
			return super.getImageStack();
		}

		@Override
		public Steps steps(Opening opening) {
			return steps = new Steps(this, opening, super::setSlice);
		}

		@Override
		public void wheel(StackWindow window, MouseWheelEvent e) {
			steps.wheel(window, e);
		}

		@Override
		public boolean isRead() {
			Steps s = steps;
			return s != null && s.opening != null;
		}

		@Override
		public ImageStack getStack() {
			Steps.awaitOutside(steps);
			return handedOut(super.getStack(), ip);
		}

		@Override
		public ImageStack getImageStack() {
			Steps.awaitOutside(steps);
			return handedOut(super.getImageStack(), ip);
		}

		@Override
		public ImageProcessor getProcessor() {
			Steps.await(steps);
			return super.getProcessor();
		}

		@Override
		public ImageProcessor getProcessor(int channel) {
			Steps.await(steps);
			return super.getProcessor(channel);
		}

		@Override
		public ImageProcessor getChannelProcessor() {
			Steps.await(steps);
			return super.getChannelProcessor();
		}

		@Override
		public boolean lock() {
			Steps.await(steps);
			return super.lock();
		}

		@Override
		public boolean lockSilently() {
			Steps.await(steps);
			return super.lockSilently();
		}

		@Override
		public boolean isLocked() {
			// (a slider moved under a command: that step is made once the image is unlocked)
			return super.isLocked() && !(steps != null && Steps.isSliders());
		}

		@Override
		public int shown() {
			return super.getCurrentSlice();
		}

		@Override
		public void at(int[] p) {
			super.updatePosition(p[0], p[1], p[2]);
		}

		@Override
		public void updatePosition(int c, int z, int t) {
			if (!Steps.notesAhead(steps, c, z, t) && !Steps.notesShown(steps)) super.updatePosition(c, z, t);
		}

		@Override
		public void unlock() {
			super.unlock();
			Steps.unlocked(steps);
			unlocked(this);
		}

		@Override
		public double getDisplayRangeMin() {
			Steps.await(steps);
			return super.getDisplayRangeMin();
		}

		@Override
		public double getDisplayRangeMax() {
			Steps.await(steps);
			return super.getDisplayRangeMax();
		}

		// (they take the processor without getProcessor())
		@Override
		public ImageStatistics getRawStatistics() {
			Steps.await(steps);
			return super.getRawStatistics();
		}

		@Override
		public ImageStatistics getStatistics(int mOptions, int nBins, double histMin, double histMax) {
			Steps.await(steps);
			return super.getStatistics(mOptions, nBins, histMin, histMax);
		}

		@Override
		public void setSlice(int n) {
			Steps s = steps;
			if (s == null) super.setSlice(n);
			else s.to(n);
		}

		@Override
		public int getCurrentSlice() {
			int n = Steps.told(steps);
			return n < 0 ? super.getCurrentSlice() : n;
		}

		@Override
		public int getChannel() {
			int n = Steps.told(steps, 0);
			return n < 0 ? super.getChannel() : n;
		}

		@Override
		public int getSlice() {
			int n = Steps.told(steps, 1);
			return n < 0 ? super.getSlice() : n;
		}

		@Override
		public int getFrame() {
			int n = Steps.told(steps, 2);
			return n < 0 ? super.getFrame() : n;
		}

		@Override
		public void setTitle(String title) {
			super.setTitle(title);
			Steps.mark(steps);
		}

		@Override
		public void setIgnoreFlush(boolean ignore) {
			Steps s = steps;
			if (s != null) s.ignoresFlush = ignore;
			super.setIgnoreFlush(ignore);
		}

		@Override
		public void flush() {
			Steps.end(steps);
			super.flush();
		}

		@Override
		public void updateImage() {
			Steps s = steps;
			if (s == null || s.draws()) super.updateImage();
		}
	}

	// --- The steps through the image ---

	/**
	 * The steps through an image that is being read. ImageJ's setSlice holds the
	 * image's lock while it gets the plane's pixels: closing the window, and drawing,
	 * would wait for that on the event thread. So the planes are read first, and the
	 * step is made with them there. Until then the image is, for everybody, at the
	 * slice it shows: slice, channel, slice and frame, and pixels change together.
	 * <p>
	 * There are two kinds. The window's (its sliders, the wheel) are one target, the
	 * newest: a thread of ours goes there, past what is no longer wanted, once no
	 * command has the image. Everybody else's setSlice returns when its step is made,
	 * one at a time; it takes the target back, as a script goes on with its slice.
	 * (Not so a step of a command that has the image: those come before the steps
	 * that wait. Nor ImageJ's own as it plays the image, which go on from where the
	 * user goes.) Who cannot wait makes its step as ImageJ does, holding the image's
	 * lock.
	 * <p>
	 * Whoever locks the image or asks where it is waits for the steps that are to
	 * come by then, unless a command has the image, for whose end they wait
	 * themselves; and but for who made the last step, and goes on with its slice.
	 * <p>
	 * What is left: as ImageJ plays the image, single movements of a slider are lost
	 * when the player's step comes just then. Of a thousand about 2 at 24 steps a
	 * second, and 4 to 8 at 100; in ImageJ alone about 1.
	 */
	static final class Steps implements Runnable {
		private final ImagePlus imp;
		/** What reads it, or null once it is read. */
		private volatile Opening opening;
		/** ImageJ's setSlice. */
		private final IntConsumer set;
		// (written with the image's lock)
		/** The slice the window's steps are to go to, or 0, and the thread that goes there, or null. */
		private volatile int target;
		private volatile Thread goes;
		/** How many steps the window has asked for; at which of them the thread is, and up to which none is to come any more. */
		private long asked, at, settled;
		/** The slice that another's step under way leads to, or 0, and whose is or was the last. */
		private volatile int leads;
		private volatile Thread stepper;
		/** When that was over (System.nanoTime). */
		private long over;
		/** The thread of the window's sliders, once it has asked for a step. */
		private volatile Thread sliders;
		/** The slice that thread has noted for the step it asks for next (its own). */
		private int noted;
		/** Whether the event thread is in ImageJ's code for the wheel (its own). */
		private boolean inWheel;
		/** The image is flushed. */
		private volatile boolean closed;
		/** Whether ImageJ saves the image, which then outlives its window. */
		volatile boolean ignoresFlush;

		Steps(ImagePlus imp, Opening opening, IntConsumer set) {
			this.imp = imp;
			this.opening = opening;
			this.set = set;
		}

		/** Waits for the planes shown at slice n: every channel's of a composite. */
		private void fetch(int n) {
			fetch(n, null);
		}

		private boolean fetch(int n, BooleanSupplier leaves) {
			Opening o = opening;
			if (o == null || !isIn(n)) return true;
			int c = channels(), first = n - (n - 1) % c;
			for (int i = first; i < first + c; i++)
				if (!o.fetch(imp, i, leaves)) return false;
			return true;
		}

		private int channels() {
			return imp.getDisplayMode() == IJ.COMPOSITE ? imp.getNChannels() : 1;
		}

		private boolean isIn(int n) {
			return n >= 1 && n <= imp.getStackSize();
		}

		/** setSlice(n). On a closed image it does nothing, as ImageJ's. */
		void to(int n) {
			// (the window's: channel, slice and frame come with the step)
			boolean position = hasPosition() && window() != null, slider = isSliders() && (position || window() != null);
			if (slider || inWheel && EventQueue.isDispatchThread()) {
				// (as ImageJ plays the image, what the window notes is overwritten by its next step)
				goTo(slider && !animates() ? noted : n);
				if (slider) {
					// (it goes straight back to its wait, and would miss a movement that came since)
					sliders = Thread.currentThread();
					sliders.interrupt();
				}
				return;
			}
			try {
				if (!canWait() || !isIn(n)) {
					synchronized (imp) {
						// (one that goes back to where the image is may not know of the target)
						if (isIn(n) && n != ((Shown) imp).shown() && !imp.isLocked() && Thread.currentThread() != goes) takeBack();
						fetch(n);
						make(n, position);
					}
					return;
				}
				boolean under, interrupted = false, plays = plays();
				synchronized (imp) {
					while (leads > 0 && !imp.isLocked()) interrupted |= pause(imp);
					under = imp.isLocked();
					if (!under) {
						leads = n;
						stepper = plays ? null : Thread.currentThread();
					}
				}
				try {
					fetch(n);
					synchronized (imp) {
						while (!under && imp.isLocked() && !isClosed()) interrupted |= pause(imp);
						// (what the window asked for before, and meanwhile: made now, it would come
						// between this step and what the script does with its slice)
						if (!under && isIn(n) && !plays) takeBack();
						if (under || !isClosed()) make(n, position);
					}
				}
				finally {
					if (!under) synchronized (imp) {
						leads = 0;
						over = System.nanoTime();
						imp.notifyAll();
					}
					if (interrupted) Thread.currentThread().interrupt();
				}
			}
			catch (RuntimeException e) {
				if (!isCancelled(e)) throw e;
			}
		}

		private boolean animates() {
			ImageWindow w = imp.getWindow();
			return w instanceof StackWindow && ((StackWindow) w).getAnimate();
		}

		/** Whether the calling thread plays the image. (A script's or the user's "Next Slice" comes through the same class, and counts as that while the image is played.) */
		private boolean plays() {
			if (!animates()) return false;
			for (StackTraceElement e : new Throwable().getStackTrace())
				if (e.getClassName().equals("ij.plugin.Animator")) return true;
			return false;
		}

		/** The window's steps asked for until now are not made any more. The image's lock is held. */
		private void takeBack() {
			target = 0;
			settled = asked;
		}

		/** The step, with its planes there. The image's lock is held. */
		private void make(int n, boolean position) {
			if (isFlushed()) return;
			if (position && isIn(n)) ((Shown) imp).at(imp.convertIndexToPosition(n));
			set.accept(n);
		}

		/** Whether channel, slice and frame say which slice the window shows: of a hyperstack, and where one of them counts all slices. */
		private boolean hasPosition() {
			// (without a window only ImageJ sets them, and to ask for the number of channels can change what it sets)
			if (imp.getWindow() == null) return false;
			int size = imp.getStackSize();
			return imp.isDisplayedHyperStack() || imp.getNChannels() == size || imp.getNSlices() == size || imp.getNFrames() == size;
		}

		// --- The window's steps ---

		private void goTo(int n) {
			synchronized (imp) {
				if (!isIn(n) || isClosed()) return;
				if (leads == 0 && stepper != null && System.nanoTime() - over > 500_000_000L && pauses(stepper)) stepper = null;
				// (before the thread, which can take milliseconds to start: who asks where the image is meanwhile would not wait)
				target = n;
				asked++;
				if (goes != null) return;
				try {
					Runnable test = beforeThread;
					if (test != null) test.run();
					Thread t = new Thread(this, "PFV wheel");
					t.start(); // (it waits for the lock held here)
					goes = t;
				}
				finally {
					// (it could not be started: nobody is to wait for it)
					if (goes == null) takeBack();
				}
			}
		}

		/**
		 * Whether who made the last step waits, half a second later (see goTo): for
		 * the user, who goes elsewhere now, in a macro's waitForUser or its loop until
		 * a key is pressed, or for its next work. It then goes on where the user goes,
		 * as in ImageJ. One that pauses that long for another reason cannot be told
		 * from these, and gets the user's slice too; one that computes keeps its own.
		 */
		private static boolean pauses(Thread t) {
			Thread.State s = t.getState();
			return s == Thread.State.WAITING || s == Thread.State.TIMED_WAITING;
		}

		@Override
		public void run() {
			int n = 0;
			try {
				while ((n = next()) > 0) {
					final int to = n;
					// (a plane that cannot be read is waited for until the user goes elsewhere)
					if (!fetch(n, () -> target != to)) continue;
					synchronized (imp) {
						// (a command has the image, or another's step was asked for before)
						if ((leads > 0 || imp.isLocked()) && !isClosed()) {
							pause(imp);
							continue;
						}
						if (target == 0 || isClosed()) continue;
						boolean there = n == ((Shown) imp).shown();
						make(n, hasPosition());
						// (not before: who asks meanwhile would not wait)
						if (target == n) target = 0;
						settled = Math.max(settled, at);
						imp.notifyAll();
						// (each step has the event thread set a plain stack's slider, later: that of the
						// step before may have come since the user moved it back here, where no step is made)
						ImageWindow w = imp.getWindow();
						if (there && w instanceof StackWindow) ((StackWindow) w).updateSliceSelector();
					}
					imp.updateStatusbarValue();
				}
			}
			catch (RuntimeException e) {
				if (!isCancelled(e)) throw e;
			}
			finally {
				synchronized (imp) {
					// (the step failed: the slider may have been moved on meanwhile)
					if (goes == Thread.currentThread()) {
						int on = target;
						settled = Math.max(settled, at);
						rests();
						if (on != n) goTo(on);
					}
				}
			}
		}

		private int next() {
			synchronized (imp) {
				if (target == 0 || isClosed()) rests();
				at = asked;
				return target;
			}
		}

		private void rests() {
			target = 0;
			goes = null;
			imp.notifyAll();
		}

		/** Whether this is the thread of a window's sliders. */
		static boolean isSliders() {
			return Thread.currentThread().getName().equals("zSelector");
		}

		/** The method of ImageJ's window that called the image, or null ("" for what the window does later). */
		private static String window() {
			StackTraceElement[] calls = new Throwable().getStackTrace();
			int i = 0;
			while (i < calls.length && calls[i].getClassName().startsWith(Opening.class.getName() + "$")) i++;
			if (i == calls.length || !calls[i].getClassName().startsWith("ij.gui.StackWindow")) return null;
			return calls[i].getClassName().equals("ij.gui.StackWindow") ? calls[i].getMethodName() : "";
		}

		/** Whether the window notes channel, slice and frame for a step that it asks for next: they are noted when that is made. */
		static boolean notesAhead(Steps s, int c, int z, int t) {
			if (s == null) return false;
			int n = s.imp.getStackIndex(c, z, t);
			boolean elsewhere = n != ((Shown) s.imp).shown(), slider = isSliders();
			if (!elsewhere && !slider || window() == null) return false;
			// (newer than the slice it asks for if the slider was moved between ImageJ's look at
			// that and its "slice = 0", which loses the movement. A plain stack's z counts all slices)
			if (slider) s.noted = s.imp.isDisplayedHyperStack() ? n : z;
			return elsewhere;
		}

		/**
		 * Notes channel, slice and frame of a plain stack that a script has moved:
		 * those of the slice shown. (ImageJ's setPosition notes its own after its
		 * step, without the image's lock: another step can have come in between.)
		 */
		static boolean notesShown(Steps s) {
			if (s == null || !s.hasPosition() || s.imp.isDisplayedHyperStack() || window() != null) return false;
			synchronized (s.imp) {
				Shown shown = (Shown) s.imp;
				if (!s.isIn(shown.shown())) return false;
				shown.at(s.imp.convertIndexToPosition(shown.shown()));
				return true;
			}
		}

		/**
		 * Where the image is for who asks: -1, where it is. The window's own code is
		 * told where its steps lead, or, before it leaves out a step to where the image
		 * is, 0: nowhere, as that is a step too after those that are to come.
		 */
		static int told(Steps s) {
			if (s == null) return -1;
			boolean events = EventQueue.isDispatchThread();
			int to = s.where();
			if (events && s.inWheel) return to > 0 ? to : -1;
			// (of the window's code on the event thread, what matters while no step is to come has its lock)
			if (to > 0 || isSliders() || events && s.holdsWindow()) {
				String by = window();
				if (by != null) {
					// (a slider was moved, and its thread may be on its way to its wait, where nobody tells it)
					Thread t = s.sliders;
					if (t != null && by.equals("adjustmentValueChanged")) t.interrupt();
					if (by.equals("adjustmentValueChanged") || by.equals("run") || by.equals("setPosition") && s.isToCome()) return 0;
					return by.isEmpty() && to > 0 ? to : -1;
				}
			}
			await(s);
			return -1;
		}

		/** The same as channel (axis 0), slice or frame. */
		static int told(Steps s, int axis) {
			int n = told(s);
			return n > 0 && n <= s.imp.getStackSize() ? s.imp.convertIndexToPosition(n)[axis] : n;
		}

		/** The mouse wheel over the window: ImageJ's code says where each tick leads, and would go there on the event thread, one after the other. */
		void wheel(StackWindow window, MouseWheelEvent e) {
			// (it takes the window's lock and then the image's, where a command that locks or
			// unlocks the image takes the image's first: each can end up waiting for the
			// other, for good. So the image's comes first here too, but for zooming)
			if (Background.zooms(window, e)) window.mouseWheelMoved(e);
			else synchronized (imp) {
				inWheel = true;
				try {
					window.mouseWheelMoved(e);
				}
				finally {
					inWheel = false;
				}
			}
		}

		// --- Those who wait for steps ---

		/** Where the steps to come lead, or 0. */
		private int where() {
			int n = target;
			return n > 0 ? n : leads;
		}

		private boolean isToCome() {
			return where() > 0;
		}

		private boolean isFlushed() {
			Opening o = opening;
			return closed || o != null && o.isEnded();
		}

		/** Its window is closed, or it could not be read: no step is made any more. */
		private boolean isClosed() {
			ImageWindow w = imp.getWindow();
			return isFlushed() || w != null && w.isClosed();
		}

		/** Whether the calling thread may wait for others: not the event thread, nor who has the image's or the window's lock, without which a command may not come to its end, nor who reads the image. */
		private boolean canWait() {
			Thread t = Thread.currentThread();
			Opening o = opening;
			return !EventQueue.isDispatchThread() && !Thread.holdsLock(imp) && !holdsWindow() && t != goes && (o == null || t != o.opener);
		}

		private boolean holdsWindow() {
			ImageWindow w = imp.getWindow();
			return w != null && Thread.holdsLock(w);
		}

		/** Waits for the steps to come, but not for those asked for meanwhile: a hand that drags a slider on and on would hold a command up. */
		static void await(Steps s) {
			if (s == null || !s.isToCome() || Thread.currentThread() == s.stepper || !s.canWait()) return;
			boolean interrupted = false;
			synchronized (s.imp) {
				boolean led = s.leads > 0;
				long over = s.over, asked = s.asked;
				while ((led && s.over == over || s.target > 0 && s.settled < asked) && !s.imp.isLocked() && !s.isClosed()) interrupted |= pause(s.imp);
			}
			if (interrupted) Thread.currentThread().interrupt();
		}

		/** The same for what ImageJ's window asks too, on its way to the next step, and HeapFit for another image. */
		static void awaitOutside(Steps s) {
			if (s != null && s.isToCome() && s.canWait() && !fromWindow() && !fromHeapFit()) await(s);
		}

		/** The image was unlocked: for the steps that wait for that. */
		static void unlocked(Steps s) {
			if (s != null) synchronized (s.imp) {
				s.imp.notifyAll();
			}
		}

		/** The image is flushed: closed, unless a command or a save goes on with it. */
		static void end(Steps s) {
			if (s == null || s.ignoresFlush || s.imp.isLocked()) return;
			Opening o = s.opening;
			if (o != null) o.end();
			s.closed = true;
			unlocked(s);
		}

		/** The image is read: its planes are not waited for any more. */
		void readIsOver() {
			opening = null;
		}

		/** Whether a composite may be drawn now, after waiting for its planes. */
		boolean draws() {
			// (else the plane of its one channel is there, as the step has fetched it)
			if (channels() == 1) return true;
			try {
				fetch(imp.getStackIndex(1, imp.getZ(), imp.getT()));
				return true;
			}
			catch (RuntimeException e) {
				if (!isCancelled(e)) throw e;
				return false;
			}
		}

		/** The title was set, without the mark. */
		static void mark(Steps s) {
			Opening o = s == null ? null : s.opening;
			if (o != null && EventQueue.isDispatchThread()) o.mark();
		}
	}
}
