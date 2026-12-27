package edu.abc.berkeley;

import static edu.abc.berkeley.HeldOpening.CANCELLED;
import static edu.abc.berkeley.HeldOpening.WAITS;
import static edu.abc.berkeley.HeldOpening.about;
import static edu.abc.berkeley.HeldOpening.id;
import static edu.abc.berkeley.HeldOpening.later;
import static edu.abc.berkeley.HeldOpening.sum;
import static edu.abc.berkeley.HeldOpening.today;
import static edu.abc.berkeley.HeldOpening.within;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.awt.Color;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.PrintStream;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;

import org.junit.After;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.rules.Timeout;

import ij.CompositeImage;
import ij.IJ;
import ij.ImagePlus;
import ij.ImageStack;
import ij.Macro;
import ij.ParallelVirtualStack;
import ij.Prefs;
import ij.gui.Overlay;
import ij.gui.Roi;
import ij.io.FileSaver;
import ij.macro.Interpreter;
import ij.plugin.Duplicator;
import ij.plugin.GaussianBlur3D;
import ij.plugin.HyperStackConverter;
import ij.plugin.Slicer;
import ij.plugin.ZProjector;
import ij.process.ImageProcessor;
import ij.process.LUT;
import ij.process.StackConverter;
import ij.process.StackStatistics;

/**
 * Images shown with their first plane while the rest is read (Opening), without
 * a window: the two gates, that every action gives the result it has on a
 * complete image, the ends an opening can have, and its heap. What takes a
 * window is OpeningWindowTest's.
 */
public class OpeningTest {
	@Rule
	public final TemporaryFolder tmp = new TemporaryFolder();
	@Rule
	public final Timeout limit = new Timeout(120, TimeUnit.SECONDS);

	private static final int PLANES = 40;
	private String path;

	@BeforeClass
	public static void natives() {
		Natives.required();
	}

	@Before
	public void file() throws Exception {
		path = HeldOpening.write(tmp.getRoot(), "ij", 1, PLANES, 60, 50);
	}

	@After
	public void asOutsideTests() throws Exception {
		// (an image of this test must not be shown by the next one's showsForTests)
		HeldOpening.settle();
		HeldOpening.asOutsideTests();
	}

	private HeldOpening held() throws Exception {
		return new HeldOpening(path, null, false);
	}

	private static ImageStack raw(ImagePlus imp) {
		return ((Opening.Shown) imp).raw();
	}

	// --- The gates ---

	/** A place whose plane is not there is null, a plane asked for is read, and all else waits for all. */
	@Test
	public void theStacksGate() throws Exception {
		HeldOpening o = held();
		ImageStack s = raw(o.imp);
		assertEquals(0, id(s.getProcessor(1)));
		// ImageStack's final methods cannot wait: they throw, and never see zeros
		assertTrue(within(later(() -> s.getVoxel(3, 0, 20)), 5000) instanceof NullPointerException);
		assertEquals(29, within(later(() -> id(s.getProcessor(30))), 5000));
		assertEquals(11, within(later(() -> (int) ((short[]) s.getPixels(12))[0]), 5000));
		assertEquals(17f, within(later(() -> s.getVoxels(0, 0, 17, 1, 1, 2, null)[0]), 5000));
		assertEquals("a plane there is there for the final methods too", 29.0, s.getVoxel(0, 0, 29), 0);
		Future<?> array = later(() -> s.getImageArray().length);
		assertEquals(WAITS, within(array, 200));
		assertEquals(33.0, within(later(() -> s.crop(0, 0, 32, 5, 5, 3).getVoxel(0, 0, 1)), 5000));
		Future<?> copy = later(() -> sum(new ImagePlus("", s.duplicate()))), floats = later(() -> s.convertToFloat().getVoxel(0, 0, 38));
		o.go();
		assertEquals(PLANES, within(array, 5000));
		assertEquals(sum(today(path)), within(copy, 5000));
		assertEquals(38.0, within(floats, 5000));
		assertEquals(PLANES, s.getSize());
		o.close();
	}

	/** What changes the stack waits, and changes the complete one. */
	/** Its processors ask at each pixel whether theirs is an empty slice (see UnreadPlane) only until every plane is there: from then on they are as fast as those of any image in memory. */
	@Test
	public void theGuardEndsWithTheRead() throws Exception {
		HeldOpening o = held();
		assertTrue(raw(o.imp).getProcessor(1) instanceof UnreadPlane.Plane);
		assertNotNull(((UnreadPlane.Plane) o.imp.getProcessor()).guard());
		o.go();
		assertNull(((UnreadPlane.Plane) o.imp.getProcessor()).guard());
		ImageProcessor next = raw(o.imp).getProcessor(2);
		assertTrue(!(next instanceof UnreadPlane.Plane) || ((UnreadPlane.Plane) next).guard() == null);
		o.imp.setSlice(30);
		assertEquals(29, id(o.imp.getProcessor()));
		o.close();
	}

	@Test
	public void changesWait() throws Exception {
		HeldOpening o = held();
		ImageStack s = raw(o.imp);
		assertEquals("in a box of planes, for which it waits", 8.0, within(later(() -> {
			s.setVoxels(5, 5, 30, 1, 1, 2, new float[] { 7, 8 });
			return s.getVoxel(5, 5, 31);
		}), 5000));
		Future<?> add = later(() -> {
			s.addSlice("new", new short[60 * 50]);
			s.addSlice("first", s.getProcessor(5).duplicate(), 0);
			s.deleteSlice(2);
			s.deleteLastSlice();
			return s.getSize();
		});
		Future<?> sphere = later(() -> {
			raw(o.imp).drawSphere(2, 20, 20, 30);
			return "drawn";
		});
		assertEquals(WAITS, within(add, 300));
		assertEquals(WAITS, within(sphere, 1));
		assertEquals(PLANES, s.getSize());
		o.go();
		assertEquals(PLANES, within(add, 5000));
		assertEquals("drawn", within(sphere, 5000));
		assertEquals("[4, 1, 2]", Arrays.asList(id(s.getProcessor(1)), id(s.getProcessor(2)), id(s.getProcessor(3))).toString());
		o.close();
	}

	/** The image hands out its stack once it is complete, whoever asks; what is asked of the plane shown is answered at once. */
	@Test
	public void theImagesGate() throws Exception {
		HeldOpening o = held();
		ImagePlus imp = o.imp;
		Future<?> stack = later(() -> imp.getStack().getSize()), image = later(() -> imp.getImageStack().getVoxel(0, 0, 25));
		assertEquals(WAITS, within(stack, 300));
		assertEquals(WAITS, within(image, 1));
		assertEquals("40 16 1", within(later(() -> imp.getStackSize() + " " + imp.getBitDepth() + " " + imp.getCurrentSlice()), 5000));
		assertEquals("30 31 7 ", within(later(() -> {
			String at = "";
			for (int n : new int[] { 30, 31, 7 }) {
				imp.setSlice(n);
				at += id(imp.getProcessor()) + 1 + " ";
			}
			return at;
		}), 5000));
		assertEquals("null", within(later(() -> String.valueOf(imp.getProp("UniqueName"))), 5000));
		o.go();
		assertEquals(PLANES, within(stack, 5000));
		assertEquals(25.0, within(image, 5000));
		assertFalse(Opening.isRead(imp));
		o.close();
	}

	// --- The same result as today ---

	interface Action {
		Object of(ImagePlus imp) throws Exception;
	}

	/** An action begun while the image is read: whether it waits, and whether it gives what it gives on a complete image. */
	private void action(String what, boolean waits, Action a) throws Exception {
		Object expected = a.of(today(path));
		HeldOpening o = held();
		Future<Object> f = later(() -> a.of(o.imp));
		if (waits) assertEquals(what, WAITS, within(f, 200));
		else assertEquals(what + " at once", expected, within(f, 10000));
		HeldOpening.settle();
		o.go();
		assertEquals(what, expected, within(f, 20000));
		o.close();
	}

	@Test
	public void commandsWait() throws Exception {
		action("Duplicate", true, i -> sum(new Duplicator().run(i)));
		action("Duplicate one plane", true, i -> sum(new Duplicator().run(i, 1, 1)));
		action("maximum projection", true, i -> {
			ZProjector z = new ZProjector(i);
			z.setMethod(ZProjector.MAX_METHOD);
			z.doProjection();
			return sum(z.getProjection());
		});
		action("sum projection", true, i -> sum(ZProjector.run(i, "sum")));
		action("Reslice", true, i -> sum(new Slicer().reslice(i)));
		action("stack statistics", true, i -> new StackStatistics(i).mean);
		action("to 8 bits", true, i -> {
			new StackConverter(i).convertToGray8();
			return sum(i);
		});
		action("blur in 3D", true, i -> {
			GaussianBlur3D.blur(i, 1, 1, 1);
			return sum(i);
		});
		action("to a hyperstack", true, i -> sum(HyperStackConverter.toHyperStack(i, 2, PLANES / 2, 1, "xyczt", "composite")));
		action("the planes' array", true, i -> {
			int n = 0;
			for (Object p : i.getStack().getImageArray()) if (p != null) n++;
			return n;
		});
		action("a part of the stack", true, i -> sum(new ImagePlus("", i.getStack().crop(10, 10, 5, 20, 20, 10))));
		action("one plane's statistics", false, i -> i.getStatistics().toString());
		action("a line's profile", false, i -> Arrays.toString(i.getProcessor().getLine(0, 0, 40, 40)));
	}

	@Test
	public void savesWait() throws Exception {
		File t = new File(tmp.getRoot(), "saved.tif"), z = new File(tmp.getRoot(), "saved.zarr");
		action("Save as Tiff", true, i -> {
			PWT.write(i, t.getPath());
			return Arrays.hashCode(Files.readAllBytes(t.toPath()));
		});
		action("Save as Zarr", true, i -> {
			PWZ.write(i, z);
			return sum(today(z.getPath()));
		});
		action("ImageJ's Save as Tiff", true, i -> {
			new FileSaver(i).saveAsTiffStack(t.getPath());
			return Arrays.hashCode(Files.readAllBytes(t.toPath()));
		});
	}

