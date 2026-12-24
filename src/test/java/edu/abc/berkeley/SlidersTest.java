package edu.abc.berkeley;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import java.awt.EventQueue;
import java.awt.GraphicsEnvironment;
import java.io.File;
import java.util.ArrayList;
import java.util.Hashtable;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import ij.CompositeImage;
import ij.IJ;
import ij.ImagePlus;
import ij.Menus;
import ij.VirtualStack;
import ij.gui.ScrollbarWithLabel;
import ij.gui.StackWindow;
import ij.io.FileSaver;
import ij.process.ImageProcessor;
import ij.process.ShortProcessor;

/**
 * Random movements of an image's sliders while it is read (Opening) and as that
 * ends, beside the wheel, a script and commands: when all has come to rest, the
 * plane shown is the slice's, and channel, slice, frame and the sliders say so
 * (StepsTest has the single meetings).
 * In FailedStepTest's window, which needs no display.
 */
public class SlidersTest {
	/** Channels, slices, frames; one axis is a plain stack. */
	private static final int[][] SHAPES = { { 3, 10, 2 }, { 1, 30, 1 }, { 1, 12, 3 }, { 4, 12, 1 }, { 3, 1, 8 } };
	private static final String AXES = "czt";

	@Rule
	public final TemporaryFolder tmp = new TemporaryFolder();

	@BeforeClass
	public static void natives() {
		Natives.required();
	}

	@Test
	public void movedAtRandom() throws Exception {
		assumeTrue("(see FailedStepTest)", GraphicsEnvironment.isHeadless() && IJ.getInstance() == null);
		Hashtable<?, ?> commands = FailedStepTest.keys();
		try {
			String[] files = files(tmp.getRoot());
			List<String> misses = new ArrayList<String>(), sliders = new ArrayList<String>();
			for (int seed = 0; seed < 300; seed++) {
				String miss = new Round(seed, 8, true, false).run(files);
				if (miss != null) (miss.startsWith("slider, beside others;") ? sliders : misses).add(miss);
			}
			System.out.println("SlidersTest: a slider elsewhere, beside others, in " + sliders.size() + " of 300 rounds");
			assertEquals("[]", misses.toString());
			// (when a script and the user step at once a slider can stand elsewhere than the image
			// until the next step, in about 2 rounds of 100. In ImageJ alone too, in 5)
			assertTrue(sliders.size() + " of 300: " + sliders, sliders.size() <= 30);
		}
		finally {
			FailedStepTest.set(Menus.class, null, "pluginsTable", commands);
			HeldOpening.asOutsideTests();
		}
	}

	/** The same beside commands on the event thread that lock the image, go through slices and go back. */
	@Test
	public void movedBesideCommands() throws Exception {
		assumeTrue("(see FailedStepTest)", GraphicsEnvironment.isHeadless() && IJ.getInstance() == null);
		try {
			String[] files = files(tmp.getRoot());
			List<String> misses = new ArrayList<String>();
			for (int seed = 0; seed < 300; seed++) {
				String miss = new Round(seed, 8, true, true).run(files);
				if (miss != null) misses.add(miss);
			}
			assertEquals("[]", misses.toString());
		}
		finally {
			HeldOpening.asOutsideTests();
		}
	}

