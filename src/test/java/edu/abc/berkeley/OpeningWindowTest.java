package edu.abc.berkeley;

import static edu.abc.berkeley.HeldOpening.CANCELLED;
import static edu.abc.berkeley.HeldOpening.WAITS;
import static edu.abc.berkeley.HeldOpening.id;
import static edu.abc.berkeley.HeldOpening.later;
import static edu.abc.berkeley.HeldOpening.settle;
import static edu.abc.berkeley.HeldOpening.sum;
import static edu.abc.berkeley.HeldOpening.today;
import static edu.abc.berkeley.HeldOpening.within;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;
import static org.junit.Assume.assumeFalse;

import java.awt.Dialog;
import java.awt.EventQueue;
import java.awt.GraphicsEnvironment;
import java.awt.Toolkit;
import java.awt.Window;
import java.awt.event.MouseEvent;
import java.awt.event.MouseWheelEvent;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import ij.IJ;
import ij.ImageJ;
import ij.ImageListener;
import ij.ImagePlus;
import ij.ImageStack;
import ij.Prefs;
import ij.WindowManager;
import ij.plugin.Duplicator;

/**
 * Images shown with their first plane while the rest is read (Opening), in
 * ImageJ's windows: in a Java of its own, where there is a display.
 */
public class OpeningWindowTest {
	@Rule
	public final TemporaryFolder tmp = new TemporaryFolder();

	@BeforeClass
	public static void natives() {
		Natives.required();
	}

	@Test
	public void inWindows() throws Exception {
		assumeFalse("there is no display", GraphicsEnvironment.isHeadless());
		File found = tmp.newFile("found.txt");
		List<String> said = lines(tmp.newFile("windows.txt"), 180, InWindows.class.getName(), tmp.getRoot().getPath(), found.getPath());
		assertEquals("(the Java said " + said + ")", Collections.singletonList("done"), Files.readAllLines(found.toPath(), StandardCharsets.UTF_8));
	}

	/** What a Java of its own prints, to out, given these arguments after the class path; fails after so many seconds. */
	static List<String> lines(File out, int seconds, String... arguments) throws Exception {
		File java = new File(System.getProperty("java.home"), "bin/java.exe");
		if (!java.exists()) java = new File(System.getProperty("java.home"), "bin/java");
		List<String> command = new ArrayList<String>(Arrays.asList(java.getPath(), "-cp", System.getProperty("java.class.path")));
		if (System.getProperty("pfv.natives.dir") != null) command.add("-Dpfv.natives.dir=" + System.getProperty("pfv.natives.dir"));
		command.addAll(Arrays.asList(arguments));
		Process p = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(out).start();
		boolean ended = p.waitFor(seconds, TimeUnit.SECONDS);
		if (!ended) p.destroyForcibly();
		List<String> lines = new ArrayList<String>();
		for (String line : Files.readAllLines(out.toPath(), StandardCharsets.UTF_8))
			if (!line.startsWith("SLF4J") && !line.startsWith("Picked up") && !line.startsWith("WARNING")) lines.add(line);
		if (!ended) fail("still at it after " + seconds + " s: " + lines);
		return lines;
	}

	/** Writes a line for each check that fails, and "done", to its second argument, as cpp-tiff's messages can break into any line printed. */
	static final class InWindows {
		private static String path;
		private static final List<String> FOUND = Collections.synchronizedList(new ArrayList<String>());

		public static void main(String[] args) throws Exception {
			new ImageJ(ImageJ.NO_SHOW);
			File dir = new File(args[0]);
			String stack = HeldOpening.write(dir, "ij", 1, 40, 500, 400);
			run("the window", stack, InWindows::window);
			run("closing", stack, InWindows::closing);
			run("a read error", stack, InWindows::readError);
			run("turning virtual", stack, InWindows::turnsVirtual);
			run("another file after a read error", stack, InWindows::anotherFile);
			run("a listener", stack, InWindows::listener);
			run("the wheel", stack, InWindows::wheel);
			for (String kind : new String[] { "ij", "zarr" }) {
				String hyper = HeldOpening.write(dir, kind, 3, 60, 500, 400);
				run("a hyperstack, " + kind, hyper, InWindows::hyperstack);
				run("short of heap while it is shown, " + kind, hyper, InWindows::shortWhileShown);
				run("a smaller hyperstack, " + kind, hyper, InWindows::smaller);
			}
			FOUND.add("done");
			Files.write(new File(args[1]).toPath(), FOUND, StandardCharsets.UTF_8);
			System.exit(0);
		}