	/** Saved over the file it is read from: that is left alone until all of it is read. */
	@Test
	public void savedOverItsFile() throws Exception {
		String expected = sum(today(path));
		for (boolean own : new boolean[] { false, true }) {
			byte[] before = Files.readAllBytes(new File(path).toPath());
			HeldOpening o = held();
			Future<?> save = later(() -> {
				if (own) PWT.write(o.imp, path);
				else new FileSaver(o.imp).saveAsTiffStack(path);
				return "saved";
			});
			assertEquals(WAITS, within(save, 500));
			assertTrue(Arrays.equals(before, Files.readAllBytes(new File(path).toPath())));
			o.go();
			assertEquals("saved", within(save, 10000));
			o.close();
			assertEquals(expected, sum(today(path)));
		}
	}

	/** Every kind of file, and hyperstacks: once read, the image is what it is without this. */
	@Test
	public void likeToday() throws Exception {
		for (String kind : new String[] { "ij", "lzw", "zarr" }) {
			for (int channels : new int[] { 1, 3 }) {
				String what = kind + " of " + channels;
				path = HeldOpening.write(tmp.getRoot(), kind, channels, 60, 60, 50);
				ImagePlus t = today(path);
				HeldOpening o = held();
				o.go();
				assertEquals(what, sum(t), sum(o.imp));
				assertEquals(what, about(t), about(o.imp));
				assertEquals(what, t.isComposite(), o.imp instanceof ij.CompositeImage);
				o.close();

				HeldOpening h = held();
				if (channels > 1) {
					int n = t.getStackIndex(2, 5, 2);
					Object at = within(later(() -> {
						h.imp.setSlice(n);
						return id(h.imp.getProcessor());
					}), 5000);
					assertEquals(what, n - 1, at);
				}
				Future<?> copy = later(() -> sum(new Duplicator().run(h.imp)));
				assertEquals(what, WAITS, within(copy, 200));
				h.go();
				assertEquals(what, sum(t), within(copy, 10000));
				h.close();
			}
		}
	}

	/** What the user changes while the image is read stays, in this plane and no other. */
	@Test
	public void changesStay() throws Exception {
		HeldOpening o = held();
		assertEquals(true, within(later(() -> {
			o.imp.setSlice(7);
			o.imp.getProcessor().invert();
			o.imp.setDisplayRange(50, 300);
			return true;
		}), 5000));
		int changed = id(o.imp.getProcessor());
		assertTrue(changed != 6);
		o.go();
		assertEquals(changed, id(o.imp.getStack().getProcessor(7)));
		assertEquals(7, id(o.imp.getStack().getProcessor(8)));
		assertEquals(300, o.imp.getDisplayRangeMax(), 0);
		o.close();
	}

	/** A script gives the image another stack meanwhile: that is the image's from then on, and nothing is read for it. */
	@Test
	public void anotherStack() throws Exception {
		HeldOpening o = held();
		AtomicInteger read = new AtomicInteger();
		Opening.beforePlane = read::incrementAndGet;
		ImageStack other = HeldOpening.made(30, 60, 50).getStack();
		assertEquals(24, within(later(() -> {
			o.imp.setStack(other);
			o.imp.setSlice(25);
			return id(o.imp.getProcessor());
		}), 5000));
		assertSame(other, o.imp.getStack());
		assertEquals(0, read.get());
		o.go();
		assertSame(other, o.imp.getStack());
		o.close();
	}

	// --- The steps ---

	/** A script that asks for the processor while a step is under way gets the plane stepped to. */
	@Test
	public void theProcessorOfAStepUnderWay() throws Exception {
		HeldOpening o = held();
		Opening.beforePlane = () -> sleep(600);
		Future<?> step = later(() -> {
			o.imp.setSlice(20);
			return "made";
		});
		Thread.sleep(50);
		Future<?> asked = later(() -> id(o.imp.getProcessor()));
		assertEquals(WAITS, within(asked, 200));
		assertEquals(19, within(asked, 5000));
		assertEquals("made", within(step, 5000));
		// ... and so does a command that locks the image
		Future<?> another = later(() -> {
			o.imp.setSlice(26);
			return "made";
		});
		Thread.sleep(50);
		assertEquals(26, within(later(() -> {
			assertTrue(o.imp.lockSilently());
			o.imp.unlock();
			return o.imp.getCurrentSlice();
		}), 5000));
		assertEquals("made", within(another, 5000));
		// ... not on the event thread, which must never wait for a step
		Future<?> next = later(() -> {
			o.imp.setSlice(33);
			return "made";
		});
		Thread.sleep(50);
		long t0 = System.nanoTime();
		java.awt.EventQueue.invokeAndWait(() -> o.imp.getProcessor());
		assertTrue((System.nanoTime() - t0) / 1000000 < 300);
		assertEquals("made", within(next, 5000));
		o.go();
		o.close();
	}

	private static void sleep(long ms) {
		try {
			Thread.sleep(ms);
		}
		catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}

	/** What a command can begin with, and what it finds then: the slice, by its number or first pixel, or 20 if it only waits. */
	private interface Begins {
		Object with(ImagePlus imp);
	}

	/** setSlice(n), which waits for its plane until free is counted down. */
	private static Future<?> stepUnderWay(ImagePlus imp, int n, CountDownLatch free) throws Exception {
		CountDownLatch asked = new CountDownLatch(1);
		Opening.beforePlane = () -> {
			asked.countDown();
			OpeningWindowTest.InWindows.await(free);
		};
		Future<?> step = later(() -> {
			imp.setSlice(n);
			return "made";
		});
		assertTrue("the step is under way", asked.await(10, TimeUnit.SECONDS));
		return step;
	}

	/** A step still under way when the read ends is made before a command has the image, whatever that begins with; not while it works on it. */
	@Test
	public void aStepThatOutlastsTheRead() throws Exception {
		Map<String, Begins> all = new LinkedHashMap<String, Begins>();
		all.put("lock", imp -> imp.lock() ? imp.getCurrentSlice() : -1);
		all.put("lockSilently", imp -> imp.lockSilently() ? imp.getCurrentSlice() : -1);
		all.put("getProcessor", imp -> id(imp.getProcessor()) + 1);
		all.put("getChannelProcessor", imp -> imp.getChannelProcessor() != null ? 20 : -1);
		all.put("getProcessor of a channel", imp -> (imp instanceof CompositeImage ? ((CompositeImage) imp).getProcessor(1) : imp.getProcessor()) != null ? 20 : -1);
		all.put("getDisplayRangeMin", imp -> imp.getDisplayRangeMin() >= 0 ? 20 : -1);
		all.put("getDisplayRangeMax", imp -> imp.getDisplayRangeMax() > 0 ? 20 : -1);
		all.put("getStack", imp -> imp.getStack().getSize() > 0 ? 20 : -1);
		all.put("getImageStack", imp -> imp.getImageStack().getSize() > 0 ? 20 : -1);
		all.put("getCurrentSlice", imp -> imp.getCurrentSlice());
		all.put("getStatistics", imp -> {
			imp.setRoi(0, 0, 1, 1);
			return (int) imp.getStatistics().mean + 1;
		});
		all.put("getRawStatistics", imp -> {
			imp.setRoi(0, 0, 1, 1);
			return (int) imp.getRawStatistics().mean + 1;
		});
		for (int channels : new int[] { 1, 3 }) {
			path = HeldOpening.write(tmp.getRoot(), "ij", channels, 60, 60, 50);
			for (Map.Entry<String, Begins> begins : all.entrySet()) {
				String what = begins.getKey() + ", " + channels + " channels";
				HeldOpening o = held();
				if (channels > 1) {
					// (drawn once, it has a processor for each channel)
					o.imp.setDisplayMode(IJ.COMPOSITE);
					((CompositeImage) o.imp).updateImage();
				}
				CountDownLatch free = new CountDownLatch(1);
				Future<?> step = stepUnderWay(o.imp, 20, free);
				o.go();
				assertFalse(what, Opening.isRead(o.imp));
				Future<?> command = later(() -> begins.getValue().with(o.imp));
				assertEquals(what, WAITS, within(command, 150));
				assertTrue("another image's opening does not wait", within(later(() -> HeapFit.heldBy(o.imp)), 2000) != WAITS);
				free.countDown();
				assertEquals(what, 20, within(command, 5000));
				assertEquals(what, "made", within(step, 5000));
				Opening.beforePlane = null;
				o.imp.unlock();
				o.close();
			}
		}
	}

	/** ... nor on the thread that opened the image, once it does other work. */
	@Test
	public void aStepBesideTheThreadThatOpenedTheImage() throws Exception {
		HeldOpening o = held();
		CountDownLatch free = new CountDownLatch(1);
		Future<?> step = stepUnderWay(o.imp, 20, free);
		o.go();
		Thread.sleep(200);
		// (enough for every thread of the pool that has nothing to do)
		List<Future<?>> commands = new ArrayList<Future<?>>();
		for (int k = 0; k < 40; k++) commands.add(later(() -> id(o.imp.getProcessor())));
		Thread.sleep(200);
		free.countDown();
		for (Future<?> command : commands) assertEquals(19, within(command, 5000));
		assertEquals("made", within(step, 5000));
		o.close();
	}

