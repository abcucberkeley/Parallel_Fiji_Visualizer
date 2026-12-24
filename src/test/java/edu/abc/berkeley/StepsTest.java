package edu.abc.berkeley;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import java.awt.Canvas;
import java.awt.EventQueue;
import java.awt.GraphicsEnvironment;
import java.awt.event.AdjustmentEvent;
import java.awt.event.MouseEvent;
import java.awt.event.MouseWheelEvent;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.After;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import ij.CompositeImage;
import ij.IJ;
import ij.ImagePlus;
import ij.WindowManager;
import ij.gui.ImageWindow;
import ij.gui.Roi;
import ij.gui.ScrollbarWithLabel;
import ij.gui.StackWindow;
import ij.plugin.Animator;

/**
 * The steps through an image while it is read (Opening.Steps), one meeting at a
 * time: the slider's with a script's, a command's, and with each other. A step
 * is held where its plane is read, for as long as the other takes. In
 * FailedStepTest's window, which needs no display.
 */
public class StepsTest {
	/** Who makes the window's steps, and HeldOpening's threads. */
	private static final String WINDOW = "PFV wheel", SCRIPT = "a script";
	private static final int Z = 40;

	@Rule
	public final TemporaryFolder tmp = new TemporaryFolder();

	private HeldOpening o;
	private ImagePlus imp;
	private int channels;
	private StackWindow window;
	private Thread sliders;
	/** The planes asked for by whom hold() names, and their way on. */
	private Semaphore asked;
	private CountDownLatch free;

	@BeforeClass
	public static void natives() {
		Natives.required();
	}

	@Before
	public void withoutADisplay() {
		assumeTrue("(see FailedStepTest)", GraphicsEnvironment.isHeadless() && IJ.getInstance() == null);
	}

	@After
	public void close() throws Exception {
		if (free != null) free.countDown();
		Opening.beforePlane = null;
		if (o != null) {
			if (imp.isLocked()) imp.unlock();
			o.go();
			o.close();
			FailedStepTest.end(window);
			o = null;
		}
		HeldOpening.asOutsideTests();
	}

	/** Whether the window shows channels and frames as one stack too. */
	private boolean oneSlider;

	/** 40 slices: a plain stack, or with 3 channels and 2 frames. virtual: the heap runs short in the end. */
	private void open(int c, boolean virtual) throws Exception {
		close();
		channels = c;
		String path = HeldOpening.write(tmp.getRoot(), "ij", c, c == 1 ? Z : c * Z * 2, 16, 12);
		StackWindow[] shown = { null };
		o = new HeldOpening(path, virtual ? new HeapFit.DoesNotFit("held") : null, i -> {
			try {
				if (oneSlider) i.setOpenAsHyperStack(false);
				shown[0] = FailedStepTest.windowOf(i);
			}
			catch (Exception e) {
				throw new RuntimeException(e);
			}
		});
		imp = o.imp;
		window = shown[0];
		sliders = (Thread) FailedStepTest.field(StackWindow.class, "thread").get(window);
	}

	private void open(int c) throws Exception {
		open(c, false);
	}

	/** From now on the planes that this thread asks for wait for free. */
	private void hold(String thread) {
		Semaphore a = asked = new Semaphore(0);
		CountDownLatch f = free = new CountDownLatch(1);
		Opening.beforePlane = () -> {
			if (!Thread.currentThread().getName().equals(thread)) return;
			a.release();
			OpeningWindowTest.InWindows.await(f);
		};
	}

	/** The same, but each plane has a way on of its own, which this gives. */
	private Semaphore holdEach(String thread) {
		hold(thread);
		Semaphore a = asked, pass = new Semaphore(0);
		CountDownLatch f = free;
		Opening.beforePlane = () -> {
			if (!Thread.currentThread().getName().equals(thread)) return;
			a.release();
			try {
				while (f.getCount() > 0 && !pass.tryAcquire(20, TimeUnit.MILLISECONDS));
			}
			catch (InterruptedException e) {
				throw new RuntimeException(e);
			}
		};
		return pass;
	}

	private static Thread start(Runnable work, String name) {
		Thread t = new Thread(work, name);
		t.setDaemon(true);
		t.start();
		return t;
	}

	private static boolean waits(Thread t) throws Exception {
		return FailedStepTest.until(() -> t.getState() == Thread.State.WAITING || t.getState() == Thread.State.TIMED_WAITING);
	}

	private void isAsked() throws Exception {
		assertTrue("the plane is asked for", asked.tryAcquire(20, TimeUnit.SECONDS));
	}

	/** Each plane that this thread asks for takes ms. */
	private static void slow(String thread, long ms) {
		Opening.beforePlane = () -> {
			if (Thread.currentThread().getName().equals(thread)) sleep(ms);
		};
	}

	private static void sleep(long ms) {
		try {
			Thread.sleep(ms);
		}
		catch (InterruptedException e) {
			throw new RuntimeException(e);
		}
	}