	/** A slider is moved on and back to where its step under way leads, for which ImageJ gives no event: the image stays with it, also when the read ends meanwhile. */
	@Test
	public void movedOnAndBack() throws Exception {
		assumeTrue("(see FailedStepTest)", GraphicsEnvironment.isHeadless() && IJ.getInstance() == null);
		try {
			String file = files(tmp.getRoot())[0];
			for (String ends : new String[] { "later", "read", "virtual" }) for (int axis = 0; axis < 3; axis++) {
				String what = AXES.charAt(axis) + ", " + ends;
				StackWindow[] window = { null };
				HeldOpening o = new HeldOpening(file, ends.equals("virtual") ? new HeapFit.DoesNotFit("held") : null, i -> window[0] = Round.shown(i));
				CountDownLatch asked = new CountDownLatch(1), free = new CountDownLatch(1);
				Opening.beforePlane = () -> {
					asked.countDown();
					OpeningWindowTest.InWindows.await(free);
				};
				ScrollbarWithLabel s = (ScrollbarWithLabel) FailedStepTest.field(StackWindow.class, AXES.charAt(axis) + "Selector").get(window[0]);
				int to = axis == 1 ? 9 : 2;
				for (int next : new int[] { to, axis == 0 ? 3 : 1, to }) {
					EventQueue.invokeAndWait(() -> {
						try {
							FailedStepTest.moved(window[0], s, next);
						}
						catch (Exception e) {
							throw new RuntimeException(e);
						}
					});
					assertTrue(what, asked.await(20, TimeUnit.SECONDS));
				}
				if (!ends.equals("later")) o.go();
				free.countDown();
				int n = axis == 0 ? 2 : axis == 1 ? 25 : 31;
				FailedStepTest.until(() -> o.imp.getCurrentSlice() == n);
				Thread sliders = (Thread) FailedStepTest.field(StackWindow.class, "thread").get(window[0]);
				Thread.sleep(50);
				assertTrue(what, FailedStepTest.until(() -> sliders.getState() == Thread.State.WAITING && !FailedStepTest.steps(sliders) && !FailedStepTest.goes()));
				assertEquals(what, n + ", plane " + n + ", position " + n + ", slider " + to, o.imp.getCurrentSlice() + ", plane " + (HeldOpening.id(o.imp.getProcessor()) + 1)
					+ ", position " + o.imp.getStackIndex(o.imp.getChannel(), o.imp.getSlice(), o.imp.getFrame()) + ", slider " + s.getValue());
				Opening.beforePlane = null;
				o.go();
				o.close();
				FailedStepTest.end(window[0]);
			}
		}
		finally {
			HeldOpening.asOutsideTests();
		}
	}

	/** A script goes back to the slice still shown while a slider's step waits for its plane: it asked last, so the image stays there. */
	@Test
	public void aScriptGoesBack() throws Exception {
		assumeTrue("(see FailedStepTest)", GraphicsEnvironment.isHeadless() && IJ.getInstance() == null);
		CountDownLatch asked = new CountDownLatch(1), free = new CountDownLatch(1);
		try {
			StackWindow[] window = { null };
			HeldOpening o = new HeldOpening(files(tmp.getRoot())[2], null, i -> window[0] = Round.shown(i));
			Opening.beforePlane = () -> {
				asked.countDown();
				OpeningWindowTest.InWindows.await(free);
			};
			ScrollbarWithLabel s = (ScrollbarWithLabel) FailedStepTest.field(StackWindow.class, "zSelector").get(window[0]);
			EventQueue.invokeAndWait(() -> {
				try {
					FailedStepTest.moved(window[0], s, 9);
				}
				catch (Exception e) {
					throw new RuntimeException(e);
				}
			});
			assertTrue(asked.await(20, TimeUnit.SECONDS));
			// (its plane is there already: it does not wait for the slider's)
			HeldOpening.later(() -> {
				o.imp.setPosition(1, 1, 1);
				return null;
			}).get(20, TimeUnit.SECONDS);
			free.countDown();
			Thread sliders = (Thread) FailedStepTest.field(StackWindow.class, "thread").get(window[0]);
			assertTrue(FailedStepTest.until(() -> sliders.getState() == Thread.State.WAITING && !FailedStepTest.steps(sliders) && !FailedStepTest.goes()));
			assertEquals("1, plane 1", o.imp.getCurrentSlice() + ", plane " + (HeldOpening.id(o.imp.getProcessor()) + 1));
			Opening.beforePlane = null;
			o.go();
			o.close();
			FailedStepTest.end(window[0]);
		}
		finally {
			free.countDown();
			HeldOpening.asOutsideTests();
		}
	}