	/**
	 * Who cannot wait for a step (the event thread, a thread that holds the image's monitor) has the image at once, and the step is
	 * made once the image is unlocked. Not given up, as it was at first: the script would go on with the slice before as if it were
	 * the one it asked for. Meanwhile nobody waits for it.
	 */
	@Test
	public void aStepUnderACommandThatDidNotWait() throws Exception {
		for (boolean isRead : new boolean[] { false, true }) {
			for (boolean onEventThread : new boolean[] { false, true }) {
				String what = (isRead ? "after" : "during") + " the read, " + (onEventThread ? "event thread" : "monitor");
				HeldOpening o = held();
				CountDownLatch free = new CountDownLatch(1), over = new CountDownLatch(1), locked = new CountDownLatch(1);
				Future<?> step = stepUnderWay(o.imp, 20, free);
				if (isRead) o.go();
				String[] seen = { "", "" };
				Future<?> command = later(() -> {
					Runnable first = () -> {
						synchronized (o.imp) {
							assertTrue(o.imp.lock());
						}
						seen[0] = id(o.imp.getProcessor()) + " at " + o.imp.getCurrentSlice();
					}, then = () -> seen[1] = id(o.imp.getProcessor()) + " at " + o.imp.getCurrentSlice();
					if (onEventThread) java.awt.EventQueue.invokeAndWait(first);
					else first.run();
					locked.countDown();
					over.await(10, TimeUnit.SECONDS);
					if (onEventThread) java.awt.EventQueue.invokeAndWait(then);
					else then.run();
					return seen[0] + ", " + seen[1];
				});
				assertTrue(what, locked.await(5, TimeUnit.SECONDS));
				free.countDown();
				assertEquals(what, WAITS, within(step, 200));
				assertEquals(what + ", another command", "0 at 1", within(later(() -> id(o.imp.getProcessor()) + " at " + o.imp.getCurrentSlice()), 2000));
				over.countDown();
				assertEquals(what, "0 at 1, 0 at 1", within(command, 5000));
				// (unlocked, and locked by the next command before the step can begin)
				synchronized (o.imp) {
					o.imp.unlock();
					assertTrue(o.imp.lock());
				}
				assertEquals(what + ", the next command", WAITS, within(step, 200));
				assertEquals(what + ", the next command", 0, id(o.imp.getProcessor()));
				o.imp.unlock();
				assertEquals(what, "made", within(step, 5000));
				assertEquals(what, "19 at 20", id(o.imp.getProcessor()) + " at " + o.imp.getCurrentSlice());
				Opening.beforePlane = null;
				o.imp.setSlice(30);
				assertEquals(what, 29, id(o.imp.getProcessor()));
				o.go();
				o.imp.setSlice(31);
				assertEquals(what, 30, id(o.imp.getProcessor()));
				o.close();
			}
		}
	}

	/** A script's step that waits for the unlock: it ends when the image cannot be read, and is in no circle with a command that needs what the script has. */
	@Test
	public void aStepThatWaitsForTheUnlockEnds() throws Exception {
		HeldOpening o = new HeldOpening(path, new RuntimeException("cannot be read"), false);
		CountDownLatch free = new CountDownLatch(1);
		Future<?> step = stepUnderWay(o.imp, 20, free);
		java.awt.EventQueue.invokeAndWait(() -> o.imp.lock());
		free.countDown();
		assertEquals(WAITS, within(step, 200));
		o.go();
		assertEquals("made", within(step, 5000));
		assertEquals(0, id(o.imp.getProcessor()));
		o.imp.unlock();

		// The script has one image locked and steps through another, whose command asks for the first
		Opening.beforePlane = null;
		HeldOpening first = held(), second = held();
		ImagePlus a = first.imp, b = second.imp;
		CountDownLatch asked = new CountDownLatch(1), go = new CountDownLatch(1);
		Future<?> script = later(() -> {
			assertTrue(a.lock());
			Opening.beforePlane = () -> {
				asked.countDown();
				OpeningWindowTest.InWindows.await(go);
			};
			b.setSlice(20);
			int id = id(b.getProcessor());
			a.unlock();
			return id;
		});
		OpeningWindowTest.InWindows.await(asked);
		java.awt.EventQueue.invokeAndWait(() -> b.lock());
		Opening.beforePlane = null;
		go.countDown();
		assertEquals(WAITS, within(script, 200));
		assertEquals("29 false", within(later(() -> {
			a.setSlice(30);
			return id(a.getProcessor()) + " " + a.lock();
		}), 5000));
		b.unlock();
		assertEquals(19, within(script, 5000));
		for (HeldOpening each : new HeldOpening[] { first, second }) {
			each.go();
			each.close();
		}
	}

	/** A script's step in an image without a window leaves channel, slice and frame as on a complete one, where ImageJ has not looked at its dimensions yet. */
	@Test
	public void aStepWithoutAWindowLeavesThePosition() throws Exception {
		String lzw = HeldOpening.write(tmp.getRoot(), "lzw", 1, 40, 60, 50);
		ImagePlus today = HeldOpening.today(lzw);
		HeldOpening o = new HeldOpening(lzw, null, false);
		for (ImagePlus imp : new ImagePlus[] { today, o.imp }) assertEquals("made", within(later(() -> {
			imp.setSlice(10);
			return "made";
		}), 10000));
		assertEquals(today.getChannel() + " " + today.getSlice() + " " + today.getFrame(), o.imp.getChannel() + " " + o.imp.getSlice() + " " + o.imp.getFrame());
		assertEquals(9, id(o.imp.getProcessor()));
		o.go();
		o.close();
	}

	/** A command that waits for a step whose own read of the plane goes on after the whole read: closing the image frees it. */
	@Test
	public void closingFreesWhoWaitsForAStep() throws Exception {
		HeldOpening o = held();
		CountDownLatch free = new CountDownLatch(1);
		Future<?> step = stepUnderWay(o.imp, 20, free);
		o.go();
		Future<?> command = later(() -> String.valueOf(o.imp.getProcessor()));
		assertEquals(WAITS, within(command, 200));
		o.imp.flush();
		assertTrue("the command still waits", within(command, 5000) != WAITS);
		free.countDown();
		assertEquals("made", within(step, 5000));
	}

	/** An image that cannot be read: a command does not wait for a step whose plane does not come, and the step is not made. */
	@Test
	public void aStepThatOutlastsAFailedRead() throws Exception {
		HeldOpening o = new HeldOpening(path, new RuntimeException("cannot be read"), false);
		CountDownLatch free = new CountDownLatch(1);
		Future<?> step = stepUnderWay(o.imp, 20, free);
		o.go();
		assertEquals(true, within(later(() -> o.imp.lock()), 2000));
		free.countDown();
		assertEquals("made", within(step, 5000));
		assertEquals(1, o.imp.getCurrentSlice());
		assertEquals(0, id(o.imp.getProcessor()));
		o.imp.unlock();

		// ... nor is one whose plane is there, but that has not begun with it
		HeldOpening p = new HeldOpening(path, new RuntimeException("cannot be read"), false);
		Opening.beforePlane = null;
		p.imp.setSlice(20);
		p.imp.setSlice(1);
		Future<?> late;
		synchronized (p.imp) {
			late = later(() -> {
				p.imp.setSlice(20);
				return "made";
			});
			assertEquals(WAITS, within(late, 300));
			p.go();
			assertEquals(0, within(later(() -> id(p.imp.getProcessor())), 2000));
		}
		assertEquals("made", within(late, 5000));
		assertEquals(0, id(p.imp.getProcessor()));
	}

	/** While a command has the image, it does not turn virtual, which would give it another processor: once it is unlocked. */
	@Test
	public void turnsVirtualAfterACommand() throws Exception {
		HeldOpening o = new HeldOpening(path, new HeapFit.DoesNotFit("held"), false);
		assertTrue(o.imp.lock());
		ImageProcessor ip = o.imp.getProcessor();
		Object pixels = ip.getPixels();
		o.go();
		HeldOpening.settle();
		assertTrue(raw(o.imp) instanceof Opening.Planes);
		assertTrue("a command that asks for the stack gets the virtual one", o.imp.getStack().isVirtual());
		assertSame(ip, o.imp.getProcessor());
		assertSame(pixels, ip.getPixels());
		o.imp.lock();
		o.imp.unlock();
		HeldOpening.settle();
		assertTrue("locked twice, unlocked once", raw(o.imp) instanceof Opening.Planes);
		o.imp.unlock();
		HeldOpening.settle();
		assertTrue(raw(o.imp) instanceof ParallelVirtualStack);
		o.close();
	}

	/** The planes shown early cannot be read (the file is away for a moment): the step waits for the whole read, and nothing is mixed up. */
	@Test
	public void theSmallReaderFails() throws Exception {
		String expected = sum(today(path));
		HeldOpening o = held();
		File f = new File(path), away = new File(path + ".away");
		assertTrue(f.renameTo(away));
		Future<?> steps = later(() -> {
			o.imp.setSlice(21);
			int first = id(o.imp.getProcessor());
			o.imp.setSlice(5);
			return first + " " + id(o.imp.getProcessor());
		});
		assertEquals(WAITS, within(steps, 1000));
		assertEquals("a command that asks for the slice waits for the step", WAITS, within(later(() -> o.imp.getCurrentSlice()), 200));
		int[] at = { 0 };
		java.awt.EventQueue.invokeAndWait(() -> at[0] = o.imp.getCurrentSlice());
		assertEquals("the image stays where it was", 1, at[0]);
		assertTrue(away.renameTo(f));
		o.go();
		assertEquals("20 4", within(steps, 5000));
		assertEquals(expected, sum(o.imp));
		o.close();

		// The user closes it while the step waits
		HeldOpening c = held();
		assertTrue(f.renameTo(away));
		Future<?> step = later(() -> {
			c.imp.setSlice(21);
			return "back";
		});
		assertEquals(WAITS, within(step, 500));
		Future<?> closed = later(() -> {
			c.imp.flush();
			return "closed";
		});
		assertEquals("closed", within(closed, 3000));
		assertEquals("back", within(step, 3000));
		assertTrue(away.renameTo(f));
		c.go();
	}

