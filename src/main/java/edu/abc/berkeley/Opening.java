package edu.abc.berkeley;

import java.awt.Component;
import java.awt.EventQueue;
import java.awt.Graphics;
import java.awt.Toolkit;
import java.awt.event.MouseWheelEvent;
import java.awt.event.MouseWheelListener;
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
import ij.gui.ImageWindow;
import ij.gui.StackWindow;
import ij.process.ImageProcessor;
import ij.process.ImageStatistics;

/**
 * An image that is shown with its first plane while the rest is read behind it
 * (the ImageJ preference {@link #KEY}, off by default).
 * <p>
 * Two reads that know nothing of each other: the whole image, in one piece as
 * it is read without this, so as fast, by the thread that opens it; and the
 * planes the window shows meanwhile, by a virtual stack of the same file. A
 * plane enters the image's stack once, complete, and stays: with what the user
 * has changed in it.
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
 * lives; and the steps through the image wait before they take the image's lock,
 * not with it.
 * <p>
 * No step may change the slice of an image that a command has: see {@link Steps}.
 */
final class Opening implements ProgressEstimator.Follower {
	/** The ImageJ preference: true or false. */
	static final String KEY = "pfv.firstPlane";

	// The smallest image, in bytes, that opens this way (settable for tests); and
	// for tests: run by the opening thread before the whole read, and before a
	// plane is read for the window; and shows the image, in place of its show()
	static volatile long least = 1L << 30;
	static volatile Runnable beforeRead, beforePlane;
	static volatile Consumer<ImagePlus> showsForTests;

	/** Whether the user has set that images dropped on the plugin's window open this way. */
	static boolean isWanted() {
		return Prefs.get(KEY, false);
	}

