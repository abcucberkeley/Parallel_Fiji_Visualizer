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
import java.util.Hashtable;
import java.util.List;
import java.util.Map;
import java.util.Vector;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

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

/**
 * A virtual stack one of whose planes cannot be read, stepped through in
 * ImageJ's window: where the slider or the wheel asked for it, one message says
 * why; the exception goes on, to them and to whoever computes on the planes or
 * saves them, who gets no message of ours. The window is ImageJ's own class,
 * made without its constructor, which needs a display; its thread, sliders,
 * wheel and keys run ImageJ's code.
 */
public class FailedStepTest {
	private static final String FORCE_VIRTUAL = "pfv.forceVirtual", TELLS = "\n \nThe window may still show the plane before, under the new slice number: do not measure in it.\n";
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
		QuietCanvas() {
			super(null);
		}
		@Override public void repaint() {}
		@Override public void repaint(int x, int y, int w, int h) {}
		@Override public void setImageUpdated() {}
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
		for (long end = System.nanoTime() + 5000000000L; System.nanoTime() < end; Thread.sleep(2))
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

	private void assertTold(String what, int messages, String text, int exceptions) {
		assertEquals(what + ", messages: " + said, messages, messages());
		// (only the thread of ImageJ's slider ends with the exception)
		String then = window.getImagePlus() instanceof Opening.Shown ? "The slider still goes to other planes. If they fail too, open the file again."
			: "Its slider may not move the image any more. Open the file again.";
		assertTrue(what + ": " + said, said.toString().contains(text + TELLS + then));
		assertEquals(what + ", exceptions: " + ended, exceptions, ended.size());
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
		assertTold("the slider", 1, gone, 1);
		assertEquals("the exception goes on as it is", gone, ended.get(0).getMessage());
		assertFalse("(ImageJ's thread ends as before)", slider.isAlive());
		for (int k = 0; k < 3; k++) wheel(1);
		assertTold("the wheel afterwards", 1, gone, 4);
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
		assertTold("another cause", 2, "or its disk cannot be reached", 3);
		assertTrue("the slider's thread has ended", slider.isAlive());
		Files.write(f.toPath(), whole);
		wheel(1);
		assertTold("the file is back", 2, "or its disk cannot be reached", 3);
	}