	/** The planes read at once: few after a jump, more while the user travels, fewer of large planes. */
	@Test
	public void blocksOfTheSmallReader() throws Exception {
		assertEquals("4x8 8x8 16x2", blocks(1 << 20));
		assertEquals("2x8 4x8 8x2", blocks(32L << 20));
		assertEquals("1", blocks(300L << 20).substring(0, 1));
	}

	/** The blocks asked of the reader for a jump and 17 steps on, as if a plane had so many bytes. */
	private String blocks(long planeBytes) throws Exception {
		HeapFit.heapForTests = 1L << 50;
		path = HeldOpening.write(tmp.getRoot(), "ij", 1, 200, 60, 50);
		TiffImage tiff = TiffImage.open(path);
		List<Integer> set = Collections.synchronizedList(new ArrayList<Integer>());
		Opening.least = 1;
		Opening.showsForTests = i -> { };
		Opening o = Opening.begin(60, 50, 200, planeBytes, () -> new ParallelVirtualStack(tiff) {
			@Override
			public void setMaxBlockPlanes(int planes) {
				set.add(planes);
				super.setMaxBlockPlanes(planes);
			}
		});
		assertNotNull(o);
		assertTrue(o.open(() -> {
			ImagePlus imp = Opening.image("blocks", o.stack);
			set.clear();
			return imp;
		}, () -> {
			for (int n = 22; n < 40; n++) o.stack.getPixels(n);
			return tiff.read(0, 200);
		}, "blocks"));
		StringBuilder runs = new StringBuilder();
		for (int i = 0, j; i < set.size(); i = j) {
			for (j = i; j < set.size() && set.get(j).equals(set.get(i)); j++) { }
			runs.append(i == 0 ? "" : " ").append(set.get(i)).append(j - i == 1 ? "" : "x" + (j - i));
		}
		return runs.toString();
	}

	// --- The ends ---

	@Test
	public void closedWhileRead() throws Exception {
		HeldOpening o = held();
		Future<?> command = later(() -> sum(new Duplicator().run(o.imp)));
		assertEquals(WAITS, within(command, 300));
		o.close();
		assertEquals("ends as a cancelled command", CANCELLED, within(command, 3000));
		assertSame("no error is shown", o.imp, o.go());
	}

	@Test
	public void theFileCannotBeRead() throws Exception {
		RuntimeException error = new RuntimeException("plane 5000 cannot be read");
		HeldOpening o = new HeldOpening(path, error, false);
		Future<?> command = later(() -> sum(new Duplicator().run(o.imp)));
		assertEquals(WAITS, within(command, 300));
		assertSame("the opening thread's, which shows it", error, o.go());
		assertEquals(CANCELLED, within(command, 3000));
		assertEquals("nothing is claimed any more", 0, HeapFit.claimed());
	}

	/** The heap runs short after all: the image goes on as the virtual stack it is without this. */
	@Test
	public void turnsVirtual() throws Exception {
		for (String kind : new String[] { "ij", "zarr" }) {
			for (int channels : new int[] { 1, 3 }) {
				path = HeldOpening.write(tmp.getRoot(), kind, channels, 60, 60, 50);
				String expected = sum(today(path));
				HeldOpening o = new HeldOpening(path, new HeapFit.DoesNotFit("held"), false);
				o.imp.setDisplayRange(20, 200);
				Future<?> command = later(() -> sum(new Duplicator().run(o.imp)));
				assertEquals(WAITS, within(command, 300));
				o.go();
				HeldOpening.settle();
				assertSame(raw(o.imp), o.imp.getStack());
				assertEquals(expected, within(command, 20000));
				HeldOpening.settle();
				assertTrue(raw(o.imp) instanceof ParallelVirtualStack);
				assertEquals(200, o.imp.getDisplayRangeMax(), 0);
				assertEquals(24, within(later(() -> {
					o.imp.setSlice(25);
					return id(o.imp.getProcessor());
				}), 5000));
				assertEquals(0, HeapFit.claimed());
				o.close();
			}
		}
	}

	/** ... with its contrast at every moment: a command that asks for the display range just then (Duplicate begins so) finds the user's, not the plane's own, which it could even put back in its place. */
	@Test
	public void turnsVirtualWithItsRangeUnderACommand() throws Exception {
		path = HeldOpening.write(tmp.getRoot(), "ij", 1, 6, 60, 50);
		Opening.least = 1;
		Opening.showsForTests = i -> { };
		TiffImage tiff = TiffImage.open(path);
		ImagePlus[] imp = { null };
		List<Object> seen = new ArrayList<Object>();
		Opening o = Opening.begin(60, 50, 6, 6000, () -> new ParallelVirtualStack(tiff) {
			// (ImageJ's setStack comes here when the image has the new processor)
			@Override
			public void setPixels(Object pixels, int n) {
				seen.add(within(later(() -> imp[0].getDisplayRangeMin() + " to " + imp[0].getDisplayRangeMax()), 5000));
			}
		});
		assertTrue(o.open(() -> {
			imp[0] = Opening.image("range", o.stack);
			imp[0].setDisplayRange(20, 200);
			return imp[0];
		}, () -> {
			throw new HeapFit.DoesNotFit("held");
		}, "range"));
		HeldOpening.settle();
		assertTrue(raw(imp[0]) instanceof ParallelVirtualStack);
		assertEquals("[20.0 to 200.0]", seen.toString());
		assertEquals(200, imp[0].getDisplayRangeMax(), 0);
		imp[0].flush();
	}

	/** ... with the lookup table and the contrast set meanwhile, at every slice. */
	@Test
	public void turnsVirtualWithItsLut() throws Exception {
		for (boolean inverted : new boolean[] { false, true }) {
			HeldOpening o = new HeldOpening(path, new HeapFit.DoesNotFit("held"), false);
			if (inverted) o.imp.getProcessor().invertLut();
			else o.imp.setLut(LUT.createLutFromColor(Color.red));
			o.imp.setDisplayRange(100, 200);
			String set = look(o.imp);
			o.go();
			HeldOpening.settle();
			assertTrue(raw(o.imp) instanceof ParallelVirtualStack);
			assertEquals(set, look(o.imp));
			o.imp.setSlice(20);
			assertEquals(set, look(o.imp));
			o.close();
		}
	}

	private static String look(ImagePlus imp) {
		return Arrays.hashCode(imp.getProcessor().getLut().getBytes()) + " " + imp.getDisplayRangeMin() + "-" + imp.getDisplayRangeMax();
	}

	/** ... with the selection and the overlay, and each channel's own contrast and color. */
	@Test
	public void turnsVirtualAsItLooks() throws Exception {
		path = HeldOpening.write(tmp.getRoot(), "zarr", 3, 60, 60, 50);
		HeldOpening o = new HeldOpening(path, new HeapFit.DoesNotFit("held"), false);
		ImagePlus imp = o.imp;
		assertTrue(imp.isComposite());
		for (int c = 1; c <= 3; c++) {
			imp.setPosition(c, 2, 1);
			((CompositeImage) imp).setChannelColorModel(LUT.createLutFromColor(new Color(80 * c, 10, 20)));
			imp.setDisplayRange(10 * c, 100 * c);
		}
		imp.setPosition(2, 4, 1);
		imp.setRoi(new Roi(5, 6, 20, 10));
		imp.setOverlay(new Overlay(new Roi(1, 2, 3, 4)));
		String set = looks(imp);
		o.go();
		HeldOpening.settle();
		assertTrue(raw(imp) instanceof ParallelVirtualStack);
		assertEquals(set, looks(imp));
		imp.setPosition(3, 5, 2);
		imp.setPosition(2, 4, 1);
		assertEquals(set, looks(imp));
		o.close();
	}

	private static String looks(ImagePlus imp) {
		StringBuilder b = new StringBuilder().append(imp.getCurrentSlice()).append(' ').append(imp.getRoi()).append(' ').append(imp.getOverlay().get(0)).append(' ').append(look(imp));
		for (LUT l : imp.getLuts()) b.append(' ').append(l.min).append('-').append(l.max).append(' ').append(Arrays.hashCode(l.getBytes()));
		return b.toString();
	}

	/** ... and the Log says why, and what becomes of planes that were changed. */
	@Test
	public void theLogOfAnImageThatTurnsVirtual() throws Exception {
		path = HeldOpening.write(tmp.getRoot(), "ij", 1, 200, 60, 50);
		HeldOpening o = new HeldOpening(path, new HeapFit.DoesNotFit("held"), false);
		o.imp.setSlice(3);
		o.imp.getProcessor().invert();
		PrintStream out = System.out;
		ByteArrayOutputStream log = new ByteArrayOutputStream();
		System.setOut(new PrintStream(log, true)); // (where IJ.log writes without ImageJ's window)
		try {
			o.go();
		}
		finally {
			System.setOut(out);
		}
		HeldOpening.settle();
		assertTrue(log.toString(), log.toString().startsWith("ij1.tif: opened as a virtual stack"));
		assertTrue(log.toString(), log.toString().contains("ran short"));
		assertTrue(log.toString(), log.toString().trim().endsWith("Changes to its pixels, those made before this too, are lost when the plane is read again"));
		for (int n = 200; n > 3; n--) o.imp.setSlice(n);
		o.imp.setSlice(3);
		assertEquals("they are", 2, id(o.imp.getProcessor()));
		o.close();
	}

	/** An image that cannot be shown before it is read is read, and shown then. */
	@Test
	public void shownOnceItIsRead() throws Exception {
		Opening.least = 1;
		Prefs.set(Opening.KEY, true);
		CountDownLatch tried = new CountDownLatch(1);
		List<Boolean> read = Collections.synchronizedList(new ArrayList<Boolean>());
		Opening.showsForTests = i -> {
			read.add(!Opening.isRead(i));
			tried.countDown();
			if (read.size() == 1) throw new OutOfMemoryError("no room for a window");
		};
		Opening.beforeRead = () -> {
			try {
				assertTrue(tried.await(20, TimeUnit.SECONDS));
				HeldOpening.settle();
			}
			catch (Exception e) {
				throw new RuntimeException(e);
			}
		};
		assertEquals(sum(today(path)), within(later(() -> sum(HeldOpening.open(path))), 20000));
		HeldOpening.settle();
		assertEquals("[false, true]", read.toString());
	}

