package edu.abc.berkeley;

import java.awt.Component;
import java.awt.EventQueue;
import java.awt.Graphics;
import java.awt.Toolkit;
import java.awt.event.MouseWheelEvent;
import java.awt.event.MouseWheelListener;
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
			try {
				stack.getPixels(1);
				imp = make.get();
				// (its window would wait for every plane, to invert them)
				if (Prefs.useInvertingLut && imp.getBitDepth() == 8) return false;
				((Shown) imp).steps(this);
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
				if (!isEnded()) ((Shown) imp).steps(null);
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
		EventQueue.invokeLater(Background.reported(() -> {
			synchronized (imp) {
				if (((Shown) imp).raw() != stack) return; // (closed, or a command gave it another)
				// (closed while a command works on it: this stack goes on for that)
				if (imp.getWindow() != null && imp.getWindow().isClosed()) return;
				ImageProcessor ip = imp.getProcessor();
				double min = ip.getMin(), max = ip.getMax();
				early.update(ip); // (the LUT)
				imp.setStack(early);
				imp.setDisplayRange(min, max);
			}
			imp.setTitle(imp.getTitle()); // (its window says "(V)" of a virtual stack)
		}));
		return true;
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
			if (alone) throw e;
			awaitWhole();
			return plane(n);
		}
		synchronized (this) {
			Object there = stack.at(n);
			if (there != null) return there;
			if (state == State.ENDED) throw cancelled();
			stack.put(p, n);
			shown++;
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
				super.setPixels(pixels, n);
			}
		}

		@Override
		public void setProcessor(ImageProcessor ip, int n) {
			Opening o = opening;
			synchronized (o != null ? o : this) {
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

	/** ImageJ's image, or its composite, being opened. Once it is read, it is what its superclass is. */
	interface Shown {
		/** Its stack, whether it is complete or not. */
		ImageStack raw();

		/** From now on opening reads it; null: it has been read. */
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
		/** Those the wheel's event began with that the event thread is in. */
		private Steps wheeled;

		private Steps steps() {
			return Steps.now(steps, wheeled);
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
			wheeled = steps;
			try {
				Steps.wheel(wheeled, this, window, e);
			}
			finally {
				wheeled = null;
			}
		}

		@Override
		public boolean isRead() {
			return steps != null;
		}

		@Override
		public ImageStack getStack() {
			return handedOut(super.getStack(), ip);
		}

		@Override
		public ImageStack getImageStack() {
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
		public void setSlice(int n) {
			Steps s = steps();
			if (s != null) s.to(n);
			else super.setSlice(n);
		}

		@Override
		public int getCurrentSlice() {
			Steps s = steps();
			int n = s == null ? 0 : s.ahead();
			return n > 0 ? n : super.getCurrentSlice();
		}

		// (for the wheel's next tick, as getCurrentSlice)
		@Override
		public int getChannel() {
			return Steps.position(steps(), 0, super.getChannel());
		}

		@Override
		public int getSlice() {
			return Steps.position(steps(), 1, super.getSlice());
		}

		@Override
		public int getFrame() {
			return Steps.position(steps(), 2, super.getFrame());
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
		/** Those the wheel's event began with that the event thread is in. */
		private Steps wheeled;

		private Steps steps() {
			return Steps.now(steps, wheeled);
		}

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
			wheeled = steps;
			try {
				Steps.wheel(wheeled, this, window, e);
			}
			finally {
				wheeled = null;
			}
		}

		@Override
		public boolean isRead() {
			return steps != null;
		}

		@Override
		public ImageStack getStack() {
			return handedOut(super.getStack(), ip);
		}

		@Override
		public ImageStack getImageStack() {
			return handedOut(super.getImageStack(), ip);
		}

		@Override
		public ImageProcessor getProcessor() {
			Steps.await(steps);
			return super.getProcessor();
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
		public void setSlice(int n) {
			Steps s = steps();
			if (s != null) s.to(n);
			else super.setSlice(n);
		}

		@Override
		public int getCurrentSlice() {
			Steps s = steps();
			int n = s == null ? 0 : s.ahead();
			return n > 0 ? n : super.getCurrentSlice();
		}

		// (for the wheel's next tick, as getCurrentSlice)
		@Override
		public int getChannel() {
			return Steps.position(steps(), 0, super.getChannel());
		}

		@Override
		public int getSlice() {
			return Steps.position(steps(), 1, super.getSlice());
		}

		@Override
		public int getFrame() {
			return Steps.position(steps(), 2, super.getFrame());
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
	 */
	static final class Steps implements Runnable {
		private final ImagePlus imp;
		private final Opening opening;
		/** ImageJ's setSlice. */
		private final IntConsumer set;
		/** Steps begun and not made yet (guarded by this). */
		private int underWay;
		/** The wheel's thread, or null, and the slice it goes to (guarded by this). */
		private Thread goes;
		private int target;
		/** Whether the event thread, whose field this is, is in ImageJ's code for the wheel. */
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

		/** setSlice(n). On a closed image it does nothing, as ImageJ's. */
		void to(int n) {
			// (the window notes channel, slice and frame before it calls this; a script's setSlice leaves them)
			boolean noted = imp.getStackIndex(imp.getC(), imp.getZ(), imp.getT()) == n;
			if (EventQueue.isDispatchThread() && inWheel) later(n);
			else to(n, noted);
		}

		private void to(int n, boolean noted) {
			if (n < 1 || n > imp.getStackSize()) {
				set.accept(n);
				return;
			}
			count(1);
			try {
				fetch(n);
				synchronized (imp) {
					// (another step may have come in between, or a command that took planes away)
					if (noted && imp.isDisplayedHyperStack() && n <= imp.getStackSize()) {
						int[] p = imp.convertIndexToPosition(n);
						imp.updatePosition(p[0], p[1], p[2]);
					}
					set.accept(n);
				}
			}
			catch (RuntimeException e) {
				if (!isCancelled(e)) throw e;
			}
			finally {
				count(-1);
			}
		}

		private synchronized boolean isUnderWay() {
			return underWay > 0;
		}

		private synchronized void count(int by) {
			underWay += by;
			notifyAll();
		}

		/**
		 * Waits for the steps under way, as whoever asks for the image's
		 * processor or locks it would act on the slice before. Not on the event
		 * thread, nor with the image's lock held, which the step needs.
		 */
		static void await(Steps s) {
			if (s == null || Thread.currentThread() == s.opening.opener || Thread.holdsLock(s.imp) || EventQueue.isDispatchThread()) return;
			boolean interrupted = false;
			synchronized (s) {
				while (s.underWay > 0 && Thread.currentThread() != s.goes && s.opening.isRead()) interrupted |= pause(s);
			}
			if (interrupted) Thread.currentThread().interrupt();
		}

		/** The image is flushed: closed, unless a command or a save goes on with it. */
		static void end(Steps s) {
			if (s != null && !s.ignoresFlush && !s.imp.isLocked()) s.opening.end();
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
			if (s != null) {
				s.inWheel = true;
				try {
					window.mouseWheelMoved(e);
				}
				finally {
					s.inWheel = false;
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

		/** The steps of an image that is being read, or that was when the wheel's event began which the event thread is in; else null. */
		static Steps now(Steps steps, Steps wheeled) {
			return steps != null || wheeled == null || !EventQueue.isDispatchThread() ? steps : wheeled;
		}

		/** Channel (axis 0), slice or frame of the slice the wheel is going to, for its next tick; else at. */
		static int position(Steps s, int axis, int at) {
			int n = s == null ? 0 : s.ahead();
			return n > 0 && n <= s.imp.getStackSize() ? s.imp.convertIndexToPosition(n)[axis] : at;
		}

		/** The title was set, without the mark. */
		static void mark(Steps s) {
			if (s != null && EventQueue.isDispatchThread()) s.opening.mark();
		}

		/** For the next tick of the wheel: the slice it is going to, or 0. */
		int ahead() {
			if (!EventQueue.isDispatchThread() || !inWheel) return 0;
			synchronized (this) {
				return target;
			}
		}

		private synchronized void later(int n) {
			target = n;
			if (goes != null) return;
			Thread t = new Thread(this, "PFV wheel");
			t.start();
			goes = t;
			underWay++;
		}

		@Override
		public void run() {
			for (boolean there = false; !there;) {
				int n;
				synchronized (this) {
					n = target;
				}
				boolean made = false;
				try {
					// (the window has noted channel, slice and frame, but the step before may have set its own since)
					to(n, true);
					imp.updateStatusbarValue();
					made = true;
				}
				finally {
					synchronized (this) {
						there = target == n;
						if (there || !made) {
							target = 0;
							goes = null;
							count(-1);
						}
					}
				}
			}
		}
	}
}