		interface Part {
			void run() throws Exception;
		}

		private static void run(String what, String file, Part part) {
			path = file;
			try {
				part.run();
			}
			catch (Throwable e) {
				FOUND.add(what + ": " + e + " at " + Arrays.toString(Arrays.copyOf(e.getStackTrace(), 6)));
			}
			Opening.beforePlane = null;
		}

		private static void check(String what, Object expected, Object found) {
			if (!expected.equals(found)) FOUND.add(what + ": expected " + expected + ", found " + found);
		}

		private static HeldOpening held() throws Exception {
			return new HeldOpening(path, null, true);
		}

		/** Runs work on the event thread, from another; what it gives, or WAITS. */
		private static Object onWindows(long ms, Callable<Object> work) {
			AtomicReference<Object> result = new AtomicReference<Object>();
			return within(later(() -> {
				EventQueue.invokeAndWait(() -> {
					try {
						result.set(work.call());
					}
					catch (Exception e) {
						result.set(e);
					}
				});
				return result.get();
			}), ms);
		}

		private static Object command(ImagePlus imp, String name) {
			return onWindows(3000, () -> {
				IJ.run(imp, name, "");
				return imp.getCurrentSlice();
			});
		}

		private static void window() throws Exception {
			ImagePlus today = today(path);
			HeldOpening o = held();
			ImagePlus imp = o.imp;
			check("range", today.getDisplayRangeMin() + "-" + today.getDisplayRangeMax(), imp.getDisplayRangeMin() + "-" + imp.getDisplayRangeMax());
			check("plane", 0, id(imp.getProcessor()));
			check("key >", 2, command(imp, "Next Slice [>]"));
			check("key > twice", 3, command(imp, "Next Slice [>]"));
			check("key <", 2, command(imp, "Previous Slice [<]"));
			check("contrast", 300.0, onWindows(3000, () -> {
				imp.setDisplayRange(50, 300);
				imp.updateAndDraw();
				return imp.getDisplayRangeMax();
			}));
			// Play
			later(() -> {
				IJ.run(imp, "Start Animation [\\]", "");
				return null;
			});
			check("it plays", true, within(later(() -> {
				while (imp.getCurrentSlice() < 5) Thread.sleep(5);
				return true;
			}), 10000));
			later(() -> {
				IJ.run(imp, "Stop Animation", "");
				return null;
			});
			Thread.sleep(500);
			// Duplicate: its dialog opens at once, its work waits
			Future<?> duplicate = later(() -> {
				IJ.run(imp, "Duplicate...", "");
				return null;
			});
			Dialog d = dialog(5000);
			check("Duplicate's dialog", true, d != null);
			if (d != null) EventQueue.invokeAndWait(d::dispose);
			within(duplicate, 5000);
			Future<?> copy = later(() -> sum(new Duplicator().run(imp)));
			check("Duplicate", WAITS, within(copy, 300));
			check("the event thread is free", "free", onWindows(1000, () -> "free"));
			o.go();
			check("Duplicate's result", sum(today), within(copy, 10000));
			check("all planes", sum(today), sum(imp));
			o.close();
		}

		private static Dialog dialog(long ms) throws Exception {
			for (long end = System.currentTimeMillis() + ms; System.currentTimeMillis() < end; Thread.sleep(20))
				for (Window w : Window.getWindows())
					if (w instanceof Dialog && w.isShowing()) return (Dialog) w;
			return null;
		}

