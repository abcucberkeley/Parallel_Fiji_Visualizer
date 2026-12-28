package edu.abc.berkeley;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.junit.Assume.assumeTrue;

import java.awt.Canvas;
import java.awt.EventQueue;
import java.awt.GraphicsEnvironment;
import java.awt.Rectangle;
import java.awt.Scrollbar;
import java.awt.Toolkit;
import java.awt.event.AdjustmentEvent;
import java.awt.event.MouseEvent;
import java.awt.event.MouseWheelEvent;
import java.awt.event.MouseWheelListener;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.PrintStream;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Hashtable;
import java.util.List;
import java.util.Map;
import java.util.Vector;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.ToIntBiFunction;

import org.junit.After;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import fiji.tool.AbstractTool;
import ij.CompositeImage;
import ij.IJ;
import ij.ImagePlus;
import ij.Menus;
import ij.ParallelVirtualStack;
import ij.WindowManager;
import ij.gui.ImageWindow;
import ij.gui.ScrollbarWithLabel;
import ij.gui.StackWindow;
import ij.macro.Interpreter;
import ij.plugin.Duplicator;
import ij.plugin.ZProjector;
import ij.process.ImageProcessor;

/**
 * A virtual stack one of whose planes cannot be read, stepped through in
 * ImageJ's window: where the slider, the wheel or a key asked for it, the window shows an empty
 * one, and one message says why; a macro, a script and whoever computes on the planes or
 * saves them gets the exception, and no image is left with another slice's pixels. The window is ImageJ's own class,
 * made without its constructor, which needs a display; its thread, sliders,
 * wheel and keys run ImageJ's code.
 */
public class FailedStepTest {
	private static final String FORCE_VIRTUAL = "pfv.forceVirtual", TELLS = "\n \nThe window shows an empty plane in its place, or what could be read beside the damage: do not measure in it."
		+ "\nThe Log has the reason. Go to another slice and back to read this one again.", STAYS = "The window may still show the plane before";
	private static final int W = 16, H = 12;

	@Rule
	public final TemporaryFolder tmp = new TemporaryFolder();

	private final PrintStream out = System.out, err = System.err;
	private final ByteArrayOutputStream said = new ByteArrayOutputStream();
	private StackWindow window;
	private Thread slider;
	private Hashtable<?, ?> commands;
	private Thread.UncaughtExceptionHandler handler;
	private final List<Throwable> ended = new CopyOnWriteArrayList<Throwable>();   // the exceptions that ended the slider's thread, or came to the event thread

	@BeforeClass
	public static void natives() {
		Natives.required();
	}

	/** Without ImageJ's own window, its messages go to the console. */
	@Before
	public void listen() throws Exception {
		assumeTrue("(with a display, made without its constructor, a window would be drawn)", GraphicsEnvironment.isHeadless());
		assumeTrue(IJ.getInstance() == null);
		commands = keys();
		System.setOut(new PrintStream(said, true));
		System.setErr(new PrintStream(new ByteArrayOutputStream(), true));
		handler = Thread.getDefaultUncaughtExceptionHandler();
		Thread.setDefaultUncaughtExceptionHandler((t, e) -> ended.add(e));
	}

	@After
	public void close() throws Exception {
		System.setOut(out);
		System.setErr(err);
		Thread.setDefaultUncaughtExceptionHandler(handler);
		System.clearProperty(FORCE_VIRTUAL);
		removes = null;
		HeldOpening.asOutsideTests();
		set(Menus.class, null, "pluginsTable", commands);
		IJ.setKeyUp(IJ.ALL_KEYS);
		if (window != null) end(window);
	}

	// --- The window ---

	/** The commands of the keys and the wheel, which ImageJ finds by its menus (none without a display); those that were there. */
	static Hashtable<?, ?> keys() throws Exception {
		Hashtable<?, ?> before = Menus.getCommands();
		Hashtable<String, String> table = new Hashtable<String, String>();
		table.put("Next Slice [>]", "ij.plugin.Animator(\"next\")");
		table.put("Previous Slice [<]", "ij.plugin.Animator(\"previous\")");
		table.put("Start Animation [\\]", "ij.plugin.Animator(\"start\")");
		// (as ImageJ's commands of these names work, without their dialogs, which need a display)
		table.put("Set Slice...", Goes.class.getName() + "(\"slice\")");
		for (String how : new String[] { "nothing", "steps", "tries" }) table.put("Goes " + how, Goes.class.getName() + "(\"" + how + "\")");
		table.put("Wait", Goes.class.getName() + "(\"wait\")");
		table.put("Z Project...", Goes.class.getName() + "(\"project\")");
		set(Menus.class, null, "pluginsTable", table);
		return before;
	}

	static Field field(Class<?> c, String name) throws Exception {
		Field f = c.getDeclaredField(name);
		f.setAccessible(true);
		return f;
	}

	static void set(Class<?> c, Object o, String name, Object value) throws Exception {
		field(c, name).set(o, value);
	}

	@SuppressWarnings("unchecked")
	private static Vector<Object> windows() throws Exception {
		return (Vector<Object>) field(WindowManager.class, "imageList").get(null);
	}

	static <T> T bare(Class<T> c) throws Exception {
		Class<?> unsafe = Class.forName("sun.misc.Unsafe");
		return c.cast(unsafe.getMethod("allocateInstance", Class.class).invoke(field(unsafe, "theUnsafe").get(null), c));
	}

	private static ScrollbarWithLabel slider(int last) throws Exception {
		ScrollbarWithLabel s = bare(ScrollbarWithLabel.class);
		QuietBar bar = bare(QuietBar.class);
		bar.at = 1;
		bar.last = last;
		set(ScrollbarWithLabel.class, s, "bar", bar);
		return s;
	}

	/** Shows imp in a window of ImageJ's class, with the thread that follows its sliders. */
	private void show(ImagePlus imp) throws Exception {
		window = windowOf(imp);
		slider = (Thread) field(StackWindow.class, "thread").get(window);
	}

	static StackWindow windowOf(ImagePlus imp) throws Exception {
		return windowOf(imp, QuietWindow.class);
	}

	private static StackWindow windowOf(ImagePlus imp, Class<? extends StackWindow> kind) throws Exception {
		boolean hyper = imp.getOpenAsHyperStack();
		StackWindow window = bare(kind);
		set(ImageWindow.class, window, "imp", imp);
		QuietCanvas canvas = bare(QuietCanvas.class);
		set(ij.gui.ImageCanvas.class, canvas, "srcRect", new Rectangle(W, H));
		set(ImageWindow.class, window, "ic", canvas);
		int c = hyper ? imp.getNChannels() : 1, z = hyper ? imp.getNSlices() : imp.getStackSize(), t = hyper ? imp.getNFrames() : 1;
		set(StackWindow.class, window, "nChannels", c);
		set(StackWindow.class, window, "nSlices", z);
		set(StackWindow.class, window, "nFrames", t);
		set(StackWindow.class, window, "hyperStack", hyper);
		for (String at : new String[] { "c", "z", "t" }) set(StackWindow.class, window, at, 1);
		if (c > 1) set(StackWindow.class, window, "cSelector", slider(c));
		if (z > 1) set(StackWindow.class, window, "zSelector", slider(z));
		if (t > 1) set(StackWindow.class, window, "tSelector", slider(t));
		set(ImagePlus.class, imp, "win", window);
		windows().add(window);
		WindowManager.setTempCurrentImage(imp);
		Thread slider = new Thread(window, "zSelector");
		set(StackWindow.class, window, "thread", slider);
		slider.start();
		until(() -> slider.getState() == Thread.State.WAITING);
		return window;
	}

	/** Ends the window's thread. */
	static void end(StackWindow window) throws Exception {
		set(StackWindow.class, window, "done", true);
		synchronized (window) {
			window.notify();
		}
		Thread slider = (Thread) field(StackWindow.class, "thread").get(window);
		slider.join(5000);
		assertFalse("the window's thread goes on", slider.isAlive());
		windows().clear();
		WindowManager.setTempCurrentImage(null);
		// (windowOf may have run on another thread, as the event thread, for which ImageJ would keep the image)
		((Map<?, ?>) field(WindowManager.class, "tempImageTable").get(null)).values().removeIf(imp -> imp == window.getImagePlus());
	}

	/** The window's drawing, for which there is no display. */
	static class QuietWindow extends StackWindow {
		QuietWindow() {
			super(null);
		}
		@Override public void repaint() {}
		@Override public boolean isVisible() { return true; }
		@Override public String getTitle() { return "a window"; }
		@Override public void setTitle(String title) {}
		@Override public boolean close() { return true; }
		@Override public void removeMouseWheelListener(MouseWheelListener l) {
			Consumer<StackWindow> test = removes;
			if (test != null) test.accept(this);
			super.removeMouseWheelListener(l);
		}
	}

	/** As VIB's Scrollable StackWindow of Fiji: twice in its own list, it leaves out every other call. (Not in QuietWindow: a failed step looks who asked for it.) */
	static final class EverySecondWindow extends QuietWindow {
		private static final long serialVersionUID = 1L;
		private int calls;

		@Override public void mouseWheelMoved(MouseWheelEvent e) {
			if ((calls++ & 1) == 1) super.mouseWheelMoved(e);
		}
	}

	/** Told before a listener of the wheel is taken from a window. */
	private static volatile Consumer<StackWindow> removes;

	static class QuietCanvas extends ij.gui.ImageCanvas {
		volatile int drawn;
		QuietCanvas() {
			super(null);
		}
		@Override public void repaint() {}
		@Override public void repaint(int x, int y, int w, int h) {}
		@Override public void setImageUpdated() { drawn++; }
		@Override public boolean cursorOverImage() { return false; }
	}

	static class QuietBar extends Scrollbar {
		volatile int at, last;
		@Override public int getValue() { return at; }
		@Override public void setValue(int to) {
			at = Math.max(1, Math.min(last, to));
		}
		@Override public int getMaximum() { return last + 1; }
	}

	interface Condition {
		boolean holds() throws Exception;
	}

	static boolean until(Condition c) throws Exception {
		return until(c, 5000);
	}

	static boolean until(Condition c, long ms) throws Exception {
		for (long end = System.nanoTime() + ms * 1000000L; System.nanoTime() < end; Thread.sleep(2))
			if (c.holds()) return true;
		return false;
	}

	private ScrollbarWithLabel selector(char axis) throws Exception {
		return (ScrollbarWithLabel) field(StackWindow.class, axis + "Selector").get(window);
	}

	/** The user drags the slider of an axis there; back once the window's thread is through with it. */
	private void drag(char axis, int to) throws Exception {
		// (a command that was run before has ImageJ set the slider to its slice, later on the event thread: not after this has moved it)
		EventQueue.invokeAndWait(() -> {});
		pull(axis, to);
		settle();
	}

	private void pull(char axis, int to) throws Exception {
		assertTrue("the slider's thread has ended", slider.isAlive());
		moved(window, selector(axis), to);
	}

	/** What ImageJ's scrollbar tells its window when it is moved. */
	static void moved(StackWindow window, ScrollbarWithLabel s, int to) throws Exception {
		s.setValue(to);
		window.adjustmentValueChanged(new AdjustmentEvent(bare(QuietBar.class), 0, AdjustmentEvent.TRACK, to) {
			@Override public Object getSource() { return s; }
		});
	}

	/** Whether the thread is in a step, where it may wait too (for a lock, or a read). */
	static boolean steps(Thread t) {
		for (StackTraceElement e : t.getStackTrace()) if (e.getMethodName().equals("setSlice")) return true;
		return false;
	}

	/** Whether the image's own thread goes to where the window's slider or wheel leads. */
	static boolean goes() {
		for (Thread t : Thread.getAllStackTraces().keySet()) if (t.getName().equals("PFV wheel")) return true;
		return false;
	}

	private void settle() throws Exception {
		Field next = field(StackWindow.class, "slice");
		assertTrue("the slider's thread is not through", until(() -> !slider.isAlive() || (next.getInt(window) == 0 && slider.getState() == Thread.State.WAITING && !steps(slider)) && !goes()));
		for (int k = 0; k < 3; k++) {
			// (the wheel's step begins on the event thread)
			EventQueue.invokeAndWait(() -> {});
			assertTrue("the step is not through", until(() -> !goes()));
		}
	}

	/** A tick of the wheel over the window, down or up, as Java hands it to ImageJ's window. */
	private void wheel(int ticks) throws Exception {
		tick(ticks);
		settle();
	}

	private void tick(int ticks) throws Exception {
		tick(window, ticks);
	}

	static void tick(StackWindow window, int ticks) throws Exception {
		Canvas under = new Canvas();
		// (an image shown while it is read has its own listener there, and a tool of Fiji's one more)
		MouseWheelListener[] its = window.getMouseWheelListeners();
		for (MouseWheelListener l : its) under.addMouseWheelListener(l);
		if (its.length == 0) under.addMouseWheelListener(window);
		Toolkit.getDefaultToolkit().getSystemEventQueue().postEvent(new MouseWheelEvent(under, MouseEvent.MOUSE_WHEEL, 0, 0, 1, 1, 1, 1, 0, false, MouseWheelEvent.WHEEL_UNIT_SCROLL, 1, ticks));
	}

	/** The key > or <: as ImageJ runs its command, in a thread of its own; an exception it ends in goes to the console, without ImageJ's window. */
	private void key(ImagePlus imp, boolean next) throws Exception {
		IJ.doCommand(imp, next ? "Next Slice [>]" : "Previous Slice [<]");
		until(() -> {
			for (Thread t : Thread.getAllStackTraces().keySet()) if (t.getName().contains(" Slice [")) return false;
			return true;
		});
		settle();
	}

	private int messages() {
		return said.toString().split(TELLS, -1).length - 1;
	}

	// --- Images ---

	private static ImagePlus open(File f) {
		System.setProperty(FORCE_VIRTUAL, "true");
		try {
			ImagePlus imp = f.isDirectory() ? new PRZ(f.getPath(), false).getImp() : new PRT(f.getPath(), false).getImp();
			assertTrue(imp.getStack().isVirtual());
			((ij.ParallelVirtualStack) imp.getStack()).setReadAhead(false);
			return imp;
		}
		finally {
			System.clearProperty(FORCE_VIRTUAL);
		}
	}

	private File tiff(String name) throws Exception {
		return TiffFixture.write(new File(tmp.getRoot(), name), W, H, 40, 1, true);
	}

	/** (t, c, z, y, x) = (3, 2, 12, H, W), a chunk for 4 planes. */
	private File zarr(String name) throws Exception {
		return ZarrFixture.writeV2Zstd(new File(tmp.getRoot(), name), new long[] { 3, 2, 12, H, W }, new long[] { 1, 1, 4, H, W },
			"{\"_ARRAY_DIMENSIONS\": [\"t\", \"c\", \"z\", \"y\", \"x\"]}");
	}

	/** 40 slices, of which the 20th is damaged. */
	private File damagedTiff(String name) throws Exception {
		File f = new File(tmp.getRoot(), name);
		TiffFixture.writeZstd(f, W, H, 40, 5);
		byte[] b = Files.readAllBytes(f.toPath());
		int at = strip(b, 3 * 19);
		for (int k = 0; k < 8; k++) b[at + k] = 7;
		Files.write(f.toPath(), b);
		return f;
	}