	/** The error of a damaged TIFF names no file: the message does. */
	@Test
	public void theMessageNamesTheFile() throws Exception {
		File f = damagedTiff("named.tif");
		show(open(f));
		drag('z', 20);
		assertTold("damaged", 1, "named.tif: " + ended.get(0).getMessage(), 1);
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
		assertTold("t to 2", 1, ended.get(0).getMessage(), 1);
		assertTrue(said.toString(), said.toString().contains("hyper.zarr") && said.toString().contains("Reading the Zarr failed: "));
		// Another window's thread on the same stack, and the other chunk
		show(imp);
		imp.setPosition(1, 5, 1);
		drag('t', 3);
		assertTold("t to 3", 1, ended.get(0).getMessage(), 2);
		assertFalse("the same chunk", ended.get(0).getMessage().equals(ended.get(1).getMessage()));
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
		String tells = "\n \nThe window shows an empty plane in its place: do not measure in it.\nThe Log lists other files of which this is so. The rest of the folder can be shown.";
		drag('z', 21);
		assertTrue(said.toString(), said.toString().contains("f20.tif" + gone + tells));
		assertEquals(21, imp.getCurrentSlice());
		short[] empty = (short[]) imp.getProcessor().getPixels();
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
		assertArrayEquals((short[]) new PRT(new File(dir, "f32.tif").getPath(), false).getImp().getProcessor().getPixels(), (short[]) imp.getProcessor().getPixels());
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
		assertEquals(what, 0, ((short[]) imp.getProcessor().getPixels())[W * (H - 1)]);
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
		assertTrue(((short[]) imp.getProcessor().getPixels())[W * (H - 1)] != 0);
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
		assertEquals(0, ((short[]) imp.getProcessor().getPixels())[W * (H - 1)]);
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

	/** The same over a single file open as a virtual stack, which keeps its picture and says why: slice, picture, exceptions and message are what they are without a tool. */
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
				short[] before = ((short[]) imp.getProcessor().getPixels()).clone();
				said.reset();
				ended.clear();
				StringBuilder is = new StringBuilder();
				for (int k = 0; k < 2; k++) {
					wheel(1);
					boolean same = java.util.Arrays.equals(before, (short[]) imp.getProcessor().getPixels());
					is.append("slice ").append(imp.getCurrentSlice()).append(same ? " with the picture of the first" : " with another picture").append(", messages: ").append(messages()).append("; ");
				}
				is.append((ended + " " + said).replace(dir.getPath(), "")).append('\n'); // (a Zarr's errors name the chunk's file)
				if (without == null) {
					without = is.toString();
					assertTrue(kind + ": " + without, without.matches("(?s)slice \\d+ with the picture of the first, messages: 1; slice \\d+ with the picture of the first, messages: 1; .*") && without.contains(TELLS));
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
				String found = imp.getCurrentSlice() + " " + java.util.Arrays.toString((short[]) imp.getProcessor().getPixels()) + "\n" + ended + "\n" + said;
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
		short[] shown = (short[]) imp.getProcessor().getPixels();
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
		for (float p : (float[]) imp.getProcessor().getPixels()) {
			assertTrue("" + p, p >= 0 && p <= Float.MAX_VALUE);
			most = Math.max(most, p);
		}
		assertTrue("brightest " + most, most > 70000);
	}

	/** Without memory for a folder's plane the window gets no empty one: the file is not damaged. */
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
		assertEquals(ended.toString(), 1, ended.size());
		assertTrue(ended.toString(), ended.get(0) instanceof OutOfMemoryError);
		assertTrue(said.toString(), said.toString().contains("Not enough memory to read the plane"));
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
		assertTold("z to 6", 1, ended.get(0).getMessage(), 1);
		assertTrue("not from the composite", java.util.Arrays.stream(ended.get(0).getStackTrace()).anyMatch(e -> e.getClassName().equals("ij.CompositeImage")));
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
		assertTold("no memory", 1, "memory.zarr: Not enough memory to read the plane: Java heap space", 1);
		assertTrue(String.valueOf(ended.get(0)), ended.get(0) instanceof OutOfMemoryError);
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
		imp.setSlice(16);
		key(imp, true);
		assertFails("Duplicate", "turned.tif has changed", () -> new Duplicator().run(imp));
		assertEquals("told as a step of the window's: " + said, 0, messages());
		ended.clear();
		wheel(1);
		assertEquals("the wheel: " + said, 1, messages());
		assertTrue(said.toString(), said.toString().contains("turned.tif has changed since it was opened"));
		drag('z', 30);
		assertEquals("the slider, the same cause: " + said, 1, messages());
		assertEquals("exceptions: " + ended, 2, ended.size());
		assertTrue("the slider's thread goes on", slider.isAlive());
		assertTrue(f.delete());
		wheel(1);
		assertTold("another cause", 2, "or its disk cannot be reached", 3);

		again();
		f = tiff("turned2.tif");
		turnedVirtual(f);
		drag('z', 16);
		assertTrue(f.delete());
		drag('z', 20);
		assertTold("the slider first", 1, "or its disk cannot be reached", 1);
		wheel(1);
		assertTold("the wheel afterwards", 1, "or its disk cannot be reached", 2);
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
		assertTold("t to 2", 1, ended.get(0).getMessage(), 1);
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
			else assertTrue(by + ": the step has not ended", until(() -> ended.size() == 1));
			HeldOpening.settle();
			assertEquals(by + ": " + said, script != null ? 0 : 1, messages());
			if (script == null) {
				wheel(9);
				assertTold(by + ", then the wheel", 1, "or its disk cannot be reached", 2);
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
		assertTrue("the step has not ended", until(() -> ended.size() == 1));
		free.countDown();
		settle();
		assertTold("the slider", 1, "or its disk cannot be reached", 1);
		assertEquals("told once: " + said, 2, said.toString().split("cannot be read any more", -1).length);
		assertTrue("not at a plane that cannot be read", ((Opening.Shown) o.imp).raw() instanceof Opening.Planes);
		wheel(9);
		assertTold("the wheel, the same cause", 1, "or its disk cannot be reached", 2);
		Files.write(f.toPath(), whole);
		wheel(-1);
		assertTold("the file is back", 1, "or its disk cannot be reached", 2);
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
		Files.write(f.toPath(), whole);
		o.imp.setSlice(21);
		o.imp.setSlice(20);
		assertTrue(((Opening.Shown) o.imp).raw() instanceof Opening.Planes);
		assertArrayEquals((short[]) open(f).getStack().getPixels(20), (short[]) o.imp.getProcessor().getPixels());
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

	/** ImageJ shows the error of a key's command itself, and so of the wheel's over a hyperstack. */
	@Test
	public void theKeysGetTheError() throws Exception {
		File f = tiff("keys.tif");
		ImagePlus imp = open(f);
		show(imp);
		drag('z', 16);
		assertTrue(f.delete());
		key(imp, true);
		assertTrue("told nothing: " + said, said.toString().contains("IllegalStateException"));
		assertEquals("told as a step of the window's: " + said, 0, messages());

		File z = zarr("keys.zarr");
		damage(new File(z, "0/1/0/0/0"));
		close();
		listen();
		said.reset();
		show(open(z));
		wheel(1);
		assertTrue("told nothing: " + said, said.toString().contains("Reading the Zarr failed"));
		assertEquals("told as a step of the window's: " + said, 0, messages());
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