	/** ... but not if a script has closed it meanwhile. */
	@Test
	public void closedBeforeItIsShown() throws Exception {
		path = HeldOpening.write(tmp.getRoot(), "ij", 3, 60, 60, 50);
		Opening.least = 1;
		Prefs.set(Opening.KEY, true);
		AtomicInteger shown = new AtomicInteger();
		CountDownLatch tried = new CountDownLatch(1), closed = new CountDownLatch(1);
		Opening.showsForTests = i -> {
			if (shown.incrementAndGet() > 1) return;
			tried.countDown();
			throw new OutOfMemoryError("no room for a window");
		};
		Opening.beforeRead = () -> {
			try {
				assertTrue(tried.await(20, TimeUnit.SECONDS));
				HeldOpening.settle();
				// (so that the second show comes after the script)
				java.awt.EventQueue.invokeLater(() -> {
					try {
						closed.await(20, TimeUnit.SECONDS);
					}
					catch (InterruptedException e) {
						throw new RuntimeException(e);
					}
				});
			}
			catch (Exception e) {
				throw new RuntimeException(e);
			}
		};
		assertEquals("closed", within(later(() -> {
			HeldOpening.open(path).flush();
			closed.countDown();
			return "closed";
		}), 20000));
		HeldOpening.settle();
		assertEquals(1, shown.get());
	}

	// --- What the user sees ---

	/** Once something has waited for a second the status line says so; then, or when the image is closed, no more. */
	@Test
	public void theWaitIsSaid() throws Exception {
		for (boolean closes : new boolean[] { false, true }) {
			HeldOpening o = held();
			Thread.sleep(1200);
			assertEquals("nothing waits", "Reading the test (381.5 MB)", o.says());
			Future<?> command = later(() -> sum(new Duplicator().run(o.imp)));
			assertEquals(WAITS, within(command, 300));
			assertEquals("not yet for long", "Reading the test (381.5 MB)", o.says());
			Thread.sleep(1000);
			String says = o.says();
			assertTrue(says, says.matches("Waiting for ij1\\.tif: \\d+ %"));
			assertEquals("ij1.tif", o.imp.getTitle());
			ProgressEstimator other = ProgressEstimator.begin("test2", 400_000_000L, 1, "Reading another");
			assertEquals("another file's read leaves it the line", null, HeldOpening.says(other));
			if (closes) o.close();
			else o.go();
			assertEquals(null, o.says());
			assertEquals("Reading another (381.5 MB)", HeldOpening.says(other));
			other.abort();
			if (closes) o.go();
			within(command, 5000);
			if (!closes) o.close();
		}
	}

	/** The window's checkbox: off at first, and for the next image. */
	@Test
	public void theCheckbox() {
		assertFalse(DragDropFrame.firstPlaneBox().isSelected());
		javax.swing.JCheckBox box = DragDropFrame.firstPlaneBox();
		assertNotNull(box.getToolTipText());
		box.doClick(0);
		assertTrue(Opening.isWanted());
		assertTrue(DragDropFrame.firstPlaneBox().isSelected());
		box.doClick(0);
		assertFalse(Opening.isWanted());
	}

	/** The plugin's save, begun while the image is read, says so when that read fails. */
	@Test
	public void theSaveOfAnImageThatCannotBeRead() throws Exception {
		File t = new File(tmp.getRoot(), "saved.tif");
		HeldOpening o = new HeldOpening(path, new RuntimeException("cannot be read"), false);
		Thread save = PWT.save(o.imp, t);
		save.join(300);
		assertTrue(save.isAlive());
		IJ.getErrorMessage(); // (which forgets it)
		o.go();
		save.join(5000);
		assertFalse(save.isAlive());
		assertFalse(t.exists());
		String said = IJ.getErrorMessage();
		assertTrue(said, said != null && said.contains("was not saved as saved.tif"));
	}

	// --- The file's read-ahead, and the heap ---

	/** The read of the first plane leaves the whole file's read-ahead running: that is for the whole read, which ends it. */
	@Test
	public void readAheadGoesOn() throws Exception {
		TiffReadAhead.minBytes = 0;
		TiffReadAhead.delayNanos = 0;
		TiffReadAhead.coldForTests = Boolean.TRUE;
		TiffReadAhead.availableForTests = 1L << 50;
		TiffReadAhead.pauseMillis = 200;
		try {
			path = HeldOpening.write(tmp.getRoot(), "ij", 1, 20, 1024, 1024);
			HeapFit.collect(); // (a file that does not fit beside what other tests left in the heap is not read ahead)
			HeldOpening o = held();
			within(later(() -> {
				o.imp.setSlice(12);
				return null;
			}), 5000);
			assertTrue("the read-ahead was ended by the first planes", readsAhead());
			o.go();
			assertFalse(readsAhead());
			o.close();
			// ... and any read ends it where no whole one follows
			HeapFit.collect();
			TiffImage tiff = TiffImage.open(path);
			for (int k = 0; !readsAhead() && k < 500; k++) Thread.sleep(2);
			assertTrue(readsAhead());
			tiff.read(0, 1);
			assertFalse(readsAhead());
		}
		finally {
			TiffReadAhead.minBytes = TiffReadAhead.MIN_BYTES;
			TiffReadAhead.delayNanos = TiffReadAhead.DELAY_NANOS;
			TiffReadAhead.coldForTests = null;
			TiffReadAhead.availableForTests = -1;
			TiffReadAhead.pauseMillis = 0;
		}
	}

	private static boolean readsAhead() {
		for (Thread t : Thread.getAllStackTraces().keySet())
			if (t.getName().startsWith(TiffReadAhead.THREAD_NAME)) return true;
		return false;
	}

	/** The planes shown early are claimed beside the image's, and it opens as without this where they do not fit. */
	@Test
	public void theHeapClaimed() throws Exception {
		long bytes = 60 * 50 * 2;
		HeldOpening o = held();
		long beside = HeapFit.claimed() + HeapFit.needed(4, bytes) - HeapFit.needed(PLANES, bytes);
		assertTrue(beside + " bytes beside", beside > 0 && beside <= HeapFit.eighth() + HeapFit.needed(4, bytes));
		assertEquals("an image being read is not counted twice", 0, HeapFit.heldBy(o.imp));
		o.go();
		assertEquals(0, HeapFit.claimed());
		assertTrue(HeapFit.heldBy(o.imp) > 0);
		o.close();

		// Room for the image, but not for those planes too
		int[] read = { 0 };
		Opening.beforeRead = () -> read[0]++;
		HeapFit.collect();
		long each = 1L << 20, planes = 1000;
		HeapFit.heapForTests = HeapFit.held() + HeapFit.tracked() + HeapFit.needed(planes, each) + HeapFit.headroom(planes, each) + (1 << 20);
		assertTrue(HeapFit.fits(planes, each));
		assertNull(Opening.begin(1024, 1024, planes, each, () -> null));
		assertEquals(0, HeapFit.claimed());
	}

	/** An image being read counts whole for a folder that may not fit, and is not waited for. */
	@Test
	public void anImageBeingReadExceeds() throws Exception {
		long bytes = 60 * 50 * 2;
		HeldOpening o = held();
		ij.macro.Interpreter.batchMode = true;
		ij.macro.Interpreter.addBatchModeImage(o.imp);
		try {
			assertTrue(Opening.isRead(o.imp));
			for (boolean whole : new boolean[] { false, true }) {
				if (whole) o.go();
				HeapFit.heapForTests = HeapFit.needed(PLANES, bytes) + HeapFit.needed(7, bytes);
				assertEquals(false, within(later(() -> HeapFit.exceeds(7, bytes)), 5000));
				HeapFit.heapForTests--;
				assertEquals(true, within(later(() -> HeapFit.exceeds(7, bytes)), 5000));
				HeapFit.heapForTests = -1;
			}
			assertFalse(Opening.isRead(o.imp));
		}
		finally {
			ij.macro.Interpreter.removeBatchModeImage(o.imp);
			ij.macro.Interpreter.batchMode = false;
		}
		o.close();
	}

	/** Of an image of few planes every one can be seen early, if the heap has room. */
	@Test
	public void fewPlanes() throws Exception {
		for (int[] n : new int[][] { { 1, 2 }, { 1, 5 }, { 1, 8 }, { 3, 12 }, { 9, 18 } }) {
			path = HeldOpening.write(tmp.getRoot(), "ij", n[0], n[1], 60, 50);
			HeldOpening o = held();
			for (int k = 1; k <= n[1]; k++) {
				int at = k;
				assertEquals(n[1] + " planes", at - 1, within(later(() -> {
					o.imp.setSlice(at);
					return id(o.imp.getProcessor());
				}), 5000));
			}
			o.go();
			o.close();
		}
	}

	/** An image whose stack cannot be asked for (a closed one, another plugin's) stops no other's opening. */
	@Test
	public void anImageThatThrows() {
		assertEquals(0, HeapFit.heldBy(new ImagePlus("", HeldOpening.made(3, 60, 50).getStack()) {
			@Override
			public ImageStack getStack() {
				throw new RuntimeException(Macro.MACRO_CANCELED);
			}
		}));
	}

	/** With room for nine planes of twelve beside the image's: every one can be seen while the read is held. */
	@Test
	public void noMoreRoom() throws Exception {
		TiffImage tiff = TiffImage.open(path);
		long each = 8L << 20;
		HeapFit.heapForTests = 8 * 9 * HeapFit.needed(1, each); // nine planes
		Opening.least = 1;
		AtomicInteger early = new AtomicInteger();
		Opening.beforePlane = early::incrementAndGet;
		Opening o = Opening.begin(60, 50, 12, each, () -> new ParallelVirtualStack(tiff));
		assertNotNull(o);
		Opening.showsForTests = i -> { };
		assertTrue(o.open(() -> Opening.image("full", o.stack), () -> {
			for (int n = 2; n <= 12; n++) assertEquals(n - 1, within(plane(o, n), 5000));
			return tiff.read(0, 12);
		}, "full"));
		assertEquals("read early", 12, early.get());
		for (int n = 1; n <= 12; n++) assertEquals(n - 1, within(plane(o, n), 5000));
	}