	private static <T> T onEventThread(Callable<T> work) throws Exception {
		Object[] got = { null };
		EventQueue.invokeAndWait(() -> {
			try {
				got[0] = work.call();
			}
			catch (Exception e) {
				throw new RuntimeException(e);
			}
		});
		@SuppressWarnings("unchecked")
		T t = (T) got[0];
		return t;
	}

	private ScrollbarWithLabel slider(char axis) throws Exception {
		return (ScrollbarWithLabel) FailedStepTest.field(StackWindow.class, axis + "Selector").get(window);
	}

	private void move(char axis, int to) throws Exception {
		ScrollbarWithLabel s = slider(axis);
		onEventThread(() -> {
			FailedStepTest.moved(window, s, to);
			return null;
		});
	}

	/** The slice of z, in the first channel and frame. */
	private int slice(int z) {
		return (z - 1) * channels + 1;
	}

	private static String at(int slice) {
		return "slice " + slice + ", plane " + slice;
	}

	/** Where the image is, for the thread that asks. */
	private String at() {
		return "slice " + imp.getCurrentSlice() + ", plane " + (HeldOpening.id(imp.getProcessor()) + 1);
	}

	private String position() {
		return at() + ", position " + imp.getStackIndex(imp.getChannel(), imp.getSlice(), imp.getFrame());
	}

	private static String position(int slice) {
		return at(slice) + ", position " + slice;
	}

	/** Waits until nobody makes a step any more, and the event thread has done what they gave it. */
	private void rests() throws Exception {
		for (int quiet = 0; quiet < 4; quiet++) {
			assertTrue("no rest", FailedStepTest.until(() -> sliders.getState() == Thread.State.WAITING && !FailedStepTest.steps(sliders) && !FailedStepTest.goes()));
			HeldOpening.settle();
			Thread.sleep(1);
		}
	}

	/** The end: image, position and the slider of z are there. */
	private void restsAt(String what, int z) throws Exception {
		rests();
		assertEquals(what, position(slice(z)) + ", slider " + z, position() + ", slider " + slider('z').getValue());
	}

	// --- The slider's steps ---

	/** Moved on, on and back, and back to the slice still shown, while the first step waits for its plane; the read ends meanwhile, or not. */
	@Test
	public void theSliderMovesOnDuringItsStep() throws Exception {
		int[][] ways = { { 9, 12, 20 }, { 9, 12, 9 }, { 9, 5, 1 }, { 9, 1 } };
		for (int c : new int[] { 1, 3 }) for (String ends : new String[] { "later", "read", "virtual" }) for (int[] way : ways) {
			open(c, ends.equals("virtual"));
			hold(WINDOW);
			move('z', way[0]);
			isAsked();
			for (int k = 1; k < way.length; k++) move('z', way[k]);
			if (!ends.equals("later")) o.go();
			free.countDown();
			restsAt(c + " channel(s), read " + ends + ", " + Arrays.toString(way), way[way.length - 1]);
		}
	}

	/** Many movements over slow planes: the image ends where the slider is let go, also when the hand rests there first. */
	@Test
	public void theSliderIsDragged() throws Exception {
		for (int c : new int[] { 1, 3 }) for (int ms : new int[] { 3, 40 }) for (int rest : new int[] { 0, 100 }) {
			open(c);
			slow(WINDOW, ms);
			for (int k = 1; k <= 20; k++) {
				move('z', 1 + (7 * k) % Z);
				Thread.sleep(4);
			}
			int let = 1 + (7 * 20) % Z;
			Thread.sleep(rest);
			move('z', let);
			restsAt(c + " channel(s), planes of " + ms + " ms, rest " + rest, let);
		}
	}

	/** A movement that comes while ImageJ's thread hands over the step before: it is not in its wait, and nobody else tells it. */
	@Test
	public void movedWhileItsThreadIsBusy() throws Exception {
		for (int c : new int[] { 1, 3 }) {
			open(c);
			synchronized (imp) {
				move('z', 9);
				assertTrue("(the step waits for the image's lock)", FailedStepTest.until(() -> sliders.getState() == Thread.State.BLOCKED && FailedStepTest.steps(sliders)));
				move('z', 12);
			}
			restsAt(c + " channel(s)", 12);
		}
	}

	/** Two movements, the second at any moment of what ImageJ's thread does after the first. */
	@Test
	public void movedInQuickSuccession() throws Exception {
		open(1);
		ScrollbarWithLabel s = slider('z');
		for (int n = 1; n <= Z; n++) imp.setSlice(n);
		imp.setSlice(1);
		for (int k = 0; k < 3000; k++) {
			int first = 2 + k % 3, then = 5 + k % 7;
			long gap = 250L * (k % 400);
			onEventThread(() -> {
				FailedStepTest.moved(window, s, first);
				for (long end = System.nanoTime() + gap; System.nanoTime() < end;);
				FailedStepTest.moved(window, s, then);
				return null;
			});
			if (!FailedStepTest.until(() -> shown() == then)) restsAt("pair " + k + ", " + first + " and after " + gap + " ns " + then, then);
		}
	}