	private static File damage(File chunk) throws Exception {
		Files.write(chunk.toPath(), new byte[] { 1, 2, 3, 4, 5, 6, 7, 8, 9 });
		return chunk;
	}

	// --- The slider and the wheel tell ---

	/** So many messages, of which one has the text, and an empty plane in the window's image; none of the steps so far ended in an exception. */
	private void assertTold(String what, int messages, String text) {
		assertEquals(what + ", messages: " + said, messages, messages());
		assertTrue(what + ": " + said, said.toString().contains(text + TELLS));
		assertFalse(what + ": " + said, said.toString().contains(STAYS));
		assertEquals(what + ", exceptions: " + ended, 0, ended.size());
		assertTrue(what + ", another picture at slice " + window.getImagePlus().getCurrentSlice(), isEmpty(held(window.getImagePlus())));
		assertTrue(what + ": the slider's thread has ended", slider.isAlive());
	}

	/** (Left of the text, which reaches the last row's other pixels with some systems' fonts; the files of these tests have no 0 there.) */
	private static boolean isEmpty(ImageProcessor ip) {
		return java.lang.reflect.Array.getInt(UnreadPlane.raw(ip), W * (H - 1)) == 0;
	}

	/** The image's processor as it is, by whoever looks: getProcessor() would have an empty slice read again. */
	private static ImageProcessor held(ImagePlus imp) {
		try {
			return (ImageProcessor) field(ImagePlus.class, "ip").get(imp);
		}
		catch (Exception e) {
			throw new AssertionError(e);
		}
	}

	static short[] pixels(ImagePlus imp) {
		return (short[]) UnreadPlane.raw(held(imp));
	}

	/** What a plugin gets that reads slice n. */
	private static String fails(ImagePlus imp, int n) {
		String m = error(imp, n);
		assertTrue("slice " + n + " can be read", m != null);
		return m;
	}

	@Test
	public void theSliderOfATiffTellsOnce() throws Exception {
		File f = tiff("stack.tif");
		show(open(f));
		drag('z', 3);
		drag('z', 16);   // (the first 16 planes are read together)
		wheel(-1);
		assertEquals("a plane that is held: " + said, 0, messages());
		assertTrue(f.delete());
		drag('z', 20);
		String gone = "stack.tif cannot be read any more: since it was opened it was moved, renamed or deleted, or its disk cannot be reached";
		assertTold("the slider", 1, gone);
		assertEquals("who reads it gets the exception as it is", gone, fails(window.getImagePlus(), 20));
		for (int k = 0; k < 3; k++) wheel(1);
		assertTold("the wheel afterwards", 1, gone);
		assertEquals(23, window.getImagePlus().getCurrentSlice());
		drag('z', 16);
		assertArrayEquals("back at one that is held", TiffFixture.plane(W, H, 15, 0), pixels(window.getImagePlus()));
	}

	@Test
	public void theWheelTellsOnceForEachCause() throws Exception {
		File f = tiff("wheel.tif");
		byte[] whole = Files.readAllBytes(f.toPath());
		show(open(f));
		drag('z', 16);
		TiffFixture.write(f, H, W + 1, 40, 1, true);
		wheel(1);
		assertTrue(said.toString(), said.toString().contains("wheel.tif has changed since it was opened") && !said.toString().contains("damaged"));
		assertEquals(said.toString(), 1, messages());
		wheel(1);
		assertEquals("the same cause: " + said, 1, messages());
		assertTrue(f.delete());
		wheel(1);
		assertTold("another cause", 2, "or its disk cannot be reached");
		Files.write(f.toPath(), whole);
		wheel(1);
		assertEquals("the file is back: " + said, 2, messages());
		assertArrayEquals(TiffFixture.plane(W, H, 19, 0), pixels(window.getImagePlus()));
	}

	/** The error of a damaged TIFF names no file: the message does. */
	@Test
	public void theMessageNamesTheFile() throws Exception {
		File f = damagedTiff("named.tif");
		show(open(f));
		drag('z', 20);
		assertTold("damaged", 1, "Slice 20: named.tif: " + fails(window.getImagePlus(), 20));
		assertTrue(said.toString(), said.toString().contains("damaged?"));
	}

	@Test
	public void theSliderOfAZarrTellsOnce() throws Exception {
		File f = zarr("hyper.zarr");
		// (two chunks: their names, which the errors hold, differ)
		damage(new File(f, "1/0/0/0/0"));
		damage(new File(f, "2/0/1/0/0"));
		ImagePlus imp = open(f);
		show(imp);
		drag('z', 3);
		assertEquals(said.toString(), 0, messages());
		drag('t', 2);
		String first = fails(imp, imp.getCurrentSlice());
		assertTold("t to 2", 1, first);
		assertTrue(said.toString(), said.toString().contains("hyper.zarr") && said.toString().contains("Reading the Zarr failed: "));
		// Another window's thread on the same stack, and the other chunk. (The first's goes on: it would keep the image for all later tests)
		end(window);
		show(imp);
		imp.setPosition(1, 5, 1);
		drag('t', 3);
		assertTold("t to 3", 1, first);
		assertFalse("the same chunk", first.equals(fails(imp, imp.getCurrentSlice())));
	}

	/** Of a folder the window goes on: an empty plane that names the file, a message once for a cause, and a line in the Log for each file. */
	@Test
	public void aFolderGoesOn() throws Exception {
		File dir = tmp.newFolder("folder");
		for (int i = 0; i < 40; i++) TiffFixture.write(new File(dir, String.format("f%02d.tif", i)), W, H, 1, 1, true);
		ImagePlus imp = ij.plugin.ParallelFolderOpener.open(dir.getPath(), "virtual", null);
		((ParallelVirtualStack) imp.getStack()).setReadAhead(false);
		show(imp);
		for (int i : new int[] { 20, 21, 30 }) assertTrue(new File(dir, "f" + i + ".tif").delete());
		drag('z', 20);
		Object good = imp.getProcessor().getPixels();
		assertEquals(said.toString(), 0, messages());
		String gone = " cannot be read any more: since it was opened it was moved, renamed or deleted, or its disk cannot be reached";
		drag('z', 21);
		assertTrue(said.toString(), said.toString().contains("f20.tif" + gone + TELLS));
		assertEquals(21, imp.getCurrentSlice());
		short[] empty = pixels(imp);
		assertFalse("the plane before", java.util.Arrays.equals((short[]) good, empty));
		// (left of the text, which reaches the last row's other pixels with some systems' fonts)
		assertEquals(0, empty[W * (H - 1)]);
		assertTrue("the test's own pixel", ((short[]) good)[W * (H - 1)] != 0);
		assertFalse("it does not say which file", java.util.Arrays.equals(new short[W * H], empty));
		wheel(1);
		drag('z', 31);
		drag('z', 21);
		assertEquals("one message: " + said, 2, said.toString().split("The window shows an empty plane", -1).length);
		for (String f : new String[] { "f20", "f21", "f30" }) assertTrue(said.toString(), said.toString().contains(f + ".tif" + gone));
		assertEquals("a line for each: " + said, 1 + 1 + 3, said.toString().split("cannot be read any more", -1).length);
		assertTrue("the slider goes on", slider.isAlive());
		assertEquals(ended.toString(), 0, ended.size());
		drag('z', 32);
		wheel(1);
		assertEquals(33, imp.getCurrentSlice());
		assertArrayEquals((short[]) new PRT(new File(dir, "f32.tif").getPath(), false).getImp().getProcessor().getPixels(), pixels(imp));
		// Everyone else gets the error
		assertFails("a script", "f20.tif" + gone, () -> imp.getStack().getProcessor(21));
	}

	private static volatile boolean waits, under;
	private static volatile String measured;

	/** Commands that a macro runs: one that goes to slice 21, one that reads every slice, and one that waits. */
	public static class Goes implements ij.plugin.PlugIn {
		@Override
		public void run(String how) {
			if (how.equals("nothing")) return;
			if (how.equals("steps") || how.equals("tries")) {
				ImagePlus imp = IJ.getImage();
				try {
					IJ.run(imp, "Next Slice [>]", "");
					measured = "slice " + imp.getCurrentSlice();
				}
				catch (RuntimeException e) {
					java.io.StringWriter text = new java.io.StringWriter();
					e.printStackTrace(new java.io.PrintWriter(text, true));   // (as a script's console does)
					measured = text.toString().contains("IllegalStateException: f20.tif" + GONE) ? "ended" : "ended by " + text;
					if (how.equals("steps")) throw e;
				}
				return;
			}
			if (how.equals("wait")) {
				under = true;
				while (waits) IJ.wait(5);
				under = false;
				return;
			}
			ImagePlus imp = IJ.getImage();
			if (how.equals("slice")) imp.setSlice(21);
			else {
				ij.plugin.ZProjector z = new ij.plugin.ZProjector(imp);
				z.setMethod(ij.plugin.ZProjector.MAX_METHOD);
				z.doProjection();
			}
		}
	}

	private static final String GONE = " cannot be read any more: since it was opened it was moved, renamed or deleted, or its disk cannot be reached";

	/** 40 files of one slice as a virtual stack in a window, f20.tif (slice 21) gone. */
	private ImagePlus withoutTheTwentyFirst(String name) throws Exception {
		File dir = tmp.newFolder(name);
		for (int i = 0; i < 40; i++) TiffFixture.write(new File(dir, String.format("f%02d.tif", i)), W, H, 1, 1, true);
		ImagePlus imp = ij.plugin.ParallelFolderOpener.open(dir.getPath(), "virtual", null);
		((ParallelVirtualStack) imp.getStack()).setReadAhead(false);
		show(imp);
		assertTrue(new File(dir, "f20.tif").delete());
		return imp;
	}

	private void assertEmpty(String what, ImagePlus imp) {
		assertEquals(what, 21, imp.getCurrentSlice());
		assertEquals(what, 0, (pixels(imp))[W * (H - 1)]);
		assertTrue(what + ": " + said, said.toString().contains("f20.tif" + GONE + "\n \nThe window shows an empty plane"));
		assertFalse(what + ": " + said, said.toString().contains("Exception"));
		assertFalse("another file is named: " + said, said.toString().contains("f21.tif"));
	}

	/** The keys (the arrows run the same commands) and Play go on as the slider does. */
	@Test
	public void theKeysAndPlayOfAFolderGoOn() throws Exception {
		ImagePlus imp = withoutTheTwentyFirst("keys");
		drag('z', 20);
		key(imp, true);
		assertEmpty("the key >", imp);
		key(imp, true);
		assertEquals(22, imp.getCurrentSlice());
		assertTrue((pixels(imp))[W * (H - 1)] != 0);
		key(imp, false);
		assertEmpty("the key <", imp);
		drag('z', 17);
		imp.getCalibration().fps = 200;
		IJ.doCommand(imp, "Start Animation [\\]");
		assertTrue("Play stopped at " + imp.getCurrentSlice() + ": " + said, until(() -> imp.getCurrentSlice() > 25));
		window.setAnimate(false);
		assertTrue(until(() -> {
			for (Thread t : Thread.getAllStackTraces().keySet()) if (t.getName().contains("Start Animation")) return false;
			return true;
		}));
		assertFalse(said.toString(), said.toString().contains("Exception"));
	}

	@Test
	public void theWheelOverAFoldersHyperstackGoesOn() throws Exception {
		File dir = tmp.newFolder("cameras");
		for (int t = 0; t < 16; t++)
			for (int c = 0; c < 2; c++) TiffFixture.write(new File(dir, String.format("scan_Cam%s_ch0_t%04d.tif", c == 0 ? "A" : "B", t)), W, H, 1, 1, true);
		ImagePlus imp = ij.plugin.ParallelFolderOpener.open(dir.getPath(), "virtual", null);
		assertArrayEquals(new int[] { W, H, 2, 1, 16 }, imp.getDimensions());
		((ParallelVirtualStack) imp.getStack()).setReadAhead(false);
		show(imp);
		drag('t', 11);
		assertTrue(new File(dir, "scan_CamB_ch0_t0011.tif").delete());
		drag('t', 12);
		assertEquals("camera A is there: " + said, 0, said.toString().split("cannot be read", -1).length - 1);
		wheel(1);   // (to camera B)
		assertEquals(2, imp.getChannel());
		assertEquals(12, imp.getFrame());
		assertEquals(0, (pixels(imp))[W * (H - 1)]);
		assertTrue(said.toString(), said.toString().contains("scan_CamB_ch0_t0011.tif" + GONE + "\n \nThe window shows an empty plane"));
		assertFalse(said.toString(), said.toString().contains("Exception"));
	}

	/** A save has the wheel take the image's lock before the window's (see Background): its step is ImageJ's window's still. */
	@Test
	public void theWheelGoesOnAfterASave() throws Exception {
		ImagePlus imp = withoutTheTwentyFirst("saved");
		savedOnce(imp);
		drag('z', 20);
		wheel(1);
		assertEmpty("after a save", imp);
	}

	private void savedOnce(ImagePlus imp) throws Exception {
		window.addMouseWheelListener(window); // (as ImageJ's own window has itself)
		Background.save(imp, "test", () -> {}).join(30000);
		assertFalse("still locked", imp.isLocked());
		assertFalse("still ImageJ's own", window.getMouseWheelListeners()[0] == window);
	}

	/** What one of Fiji's tools with a wheel of its own does with it: here nothing. */
	private static final MouseWheelListener A_TOOL = e -> {
	};

	/** Fiji's tools put a listener of theirs in the place of ImageJ's (see Background): its step is ImageJ's window's still, before a save and after it. */
	@Test
	public void theWheelGoesOnWithAToolOfFijis() throws Exception {
		for (String when : new String[] { "a tool", "two tools", "a tool, then a save", "a save, then a tool" }) {
			ImagePlus imp = withoutTheTwentyFirst(when.replaceAll("[^a-z]", ""));
			if (when.startsWith("a save")) savedOnce(imp);
			else window.addMouseWheelListener(window); // (as ImageJ's own window has itself)
			AbstractTool.start(window, A_TOOL);
			if (when.equals("two tools")) AbstractTool.start(window, A_TOOL);
			if (when.endsWith("a save")) Background.save(imp, "test", () -> {}).join(30000);
			drag('z', 20);
			wheel(1);
			assertEmpty(when, imp);
			again();
		}
	}