	/** ImageJ's setPosition notes channel, slice and frame after its step, without the lock. If another step has come in between, those of a plain stack are that one's. */
	@Test
	public void aStepOvertakesASetPosition() throws Exception {
		assumeTrue("(see FailedStepTest)", GraphicsEnvironment.isHeadless() && IJ.getInstance() == null);
		try {
			StackWindow[] window = { null };
			HeldOpening o = new HeldOpening(files(tmp.getRoot())[1], null, i -> window[0] = Round.shown(i));
			for (boolean read : new boolean[] { false, true }) {
				if (read) o.go();
				assertEquals("slice 17, position 17", HeldOpening.within(HeldOpening.later(() -> {
					o.imp.setSlice(25);
					o.imp.setPosition(1, 17, 1);
					o.imp.updatePosition(1, 25, 1); // (the end of a setPosition(1, 25, 1) that begins with the first line)
					return "slice " + o.imp.getCurrentSlice() + ", position " + o.imp.getSlice();
				}), 20000));
			}
			o.close();
			FailedStepTest.end(window[0]);
		}
		finally {
			HeldOpening.asOutsideTests();
		}
	}

	/** For long runs: a folder, "ours" or "ImageJ" (alone, over a slow virtual stack), seconds, the first seed, the longest wait for a plane in ms, and "commands" for those in place of the wheel and scripts. */
	public static void main(String[] args) throws Exception {
		FailedStepTest.keys();
		new File(args[0]).mkdirs();
		String[] files = files(new File(args[0]));
		boolean ours = args[1].equals("ours");
		long end = System.nanoTime() + Long.parseLong(args[2]) * 1000000000L, seed = Long.parseLong(args[3]);
		Map<String, Integer> kinds = new TreeMap<String, Integer>();
		int rounds = 0;
		for (; System.nanoTime() < end; rounds++, seed++) {
			String miss = new Round(seed, Integer.parseInt(args[4]), ours, args.length > 5).run(files);
			if (miss == null) continue;
			String kind = miss.substring(0, miss.indexOf(';'));
			if (kinds.merge(kind, 1, Integer::sum) <= 5) System.out.println("MISS " + miss);
		}
		System.out.println("ROUNDS " + rounds + " misses " + kinds);
		System.exit(0);
	}

	private static String[] files(File dir) throws Exception {
		String[] files = new String[SHAPES.length];
		for (int k = 0; k < files.length; k++) {
			int[] s = SHAPES[k];
			ImagePlus imp = HeldOpening.made(s[0] * s[1] * s[2], 16, 12);
			imp.setDimensions(s[0], s[1], s[2]);
			imp.setOpenAsHyperStack(k != 1);
			// (one of them shows its channels together, one a channel at a time)
			if (k == 0 || k == 3) {
				imp = new CompositeImage(imp, k == 0 ? IJ.COMPOSITE : IJ.COLOR);
				imp.setOpenAsHyperStack(true);
			}
			files[k] = new File(dir, "sliders" + k + ".tif").getPath();
			new FileSaver(imp).saveAsTiffStack(files[k]);
		}
		return files;
	}

	/** One image, opened, moved through and closed. */
	private static final class Round {
		private final long seed;
		private final Random random;
		private final int slowest;
		private final boolean ours, commands;
		private final StringBuffer did = new StringBuffer();
		private ImagePlus imp;
		private StackWindow window;
		private Thread sliders;
		private int[] shape;
		/** Where the user moved each slider last. */
		private final int[] let = { 1, 1, 1 };
		/** What the window got of the sliders' movements: the slider's place, what its thread was at, and the slice that ImageJ noted for it. */
		private final StringBuffer events = new StringBuffer();

		Round(long seed, int slowest, boolean ours, boolean commands) {
			this.seed = seed;
			// (the first numbers of neighbouring seeds are alike)
			random = new Random(seed * 0x9E3779B97F4A7C15L);
			random.nextInt();
			this.slowest = slowest;
			this.ours = ours;
			this.commands = commands;
		}