	/** The second one between ImageJ's look at the first and its "slice = 0" (StackWindow.run), which forgets it: only z, or frame or channel, still says where the slider is. */
	@Test
	public void theSecondMovementIsForgotten() throws Exception {
		for (int k = 0; k < 3; k++) {
			int c = k == 0 ? 1 : 3;
			oneSlider = k == 2;
			open(c);
			ScrollbarWithLabel s = slider('z');
			onEventThread(() -> {
				synchronized (window) {
					FailedStepTest.moved(window, s, 3);
					Object first = FailedStepTest.field(StackWindow.class, "slice").get(window);
					FailedStepTest.moved(window, s, 8);
					FailedStepTest.set(StackWindow.class, window, "slice", first);
				}
				return null;
			});
			if (!oneSlider) restsAt(c + " channel(s)", 8);
			else {
				rests();
				assertEquals("one slider for 3 channels and 2 frames", at(8) + ", slider 8", at() + ", slider " + s.getValue());
			}
		}
	}

	private int shown() {
		return ((Opening.Shown) imp).shown();
	}

	/** ImageJ has the event thread set a plain stack's slider after each step: that of a step before can come once the user has moved it back to the slice shown, and must not leave it at the target given up. */
	@Test
	public void thePlainSliderStandsWhereTheImageIs() throws Exception {
		open(1);
		imp.setSlice(9);
		imp.setSlice(1);
		rests();
		// (the step to 9 waits, and is given up)
		onEventThread(() -> imp.lockSilently());
		move('z', 9);
		assertTrue(FailedStepTest.until(FailedStepTest::goes));
		synchronized (imp) {
			// (the way back waits for the image's lock)
			move('z', 1);
			onEventThread(() -> {
				window.updateSliceSelector(); // (as the step before)
				return null;
			});
			HeldOpening.settle();
			assertEquals("to where the steps lead", 9, slider('z').getValue());
		}
		assertTrue(FailedStepTest.until(() -> sliders.getState() == Thread.State.WAITING && !FailedStepTest.steps(sliders)));
		onEventThread(() -> {
			imp.unlock();
			return null;
		});
		restsAt("back", 1);
	}

	/** Until its plane is there the image is where it was, in all it says; whoever asks while the step is made gets the new slice. */
	@Test
	public void theImageAgreesWithItself() throws Exception {
		for (boolean script : new boolean[] { false, true }) {
			open(3);
			hold(script ? SCRIPT : WINDOW);
			Future<?> step = null;
			if (script) step = HeldOpening.later(() -> {
				imp.setPosition(1, 9, 1);
				return null;
			});
			else move('z', 9);
			isAsked();
			assertEquals("on its way", position(1), onEventThread(this::position));
			CountDownLatch made = new CountDownLatch(1), on = new CountDownLatch(1);
			// (ImageJ's setSlice calls this just before it changes the slice)
			FailedStepTest.set(ImagePlus.class, imp, "roi", new Roi(1, 1, 3, 3) {
				@Override
				public void endPaste() {
					made.countDown();
					OpeningWindowTest.InWindows.await(on);
				}
			});
			free.countDown();
			OpeningWindowTest.InWindows.await(made);
			Future<Integer> slice = HeldOpening.later(() -> imp.getCurrentSlice());
			assertEquals("asked while the step is made", HeldOpening.WAITS, HeldOpening.within(slice, 200));
			on.countDown();
			assertEquals("asked while the step is made", slice(9), (int) slice.get(20, TimeUnit.SECONDS));
			FailedStepTest.set(ImagePlus.class, imp, "roi", null);
			if (script) step.get(20, TimeUnit.SECONDS);
			restsAt(script ? "a script" : "the slider", 9);
		}
	}

	/** A plane that cannot be read does not take the newer movement with it. */
	@Test
	public void movedOnBeforeTheStepFails() throws Exception {
		Thread.UncaughtExceptionHandler before = Thread.getDefaultUncaughtExceptionHandler();
		List<Throwable> ended = new CopyOnWriteArrayList<Throwable>();
		try {
			Thread.setDefaultUncaughtExceptionHandler((t, e) -> ended.add(e));
			for (int c : new int[] { 1, 3 }) {
				open(c);
				hold(WINDOW);
				Runnable held = Opening.beforePlane;
				Opening.beforePlane = () -> {
					held.run();
					Opening.beforePlane = null;
					throw new RuntimeException("cannot be read");
				};
				move('z', 9);
				isAsked();
				move('z', 12);
				free.countDown();
				restsAt(c + " channel(s)", 12);
				assertEquals("told once: " + ended, 1, ended.size());
				ended.clear();
			}
		}
		finally {
			Thread.setDefaultUncaughtExceptionHandler(before);
		}
	}