	/** The same over a single file open as a virtual stack: slice, picture, exceptions and message are what they are without a tool. */
	@Test
	public void theWheelOverASingleFileTellsWithAToolOfFijis() throws Exception {
		StringBuilder found = new StringBuilder(), expected = new StringBuilder();
		for (String kind : new String[] { "a TIFF", "a Zarr" }) {
			String without = null;
			for (String when : new String[] { "no tool", "a tool", "a tool, a save", "a save, a tool" }) {
				boolean tiff = kind.equals("a TIFF");
				File dir = tmp.newFolder((kind + when).replaceAll("[^a-zA-Z]", "")), f = new File(dir, tiff ? "one.tif" : "one.zarr");
				if (tiff) TiffFixture.write(f, W, H, 40, 1, true);
				else {
					ZarrFixture.writeV2Zstd(f, new long[] { 40, H, W }, new long[] { 4, H, W }, "{\"_ARRAY_DIMENSIONS\": [\"z\", \"y\", \"x\"]}");
					damage(new File(f, "5/0/0")); // (slices 21 to 24)
				}
				ImagePlus imp = open(f);
				if (!tiff) ((ParallelVirtualStack) imp.getStack()).setMaxBlockPlanes(4);
				show(imp);
				window.addMouseWheelListener(window);
				for (String then : when.split(", ")) {
					if (then.equals("a tool")) AbstractTool.start(window, A_TOOL);
					else if (then.equals("a save")) Background.save(imp, "test", () -> {}).join(30000);
				}
				drag('z', tiff ? 16 : 20); // (the first 16 planes are read together)
				if (tiff) assertTrue(f.delete());
				short[] before = (pixels(imp)).clone();
				said.reset();
				ended.clear();
				StringBuilder is = new StringBuilder();
				for (int k = 0; k < 2; k++) {
					wheel(1);
					boolean same = java.util.Arrays.equals(before, pixels(imp));
					is.append("slice ").append(imp.getCurrentSlice()).append(same ? " with the picture before" : isEmpty(held(imp)) ? " empty" : " with another picture").append(", messages: ").append(messages()).append("; ");
				}
				is.append((ended + " " + said).replace(dir.getPath(), "")).append('\n'); // (a Zarr's errors name the chunk's file)
				if (without == null) {
					without = is.toString();
					assertTrue(kind + ": " + without, without.matches("(?s)slice \\d+ empty, messages: 1; slice \\d+ empty, messages: 1; .*") && without.contains(TELLS));
				}
				found.append(kind).append(", ").append(when).append(": ").append(is);
				expected.append(kind).append(", ").append(when).append(": ").append(without);
				again();
			}
		}
		assertEquals(expected.toString(), found.toString());
	}

	/** Where ImageJ's window is in the list twice, by itself or by a tool, ours is too: VIB's window counts on it, and would move at every second turn only. */
	@Test
	public void aWindowThatIsListedTwiceMovesAsBefore() throws Exception {
		File f = tiff("twice.tif");
		StringBuilder found = new StringBuilder(), expected = new StringBuilder();
		for (String when : new String[] { "as it is", "a save", "a tool", "a tool, a save", "a save, a tool", "a tool, a tool, a save" }) {
			ImagePlus imp = HeldOpening.today(f.getPath());
			window = windowOf(imp, EverySecondWindow.class);
			slider = (Thread) field(StackWindow.class, "thread").get(window);
			for (int k = 0; k < 2; k++) window.addMouseWheelListener(window);
			for (String then : when.split(", ")) {
				if (then.equals("a tool")) AbstractTool.start(window, A_TOOL);
				else if (then.equals("a save")) Background.save(imp, "test", () -> {}).join(30000);
			}
			found.append(when).append(':');
			for (int k = 0; k < 4; k++) {
				wheel(1);
				found.append(' ').append(imp.getCurrentSlice());
			}
			found.append('\n');
			expected.append(when).append(": 2 3 4 5\n");
			again();
		}
		assertEquals(expected.toString(), found.toString());
	}

	/** A tool that starts on a thread of its own must not find the list half changed: each change is made with the window's lock, and without the image's, which comes before that. */
	@Test
	public void theListenersChangeWithTheWindowsLockAlone() throws Exception {
		List<String> locks = new CopyOnWriteArrayList<String>();
		removes = w -> locks.add(Thread.holdsLock(w) + " " + Thread.holdsLock(w.getImagePlus()));
		for (boolean read : new boolean[] { false, true }) {
			locks.clear();
			if (read) {
				HeldOpening o = new HeldOpening(tiff("locks.tif").getPath(), null, i -> {
					try {
						show(i);
						window.addMouseWheelListener(window);
					}
					catch (Exception e) {
						throw new RuntimeException(e);
					}
				});
				o.go();
				HeldOpening.settle();
			}
			else {
				ImagePlus imp = HeldOpening.made(10, W, H);
				show(imp);
				window.addMouseWheelListener(window);
				Background.save(imp, "test", () -> {}).join(30000);
			}
			assertEquals(read ? "an image shown while it is read" : "a save", java.util.Collections.singletonList("true false"), locks);
			if (!read) {
				again();
				removes = w -> locks.add(Thread.holdsLock(w) + " " + Thread.holdsLock(w.getImagePlus()));
			}
		}
	}

	/** A tool finds the listener of a save, or of an image shown while it was read, in ImageJ's place, and does not add ImageJ's beside it: a turn of the wheel is one slice, or none if the tool has used it. */
	@Test
	public void aTurnOfTheWheelIsOneSliceWithAToolOfFijis() throws Exception {
		File f = tiff("turns.tif");
		StringBuilder found = new StringBuilder(), expected = new StringBuilder();
		for (String when : new String[] { "a tool", "a save, a tool", "a tool, a save", "a save, a tool, a tool, a save", "read, a tool", "a tool, read", "read, a save, a tool, a save" }) {
			boolean[] uses = { false };
			MouseWheelListener tools = e -> {
				if (uses[0]) e.consume();
			};
			ImagePlus imp;
			if (when.contains("read")) {
				HeldOpening o = new HeldOpening(f.getPath(), null, i -> {
					try {
						show(i);
						window.addMouseWheelListener(window);
						if (when.startsWith("a tool")) AbstractTool.start(window, tools);
					}
					catch (Exception e) {
						throw new RuntimeException(e);
					}
				});
				o.go();
				HeldOpening.settle();
				imp = o.imp;
				assertTrue(imp.getClass().getName(), imp instanceof Opening.Shown);
			}
			else {
				imp = HeldOpening.today(f.getPath());
				show(imp);
				window.addMouseWheelListener(window);
			}
			for (String then : when.replaceFirst("a tool, read|read, ", "").split(", ")) {
				if (then.equals("a tool")) AbstractTool.start(window, tools);
				else if (then.equals("a save")) Background.save(imp, "test", () -> {}).join(30000);
			}
			drag('z', 5);
			found.append(when).append(':');
			for (int k = 0; k < 4; k++) {
				uses[0] = k == 2;
				wheel(1);
				found.append(' ').append(imp.getCurrentSlice());
			}
			found.append('\n');
			expected.append(when).append(": 6 7 7 8\n");
			again();
		}
		assertEquals(expected.toString(), found.toString());
	}

	/** A save takes over from a tool's listener too: else a turn of the wheel would take the window's lock before the image's, which a save takes first, and each could wait for the other. */
	@Test
	public void theWheelHasTheImagesLockFirstAfterAToolAndASave() throws Exception {
		List<Boolean> first = new CopyOnWriteArrayList<Boolean>();
		ImagePlus imp = new ImagePlus("locked", HeldOpening.made(10, W, H).getStack()) {
			// (the wheel asks for it first, with the window's lock)
			@Override
			public int getCurrentSlice() {
				if (EventQueue.isDispatchThread() && Thread.holdsLock(window)) first.add(Thread.holdsLock(this));
				return super.getCurrentSlice();
			}
		};
		show(imp);
		window.addMouseWheelListener(window);
		AbstractTool.start(window, A_TOOL);
		Background.save(imp, "test", () -> {}).join(30000);
		wheel(1);
		assertEquals(2, imp.getCurrentSlice());
		assertFalse("not asked", first.isEmpty());
		assertFalse("the window's lock came first", first.contains(false));
	}

	/** The same of a single file, of hyperstacks, and of an image shown while it was read, in its window or another: all that the wheel says and shows is what it is without a save. */
	@Test
	public void theWheelTellsTheSameAfterASave() throws Exception {
		for (String kind : new String[] { "a TIFF", "a Zarr", "a Zarr's hyperstack", "a folder's hyperstack", "turned virtual", "turned virtual, in another window" }) {
			String without = null;
			for (boolean save : new boolean[] { false, true }) {
				File dir = tmp.newFolder(kind.replaceAll("[^a-zA-Z]", "") + save), gone;
				ImagePlus imp;
				char axis = 'z';
				int before = 16;
				if (kind.equals("a folder's hyperstack")) {
					for (int t = 0; t < 16; t++)
						for (int c = 0; c < 2; c++) TiffFixture.write(new File(dir, String.format("scan_Cam%s_ch0_t%04d.tif", c == 0 ? "A" : "B", t)), W, H, 1, 1, true);
					imp = ij.plugin.ParallelFolderOpener.open(dir.getPath(), "virtual", null);
					((ParallelVirtualStack) imp.getStack()).setReadAhead(false);
					show(imp);
					gone = new File(dir, "scan_CamB_ch0_t0011.tif");
					axis = 't';
					before = 12;
				}
				else if (kind.startsWith("a Zarr")) {
					boolean hyper = kind.endsWith("hyperstack");
					File f = new File(dir, "wheel.zarr");
					if (hyper) ZarrFixture.writeV2Zstd(f, new long[] { 2, 2, 40, H, W }, new long[] { 1, 1, 4, H, W }, "{\"_ARRAY_DIMENSIONS\": [\"t\", \"c\", \"z\", \"y\", \"x\"]}");
					else ZarrFixture.writeV2Zstd(f, new long[] { 40, H, W }, new long[] { 4, H, W }, "{\"_ARRAY_DIMENSIONS\": [\"z\", \"y\", \"x\"]}");
					imp = open(f);
					((ParallelVirtualStack) imp.getStack()).setMaxBlockPlanes(4);
					show(imp);
					gone = null;
					// (over a hyperstack the wheel goes to the other channel)
					damage(new File(f, hyper ? "0/1/4/0/0" : "5/0/0"));
					before = 20;
				}
				else {
					gone = TiffFixture.write(new File(dir, "wheel.tif"), W, H, 40, 1, true);
					imp = kind.equals("a TIFF") ? open(gone) : turnedVirtual(gone);
					if (kind.equals("a TIFF")) show(imp);
					else if (kind.endsWith("window")) {
						end(window);
						show(imp);
					}
				}
				String what = kind + (save ? ", after a save" : ", without");
				if (save && kind.equals("turned virtual")) Background.save(imp, "test", () -> {}).join(30000);
				else if (save) savedOnce(imp);
				drag(axis, before);
				assertTrue(what, gone == null || gone.delete());
				said.reset();
				ended.clear();
				wheel(1);
				wheel(1);
				String found = imp.getCurrentSlice() + " " + java.util.Arrays.toString(pixels(imp)) + "\n" + ended + "\n" + said;
				// (without the frames of ImageJ's report of a command's exception, where the listener is one)
				found = found.replace(dir.getPath(), "").replaceAll("\\s+at [^\n]*", "");
				assertTrue(what + ": " + ended + said, found.contains(kind.startsWith("a Zarr") ? "Zarr" : "cannot be read any more"));
				if (!save) without = found;
				else assertEquals(what, without, found);
				again();
			}
		}
	}

	/** Without memory for what a save does with the window at its end, the image is free all the same. */
	@Test
	public void aSaveThatEndsWithoutMemoryLeavesTheImageFree() throws Exception {
		AtomicBoolean full = new AtomicBoolean();
		ImagePlus imp = new ImagePlus("full", HeldOpening.made(2, W, H).getStack()) {
			@Override
			public ij.gui.ImageWindow getWindow() {
				if (full.get()) throw new OutOfMemoryError("(as if the heap were full)");
				return super.getWindow();
			}
		};
		Background.save(imp, "test", () -> full.set(true)).join(30000);
		full.set(false);
		assertFalse("still locked", imp.isLocked());
	}

	private Thread macro(ImagePlus imp, String macro) {
		Thread t = new Thread(() -> {
			WindowManager.setTempCurrentImage(imp);
			new Interpreter().run(macro);
		}, "macro");
		t.start();
		return t;
	}

	/** A macro whose command comes to the slice does not go on with the one before; one that does not come to it does, whatever the user's keys come to. */
	@Test
	public void macrosEndAtAFoldersGoneFile() throws Exception {
		ImagePlus imp = withoutTheTwentyFirst("macros");
		File on = new File(tmp.getRoot(), "went on.txt"), go = new File(tmp.getRoot(), "go.txt");
		String then = " File.saveString(\"on\", \"" + on.getPath().replace('\\', '/') + "\");";
		for (String step : new String[] { "run(\"Next Slice [>]\");", "run(\"Set Slice...\", \"slice=21\");", "run(\"Z Project...\", \"projection=[Max Intensity]\");", "setSlice(21);",
			"function all() { for (i = 0; i < 9; i++) run(\"Next Slice [>]\"); } all();",
			"for (i = 0; i < 3; i++) { for (j = 0; j < 3; j++) { run(\"Next Slice [>]\"); k = j; } }",
			"for (;;) { run(\"Next Slice [>]\"); }", "eval(\"for (;;) run('Next Slice [>]');\"); exit;",
			"i = 0; while (i < 3) { do { run(\"Next Slice [>]\"); i++; } while (i < 3); }" }) {
			drag('z', 20);
			said.reset();
			ended.clear();
			Thread macro = macro(imp, step + then);
			macro.join(20000);
			assertFalse(step, macro.isAlive());
			assertFalse(step + " went on: " + said, on.exists());
			assertTrue(step + ": " + said + ended, (said.toString() + ended).contains("f20.tif" + GONE));
			assertFalse(step + ": " + said, said.toString().contains("The window shows an empty plane"));
		}
		// Healthy slices, and a macro that waits while a key comes to the gone one
		drag('z', 18);
		Thread macro = macro(imp, "run(\"Next Slice [>]\"); setSlice(30); setSlice(20); while (!File.exists(\"" + go.getPath().replace('\\', '/') + "\")) wait(5);" + then);
		assertTrue(until(() -> imp.getCurrentSlice() == 20 && Interpreter.getInstance() != null));
		said.reset();
		key(imp, true);
		assertEmpty("the key", imp);
		assertTrue("the key ended the macro", macro.isAlive());
		Files.write(go.toPath(), new byte[1]);
		macro.join(20000);
		assertTrue("the macro did not go on: " + said + ended, on.exists());
	}

	/** Of two macros at once the one that comes to the slice ends, not the one started last. */
	@Test
	public void anotherMacroGoesOn() throws Exception {
		ImagePlus imp = withoutTheTwentyFirst("two macros");
		drag('z', 20);
		String dir = tmp.getRoot().getPath().replace('\\', '/') + "/";
		String until = "while (!File.exists(\"" + dir + "%s\")) wait(5); ", then = " File.saveString(\"on\", \"" + dir + "%s\");";
		Thread first = macro(imp, String.format(until, "go1") + "run(\"Next Slice [>]\");" + String.format(then, "on1"));
		assertTrue(until(() -> Interpreter.getInstance() != null));
		Interpreter its = Interpreter.getInstance();
		Thread last = macro(imp, String.format(until, "go2") + String.format(then, "on2"));
		assertTrue(until(() -> Interpreter.getInstance() != its && Interpreter.getInstance() != null));
		Files.write(new File(tmp.getRoot(), "go1").toPath(), new byte[1]);
		first.join(20000);
		assertFalse(first.isAlive());
		assertFalse("the first went on: " + said, new File(tmp.getRoot(), "on1").exists());
		assertTrue("the other ended", last.isAlive());
		Files.write(new File(tmp.getRoot(), "go2").toPath(), new byte[1]);
		last.join(20000);
		assertTrue("the other did not go on: " + said + ended, new File(tmp.getRoot(), "on2").exists());
	}