		private static void closing() throws Exception {
			HeldOpening o = held();
			Future<?> command = later(() -> sum(new Duplicator().run(o.imp)));
			check("a command", WAITS, within(command, 300));
			check("closing", "closed", within(later(() -> {
				o.close();
				return "closed";
			}), 5000));
			check("the command's end", CANCELLED, within(command, 3000));
			check("in ImageJ's list", true, WindowManager.getImage(o.imp.getID()) == null);
			check("the opening's end", o.imp, o.go());

			// ... while a step waits for the whole read, the file being away
			HeldOpening s = held();
			File f = new File(path), away = new File(path + ".away");
			f.renameTo(away);
			Future<?> step = later(() -> {
				s.imp.setSlice(21);
				return "back";
			});
			check("a step without its file", WAITS, within(step, 500));
			check("closing beside a step", "closed", within(later(() -> {
				s.close();
				return "closed";
			}), 5000));
			check("the step's end", "back", within(step, 3000));
			away.renameTo(f);
			s.go();
		}

		private static void readError() throws Exception {
			RuntimeException error = new RuntimeException("cannot be read");
			HeldOpening o = new HeldOpening(path, error, true);
			check("the opening's end", error, o.go());
			settle();
			check("the window is closed", true, WindowManager.getImage(o.imp.getID()) == null && o.imp.getWindow() == null);
		}

		private static void turnsVirtual() throws Exception {
			HeldOpening o = new HeldOpening(path, new HeapFit.DoesNotFit("held"), true);
			o.imp.setSlice(9);
			o.go();
			settle();
			check("virtual", true, o.imp.getStack().isVirtual());
			check("the plane shown", 8, id(o.imp.getProcessor()));
			check("key >", 10, command(o.imp, "Next Slice [>]"));
			check("its plane", 9, id(o.imp.getProcessor()));
			o.close();
		}

		/** Short of heap before its window is there: it turns virtual after the window's making, not beside it, where the two could wait for each other for good. */
		private static void shortWhileShown() throws Exception {
			CountDownLatch over = new CountDownLatch(1);
			ImagePlus[] shown = { null };
			Opening.least = 1;
			Prefs.set(Opening.KEY, true);
			Opening.showsForTests = i -> {
				shown[0] = i;
				await(over);
				check("its stack while it is shown", true, ((Opening.Shown) i).raw() instanceof Opening.Planes);
				i.show();
			};
			Opening.beforeRead = () -> {
				throw new HeapFit.DoesNotFit("at once");
			};
			Future<?> opened = later(() -> HeldOpening.open(path));
			check("the opening does not wait for the window", true, within(opened, 10000) instanceof ImagePlus);
			over.countDown();
			check("the window", "free", onWindows(10000, () -> "free"));
			check("virtual", true, ((Opening.Shown) shown[0]).raw().isVirtual());
			check("all planes", sum(today(path)), sum(shown[0]));
			closed(shown[0]);
			// ... and as it comes
			for (int k = 0; k < 24; k++) {
				int ms = k % 6;
				Opening.showsForTests = i -> {
					shown[0] = i;
					i.show();
				};
				Opening.beforeRead = () -> {
					sleep(ms);
					throw new HeapFit.DoesNotFit("soon");
				};
				if (within(later(() -> HeldOpening.open(path)), 10000) == WAITS || onWindows(10000, () -> "free") == WAITS) {
					check("short of heap " + ms + " ms after it was to be shown, opening " + k, "shown", WAITS);
					return;
				}
				check("virtual", true, ((Opening.Shown) shown[0]).raw().isVirtual());
				closed(shown[0]);
			}
		}

		private static void closed(ImagePlus imp) throws Exception {
			EventQueue.invokeAndWait(() -> {
				imp.changes = false;
				imp.close();
			});
		}

		private static void await(CountDownLatch latch) {
			try {
				latch.await(20, TimeUnit.SECONDS);
			}
			catch (InterruptedException e) {
				throw new RuntimeException(e);
			}
		}

		private static void sleep(long ms) {
			try {
				Thread.sleep(ms);
			}
			catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
		}