	/** No thread can be started for a step: it is not made, and nobody waits for it. */
	@Test
	public void noThreadForTheStep() throws Exception {
		Thread.UncaughtExceptionHandler before = Thread.getDefaultUncaughtExceptionHandler();
		List<Throwable> ended = new CopyOnWriteArrayList<Throwable>();
		try {
			Thread.setDefaultUncaughtExceptionHandler((t, e) -> ended.add(e));
			for (int c : new int[] { 1, 3 }) {
				open(c);
				Opening.beforeThread = () -> {
					Opening.beforeThread = null;
					throw new OutOfMemoryError("unable to create new native thread");
				};
				move('z', 9);
				assertTrue(FailedStepTest.until(() -> !ended.isEmpty()));
				assertEquals(c + " channel(s), a command", at(1), HeldOpening.within(HeldOpening.later(this::at), 10000));
				assertEquals("told once: " + ended, 1, ended.size());
				ended.clear();
			}
		}
		finally {
			Thread.setDefaultUncaughtExceptionHandler(before);
		}
	}

	/** What updatePosition is told is noted as ImageJ does, but on a plain stack that a script has moved (see SlidersTest). */
	@Test
	public void whatIsNotedAsThePosition() throws Exception {
		int[] way = { 2, 5, 1 };
		// A hyperstack
		open(3);
		assertEquals("a hyperstack's", Arrays.toString(way), noted(way));
		// A plain stack of which neither channel, slice nor frame counts all slices
		oneSlider = true;
		open(3);
		assertEquals("one slider's", Arrays.toString(way), noted(way));
		// One of time points, whose slider is that of z in ImageJ's window
		oneSlider = false;
		open(1);
		onEventThread(() -> {
			imp.setDimensions(1, 1, Z);
			imp.setOpenAsHyperStack(false);
			return null;
		});
		hold(WINDOW);
		move('z', 5);
		isAsked();
		assertEquals("the window's, before its step", "[1, 5, 1]", Arrays.toString((int[]) FailedStepTest.field(ImagePlus.class, "position").get(imp)));
		free.countDown();
		rests();
		assertEquals("[1, 1, 5]", Arrays.toString((int[]) FailedStepTest.field(ImagePlus.class, "position").get(imp)));
	}

	private String noted(int[] p) throws Exception {
		return (String) HeldOpening.within(HeldOpening.later(() -> {
			imp.updatePosition(p[0], p[1], p[2]);
			return Arrays.toString(new int[] { imp.getChannel(), imp.getSlice(), imp.getFrame() });
		}), 10000);
	}

	/** What lets Steps.told look at who asks, on the event thread, only where the window's lock is held. */
	@Test
	public void theWindowsLock() throws Exception {
		assertTrue(Modifier.isSynchronized(StackWindow.class.getMethod("adjustmentValueChanged", AdjustmentEvent.class).getModifiers()));
	}

	// --- Beside a command ---

	/** A command on the event thread goes through slices and back, as the ROI Manager's Measure does, while the plane of a script or of the slider is on its way. */
	@Test
	public void aCommandGoesThroughSlices() throws Exception {
		for (int c : new int[] { 1, 3 }) for (boolean script : new boolean[] { true, false }) for (boolean locks : new boolean[] { true, false }) {
			String what = c + " channel(s), " + (script ? "a script" : "the slider") + (locks ? ", locked" : "");
			open(c);
			hold(script ? SCRIPT : WINDOW);
			Future<String> step = null;
			if (script) step = HeldOpening.later(() -> {
				imp.setSlice(slice(20));
				return at();
			});
			else move('z', 20);
			isAsked();
			String seen = onEventThread(() -> {
				if (locks) assertTrue(imp.lockSilently());
				int now = imp.getCurrentSlice();
				imp.setSlice(slice(3));
				String s = at();
				imp.setSlice(slice(7));
				s += "; " + at();
				imp.setSlice(now);
				if (locks) imp.unlock();
				return s;
			});
			assertEquals(what + ", the command's", at(slice(3)) + "; " + at(slice(7)), seen);
			free.countDown();
			if (script) assertEquals(what + ", for the script", at(slice(20)), step.get(20, TimeUnit.SECONDS));
			rests();
			// (without the lock it is a step of the user's, after the slider's)
			assertEquals(what, at(slice(script || locks ? 20 : 1)), at());
		}
	}