	/** A plugin that a macro runs, and that runs the command itself, ends too, and the macro with it; not one whose plugin deals with the error. */
	@Test
	public void aMacrosPluginEndsAtAFoldersGoneFile() throws Exception {
		ImagePlus imp = withoutTheTwentyFirst("a plugin of a macro");
		File on = new File(tmp.getRoot(), "went on");
		String then = " File.saveString(\"on\", \"" + on.getPath().replace('\\', '/') + "\");";
		for (String how : new String[] { "steps", "tries" }) {
			drag('z', 20);
			said.reset();
			measured = null;
			Thread macro = macro(imp, "run(\"Goes " + how + "\");" + then);
			macro.join(20000);
			assertFalse(how, macro.isAlive());
			assertEquals(how, "ended", measured);
			assertEquals(how + ": " + said, how.equals("tries"), on.exists());
			assertEquals(how + ", told once in the Log: " + said, 2, (" " + said).split("(^ |\\n)f20\\.tif cannot be read", -1).length);
			assertEquals(how + ": " + said, how.equals("steps"), said.toString().contains("The macro that came to it was ended"));
		}
		drag('z', 18);
		IJ.run(imp, "Next Slice [>]", "");
		assertEquals("the command after it", 19, imp.getCurrentSlice());
		assertFalse("ImageJ takes a macro to run", IJ.macroRunning());
		// By the user, from the menu: ImageJ shows the error
		drag('z', 20);
		said.reset();
		measured = null;
		IJ.doCommand(imp, "Goes steps");
		assertTrue(said.toString(), until(() -> said.toString().contains("at " + Goes.class.getName() + ".run")));
		assertEquals("ended", measured);
	}

	/** After such an error the image is not its thread's current one any more, which would hide the window chosen next; one that the caller had set is. */
	@Test
	public void theCurrentImageAfterAFoldersGoneFile() throws Exception {
		ImagePlus imp = withoutTheTwentyFirst("current");
		drag('z', 20);
		boolean[] ended = new boolean[2];
		ImagePlus[] current = new ImagePlus[2];
		EventQueue.invokeAndWait(() -> {
			for (int k = 0; k < 2; k++) {
				imp.setSlice(20);
				WindowManager.setTempCurrentImage(k == 0 ? null : imp);
				try {
					if (k == 0) IJ.run(imp, "Next Slice [>]", "");
					else IJ.run("Next Slice [>]", "");
				}
				catch (RuntimeException e) {
					ended[k] = true;
				}
				current[k] = WindowManager.getTempCurrentImage();
				WindowManager.setTempCurrentImage(null);
			}
		});
		assertTrue(ended[0] && ended[1]);
		assertNull("run(imp, ...)", current[0]);
		assertSame("run(...)", imp, current[1]);
	}

	/** Scripts and macros that come to the slice again and again end no other that runs commands all the time. */
	@Test
	public void othersBesideAGoneFileGoOn() throws Exception {
		ImagePlus imp = withoutTheTwentyFirst("others");
		drag('z', 20);
		ImagePlus another = new ImagePlus("another", new ij.process.ByteProcessor(9, 9));
		boolean batch = Interpreter.batchMode;
		for (boolean macros : new boolean[] { false, true }) {
			boolean[] stop = { false };
			int[] times = new int[2];
			Interpreter.batchMode = !macros;   // (ImageJ cancels a script's command only so, or with its window open)
			Thread other = new Thread(() -> {
				while (!stop[0]) {
					String end = "whole";
					if (macros) end = IJ.runMacro("for (i = 0; i < 100; i++) { run(\"Goes nothing\"); x = 0; for (j = 0; j < 9; j++) x += getWidth(); } return \"whole\";");
					else try {
						IJ.run(another, "Goes nothing", "");
					}
					catch (RuntimeException e) {
						end = e.toString();
					}
					times["whole".equals(end) ? 0 : 1]++;
				}
			}, "other");
			WindowManager.setTempCurrentImage(other, another);
			other.start();
			int ended = 0;
			for (int k = 0; k < 400; k++) {
				imp.setSlice(20);
				WindowManager.setTempCurrentImage(imp);
				if (macros) IJ.runMacro("run(\"Next Slice [>]\");");
				else try {
					IJ.run(imp, "Next Slice [>]", "");
				}
				catch (RuntimeException e) {
					ended++;
				}
			}
			stop[0] = true;
			other.join(20000);
			Interpreter.batchMode = batch;
			assertFalse("the other hangs: " + java.util.Arrays.toString(other.getStackTrace()), other.isAlive());
			assertEquals("others ended, macros " + macros, 0, times[1]);
			assertTrue("the other did nothing", times[0] > 0);
			if (!macros) assertEquals("scripts that came to it", 400, ended);
		}
	}

	/** A plugin or script that runs the command, or calls ImageJ's Animator, gets the plane's exception. */
	@Test
	public void pluginsEndAtAFoldersGoneFile() throws Exception {
		ImagePlus imp = withoutTheTwentyFirst("plugins");
		drag('z', 20);
		try {
			assertFails("IJ.run", "f20.tif" + GONE, () -> {
				IJ.run(imp, "Next Slice [>]", "");
				return null;
			});
			assertTrue(said.toString(), said.toString().contains("f20.tif" + GONE));
			assertFalse("ImageJ takes a macro to run", IJ.macroRunning());
			drag('z', 18);
			IJ.run(imp, "Next Slice [>]", "");
			assertEquals("the command after it", 19, imp.getCurrentSlice());
			// Another thread's command is not canceled with it
			drag('z', 20);
			assertEquals(20, imp.getCurrentSlice());
			waits = true;
			String[] end = { null };
			Thread other = new Thread(() -> {
				try {
					IJ.run("Wait", "");
					end[0] = "through";
				}
				catch (RuntimeException e) {
					end[0] = e.toString();
				}
			}, "other");
			other.start();
			assertTrue(until(() -> under));
			assertFails("IJ.run beside another", "f20.tif" + GONE, () -> {
				IJ.run(imp, "Next Slice [>]", "");
				return null;
			});
			waits = false;
			other.join(20000);
			assertEquals("through", end[0]);
		}
		finally {
			waits = false;
		}
		drag('z', 20);
		assertFails("Animator", "f20.tif" + GONE, () -> {
			new ij.plugin.Animator().run("next");
			return null;
		});
		assertFalse(said.toString(), said.toString().contains("The window shows an empty plane"));
	}

	/** The text in the empty plane names the file, and is seen in a window whose range is that of dim data. */
	@Test
	public void theEmptyPlaneNamesItsFile() throws Exception {
		File dir = tmp.newFolder("names");
		int w = 320, h = 40;
		for (int i = 0; i < 6; i++) TiffFixture.write(new File(dir, "f" + i + ".tif"), w, h, 1, 1, true);
		ImagePlus imp = ij.plugin.ParallelFolderOpener.open(dir.getPath(), "virtual", null);
		((ParallelVirtualStack) imp.getStack()).setReadAhead(false);
		show(imp);
		imp.setDisplayRange(900, 4000);
		assertTrue(new File(dir, "f4.tif").delete());
		drag('z', 5);
		short[] shown = pixels(imp);
		for (String name : new String[] { "f4.tif", "f5.tif" }) {
			ij.process.ShortProcessor ip = new ij.process.ShortProcessor(w, h);
			ip.setMinAndMax(0, 65535);
			ip.setFont(new java.awt.Font("Helvetica", java.awt.Font.PLAIN, 9));
			ip.setAntialiasedText(true);
			ip.setColor(java.awt.Color.white);
			ip.drawString("Cannot be read: " + name, 9, 18);
			assertEquals(name, name.equals("f4.tif"), java.util.Arrays.equals((short[]) ip.getPixels(), shown));
		}
		int brightest = 0;
		for (short p : shown) brightest = Math.max(brightest, p & 0xffff);
		assertTrue("brightest " + brightest, brightest > 4000);
		drag('z', 4);
		assertEquals("the range stays", 4000, imp.getDisplayRangeMax(), 0);

		// 32-bit
		dir = tmp.newFolder("names of floats");
		for (int i = 0; i < 6; i++) new ij.io.FileSaver(new ImagePlus("f", new ij.process.FloatProcessor(w, h))).saveAsTiff(new File(dir, "f" + i + ".tif").getPath());
		close();
		listen();
		imp = ij.plugin.ParallelFolderOpener.open(dir.getPath(), "virtual", null);
		((ParallelVirtualStack) imp.getStack()).setReadAhead(false);
		show(imp);
		imp.setDisplayRange(0, 70000);
		assertTrue(new File(dir, "f4.tif").delete());
		drag('z', 5);
		float most = 0;
		for (float p : (float[]) UnreadPlane.raw(held(imp))) {
			assertTrue("" + p, p >= 0 && p <= Float.MAX_VALUE);
			most = Math.max(most, p);
		}
		assertTrue("brightest " + most, most > 70000);
	}

	/** An image that a script has made of the opened one's processor goes with it to a lost slice. A filter locks that one, and it is free after the error too. */
	@Test
	public void anotherImageWithTheProcessorIsNotLeftLocked() throws Exception {
		ImagePlus imp = withoutTheTwentyFirst("shared");
		ImagePlus shares = new ImagePlus("shares", imp.getProcessor());
		drag('z', 21);
		assertSame(held(imp), held(shares));
		assertTrue(isEmpty(held(shares)));
		ImagePlus was = WindowManager.getTempCurrentImage();
		WindowManager.setTempCurrentImage(shares);
		try {
			IJ.runPlugIn("ij.plugin.filter.Filters", "invert");
			fail("an empty slice was inverted");
		}
		catch (IllegalStateException e) {
			assertTrue("" + e, e.getMessage().contains("f20.tif" + GONE));
		}
		finally {
			WindowManager.setTempCurrentImage(was);
		}
		assertFalse("the one that the filter had", shares.isLocked());
		assertFalse("the opened one", imp.isLocked());
	}

	/**
	 * A filter that stands at the lost slice of an image that shares the processor, while another thread has that image's lock and reads the opened
	 * one, as a listener does that is told of a drawing: neither waits for the other for ever, both get the error, and no image stays locked.
	 */
	@Test
	public void aFilterAndAListenerAtImagesThatShareTheProcessorDoNotWaitForEachOther() throws Exception {
		assertTrue("the filter did not have to wait", filterAndListener(false, false));
	}

	/** Also if the filter has the opened one's lock as it reads. */
	@Test
	public void norDoTheyIfTheFilterHasTheLockAsItReads() throws Exception {
		filterAndListener(true, false);
	}

	/** Also if it brings the opened one to the lost slice again: ImageJ's setSlice has the lock then. */
	@Test
	public void norDoTheyIfTheFilterGoesToTheLostSliceAgain() throws Exception {
		filterAndListener(false, true);
	}

	/** Whether the filter waited for the listener. */
	private boolean filterAndListener(boolean locks, boolean steps) throws Exception {
		ImagePlus imp = withoutTheTwentyFirst("each other"), shares = sharesTheLost(imp);
		CountDownLatch may = new CountDownLatch(1);
		AtomicBoolean waited = new AtomicBoolean();
		String[] got = new String[2];
		try {
			Thread filter = filter(shares, may, locks ? imp : null, steps ? imp : null, () -> { }, end -> got[0] = end);
			Thread listener = daemon("the listener", () -> {
				synchronized (shares) {
					may.countDown();
					try {
						until(() -> filter.getState() == Thread.State.BLOCKED || !filter.isAlive());
						waited.set(filter.isAlive());
						got[1] = "it read " + other.Plugin.first(imp);
					}
					catch (Throwable e) {
						got[1] = "" + e;
					}
				}
			});
			listener.join(15000);
			filter.join(5000);
			assertFalse("they wait for each other", listener.isAlive() || filter.isAlive());
		}
		finally {
			nothingLater();
		}
		for (String s : got) assertTrue(s, s.contains("f20.tif" + GONE));
		assertTrue("the one that the filter had stays locked", until(() -> !shares.isLocked()));
		assertFalse("the opened one", imp.isLocked());
		return waited.get();
	}

	/** A script that has locked such an image itself before it runs the filter there still has it after the error, and frees it as ever. */
	@Test
	public void theCallersOwnLockStays() throws Exception {
		ImagePlus imp = withoutTheTwentyFirst("twice"), shares = sharesTheLost(imp);
		CountDownLatch may = new CountDownLatch(1);
		Object[] got = new Object[3];
		try {
			Thread filter = filter(shares, may, imp, null, shares::lock, end -> {
				got[0] = end;
				until(() -> levels(shares) != 2);
				got[1] = levels(shares);
				shares.unlock();
				got[2] = shares.isLocked();
			});
			assertEquals("the script's and the filter's", 2, levels(shares));
			may.countDown();
			filter.join(15000);
			assertFalse(filter.isAlive());
		}
		finally {
			nothingLater();
		}
		assertTrue("" + got[0], ("" + got[0]).contains("f20.tif" + GONE));
		assertEquals("the script's", 1, got[1]);
		assertEquals("locked after the script's unlock()", false, got[2]);
		assertFalse("the opened one", imp.isLocked());
	}

	/** Who has locked such an image in the meantime keeps it. */
	@Test
	public void theLockOfAnotherThreadStays() throws Exception {
		ImagePlus imp = withoutTheTwentyFirst("taken over"), shares = sharesTheLost(imp);
		CountDownLatch may = new CountDownLatch(1), through = new CountDownLatch(1);
		String[] got = new String[1];
		AtomicBoolean waits = new AtomicBoolean();
		Thread listener = null;
		try {
			Thread filter = filter(shares, may, imp, null, () -> { }, end -> got[0] = end);
			listener = daemon("the listener", () -> {
				synchronized (shares) {
					may.countDown();
					filter.join(10000);
					waits.set(until(() -> unlocker() != null && unlocker().getState() == Thread.State.BLOCKED));
					shares.unlock();
					shares.lock();
				}
				through.countDown();
			});
			assertTrue("the listener does not end", through.await(20, TimeUnit.SECONDS));
			assertFalse(filter.isAlive());
		}
		finally {
			nothingLater();
		}
		assertTrue("" + got[0], got[0].contains("f20.tif" + GONE));
		assertTrue("nobody waited to unlock it", waits.get());
		assertTrue("the thread that unlocks does not end", until(() -> unlocker() == null, 10000));
		assertTrue("the listener's lock is gone", shares.isLocked());
		assertSame(listener, field(ImagePlus.class, "lockingThread").get(shares));
		assertFalse("the opened one", imp.isLocked());
	}