		/** What is wrong at the end, or null. */
		String run(String[] files) throws Exception {
			int k = random.nextInt(SHAPES.length);
			shape = SHAPES[k];
			String ends = ours ? new String[] { "read", "read", "read later", "virtual", "virtual later", "failed" }[random.nextInt(6)] : "";
			did.append(shape[0] + "x" + shape[1] + "x" + shape[2] + " " + ends + ":");
			// (what a plane takes depends on the threads' order too)
			Random waits = new Random(seed);
			int most = random.nextInt(4) == 0 ? 0 : slowest;
			Runnable slow = () -> {
				int ms;
				synchronized (waits) {
					ms = waits.nextInt(most + 1);
				}
				sleep(ms);
			};
			HeldOpening held = null;
			if (ours) {
				Throwable fails = ends.startsWith("virtual") ? new HeapFit.DoesNotFit("held") : ends.equals("failed") ? new RuntimeException("cannot be read") : null;
				held = new HeldOpening(files[k], fails, i -> window = shown(i));
				imp = held.imp;
				Opening.beforePlane = slow;
			}
			else {
				boolean[] on = { false };
				imp = new ImagePlus("slow", new VirtualStack(16, 12, shape[0] * shape[1] * shape[2]) {
					@Override
					public ImageProcessor getProcessor(int n) {
						if (on[0]) slow.run();
						ShortProcessor p = new ShortProcessor(16, 12);
						p.set(0, n - 1);
						return p;
					}

					@Override
					public Object getPixels(int n) {
						return getProcessor(n).getPixels();
					}

					@Override
					public int getBitDepth() {
						return 16;
					}
				});
				imp.setDimensions(shape[0], shape[1], shape[2]);
				imp.setOpenAsHyperStack(k != 1);
				window = shown(imp);
				on[0] = true;
			}
			sliders = (Thread) FailedStepTest.field(StackWindow.class, "thread").get(window);
			try {
				return moves(held, ends);
			}
			finally {
				Opening.beforePlane = null;
				if (held != null) {
					if (imp.isLocked()) imp.unlock();
					held.go();
					held.close();
				}
				FailedStepTest.end(window);
			}
		}

		private static StackWindow shown(ImagePlus imp) {
			try {
				return FailedStepTest.windowOf(imp);
			}
			catch (Exception e) {
				throw new RuntimeException(e);
			}
		}

		private String moves(HeldOpening held, String ends) throws Exception {
			// Mostly the sliders alone, whose last place then has to be the image's
			boolean others = random.nextInt(3) == 0, later = ends.endsWith("later"), sliderLast = true;
			int moves = 2 + random.nextInt(7), readEnds = random.nextInt(moves);
			List<Future<?>> all = new ArrayList<Future<?>>();
			for (int m = 0; m < moves; m++) {
				if (m == readEnds && held != null && !later) {
					did.append(" ends");
					all.add(HeldOpening.later(held::go));
				}
				int what = !others ? 7 : !commands ? random.nextInt(8) : random.nextInt(3) == 0 ? 3 : 7; // (4 to 7: the slider)
				if (what == 0) {
					int by = random.nextBoolean() ? 1 : -1;
					did.append(" wheel" + by);
					FailedStepTest.tick(window, by);
				}
				else if (what == 1) {
					int c = 1 + random.nextInt(shape[0]), z = 1 + random.nextInt(shape[1]), t = 1 + random.nextInt(shape[2]);
					did.append(" script" + c + "/" + z + "/" + t);
					all.add(HeldOpening.later(() -> {
						imp.setPosition(c, z, t);
						return null;
					}));
				}
				else if (what == 2) {
					int ms = random.nextInt(2 * slowest + 1);
					did.append(" lock" + ms);
					all.add(HeldOpening.later(() -> {
						boolean[] locked = { false };
						EventQueue.invokeAndWait(() -> locked[0] = imp.lockSilently());
						if (!locked[0]) return null;
						sleep(ms);
						EventQueue.invokeAndWait(imp::unlock);
						return null;
					}));
				}
				else if (what == 3 && commands) command();
				else {
					slide();
					if (random.nextInt(4) == 0) slide();
				}
				sliderLast = what > 2;
				if (random.nextInt(3) > 0) sleep(random.nextInt(slowest + 1));
			}
			if (later) {
				String miss = rests(all, sliderLast && (!others || commands), false);
				if (miss != null) return miss;
				did.append(" ends");
				all.add(HeldOpening.later(held::go));
			}
			return rests(all, sliderLast && (!others || commands), ends.equals("failed"));
		}

		/** A command on the event thread goes to two slices and back, with the image locked. */
		private void command() throws Exception {
			int ms = random.nextInt(2 * slowest + 1), first = 1 + random.nextInt(imp.getStackSize()), then = 1 + random.nextInt(imp.getStackSize());
			did.append(" command" + ms + "/" + first + "/" + then);
			EventQueue.invokeAndWait(() -> {
				if (!imp.lockSilently()) return;
				int now = imp.getCurrentSlice();
				imp.setSlice(first);
				sleep(ms);
				imp.setSlice(then);
				imp.setSlice(now);
				imp.unlock();
			});
		}