	/** The same command in a script: its steps under its own lock do not take the slider's back, which waits for the unlock. */
	@Test
	public void aScriptThatLocksGoesThroughSlices() throws Exception {
		open(3);
		hold(WINDOW);
		CountDownLatch locked = new CountDownLatch(1), moved = new CountDownLatch(1);
		Future<String> script = HeldOpening.later(() -> {
			imp.lock();
			locked.countDown();
			OpeningWindowTest.InWindows.await(moved);
			imp.setSlice(slice(3));
			String s = at();
			imp.setSlice(1);
			imp.unlock();
			return s;
		});
		OpeningWindowTest.InWindows.await(locked);
		move('z', 9);
		isAsked();
		moved.countDown();
		assertEquals("the script's", at(slice(3)), script.get(20, TimeUnit.SECONDS));
		free.countDown();
		restsAt("the slider", 9);
	}

	/** The slider's step waits for a command that has locked the image, also when its plane is there, and goes to where the slider is by then: also back. */
	@Test
	public void movedBackUnderALock() throws Exception {
		for (String axis : new String[] { "1z", "3c", "3z", "3t" }) for (boolean back : new boolean[] { true, false }) {
			open(axis.charAt(0) - '0');
			char a = axis.charAt(1);
			int far = a == 'z' ? 9 : 2, n = back ? 1 : a == 'z' ? slice(9) : a == 'c' ? 2 : slice(Z) + channels;
			hold(WINDOW);
			move(a, far);
			isAsked();
			onEventThread(() -> imp.lockSilently());
			free.countDown();
			Thread.sleep(60);
			assertEquals(axis + ", under the lock", position(1), onEventThread(this::position));
			if (back) move(a, 1);
			onEventThread(() -> {
				imp.unlock();
				return null;
			});
			rests();
			assertEquals(axis + ", unlocked, back " + back, position(n) + ", slider " + (back ? 1 : far), position() + ", slider " + slider(a).getValue());
		}
	}

	/** The window is closed while a command has the image, which ImageJ then does not flush: the slider's step is not made under the command. */
	@Test
	public void closedUnderACommand() throws Exception {
		for (int c : new int[] { 1, 3 }) {
			open(c);
			hold(WINDOW);
			move('z', 9);
			isAsked();
			onEventThread(() -> imp.lockSilently());
			FailedStepTest.set(ImageWindow.class, window, "closed", true);
			free.countDown();
			assertTrue("its thread ends", FailedStepTest.until(() -> !FailedStepTest.goes()));
			assertEquals(c + " channel(s)", 1, shown());
		}
	}

	/** One channel shown at a time: a step reads its plane, not the first channel's too. */
	@Test
	public void oneChannelAtATime() throws Exception {
		for (int mode : new int[] { IJ.COLOR, IJ.GRAYSCALE }) {
			open(3);
			onEventThread(() -> {
				((CompositeImage) imp).setMode(mode);
				imp.setPosition(3, 1, 1);
				return null;
			});
			rests();
			List<String> read = new CopyOnWriteArrayList<String>();
			Opening.beforePlane = () -> read.add(Thread.currentThread().getName() + (Thread.holdsLock(imp) ? ", with the image's lock" : ""));
			move('z', 9);
			rests();
			assertEquals("mode " + mode, "[" + WINDOW + "]", read.toString());
			assertEquals("mode " + mode, position(slice(9) + 2), position());
		}
	}

	/**
	 * A command waits for the steps asked for before it, not for the next ones of a
	 * hand that goes on; also when the step it waits for is not made, as a script
	 * takes it back, it fails, or the window is closed.
	 */
	@Test
	public void aCommandBesideAHandThatGoesOn() throws Exception {
		Thread.UncaughtExceptionHandler before = Thread.getDefaultUncaughtExceptionHandler();
		try {
			Thread.setDefaultUncaughtExceptionHandler((t, e) -> { });
			for (String how : new String[] { "made", "taken back", "failed", "closed" }) {
				open(1);
				Semaphore pass = holdEach(WINDOW);
				Runnable held = Opening.beforePlane;
				AtomicBoolean fails = new AtomicBoolean(how.equals("failed"));
				Opening.beforePlane = () -> {
					held.run();
					if (Thread.currentThread().getName().equals(WINDOW) && fails.getAndSet(false)) throw new RuntimeException("cannot be read");
				};
				move('z', 9);
				isAsked();
				FutureTask<Boolean> command = new FutureTask<Boolean>(() -> imp.lockSilently());
				Thread t = start(command, "a command");
				assertTrue(how + ", it waits for the slider's step", FailedStepTest.until(() -> awaits(t)));
				if (how.equals("closed")) FailedStepTest.set(ImageWindow.class, window, "closed", true);
				else if (how.equals("taken back")) onEventThread(() -> {
					// (by a step to 20, after which the wheel goes on before the command can look)
					synchronized (imp) {
						imp.setSlice(20);
						((Opening.Shown) imp).wheel(window, new MouseWheelEvent(new Canvas(), MouseEvent.MOUSE_WHEEL, 0, 0, 1, 1, 0, false, MouseWheelEvent.WHEEL_UNIT_SCROLL, 1, 1));
					}
					return null;
				});
				else {
					move('z', 12);
					assertTrue(how, FailedStepTest.until(() -> sliders.getState() == Thread.State.WAITING && !FailedStepTest.steps(sliders)));
					pass.release();
				}
				assertEquals(how + ", the next one's plane is not there", true, HeldOpening.within(command, 10000));
				imp.unlock();
				free.countDown();
				if (!how.equals("closed")) restsAt(how, how.equals("taken back") ? 21 : 12);
			}
		}
		finally {
			Thread.setDefaultUncaughtExceptionHandler(before);
		}
	}