	/** Where one of these images cannot be unlocked, the error is still that of the slice, and the next one is freed. */
	@Test
	public void noMemoryToUnlockOneOfThem() throws Exception {
		ImagePlus imp = withoutTheTwentyFirst("no memory to unlock"), shares = sharesTheLost(imp);
		ImagePlus fails = new ImagePlus("fails", held(imp)) {
			@Override
			public boolean isLocked() {
				throw new OutOfMemoryError("Java heap space");
			}
		};
		ImagePlus next = new ImagePlus("next", held(imp));
		// (as images that the plugin has made: after that of the filter, in this order)
		for (ImagePlus i : new ImagePlus[] { fails, next }) ((ParallelVirtualStack) imp.getStack()).isShownBy(i);
		CountDownLatch may = new CountDownLatch(1);
		String[] got = new String[1];
		try {
			Thread filter = filter(shares, may, imp, null, next::lock, end -> got[0] = end);
			assertTrue(next.isLocked());
			may.countDown();
			filter.join(15000);
			assertFalse(filter.isAlive());
		}
		finally {
			nothingLater();
		}
		assertTrue(got[0], got[0].contains("f20.tif" + GONE));
		assertTrue("the filter's stays locked", until(() -> !shares.isLocked()));
		assertTrue("the next one stays locked", until(() -> !next.isLocked()));
		assertFalse("the opened one", imp.isLocked());
	}

	/** An image that a script has made of the processor, both at the lost slice. */
	private ImagePlus sharesTheLost(ImagePlus imp) throws Exception {
		ImagePlus shares = new ImagePlus("shares", imp.getProcessor());
		drag('z', 21);
		assertSame(held(imp), held(shares));
		assertTrue(isEmpty(held(shares)));
		return shares;
	}

	private interface Step {
		void run() throws Exception;
	}

	private interface End {
		void is(String end) throws Exception;
	}

	/** A thread that runs ReadsLater on the image, and is in it; before and after that it does these. */
	private static Thread filter(ImagePlus shares, CountDownLatch may, ImagePlus locks, ImagePlus steps, Step before, End after) throws Exception {
		CountDownLatch runs = new CountDownLatch(1);
		other.Plugin.ReadsLater.runs = runs;
		other.Plugin.ReadsLater.may = may;
		other.Plugin.ReadsLater.locks = locks;
		other.Plugin.ReadsLater.steps = steps;
		other.Plugin.ReadsLater.to = 21;
		String[] got = { "it is not through" };
		Thread filter = daemon("the filter", () -> {
			before.run();
			WindowManager.setTempCurrentImage(shares);
			try {
				IJ.runPlugIn(other.Plugin.ReadsLater.class.getName(), "");
				got[0] = "it went on";
			}
			catch (Throwable e) {
				got[0] = "" + e;
			}
			finally {
				WindowManager.setTempCurrentImage(null);
			}
			after.is(got[0]);
		});
		boolean is = runs.await(10, TimeUnit.SECONDS);
		assertTrue("the filter does not run: " + got[0], is);
		assertTrue("the filter has no lock", shares.isLocked());
		return filter;
	}

	/** (What ReadsLater holds would be there for ever.) */
	private static void nothingLater() {
		other.Plugin.ReadsLater.runs = other.Plugin.ReadsLater.may = null;
		other.Plugin.ReadsLater.locks = other.Plugin.ReadsLater.steps = null;
	}

	/** (Two that wait for each other would keep Java from ending.) */
	private static Thread daemon(String name, Step does) {
		Thread t = new Thread(() -> {
			try {
				does.run();
			}
			catch (Exception e) {
				throw new IllegalStateException(e);
			}
		}, name);
		t.setDaemon(true);
		t.start();
		return t;
	}

	/** How often the image is locked. */
	private static int levels(ImagePlus imp) throws Exception {
		synchronized (imp) {
			return (Integer) field(ImagePlus.class, "lockedCount").get(imp);
		}
	}

	/** The thread of FailedStep's that unlocks for others, if there is one. */
	private static Thread unlocker() {
		for (Thread t : Thread.getAllStackTraces().keySet()) if (t.getName().equals("PFV unlock")) return t;
		return null;
	}

	/** A script that waits for the image's lock at a lost slice while another thread brings the image to the next lost one gets the error of that, and not its empty plane. */
	@Test
	public void whoWaitsWhileTheImageGoesToTheNextLostSliceGetsTheError() throws Exception {
		waitsWhileTheImageGoesOn((imp, ip) -> other.Plugin.first(imp));
	}

	/** Also one that asks the processor, which it has from a good slice, for the array. */
	@Test
	public void whoWaitsForTheArrayWhileTheImageGoesToTheNextLostSliceGetsTheError() throws Exception {
		waitsWhileTheImageGoesOn((imp, ip) -> other.Plugin.firstOfArray(ip));
	}

	private void waitsWhileTheImageGoesOn(ToIntBiFunction<ImagePlus, ImageProcessor> reads) throws Exception {
		ImagePlus imp = withoutTheTwentyFirst("two lost");
		assertTrue(new File(tmp.getRoot(), "two lost/f21.tif").delete());
		ImageProcessor ip = imp.getProcessor();
		drag('z', 21);
		assertSame("the image keeps its processor", ip, held(imp));
		assertTrue(isEmpty(held(imp)));
		Object[] got = new Object[1];
		Thread asks = new Thread(() -> {
			try {
				got[0] = "it read " + reads.applyAsInt(imp, ip);
			}
			catch (Throwable e) {
				got[0] = e.getMessage();
			}
		}, "asks");
		synchronized (imp) {
			asks.start();
			assertTrue("it does not wait", until(() -> asks.getState() == Thread.State.BLOCKED));
			try {
				imp.setSlice(22);
				fail("slice 22 is lost too");
			}
			catch (IllegalStateException e) {
				assertTrue("" + e, e.getMessage().contains("f21.tif" + GONE));
			}
			assertEquals(22, imp.getCurrentSlice());
			assertTrue("the next empty plane", isEmpty(held(imp)));
		}
		asks.join(20000);
		assertTrue("" + got[0], String.valueOf(got[0]).contains("f21.tif" + GONE));
	}

	/** Without memory for a folder's plane the window gets an empty one too, and the message names that and not a damaged file. */
	@Test
	public void aFoldersPlaneWithoutMemory() throws Exception {
		ImagePlus imp = withoutTheTwentyFirst("memory");
		HeapFit.allocatedForTests = new java.util.ArrayList<java.lang.ref.WeakReference<Object>>() {
			@Override
			public boolean add(java.lang.ref.WeakReference<Object> plane) {
				throw new OutOfMemoryError("Java heap space");
			}
		};
		try {
			drag('z', 35);
		}
		finally {
			HeapFit.allocatedForTests = null;
		}
		assertTold("no memory", 1, "");
		assertTrue(said.toString(), said.toString().contains("Slice 35: f34.tif: Not enough memory to read the plane: "));
		drag('z', 34);
		drag('z', 35);
		assertFalse("read again", isEmpty(held(imp)));
	}

	/** The channel that the step does not ask for first cannot be read: CompositeImage asks for it. */
	@Test
	public void theOtherChannelOfACompositeTells() throws Exception {
		File f = zarr("composite.zarr");
		damage(new File(f, "0/1/1/0/0"));   // channel 2, z 5 to 8
		CompositeImage imp = new CompositeImage(open(f), IJ.COMPOSITE);
		((ParallelVirtualStack) imp.getStack()).setMaxBlockPlanes(4);   // a chunk
		show(imp);
		imp.updateAndDraw();
		drag('z', 4);
		assertEquals(said.toString(), 0, messages());
		drag('z', 6);
		assertEquals(said.toString(), 1, messages());
		assertTrue(said.toString(), said.toString().contains("Slice 12: " + fails(imp, 12) + TELLS));
		assertEquals(ended.toString(), 0, ended.size());
		assertArrayEquals("the channel that is there", (short[]) imp.getStack().getPixels(11), (short[]) imp.getProcessor(1).getPixels());
		assertTrue("the lost one", isEmpty(imp.getProcessor(2)));
		assertTrue(said.toString(), said.toString().contains("composite.zarr"));
	}

	@Test
	public void aStepWithoutMemoryTells() throws Exception {
		boolean[] full = { false };
		ParallelVirtualStack s = new ParallelVirtualStack(ZarrImage.open(zarr("memory.zarr")), 0, 0, 0, W, H, 12) {
			@Override protected Object[] readBox(int c0, int c1, int z0, int z1, int t0, int t1, boolean progress) {
				if (full[0]) throw new HeapFit.DoesNotFit("Java heap space");
				return super.readBox(c0, c1, z0, z1, t0, t1, progress);
			}
		};
		s.setReadAhead(false);
		s.setMaxBlockPlanes(4);
		show(new ImagePlus("full", s));
		full[0] = true;
		drag('z', 60);
		assertTold("no memory", 1, "Slice 60: memory.zarr: Not enough memory to read the plane: Java heap space");
		try {
			s.getProcessor(60);
			fail("a plugin gets the error");
		}
		catch (OutOfMemoryError e) {
			assertEquals("Java heap space", e.getMessage());
		}
	}

	// --- An image that was shown while it was read (see Opening) ---

	/** Such an image, its whole read held; that fails with fails then. */
	private HeldOpening held(File f, Throwable fails) throws Exception {
		return new HeldOpening(f.getPath(), fails, imp -> {
			try {
				show(imp);
			}
			catch (Exception e) {
				throw new RuntimeException(e);
			}
		});
	}

	/** Such an image that ran short of memory, and is virtual now. */
	private ImagePlus turnedVirtual(File f) throws Exception {
		HeldOpening o = held(f, new HeapFit.DoesNotFit("held"));
		o.go();
		HeldOpening.settle();
		assertTrue(o.imp.getClass().getName(), o.imp instanceof Opening.Shown);
		assertTrue("virtual", ((Opening.Shown) o.imp).raw() instanceof ParallelVirtualStack);
		assertEquals("its own listener", 1, window.getMouseWheelListeners().length);
		((ParallelVirtualStack) o.imp.getStack()).setReadAhead(false);
		return o.imp;
	}

	/** Closes the window and listens anew, for another. */
	private void again() throws Exception {
		close();
		listen();
		said.reset();
		ended.clear();
	}

	@Test
	public void anImageThatTurnedVirtualTellsOnceForEachCause() throws Exception {
		File f = tiff("turned.tif");
		ImagePlus imp = turnedVirtual(f);
		drag('z', 3);
		drag('z', 16);
		wheel(-1);
		assertEquals("a plane that is held: " + said, 0, messages());
		TiffFixture.write(f, H, W + 1, 40, 1, true);
		assertFails("a script's step", "turned.tif has changed", () -> {
			imp.setSlice(20);
			return null;
		});
		assertFails("a plugin's step", "turned.tif has changed", () -> {
			window.showSlice(21);
			return null;
		});
		assertEquals(21, imp.getCurrentSlice());
		assertTrue("another slice's picture", isEmpty(held(imp)));
		imp.setSlice(16);
		assertFails("Duplicate", "turned.tif has changed", () -> new Duplicator().run(imp));
		assertEquals("told as a step of the window's: " + said, 0, messages());
		key(imp, true);
		assertTold("the key", 1, "open it again");
		wheel(1);
		assertTold("the wheel", 1, "open it again");
		assertTrue(said.toString(), said.toString().contains("turned.tif has changed since it was opened"));
		drag('z', 30);
		assertTold("the slider, the same cause", 1, "open it again");
		assertTrue(f.delete());
		wheel(1);
		assertTold("another cause", 2, "or its disk cannot be reached");

		again();
		f = tiff("turned2.tif");
		turnedVirtual(f);
		drag('z', 16);
		assertTrue(f.delete());
		drag('z', 20);
		assertTold("the slider first", 1, "or its disk cannot be reached");
		wheel(1);
		assertTold("the wheel afterwards", 1, "or its disk cannot be reached");
	}

	/** The same of a composite. */
	@Test
	public void aCompositeThatTurnedVirtualTells() throws Exception {
		File f = zarr("turned.zarr");
		damage(new File(f, "1/0/0/0/0"));
		ImagePlus imp = turnedVirtual(f);
		assertTrue(imp.getClass().getName(), imp instanceof CompositeImage);
		drag('z', 3);
		assertEquals(said.toString(), 0, messages());
		assertFails("a script's step", "Reading the Zarr failed", () -> {
			imp.setPosition(1, 3, 2);
			return null;
		});
		assertEquals("told as a step of the window's: " + said, 0, messages());
		imp.setPosition(1, 3, 1);
		drag('t', 2);
		assertTold("t to 2", 1, fails(imp, imp.getCurrentSlice()));
	}

	/** Steps that wait for a plane while the image is read, and the file is gone: nothing is told until it is certain, and then once. */
	@Test
	public void aStepUnderWayAsTheImageTurnsVirtualTells() throws Exception {
		for (String by : new String[] { "slider", "wheel", "script" }) {
			File f = tiff(by + ".tif");
			HeldOpening o = held(f, new HeapFit.DoesNotFit("held"));
			assertTrue(f.delete());
			Future<?> script = null;
			if (by.equals("slider")) pull('z', 20);
			else if (by.equals("wheel")) tick(19);   // (the first planes are read together)
			else script = HeldOpening.later(() -> {
				o.imp.setSlice(20);
				return null;
			});
			assertTrue(by + ": no step waits", until(FailedStepTest::aStepWaits));
			assertEquals(by + ", while the image is read: " + said, 0, messages());
			o.go();
			if (script != null) assertTrue("the script gets the error", String.valueOf(HeldOpening.within(script, 5000)).contains("cannot be read any more"));
			else assertTrue(by + ": the step has not ended", until(() -> messages() == 1));
			HeldOpening.settle();
			assertEquals(by + ": " + said, script != null ? 0 : 1, messages());
			if (script == null) {
				wheel(9);
				assertTold(by + ", then the wheel", 1, "or its disk cannot be reached");
			}
			again();
		}
	}

	/** Until the event thread gives it the virtual stack, such an image keeps its first one, which reads from the virtual one by then; and for longer if its plane cannot be read, which is not told a second time. */
	@Test
	public void aStepBeforeTheImageHasItsVirtualStackTells() throws Exception {
		File f = tiff("between.tif");
		byte[] whole = Files.readAllBytes(f.toPath());
		HeldOpening o = held(f, new HeapFit.DoesNotFit("held"));
		CountDownLatch free = new CountDownLatch(1);
		EventQueue.invokeLater(() -> {
			try {
				free.await(20, TimeUnit.SECONDS);
			}
			catch (InterruptedException e) {
				throw new RuntimeException(e);
			}
		});
		o.go();
		assertTrue(f.delete());
		assertTrue("not yet", ((Opening.Shown) o.imp).raw() instanceof Opening.Planes);
		pull('z', 25);
		assertTrue("the step has not ended", until(() -> isEmpty(held(o.imp))));
		free.countDown();
		settle();
		assertTold("the slider", 1, "or its disk cannot be reached");
		assertEquals("told once, and a line in the Log: " + said, 2, said.toString().split("cannot be read any more", -1).length - 1);
		assertTrue("not at a plane that cannot be read", ((Opening.Shown) o.imp).raw() instanceof Opening.Planes);
		wheel(9);
		assertTold("the wheel, the same cause", 1, "or its disk cannot be reached");
		Files.write(f.toPath(), whole);
		wheel(-1);
		assertEquals("the file is back: " + said, 1, messages());
		assertFalse("not read again", isEmpty(held(o.imp)));
		HeldOpening.settle();
		assertTrue("virtual with the next plane that can be read", ((Opening.Shown) o.imp).raw() instanceof ParallelVirtualStack);
	}