	/**
	 * Near the heap's end a step reads one plane, without asking for a
	 * collection, which it could wait seconds for: only once not even one
	 * plane can be allocated.
	 */
	@Test
	public void nearTheHeapsEnd() throws Exception {
		for (boolean full : new boolean[] { false, true }) {
			HeldOpening o = held();
			ImageStack s = ((Opening.Shown) o.imp).raw();
			AtomicInteger collections = new AtomicInteger();
			List<WeakReference<Object>> made = Collections.synchronizedList(new ArrayList<>());
			HeapFit.gcForTests = collections::incrementAndGet;
			HeapFit.roomForTests = 0;
			HeapFit.allocatedForTests = made;
			if (full) HeapFit.failAtForTests = 0;
			try {
				// (one jump: after another, or a step, a thread of its own would read ahead)
				assertEquals(8, (int) within(later(() -> (int) ((short[]) s.getPixels(9))[0]), 20000));
				assertEquals("collections: " + collections, full, collections.get() > 0);
				assertEquals("planes read", 1, made.size());
			}
			finally {
				HeapFit.gcForTests = null;
				HeapFit.roomForTests = -1;
				HeapFit.failAtForTests = -1;
				HeapFit.allocatedForTests = null;
			}
			o.go();
			for (int n = 1; n <= PLANES; n++) assertEquals(n - 1, id(o.imp.getStack().getProcessor(n)));
			o.close();
		}
	}

	/** Planes that find no room for a step, or a single one that cannot be allocated, do not stop another image's allocation, as others that run short do: the reserve stays. */
	@Test
	public void noRoomForAStepStopsNoOther() {
		HeapFit.planes(1, 100, byte[][]::new, i -> new byte[100]);
		Object reserve = HeapFit.reserveForTests();
		assertNotNull(reserve);
		for (int planes = 1; planes <= 2; planes++) {
			int n = planes;
			HeapFit.roomForTests = 0;
			if (n == 1) HeapFit.failAtForTests = 0;
			try {
				HeapFit.promptly(() -> HeapFit.planes(n, 100, byte[][]::new, i -> new byte[100]));
				fail("no room for " + n);
			}
			catch (HeapFit.DoesNotFit e) {
				assertSame(n + " planes", reserve, HeapFit.reserveForTests());
				assertFalse("the thread's later reads may collect", HeapFit.isPrompt());
			}
			finally {
				HeapFit.roomForTests = -1;
				HeapFit.failAtForTests = -1;
			}
		}
	}

	/** Nor does an image that is closed at the end of its allocation, when the planes left out are nobody's any more. */
	@Test
	public void closedAsItsPlanesAreCheckedStopsNoOther() {
		HeapFit.planes(1, 100, byte[][]::new, i -> new byte[100]);
		Object reserve = HeapFit.reserveForTests();
		assertNotNull(reserve);
		StopFlag[] stop = { null };
		AtomicInteger asked = new AtomicInteger();
		stop[0] = new StopFlag(new StopFlag.Taker() {
			@Override
			public void planes(Object[] planes, boolean allocated) { }

			@Override
			public boolean has(int i) {
				// (asked for the second time once every other plane is made)
				if (i != 2 || asked.incrementAndGet() == 1) return i == 2;
				stop[0].raise();
				return false;
			}
		});
		try {
			stop[0].during(() -> HeapFit.planes(4, 100, byte[][]::new, i -> new byte[100]));
			fail("it was closed");
		}
		catch (HeapFit.DoesNotFit e) {
			assertEquals(2, asked.get());
			assertSame(reserve, HeapFit.reserveForTests());
		}
	}

	/** Each plane is counted once in the heap, whoever read it, and whichever the user has seen, before the whole read's are allocated or after. */
	@Test
	public void eachPlaneCountedOnce() throws Exception {
		int planes = 200;
		path = HeldOpening.write(tmp.getRoot(), "ij", 1, planes, 60, 50);
		TiffImage tiff = TiffImage.open(path);
		Opening.least = 1;
		Opening.showsForTests = i -> { };
		Random random = new Random(1);
		// Every one from a first, and in the end jumps
		for (int[] way : new int[][] { { 1, 2 }, { 2, 2 }, { 4, 4 }, { 4, 1 }, { 8, 6 }, { 8, 1 }, { 16, 10 }, { 16, 1 }, { 0, 1 } }) for (boolean before : new boolean[] { true, false }) {
			String what = "every " + way[0] + " from " + way[1] + (before ? ", before" : ", after") + " the allocation";
			List<Object> seen = new ArrayList<Object>();
			long none = counted();
			Opening o = Opening.begin(60, 50, planes, 6000, () -> new ParallelVirtualStack(tiff));
			assertNotNull(o);
			long all = HeapFit.needed(planes, 6000);
			assertTrue(o.open(() -> Opening.image("counted", o.stack), () -> {
				// (less the first plane's block, which this thread has read)
				long claimed = HeapFit.claimed();
				assertTrue(what, claimed >= all);
				Callable<Object> drag = () -> {
					for (int n = way[1]; n <= planes; n += way[0] > 0 ? way[0] : 1 + random.nextInt(9)) seen.add(o.stack.getPixels(n));
					return null;
				};
				if (before) assertNull(within(later(drag), 20000));
				assertEquals(what + ": the claim is for them", 0, counted() - none);
				assertEquals(what, claimed, HeapFit.claimed());
				Object[] whole = HeapFit.planes(planes, 6000, short[][]::new, i -> new short[3000]);
				if (!before) assertNull(within(later(drag), 20000));
				assertEquals(what, all, counted() - none);
				assertEquals(what + ": the claim's rest", claimed - all, HeapFit.claimed());
				return whole;
			}, "counted"));
			assertTrue(seen.size() > 10);
			HeldOpening.settle();
		}
	}

	/** What is read for the steps counts where no claim is for it: of an image whose planes arrive, and of one that has turned virtual. */
	@Test
	public void theStepsPlanesCountWithoutAClaim() throws Exception {
		Object[] planes = planes();
		inTurn(o -> {
			counts(o);
			for (int n = 1; n <= PLANES; n++) o.arrive(n, planes[n - 1], null);
		});
		TiffImage tiff = TiffImage.open(path);
		Opening o = Opening.begin(60, 50, PLANES, 6000, () -> new ParallelVirtualStack(tiff));
		assertTrue(o.open(() -> Opening.image("virtual", o.stack), () -> {
			throw new HeapFit.DoesNotFit("test");
		}, "virtual"));
		counts(o);
		HeldOpening.settle();
	}

	private static void counts(Opening o) {
		long before = counted();
		Object[] plane = { null };
		assertNull(within(later(() -> {
			plane[0] = o.stack.getPixels(30);
			return null;
		}), 5000));
		assertTrue("plane 30 is counted", counted() - before >= HeapFit.needed(1, 6000));
		assertEquals(3000, ((short[]) plane[0]).length);
	}

	/** What HeapFit counts once nothing is being read ahead: planes are counted a moment, until those read for the window are taken off. */
	private static long counted() {
		long least = Long.MAX_VALUE;
		HeapFit.collect();
		for (int k = 0; k < 10; k++) {
			least = Math.min(least, HeapFit.tracked());
			LockSupport.parkNanos(5000000);
		}
		return least;
	}


	/** Plane n's first pixel, by a script. */
	private static Future<Integer> plane(Opening o, int n) {
		return later(() -> (int) ((short[]) o.stack.getPixels(n))[0]);
	}

	/** Two images opened at once count each other's heap. */
	@Test
	public void twoAtOnce() throws Exception {
		TiffImage tiff = TiffImage.open(path);
		long each = 8L << 20;
		HeapFit.collect();
		HeapFit.heapForTests = HeapFit.held() + HeapFit.tracked() + 80 * HeapFit.needed(1, each);
		Opening.least = 1;
		Opening.showsForTests = i -> { };
		Opening first = Opening.begin(60, 50, PLANES, each, () -> new ParallelVirtualStack(tiff));
		assertNotNull(first);
		assertTrue(first.open(() -> Opening.image("first", first.stack), () -> {
			assertNull("no room for a second", Opening.begin(60, 50, PLANES, each, () -> new ParallelVirtualStack(tiff)));
			Object[] planes = tiff.read(0, PLANES);
			assertNull("no room for a second", Opening.begin(60, 50, PLANES, each, () -> new ParallelVirtualStack(tiff)));
			return planes;
		}, "first"));
		assertEquals(0, HeapFit.claimed());
	}