	/** A command that comes after two movements waits for the second one's step too. */
	@Test
	public void aCommandAfterTwoMovements() throws Exception {
		open(1);
		Semaphore pass = holdEach(WINDOW);
		move('z', 9);
		isAsked();
		move('z', 12);
		assertTrue("the second is noted", FailedStepTest.until(() -> sliders.getState() == Thread.State.WAITING && !FailedStepTest.steps(sliders)));
		FutureTask<String> command = new FutureTask<String>(this::at);
		Thread t = start(command, "a command");
		assertTrue("it waits", FailedStepTest.until(() -> awaits(t)));
		pass.release();
		isAsked();
		assertEquals("the first step is made", HeldOpening.WAITS, HeldOpening.within(command, 200));
		free.countDown();
		assertEquals(at(12), command.get(20, TimeUnit.SECONDS));
	}

	/** A command waits for a script's step under way, but not for the script's next one. */
	@Test
	public void aCommandBesideAScriptThatGoesOn() throws Exception {
		// (a few times: the command could look just between the two steps)
		for (int k = 0; k < 5; k++) {
			open(1);
			Semaphore pass = holdEach(SCRIPT);
			Future<?> script = HeldOpening.later(() -> {
				imp.setSlice(9);
				imp.setSlice(12);
				return null;
			});
			isAsked();
			FutureTask<Integer> command = new FutureTask<Integer>(() -> imp.getCurrentSlice());
			start(command, "a command");
			assertEquals("the first step", HeldOpening.WAITS, HeldOpening.within(command, 100));
			pass.release();
			isAsked();
			assertEquals("the next one's plane is not there", 9, HeldOpening.within(command, 10000));
			free.countDown();
			script.get(20, TimeUnit.SECONDS);
		}
	}

	/** Who asks where the image is while the thread for a movement is being started, which can take milliseconds, waits for its step. */
	@Test
	public void askedWhileTheThreadStarts() throws Exception {
		open(1);
		CountDownLatch starts = new CountDownLatch(1);
		FutureTask<Integer> command = new FutureTask<Integer>(() -> {
			OpeningWindowTest.InWindows.await(starts);
			return imp.getCurrentSlice();
		});
		start(command, "a command");
		List<Object> meanwhile = new CopyOnWriteArrayList<Object>();
		// (Java asks for this where a thread makes another)
		InheritableThreadLocal<Object> hook = new InheritableThreadLocal<Object>() {
			@Override
			protected Object childValue(Object value) {
				starts.countDown();
				try {
					meanwhile.add(HeldOpening.within(command, 200));
				}
				catch (Exception e) {
					throw new RuntimeException(e);
				}
				return value;
			}
		};
		onEventThread(() -> {
			hook.set("set");
			try {
				((Opening.Shown) imp).wheel(window, new MouseWheelEvent(new Canvas(), MouseEvent.MOUSE_WHEEL, 0, 0, 1, 1, 0, false, MouseWheelEvent.WHEEL_UNIT_SCROLL, 1, 1));
			}
			finally {
				hook.remove();
			}
			return null;
		});
		assertEquals("[" + HeldOpening.WAITS + "]", meanwhile.toString());
		assertEquals(2, (int) command.get(20, TimeUnit.SECONDS));
	}

	/** Steps that lead nowhere do not take the slider's back. */
	@Test
	public void aStepThatChangesNothing() throws Exception {
		for (int c : new int[] { 1, 3 }) for (boolean events : new boolean[] { true, false }) for (String to : new String[] { "0", "size + 1", "the present one" }) {
			open(c);
			hold(WINDOW);
			move('z', 9);
			isAsked();
			Callable<Object> step = () -> {
				imp.setSlice(to.equals("0") ? 0 : to.equals("size + 1") ? imp.getStackSize() + 1 : imp.getCurrentSlice());
				return null;
			};
			if (events) onEventThread(step);
			else {
				Future<Object> f = HeldOpening.later(step);
				// (a script that asks for the present slice waits for the slider's step first)
				if (to.startsWith("the")) free.countDown();
				f.get(20, TimeUnit.SECONDS);
			}
			free.countDown();
			restsAt(c + " channel(s), " + to + (events ? ", event thread" : ", a script"), 9);
		}
	}

	// --- Beside a script ---