	/** ImageJ puts the pixels it shows back into the slice it leaves: not into one whose plane could not be read, where they would be another plane's. */
	@Test
	public void aPlaneThatCouldNotBeReadGetsNoOthersPixels() throws Exception {
		File f = tiff("back.tif");
		byte[] whole = Files.readAllBytes(f.toPath());
		HeldOpening o = held(f, new HeapFit.DoesNotFit("held"));
		// (as long as it is locked it keeps its first stack)
		assertTrue(o.imp.lock());
		o.go();
		assertTrue(f.delete());
		assertFails("the step", "or its disk cannot be reached", () -> {
			o.imp.setSlice(20);
			return null;
		});
		assertEquals(20, o.imp.getCurrentSlice());
		assertTrue("another slice's picture", isEmpty(held(o.imp)));
		assertFails("the step again", "or its disk cannot be reached", () -> {
			o.imp.setSlice(20);
			return null;
		});
		Files.write(f.toPath(), whole);
		o.imp.setSlice(20);
		assertArrayEquals("the file is back", TiffFixture.plane(W, H, 19, 0), pixels(o.imp));
		o.imp.setSlice(21);
		o.imp.setSlice(20);
		assertTrue(((Opening.Shown) o.imp).raw() instanceof Opening.Planes);
		assertArrayEquals((short[]) open(f).getStack().getPixels(20), pixels(o.imp));
		o.imp.unlock();
	}

	/** The slider's step under way as the event thread locks the image: made once it is unlocked. */
	@Test
	public void theSliderWaitsForTheUnlock() throws Exception {
		HeldOpening o = held(tiff("slider.tif"), null);
		CountDownLatch asked = new CountDownLatch(1), free = new CountDownLatch(1);
		Opening.beforePlane = () -> {
			asked.countDown();
			OpeningWindowTest.InWindows.await(free);
		};
		pull('z', 20);
		OpeningWindowTest.InWindows.await(asked);
		EventQueue.invokeAndWait(() -> o.imp.lock());
		free.countDown();
		Thread.sleep(200);
		assertEquals("under the command", 1, o.imp.getCurrentSlice());
		EventQueue.invokeAndWait(() -> o.imp.unlock());
		assertTrue("not there: " + o.imp.getCurrentSlice(), until(() -> o.imp.getCurrentSlice() == 20));
		settle();
		assertEquals("the slider moves the image", 20, o.imp.getCurrentSlice());
		drag('z', 25);
		assertEquals("the slider moves the image", 25, o.imp.getCurrentSlice());
		o.go();
	}

	private static boolean aStepWaits() {
		for (StackTraceElement[] t : Thread.getAllStackTraces().values()) {
			boolean waits = false, steps = false;
			for (StackTraceElement e : t) {
				waits |= e.getMethodName().equals("awaitWhole");
				steps |= e.getClassName().equals(Opening.Steps.class.getName());
			}
			if (waits && steps) return true;
		}
		return false;
	}

	/** An image that cannot be read closes, and whoever opened it says why: its steps under way tell nothing. */
	@Test
	public void aStepOfAnImageThatCannotBeReadTellsNothing() throws Exception {
		File f = tiff("failed.tif");
		HeldOpening o = held(f, new IllegalStateException("the disk is gone"));
		assertTrue(f.delete());
		pull('z', 20);
		assertTrue("no step waits", until(FailedStepTest::aStepWaits));
		assertEquals("the disk is gone", ((Throwable) o.go()).getMessage());
		settle();
		assertEquals(said.toString(), 0, messages());
		assertEquals("exceptions: " + ended, 0, ended.size());
	}

	// --- Everyone else gets the error, and no message of ours ---

	private interface Work {
		Object run() throws Exception;
	}

	private static void assertFails(String what, String message, Work work) throws Exception {
		Object result;
		try {
			result = work.run();
		}
		catch (RuntimeException e) {
			assertTrue(what + ": " + e, String.valueOf(e.getMessage()).contains(message));
			return;
		}
		fail(what + " did not fail, and gave " + result);
	}

	@Test
	public void whoComputesOrSavesGetsTheError() throws Exception {
		File f = tiff("source.tif");
		ImagePlus imp = open(f);
		show(imp);
		drag('z', 3);
		TiffFixture.write(f, H, W + 1, 40, 1, true);
		String changed = "source.tif has changed since it was opened";
		assertFails("getProcessor", changed, () -> imp.getStack().getProcessor(20));
		assertFails("getPixels", changed, () -> imp.getStack().getPixels(20));
		File to = new File(tmp.getRoot(), "saved.tif"), zarr = new File(tmp.getRoot(), "saved.zarr");
		assertFails("PWT", changed, () -> {
			PWT.write(imp, to.getPath());
			return null;
		});
		assertFails("PWZ", changed, () -> {
			PWZ.write(imp, zarr);
			return null;
		});
		assertFails("a projection", changed, () -> ZProjector.run(imp, "max"));
		assertFails("Duplicate", changed, () -> new Duplicator().run(imp));
		assertFails("setSlice", changed, () -> {
			imp.setSlice(20);
			return null;
		});
		assertFails("a plugin's step", changed, () -> {
			window.showSlice(21);
			return null;
		});
		settle();
		assertEquals("told as a step of the window's: " + said, 0, messages());
		// (nor is the cause taken as told)
		drag('z', 30);
		assertEquals(said.toString(), 1, messages());
	}

	// --- No image is left with another slice's pixels ---

	/** 40 slices as a virtual stack at slice 16, of which the 21st to 24th are lost once lose was called. */
	private final class Losing {
		final ImagePlus imp;
		private final File lost;
		private final boolean chunk;
		private byte[] was;

		Losing(String kind, String name) throws Exception {
			chunk = kind.equals("a Zarr");
			if (kind.equals("a folder")) {
				File dir = tmp.newFolder(name);
				for (int i = 0; i < 40; i++) TiffFixture.write(new File(dir, String.format("f%02d.tif", i)), W, H, 1, 1, true);
				imp = ij.plugin.ParallelFolderOpener.open(dir.getPath(), "virtual", null);
				lost = new File(dir, "f20.tif");
			}
			else if (chunk) {
				File f = ZarrFixture.writeV2Zstd(new File(tmp.getRoot(), name + ".zarr"), new long[] { 40, H, W }, new long[] { 4, H, W }, "{\"_ARRAY_DIMENSIONS\": [\"z\", \"y\", \"x\"]}");
				imp = open(f);
				lost = new File(f, "5/0/0");
			}
			else imp = open(lost = tiff(name + ".tif"));
			((ParallelVirtualStack) imp.getStack()).setReadAhead(false);
			((ParallelVirtualStack) imp.getStack()).setMaxBlockPlanes(4);
			imp.setSlice(16);
		}

		void lose() throws Exception {
			was = Files.readAllBytes(lost.toPath());
			if (chunk) damage(lost);
			else assertTrue(lost.delete());
		}

		void back() throws Exception {
			Files.write(lost.toPath(), was);
		}
	}

	private static final String[] KINDS = { "a TIFF", "a Zarr", "a folder" };

	/** ImageJ's setSlice reads nothing at the slice where the image is: who tries again after the error must not get the slice before in silence. */
	@Test
	public void aScriptThatTriesAgainGetsTheErrorAgain() throws Exception {
		for (String kind : KINDS) for (boolean shown : new boolean[] { true, false }) {
			String what = kind + (shown ? "" : ", without a window");
			Losing l = new Losing(kind, what.replaceAll("[^a-zA-Z]", ""));
			ImagePlus imp = l.imp;
			if (shown) show(imp);
			imp.setSlice(16);
			short[] held = pixels(imp), copy = held.clone();
			l.lose();
			for (int k = 0; k < 3; k++) {
				try {
					imp.setSlice(21);
					fail(what + ", time " + k + ": no error, and " + (isEmpty(held(imp)) ? "an empty slice" : "the pixels of another slice"));
				}
				catch (IllegalStateException e) {
					// (a file that is gone)
				}
				catch (RuntimeException e) {
					assertTrue(e.toString(), e.getMessage().contains("Reading the Zarr failed"));
				}
				// (nobody sees an image without a window: it stays where it was)
				assertEquals(what, shown ? 21 : 16, imp.getCurrentSlice());
				if (!shown) assertEquals(what + ", as noted", 16, imp.getSlice());
				if (shown) assertTrue(what, isEmpty(held(imp)));
				else assertArrayEquals(what, copy, pixels(imp));
				assertArrayEquals(what + ", the array that a plugin may still have", copy, held);
			}
			l.back();
			imp.setSlice(21);
			assertEquals(what, 21, imp.getCurrentSlice());
			assertArrayEquals(what + ", the file is back", (short[]) imp.getStack().getPixels(21), pixels(imp));
			assertFalse(what, isEmpty(held(imp)));
			if (shown) again();
		}
	}

	/** What a script takes from the image: the right slice, or nothing of it at all. */
	private static void assertTakes(String what, ImagePlus imp, short[] right) throws Exception {
		int at = imp.getWidth() * (imp.getHeight() - 1);
		Map<String, Work> ways = new java.util.LinkedHashMap<String, Work>();
		ways.put("getProcessor", () -> imp.getProcessor().getf(at));
		ways.put("getPixels", () -> ((short[]) imp.getProcessor().getPixels())[at] & 0xffff);
		ways.put("getStatistics", () -> imp.getStatistics().mean);
		ways.put("getPixel", () -> imp.getPixel(0, imp.getHeight() - 1)[0]);
		ways.put("crop", () -> imp.crop().getProcessor().getf(at));
		ways.put("a filter of a plugin's", () -> {
			ImagePlus was = WindowManager.getTempCurrentImage();
			WindowManager.setTempCurrentImage(imp);
			try {
				IJ.runPlugIn(imp, other.Plugin.Reads.class.getName(), "");
			}
			finally {
				WindowManager.setTempCurrentImage(was); // (or the image could be found by it)
			}
			return other.Plugin.Reads.read;
		});
		double mean = 0;
		if (right != null) for (short v : right) mean += (v & 0xffff) / (double) right.length;
		for (Map.Entry<String, Work> way : ways.entrySet()) {
			if (right == null) assertFails(what + ", " + way.getKey(), "ead", way.getValue()); // ("cannot be read", "Reading the Zarr failed")
			else assertEquals(what + ", " + way.getKey(), way.getKey().equals("getStatistics") ? mean : right[at] & 0xffff, ((Number) way.getValue().run()).doubleValue(), 1e-6);
		}
	}

	/** An image that a script makes of the opened one and never shows: nobody can find it, but its processor tells. */
	@Test
	public void anImageThatNobodyShowsNeverKeepsTheSliceBefore() throws Exception {
		for (String kind : KINDS) for (boolean composite : new boolean[] { false, true }) {
			String what = kind + (composite ? ", a composite of a script's" : ", an image of a script's");
			Losing l = new Losing(kind, what.replaceAll("[^a-zA-Z]", ""));
			if (composite) l.imp.setDimensions(2, 20, 1);
			ImagePlus its = composite ? new CompositeImage(l.imp, IJ.COLOR) : new ImagePlus("its", l.imp.getStack());
			its.setSlice(16);
			ImageProcessor other = l.imp.getStack().getProcessor(16);
			short[] held = pixels(its), copy = held.clone();
			l.lose();
			for (int k = 0; k < 2; k++) {
				assertFails(what, "", () -> {
					its.setSlice(21);
					return null;
				});
				its.setSlice(21); // (ImageJ reads nothing where it is)
				assertTakes(what, its, null);
				if (kind.equals("a TIFF")) break; // (all its slices are gone)
				its.setSlice(30);
				assertTakes(what + ", the next slice", its, (short[]) l.imp.getStack().getPixels(30));
			}
			assertArrayEquals(what + ", the array that the script may still have", copy, held);
			assertArrayEquals(what + ", another processor", copy, (short[]) other.getPixels());
			if (its.getCurrentSlice() != 21) assertFails(what, "", () -> {
				its.setSlice(21);
				return null;
			});
			l.back();
			assertTakes(what + ", the file is back", its, (short[]) l.imp.getStack().getPixels(21));
		}
	}

	/** The window rests at an empty slice: who works on the slice shown gets the error, or the slice once it can be read, and the window has it then too. */
	@Test
	public void whoStartsAtAnEmptySliceGetsTheErrorOrTheSlice() throws Exception {
		File measured = new File(tmp.getRoot(), "measured.txt");
		for (String kind : KINDS) for (String way : new String[] { "a script", "getPixel(0, " + (H - 1) + ")", "getValue(\"Mean\")", "getValue(0, " + (H - 1) + ")" }) {
			String what = kind + ", " + way;
			Losing l = new Losing(kind, what.replaceAll("[^a-zA-Z]", ""));
			show(l.imp);
			l.lose();
			drag('z', 21);
			assertTrue(what, isEmpty(held(l.imp)));
			for (boolean back : new boolean[] { false, true }) {
				if (back) l.back();
				if (way.equals("a script")) assertTakes(what, l.imp, back ? (short[]) l.imp.getStack().getPixels(21) : null);
				else {
					Thread macro = macro(l.imp, "File.saveString(" + way + ", \"" + measured.getPath().replace('\\', '/') + "\");");
					macro.join(20000);
					assertFalse(what, macro.isAlive());
					assertEquals(what + ", measured", back, measured.exists());
				}
				assertEquals(what, 21, l.imp.getCurrentSlice());
				if (back) assertArrayEquals(what + ", the window", (short[]) l.imp.getStack().getPixels(21), pixels(l.imp));
				else assertTrue(what + ", the window", isEmpty(held(l.imp)));
				assertFalse(what, l.imp.isLocked());
			}
			measured.delete();
			again();
		}
	}