	/** Whether imp is shown and its planes are still being read. */
	static boolean isRead(ImagePlus imp) {
		return imp instanceof Shown && ((Shown) imp).isRead();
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
	/** The planes that may be in the heap beside the whole read's, and those of them in the stack. */
	private final int beside;
	private int shown;
	/** The image could not be shown while it was read: that is tried again afterwards. */
	private boolean showAgain;
	/** The image could not get its virtual stack, as its plane could not be read. */
	private volatile boolean turnsLater;
	/** Ends the whole read when the image is closed. */
	private final StopFlag stop = new StopFlag();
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
		// (every plane, if there is room, and beside the last of them what the reader
		// keeps at least: two blocks of up to 8 channels, and slice 1's)
		int beside = (int) Math.min(planes + 17, HeapFit.eighth() / each);
		HeapFit.Claim heap = HeapFit.claim(planes, planeBytes, beside * each);
		if (heap == null) return null;
		Opening o = null;
		try {
			ParallelVirtualStack early = source.get();
			// (room for a second plane beside the first, and what the reader keeps)
			if (early.blockWithin(beside - 2) > 0) o = new Opening(width, height, (int) planes, planeBytes, beside, heap, early);
			return o;
		}
		finally {
			if (o == null) heap.release();
		}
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
			heap.release();
		}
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
		if (test != null) test.accept(imp);
		else imp.show();
		ImageWindow w = imp.getWindow();
		if (!(w instanceof StackWindow)) return;
		w.removeMouseWheelListener((StackWindow) w);
		w.addMouseWheelListener(e -> ((Shown) imp).wheel((StackWindow) w, e));
		mark();
	}

	// --- The end of the read ---

	/** Puts the planes read into the stack, but where one is already. */
	private synchronized void whole(Object[] planes) {
		if (state != State.READ) return;
		for (int n = 1; n <= planes.length; n++)
			if (stack.at(n) == null) stack.put(planes[n - 1], n);
		state = State.WHOLE;
		stack.opening = null;
		notifyAll();
	}

	/** The heap ran short after all: imp gets the virtual stack for its stack; false if it was closed. */
	private boolean goesVirtual(ImagePlus imp) {
		synchronized (this) {
			if (state != State.READ) return false;
			early.setColorModel(stack.getColorModel());
			early.setMaxBlockPlanes(ParallelVirtualStack.BLOCK_PLANES);
			state = State.VIRTUAL;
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
					early.getPixels(imp.getCurrentSlice());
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
		notifyAll();
		stop.raise();
		return true;
	}

	// --- Waiting ---

	/** As ImageJ ends a command that is cancelled: without a message. */
	private static RuntimeException cancelled() {
		return new RuntimeException(Macro.MACRO_CANCELED);
	}

	static boolean isCancelled(RuntimeException e) {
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
		if (Thread.currentThread() == opener) return;
		boolean interrupted = false;
		while (isRead()) {
			synchronized (this) {
				if (state != State.READ) break;
				if (waits == 0) waits = System.nanoTime();
				// (with the heap full Java can end a thread without its last lines: see HeapFit)
				if (!opener.isAlive()) end();
				else interrupted |= pause(this);
			}
			if (EventQueue.isDispatchThread()) drawProgress();
		}
		if (interrupted) Thread.currentThread().interrupt();
		if (isEnded()) throw cancelled();
	}

	/** Waits on lock, which is held, for a while at most; whether it was interrupted. */
	private static boolean pause(Object lock) {
		try {
			lock.wait(500);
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
		ParallelVirtualStack source;
		int block;
		boolean alone; // no read of the whole image to wait for
		synchronized (this) {
			Object p = stack.at(n);
			if (p != null) return p;
			if (state == State.ENDED) throw cancelled();
			source = early;
			alone = state != State.READ;
			block = state == State.VIRTUAL ? ParallelVirtualStack.BLOCK_PLANES : Math.max(alone ? 1 : 0, block(n));
		}
		if (block == 0) {
			awaitWhole();
			return plane(n);
		}
		Runnable test = beforePlane;
		if (test != null) test.run();
		Object p;
		try {
			synchronized (source) {
				source.setMaxBlockPlanes(block);
				// (the progress bar is the whole read's)
				p = ProgressEstimator.quietly(() -> source.getPixels(n));
			}
		}
		catch (RuntimeException | OutOfMemoryError e) {
			if (alone) {
				source.tellFailedStep(e);
				throw e;
			}
			awaitWhole();
			return plane(n);
		}
		synchronized (this) {
			Object there = stack.at(n);
			if (there != null) return there;
			if (state == State.ENDED) throw cancelled();
			stack.put(p, n);
			shown++;
			if (turnsLater) {
				turnsLater = false;
				EventQueue.invokeLater(turning(image));
			}
			return p;
		}
	}

	/**
	 * The planes to read at once for plane n: few after a jump, as they slow
	 * the whole read, more while the user travels (a plane seen before is there,
	 * and not asked for here: going back and forth is no travel), and fewer of
	 * large planes, as the user waits for their bytes. 0 once the heap for them
	 * is used up.
	 */
	private int block(int n) {
		int step = n - last;
		travelled = Math.abs(step) <= 16 || step == lastStep ? travelled + 1 : 0;
		last = n;
		lastStep = step;
		int grown = travelled < 8 ? 1 : travelled < 16 ? 2 : 4;
		long planes = Math.max(1, Math.min(4 * grown, (64L << 20) * grown / planeBytes));
		return (int) Math.min(planes, early.blockWithin(beside - shown - 1));
	}

	/** Whether imp, whose steps these are, still needs its planes read: it has this stack, and not all of it yet. */
	private boolean reads(ImagePlus imp) {
		return isRead() && ((Shown) imp).raw() == stack;
	}

	/** Waits for plane n, for a step or a drawing of imp. */
	private void fetch(ImagePlus imp, int n) {
		if (!reads(imp)) return;
		try {
			plane(n);
		}
		catch (IllegalArgumentException e) {
			// (the read has ended meanwhile, and a command that waited for it has taken planes away)
			if (reads(imp)) throw e;
		}
	}

	/** Whether count planes from n on are there. */
	private synchronized boolean has(int n, int count) {
		for (int i = n; i < n + count; i++)
			if (stack.at(i) == null) return false;
		return true;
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
		percent = (int) (100 * part);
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

		private Planes(int width, int height, int planes, Opening opening) {
			super(width, height, planes);
			this.opening = opening;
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
			return o != null ? o.plane(n) : super.getPixels(n);
		}

		@Override
		public ImageProcessor getProcessor(int n) {
			need(n, n);
			return super.getProcessor(n);
		}

		@Override
		public void setPixels(Object pixels, int n) {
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
			need(z0 + 1, z0 + d);
			return super.getVoxels(x0, y0, z0, w, h, d, voxels);
		}

		@Override
		public float[] getVoxels(int x0, int y0, int z0, int w, int h, int d, float[] voxels, int channel) {
			need(z0 + 1, z0 + d);
			return super.getVoxels(x0, y0, z0, w, h, d, voxels, channel);
		}

		@Override
		public void setVoxels(int x0, int y0, int z0, int w, int h, int d, float[] voxels) {
			need(z0 + 1, z0 + d);
			super.setVoxels(x0, y0, z0, w, h, d, voxels);
		}

		@Override
		public void setVoxels(int x0, int y0, int z0, int w, int h, int d, float[] voxels, int channel) {
			need(z0 + 1, z0 + d);
			super.setVoxels(x0, y0, z0, w, h, d, voxels, channel);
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

	/** ImageJ's image, or its composite, being opened. Once it is read, it is what its superclass is. */
	interface Shown {
		/** Its stack, whether it is complete or not. */
		ImageStack raw();

		/** From now on opening reads it; null: it has been read, and no step is under way any more. */
		Steps steps(Opening opening);

		/** The mouse wheel over its window. */
		void wheel(StackWindow window, MouseWheelEvent e);

		/** Whether its planes are still being read. */
		boolean isRead();
	}

	/** The image with the title and the stack, numbered in turn. */
	static ImagePlus image(String title, ImageStack stack) {
		ImagePlus imp = FolderPrefetch.newImage(Image::new);
		imp.setStack(title, stack);
		return imp;
	}

	/** new CompositeImage(imp, mode), numbered in turn. */
	static ImagePlus composite(ImagePlus imp, int mode) {
		return FolderPrefetch.newImage(() -> imp instanceof Image ? new Composite(imp, mode) : new CompositeImage(imp, mode));
	}

	private static final class Image extends ImagePlus implements Shown {
		private volatile Steps steps;

		@Override
		public ImageStack raw() {
			return super.getImageStack();
		}

		@Override
		public Steps steps(Opening opening) {
			return steps = opening == null ? null : new Steps(this, opening, super::setSlice);
		}

		@Override
		public void wheel(StackWindow window, MouseWheelEvent e) {
			Steps.wheel(steps, this, window, e);
		}

		@Override
		public boolean isRead() {
			Steps s = steps;
			return s != null && !s.over;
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
			return Steps.lock(steps, super::lock);
		}

		@Override
		public boolean lockSilently() {
			return Steps.lock(steps, super::lockSilently);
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
			Steps.slide(this, n, slice -> {
				Steps s = steps;
				if (s == null || !s.to(slice)) super.setSlice(slice);
			});
		}

		@Override
		public int getCurrentSlice() {
			if (Steps.asksInVain(steps)) return 0;
			int n = Steps.ahead(steps);
			return n > 0 ? n : super.getCurrentSlice();
		}

		// (for the wheel's next tick, as getCurrentSlice)
		@Override
		public int getChannel() {
			int n = Steps.ahead(steps, 0);
			return n > 0 ? n : super.getChannel();
		}

		@Override
		public int getSlice() {
			int n = Steps.ahead(steps, 1);
			return n > 0 ? n : super.getSlice();
		}

		@Override
		public int getFrame() {
			int n = Steps.ahead(steps, 2);
			return n > 0 ? n : super.getFrame();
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
			return steps = opening == null ? null : new Steps(this, opening, super::setSlice);
		}

		@Override
		public void wheel(StackWindow window, MouseWheelEvent e) {
			Steps.wheel(steps, this, window, e);
		}

		@Override
		public boolean isRead() {
			Steps s = steps;
			return s != null && !s.over;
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
			return Steps.lock(steps, super::lock);
		}

		@Override
		public boolean lockSilently() {
			return Steps.lock(steps, super::lockSilently);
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
			Steps.slide(this, n, slice -> {
				Steps s = steps;
				if (s == null || !s.to(slice)) super.setSlice(slice);
			});
		}

		@Override
		public int getCurrentSlice() {
			if (Steps.asksInVain(steps)) return 0;
			int n = Steps.ahead(steps);
			return n > 0 ? n : super.getCurrentSlice();
		}

		// (for the wheel's next tick, as getCurrentSlice)
		@Override
		public int getChannel() {
			int n = Steps.ahead(steps, 0);
			return n > 0 ? n : super.getChannel();
		}

		@Override
		public int getSlice() {
			int n = Steps.ahead(steps, 1);
			return n > 0 ? n : super.getSlice();
		}

		@Override
		public int getFrame() {
			int n = Steps.ahead(steps, 2);
			return n > 0 ? n : super.getFrame();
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
			if (s == null || s.draws(img != null)) super.updateImage();
		}
	}

	// --- The steps through the image ---

	/**
	 * The steps through an image that is being read. ImageJ's setSlice holds the
	 * image's lock while it gets the plane's pixels, and by then is at the new
	 * slice: closing the window, and drawing a composite, would wait for the
	 * lock on the event thread, and a read that failed would leave the pixels of
	 * the slice before at the new one. So the planes are waited for first, and
	 * the step is made with them there.
	 * <p>
	 * That is later than ImageJ makes it, and it may not come under a command: it
	 * would put another plane's pixels into the processor the command works on.
	 * So whoever locks the image, or asks for its processor, stack or slice,
	 * first waits for the steps under way, also for those that outlast the read.
	 * A caller that cannot wait (the event thread; one that has the image's or
	 * the window's monitor, which the step needs) locks it at once, and the
	 * steps under way are refused: the wheel's, whose next tick comes, and the
	 * event thread's are given up; a script's, which goes on as if its slice were
	 * there, and the slider's or a key's are made once the image is unlocked.
	 * <p>
	 * The waits end. A step under way waits for its plane, by its own read of it
	 * (also after the whole read has ended), and for no command. One that waits
	 * for the unlock is not under way, so nobody here waits for it. A circle needs
	 * a command that locks the image while the step is under way, and then wants
	 * something else that the script holds: another image's lock, a monitor, its
	 * end. Closing the image ends the waits for the unlock, and those for steps
	 * too unless a command has the image: then they last as long as the step's
	 * own read.
	 */
	static final class Steps implements Runnable {
		private final ImagePlus imp;
		private final Opening opening;
		/** ImageJ's setSlice. */
		private final IntConsumer set;
		/** Steps begun and not made yet, and those of them being made (guarded by this). */
		private int underWay, making;
		/** Steps refused that wait for the unlock: the image keeps this until they are over (guarded by this). */
		private int waiting;
		/** The steps asked for so far, where the last of them leads, and the latest that was made (guarded by this). */
		private int asked, leads, latest;
		/** How often the image has been locked, and that as the wheel's last tick began (guarded by this). */
		private int locks, locksAtTick;
		/** The read is over. */
		volatile boolean over;
		/** ... and so are the steps: the image has let go of this (guarded by this). */
		private boolean gone;
		/** The image is flushed. */
		private volatile boolean closed;
		/** The wheel's thread, or null, and the slice it goes to (guarded by this). */
		private Thread goes;
		private int target;
		/** How often the image had been locked as the tick to it began. */
		private int targetLocks;
		private int targetAsked;
		/** Whether the event thread is in ImageJ's code for the wheel (guarded by this). */
		private boolean inWheel;
		/** Whether ImageJ saves the image, which then outlives its window. */
		volatile boolean ignoresFlush;

		Steps(ImagePlus imp, Opening opening, IntConsumer set) {
			this.imp = imp;
			this.opening = opening;
			this.set = set;
		}

		/** Waits for the planes shown at slice n: every channel's of a composite. */
		private void fetch(int n) {
			int c = channels(), first = n - (n - 1) % c;
			for (int i = first; i < first + c; i++) opening.fetch(imp, i);
		}

		private int channels() {
			return imp.getDisplayMode() == IJ.COMPOSITE ? imp.getNChannels() : 1;
		}

		/** setSlice(n), or false if ImageJ's is to make it: the steps are over. On a closed image it does nothing, as ImageJ's. */
		boolean to(int n) {
			// (the window notes channel, slice and frame before it calls this; a script's setSlice leaves them)
			// (asked once, as a command can take the window away while the step waits)
			boolean noted = hasPosition() && imp.getStackIndex(imp.getC(), imp.getZ(), imp.getT()) == n;
			int number;
			synchronized (this) {
				number = ++asked;
				leads = n;
			}
			for (boolean again = false;;) {
				int before;
				synchronized (this) {
					// (looked at with the count of the locks: a lock from here on refuses it once more)
					if (again) {
						awaitUnlock();
						waiting--;
						// (a command may go on with a closed image)
						if (isClosed()) {
							letGo();
							return true;
						}
					}
					if (gone) return false;
					if (EventQueue.isDispatchThread() && inWheel) {
						later(n, number);
						return true;
					}
					before = locks;
					underWay++;
				}
				again = false;
				try {
					again = !to(n, number, noted, before) && !isClosed() && !hasWhatCommandsNeed();
				}
				finally {
					synchronized (this) {
						if (again) waiting++;
						ended();
					}
				}
				if (!again) return true;
			}
		}

		/**
		 * setSlice(n) by step; on the thread of the window's sliders so that the image
		 * ends where they do. That thread waits to be told of a movement and misses
		 * those during a step: the image would stay where the slider was then. It
		 * goes straight back to that wait, so an interrupt ends the wait at once, and
		 * does nothing else: the thread looks again. What it finds is the slice of the
		 * last event, and there is none when a hyperstack's slider goes back to where
		 * the step was leading. But it has just noted where the sliders are, and that
		 * counts. Not so a plain stack's slider: ImageJ sets it to the slice of each
		 * step, back from where the user has it, and it may have noted that.
		 */
		static void slide(ImagePlus imp, int n, IntConsumer step) {
			if (!isSliders()) {
				step.accept(n);
				return;
			}
			if (imp.isDisplayedHyperStack()) n = imp.getStackIndex(imp.getC(), imp.getZ(), imp.getT());
			else if (hasPosition(imp) && n <= imp.getStackSize()) {
				int[] p = imp.convertIndexToPosition(n);
				imp.updatePosition(p[0], p[1], p[2]);
			}
			step.accept(n);
			Thread.currentThread().interrupt();
		}

		private boolean hasPosition() {
			return hasPosition(imp);
		}

		/** Whether channel, slice and frame say which slice the window shows: of a hyperstack, and where one of them counts all slices. */
		private static boolean hasPosition(ImagePlus imp) {
			// (without a window only ImageJ sets them, and to ask for the number of channels can change what it sets)
			if (imp.getWindow() == null) return false;
			int size = imp.getStackSize();
			return imp.isDisplayedHyperStack() || imp.getNChannels() == size || imp.getNSlices() == size || imp.getNFrames() == size;
		}

		/**
		 * Whether this step is one that the thread of the window's sliders makes by
		 * itself. Exactly these calls, not a listener's or a plugin's on the same
		 * thread, which could go on to read a file that an interrupt closes.
		 */
		private static boolean isSliders() {
			if (!Thread.currentThread().getName().equals("zSelector")) return false;
			StackTraceElement[] calls = new Throwable().getStackTrace();
			int i = 0;
			while (i < calls.length && calls[i].getClassName().startsWith(Opening.class.getName())) i++;
			for (String method : new String[] { "setSlice", "run" })
				if (i == calls.length || !calls[i].getClassName().equals("ij.gui.StackWindow") || !calls[i++].getMethodName().equals(method)) return false;
			// (nor a window of a plugin that has work of its own after ImageJ's)
			return i < calls.length && calls[i].getClassName().equals("java.lang.Thread");
		}

		/** Waits until no command has the image, or it is closed. this held. */
		private void awaitUnlock() {
			boolean interrupted = false;
			while (imp.isLocked() && !isClosed()) interrupted |= pause(this);
			if (interrupted) Thread.currentThread().interrupt();
		}

		/** The image was unlocked: for the steps that wait for that. */
		static void unlocked(Steps s) {
			if (s == null) return;
			synchronized (s) {
				s.notifyAll();
			}
		}

		private boolean isFlushed() {
			return closed || opening.isEnded();
		}

		/** Its window is closed, or it could not be read: no step is made any more. */
		private boolean isClosed() {
			ImageWindow w = imp.getWindow();
			return isFlushed() || w != null && w.isClosed();
		}

		/** Whether the calling thread is the event thread or has the image's or the window's monitor, without which a command may not come to its end. */
		private boolean hasWhatCommandsNeed() {
			ImageWindow w = imp.getWindow();
			return EventQueue.isDispatchThread() || Thread.holdsLock(imp) || w != null && Thread.holdsLock(w);
		}

		/** A step under way, begun when the image had been locked so many times. False if it was refused. */
		private boolean to(int n, int number, boolean noted, int locksBefore) {
			try {
				boolean there = false;
				try {
					if (n >= 1 && n <= imp.getStackSize()) fetch(n);
					there = true;
				}
				finally {
					if (!there && noted) synchronized (imp) {
						putBack();
					}
				}
				synchronized (imp) {
					// (its plane took longer than that of a step asked for later: in their order, the image would be there now too)
					if (isPassed(number)) return true;
					if (!begins(locksBefore)) {
						if (noted) putBack();
						return false;
					}
					try {
						// (another step may have come in between, or a command that took planes away)
						if (noted && n >= 1 && n <= imp.getStackSize()) {
							int[] p = imp.convertIndexToPosition(n);
							imp.updatePosition(p[0], p[1], p[2]);
						}
						set.accept(n);
					}
					finally {
						made(number);
					}
				}
			}
			catch (RuntimeException e) {
				if (!isCancelled(e)) throw e;
			}
			return true;
		}

		/** Whether a step may be made now: not under a command that locked the image since, nor on a closed image, whose steps are not waited for. */
		private synchronized boolean begins(int locksBefore) {
			if (isFlushed() || locks != locksBefore && imp.isLocked()) return false;
			making++;
			return true;
		}

		private synchronized boolean isPassed(int number) {
			return number < latest;
		}

		private synchronized void made(int number) {
			latest = number;
			making--;
			notifyAll();
		}

		private synchronized void ended() {
			underWay--;
			notifyAll();
			letGo();
		}

		/** The read is over: with the last step under way, the image is what its superclass is. */
		synchronized void readIsOver() {
			over = true;
			letGo();
		}

		private void letGo() {
			if (!over || underWay > 0 || waiting > 0 || inWheel || gone) return;
			gone = true;
			((Shown) imp).steps(null);
		}

		/** ... or waits for the unlock. */
		private synchronized boolean isToCome() {
			return underWay + waiting > 0;
		}

		private synchronized boolean isUnderWay() {
			return underWay > 0;
		}

		/** Whether a command that waits for the steps has to go on waiting. */
		private synchronized boolean holdsUp() {
			return making > 0 || underWay > 0 && !isFlushed();
		}

		/** Whether the calling thread can wait for the steps: see above. */
		private boolean canWait() {
			Thread t = Thread.currentThread();
			if (hasWhatCommandsNeed()) return false;
			// (it has the image: the steps begun before are given up)
			if (imp.isLocked() && !imp.isLockedByAnotherThread()) return false;
			synchronized (this) {
				return t != goes && (over || t != opening.opener);
			}
		}

		/** Waits for the steps under way, if the calling thread can: whoever asks for the image's processor would act on the slice before. */
		static void await(Steps s) {
			if (s == null || !s.isUnderWay() || !s.canWait()) return;
			boolean interrupted = false;
			synchronized (s) {
				while (s.holdsUp()) interrupted |= pause(s);
			}
			if (interrupted) Thread.currentThread().interrupt();
		}

		/** The same for what ImageJ's window asks too, on its way to the next step, and HeapFit for another image. */
		static void awaitOutside(Steps s) {
			if (s != null && s.isUnderWay() && s.canWait() && !fromWindow() && !fromHeapFit()) await(s);
		}

		/** What lock gives, one of ImageJ's two: with no step under way, or else those are given up. */
		static boolean lock(Steps s, BooleanSupplier lock) {
			if (s == null) return lock.getAsBoolean();
			boolean waits = s.canWait();
			for (;;) {
				await(s);
				synchronized (s.imp) {
					if (waits && s.holdsUp()) continue; // (one has begun since)
					boolean locked = lock.getAsBoolean();
					if (locked) s.locked();
					return locked;
				}
			}
		}

		/** The image was locked. Its monitor is held. */
		private synchronized void locked() {
			locks++;
			// (the window has noted where the steps now given up were to lead)
			if (underWay > 0 && !inWheel && hasPosition()) putBack();
		}

		/** The position, noted for a step that is not made, is the slice's again. The image's monitor is held. */
		private void putBack() {
			// (a command may go on with an image that could not be read, or has no window any more)
			int n = imp.getCurrentSlice();
			if (n < 1 || n > imp.getStackSize()) return;
			int[] p = imp.convertIndexToPosition(n);
			imp.updatePosition(p[0], p[1], p[2]);
		}

		/** The image is flushed: closed, unless a command or a save goes on with it. */
		static void end(Steps s) {
			if (s == null || s.ignoresFlush || s.imp.isLocked()) return;
			s.opening.end();
			synchronized (s) {
				s.closed = true;
				s.notifyAll();
			}
		}

		/**
		 * Whether a composite may be drawn now, after waiting for its planes. The
		 * event thread does not wait if there is a drawing already (drawn): the
		 * step to these planes, which is under way, draws them.
		 */
		boolean draws(boolean drawn) {
			int c = channels(), n = imp.getStackIndex(1, imp.getSlice(), imp.getFrame());
			if (c == 1) return true;
			if (drawn && EventQueue.isDispatchThread() && isUnderWay() && opening.reads(imp) && !opening.has(n, c)) return false;
			try {
				fetch(n);
				return true;
			}
			catch (RuntimeException e) {
				if (!isCancelled(e)) throw e;
				return false;
			}
		}

		// --- The mouse wheel ---

		/**
		 * ImageJ makes the wheel's steps on the event thread, one after the
		 * other: 40 quick ticks over large planes from slow storage, and Fiji
		 * stands still for seconds. While the image is read, ImageJ's code says
		 * where each tick leads, and a thread of its own goes to where the wheel
		 * is by then, past the planes in between.
		 */
		static void wheel(Steps s, ImagePlus imp, StackWindow window, MouseWheelEvent e) {
			if (s != null && s.wheels(true)) {
				try {
					window.mouseWheelMoved(e);
				}
				finally {
					s.wheels(false);
				}
			}
			// Once it is read, ImageJ makes the step here. It takes the window's lock
			// and then the image's, where a command that locks or unlocks the image
			// takes the image's first: each can end up waiting for the other, for
			// good. So the image's comes first here too (but for zooming, without steps)
			else if (IJ.shiftKeyDown() || e.isControlDown() && !window.isHyperStack()) window.mouseWheelMoved(e);
			else synchronized (imp) {
				window.mouseWheelMoved(e);
			}
		}

		/** The event thread enters ImageJ's code for the wheel (false: the steps are over), or leaves it. */
		private synchronized boolean wheels(boolean in) {
			if (gone) return false;
			inWheel = in;
			locksAtTick = locks;
			letGo();
			return true;
		}

		/** The title was set, without the mark. */
		static void mark(Steps s) {
			if (s != null && EventQueue.isDispatchThread()) s.opening.mark();
		}

		/**
		 * For the next tick of the wheel: where the steps that are to come lead, or 0.
		 * Others wait until those are made.
		 */
		static int ahead(Steps s) {
			return ahead(s, false);
		}

		private static int ahead(Steps s, boolean slid) {
			if (s == null) return 0;
			awaitOutside(s);
			if (!EventQueue.isDispatchThread()) return 0;
			synchronized (s) {
				return s.isToCome() && (s.inWheel || slid) ? s.leads : 0;
			}
		}

		/**
		 * Whether the window's setPosition asks for the present slice while steps are to
		 * come: it leaves out a step there, but it is one, after those.
		 */
		static boolean asksInVain(Steps s) {
			return s != null && s.isToCome() && isIn("setPosition");
		}

		/** Whether it is this method of ImageJ's window that asks the image, and nobody further in. */
		private static boolean isIn(String method) {
			StackTraceElement[] calls = new Throwable().getStackTrace();
			int i = 0;
			while (i < calls.length && calls[i].getClassName().equals(Steps.class.getName())) i++;
			// (then the image's method)
			return ++i < calls.length && calls[i].getClassName().equals("ij.gui.StackWindow") && calls[i].getMethodName().equals(method);
		}

		/**
		 * The same as channel (axis 0), slice or frame; also for a movement of a
		 * hyperstack's slider, which ImageJ leaves out if it leads to the present one.
		 */
		static int ahead(Steps s, int axis) {
			int n = ahead(s, s != null && s.isToCome() && isIn("adjustmentValueChanged"));
			return n > 0 && n <= s.imp.getStackSize() ? s.imp.convertIndexToPosition(n)[axis] : 0;
		}

		/** this held. */
		private void later(int n, int number) {
			target = n;
			targetAsked = number;
			targetLocks = locksAtTick;
			if (goes != null) return;
			Thread t = new Thread(this, "PFV wheel");
			t.start();
			goes = t;
			underWay++;
		}

		@Override
		public void run() {
			for (boolean there = false; !there;) {
				int n, number, before;
				synchronized (this) {
					n = target;
					number = targetAsked;
					before = targetLocks;
				}
				boolean made = false;
				try {
					// (the window has noted channel, slice and frame, but the step before may have set its own since)
					to(n, number, hasPosition(), before);
					imp.updateStatusbarValue();
					made = true;
				}
				finally {
					synchronized (this) {
						there = target == n;
						if (there || !made) {
							target = 0;
							goes = null;
							ended();
						}
					}
				}
			}
		}
	}
}