	/** The slider is moved to a plane that is there while a script's is on its way: the script gets its slice, and keeps it. */
	@Test
	public void aScriptsStepIsMade() throws Exception {
		for (int c : new int[] { 1, 3 }) {
			open(c);
			imp.setSlice(slice(9));
			imp.setSlice(1);
			hold(SCRIPT);
			Future<String> step = HeldOpening.later(() -> {
				imp.setSlice(slice(20));
				String s = at();
				Thread.sleep(30);
				return s + "; " + at();
			});
			isAsked();
			move('z', 9);
			Thread.sleep(60);
			assertEquals("the slider's step waits", at(1), onEventThread(this::at));
			free.countDown();
			assertEquals(c + " channel(s)", at(slice(20)) + "; " + at(slice(20)), step.get(20, TimeUnit.SECONDS));
			rests();
			assertEquals(c + " channel(s)", at(slice(20)), at());
		}
	}

	/** A macro has made its step and waits for the user, in a dialog, for longer than any script pauses: then it goes on where the user goes, whose plane is not there yet. */
	@Test
	public void aScriptThatWaitsForTheUser() throws Exception {
		open(1);
		hold(WINDOW);
		CountDownLatch made = new CountDownLatch(1), ok = new CountDownLatch(1);
		FutureTask<String> script = new FutureTask<String>(() -> {
			imp.setSlice(5);
			made.countDown();
			OpeningWindowTest.InWindows.await(ok);
			return at();
		});
		Thread t = start(script, "a macro");
		OpeningWindowTest.InWindows.await(made);
		Thread.sleep(600);
		assertTrue("it waits", waits(t));
		move('z', 9);
		isAsked();
		ok.countDown();
		assertEquals("the user's plane is not there", HeldOpening.WAITS, HeldOpening.within(script, 200));
		free.countDown();
		assertEquals("the macro", at(9), script.get(20, TimeUnit.SECONDS));
		restsAt("the slider", 9);
	}

	/** ImageJ plays the time points: a movement of another slider while its step is under way is not lost, and its next step waits for it. */
	@Test
	public void movedWhileImageJPlays() throws Exception {
		open(3);
		imp.getCalibration().fps = 50;
		hold("plays");
		Semaphore theirs = asked;
		CountDownLatch play = free;
		Thread player = start(() -> {
			WindowManager.setTempCurrentImage(imp);
			new Animator().run("start");
		}, "plays");
		isAsked();
		Runnable held = Opening.beforePlane;
		hold(WINDOW);
		Runnable ours = Opening.beforePlane;
		Opening.beforePlane = () -> {
			held.run();
			ours.run();
		};
		move('z', 9);
		assertTrue("the slider's step is noted", FailedStepTest.until(FailedStepTest::goes));
		isAsked();
		assertEquals("only the first plane", 0, theirs.availablePermits());
		play.countDown();
		assertTrue("its next step waits for the slider's", FailedStepTest.until(() -> player.getState() == Thread.State.TIMED_WAITING && awaits(player)));
		free.countDown();
		assertTrue("the slider's step is made", FailedStepTest.until(() -> imp.getSlice() == 9));
		window.setAnimate(false);
		player.join(20000);
		rests();
		assertEquals("z", "9, slider 9", imp.getSlice() + ", slider " + slider('z').getValue());
		assertEquals("the image agrees", position(imp.getCurrentSlice()), position());
	}

	/** The player's next step begins just after the user's movement, and sets the window's z back to where it goes itself (StackWindow.setPosition), before the slider's thread has looked. */
	@Test
	public void movedAsThePlayerSteps() throws Exception {
		open(3);
		window.setAnimate(true);
		onEventThread(() -> {
			synchronized (window) {
				FailedStepTest.moved(window, slider('z'), 9);
				FailedStepTest.set(StackWindow.class, window, "z", 1);
			}
			return null;
		});
		restsAt("where the user went", 9);
		window.setAnimate(false);
	}

	/** A script's step while ImageJ plays the image takes the slider's back, as at other times: only the player's own does not. */
	@Test
	public void aScriptWhileImageJPlays() throws Exception {
		open(3);
		window.setAnimate(true);
		hold(WINDOW);
		move('z', 9);
		isAsked();
		HeldOpening.later(() -> {
			imp.setSlice(slice(20));
			return null;
		}).get(20, TimeUnit.SECONDS);
		free.countDown();
		rests();
		assertEquals(at(slice(20)), at());
		window.setAnimate(false);
	}

	/** Whether the thread waits for steps to come before it asks where the image is. */
	private static boolean awaits(Thread t) {
		for (StackTraceElement e : t.getStackTrace()) if (e.getMethodName().equals("await") && e.getClassName().endsWith("$Steps")) return true;
		return false;
	}