	/** ImageJ's commands that read the pixels in ways that no processor can see, or change them. */
	@Test
	public void imageJsCommandsThatReadOnTheirOwnGetTheErrorOrTheSlice() throws Exception {
		Map<String, Work> ways = new java.util.LinkedHashMap<String, Work>();
		ImagePlus[] on = new ImagePlus[1];
		File pgm = new File(tmp.getRoot(), "saved.pgm");
		ways.put("Create Mask", () -> ((byte[]) on[0].createThresholdMask().getPixels()).clone());
		ways.put("Create Selection", () -> {
			IJ.runPlugIn(on[0], "ij.plugin.filter.ThresholdToSelection", "");
			return on[0].getRoi().getBounds() + " " + on[0].getRoi().size();
		});
		ways.put("Straighten", () -> {
			on[0].setRoi(new ij.gui.PolygonRoi(new int[] { 1, 6, 12 }, new int[] { 1, 5, 8 }, 3, ij.gui.Roi.POLYLINE));
			return new ij.plugin.Straightener().straighten(on[0], on[0].getRoi(), 3).getPixelsCopy();
		});
		ways.put("the profile of a bent line", () -> {
			on[0].setRoi(new ij.gui.PolygonRoi(new int[] { 1, 6, 12 }, new int[] { 1, 5, 8 }, 3, ij.gui.Roi.POLYLINE));
			return new ij.gui.ProfilePlot(on[0]).getProfile();
		});
		ways.put("the profile of a line", () -> {
			on[0].setRoi(new ij.gui.Line(1, 1, 12, 8));
			return new ij.gui.ProfilePlot(on[0]).getProfile();
		});
		ways.put("PGM", () -> {
			on[0].deleteRoi();
			IJ.runPlugIn(on[0], "ij.plugin.PNM_Writer", pgm.getPath());
			return Files.readAllBytes(pgm.toPath());
		});
		ways.put("a filter that changes the pixels", () -> {
			on[0].deleteRoi();
			new ij.plugin.filter.PlugInFilterRunner(new ij.plugin.filter.PlugInFilter() {
				@Override
				public int setup(String arg, ImagePlus imp) {
					return DOES_ALL;
				}

				@Override
				public void run(ImageProcessor ip) {
					ip.invert();
				}
			}, "", "");
			return held(on[0]).getPixelsCopy();
		});
		for (Map.Entry<String, Work> way : ways.entrySet()) {
			String what = way.getKey();
			Losing l = new Losing("a folder", what.replaceAll("[^a-zA-Z]", ""));
			show(l.imp);
			l.lose();
			drag('z', 21);
			assertTrue(what, isEmpty(held(l.imp)));
			ImagePlus right = null;
			for (boolean back : new boolean[] { false, true }) {
				if (back) {
					l.back();
					right = new ImagePlus("right", l.imp.getStack().getProcessor(21).duplicate());
				}
				ImageProcessor of = back ? right.getProcessor() : null;
				double at = back ? (of.getMin() + of.getMax()) / 2 : 5;
				Object[] got = new Object[2];
				for (int i = back ? 0 : 1; i < 2; i++) {
					on[0] = i == 0 ? right : l.imp;
					held(on[0]).setThreshold(at, 65535, ImageProcessor.NO_LUT_UPDATE);
					ImagePlus was = WindowManager.getTempCurrentImage();
					WindowManager.setTempCurrentImage(on[0]);
					try {
						if (back) got[i] = way.getValue().run();
						else assertFails(what, "cannot be read any more", way.getValue());
					}
					finally {
						WindowManager.setTempCurrentImage(was);
					}
				}
				if (back) assertArrayEquals(what, new Object[] { got[0] }, new Object[] { got[1] });
				else assertTrue(what + ", the window", isEmpty(held(l.imp)));
				assertFalse(what, l.imp.isLocked());
			}
			again();
		}
	}

	/** Who only shows an empty slice, or changes how it is shown, is not refused. */
	@Test
	public void whatOnlyShowsAnEmptySliceIsNotRefused() throws Exception {
		Losing l = new Losing("a folder", "shows");
		ImagePlus imp = l.imp;
		show(imp);
		l.lose();
		drag('z', 21);
		WindowManager.setTempCurrentImage(imp);
		new ij.plugin.LutLoader().run("fire");
		imp.setDisplayRange(3, 300);
		imp.updateAndDraw();
		imp.getImage();
		assertEquals(40, imp.getStack().getSize());
		imp.getFileInfo();
		imp.setRoi(1, 1, 3, 3);
		settle();
		assertTrue(isEmpty(held(imp)));
		assertEquals("300.0", "" + held(imp).getMax());
		wheel(1);
		assertArrayEquals((short[]) imp.getStack().getPixels(22), pixels(imp));
		assertEquals(ended.toString(), 0, ended.size());
	}

	/** A plugin that ImageJ tells of each change of the image, and that measures it then: a plot of it that follows the slices, say. ImageJ calls it on the event thread, with nothing but Java before it. */
	@Test
	public void aPluginThatMeasuresAtEachChangeGetsTheErrorOrTheSlice() throws Exception {
		Losing l = new Losing("a folder", "listens");
		show(l.imp);
		l.lose();
		drag('z', 21);
		String[] got = other.Plugin.listens(l.imp);
		l.imp.updateAndDraw();
		settle();
		assertEquals("IllegalStateException", got[0]);
		l.back();
		got = other.Plugin.listens(l.imp);
		l.imp.updateAndDraw();
		settle();
		assertEquals("" + (float) (((short[]) l.imp.getStack().getPixels(21))[0] & 0xffff), got[0]);
		assertEquals(ended.toString(), 0, ended.size());
	}

	/** Where ImageJ's second step to the lost slice brings no error, the slice is no data all the same. */
	@Test
	public void theSecondStepLeavesNothingToMeasure() throws Exception {
		for (String kind : KINDS) for (boolean two : new boolean[] { false, true }) {
			String what = kind + (two ? ", two images on one stack" : ", setSliceWithoutUpdate");
			Losing l = new Losing(kind, what.replaceAll("[^a-zA-Z]", ""));
			l.imp.setDimensions(1, 40, 1);
			l.imp.setOpenAsHyperStack(true);
			show(l.imp);
			StackWindow first = window, second = two ? windowOf(new ImagePlus("two", l.imp.getStack())) : null;
			l.lose();
			assertFails(what, "", () -> {
				if (two) l.imp.setPosition(1, 21, 1);
				else l.imp.setSliceWithoutUpdate(21);
				return null;
			});
			try {
				if (two) l.imp.setPosition(1, 21, 1);
				else l.imp.setSliceWithoutUpdate(21);
			}
			catch (RuntimeException e) {
				// (as well)
			}
			assertTakes(what, l.imp, null);
			l.back();
			assertTakes(what + ", the file is back", l.imp, (short[]) l.imp.getStack().getPixels(21));
			if (two) end(second);
			window = first;
			again();
		}
	}

	/** Slice 20 of a block of slices is damaged. Read alone its neighbours come without an error, and so might one that is damaged as well: they are shown under a line that says so, but nobody gets them as data. */
	@Test
	public void aSliceBesideDamageIsNoData() throws Exception {
		int w = 300, h = 60;
		File f = TiffFixture.writeZstd(new File(tmp.getRoot(), "beside.tif"), w, h, 40, 20);
		byte[] b = Files.readAllBytes(f.toPath());
		b[strip(b, 3 * 19) + 4] = 7;
		b[strip(b, 3 * 19) + 5] = 7;
		Files.write(f.toPath(), b);
		ImagePlus imp = open(f);
		ParallelVirtualStack its = (ParallelVirtualStack) imp.getStack();
		its.setReadAhead(true); // (or no plane is read alone)
		show(imp);
		assertFails("the damaged one", "", () -> its.getProcessor(20));
		for (int n : new int[] { 1, 38, 5, 23, 3, 36, 24 }) {
			if (n < 17 || n > 32) assertArrayEquals("slice " + n, TiffFixture.plane(w, h, n - 1, 0), (short[]) its.getPixels(n));
			else assertFails("slice " + n + " after a jump", "", () -> its.getPixels(n));
		}
		drag('z', 23);
		short[] shown = pixels(imp), right = TiffFixture.plane(w, h, 22, 0);
		assertEquals("its foot, below the line", right[w * h - 1], shown[w * h - 1]);
		assertFalse("the line over it", java.util.Arrays.equals(right, shown));
		assertTakes("beside damage", imp, null);
		assertEquals(said.toString(), 1, messages());
	}

	/** A plugin that puts a processor of its own into the image takes out the one that knows of an empty slice: the slice's array tells. */
	@Test
	public void anImageWithAPluginsProcessorGetsTheErrorAgain() throws Exception {
		for (String kind : KINDS) {
			Losing l = new Losing(kind, "replaced" + kind.replaceAll("[^a-zA-Z]", ""));
			show(l.imp);
			l.imp.setProcessor(null, l.imp.getProcessor().duplicate());
			assertFalse(kind, held(l.imp) instanceof UnreadPlane.Plane);
			l.lose();
			drag('z', 21);
			assertTrue(kind, isEmpty(held(l.imp)));
			for (int k = 0; k < 2; k++) assertFails(kind + ", time " + k, "ead", () -> {
				l.imp.setSlice(21);
				return null;
			});
			l.back();
			l.imp.setSlice(21);
			assertArrayEquals(kind + ", the file is back", (short[]) l.imp.getStack().getPixels(21), pixels(l.imp));
			again();
		}
	}

	/** A clone shares the array, and is given other pixels by itself. */
	@Test
	public void aCloneOfTheProcessorIsAnotherOne() throws Exception {
		Losing l = new Losing("a folder", "cloned");
		show(l.imp);
		l.lose();
		drag('z', 21);
		ImageProcessor clone = (ImageProcessor) held(l.imp).clone(), other = (ImageProcessor) held(l.imp).clone();
		assertFails("the clone", "cannot be read any more", () -> clone.getPixel(0, H - 1));
		other.setPixels(new short[W * H]);
		assertEquals(0, other.getPixel(0, H - 1));
		assertTakes("a clone was given other pixels", l.imp, null);
		l.back();
		short[] right = (short[]) l.imp.getStack().getPixels(21);
		assertTakes("the file is back", l.imp, right);
		assertEquals("the clone", right[W * (H - 1)] & 0xffff, clone.getPixel(0, H - 1));
	}

	/** A macro finds the least and the greatest value of a slice by resetMinAndMax and getMinAndMax. */
	@Test
	public void theRangeOfAnEmptySliceIsNoData() throws Exception {
		File measured = new File(tmp.getRoot(), "range.txt");
		Losing l = new Losing("a folder", "range");
		show(l.imp);
		l.lose();
		drag('z', 21);
		for (boolean back : new boolean[] { false, true }) {
			if (back) l.back();
			Thread macro = macro(l.imp, "resetMinAndMax(); getMinAndMax(a, b); File.saveString(\"\" + a + \" \" + b, \"" + measured.getPath().replace('\\', '/') + "\");");
			macro.join(20000);
			assertFalse(macro.isAlive());
			assertEquals("measured", back, measured.exists());
		}
		ImageProcessor right = l.imp.getStack().getProcessor(21).duplicate();
		right.resetMinAndMax();
		assertEquals((int) right.getMin() + " " + (int) right.getMax(), new String(Files.readAllBytes(measured.toPath())).trim());
	}

	/** A disk that cannot be reached can take long to say so: each who asks would wait for it, with the image's lock and on the event thread. */
	@Test
	public void aDiskThatIsSlowToFailIsWaitedForOnce() throws Exception {
		File dir = tmp.newFolder("slow");
		for (int i = 0; i < 40; i++) TiffFixture.write(new File(dir, String.format("f%02d.tif", i)), W, H, 1, 1, true);
		String[] names = dir.list();
		Arrays.sort(names);
		AtomicInteger reads = new AtomicInteger();
		ParallelVirtualStack stack = new ParallelVirtualStack(FolderPlanes.of(dir.getPath(), names, names, null, null, 16, false)) {
			@Override
			public Object again(int plane, RuntimeException e) {
				reads.incrementAndGet();
				try {
					return super.again(plane, e);
				}
				catch (RuntimeException gone) {
					try {
						Thread.sleep(2000);
					}
					catch (InterruptedException i) {
						Thread.currentThread().interrupt();
					}
					throw gone;
				}
			}
		};
		stack.setReadAhead(false);
		stack.setMaxBlockPlanes(1);
		ImagePlus imp = new ImagePlus("slow", stack);
		show(imp);
		for (boolean waits : new boolean[] { false, true }) {
			File lost = new File(dir, waits ? "f30.tif" : "f20.tif");
			int n = waits ? 31 : 21;
			byte[] was = Files.readAllBytes(lost.toPath());
			assertTrue(lost.delete());
			drag('z', n);
			reads.set(0);
			List<String> got = new CopyOnWriteArrayList<String>();
			Thread[] ask = new Thread[4];
			for (int k = 0; k < ask.length; k++) (ask[k] = new Thread(() -> {
				for (int i = 0; i < 3; i++) try {
					got.add("mean " + other.Plugin.mean(imp));
				}
				catch (RuntimeException e) {
					got.add(String.valueOf(e.getMessage()));
				}
			})).start();
			for (Thread t : ask) t.join(60000);
			Files.write(lost.toPath(), was);
			assertEquals(got.toString(), 12, got.size());
			for (String s : got) assertTrue(s, s.contains("cannot be read any more"));
			assertEquals("one wait for all", 1, reads.get());
			if (waits) {
				// (it is not read while the time runs, though the file is back; then it is)
				assertFails("too soon", "Go to another slice and back", () -> other.Plugin.mean(imp));
				assertEquals(1, reads.get());
				double mean = 0;
				for (long end = System.nanoTime() + 60_000_000_000L; mean == 0 && System.nanoTime() < end; Thread.sleep(50)) try {
					mean = other.Plugin.mean(imp);
				}
				catch (IllegalStateException e) {
					// (not yet)
				}
				assertTrue("read again once the time is over", mean > 0);
				assertEquals(2, reads.get());
			}
			else {
				imp.setSlice(16);
				imp.setSlice(n);
			}
			assertTakes("the file is back", imp, (short[]) stack.getPixels(n));
		}
	}

	private static List<?> noted(ImagePlus imp) throws Exception {
		return (List<?>) field(FailedStep.class, "empties").get(field(ParallelVirtualStack.class, "failedStep").get(Opening.source(imp.getStack())));
	}

	/** A plugin's thread that asks for the size on and on, also between the look for the plane and the moment the image has it: the script at that slice gets the error all the same. */
	@Test
	public void whoAsksForTheSizeLeavesTheScriptItsError() throws Exception {
		Losing l = new Losing("a Zarr", "size");
		ImagePlus imp = l.imp;
		show(imp);
		l.lose();
		AtomicBoolean ends = new AtomicBoolean();
		Thread asks = new Thread(() -> {
			while (!ends.get()) imp.getStackSize();
		}, "a plugin's");
		asks.setDaemon(true);
		asks.start();
		try {
			for (int k = 0; k < 20; k++) {
				drag('z', 16);
				drag('z', 21);
				assertFails("time " + k, "Reading the Zarr failed", () -> {
					imp.setSlice(21);
					return null;
				});
				assertTrue(isEmpty(held(imp)));
			}
		}
		finally {
			ends.set(true);
			asks.join(5000);
		}
	}

	/** What is noted of an image that shows an empty plane is forgotten once it goes on, so that a step costs what it did; and there is one an image at most. */
	@Test
	public void theEmptyPlanesAreForgotten() throws Exception {
		Losing l = new Losing("a Zarr", "forgotten");
		ImagePlus imp = l.imp;
		show(imp);
		assertEquals(0, noted(imp).size());
		l.lose();
		for (int k = 0; k < 3; k++) {
			drag('z', 20);
			for (int n = 21; n <= 24; n++) {
				wheel(1);
				assertEquals("at slice " + n, 1, noted(imp).size());
			}
			wheel(1);
			imp.getStackSize();
			assertEquals("from slice 25", 0, noted(imp).size());
		}
		// (a composite's other channel, noted as it is drawn)
		File f = zarr("forgotten2.zarr");
		damage(new File(f, "0/1/1/0/0"));   // channel 2, z 5 to 8
		CompositeImage two = new CompositeImage(open(f), IJ.COMPOSITE);
		((ParallelVirtualStack) two.getStack()).setMaxBlockPlanes(4);
		((ParallelVirtualStack) two.getStack()).isShownBy(two); // (this window is none that Java knows)
		end(window);
		show(two);
		for (int k = 0; k < 3; k++) {
			drag('z', 6);
			two.updateAndDraw();
			assertTrue(isEmpty(two.getProcessor(2)));
			assertEquals(1, noted(two).size());
			drag('z', 2);
			two.getStackSize();
			assertEquals(0, noted(two).size());
		}
	}