		/** Another file is opened between a read's error and the closing of that image's window. */
		private static void anotherFile() throws Exception {
			HeldOpening o = new HeldOpening(path, new RuntimeException("cannot be read"), true);
			CountDownLatch free = new CountDownLatch(1);
			EventQueue.invokeLater(() -> await(free));
			o.go();
			check("its window is still there", true, WindowManager.getImage(o.imp.getID()) != null);
			check("another file", sum(today(path)), within(later(() -> {
				HeapFit.Claim c = HeapFit.claim(10, 1000);
				if (c == null) return "no heap for it";
				c.release();
				return sum(today(path));
			}), 5000));
			free.countDown();
			settle();
			check("the window is closed", true, WindowManager.getImage(o.imp.getID()) == null);
		}

		/** A command makes the hyperstack smaller while a step to one of its last planes is under way. */
		private static void smaller() throws Exception {
			HeldOpening o = held();
			CountDownLatch asked = new CountDownLatch(1), free = new CountDownLatch(1);
			Opening.beforePlane = () -> {
				asked.countDown();
				await(free);
			};
			Future<?> step = later(() -> {
				o.imp.setPosition(3, 10, 2);
				return "back";
			});
			await(asked);
			o.go();
			ImageStack s = HeldOpening.made(12, 500, 400).getStack();
			check("the command", "made", within(later(() -> {
				o.imp.setStack(s, 3, 2, 2);
				return "made";
			}), 10000));
			free.countDown();
			check("the step", "back", within(step, 10000));
			check("the stack", 12, o.imp.getStackSize());
			o.close();
		}

		/** A listener that asks for the stack on the event thread: Fiji's windows stand still until the read ends, and then go on. */
		private static void listener() throws Exception {
			AtomicReference<Object> heard = new AtomicReference<Object>("nothing");
			HeldOpening[] opened = { null };
			ImageListener ear = new ImageListener() {
				@Override
				public void imageOpened(ImagePlus imp) {
				}

				@Override
				public void imageClosed(ImagePlus imp) {
				}

				@Override
				public void imageUpdated(ImagePlus imp) {
					heard.set("asked");
					heard.set(imp.getStack().getSize());
				}
			};
			opened[0] = held();
			ImagePlus.addImageListener(ear);
			try {
				ImagePlus imp = opened[0].imp;
				later(() -> {
					imp.updateAndDraw();
					return null;
				});
				Thread.sleep(500);
				check("while it is read", "asked", heard.get());
				opened[0].go();
				check("afterwards", "free", onWindows(5000, () -> "free"));
				check("what it was given", 40, heard.get());
			}
			finally {
				ImagePlus.removeImageListener(ear);
			}
			opened[0].close();
		}

		private static void tick(ImagePlus imp, int by) {
			Toolkit.getDefaultToolkit().getSystemEventQueue().postEvent(new MouseWheelEvent(imp.getWindow(), MouseEvent.MOUSE_WHEEL,
				System.currentTimeMillis(), 0, 50, 50, 0, false, MouseWheelEvent.WHEEL_UNIT_SCROLL, 1, by));
		}

		/** Ticks 5 ms apart, faster than the planes come; how many of them kept the event thread for over 100 ms (a busy machine can, now and then). */
		private static int ticks(ImagePlus imp, int count, int by) throws Exception {
			int slow = 0;
			for (int k = 0; k < count; k++) {
				tick(imp, by);
				long t = System.nanoTime();
				settle();
				if (System.nanoTime() - t > 100_000_000L) slow++;
				Thread.sleep(5);
			}
			return slow;
		}

		private static Object reaches(ImagePlus imp, int slice) {
			return within(later(() -> {
				while (imp.getCurrentSlice() != slice) Thread.sleep(5);
				return id(imp.getProcessor());
			}), 5000);
		}

		private static AtomicInteger slowPlanes(long ms) {
			AtomicInteger read = new AtomicInteger();
			Opening.beforePlane = () -> {
				read.incrementAndGet();
				try {
					Thread.sleep(ms);
				}
				catch (InterruptedException e) {
					Thread.currentThread().interrupt();
				}
			};
			return read;
		}

