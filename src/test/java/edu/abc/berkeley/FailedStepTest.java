package edu.abc.berkeley;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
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
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.PrintStream;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.util.Hashtable;
import java.util.List;
import java.util.Vector;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.After;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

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
	private static final String FORCE_VIRTUAL = "pfv.forceVirtual", TELLS = "\n \nThe window may still show the plane before, under the new slice number: do not measure in it.\nIts slider may not move the image any more. Open the file again.";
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
		// The commands of the keys, which ImageJ finds by its menus (none without a display)
		commands = Menus.getCommands();
		Hashtable<String, String> table = new Hashtable<String, String>();
		table.put("Next Slice [>]", "ij.plugin.Animator(\"next\")");
		table.put("Previous Slice [<]", "ij.plugin.Animator(\"previous\")");
		table.put("Start Animation [\\]", "ij.plugin.Animator(\"start\")");
		// (as ImageJ's commands of these names work, without their dialogs, which need a display)
		table.put("Set Slice...", Goes.class.getName() + "(\"slice\")");
		table.put("Wait", Goes.class.getName() + "(\"wait\")");
		table.put("Z Project...", Goes.class.getName() + "(\"project\")");
		set(Menus.class, null, "pluginsTable", table);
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
		set(Menus.class, null, "pluginsTable", commands);
		IJ.setKeyUp(IJ.ALL_KEYS);
		if (window == null) return;
		set(StackWindow.class, window, "done", true);
		synchronized (window) {
			window.notify();
		}
		slider.join(5000);
		windows().clear();
		WindowManager.setTempCurrentImage(null);
	}

	// --- The window ---

	private static Field field(Class<?> c, String name) throws Exception {
		Field f = c.getDeclaredField(name);
		f.setAccessible(true);
		return f;
	}

	private static void set(Class<?> c, Object o, String name, Object value) throws Exception {
		field(c, name).set(o, value);
	}

	@SuppressWarnings("unchecked")
	private static Vector<Object> windows() throws Exception {
		return (Vector<Object>) field(WindowManager.class, "imageList").get(null);
	}

	private static <T> T bare(Class<T> c) throws Exception {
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
		boolean hyper = imp.getOpenAsHyperStack();
		window = bare(QuietWindow.class);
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
		set(StackWindow.class, window, "zSelector", slider(z));
		if (t > 1) set(StackWindow.class, window, "tSelector", slider(t));
		set(ImagePlus.class, imp, "win", window);
		windows().add(window);
		WindowManager.setTempCurrentImage(imp);
		slider = new Thread(window, "zSelector");
		set(StackWindow.class, window, "thread", slider);
		slider.start();
		until(() -> slider.getState() == Thread.State.WAITING);
	}

	/** The window's drawing, for which there is no display. */
	static class QuietWindow extends StackWindow {
		QuietWindow() {
			super(null);
		}
		@Override public void repaint() {}
		@Override public boolean isVisible() { return true; }
	}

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

	private interface Condition {
		boolean holds() throws Exception;
	}

	private static boolean until(Condition c) throws Exception {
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
		assertTrue("the slider's thread has ended", slider.isAlive());
		ScrollbarWithLabel s = selector(axis);
		s.setValue(to);
		window.adjustmentValueChanged(new AdjustmentEvent(bare(QuietBar.class), 0, AdjustmentEvent.TRACK, to) {
			@Override public Object getSource() { return s; }
		});
		settle();
	}

	/** Whether the thread is in a step, where it may wait too (for a lock, or a read). */
	private static boolean steps(Thread t) {
		for (StackTraceElement e : t.getStackTrace()) if (e.getMethodName().equals("setSlice")) return true;
		return false;
	}

	private void settle() throws Exception {
		Field next = field(StackWindow.class, "slice");
		assertTrue("the slider's thread is not through", until(() -> !slider.isAlive() || (next.getInt(window) == 0 && slider.getState() == Thread.State.WAITING && !steps(slider))));
		for (int k = 0; k < 3; k++) EventQueue.invokeAndWait(() -> {});
	}

	/** A tick of the wheel over the window, down or up, as Java hands it to ImageJ's window. */
	private void wheel(int ticks) throws Exception {
		Canvas under = new Canvas();
		under.addMouseWheelListener(window);
		Toolkit.getDefaultToolkit().getSystemEventQueue().postEvent(new MouseWheelEvent(under, MouseEvent.MOUSE_WHEEL, 0, 0, 1, 1, 1, 1, 0, false, MouseWheelEvent.WHEEL_UNIT_SCROLL, 1, ticks));
		settle();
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
		assertTrue(what + ": " + said, said.toString().contains(text + TELLS));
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

	/** Commands that a macro runs: one that goes to slice 21, one that reads every slice, and one that waits. */
	public static class Goes implements ij.plugin.PlugIn {
		@Override
		public void run(String how) {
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
			"function all() { for (i = 0; i < 9; i++) run(\"Next Slice [>]\"); } all();" }) {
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

	/** A plugin or script that runs the command gets ImageJ's exception of a canceled command; its own call of ImageJ's Animator, the plane's. */
	@Test
	public void pluginsEndAtAFoldersGoneFile() throws Exception {
		ImagePlus imp = withoutTheTwentyFirst("plugins");
		drag('z', 20);
		boolean batch = Interpreter.batchMode;
		Interpreter.batchMode = true;   // (ImageJ throws it only so, or with its window open)
		try {
			assertFails("IJ.run", ij.Macro.MACRO_CANCELED, () -> {
				IJ.run(imp, "Next Slice [>]", "");
				return null;
			});
			assertTrue(said.toString(), said.toString().contains("f20.tif" + GONE));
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
			said.reset();
			IJ.run(imp, "Next Slice [>]", "");
			assertTrue(said.toString(), said.toString().contains("f20.tif" + GONE));
			waits = false;
			other.join(20000);
			assertEquals("through", end[0]);
		}
		finally {
			waits = false;
			Interpreter.batchMode = batch;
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