	/** So also if a plugin gives the image other pixels before anybody has asked for the size: nobody waits for the empty plane then. */
	@Test
	public void anEmptyPlaneThatAPluginReplacesIsForgotten() throws Exception {
		Losing l = new Losing("a Zarr", "replaced");
		ImagePlus imp = l.imp;
		show(imp);
		l.lose();
		String[] error = { null };
		int[] noted = { -1 };
		EventQueue.invokeAndWait(() -> {
			try {
				imp.setSlice(21);
			}
			catch (RuntimeException e) {
				error[0] = e.getMessage();
			}
			try {
				((ImageProcessor) field(ImagePlus.class, "ip").get(imp)).setPixels(new short[W * H]);
				imp.getStackSize();
				noted[0] = noted(imp).size();
			}
			catch (Exception e) {
				error[0] = e.toString();
			}
		});
		assertTrue(error[0], error[0] != null && error[0].contains("Reading the Zarr failed"));
		assertEquals(0, noted[0]);
	}

	/** A command that nobody in Java has called, as MATLAB's can be: its caller gets the error as any other. */
	@Test
	public void aCallerWithoutAClassGetsTheError() throws Exception {
		for (String kind : KINDS) {
			Losing l = new Losing(kind, "outside" + kind.substring(2));
			show(l.imp);
			l.imp.setSlice(20);
			l.lose();
			Field current = field(WindowManager.class, "currentWindow");
			Object before = current.get(null);
			current.set(null, window);
			try {
				java.util.concurrent.CompletableFuture.completedFuture("Next Slice [>]").thenAcceptAsync(IJ::run).get(20, TimeUnit.SECONDS);
				fail(kind + ": no error at slice " + l.imp.getCurrentSlice() + ": " + said);
			}
			catch (java.util.concurrent.ExecutionException e) {
				assertTrue(kind + ": " + e, e.getCause() instanceof RuntimeException);
			}
			finally {
				current.set(null, before);
			}
			assertEquals(kind, 21, l.imp.getCurrentSlice());
			assertTrue(kind, isEmpty(held(l.imp)));
			assertEquals(kind + ": " + said, 0, messages());
			again();
		}
		// (without any line before ImageJ's own)
		java.lang.reflect.Method run = FailedStep.class.getDeclaredMethod("commandsRun", StackTraceElement[].class);
		run.setAccessible(true);
		StackTraceElement executer = new StackTraceElement("ij.Executer", "run", null, 1), ij = new StackTraceElement("ij.IJ", "run", null, 1);
		assertEquals(2, run.invoke(null, (Object) new StackTraceElement[] { executer, ij, ij }));
		assertEquals("a key", -1, run.invoke(null, (Object) new StackTraceElement[] { executer, new StackTraceElement("java.lang.Thread", "run", null, 1) }));
	}

	/** While the image is given its empty plane, whoever else reads the stack on that thread gets no plane for data. */
	@Test
	public void nobodyElseGetsAnEmptyPlane() throws Exception {
		Losing l = new Losing("a Zarr", "nobody");
		l.lose();
		@SuppressWarnings("unchecked")
		ThreadLocal<Boolean> finishes = (ThreadLocal<Boolean>) field(FailedStep.class, "FINISHES").get(null);
		finishes.set(Boolean.TRUE);
		try {
			assertFails("a listener", "Reading the Zarr failed", () -> l.imp.getStack().getProcessor(21));
		}
		finally {
			finishes.remove();
		}
	}

	/** An image that turned virtual, before and after it has the virtual stack for its own: its hyperstack's place asked for again fails again. */
	@Test
	public void aHyperstackThatTurnedVirtualIsAskedAgain() throws Exception {
		for (boolean own : new boolean[] { true, false }) {
			File f = zarr(own ? "again1.zarr" : "again2.zarr"), chunk = new File(f, "0/1/1/0/0");   // channel 2, z 5 to 8
			byte[] was = Files.readAllBytes(chunk.toPath());
			damage(chunk); // (before the first plane is read, and others with it)
			ImagePlus imp;
			if (own) imp = turnedVirtual(f);
			else {
				HeldOpening o = held(f, new HeapFit.DoesNotFit("held"));
				assertTrue(o.imp.lock());
				o.go();
				imp = o.imp;
			}
			String what = own ? "with the virtual stack" : "with its first stack";
			assertEquals(what, own, ((Opening.Shown) imp).raw() instanceof ParallelVirtualStack);
			for (int k = 0; k < 3; k++) {
				assertFails(what + ", time " + k, "Reading the Zarr failed", () -> {
					imp.setPosition(2, 6, 1);
					return null;
				});
				assertEquals(what, 12, ((Opening.Shown) imp).shown());
				assertTrue(what, isEmpty(held(imp)));
			}
			// (from there to a place that is there: no error for the one it leaves)
			imp.setPosition(2, 6, 3);
			assertEquals(what, 60, ((Opening.Shown) imp).shown());
			assertFalse(what, isEmpty(held(imp)));
			assertFails(what + ", back", "Reading the Zarr failed", () -> {
				imp.setPosition(2, 6, 1);
				return null;
			});
			Files.write(chunk.toPath(), was);
			imp.setPosition(2, 6, 1);
			assertFalse(what + ", the file is back", isEmpty(held(imp)));
			if (!own) imp.unlock();
			again();
		}
	}

	/** The same where only a composite's other channel is lost. */
	@Test
	public void aCompositeThatIsAskedAgainFailsAgain() throws Exception {
		File f = zarr("asked.zarr"), chunk = new File(f, "0/1/1/0/0");   // channel 2, z 5 to 8
		byte[] was = Files.readAllBytes(chunk.toPath());
		CompositeImage imp = new CompositeImage(open(f), IJ.COMPOSITE);
		ParallelVirtualStack s = (ParallelVirtualStack) imp.getStack();
		s.setMaxBlockPlanes(4);
		show(imp);
		imp.updateAndDraw();
		damage(chunk);
		for (int k = 0; k < 3; k++) {
			assertFails("time " + k, "Reading the Zarr failed", () -> {
				imp.setPosition(1, 6, 1);
				return null;
			});
			assertEquals(11, imp.getCurrentSlice());
			assertArrayEquals("the channel that is there", (short[]) s.getPixels(11), (short[]) imp.getProcessor(1).getPixels());
			assertTrue("the lost one", isEmpty(imp.getProcessor(2)));
		}
		Files.write(chunk.toPath(), was);
		imp.setPosition(1, 6, 1);
		assertArrayEquals("the file is back", (short[]) s.getPixels(12), (short[]) imp.getProcessor(2).getPixels());
	}

	/** ImageJ takes back that it does not draw only after a step that succeeds. */
	@Test
	public void theWindowIsDrawnAfterAStepWithoutUpdate() throws Exception {
		for (String kind : KINDS) {
			Losing l = new Losing(kind, "noupdate" + kind.substring(2));
			show(l.imp);
			l.lose();
			assertFails(kind, "", () -> {
				l.imp.setSliceWithoutUpdate(21);
				return null;
			});
			assertEquals(kind, false, field(ImagePlus.class, "noUpdateMode").get(l.imp));
			assertTrue(kind, isEmpty(held(l.imp)));
			l.back();
			QuietCanvas canvas = (QuietCanvas) window.getCanvas();
			int before = canvas.drawn;
			wheel(5);
			assertEquals(26, l.imp.getCurrentSlice());
			assertTrue(kind + " is not drawn", canvas.drawn > before);
			again();
		}
	}

	/** What a step to another slice leaves as it is, one that fails does too; and Undo does not bring the slice before back. */
	@Test
	public void whatAFailedStepLeaves() throws Exception {
		for (String kind : KINDS) {
			Losing l = new Losing(kind, "leaves" + kind.substring(2));
			ImagePlus imp = l.imp;
			show(imp);
			imp.setDisplayRange(100, 2345);
			ij.gui.Roi roi = new ij.gui.Roi(1, 2, 3, 4);
			ij.gui.Overlay overlay = new ij.gui.Overlay(roi);
			set(ij.gui.ImageCanvas.class, window.getCanvas(), "imp", imp);
			imp.setRoi(roi);
			imp.setOverlay(overlay);
			ImageProcessor ip = held(imp);
			ip.snapshot();
			imp.changes = false;
			l.lose();
			assertFails(kind, "", () -> {
				imp.setSlice(21);
				return null;
			});
			assertNull(kind + ", Undo", ip.getSnapshotPixels());
			assertTrue(kind, isEmpty(ip));
			assertSame(kind, ip, held(imp));
			assertSame(kind, roi, imp.getRoi());
			assertSame(kind, overlay, imp.getOverlay());
			assertFalse(kind, imp.changes);
			assertEquals(kind, "100.0 2345.0", imp.getDisplayRangeMin() + " " + imp.getDisplayRangeMax());
			again();
		}
	}

	/** ImageJ shows the error of a command that a macro runs and goes on: the macro must not measure. */
	@Test
	public void aMacrosCommandEndsItAtASingleFilesLostSlice() throws Exception {
		File measured = new File(tmp.getRoot(), "measured.txt");
		String then = " File.saveString(getPixel(0, " + (H - 1) + "), \"" + measured.getPath().replace('\\', '/') + "\");";
		for (String kind : KINDS) {
			Losing l = new Losing(kind, "commands" + kind.substring(2));
			show(l.imp);
			for (String step : new String[] { "run(\"Next Slice [>]\");", "setSlice(21);", "run(\"Set Slice...\", \"slice=21\");", "run(\"Z Project...\");" }) {
				l.imp.setSlice(20);
				l.lose();
				for (int k = 0; k < 2; k++) { // (the second time, but for the first command, at the slice where the image is by then)
					if (step.contains("Next")) l.imp.setSlice(20);
					Thread macro = macro(l.imp, step + then);
					macro.join(20000);
					assertFalse(step, macro.isAlive());
					assertFalse(kind + ", " + step + " went on, time " + k + ": " + said, measured.exists());
				}
				assertEquals(kind + ", " + step + ": " + said, 0, messages());
				l.back();
			}
			Thread macro = macro(l.imp, "setSlice(21);" + then);
			macro.join(20000);
			assertEquals(kind + ", the file is back", "" + (((short[]) l.imp.getStack().getPixels(21))[W * (H - 1)] & 0xffff), new String(Files.readAllBytes(measured.toPath())).trim());
			assertTrue(measured.delete());
			again();
		}
	}

	/** The keys go on as the slider does, and so does the wheel over a hyperstack, which runs their commands. */
	@Test
	public void theKeysTell() throws Exception {
		File f = tiff("keys.tif");
		ImagePlus imp = open(f);
		show(imp);
		drag('z', 16);
		assertTrue(f.delete());
		key(imp, true);
		assertTold("the key >", 1, "or its disk cannot be reached");
		key(imp, true);
		key(imp, false);
		assertTold("on and back", 1, "or its disk cannot be reached");
		assertEquals(17, imp.getCurrentSlice());
		assertFalse(said.toString(), said.toString().contains("Exception"));

		File z = zarr("keys.zarr");
		damage(new File(z, "0/1/0/0/0"));
		again();
		show(open(z));
		wheel(1);
		assertTold("the wheel", 1, fails(window.getImagePlus(), 2));
		assertFalse(said.toString(), said.toString().contains("Exception"));
	}

	/** A macro that steps to the plane and measures it stops there. */
	@Test
	public void aMacroGetsTheError() throws Exception {
		File f = tiff("macro.tif");
		byte[] whole = Files.readAllBytes(f.toPath());
		for (String step : new String[] { "setSlice(20);", "Stack.setPosition(1, 20, 1);", "run(\"Next Slice [>]\");" }) {
			Files.write(f.toPath(), whole);
			ImagePlus imp = open(f);
			show(imp);
			drag('z', 16);
			assertTrue(f.delete());
			said.reset();
			ended.clear();
			Thread macro = new Thread(() -> {
				WindowManager.setTempCurrentImage(imp);
				new ij.macro.Interpreter().run(step);
			}, "macro");
			macro.start();
			macro.join(20000);
			assertFalse(step, macro.isAlive());
			settle();
			assertTrue(step + " told nothing: " + said + ended, (said.toString() + ended).contains("macro.tif cannot be read any more"));
			assertEquals(step + " told as a step of the window's: " + said, 0, messages());
			assertTrue(step + ", another slice's picture at " + imp.getCurrentSlice(), imp.getCurrentSlice() > 16 && isEmpty(held(imp)));
			close();
			listen();
		}
	}

	// --- What is said of the file ---

	private static String error(ImagePlus imp, int n) {
		try {
			imp.getStack().getProcessor(n);
			return null;
		}
		catch (RuntimeException e) {
			return e.getMessage();
		}
	}

	@Test
	public void aDamagedFileIsNotSaidToHaveChanged() throws Exception {
		File z = zarr("array.zarr");
		ImagePlus imp = open(z);
		damage(new File(z, "1/0/1/0/0"));
		String m = error(imp, imp.getStackIndex(1, 5, 2));
		assertTrue(m, m.startsWith("Reading the Zarr failed: ") && m.contains("1/0/1/0/0"));
		assertNull(error(imp, 1));

		// An array of another shape in its place, and none
		File meta = new File(z, ".zarray");
		byte[] was = Files.readAllBytes(meta.toPath());
		Files.write(meta.toPath(), new String(was, "UTF-8").replaceFirst("\"shape\": *\\[3", "\"shape\": [4").getBytes("UTF-8"));
		assertFalse("another shape", java.util.Arrays.equals(was, Files.readAllBytes(meta.toPath())));
		m = error(imp, imp.getStackIndex(1, 5, 2));
		assertTrue(m, m.contains("array.zarr has changed since it was opened (its metadata is not what it was): open it again"));
		assertTrue(meta.delete());
		m = error(imp, imp.getStackIndex(1, 9, 3));
		assertTrue(m, m.startsWith("array.zarr cannot be read any more: since it was opened it was moved, renamed or deleted"));

		// A TIFF damaged before it was opened, then cut short, then gone
		File f = damagedTiff("damaged.tif");
		byte[] b = Files.readAllBytes(f.toPath());
		imp = open(f);
		m = error(imp, 20);
		assertTrue(m, m.contains("damaged") && !m.contains("changed"));
		Files.write(f.toPath(), java.util.Arrays.copyOf(b, b.length / 2));
		m = error(imp, 40);
		assertTrue(m, m.contains("damaged.tif has changed since it was opened: open it again"));
		assertTrue(f.delete());
		m = error(imp, 40);
		assertTrue(m, m.startsWith("damaged.tif cannot be read any more: "));
	}

	/** Where strip n of the file, zstd frames one after another, starts. */
	static int strip(byte[] b, int n) {
		for (int i = 0; i < b.length - 4; i++)
			if ((b[i] & 255) == 0x28 && (b[i + 1] & 255) == 0xB5 && b[i + 2] == 0x2F && (b[i + 3] & 255) == 0xFD && n-- == 0) return i;
		throw new AssertionError("no such frame");
	}
}