	/** Two scripts at once: one step at a time, in the order they were asked for. */
	@Test
	public void twoScripts() throws Exception {
		open(1);
		imp.setSlice(9);
		imp.setSlice(1);
		hold(SCRIPT);
		Future<?> first = HeldOpening.later(() -> {
			imp.setSlice(20);
			return null;
		});
		isAsked();
		Future<?> second = HeldOpening.later(() -> {
			imp.setSlice(9);
			return null;
		});
		assertEquals("the second's plane is there, but it waits", HeldOpening.WAITS, HeldOpening.within(second, 100));
		free.countDown();
		first.get(20, TimeUnit.SECONDS);
		second.get(20, TimeUnit.SECONDS);
		rests();
		assertEquals(at(9), at());
	}

	/** A script that has made its step does not wait for where the user goes next: it would get that plane. Others do. It may compute for long before it looks, or pause for less than half a second. */
	@Test
	public void aScriptKeepsItsSlice() throws Exception {
		for (boolean pauses : new boolean[] { false, true }) {
			open(1);
			hold(WINDOW);
			CountDownLatch made = new CountDownLatch(1), moved = new CountDownLatch(1);
			Future<String> script = HeldOpening.later(() -> {
				imp.setSlice(5);
				made.countDown();
				if (pauses) OpeningWindowTest.InWindows.await(moved);
				else while (moved.getCount() > 0) Thread.yield();
				return at();
			});
			OpeningWindowTest.InWindows.await(made);
			if (pauses) synchronized (imp) {
				// (its step was just now, however long this machine takes)
				FailedStepTest.set(Opening.Steps.class, FailedStepTest.field(imp.getClass(), "steps").get(imp), "over", System.nanoTime() + TimeUnit.HOURS.toNanos(1));
			}
			else Thread.sleep(600);
			move('z', 9);
			isAsked();
			moved.countDown();
			assertEquals("the script", at(5), HeldOpening.within(script, 5000));
			// (not of HeldOpening's threads, which could be the script's again)
			FutureTask<String> other = new FutureTask<String>(this::at);
			start(other, "another");
			assertEquals("another", HeldOpening.WAITS, HeldOpening.within(other, 100));
			free.countDown();
			assertEquals("another", at(9), other.get(20, TimeUnit.SECONDS));
			restsAt("the slider", 9);
		}
	}

	/** A script asks for the position the slider is on its way to: ImageJ's window would leave that step out, and the script go on without it. */
	@Test
	public void aScriptAsksForWhereTheSliderGoes() throws Exception {
		open(3);
		hold(WINDOW);
		move('z', 9);
		isAsked();
		CountDownLatch theirs = new CountDownLatch(1);
		Runnable held = Opening.beforePlane;
		Opening.beforePlane = () -> {
			held.run();
			if (Thread.currentThread().getName().equals(SCRIPT)) OpeningWindowTest.InWindows.await(theirs);
		};
		Future<String> script = HeldOpening.later(() -> {
			imp.setPosition(1, 9, 1);
			return "slice " + shown();
		});
		assertEquals("its plane is not there yet", HeldOpening.WAITS, HeldOpening.within(script, 100));
		theirs.countDown();
		assertEquals("slice " + slice(9), script.get(20, TimeUnit.SECONDS));
		free.countDown();
		restsAt("both", 9);
	}

	/** A script looks at each of its planes while the user moves the slider all the time: the script's planes are slow and the user's there, or the other way round. */
	@Test
	public void aScriptLooksWhileTheSliderMoves() throws Exception {
		for (boolean slowScript : new boolean[] { true, false }) {
			open(1);
			for (int n = slowScript ? 39 : 1; n <= (slowScript ? 40 : 20); n++) imp.setSlice(n);
			imp.setSlice(1);
			slow(slowScript ? SCRIPT : WINDOW, slowScript ? 10 : 40);
			AtomicBoolean moves = new AtomicBoolean(true);
			AtomicInteger looks = new AtomicInteger();
			Future<List<String>> script = HeldOpening.later(() -> {
				List<String> wrong = new ArrayList<String>();
				for (int k = 0; slowScript ? k < 36 : moves.get(); k++) {
					int n = slowScript ? 2 + k : 1 + k % 20;
					imp.setSlice(n);
					String got = at();
					if (!got.equals(at(n))) wrong.add(n + " gave " + got);
					looks.incrementAndGet();
					Thread.sleep(1);
				}
				return wrong;
			});
			for (int k = 0; slowScript ? !script.isDone() : k < 19; k++) {
				move('z', slowScript ? 39 + k % 2 : 21 + k);
				Thread.sleep(slowScript ? 7 + k % 5 : 45);
			}
			moves.set(false);
			List<String> wrong = script.get(20, TimeUnit.SECONDS);
			// (it does not lock the image: as in ImageJ, a movement can come just between its step and its look)
			assertTrue((slowScript ? "slow planes of the script" : "slow planes of the user") + ", " + looks + " looks, wrong " + wrong, looks.get() >= 36 && wrong.size() <= 1);
			rests();
			assertEquals("the image", imp.getCurrentSlice(), HeldOpening.id(imp.getProcessor()) + 1);
		}
	}
}