	/**
	 * Planes seen before the whole read's are allocated, meanwhile, once they
	 * are, and between two parts of the read: each is there once, never the
	 * whole read's too, and none is missing; the whole read's first stays. What
	 * a script changes in one stays.
	 */
	@Test
	public void eachPlaneOnce() throws Exception {
		TiffImage tiff = TiffImage.open(path);
		ParallelReadNative r = new ParallelReadNative();
		Opening.least = 1;
		Opening.showsForTests = i -> { };
		Opening o = Opening.begin(60, 50, PLANES, 6000, () -> new ParallelVirtualStack(tiff));
		assertNotNull(o);
		AtomicInteger made = new AtomicInteger();
		short[][][] whole = { null };
		assertTrue(o.open(() -> Opening.image("once", o.stack), () -> {
			steps(o, 2, 7);
			// While about the 18th plane is made, the 8th to 28th are seen, so that one too
			// (the small reader's planes come here as well, from other threads)
			HeapFit.allocatedForTests = new ArrayList<WeakReference<Object>>() {
				private static final long serialVersionUID = 1L;

				@Override
				public boolean add(WeakReference<Object> plane) {
					if (made.incrementAndGet() == 12) steps(o, 8, 28);
					return true;
				}
			};
			try {
				whole[0] = HeapFit.shortPlanes(PLANES, 3000);
			}
			finally {
				HeapFit.allocatedForTests = null;
			}
			once(o, whole[0], 28);
			steps(o, 29, 30);
			once(o, whole[0], 30);
			r.parallelReadTiffUINT16(path, r.getTiffInfo(path), 0, 30, Arrays.copyOf(whole[0], 30));
			steps(o, 31, 34);
			once(o, whole[0], 34);
			for (int n : new int[] { 3, 9, 20, 33 }) ((short[]) o.stack.getPixels(n))[5] = -7;
			r.parallelReadTiffUINT16(path, r.getTiffInfo(path), 30, PLANES, Arrays.copyOfRange(whole[0], 30, PLANES));
			once(o, whole[0], 34);
			return whole[0];
		}, "once"));
		ImageStack expected = today(path).getStack();
		for (int n : new int[] { 3, 9, 20, 33 }) ((short[]) expected.getPixels(n))[5] = -7;
		for (int n = 1; n <= PLANES; n++) {
			Object p = o.stack.getPixels(n);
			assertTrue("plane " + n, Arrays.equals((short[]) expected.getPixels(n), (short[]) p));
			if (n > 34) assertSame("the whole read's", whole[0][n - 1], p);
			else if (n > 1) assertNull("plane " + n + " twice", whole[0][n - 1]);
		}
	}

	private static void steps(Opening o, int first, int last) {
		for (int n = first; n <= last; n++) assertEquals(n - 1, within(plane(o, n), 5000));
	}

	/** Planes up to seen are the stack's, the first beside the whole read's own, by which HeapFit knows the allocation; the others only the whole read's. */
	private static void once(Opening o, Object[] whole, int seen) {
		assertNotNull("the whole read's first plane", whole[0]);
		for (int n = 2; n <= PLANES; n++) {
			assertEquals("plane " + n, n <= seen, o.leavesOut(n - 1));
			assertEquals("plane " + n + " of the whole read's", n <= seen, whole[n - 1] == null);
		}
	}

	/** Who holds the opening's lock never sees a plane in both places or in none. */
	@Test
	public void inOnePlaceAtAnyTime() throws Exception {
		int planes = 3000;
		TiffImage tiff = TiffImage.open(HeldOpening.write(tmp.newFolder(), "ij", 1, planes, 8, 8));
		Opening.least = 1;
		Opening.showsForTests = i -> { };
		Opening o = Opening.begin(8, 8, planes, 128, () -> new ParallelVirtualStack(tiff));
		assertNotNull(o);
		AtomicInteger at = new AtomicInteger(2), wrong = new AtomicInteger();
		assertTrue(o.open(() -> Opening.image("places", o.stack), () -> {
			Object[] whole = tiff.read(0, planes);
			List<Future<?>> look = new ArrayList<Future<?>>();
			for (int k = 0; k < 2; k++) look.add(later(() -> {
				for (int n; (n = at.get()) <= planes;)
					synchronized (o) {
						if (o.leavesOut(n - 1) != (whole[n - 1] == null)) wrong.incrementAndGet();
					}
				return null;
			}));
			while (at.get() <= planes) {
				o.stack.getPixels(at.get());
				at.incrementAndGet();
			}
			for (Future<?> l : look) assertNull(within(l, 5000));
			return whole;
		}, "places"));
		assertEquals(0, wrong.get());
	}

	// --- Planes that arrive one after another ---

	/** Opens the test's file so, for load, which has no more than this opening. */
	private Opening inTurn(Consumer<Opening> load) {
		TiffImage tiff = TiffImage.open(path);
		Opening.least = 1;
		CountDownLatch shown = new CountDownLatch(1);
		Opening.showsForTests = i -> {
			arriving = i;
			shown.countDown();
		};
		Opening o = Opening.beginInTurn(60, 50, PLANES, 6000, () -> new ParallelVirtualStack(tiff));
		assertNotNull(o);
		assertEquals("each file claims its own heap", 0, HeapFit.claimed());
		assertTrue(o.openInTurn(() -> Opening.image("folder", o.stack), () -> {
			OpeningWindowTest.InWindows.await(shown);
			load.accept(o);
		}, "folder"));
		assertEquals("nothing is claimed any more", 0, HeapFit.claimed());
		return o;
	}

	private volatile ImagePlus arriving;

	/** New arrays of the file's planes. */
	private Object[] planes() {
		return today(path).getStack().getImageArray();
	}

	/** In any order, while the user steps and changes pixels: a plane stays what it was when he saw it first, and a command gets the image once all have come. */
	@Test
	public void planesArriveInAnyOrder() throws Exception {
		Object[] planes = planes(), expected = planes();
		List<Integer> order = new ArrayList<Integer>();
		for (int n = 1; n <= PLANES; n++) order.add(n);
		Collections.shuffle(order, new Random(3));
		int seen = order.get(30), changed = order.get(5);
		Future<?>[] command = { null };
		Opening o = inTurn(p -> {
			assertEquals(seen - 1, within(plane(p, seen), 5000));
			((short[]) p.stack.getPixels(seen))[7] = -7;
			// (a file with as many planes as the folder: none of its own is left out)
			assertFalse(Arrays.asList(HeapFit.shortPlanes(PLANES, 3000)).contains(null));
			command[0] = later(() -> sum(new Duplicator().run(arriving)));
			assertEquals(WAITS, within(command[0], 1200));
			for (int k = 0; k < PLANES; k++) {
				if (k % 10 == 0) assertEquals("Waiting for folder: " + 100 * k / PLANES + " %", p.at(0.99));
				p.arrive(order.get(k), planes[order.get(k) - 1], "label " + order.get(k));
				if (k == 5) ((short[]) p.stack.getPixels(changed))[8] = -8;
			}
			assertEquals("until the read is over", WAITS, within(command[0], 50));
		});
		((short[]) expected[seen - 1])[7] = -7;
		((short[]) expected[changed - 1])[8] = -8;
		for (int n = 1; n <= PLANES; n++) {
			Object p = o.stack.getPixels(n);
			assertTrue("plane " + n, Arrays.equals((short[]) expected[n - 1], (short[]) p));
			assertEquals("the one that arrived, " + n, n != seen && n != 1, planes[n - 1] == p);
			assertEquals("label " + n, o.stack.getSliceLabel(n));
		}
		assertEquals(sum(arriving), within(command[0], 5000));
	}

	/** The planes that arrive before the image is shown (those of a folder's first file) are its own: none is read for it. */
	@Test
	public void planesArriveBeforeTheImageIsMade() throws Exception {
		Object[] planes = planes();
		Opening.least = 1;
		Opening.showsForTests = i -> { };
		Opening.beforePlane = () -> fail("read");
		Opening o = Opening.beginInTurn(60, 50, PLANES, 6000, () -> new ParallelVirtualStack(TiffImage.open(path)));
		for (int n = 1; n <= 5; n++) o.arrive(n, planes[n - 1], null);
		assertTrue(o.openInTurn(() -> Opening.image("folder", o.stack), () -> {
			for (int n = 6; n <= PLANES; n++) o.arrive(n, planes[n - 1], null);
		}, "folder"));
		for (int n = 1; n <= PLANES; n++) assertSame(planes[n - 1], o.stack.getPixels(n));
	}

	/** The progress bar is the whole read's, not each file's; it ends when that fails too, and what a whole one took is learned. */
	@Test
	public void theProgressOfPlanesThatArrive() throws Exception {
		int planes = 200;
		path = HeldOpening.write(tmp.getRoot(), "ij", 1, planes, 60, 50);
		TiffImage tiff = TiffImage.open(path);
		String rate = "pfv.rate2.folder", before = Prefs.get(rate, null);
		Opening.least = 1;
		Opening.showsForTests = i -> { };
		try {
			for (boolean fails : new boolean[] { true, false }) {
				Prefs.set(rate, "1.0");
				Opening o = Opening.beginInTurn(60, 50, planes, 6000, () -> new ParallelVirtualStack(tiff));
				Object[] progress = { null };
				Field done = FailedStepTest.field(ProgressEstimator.class, "done");
				try {
					o.openInTurn(() -> Opening.image("folder", o.stack), () -> {
						try {
							progress[0] = FailedStepTest.field(Opening.class, "progress").get(o);
							assertFalse(done.getBoolean(progress[0]));
							assertTrue("a file's own shows nothing", done.getBoolean(ProgressEstimator.begin("a file", 1L << 20, 1, "Reading a file")));
							Thread.sleep(400);
						}
						catch (Exception e) {
							throw new AssertionError(e);
						}
						if (fails) throw new IllegalStateException("cannot be read");
						for (int n = 1; n <= planes; n++) o.arrive(n, new short[3000], null);
					}, "folder");
					assertFalse(fails);
				}
				catch (IllegalStateException e) {
					assertTrue(e.toString(), fails);
				}
				assertTrue("the bar has ended", done.getBoolean(progress[0]));
				assertEquals("learned", !fails, Prefs.get(rate, 1.0) != 1);
				HeldOpening.settle();
			}
		}
		finally {
			Prefs.set(rate, before);
		}
	}