		/** A slider is moved: anywhere, by one, or back to where the image is. */
		private void slide() throws Exception {
			int axis;
			do axis = random.nextInt(3); while (shape[axis] == 1);
			ScrollbarWithLabel s = slider(axis);
			int now = s.getValue(), how = random.nextInt(4), to = how == 0 ? now + 1 : how == 1 ? now - 1 : how == 2 ? 1 + random.nextInt(Math.min(3, shape[axis])) : 1 + random.nextInt(shape[axis]);
			did.append(" " + AXES.charAt(axis) + to);
			int moved = axis;
			EventQueue.invokeAndWait(() -> {
				// (a command that locks the image switches its sliders off)
				if (imp.isLocked()) did.append("(locked)");
				else if (to >= 1 && to <= s.getMaximum() - 1 && to != s.getValue()) {
					let[moved] = to;
					events.append(" " + AXES.charAt(moved) + s.getValue() + ">" + to + " (" + (FailedStepTest.steps(sliders) ? "in a step" : sliders.getState()));
					moved(s, to);
				}
			});
		}

		private void moved(ScrollbarWithLabel s, int to) {
			try {
				FailedStepTest.moved(window, s, to);
				events.append(", noted " + FailedStepTest.field(StackWindow.class, "slice").getInt(window) + ")");
			}
			catch (Exception e) {
				throw new RuntimeException(e);
			}
		}

		private ScrollbarWithLabel slider(int axis) throws Exception {
			return (ScrollbarWithLabel) FailedStepTest.field(StackWindow.class, AXES.charAt(axis) + "Selector").get(window);
		}

		/** Waits until nothing goes on any more, and says what does not agree then. */
		private String rests(List<Future<?>> all, boolean slidersOnly, boolean failed) throws Exception {
			for (Future<?> f : all) if (!failed) f.get(30, TimeUnit.SECONDS);
			else HeldOpening.within(f, 30000);
			int quiet = 0;
			for (long end = System.nanoTime() + 20000000000L; quiet < 4; Thread.sleep(1)) {
				if (System.nanoTime() > end) return "no rest; seed " + seed + ", " + did;
				HeldOpening.settle();
				quiet = goesOn() ? 0 : quiet + 1;
			}
			if (failed) return null; // (closed)
			int n = imp.getCurrentSlice(), plane = HeldOpening.id(imp.getProcessor()) + 1, at = imp.getStackIndex(imp.getChannel(), imp.getSlice(), imp.getFrame());
			int[] stand = { 1, 1, 1 };
			for (int axis = 0; axis < 3; axis++) if (shape[axis] > 1) stand[axis] = slider(axis).getValue();
			int slid = (stand[2] - 1) * shape[0] * shape[1] + (stand[1] - 1) * shape[0] + stand[0];
			if (!sliders.isAlive()) return "the sliders' thread ended; seed " + seed + ", " + did;
			int moved = (let[2] - 1) * shape[0] * shape[1] + (let[1] - 1) * shape[0] + let[0];
			int forgotten = FailedStepTest.field(StackWindow.class, "slice").getInt(window);
			String kind = plane != n ? "plane" : at != n ? "position" : slid != n ? "slider" : slidersOnly && moved != n ? "not where it was let go" : null;
			return kind == null ? null : kind + (slidersOnly ? "" : ", beside others") + "; seed " + seed + ", " + did + ": slice " + n + ", plane " + plane + ", position " + at + ", sliders " + slid + ", still to go to " + forgotten + "; the sliders' events" + events;
		}

		private boolean goesOn() {
			if (sliders.isAlive() && (sliders.getState() != Thread.State.WAITING || FailedStepTest.steps(sliders))) return true;
			return FailedStepTest.goes();
		}

		private static void sleep(long ms) {
			try {
				Thread.sleep(ms);
			}
			catch (InterruptedException e) {
				throw new RuntimeException(e);
			}
		}
	}
}