		private static void wheel() throws Exception {
			HeldOpening o = held();
			AtomicInteger read = slowPlanes(150);
			int slow = ticks(o.imp, 20, 1);
			check("the event thread is free under the wheel (not for " + slow + " ticks of 20)", true, slow <= 5);
			check("the last tick wins", 20, reaches(o.imp, 21));
			check("planes passed are left out (" + read + " read)", true, read.get() < 20);
			ticks(o.imp, 30, -1);
			check("back past the first plane", 0, reaches(o.imp, 1));
			slowPlanes(1500);
			ticks(o.imp, 30, 1);
			check("closing under the wheel", "closed", within(later(() -> {
				o.close();
				return "closed";
			}), 5000));
			Opening.beforePlane = null;
			o.go();

			HeldOpening after = held();
			after.go();
			for (int k = 0; k < 3; k++) tick(after.imp, 1);
			settle();
			check("once all is read", 4, after.imp.getCurrentSlice());
			check("its plane", 3, id(after.imp.getProcessor()));
			after.close();
		}

		private static String at(ImagePlus imp) {
			return imp.getCurrentSlice() + " at " + imp.getChannel() + " " + imp.getSlice() + " " + imp.getFrame() + ", plane " + id(imp.getProcessor());
		}

		private static void hyperstack() throws Exception {
			ImagePlus today = today(path);
			HeldOpening o = held();
			ImagePlus imp = o.imp;
			check("shown as one", true, imp.isDisplayedHyperStack());
			Object there = within(later(() -> {
				imp.setPosition(1, 5, 2);
				int first = id(imp.getProcessor());
				imp.setPosition(2, 5, 2);
				return first + " " + id(imp.getProcessor());
			}), 5000);
			check("sliders", today.getStackIndex(1, 5, 2) - 1 + " " + (today.getStackIndex(2, 5, 2) - 1), there);
			check("key > changes the channel", today.getStackIndex(3, 5, 2), command(imp, "Next Slice [>]"));
			check("key <", today.getStackIndex(2, 5, 2), command(imp, "Previous Slice [<]"));
			// A script's setSlice leaves channel, slice and frame, as on a complete image
			EventQueue.invokeAndWait(today::show);
			for (ImagePlus i : new ImagePlus[] { today, imp }) {
				within(later(() -> {
					i.setPosition(2, 5, 2);
					i.setSlice(20);
					return null;
				}), 5000);
			}
			check("setSlice", at(today), at(imp));
			check("the display mode", "drawn", onWindows(5000, () -> {
				imp.setDisplayMode(IJ.GRAYSCALE);
				imp.setDisplayMode(IJ.COMPOSITE);
				return "drawn";
			}));
			within(later(() -> {
				imp.setPosition(1, 1, 1);
				return null;
			}), 5000);
			// A drawing beside a step to planes that come slowly leaves them to the step
			slowPlanes(500);
			Future<?> step = later(() -> {
				imp.setPosition(1, 9, 2);
				return id(imp.getProcessor());
			});
			Thread.sleep(100);
			check("the event thread draws beside a step", "drawn", onWindows(300, () -> {
				imp.updateAndDraw();
				return "drawn";
			}));
			check("the step", today.getStackIndex(1, 9, 2) - 1, within(step, 10000));
			Opening.beforePlane = null;
			// The wheel: through the channels, whose planes come slowly
			imp.setDisplayMode(IJ.COLOR);
			slowPlanes(300);
			within(later(() -> {
				imp.setPosition(1, 8, 1);
				return null;
			}), 5000);
			int slow = ticks(imp, 6, 1);
			check("the event thread is free under the wheel (not for " + slow + " ticks of 6)", true, slow <= 1);
			check("the wheel", today.getStackIndex(3, 8, 1) - 1, reaches(imp, today.getStackIndex(3, 8, 1)));
			check("where it is", "3 8 1", imp.getChannel() + " " + imp.getSlice() + " " + imp.getFrame());
			Opening.beforePlane = null;
			o.go();
			check("all planes", sum(today), sum(imp));
			o.close();
			closed(today);
		}
	}
}