	/** The heap runs short while others look at planes that have arrived: they find each plane, those that have gone again too. */
	@Test
	public void planesGoWhileTheyAreLookedAt() throws Exception {
		TiffImage tiff = TiffImage.open(path);
		Object[] planes = planes();
		Opening.least = 1;
		Opening.showsForTests = i -> { };
		for (int round = 0; round < 40; round++) {
			Opening o = Opening.beginInTurn(60, 50, PLANES, 6000, () -> new ParallelVirtualStack(tiff));
			AtomicBoolean over = new AtomicBoolean();
			CountDownLatch looked = new CountDownLatch(3);
			List<Future<?>> look = new ArrayList<Future<?>>();
			for (int t = 0; t < 3; t++) {
				int how = t;
				look.add(later(() -> {
					int last = 0;
					for (int n = 1; !over.get() || last++ < PLANES; n = n % PLANES + 1) {
						int is = how == 0 ? id(o.stack.getProcessor(n)) : (int) (how == 1 ? o.stack.getVoxels(0, 0, n - 1, 1, 1, 1, null) : o.stack.getVoxels(0, 0, n - 1, 1, 1, 1, null, 0))[0];
						assertEquals(n - 1, is);
						if (n == PLANES) looked.countDown();
					}
					return null;
				}));
			}
			assertTrue(o.openInTurn(() -> Opening.image("folder", o.stack), () -> {
				for (int n = 1; n <= PLANES; n++) o.arrive(n, planes[n - 1], null);
				OpeningWindowTest.InWindows.await(looked);
				throw new OutOfMemoryError("test");
			}, "folder"));
			over.set(true);
			for (Future<?> l : look) assertNull(within(l, 20000));
			HeldOpening.settle();
		}
	}

	/** From several threads, beside others that step and change what they see. */
	@Test
	public void planesArriveBesideSteps() throws Exception {
		for (int seed = 0; seed < 20; seed++) {
			Object[] planes = planes(), expected = planes();
			AtomicInteger next = new AtomicInteger();
			Random random = new Random(seed);
			List<Integer> order = new ArrayList<Integer>(), steps = new ArrayList<Integer>();
			for (int n = 1; n <= PLANES; n++) {
				order.add(n);
				if (random.nextInt(3) > 0) steps.add(n);
			}
			Collections.shuffle(order, random);
			Collections.shuffle(steps, random);
			Opening o = inTurn(p -> {
				List<Future<?>> all = new ArrayList<Future<?>>();
				all.add(later(() -> {
					for (int n : steps) ((short[]) p.stack.getPixels(n))[n] = (short) -n;
					return null;
				}));
				for (int t = 0; t < 3; t++) all.add(later(() -> {
					for (int k; (k = next.getAndIncrement()) < PLANES;) p.arrive(order.get(k), planes[order.get(k) - 1], null);
					return null;
				}));
				for (Future<?> f : all) assertNull(within(f, 20000));
			});
			for (int n : steps) ((short[]) expected[n - 1])[n] = (short) -n;
			for (int n = 1; n <= PLANES; n++)
				assertTrue("seed " + seed + ", plane " + n, Arrays.equals((short[]) expected[n - 1], (short[]) o.stack.getPixels(n)));
		}
	}

	/** A plane arrives under the opening's lock: a step could put its own there after arrive has looked, and the user's changes in that would be lost. */
	@Test
	public void planesArriveUnderTheLock() throws Exception {
		Object[] planes = planes();
		inTurn(p -> {
			Future<?> arrives;
			synchronized (p) {
				arrives = later(() -> {
					p.arrive(2, planes[1], null);
					return null;
				});
				assertEquals(WAITS, within(arrives, 300));
			}
			assertNull(within(arrives, 5000));
			for (int n = 3; n <= PLANES; n++) p.arrive(n, planes[n - 1], null);
		});
	}

	/** Closed meanwhile: what arrives then is turned away, and not kept. */
	@Test
	public void planesArriveAfterTheClose() throws Exception {
		Object[] planes = planes();
		String[] says = { null };
		Opening o = inTurn(p -> {
			for (int n = 1; n <= 10; n++) p.arrive(n, planes[n - 1], null);
			Future<?> command = later(() -> sum(new Duplicator().run(arriving)));
			assertEquals(WAITS, within(command, 100));
			arriving.changes = false;
			arriving.close();
			arriving.flush();
			assertEquals(CANCELLED, within(command, 5000));
			says[0] = String.valueOf(within(later(() -> {
				p.arrive(11, planes[10], "late");
				return "taken";
			}), 5000));
			p.arrive(12, planes[11], "late");
			fail("taken");
		});
		assertEquals(CANCELLED, says[0]);
		for (Object p : o.stack.getImageArray()) assertTrue(p != planes[10] && p != planes[11]);
	}

	/** The heap runs short: the planes that have arrived give their room back, and the image goes on as the virtual stack. */
	@Test
	public void planesArriveUntilTheHeapRunsShort() throws Exception {
		for (OutOfMemoryError e : new OutOfMemoryError[] { new HeapFit.DoesNotFit("test"), new OutOfMemoryError("test") }) {
			Object[] planes = planes();
			String expected = sum(today(path));
			Opening o = inTurn(p -> {
				for (int n = 1; n <= 20; n++) p.arrive(n, planes[n - 1], null);
				throw e;
			});
			for (Object p : o.stack.getImageArray()) assertNull(p);
			assertEquals(expected, within(later(() -> sum(new Duplicator().run(arriving))), 20000));
			HeldOpening.settle();
			assertTrue(raw(arriving) instanceof ParallelVirtualStack);
			assertEquals(expected, sum(arriving));
		}
	}

	/** A file that cannot be read, or one whose planes never came: the open fails, and who waited goes on. */
	@Test
	public void planesThatDoNotArrive() throws Exception {
		for (boolean fails : new boolean[] { true, false }) {
			Object[] planes = planes();
			Future<?>[] command = { null };
			try {
				inTurn(p -> {
					command[0] = later(() -> sum(new Duplicator().run(arriving)));
					for (int n = 1; n < PLANES; n++) p.arrive(n, planes[n - 1], null);
					if (fails) throw new IllegalStateException("cannot be read");
				});
				fail("opened");
			}
			catch (IllegalStateException e) {
				assertEquals(fails ? "cannot be read" : "Plane " + PLANES + " of folder was not read", e.getMessage());
			}
			assertEquals(CANCELLED, within(command[0], 5000));
			HeldOpening.settle();
		}
	}

	/** A plane that neither read has is never shown: the opening fails, and says so. */
	@Test
	public void aPlaneThatIsMissing() throws Exception {
		TiffImage tiff = TiffImage.open(path);
		Opening.least = 1;
		Opening.showsForTests = i -> { };
		Opening o = Opening.begin(60, 50, PLANES, 6000, () -> new ParallelVirtualStack(tiff));
		assertNotNull(o);
		Object said = null;
		try {
			o.open(() -> Opening.image("missing", o.stack), () -> {
				Object[] planes = tiff.read(0, PLANES);
				planes[20] = null;
				return planes;
			}, "missing");
		}
		catch (IllegalStateException e) {
			said = e.getMessage();
		}
		assertEquals("Plane 21 of missing was not read", said);
		assertEquals(CANCELLED, within(plane(o, 30), 5000));
		assertEquals(0, HeapFit.claimed());
	}

	/** In a JVM whose heap the image nearly fills: with planes shown early all the time it does not run dry. */
	@Test
	public void aSmallHeap() throws Exception {
		// (-Dpfv.testHeapMB=6144: 4.5 GB in 6 GB)
		int mb = Integer.getInteger("pfv.testHeapMB", 320), each = mb < 4096 ? 2 : 4;
		String file = HeldOpening.write(tmp.getRoot(), "ij", 1, (int) (mb * 0.7 / each), 1024, 500 * each);
		File out = tmp.newFile("small.txt");
		assertEquals(Collections.singletonList("complete, planes wrong 0, early true"),
			OpeningWindowTest.lines(out, 100, "-Djava.awt.headless=true", "-Xmx" + mb + "m", SmallHeap.class.getName(), file));
	}

	static final class SmallHeap {
		public static void main(String[] args) throws Exception {
			HeldOpening o = new HeldOpening(args[0], null, false);
			int n = o.imp.getStackSize(), wrong = 0;
			AtomicInteger early = new AtomicInteger();
			Opening.beforePlane = early::incrementAndGet;
			Future<?> hand = later(() -> {
				for (int k = 1; Opening.isRead(o.imp); k++) o.imp.setSlice(1 + k * 7 % n);
				return null;
			});
			Thread.sleep(1000);
			o.go();
			within(hand, 30000);
			ImageStack s = o.imp.getStack();
			for (int k = 1; k <= n; k++) if (id(s.getProcessor(k)) != k - 1) wrong++;
			System.out.println((s.isVirtual() ? "virtual" : "complete") + ", planes wrong " + wrong + ", early " + (early.get() > 4));
			System.exit(0);
		}
	}

	// --- Off, and for scripts ---

	/** Without the setting, below the size, and for scripts with it, nothing of this runs. */
	@Test
	public void asWithoutIt() throws Exception {
		AtomicInteger begun = new AtomicInteger();
		Opening.beforeRead = begun::incrementAndGet;
		Opening.least = 1;
		assertFalse("off by default", Opening.isWanted());
		Interpreter.batchMode = true; // (shown without a window)
		try {
			ImagePlus off = HeldOpening.open(path);
			Prefs.set(Opening.KEY, true);
			ImagePlus script = new PRT(path, true).getImp();
			ImagePlus early = HeldOpening.open(path);
			HeldOpening.settle();
			assertEquals("the check sees an opening", 1, begun.get());
			assertTrue(early instanceof Opening.Shown);
			Opening.least = 1L << 30;
			ImagePlus small = HeldOpening.open(path);
			assertEquals(1, begun.get());
			for (ImagePlus imp : new ImagePlus[] { off, script, small }) {
				assertSame(ImagePlus.class, imp.getClass());
				assertFalse(imp.getStack() instanceof Opening.Planes);
				assertEquals(sum(early), sum(imp));
				assertEquals(about(early), about(imp));
			}
			for (ImagePlus imp : new ImagePlus[] { off, script, small, early }) Interpreter.removeBatchModeImage(imp);
		}
		finally {
			Interpreter.batchMode = false;
		}
	}
}
