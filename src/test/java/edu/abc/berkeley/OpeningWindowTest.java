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

import java.awt.ActiveEvent;
import java.awt.Adjustable;
import java.awt.Button;
import java.awt.Color;
import java.awt.Component;
import java.awt.Container;
import java.awt.Dialog;
import java.awt.EventQueue;
import java.awt.Frame;
import java.awt.Graphics;
import java.awt.GraphicsEnvironment;
import java.awt.KeyboardFocusManager;
import java.awt.Rectangle;
import java.awt.Scrollbar;
import java.awt.TextField;
import java.awt.Toolkit;
import java.awt.Window;
import java.awt.event.ActionEvent;
import java.awt.event.ActionListener;
import java.awt.event.AdjustmentEvent;
import java.awt.event.AdjustmentListener;
import java.awt.event.InputEvent;
import java.awt.event.KeyEvent;
import java.awt.event.KeyListener;
import java.awt.event.MouseEvent;
import java.awt.event.MouseWheelEvent;
import java.awt.event.MouseWheelListener;
import java.awt.event.WindowEvent;
import java.io.File;
import java.io.RandomAccessFile;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import javax.swing.JLabel;
import javax.swing.JList;

import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import fiji.tool.AbstractTool;
import fiji.tool.SliceObserver;
import sc.fiji.timelapse.LOI_Interpolator_Tool;
import ij.CompositeImage;
import ij.Executer;
import ij.IJ;
import ij.ImageJ;
import ij.ImageListener;
import ij.ImagePlus;
import ij.ImageStack;
import ij.Menus;
import ij.Prefs;
import ij.WindowManager;
import ij.gui.GenericDialog;
import ij.gui.ImageWindow;
import ij.gui.MessageDialog;
import ij.gui.MultiLineLabel;
import ij.gui.Overlay;
import ij.gui.Roi;
import ij.gui.ScrollbarWithLabel;
import ij.gui.StackWindow;
import ij.io.FileSaver;
import ij.macro.Interpreter;
import ij.measure.ResultsTable;
import ij.plugin.Duplicator;
import ij.plugin.Orthogonal_Views;
import ij.plugin.OverlayCommands;
import ij.plugin.ParallelFolderOpener;
import ij.plugin.frame.ContrastAdjuster;
import ij.plugin.frame.RoiManager;
import ij.plugin.frame.SyncWindows;
import ij.process.ColorProcessor;
import ij.process.ImageProcessor;
import ij.process.LUT;
import ij.process.ShortProcessor;
import ij.text.TextPanel;
import ij.text.TextWindow;
import other.Plugin;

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
		// (a limit for a test that hangs: a Mac with 3 cores needs twice the 4 minutes of a Linux node)
		List<String> said = lines(tmp.newFile("windows.txt"), 1200, InWindows.class.getName(), tmp.getRoot().getPath(), found.getPath());
		System.out.println("OpeningWindowTest, its parts: " + said.stream().filter(l -> l.startsWith("begins: ") || l.endsWith(" s)")).collect(Collectors.joining(" ")));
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
				run("closed under a command, " + kind, hyper, InWindows::closedUnderACommand);
				if (kind.equals("zarr")) continue;
				run("steps as the read ends", hyper, InWindows::stepsAsTheReadEnds);
				run("the slider moves on, a hyperstack", hyper, InWindows::sliderMovesOn);
				run("the slider moves on", stack, InWindows::sliderMovesOn);
			}
			String deep = new File(dir, "deep.tif").getPath();
			ImagePlus imp = HeldOpening.made(120, 210, 131);
			imp.setDimensions(1, 60, 2);
			imp.setOpenAsHyperStack(true);
			new FileSaver(imp).saveAsTiffStack(deep);
			run("the wheel over a deep hyperstack", deep, InWindows::wheelOverHyperstack);
			run("a tick under a command", deep, InWindows::tickUnderACommand);
			run("the window's title", stack, InWindows::title);
			run("a wait on the event thread", stack, InWindows::waitOnTheEventThread);
			run("closing a changed image", stack, InWindows::savedOnClosing);
			run("a folder", dir.getPath(), InWindows::folder);
			run("a folder dropped", dir.getPath(), InWindows::folderDropped);
			run("composites dropped", dir.getPath(), InWindows::compositesDropped);
			run("composites dropped beside the adjuster", dir.getPath(), InWindows::compositesDroppedBesideTheAdjuster);
			run("the menu bar", null, InWindows::menuBar);
			run("shown in batch mode", stack, InWindows::batchMode);
			run("ways to a plane that is lost", dir.getPath(), InWindows::lostPlanes);
			run("the wheel over a damaged chunk and back", dir.getPath(), InWindows::lostChunk);
			run("a composite's other channel that is lost", dir.getPath(), InWindows::lostChannel);
			run("lost slices beside others", dir.getPath(), InWindows::lostBeside);
			run("the ROI Manager at a lost slice", dir.getPath(), InWindows::lostToTheRoiManager);
			run("buttons at a lost slice", dir.getPath(), InWindows::lostToButtons);
			run("measured where the window rests at a lost slice", dir.getPath(), InWindows::lostWhereItRests);
			run("Delete Slice beside a lost slice", dir.getPath(), InWindows::lostBesideTheDeleted);
			run("Add and Delete Slice that stay at a lost slice", dir.getPath(), InWindows::lostWhereItStays);
			run("a plugin's stack around one with a lost slice", dir.getPath(), InWindows::lostWithinAnother);
			run("every way to an empty slice and every reason that it stays one", dir.getPath(), InWindows::lostByEveryWay);
			run("Fiji's tools that follow a lost slice", dir.getPath(), InWindows::lostToFijisTools);
			run("plugins' listeners that read a lost slice", dir.getPath(), InWindows::lostToReaders);
			run("ImageJ's own window that follows a lost slice", dir.getPath(), InWindows::lostToImageJsListener);
			run("pictures from a lost first place", dir.getPath(), InWindows::lostFirstPlace);
			run("a lost slice without memory for an empty one", dir.getPath(), InWindows::lostWithoutMemory);
			run("a save beside the wheel", stack, InWindows::saveBesideTheWheel);
			// (the last: the two threads never let go of each other if one of these fails)
			run("the wheel beside a command", deep, InWindows::wheelBesideACommand);
			run("a save beside a command", null, InWindows::saveBesideACommand);
			run("the Log beside the list of windows", dir.getPath(), InWindows::logBesideTheWindowList);
			run("the wheel beside one who closes the Log", dir.getPath(), InWindows::wheelBesideTheLogsEnd);
			FOUND.add("done");
			Files.write(new File(args[1]).toPath(), FOUND, StandardCharsets.UTF_8);
			System.exit(0);
		}

		interface Part {
			void run() throws Exception;
		}

		private static void run(String what, String file, Part part) {
			path = file;
			// (where Java was, if it crashes)
			System.out.println("begins: " + what);
			long began = System.nanoTime();
			try {
				part.run();
			}
			catch (Throwable e) {
				FOUND.add(what + ": " + e + " at " + Arrays.toString(Arrays.copyOf(e.getStackTrace(), 6)));
			}
			Opening.beforePlane = null;
			System.out.println("(" + (System.nanoTime() - began) / 100_000_000 / 10.0 + " s)");
		}

		private static void check(String what, Object expected, Object found) {
			if (!Objects.equals(expected, found)) FOUND.add(what + ": expected " + expected + ", found " + found);
		}

		/** How often this is in ImageJ's Log. The plugin waits for a line a second at most and then goes on (see FolderPrefetch.logUnlocked): so as many as are expected are waited for, and then the others that may be on their way. */
		private static int linesOf(String text, int expected) throws Exception {
			Pattern p = Pattern.compile(text);
			FailedStepTest.until(() -> p.split(String.valueOf(IJ.getLog()), -1).length - 1 >= expected);
			linesCame();
			return p.split(String.valueOf(IJ.getLog()), -1).length - 1;
		}

		/** The lines that the plugin has for the Log by now are in it. */
		private static void linesCame() throws Exception {
			((ExecutorService) FailedStepTest.field(FolderPrefetch.class, "LOG").get(null)).submit(() -> { }).get(10, TimeUnit.SECONDS);
			settle();
		}

		private static void clearLog() throws Exception {
			linesCame();
			IJ.log("\\Clear");
		}

		private static void checkLines(String what, int expected, String text) throws Exception {
			int found = linesOf(text, expected);
			check(what + IJ.getLog(), expected, found);
		}

		private static void checkLog(String what, String text) throws Exception {
			boolean found = FailedStepTest.until(() -> String.valueOf(IJ.getLog()).contains(text));
			check(what + IJ.getLog(), true, found);
		}

		private static HeldOpening held() throws Exception {
			return new HeldOpening(path, null, true);
		}

		/** Composites dropped together are shown by the picture their reader drew, which is that of one opened alone, and are drawn anew as they change, and one changed as it is shown. */
		private static void compositesDropped() throws Exception {
			File dir = new File(path, "composites");
			dir.mkdir();
			List<File> files = new ArrayList<File>();
			for (int i = 0; i < 6; i++) {
				File f = new File(dir, "c" + i + (i % 2 == 0 ? ".tif" : ".zarr"));
				ImagePlus imp = HeldOpening.made(6, 300, 200);
				for (int n = 1; n <= 6; n++) for (int k = 0; k < 60000; k++) ((short[]) imp.getStack().getPixels(n))[k] = (short) (100 * i + k % 300 * n);
				imp.setDimensions(3, 2, 1);
				if (i % 2 == 0) new FileSaver(new CompositeImage(imp, IJ.COMPOSITE)).saveAsTiffStack(f.getPath());
				else ZarrFixture.writeV2(f, new long[] { 3, 2, 200, 300 }, new long[] { 3, 2, 200, 300 }, 'C', "{\"_ARRAY_DIMENSIONS\": [\"c\", \"z\", \"y\", \"x\"]}");
				files.add(f);
			}
			int before = WindowManager.getImageCount();
			Set<ImagePlus> changed = Collections.synchronizedSet(Collections.newSetFromMap(new IdentityHashMap<ImagePlus, Boolean>()));
			ImageListener changes = new ImageListener() {
				@Override
				public void imageOpened(ImagePlus i) { }

				@Override
				public void imageClosed(ImagePlus i) { }

				@Override
				public void imageUpdated(ImagePlus i) {
					// (told once the reader has drawn it)
					if (i.getTitle().equals("c4.tif") && i instanceof DrawnComposite && changed.add(i)) {
						i.setDisplayRange(0, 77);
						i.updateImage();
					}
				}
			};
			ImagePlus.addImageListener(changes);
			Dropped.open(files);
			check("composites opened", true, FailedStepTest.until(() -> WindowManager.getImageCount() == before + 6));
			settle();
			settle();
			for (File f : files) {
				ImagePlus imp = WindowManager.getImage(f.getName());
				ImagePlus alone = f.isDirectory() ? new PRZ(f.getPath(), false).getImp() : new PRT(f.getPath(), false).getImp();
				boolean set = f.getName().equals("c4.tif");
				check(f.getName() + ", drawn ahead", true, imp instanceof DrawnComposite && (set || ((DrawnComposite) imp).isUsed) && !(alone instanceof DrawnComposite));
				EventQueue.invokeAndWait(alone::show);
				if (set) EventQueue.invokeAndWait(() -> {
					alone.setDisplayRange(0, 77);
					alone.updateAndDraw();
				});
				for (String step : new String[] { "as shown", "the next slice", "another range", "one channel", "together again" }) {
					String[] drawn = new String[2];
					for (ImagePlus i : new ImagePlus[] { alone, imp }) EventQueue.invokeAndWait(() -> {
						if (step.equals("the next slice")) i.setPosition(2, 2, 1);
						else if (step.equals("another range")) i.setDisplayRange(50, 400);
						else if (step.equals("one channel")) i.setDisplayMode(IJ.COLOR);
						else if (step.equals("together again")) i.setDisplayMode(IJ.COMPOSITE);
						if (!step.equals("as shown")) i.updateAndDraw();
						drawn[i == alone ? 0 : 1] = i.getDisplayRangeMin() + " " + i.getDisplayRangeMax() + " " + Arrays.hashCode((int[]) i.flatten().getProcessor().getPixels());
					});
					check(f.getName() + ", " + step, drawn[0], drawn[1]);
				}
				check(f.getName() + ", its labels and dimensions", alone.isHyperStack() + Arrays.toString(alone.getDimensions()) + alone.getStack().getSliceLabel(1) + alone.getCalibration() + sum(alone),
					imp.isHyperStack() + Arrays.toString(imp.getDimensions()) + imp.getStack().getSliceLabel(1) + imp.getCalibration() + sum(imp));
				closed(alone);
				closed(imp);
			}
			ImagePlus.removeImageListener(changes);
			// Changed between the two, it is drawn as ImageJ draws it, and not as it was
			LUT gray = LUT.createLutFromColor(Color.white);
			for (String change : new String[] { "nothing", "a range", "a table", "active channels", "the projection" }) {
				int[] sums = new int[2], first = new int[2];
				for (int k = 0; k < 2; k++) {
					ImagePlus imp = HeldOpening.made(6, 300, 200);
					for (int n = 1; n <= 6; n++) for (int i = 0; i < 60000; i++) ((short[]) imp.getStack().getPixels(n))[i] = (short) (i % 300 * n);
					imp.setDimensions(3, 2, 1);
					CompositeImage composite = k == 1 ? new DrawnComposite(imp, IJ.COMPOSITE) : new CompositeImage(imp, IJ.COMPOSITE);
					// (what is summed up differs from the brightest only where the colors overlap)
					if (change.equals("the projection")) for (int c = 1; c <= 3; c++) composite.setChannelLut(gray, c);
					if (k == 1) ((DrawnComposite) composite).drawAhead();
					first[k] = Arrays.hashCode((int[]) new ColorProcessor(composite.getImage()).getPixels());
					if (change.equals("a range")) composite.getProcessor().setMinAndMax(0, 77);
					else if (change.equals("a table")) composite.setLuts(new LUT[] { gray, gray, gray });
					else if (change.equals("active channels")) composite.getActiveChannels()[1] = false;
					else if (change.equals("the projection")) composite.setProp("CompositeProjection", "Max");
					composite.show();
					sums[k] = Arrays.hashCode((int[]) new ColorProcessor(composite.getImage()).getPixels());
					if (k == 1) check("drawn ahead, then changed: " + change + ", its picture used", change.equals("nothing"), ((DrawnComposite) composite).isUsed);
					closed(composite);
				}
				check("drawn ahead, then changed: " + change, sums[0], sums[1]);
				check("the pictures before and after the change: " + change + ", the same", change.equals("nothing"), first[0] == sums[0]);
			}
			// A change of an image that is still to be drawn is told once it is
			AtomicInteger told = new AtomicInteger();
			ImagePlus made = HeldOpening.made(3, 300, 200);
			made.setDimensions(3, 1, 1);
			DrawnComposite composite = new DrawnComposite(made, IJ.COMPOSITE);
			ImageListener counts = new ImageListener() {
				@Override
				public void imageOpened(ImagePlus i) { }

				@Override
				public void imageClosed(ImagePlus i) { }

				@Override
				public void imageUpdated(ImagePlus i) {
					if (i == composite) told.incrementAndGet();
				}
			};
			ImagePlus.addImageListener(counts);
			composite.setTitle("another title");
			EventQueue.invokeAndWait(() -> {});
			check("changes told before it is drawn", 0, told.get());
			composite.drawAhead();
			EventQueue.invokeAndWait(() -> {});
			check("changes told once it is drawn", 1, told.get());
			ImagePlus.removeImageListener(counts);
		}

		/** Composites dropped while ImageJ's window for brightness and contrast is open leave the selection on the image that is open: their readers draw one after another. */
		private static void compositesDroppedBesideTheAdjuster() throws Exception {
			File dir = new File(path, "adjuster");
			dir.mkdir();
			List<File> files = new ArrayList<File>();
			for (int i = 0; i < 6; i++) {
				ImagePlus imp = HeldOpening.made(3, 300, 200);
				imp.setDimensions(3, 1, 1);
				files.add(new File(dir, "a" + i + ".tif"));
				new FileSaver(new CompositeImage(imp, IJ.COMPOSITE)).saveAsTiffStack(files.get(i).getPath());
			}
			AtomicInteger now = new AtomicInteger(), most = new AtomicInteger();
			// (the window's update takes the selection off the current image and puts it back)
			ImagePlus open = new ImagePlus("open", HeldOpening.made(1, 300, 200).getProcessor()) {
				@Override
				public void deleteRoi() {
					boolean reader = Thread.currentThread().getName().startsWith("PFV folder reader");
					if (reader) most.accumulateAndGet(now.incrementAndGet(), Math::max);
					super.deleteRoi();
					if (!reader) return;
					IJ.wait(200);
					now.decrementAndGet();
				}
			};
			ContrastAdjuster[] adjuster = new ContrastAdjuster[1];
			EventQueue.invokeAndWait(() -> {
				open.show();
				adjuster[0] = new ContrastAdjuster();
				adjuster[0].run("");
			});
			settle();
			EventQueue.invokeAndWait(() -> {
				WindowManager.setCurrentWindow(open.getWindow());
				open.setRoi(20, 30, 40, 50);
			});
			int before = WindowManager.getImageCount();
			CyclicBarrier both = new CyclicBarrier(2);
			System.setProperty(FolderPrefetch.READERS_PROPERTY, "3");
			FolderPrefetch.readsForTests = i -> {
				if (i < 2) try {
					both.await(20, TimeUnit.SECONDS);
				}
				catch (Exception e) {
					throw new RuntimeException(e);
				}
			};
			try {
				Dropped.open(files);
				check("composites opened beside the adjuster", true, FailedStepTest.until(() -> WindowManager.getImageCount() == before + 6));
				settle();
			}
			finally {
				FolderPrefetch.readsForTests = null;
				System.clearProperty(FolderPrefetch.READERS_PROPERTY);
			}
			check("readers that updated the adjuster at once", 1, most.get());
			check("the selection", "java.awt.Rectangle[x=20,y=30,width=40,height=50]", open.getRoi() == null ? null : open.getRoi().getBounds().toString());
			EventQueue.invokeAndWait(() -> adjuster[0].close());
			for (File f : files) closed(WindowManager.getImage(f.getName()));
			closed(open);
		}

		/** While a dropped file is awaited, and at the end, a Mac's window in front is given ImageJ's menu bar, but not beside a macro, nor where the user switched that off, as ImageJ has it, nor one that was closed. (Elsewhere ImageJ is told that this is a Mac; when it is given: DroppedTest.) */
		private static void menuBar() throws Exception {
			Field isMac = IJ.class.getDeclaredField("isMac"), macro = IJ.class.getDeclaredField("macroRunning");
			isMac.setAccessible(true);
			macro.setAccessible(true);
			boolean mac = isMac.getBoolean(null), usual = Prefs.setIJMenuBar;
			isMac.set(null, true);
			ImagePlus imp = HeldOpening.made(1, 300, 200);
			try {
				Prefs.setIJMenuBar = false;
				EventQueue.invokeAndWait(imp::show);
				settle();
				ImageWindow window = imp.getWindow();
				for (String how : new String[] { "off", "beside a macro", "on", "closed" }) {
					boolean closed = how.equals("closed");
					Prefs.setIJMenuBar = false;
					// (as the system does, whatever program is in front)
					Toolkit.getDefaultToolkit().getSystemEventQueue().postEvent(new WindowEvent(window, WindowEvent.WINDOW_ACTIVATED));
					EventQueue.invokeAndWait(() -> {
						check("the window in front, " + how, window, KeyboardFocusManager.getCurrentKeyboardFocusManager().getActiveWindow());
						IJ.getInstance().setMenuBar(Menus.getMenuBar());
						imp.setIJMenuBar(false);
						if (closed) imp.close();
						Prefs.setIJMenuBar = !how.equals("off");
						try {
							macro.set(null, how.equals("beside a macro"));
						}
						catch (IllegalAccessException e) {
							throw new RuntimeException(e);
						}
						Dropped.menuBar.accept(imp);
					});
					settle();
					check("the menu bar on it, " + how, how.equals("on"), window.getMenuBar() == Menus.getMenuBar());
					check("it gets it when it is used, " + how, true, imp.setIJMenuBar);
					check("ImageJ's setting, " + how, !how.equals("off"), Prefs.setIJMenuBar);
				}
			}
			finally {
				macro.set(null, false);
				isMac.set(null, mac);
				Prefs.setIJMenuBar = usual;
				if (imp.getWindow() != null) closed(imp);
			}
		}

		/** A folder's image, there with its first file, takes the range of all files as they are read, unless the user sets one, and is then drawn as one opened without this. */
		private static void folder() throws Exception {
			for (boolean cameras : new boolean[] { false, true }) for (boolean ranged : new boolean[] { false, true }) {
				String what = (cameras ? "cameras" : "files") + (ranged ? ", with a range: " : ": ");
				File dir = new File(path, "folder" + cameras + ranged);
				dir.mkdir();
				for (int i = 0; i < 12; i++) {
					ImagePlus imp = HeldOpening.made(3, 300, 200);
					for (int n = 1; n <= 3; n++) for (int k = 0; k < 60000; k++) ((short[]) imp.getStack().getPixels(n))[k] = (short) (3 * i + n - 1 + k % 300 * (1 + i * 7 % 12));
					new FileSaver(imp).saveAsTiffStack(new File(dir, cameras ? String.format("s_Cam%s_t%03d.tif", i % 2 == 0 ? "A" : "B", i / 2) : String.format("f%02d.tif", i)).getPath());
				}
				ImagePlus today = ParallelFolderOpener.open(dir.getPath(), null);
				EventQueue.invokeAndWait(today::show);
				String plain = titleOf(today);
				Prefs.set(Opening.KEY, true);
				Opening.least = 1;
				System.setProperty(FolderPrefetch.READERS_PROPERTY, "3");
				CountDownLatch there = new CountDownLatch(1), more = new CountDownLatch(1), all = new CountDownLatch(1);
				AtomicReference<ImagePlus> shown = new AtomicReference<ImagePlus>();
				Opening.showsForTests = i -> {
					i.show();
					shown.set(i);
					there.countDown();
				};
				FolderPrefetch.readsForTests = i -> {
					if (i >= 3) await(i < 9 ? more : all);
				};
				Future<?> opened = later(() -> String.valueOf(ParallelFolderOpener.dropped(dir.getPath(), null, null)));
				await(there);
				ImagePlus imp = shown.get();
				Thread.sleep(500);
				String first = titleOf(imp);
				check(what + "the title " + first, true, first.matches(Pattern.quote(plain) + " \\(loading (8|16|25) %\\)"));
				more.countDown();
				FailedStepTest.until(() -> titleOf(imp).endsWith("(loading 75 %)"));
				check(what + "the title then", plain + " (loading 75 %)", titleOf(imp));
				int[] at = imp.convertIndexToPosition(32);
				for (ImagePlus i : new ImagePlus[] { today, imp }) {
					check(what + "a step to a file not read yet", id(today.getStack().getProcessor(32)), within(later(() -> {
						i.setPosition(at[0], at[1], at[2]);
						return id(i.getProcessor());
					}), 5000));
					if (ranged) EventQueue.invokeAndWait(() -> {
						i.setDisplayRange(100, 900);
						i.updateAndDraw();
					});
				}
				all.countDown();
				check(what + "the end", "null", within(opened, 20000));
				settle();
				settle();
				check(what + "the title in the end", plain, titleOf(imp));
				for (int n : new int[] { 32, 1, 2, 35, 36 }) {
					String[] drawn = new String[2];
					for (ImagePlus i : new ImagePlus[] { today, imp }) {
						int[] to = today.convertIndexToPosition(n);
						EventQueue.invokeAndWait(() -> i.setPosition(to[0], to[1], to[2]));
						EventQueue.invokeAndWait(() -> {
							i.updateImage(); // (flatten draws the picture the window last painted, which may be of the slice before)
							drawn[i == today ? 0 : 1] = i.getDisplayRangeMin() + " " + i.getDisplayRangeMax() + " " + Arrays.hashCode((int[]) i.flatten().getProcessor().getPixels());
						});
					}
					check(what + "drawn, slice " + n, drawn[0], drawn[1]);
				}
				check(what + "the pixels", sum(today), sum(imp));
				FolderPrefetch.readsForTests = null;
				System.clearProperty(FolderPrefetch.READERS_PROPERTY);
				HeldOpening.asOutsideTests();
				closed(today);
				closed(imp);
			}
		}

		/** A folder dropped on the plugin's window, its dialog answered with OK, is shown while it is read if the user has set that. */
		private static void folderDropped() throws Exception {
			File dir = new File(path, "dropped");
			dir.mkdir();
			for (int i = 0; i < 6; i++) new FileSaver(HeldOpening.made(3, 300, 200)).saveAsTiffStack(new File(dir, "f" + i + ".tif").getPath());
			for (boolean wanted : new boolean[] { false, true }) {
				Prefs.set(Opening.KEY, wanted);
				Opening.least = 1;
				AtomicInteger early = new AtomicInteger();
				Opening.beforeRead = early::incrementAndGet;
				Dropped.open(Arrays.asList(dir));
				Dialog d = dialog(20000);
				if (!(d instanceof GenericDialog)) throw new IllegalStateException("no dialog of the folder's, but " + d);
				inItsLoop(() -> {
					Button ok = ((GenericDialog) d).getButtons()[0];
					((GenericDialog) d).actionPerformed(new ActionEvent(ok, ActionEvent.ACTION_PERFORMED, ok.getLabel()));
				});
				ImagePlus[] imp = { null };
				check("the folder is there, " + wanted, true, FailedStepTest.until(() -> (imp[0] = WindowManager.getImage("dropped")) != null && !Opening.isRead(imp[0])));
				check("shown while it was read, " + wanted, wanted ? 1 : 0, early.get());
				check("its planes, " + wanted, 18, imp[0].getStackSize());
				closed(imp[0]);
				HeldOpening.asOutsideTests();
			}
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
			if (d != null) inItsLoop(d::dispose);
			within(duplicate, 5000);
			Future<?> copy = later(() -> sum(new Duplicator().run(imp)));
			check("Duplicate", WAITS, within(copy, 300));
			check("the event thread is free", "free", onWindows(1000, () -> "free"));
			o.go();
			check("Duplicate's result", sum(today), within(copy, 10000));
			check("the command whose dialog was closed", null, within(duplicate, 10000));
			check("all planes", sum(today), sum(imp));
			o.close();
		}

		private static Dialog dialog(long ms) throws Exception {
			for (long end = System.currentTimeMillis() + ms; System.currentTimeMillis() < end; Thread.sleep(20))
				for (Window w : Window.getWindows())
					if (w instanceof Dialog && w.isShowing()) {
						// (macOS: it is closed next, and Java itself crashes, in its drawing thread, if a dialog of ImageJ's is closed as soon as it shows; also without the plugin)
						if (IJ.isMacOSX()) sleep(800);
						return (Dialog) w;
					}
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

		/** A command works on a composite whose window is closed, and then the heap runs short: the command goes on, and no error is shown. */
		private static void closedUnderACommand() throws Exception {
			HeldOpening o = new HeldOpening(path, new HeapFit.DoesNotFit("held"), true);
			CountDownLatch locked = new CountDownLatch(1);
			Future<?> command = later(() -> {
				o.imp.lockSilently();
				locked.countDown();
				try {
					return sum(o.imp);
				}
				finally {
					o.imp.unlock();
				}
			});
			await(locked);
			check("the command waits", WAITS, within(command, 200));
			later(() -> {
				o.imp.changes = false;
				o.imp.close();
				return null;
			});
			for (int k = 0; !o.imp.getWindow().isClosed() && k < 500; k++) sleep(10);
			o.go();
			check("the command", sum(today(path)), within(command, 10000));
			Dialog d = dialog(500);
			check("an error is shown", null, d == null ? null : d.getTitle());
			if (d != null) inItsLoop(d::dispose);
		}

		private static void closed(ImagePlus imp) throws Exception {
			EventQueue.invokeAndWait(() -> {
				imp.changes = false;
				imp.close();
			});
		}

		static void await(CountDownLatch latch) {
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

		/** A command on the event thread, which does not wait, makes the hyperstack smaller while a step to one of its last planes is under way. */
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
			check("the command", "made", onWindows(10000, () -> {
				o.imp.setStack(s, 3, 2, 2);
				return "made";
			}));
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

		private static boolean wheelGoes() {
			for (Thread t : Thread.getAllStackTraces().keySet()) if (t.getName().equals("PFV wheel")) return true;
			return false;
		}

		private static void wheelOverHyperstack() throws Exception {
			// Every tick counts, whether its plane is there by the next or not
			for (int ms : new int[] { 0, 20, 100 }) {
				HeldOpening o = held();
				check("shown as one", true, o.imp.isDisplayedHyperStack());
				slowPlanes(ms);
				for (int k = 0; k < 25; k++) {
					tick(o.imp, 1);
					Thread.sleep(10);
				}
				check("25 ticks over planes of " + ms + " ms", 25, reaches(o.imp, 26));
				check("where it is", "1 26 1", o.imp.getChannel() + " " + o.imp.getSlice() + " " + o.imp.getFrame());
				Opening.beforePlane = null;
				o.go();
				o.close();
			}

			// The wheel's thread sets the position to its older slice between the window's note of the new one and the step to it
			HeldOpening o = held();
			ImagePlus imp = o.imp;
			StackWindow[] between = { null };
			EventQueue.invokeAndWait(() -> between[0] = new StackWindow(imp) {
				@Override
				public void mouseWheelMoved(MouseWheelEvent e) {
					imp.updatePosition(1, 9, 1);
					imp.updatePosition(1, 7, 1);
					imp.setSlice(9);
				}
			});
			EventQueue.invokeAndWait(() -> ((Opening.Shown) imp).wheel(between[0], new MouseWheelEvent(between[0], MouseEvent.MOUSE_WHEEL, 0, 0, 1, 1, 0, false, MouseWheelEvent.WHEEL_UNIT_SCROLL, 1, 1)));
			check("the slice", 8, reaches(imp, 9));
			for (int k = 0; wheelGoes() && k < 500; k++) sleep(10);
			check("the position", 9, imp.getSlice());

			// The read ends in the middle of a tick: the step is still the wheel's thread's
			StackWindow[] ends = { null };
			EventQueue.invokeAndWait(() -> ends[0] = new StackWindow(imp) {
				@Override
				public void mouseWheelMoved(MouseWheelEvent e) {
					o.go();
					check("the read is over", false, Opening.isRead(imp));
					// (it has the image's lock before the window's, as commands do)
					check("the image's lock", true, Thread.holdsLock(imp));
					imp.setSlice(12);
				}
			});
			EventQueue.invokeAndWait(() -> ((Opening.Shown) imp).wheel(ends[0], new MouseWheelEvent(ends[0], MouseEvent.MOUSE_WHEEL, 0, 0, 1, 1, 0, false, MouseWheelEvent.WHEEL_UNIT_SCROLL, 1, 1)));
			check("the slice", 11, reaches(imp, 12));
			o.close();
		}

		/** A tick's plane comes when the image is read and a command begins: the tick first, or not at all if the command could not wait. */
		private static void tickUnderACommand() throws Exception {
			for (boolean onEventThread : new boolean[] { false, true }) {
				HeldOpening o = held();
				ImagePlus imp = o.imp;
				CountDownLatch asked = new CountDownLatch(1), free = new CountDownLatch(1);
				Opening.beforePlane = () -> {
					asked.countDown();
					await(free);
				};
				tick(imp, 1);
				await(asked);
				o.go();
				Callable<Object> locks = () -> {
					if (onEventThread) imp.lock();
					String at = imp.getChannel() + " " + imp.getSlice() + " " + imp.getFrame() + " at " + imp.getCurrentSlice();
					if (!onEventThread) imp.lock();
					return at;
				};
				Future<?> command = later(() -> onEventThread ? onWindows(5000, locks) : locks.call());
				if (!onEventThread) check("the command waits for the tick", WAITS, within(command, 200));
				String at = onEventThread ? "1 1 1 at 1" : "1 2 1 at 2";
				if (onEventThread) check("the command", at, within(command, 5000));
				free.countDown();
				check("the command", at, within(command, 5000));
				for (int k = 0; wheelGoes() && k < 500; k++) sleep(10);
				check("under the command", at, imp.getChannel() + " " + imp.getSlice() + " " + imp.getFrame() + " at " + imp.getCurrentSlice());
				check("its plane", onEventThread ? 0 : 1, id(imp.getProcessor()));
				tick(imp, 1);
				settle();
				check("a tick over the locked image", at, imp.getChannel() + " " + imp.getSlice() + " " + imp.getFrame() + " at " + imp.getCurrentSlice());
				if (onEventThread) onWindows(5000, () -> {
					imp.unlock();
					return null;
				});
				else imp.unlock();
				Opening.beforePlane = null;
				for (int k = 0; wheelGoes() && k < 500; k++) sleep(10);
				tick(imp, 1);
				settle();
				for (int k = 0; wheelGoes() && k < 500; k++) sleep(10);
				check("the next tick", 3, imp.getCurrentSlice());
				o.close();
			}
			// The command comes between ImageJ's look whether the image is locked and the step
			HeldOpening o = held();
			ImagePlus imp = o.imp;
			Future<?>[] locked = { null };
			StackWindow[] between = { null };
			EventQueue.invokeAndWait(() -> between[0] = new StackWindow(imp) {
				@Override
				public void mouseWheelMoved(MouseWheelEvent e) {
					locked[0] = later(() -> imp.lock());
					// (the event thread has the image's lock: the command waits, and then for the tick)
					check("the command waits", WAITS, within(locked[0], 200));
					setPosition(1, 9, 1); // (notes the position, and then makes the step)
				}
			});
			EventQueue.invokeAndWait(() -> ((Opening.Shown) imp).wheel(between[0], new MouseWheelEvent(between[0], MouseEvent.MOUSE_WHEEL, 0, 0, 1, 1, 0, false, MouseWheelEvent.WHEEL_UNIT_SCROLL, 1, 1)));
			for (int k = 0; wheelGoes() && k < 500; k++) sleep(10);
			check("a hyperstack", true, imp.isDisplayedHyperStack());
			check("the command", true, within(locked[0], 5000));
			String at = imp.getChannel() + " " + imp.getSlice() + " " + imp.getFrame() + " at " + imp.getCurrentSlice();
			check("a tick and a command: " + at, true, at.equals("1 1 1 at 1") || at.equals("1 9 1 at 9"));
			imp.unlock();
			o.go();
			o.close();
			// A script's step waits for the command, and the window is closed
			HeldOpening p = held();
			CountDownLatch asked = new CountDownLatch(1), free = new CountDownLatch(1);
			Opening.beforePlane = () -> {
				asked.countDown();
				await(free);
			};
			Future<?> step = later(() -> {
				p.imp.setPosition(1, 9, 1);
				return "over";
			});
			await(asked);
			onWindows(5000, () -> p.imp.lock());
			free.countDown();
			check("the step waits for the command", WAITS, within(step, 200));
			closed(p.imp);
			check("the step of a closed image", "over", within(step, 5000));
			check("the command that goes on with it", "1 1 1 at 1, plane 0", standsAt(p.imp));
			Opening.beforePlane = null;
			p.imp.unlock();
			p.go();
		}

		/** Position, slice and plane. */
		private static String standsAt(ImagePlus imp) {
			return imp.getChannel() + " " + imp.getSlice() + " " + imp.getFrame() + " at " + imp.getCurrentSlice() + ", plane " + id(imp.getProcessor());
		}

		/** A step to channel 1, slice 9, by a script or the slider. */
		private static Future<?> step(ImagePlus imp, boolean slider) throws Exception {
			if (slider) slide(imp, 9);
			return slider ? null : later(() -> {
				imp.setPosition(1, 9, 1);
				return "over";
			});
		}

		/** The slider for the slices is moved. */
		private static void slide(ImagePlus imp, int to) throws Exception {
			StackWindow w = (StackWindow) imp.getWindow();
			EventQueue.invokeAndWait(() -> {
				slider(w).setValue(to);
				w.adjustmentValueChanged(new AdjustmentEvent(slider(w), 0, AdjustmentEvent.TRACK, to));
			});
		}

		private static Adjustable slider(StackWindow w) {
			return (Adjustable) in(StackWindow.class, w, "zSelector");
		}

		private static Object in(Class<?> c, Object o, String field) {
			try {
				Field f = c.getDeclaredField(field);
				f.setAccessible(true);
				return f.get(o);
			}
			catch (ReflectiveOperationException e) {
				throw new RuntimeException(e);
			}
		}

		/** What the slider says before its thread waits for it is lost, in ImageJ alone too. */
		private static Thread sliderListens(ImagePlus imp) {
			Thread t = (Thread) in(StackWindow.class, imp.getWindow(), "thread");
			for (int k = 0; t.getState() != Thread.State.WAITING && k < 2000; k++) sleep(5);
			check("the slider's thread", Thread.State.WAITING, t.getState());
			return t;
		}

		/** Whether the image has let go of what read it, as it does at the read's end. */
		private static void letsGo(String what, ImagePlus imp) {
			for (int k = 0; in(Opening.Steps.class, in(imp.getClass(), imp, "steps"), "opening") != null && k < 500; k++) sleep(10);
			check(what + ", what read it", null, in(Opening.Steps.class, in(imp.getClass(), imp, "steps"), "opening"));
		}

		private static void getsTo(ImagePlus imp, int n) throws Exception {
			for (int k = 0; imp.getCurrentSlice() != n && k < 500; k++) sleep(10);
			settle();
		}

		/** The slider is moved on while a step to where it was takes its time, and rests there: so does the image. */
		private static void sliderMovesOn() throws Exception {
			HeldOpening o = held();
			ImagePlus imp = o.imp;
			int channels = imp.getNChannels();
			String what = "the slider, " + channels + " channels";
			Thread sliders = sliderListens(imp);
			List<String> interrupted = Collections.synchronizedList(new ArrayList<String>());
			ImageListener listener = new ImageListener() {
				@Override
				public void imageOpened(ImagePlus i) { }

				@Override
				public void imageClosed(ImagePlus i) { }

				@Override
				public void imageUpdated(ImagePlus i) {
					if (Thread.currentThread() == sliders && sliders.isInterrupted()) interrupted.add("a listener");
				}
			};
			ImagePlus.addImageListener(listener);
			Semaphore asked = new Semaphore(0), free = new Semaphore(0);
			Opening.beforePlane = () -> {
				if (!Thread.currentThread().getName().equals("PFV wheel")) return;
				if (Thread.currentThread().isInterrupted()) interrupted.add("a read");
				asked.release();
				free.acquireUninterruptibly();
			};
			// Moved on twice in the first step, and once more in the next
			slide(imp, 3);
			check(what + ", the first step", true, asked.tryAcquire(20, TimeUnit.SECONDS));
			slide(imp, 5);
			slide(imp, 7);
			free.release();
			check(what + ", the next step", true, asked.tryAcquire(20, TimeUnit.SECONDS));
			slide(imp, 8);
			free.release(1000);
			int n = 7 * channels + 1;
			getsTo(imp, n);
			check(what, "1 8 1 at " + n + ", plane " + (n - 1), standsAt(imp));
			check(what + ", it stands at", 8, slider((StackWindow) imp.getWindow()).getValue());
			sliderListens(imp);
			check(what + ", the interrupt is gone", false, sliders.isInterrupted());
			// One movement, with nothing after it
			slide(imp, 4);
			getsTo(imp, 3 * channels + 1);
			check(what + ", moved again", 3 * channels + 1, imp.getCurrentSlice());
			sliderListens(imp);
			check(what + ", interrupted in", "[]", interrupted.toString());
			ImagePlus.removeImageListener(listener);

			CountDownLatch reads = new CountDownLatch(1), goes = new CountDownLatch(1);
			Opening.beforePlane = () -> {
				reads.countDown();
				await(goes);
			};
			String stood = standsAt(imp);
			if (channels == 1) {
				// The window is closed under a command while a step of the slider waits
				slide(imp, 30);
				check(what + ", the last step", true, reads.await(20, TimeUnit.SECONDS));
				onWindows(5000, () -> imp.lock());
				goes.countDown();
				Thread.sleep(200);
				closed(imp);
				sliders.join(5000);
				check("the slider's thread of a closed window lives", false, sliders.isAlive());
				check(what + ", closed", stood, standsAt(imp));
				imp.unlock();
				o.go();
			}
			else {
				// A command takes the window away while a script's step waits
				Future<?> step = step(imp, false);
				check(what + ", the last step", true, reads.await(20, TimeUnit.SECONDS));
				onWindows(5000, () -> imp.lock());
				goes.countDown();
				check("a step that waits", WAITS, within(step, 200));
				onWindows(5000, () -> {
					imp.changes = false;
					imp.hide();
					return null;
				});
				imp.unlock();
				check("the step of an image without a window", "over", within(step, 5000));
				settle();
				check("without a window", "1 9 1 at 25, plane 24", standsAt(imp));
				o.go();
				letsGo("without a window", imp);
				o.close();
			}
		}

		/** Position and slice of a hyperstack stay together, however its read ends and wherever a step is by then. */
		private static void stepsAsTheReadEnds() throws Exception {
			byte[] file = Files.readAllBytes(new File(path).toPath());
			String start = "1 1 1 at 1, plane 0";
			// (not each with each: every one opens a window)
			for (String what : new String[] { "a script's step refused, read", "a script's step waiting, read", "the slider's step waiting, read", "the slider's step under way, read",
				"a script's step waiting, virtual", "the slider's step refused, virtual", "a script's step waiting, failed", "the slider's step refused, failed" }) {
				boolean failed = what.endsWith("failed"), locked = !what.contains("under way"), waits = what.contains("waiting");
				Throwable fails = failed ? new RuntimeException("cannot be read") : what.endsWith("virtual") ? new HeapFit.DoesNotFit("held") : null;
				HeldOpening o = new HeldOpening(path, fails, true);
				ImagePlus imp = o.imp;
				sliderListens(imp);
				CountDownLatch asked = new CountDownLatch(1), free = new CountDownLatch(1);
				Opening.beforePlane = () -> {
					asked.countDown();
					await(free);
				};
				Future<?> step = step(imp, what.startsWith("the slider"));
				check(what + ", it begins", true, asked.await(20, TimeUnit.SECONDS));
				if (locked) onWindows(5000, () -> imp.lock());
				if (!waits) o.go();
				free.countDown();
				if (locked) {
					Thread.sleep(200);
					check(what + ", under the lock", start, standsAt(imp));
				}
				if (waits) o.go();
				settle();
				if (locked) {
					check(what + ", after the read", start, standsAt(imp));
					imp.unlock();
				}
				if (step != null) check(what + ", the script", "over", within(step, 5000));
				Opening.beforePlane = null;
				if (failed) {
					Thread.sleep(100);
					check(what + ", not made", start, standsAt(imp));
					continue;
				}
				getsTo(imp, 25);
				check(what, "1 9 1 at 25, plane 24", standsAt(imp));
				letsGo(what, imp);
				later(() -> {
					imp.setC(2);
					return null;
				}).get(10, TimeUnit.SECONDS);
				check(what + ", then channel 2", "2 9 1 at 26, plane 25", standsAt(imp));
				o.close();
			}
			// The step's plane cannot be read: the image fails while a command has it, or turns virtual and its file is gone
			for (boolean virtual : new boolean[] { false, true }) {
				String what = "a step whose plane cannot be read, " + (virtual ? "virtual" : "failed");
				HeldOpening o = new HeldOpening(path, virtual ? new HeapFit.DoesNotFit("held") : new RuntimeException("cannot be read"), true);
				CountDownLatch asked = new CountDownLatch(1), free = new CountDownLatch(1);
				Opening.beforePlane = () -> {
					asked.countDown();
					await(free);
				};
				if (!virtual) o.imp.lock();
				Future<?> step = step(o.imp, false);
				check(what + ", it begins", true, asked.await(20, TimeUnit.SECONDS));
				if (virtual) check("the file is away", true, new File(path).delete());
				o.go();
				free.countDown();
				Object ends = within(step, 5000);
				check(what + ", it ends", true, virtual ? ends instanceof RuntimeException : "over".equals(ends));
				if (virtual) {
					check(what + ", its slice, empty", "25 0", o.imp.getCurrentSlice() + " " + o.imp.getProcessor().get(o.imp.getProcessor().getPixelCount() - 1));
					check(what + ", messages", 1, answered((ij.ParallelVirtualStack) o.imp.getStack(), true).size());
				}
				else check(what, start, standsAt(o.imp));
				Opening.beforePlane = null;
				if (virtual) {
					Files.write(new File(path).toPath(), file);
					o.close();
				}
				else o.imp.unlock();
			}
		}

		/** Once the image is read: a command locks or unlocks the image, which takes the image's lock and then the window's, in the middle of a tick, which takes both too. */
		private static void wheelBesideACommand() throws Exception {
			HeldOpening o = held();
			o.go();
			settle();
			ImagePlus imp = o.imp;
			StackWindow w = (StackWindow) imp.getWindow();
			Object command = within(later(() -> {
				synchronized (imp) {
					tick(imp, 1);
					sleep(500);
					w.setSlidersEnabled(true);
				}
				return "done";
			}), 10000);
			check("the command", "done", command);
			if (command == WAITS) return;
			check("the event thread", "free", onWindows(5000, () -> "free"));
			check("the tick", 1, reaches(imp, 2));
			// Zooming needs no lock of the image, and waits for none
			CountDownLatch has = new CountDownLatch(1), free = new CountDownLatch(1);
			later(() -> {
				synchronized (imp) {
					has.countDown();
					await(free);
				}
				return null;
			});
			await(has);
			double zoom = imp.getCanvas().getMagnification();
			IJ.setKeyDown(KeyEvent.VK_SHIFT);
			tick(imp, -1);
			check("the event thread beside a zoom", "free", onWindows(5000, () -> "free"));
			IJ.setKeyUp(KeyEvent.VK_SHIFT);
			free.countDown();
			check("it zooms", true, imp.getCanvas().getMagnification() > zoom);
			o.close();
		}

		/**
		 * A save begins or ends in the middle of a turn of the wheel over an image that ImageJ has shown, or over
		 * the window that the image got meanwhile: it does not wait for the window's lock, which the wheel has,
		 * while it has the image's, which the wheel is about to take. Nothing hangs where it does: the turn is broken off.
		 */
		private static void saveBesideTheWheel() throws Exception {
			for (String when : new String[] { "begins", "ends", "ends, in another window", "begins, after a tool of Fiji's", "ends, with a tool of Fiji's since" }) {
				AtomicReference<Runnable> between = new AtomicReference<Runnable>();
				AtomicReference<Boolean> imageFirst = new AtomicReference<Boolean>();
				ImagePlus imp = new ImagePlus("saved", HeldOpening.made(10, 50, 40).getStack()) {
					// (the wheel asks for it first, with the window's lock)
					@Override
					public int getCurrentSlice() {
						if (EventQueue.isDispatchThread() && getWindow() != null && Thread.holdsLock(getWindow())) {
							imageFirst.set(Thread.holdsLock(this));
							Runnable r = between.getAndSet(null);
							if (r != null) r.run();
						}
						return super.getCurrentSlice();
					}
				};
				EventQueue.invokeAndWait(imp::show);
				settle();
				MouseWheelListener tools = e -> { };
				if (when.startsWith("begins, after")) AbstractTool.start(imp.getWindow(), tools);
				// (one of a plugin's, that looks where the image is once ImageJ has made its step)
				List<Integer> seen = Collections.synchronizedList(new ArrayList<Integer>());
				MouseWheelListener looks = e -> seen.add(imp.getCurrentSlice());
				imp.getWindow().addMouseWheelListener(looks);
				CountDownLatch writes = new CountDownLatch(1), written = new CountDownLatch(1);
				AtomicReference<Thread> save = new AtomicReference<Thread>();
				boolean beginning = when.startsWith("begins");
				Runnable begins = () -> save.set(Background.save(imp, "test", () -> {
					writes.countDown();
					await(written);
				}));
				if (!beginning) {
					begins.run();
					await(writes);
				}
				if (when.endsWith("since")) {
					// (before the other, as the tool goes to the end of the list)
					imp.getWindow().removeMouseWheelListener(looks);
					AbstractTool.start(imp.getWindow(), tools);
					imp.getWindow().addMouseWheelListener(looks);
				}
				if (when.endsWith("window")) {
					EventQueue.invokeAndWait(() -> new StackWindow(imp));
					settle();
					imp.getWindow().addMouseWheelListener(looks);
				}
				AtomicReference<String> waits = new AtomicReference<String>();
				between.set(() -> {
					if (beginning) begins.run();
					else written.countDown();
					waits.set(waitsFor(save.get(), imp));
					if (waits.get().equals("the window's lock, with the image's")) throw new IllegalStateException("(on purpose: the save and the wheel would hang)");
				});
				tick(imp, 1);
				settle();
				check("a save that " + when + " waits for", "the window's lock alone", waits.get());
				written.countDown();
				save.get().join(10000);
				check("a save that " + when + " is over", "false false", save.get().isAlive() + " " + imp.isLocked());
				settle();
				int at = imp.getCurrentSlice();
				seen.clear();
				tick(imp, 1);
				settle();
				check("one slice a tick, after a save that " + when, at + 1, imp.getCurrentSlice());
				check("the wheel has the image's lock first, after a save that " + when, true, imageFirst.get());
				check("what another listener sees, after a save that " + when, Arrays.asList(at + 1), seen);
				closed(imp);
			}

			// One shown while it is read has its own listener, which stays
			HeldOpening o = held();
			o.go();
			settle();
			List<?> before = Arrays.asList(o.imp.getWindow().getMouseWheelListeners());
			Thread save = Background.save(o.imp, "test", () -> { });
			save.join(10000);
			check("the save is over", "false false", save.isAlive() + " " + o.imp.isLocked());
			check("the listeners", before, Arrays.asList(o.imp.getWindow().getMouseWheelListeners()));
			o.close();

			// A tool of Fiji's finds that listener, while the image is read and afterwards
			for (boolean read : new boolean[] { false, true }) {
				HeldOpening held = held();
				if (read) held.go();
				settle();
				AbstractTool.start(held.imp.getWindow(), e -> { });
				String when = read ? "once all is read" : "while it is read";
				for (int k = 2; k <= 5; k++) {
					tick(held.imp, 1);
					check("a turn " + when + ", with a tool of Fiji's", k - 1, reaches(held.imp, k));
					settle();
					for (int n = 0; wheelGoes() && n < 500; n++) sleep(10);
					check("one slice " + when + ", with a tool of Fiji's", k, held.imp.getCurrentSlice());
				}
				if (!read) held.go();
				held.close();
			}
		}

		/** The lock of the calling thread that t waits for. */
		private static String waitsFor(Thread t, ImagePlus imp) {
			for (int k = 0; k < 1000 && t.isAlive(); k++) {
				ThreadInfo i = ManagementFactory.getThreadMXBean().getThreadInfo(new long[] { t.getId() }, true, false)[0];
				if (i != null && i.getThreadState() == Thread.State.BLOCKED && i.getLockOwnerId() == Thread.currentThread().getId()) {
					int image = System.identityHashCode(imp);
					boolean has = Arrays.stream(i.getLockedMonitors()).anyMatch(m -> m.getIdentityHashCode() == image);
					return (i.getLockInfo().getIdentityHashCode() == image ? "the image's" : "the window's") + " lock" + (has ? ", with the image's" : " alone");
				}
				sleep(5);
			}
			return "neither";
		}

		/** A command locks or unlocks the image, which takes the image's lock and then the window's, as a save begins. */
		private static void saveBesideACommand() throws Exception {
			ImagePlus imp = new ImagePlus("saved", HeldOpening.made(10, 50, 40).getStack());
			EventQueue.invokeAndWait(imp::show);
			settle();
			AtomicReference<Thread> save = new AtomicReference<Thread>();
			check("the command", "done", within(later(() -> {
				synchronized (imp) {
					save.set(Background.save(imp, "test", () -> { }));
					for (int k = 0; k < 1000 && save.get().getState() != Thread.State.BLOCKED; k++) sleep(5);
					check("the save", Thread.State.BLOCKED, save.get().getState());
					((StackWindow) imp.getWindow()).setSlidersEnabled(true);
				}
				return "done";
			}), 20000));
			save.get().join(10000);
			check("the save is over", "false false", save.get().isAlive() + " " + imp.isLocked());
			closed(imp);
		}

		/** An image shown while a macro runs in batch mode is not the event thread's current one from then on: that stays what it was. */
		private static void batchMode() throws Exception {
			ImagePlus commands = HeldOpening.made(1, 50, 40);
			for (ImagePlus before : new ImagePlus[] { null, commands }) {
				EventQueue.invokeAndWait(() -> WindowManager.setTempCurrentImage(before));
				Interpreter.batchMode = true;
				try {
					HeldOpening o = held();
					o.go();
					check("a window", null, o.imp.getWindow());
					check("the event thread's image", before, onWindows(5000, WindowManager::getTempCurrentImage));
					Interpreter.removeBatchModeImage(o.imp);
					o.close();
				}
				finally {
					Interpreter.batchMode = false;
					EventQueue.invokeAndWait(() -> WindowManager.setTempCurrentImage(null));
				}
			}
		}

		/** A folder's file read with the image's lock has a line for the Log, which has no window yet, while a script has ImageJ's list of windows and waits for that lock, as WindowManager.closeAllWindows() does. */
		private static void logBesideTheWindowList() throws Exception {
			File dir = new File(path, "two planes");
			dir.mkdir();
			for (int i = 0; i < 40; i++) {
				ImagePlus one = HeldOpening.made(2, 60, 40);
				short[][] planes = new short[i == 25 || i == 32 ? 2 : 1][];
				for (int n = 0; n < planes.length; n++) planes[n] = (short[]) one.getStack().getPixels(n + 1);
				String f = new File(dir, String.format("f%02d.tif", i)).getPath();
				if (planes.length > 1) new ParallelWriteNative().parallelWriteTiff(f, planes, 60, 40, 2, 16);
				else new FileSaver(new ImagePlus("", new ij.process.ShortProcessor(60, 40, planes[0], null))).saveAsTiff(f);
			}
			ImagePlus imp = ParallelFolderOpener.open(dir.getPath(), "virtual", null);
			((ij.ParallelVirtualStack) imp.getStack()).setReadAhead(false);
			IJ.log("\\Close");
			for (int k = 0; IJ.getLog() != null && k < 500; k++) sleep(10);
			check("the Log before", null, IJ.getLog());
			CountDownLatch has = new CountDownLatch(1), begins = new CountDownLatch(1);
			Future<?> reader = later(() -> {
				synchronized (imp) {
					has.countDown();
					await(begins);
					return imp.getStack().getPixels(26) != null;
				}
			});
			await(has);
			check("the script", "done", within(later(() -> {
				synchronized (WindowManager.class) {
					begins.countDown();
					sleep(200);
					synchronized (imp) {
						return "done";
					}
				}
			}), 20000));
			check("the plane", true, within(reader, 10000));
			FailedStepTest.until(() -> String.valueOf(IJ.getLog()).contains("f25.tif: only the first of its 2 planes"));
			check("the next plane", true, imp.getStack().getPixels(33) != null);
			// (nothing in the way: the line is there with the plane, after the one before)
			String log = String.valueOf(IJ.getLog());
			check("the Log: " + log, true, log.contains("f25.tif: only the first") && log.indexOf("f32.tif: only the first") > log.indexOf("f25.tif: only the first"));
		}

		/** The wheel comes to a folder's file that is gone, which has a line for the Log, as a macro's print("\\Close") closes that: it has ImageJ's own lock, and its window waits for the event thread. */
		private static void wheelBesideTheLogsEnd() throws Exception {
			File dir = new File(path, "one gone");
			dir.mkdir();
			for (int i = 0; i < 40; i++) new FileSaver(HeldOpening.made(1, 60, 40)).saveAsTiff(new File(dir, String.format("f%02d.tif", i)).getPath());
			ImagePlus imp = ParallelFolderOpener.open(dir.getPath(), "virtual", null);
			((ij.ParallelVirtualStack) imp.getStack()).setReadAhead(false);
			EventQueue.invokeAndWait(imp::show);
			settle();
			imp.setSlice(20);
			check("the file is gone", true, new File(dir, "f20.tif").delete());
			IJ.log("a line");
			settle();
			CountDownLatch has = new CountDownLatch(1);
			Future<?> closes = later(() -> {
				synchronized (IJ.class) {
					has.countDown();
					sleep(500);
					IJ.log("\\Close");
				}
				return "closed";
			});
			await(has);
			tick(imp, 1);
			Object end = within(closes, 10000);
			check("the Log", "closed", end);
			if (!"closed".equals(end)) return;
			Dialog d = dialog(5000);
			check("the message", "Parallel Fiji Visualizer", d == null ? null : d.getTitle());
			if (d != null) inItsLoop(d::dispose);
			settle();
			check("where the wheel is", "21 0", imp.getCurrentSlice() + " " + ((short[]) imp.getProcessor().getPixels())[1]);
			check("the Log's line: " + IJ.getLog(), true, FailedStepTest.until(() -> String.valueOf(IJ.getLog()).contains("f20.tif cannot be read any more")));
			closed(imp);
		}

		/** What ends in the event thread, or in another that nobody asks. */
		private static final List<String> ENDED = Collections.synchronizedList(new ArrayList<String>());

		/**
		 * The user's ways to a slice whose file is lost, in ImageJ's own windows: each leaves an empty slice, a line in the Log and
		 * one message, which a macro and ImageJ's batch mode do without. The steps of the image's window go on; every other caller gets the
		 * exception. Reading alone, without going to the slice, changes nothing and says nothing.
		 */
		private static void lostPlanes() throws Exception {
			Thread.UncaughtExceptionHandler before = Thread.getDefaultUncaughtExceptionHandler();
			Thread.setDefaultUncaughtExceptionHandler((t, e) -> ENDED.add(t.getName() + ": " + e));
			try {
				String[] steps = { "the wheel", "a ROI in the ROI Manager's list", "Synchronize Windows", "a window that steps itself", "a window that calls ImageJ's step" };
				String empty = "an empty picture, 1 message, that it is empty, 1 line in the Log", untold = "an empty picture, 1 line in the Log";
				for (String kind : new String[] { "a folder", "a TIFF", "a Zarr" }) {
					for (String way : steps) lost(kind, way, empty);
					for (String way : new String[] { "the list of an overlay", "a plugin's button" }) lost(kind, way, empty + ", 1 exception");
					lost(kind, "a plugin's button in batch mode", untold + ", 1 exception");
					lost(kind, "a script's select in the ROI Manager", empty + ", the script got it");
					lost(kind, "a macro", untold + ", the macro ended");
					lost(kind, "a thread of a plugin's own", empty + ", 1 exception");
					lost(kind, "a plugin's button that reads the slice alone", "the picture before, 1 exception");
					lost(kind, "a script, and the image is closed", "closed, 1 line in the Log, the script got it");
					// (it goes from the first ROI's slice, which it measures, to the second's)
					lost(kind, "the ROI Manager's Measure", empty + ", 1 exception, measured slices [" + (kind.equals("a TIFF") ? 16 : 20) + "]");
					lost(kind, "the ROI Manager's Multi Measure", empty.replace("an empty picture", "stopped") + ", 1 exception, measured slices []");
				}
				lost("a folder", "a plugin's button that goes through all slices", "the picture before");
				lost("a folder", "a plugin's button that goes to all slices", "an empty picture, 1 message, that it is empty, 5 lines in the Log");
			}
			finally {
				Thread.setDefaultUncaughtExceptionHandler(before);
			}
		}

		private static int losts;

		/** 40 slices, as a virtual stack. */
		private static ImagePlus forty(String kind, File dir) throws Exception {
			ImagePlus imp;
			if (kind.equals("a folder")) {
				check("a folder", true, dir.mkdir());
				for (int i = 0; i < 40; i++) {
					short[] p = new short[2400];
					Arrays.fill(p, (short) (i + 1));
					// (names that differ by letters)
					new FileSaver(new ImagePlus("", new ShortProcessor(60, 40, p, null))).saveAsTiff(new File(dir, "f" + (char) ('a' + i / 10) + (char) ('a' + i % 10) + ".tif").getPath());
				}
				imp = ParallelFolderOpener.open(dir.getPath(), "virtual", null);
			}
			else {
				if (kind.equals("a TIFF")) TiffFixture.write(dir, 60, 40, 40, 1, true);
				else ZarrFixture.writeV2Zstd(dir, new long[] { 40, 40, 60 }, new long[] { 4, 40, 60 }, "{\"_ARRAY_DIMENSIONS\": [\"z\", \"y\", \"x\"]}");
				System.setProperty("pfv.forceVirtual", "true");
				imp = kind.equals("a TIFF") ? new PRT(dir.getPath(), false).getImp() : new PRZ(dir.getPath(), false).getImp();
				System.clearProperty("pfv.forceVirtual");
			}
			return imp;
		}

		private static void lost(String kind, String way, String expected) throws Exception {
			File dir = new File(path, "lost" + losts++ + (kind.equals("a TIFF") ? ".tif" : ""));
			boolean many = way.contains("all slices"), through = way.contains("through");
			int at = kind.equals("a TIFF") ? 16 : 20; // (the slice before the lost one; a TIFF's first 16 are read together)
			Frame[] others = { null };
			Roi[] rois = { new Roi(1, 1, 5, 5), new Roi(2, 2, 5, 5) };
			for (int k = 0; k < 2; k++) rois[k].setPosition(at + k);
			RoiManager rm = way.contains("ROI Manager") || way.equals("a macro") ? new RoiManager() : null;
			if (rm != null) {
				// (before the image is there: ImageJ goes to a new ROI's slice and back, and the stack would keep that plane)
				for (Roi roi : rois) rm.addRoi(roi);
				others[0] = rm;
			}
			ImagePlus imp = forty(kind, dir);
			ij.ParallelVirtualStack its = (ij.ParallelVirtualStack) imp.getStack();
			its.setReadAhead(false);
			if (kind.equals("a Zarr")) its.setMaxBlockPlanes(4);
			EventQueue.invokeAndWait(imp::show);
			String what = kind + ", " + way;
			ImagePlus lead = way.equals("Synchronize Windows") ? HeldOpening.made(40, 60, 40) : null;
			TextPanel list = null;
			if (way.contains("window that")) EventQueue.invokeAndWait(() -> new OwnWindow(imp, way.contains("itself")));
			imp.setSlice(at);
			settle();
			if (way.contains("overlay")) {
				Overlay o = new Overlay();
				for (Roi roi : rois) o.add(roi);
				imp.setOverlay(o);
				EventQueue.invokeAndWait(() -> {
					WindowManager.setTempCurrentImage(imp);
					new OverlayCommands().run("list");
					WindowManager.setTempCurrentImage(null);
				});
				for (Frame f : Frame.getFrames()) if (f instanceof TextWindow && f.isShowing() && f.getTitle().startsWith("Overlay Elements of ")) others[0] = f;
				list = ((TextWindow) others[0]).getTextPanel();
			}
			else if (lead != null) {
				EventQueue.invokeAndWait(lead::show);
				lead.setSlice(at);
				WindowManager.setCurrentWindow(lead.getWindow());
				SyncWindows sync = new SyncWindows();
				others[0] = sync;
				Object all = FailedStepTest.field(SyncWindows.class, "bSyncAll").get(sync);
				EventQueue.invokeAndWait(() -> sync.actionPerformed(new ActionEvent(all, ActionEvent.ACTION_PERFORMED, "Synchronize All")));
				WindowManager.setCurrentWindow(lead.getWindow());
			}
			else WindowManager.setCurrentWindow(imp.getWindow());
			settle();
			short[] was = ((short[]) imp.getProcessor().getPixels()).clone();
			if (kind.equals("a Zarr")) Files.write(new File(dir, "5/0/0").toPath(), new byte[9]);
			else for (int i = many ? 11 : at / 2; i <= (many ? 19 : at / 2); i += 2) // (many: beyond what is read around the slice shown)
				Files.delete((kind.equals("a TIFF") ? dir : new File(dir, "f" + (char) ('a' + 2 * i / 10) + (char) ('a' + 2 * i % 10) + ".tif")).toPath());
			clearLog();
			ENDED.clear();
			ResultsTable.getResultsTable().reset();
			StringBuilder caller = new StringBuilder();
			if (lead != null) tick(lead, 1);
			else if (way.equals("the wheel") || way.contains("window that")) tick(imp, 1);
			else if (way.equals("a ROI in the ROI Manager's list")) {
				JList<?> l = (JList<?>) FailedStepTest.field(RoiManager.class, "list").get(rm);
				Rectangle cell = l.getCellBounds(1, 1);
				click(l, cell.x + 5, cell.y + 5);
			}
			else if (list != null) {
				Component rows = (Component) FailedStepTest.field(TextPanel.class, "tc").get(list);
				// (ImageJ knows the rows' height once it has drawn them, and a Windows service, as which a build may run,
				// has no desktop that would ever ask for that)
				EventQueue.invokeAndWait(() -> rows.paint(rows.getGraphics()));
				check(what + ", its rows are drawn", true, rowHeight(others[0]) > 0);
				for (int k = 0; k < 2; k++) click(rows, 10, rowHeight(others[0]) * 2 + 3); // (below the headings and the first)
			}
			else if (way.contains("button")) {
				Button b = new Button();
				b.addActionListener(e -> {
					if (way.contains("alone")) imp.getStack().getProcessor(at + 1);
					else if (!many) imp.setSlice(at + 1);
					else for (int n = 1; n < 40; n++) try { // (39 is lost, and the last)
						if (through) imp.getStack().getProcessor(n);
						else imp.setSlice(n);
					}
					catch (RuntimeException lost) { }
				});
				Interpreter.batchMode = way.contains("batch");
				Toolkit.getDefaultToolkit().getSystemEventQueue().postEvent(new ActionEvent(b, ActionEvent.ACTION_PERFORMED, "go"));
				settle();
				if (Interpreter.batchMode) check(what + ", a message while it lasts", null, dialog(700));
				Interpreter.batchMode = false;
			}
			else if (way.contains("thread")) {
				Thread t = new Thread(() -> imp.setSlice(at + 1), "a linked viewer");
				t.start();
				t.join(10000);
			}
			else if (way.contains("closed")) {
				// (the event thread is held, so that the windows are looked at only once this one is closed)
				EventQueue.invokeAndWait(() -> {
					try {
						imp.setSlice(at + 1);
					}
					catch (RuntimeException e) {
						caller.append(", the script got it");
					}
					imp.changes = false;
					imp.getWindow().close();
				});
			}
			else if (way.contains("script")) within(later(() -> {
				try {
					rm.select(1);
				}
				catch (RuntimeException e) {
					caller.append(", the script got it");
				}
				return null;
			}), 10000);
			else if (way.equals("a macro")) {
				Object end = within(later(() -> {
					try {
						return IJ.runMacro("roiManager(\"select\", 1); return \"went on\";");
					}
					catch (RuntimeException e) {
						return "ended";
					}
				}), 10000);
				caller.append("went on".equals(end) ? ", the macro went on" : ", the macro ended");
			}
			else {
				boolean multi = way.contains("Multi");
				rm.setSelectedIndexes(new int[] { 0, 1 });
				IJ.run("Set Measurements...", "mean stack redirect=None decimal=3");
				EventQueue.invokeLater(() -> rm.actionPerformed(new ActionEvent(rm, ActionEvent.ACTION_PERFORMED, multi ? "Multi Measure" : "Measure")));
				if (multi) allSlices(what, false);
			}
			settle();
			List<String> messages = answered(its, expected.contains(" message"));
			short[] is = way.contains("closed") ? was : (short[]) imp.getProcessor().getPixels();
			StringBuilder found = new StringBuilder(way.contains("Multi") ? "stopped" : way.contains("closed") ? "closed" : Arrays.equals(is, was) ? "the picture before" : is[is.length - 1] == 0 ? "an empty picture" : "another picture");
			if (!messages.isEmpty()) {
				String m = messages.get(0);
				boolean ours = m.startsWith("Parallel Fiji Visualizer: ");
				found.append(", ").append(messages.size()).append(messages.size() > 1 ? " messages" : " message")
					.append(ours && m.contains("may still show the plane before, under the new slice number: do not measure in it") ? ", that it stays" : ours && m.contains("shows an empty plane in its place, or what could be read beside the damage: do not measure in it") ? ", that it is empty" : ": " + messages);
			}
			Matcher expects = Pattern.compile("([0-9]+) lines? in the Log").matcher(expected);
			int lines = linesOf("cannot be read any more|Reading the Zarr failed", expects.find() ? Integer.parseInt(expects.group(1)) : 0);
			if (lines > 0) found.append(", ").append(lines).append(lines > 1 ? " lines in the Log" : " line in the Log");
			if (!ENDED.isEmpty()) found.append(", ").append(ENDED.size()).append(ENDED.size() > 1 ? " exceptions" : " exception");
			found.append(caller);
			if (way.endsWith("Measure")) {
				ResultsTable t = ResultsTable.getResultsTable();
				List<Integer> measured = new ArrayList<Integer>();
				for (int k = 0; k < t.size(); k++) measured.add((int) t.getValue("Slice", k));
				found.append(", measured slices ").append(measured);
				t.reset();
				check(what + ", locked", false, imp.isLocked());
				imp.unlock();
				if (!way.contains("Multi")) {
					// once more at the empty slice: no zeros are measured, and a message says why
					ENDED.clear();
					check(what + ", its ROI chosen", "exception", fails(() -> rm.setSelectedIndexes(new int[] { 1 })));
					EventQueue.invokeLater(() -> rm.actionPerformed(new ActionEvent(rm, ActionEvent.ACTION_PERFORMED, "Measure")));
					List<String> again = answered(its, true);
					check(what + " again: " + again + ENDED, "1 1 0 false", again.size() + " " + ENDED.size() + " " + ResultsTable.getResultsTable().size() + " " + imp.isLocked());
					imp.unlock();
				}
			}
			check(what, expected, found.toString());
			if (!many) check(what + ", the slice", way.contains("Multi") || way.contains("alone") || way.contains("closed") ? imp.getCurrentSlice() : at + 1, imp.getCurrentSlice());
			if (way.contains("thread")) again(what, imp, its, at);
			EventQueue.invokeAndWait(() -> {
				if (others[0] instanceof TextWindow) ((TextWindow) others[0]).close(false);
				else if (others[0] instanceof SyncWindows) ((SyncWindows) others[0]).close();
				else if (others[0] != null) {
					((RoiManager) others[0]).reset();
					((RoiManager) others[0]).close();
				}
			});
			if (lead != null) closed(lead);
			closed(imp);
			settle();
		}

		/** As plugins have them: a stack window with a step of its own for the wheel, as VIB's, or that calls ImageJ's and then does something, as the Segmentation Editor's. */
		private static final class OwnWindow extends StackWindow {
			private static final long serialVersionUID = 1L;
			private final boolean itself;

			OwnWindow(ImagePlus imp, boolean itself) {
				super(imp);
				this.itself = itself;
			}

			@Override
			public void mouseWheelMoved(MouseWheelEvent e) {
				if (itself) imp.setSlice(imp.getCurrentSlice() + e.getWheelRotation());
				else super.mouseWheelMoved(e);
				repaint();
			}
		}

		/** To the same slice again, from another and from there: an exception and an empty picture each time, but no second message for the cause. For who only reads the slice again none, also later. */
		private static void again(String what, ImagePlus imp, ij.ParallelVirtualStack its, int at) throws Exception {
			String again = "exception, empty, 0 messages";
			check(what + ", the slice again at once", again, goes(imp, 1, at + 1));
			check(what + ", from there", again, goes(imp, at + 1, at + 1));
			Object step = FailedStepTest.field(ij.ParallelVirtualStack.class, "failedStep").get(its);
			boolean kept = Arrays.stream(FailedStep.class.getDeclaredFields()).anyMatch(f -> f.getName().equals("toldAt"));
			check(what + ", when it was told", true, kept);
			if (!kept) return;
			@SuppressWarnings("unchecked")
			Map<Integer, Long> told = (Map<Integer, Long>) FailedStepTest.field(FailedStep.class, "toldAt").get(step);
			for (boolean later : new boolean[] { false, true }) {
				if (later) told.replaceAll((n, t) -> t - 11_000_000_000L);
				String read = "read";
				try {
					imp.getStack().getProcessor(at + 1);
				}
				catch (RuntimeException e) {
					read = "failed";
				}
				check(what + ", the slice only read", "failed", read);
				check(what + ", the slice only read, " + (later ? "11 s later" : "at once"), 0, answered(its, false).size());
			}
			if (its.isFolder()) {
				Files.delete(new File(path, "lost" + (losts - 1) + "/fdc.tif").toPath());
				check(what + ", another slice", again, goes(imp, 1, 33));
				checkLog(what + ", its line in the Log: ", "fdc.tif cannot be read any more");
			}
			check(what + ", a good slice", "a picture, 0 messages", goes(imp, 1, at));
		}

		/** The messages that came, answered: the first is waited for up to 5 s if one is expected, as a Mac can be slow with it. Then none is open or to come that could lie over what is next. */
		private static List<String> answered(ij.ParallelVirtualStack its, boolean expected) throws Exception {
			List<String> messages = new ArrayList<String>();
			for (long end = System.currentTimeMillis() + 60000; System.currentTimeMillis() < end; ) {
				settle();
				Dialog one = dialog(expected && messages.isEmpty() ? 5000 : 700);
				if (one != null) {
					messages.add(one.getTitle() + ": " + textOf(one));
					inItsLoop(one::dispose);
					FailedStepTest.until(() -> !one.isShowing());
				}
				else if (!isToCome(its)) return messages;
			}
			check("the messages end", true, false);
			return messages;
		}

		/** Whether a message is asked for, open or being looked into (1.8.0 has no such fields). */
		private static boolean isToCome(ij.ParallelVirtualStack its) throws Exception {
			Object step = FailedStepTest.field(ij.ParallelVirtualStack.class, "failedStep").get(its);
			for (Field f : FailedStep.class.getDeclaredFields()) {
				f.setAccessible(true);
				if (f.getName().equals("looks") && f.getBoolean(step) || f.getName().equals("open") && ((AtomicInteger) f.get(null)).get() > 0) return true;
			}
			return false;
		}

		/** The wheel down over a Zarr's damaged chunk and back up: each of its slices is empty, the good ones are right, and one message says why. */
		private static void lostChunk() throws Exception {
			Thread.UncaughtExceptionHandler before = Thread.getDefaultUncaughtExceptionHandler();
			Thread.setDefaultUncaughtExceptionHandler((t, e) -> ENDED.add(t.getName() + ": " + e));
			try {
				File f = new File(path, "chunk.zarr");
				ZarrFixture.writeV2Zstd(f, new long[] { 40, 40, 60 }, new long[] { 4, 40, 60 }, "{\"_ARRAY_DIMENSIONS\": [\"z\", \"y\", \"x\"]}");
				System.setProperty("pfv.forceVirtual", "true");
				ImagePlus imp = new PRZ(f.getPath(), false).getImp();
				System.clearProperty("pfv.forceVirtual");
				ij.ParallelVirtualStack its = (ij.ParallelVirtualStack) imp.getStack();
				its.setReadAhead(false);
				its.setMaxBlockPlanes(4);
				EventQueue.invokeAndWait(imp::show);
				imp.setSlice(20);
				settle();
				Files.write(new File(f, "5/0/0").toPath(), new byte[9]); // (slices 21 to 24)
				short[][] good = new short[41][];
				for (int n : new int[] { 20, 25 }) good[n] = ZarrFixture.plane(new long[] { 40, 40, 60 }, new int[] { 2, 1, 0, -1, -1 }, 0, n - 1, 0);
				boolean told = false;
				for (int n : new int[] { 21, 22, 23, 24, 25, 24, 23, 22, 21, 20 }) {
					boolean lost = n > 20 && n < 25;
					tick(imp, n - imp.getCurrentSlice());
					List<String> said = answered(its, !told);
					check("the wheel to " + n, n, imp.getCurrentSlice());
					check("messages at " + n + ": " + said, told ? 0 : 1, said.size());
					if (!told && !said.isEmpty()) check("the message at " + n, true, said.get(0).contains("shows an empty plane"));
					told = true;
					short[] is = (short[]) imp.getProcessor().getPixels();
					check("the picture at " + n, true, lost ? is[is.length - 1] == 0 : Arrays.equals(good[n], is));
				}
				closed(imp);
			}
			finally {
				Thread.setDefaultUncaughtExceptionHandler(before);
			}
		}

		/** A thread of a plugin's goes from slice from, or without a step there if the image is at it, to n: what it gets, shows and says. */
		private static String goes(ImagePlus imp, int from, int n) throws Exception {
			if (imp.getCurrentSlice() != from) imp.setSlice(from);
			String[] end = { "" };
			Thread t = new Thread(() -> {
				try {
					imp.setSlice(n);
				}
				catch (RuntimeException e) {
					end[0] = "exception, ";
				}
			}, "a linked viewer");
			t.start();
			t.join(10000);
			int said = answered((ij.ParallelVirtualStack) imp.getStack(), false).size();
			ImageProcessor ip = imp.getProcessor();
			return end[0] + (ip.get(ip.getPixelCount() - 1) == 0 ? "empty, " : "a picture, ") + said + " messages";
		}

		private static ImagePlus virtual(File f) {
			System.setProperty("pfv.forceVirtual", "true");
			ImagePlus imp = f.isDirectory() ? new PRZ(f.getPath(), false).getImp() : new PRT(f.getPath(), false).getImp();
			System.clearProperty("pfv.forceVirtual");
			((ij.ParallelVirtualStack) imp.getStack()).setReadAhead(false);
			((ij.ParallelVirtualStack) imp.getStack()).setMaxBlockPlanes(4);
			return imp;
		}

		private static String fails(Part step) throws Exception {
			return fails(step, "");
		}

		/** The same, but "exception" only for one that says this; any other whole. */
		private static String fails(Part step, String says) throws Exception {
			Object end = within(later(() -> {
				step.run();
				return "no exception";
			}), 10000);
			return end instanceof RuntimeException && String.valueOf(end).contains(says) ? "exception" : String.valueOf(end);
		}

		/** A composite at a z where only the other channel cannot be read: that one is empty, the channel of the step is right. */
		private static void lostChannel() throws Exception {
			long[] shape = { 2, 12, 40, 60 };
			int[] axes = { 3, 2, 1, 0, -1 };
			File f = new File(path, "channel.zarr");
			ZarrFixture.writeV2Zstd(f, shape, new long[] { 1, 4, 40, 60 }, "{\"_ARRAY_DIMENSIONS\": [\"c\", \"z\", \"y\", \"x\"]}");
			ImagePlus read = virtual(f);
			ij.ParallelVirtualStack its = (ij.ParallelVirtualStack) read.getStack();
			CompositeImage imp = read instanceof CompositeImage ? (CompositeImage) read : new CompositeImage(read, IJ.COMPOSITE);
			imp.setDisplayMode(IJ.COMPOSITE);
			EventQueue.invokeAndWait(imp::show);
			byte[] was = Files.readAllBytes(new File(f, "1/1/0/0").toPath());
			Files.write(new File(f, "1/1/0/0").toPath(), new byte[9]); // (channel 2, z 5 to 8)
			for (int k = 0; k < 3; k++) {
				check("the step, time " + k, "exception", fails(() -> imp.setPosition(1, 6, 1)));
				List<String> said = answered(its, k == 0);
				check("messages, time " + k + ": " + said, k == 0 ? 1 : 0, said.size());
				if (!said.isEmpty()) check("the message", true, said.get(0).contains("Slice 12: ") && said.get(0).contains("shows an empty plane"));
				check("the channel", 1, imp.getChannel());
				check("channel 1", true, Arrays.equals(ZarrFixture.plane(shape, axes, 0, 5, 0), (short[]) imp.getProcessor(1).getPixels()));
				check("channel 2", 0, imp.getProcessor(2).get(2399));
			}
			// (slice 0 is none: nobody was led there)
			check("slice 0", "exception", fails(() -> its.getProcessor(0)));
			check("messages for slice 0", 0, answered(its, false).size());
			Files.write(new File(f, "1/1/0/0").toPath(), was);
			check("the file is back", "no exception", fails(() -> imp.setPosition(1, 6, 1)));
			check("channel 2 then", true, Arrays.equals(ZarrFixture.plane(shape, axes, 1, 5, 0), (short[]) imp.getProcessor(2).getPixels()));
			// ImageJ makes a composite's channels from the first place's planes: that they are lost is nothing to another place
			check("in color", "no exception", fails(() -> imp.setDisplayMode(IJ.COLOR)));
			byte[] first = Files.readAllBytes(new File(f, "1/0/0/0").toPath());
			for (int n : new int[] { 15, 17, 19, 21, 23 }) its.getProcessor(n); // (so that none of the first is held)
			Files.write(new File(f, "1/0/0/0").toPath(), new byte[9]);
			check("a composite again, the first place lost", "no exception", fails(() -> imp.setDisplayMode(IJ.COMPOSITE)));
			check("messages then", 0, answered(its, false).size());
			for (int c = 0; c < 2; c++) check("its channel " + (c + 1), true, Arrays.equals(ZarrFixture.plane(shape, axes, c, 5, 0), (short[]) imp.getProcessor(c + 1).getPixels()));
			check("to the first place", "exception", fails(() -> imp.setPosition(1, 1, 1)));
			check("messages there", 0, answered(its, false).size()); // (told of this cause)
			check("channel 2 there", 0, imp.getProcessor(2).get(2399));
			Files.write(new File(f, "1/0/0/0").toPath(), first);
			// B&C looks at the image at each step
			check("back", "no exception", fails(() -> imp.setPosition(1, 6, 1)));
			ContrastAdjuster[] adjuster = { null };
			EventQueue.invokeAndWait(() -> {
				adjuster[0] = new ContrastAdjuster();
				adjuster[0].run("");
			});
			settle();
			Files.write(new File(f, "1/0/0/0").toPath(), new byte[9]);
			for (int n : new int[] { 15, 17, 19, 21, 23 }) its.getProcessor(n);
			check("beside B&C", "exception", fails(() -> imp.setPosition(1, 2, 1)));
			settle();
			Thread thread = (Thread) FailedStepTest.field(ContrastAdjuster.class, "thread").get(adjuster[0]);
			check("the thread of B&C", true, thread != null && thread.isAlive());
			EventQueue.invokeAndWait(adjuster[0]::close);
			settle();
			closed(imp);
		}

		/** Two windows on one stack, each at a lost slice of its own; and slices taken out of the stack, so that a lost one moves up. */
		private static void lostBeside() throws Exception {
			File f = new File(path, "beside.zarr");
			long[] shape = { 40, 40, 60 };
			int[] axes = { 2, 1, 0, -1, -1 };
			ZarrFixture.writeV2Zstd(f, shape, new long[] { 4, 40, 60 }, "{\"_ARRAY_DIMENSIONS\": [\"z\", \"y\", \"x\"]}");
			ImagePlus one = virtual(f), two = new ImagePlus("two", one.getStack());
			ij.ParallelVirtualStack its = (ij.ParallelVirtualStack) one.getStack();
			for (ImagePlus imp : new ImagePlus[] { one, two }) EventQueue.invokeAndWait(imp::show);
			one.setSlice(20);
			two.setSlice(32);
			settle();
			for (String lost : new String[] { "5/0/0", "8/0/0" }) Files.write(new File(f, lost).toPath(), new byte[9]); // (slices 21 to 24, 33 to 36)
			check("the first", "exception", fails(() -> one.setSlice(21)));
			check("the second", "exception", fails(() -> two.setSlice(33)));
			check("messages for both", 1, answered(its, true).size());
			check("both", "21: 0, 33: 0", one.getCurrentSlice() + ": " + one.getProcessor().get(2399) + ", " + two.getCurrentSlice() + ": " + two.getProcessor().get(2399));
			closed(two);
			closed(one);

			for (String way : new String[] { "Delete Slice", "a macro's Delete Slice", "a macro's Delete Slice at the first", "a macro's Delete Slice at the last", "a plugin's setStack" }) {
				boolean first = way.endsWith("first"), last = way.endsWith("last"), macro = way.contains("macro"), plugin = way.contains("plugin");
				f = new File(path, "delete" + way.replaceAll("[^a-zA-Z]", "") + ".zarr");
				ZarrFixture.writeV2Zstd(f, shape, new long[] { 1, 40, 60 }, "{\"_ARRAY_DIMENSIONS\": [\"z\", \"y\", \"x\"]}");
				ImagePlus imp = virtual(f);
				its = (ij.ParallelVirtualStack) imp.getStack();
				its.setMaxBlockPlanes(1);
				EventQueue.invokeAndWait(imp::show);
				int at = first ? 1 : last ? 40 : 20;
				imp.setSlice(at);
				imp.setDisplayRange(5, 5000);
				settle();
				for (int n : new int[] { 9, 12, 15, 30 }) its.getProcessor(n); // (so that the slices beside it are not held)
				Files.write(new File(f, (last ? 38 : at) + "/0/0").toPath(), new byte[9]);
				ImageStack stack = its;
				String end = fails(() -> {
					if (macro) {
						Object went = IJ.runMacro("selectImage(" + imp.getID() + "); run(\"Delete Slice\"); return \"went on\";");
						if (!"went on".equals(went)) throw new IllegalStateException("ended");
					}
					else if (plugin) {
						stack.deleteSlice(20);
						imp.setStack(stack);
					}
					else {
						IJ.run(imp, "Delete Slice", "");
					}
				});
				// (ImageJ goes on to the slice before the deleted one, if there is one)
				boolean stays = first || last || plugin;
				check(way, stays ? "exception" : "no exception", end);
				check(way + ", messages", plugin ? 1 : 0, answered(its, plugin).size());
				for (Frame x : Frame.getFrames()) if (x instanceof TextWindow && x.getTitle().equals("Exception")) EventQueue.invokeAndWait(x::dispose);
				check(way + ", slices", 39, imp.getStackSize());
				check(way + ", the slice", first ? 1 : last ? 39 : plugin ? 20 : 19, imp.getCurrentSlice());
				short[] is = (short[]) imp.getProcessor().getPixels();
				check(way + ", the picture", true, stays ? is[2399] == 0 : Arrays.equals(ZarrFixture.plane(shape, axes, 0, 18, 0), is));
				check(way + ", the range", "5.0 5000.0", imp.getDisplayRangeMin() + " " + imp.getDisplayRangeMax());
				check(way + ", locked", false, imp.isLocked());
				check(way + ", to be saved", !plugin, imp.changes);
				if (stays) check(way + ", the slice again", "exception", fails(() -> imp.setSlice(imp.getCurrentSlice())));
				imp.changes = false;
				closed(imp);
			}
		}

		/** Answers Multi Measure's dialog: all slices, and with a row for each or not (with one it has a thread of its own). */
		private static void allSlices(String what, boolean rows) throws Exception {
			Dialog d = dialog(5000);
			check(what + ", its dialog", true, d instanceof GenericDialog);
			GenericDialog gd = (GenericDialog) d;
			inItsLoop(() -> {
				((java.awt.Checkbox) gd.getCheckboxes().get(0)).setState(true);
				((java.awt.Checkbox) gd.getCheckboxes().get(1)).setState(rows);
				// (as a hand's, see lostToAButton)
				Toolkit.getDefaultToolkit().getSystemEventQueue().postEvent(new ActionEvent(gd.getButtons()[0], ActionEvent.ACTION_PERFORMED, "OK"));
			});
			FailedStepTest.until(() -> !gd.isShowing());
		}

		/**
		 * ImageJ drops what ends the ROI Manager's other buttons and a plugin's own, and files, a plot or rows are
		 * missing: a message and a line in the Log each time. The window's own steps and drawing stay at one for a cause.
		 */
		private static void lostToButtons() throws Exception {
			Thread.UncaughtExceptionHandler before = Thread.getDefaultUncaughtExceptionHandler();
			Thread.setDefaultUncaughtExceptionHandler((t, e) -> ENDED.add(t.getName() + ": " + e));
			try {
				for (String button : new String[] { "Multi Crop", "Multi Plot", "Draw", "Fill", "a plugin's", "Multi Measure" }) lostToAButton("a folder", button);
				// (which button it was is told before the file's kind matters: one of each sort)
				for (String button : new String[] { "Draw", "a plugin's" }) lostToAButton("a TIFF", button);
				lostUnderADialog();
				lostToAnothersCanvas();
				lostToOrthogonalViews();
				lostToAListener(false, false, false);
				lostToAListener(false, true, false);
				lostToAListener(false, true, true);
				lostToAListener(true, false, false);
			}
			finally {
				Thread.setDefaultUncaughtExceptionHandler(before);
			}
		}

		/** Presses the ROI Manager's button, as a hand does: by an ActionEvent. */
		private static void press(RoiManager rm, String button) {
			Button b = new Button(button);
			b.addActionListener(rm);
			Toolkit.getDefaultToolkit().getSystemEventQueue().postEvent(new ActionEvent(b, ActionEvent.ACTION_PERFORMED, button));
		}

		private static void lostToAButton(String kind, String button) throws Exception {
			boolean folder = kind.equals("a folder"), plugin = button.equals("a plugin's");
			File dir = new File(path, "button" + losts++ + (folder ? "" : ".tif")), crops = new File(path, "crops" + losts++);
			check("a folder for the crops", true, crops.mkdir());
			RoiManager rm = new RoiManager();
			for (int n : new int[] { 16, 21, 23 }) {
				Roi roi = new Roi(1, 1, 5, 5);
				roi.setPosition(n);
				rm.addRoi(roi);
			}
			ImagePlus imp = forty(kind, dir);
			ij.ParallelVirtualStack its = (ij.ParallelVirtualStack) imp.getStack();
			its.setReadAhead(false);
			EventQueue.invokeAndWait(imp::show);
			imp.setSlice(16);
			settle();
			// (slices 21 and 31; of a TIFF all but the first 16)
			for (String f : folder ? new String[] { "fca.tif", "fda.tif" } : new String[] { "" }) Files.delete((folder ? new File(dir, f) : dir).toPath());
			// (Java keeps the event under way only until garbage is collected, once a dialog has had others handled)
			AtomicInteger collected = new AtomicInteger();
			if (folder && button.startsWith("Multi")) FolderPlanes.readsForTests = i -> {
				if (i != 20) return;
				collected.incrementAndGet();
				System.gc();
			};
			try {
				for (int k = 0; k < (folder ? 3 : 2); k++) {
					String what = kind + ", the button " + button + ", time " + k;
					check(what + ", back", "no exception", fails(() -> imp.setSlice(16)));
					ENDED.clear();
					clearLog();
					ResultsTable.getResultsTable().reset();
					rm.deselect();
					WindowManager.setCurrentWindow(imp.getWindow());
					// (another file the second time: the cause is told by then)
					if (plugin) Plugin.press(imp, 16, k == 1 ? 31 : 21, 16);
					else press(rm, button);
					if (button.equals("Multi Measure")) allSlices(what, false);
					if (button.equals("Multi Crop")) {
						Dialog d = dialog(5000);
						check(what + ", its dialog", true, d instanceof GenericDialog);
						GenericDialog gd = (GenericDialog) d;
						inItsLoop(() -> {
							((TextField) gd.getStringFields().get(0)).setText(crops.getPath().replace('\\', '/') + "/");
							((java.awt.Checkbox) gd.getCheckboxes().get(0)).setState(false); // (show)
							((java.awt.Checkbox) gd.getCheckboxes().get(1)).setState(true); // (save)
							// (an event of its own, as a hand's: for Java it is the one under way as the button's work goes on)
							Toolkit.getDefaultToolkit().getSystemEventQueue().postEvent(new ActionEvent(gd.getButtons()[0], ActionEvent.ACTION_PERFORMED, "OK"));
						});
						FailedStepTest.until(() -> !gd.isShowing());
					}
					List<String> said = answered(its, true);
					check(what + ", messages: " + said, 1, said.size());
					checkLines(what + ", the Log: ", 1, "cannot be read any more");
					check(what + ", dropped: " + ENDED, 1, ENDED.size());
					if (plugin) check(what + ", rows", 1, ResultsTable.getResultsTable().size());
					if (button.equals("Multi Crop")) check(what + ", files", 0, crops.list().length);
					check(what + ", locked", false, imp.isLocked());
				}
			}
			finally {
				FolderPlanes.readsForTests = null;
			}
			if (folder && button.startsWith("Multi")) check(kind + ", the button " + button + ", garbage collected " + collected, true, collected.get() >= 3);
			// A hand that presses again as soon as the message is closed has its message too
			String[] with = { "a button", "a button", "a choice", "a slider", "the space bar" };
			for (int k = 0; k < (plugin ? 5 : 2) && !button.equals("Multi Crop") && !button.equals("Multi Measure"); k++) {
				if (k > 1) Plugin.press(with[k], imp, 16, 21, 16);
				else if (plugin) Plugin.press(imp, 16, 21, 16);
				else press(rm, button);
				Dialog one = dialog(5000);
				check(kind + ", the button " + button + ", at once, time " + k + ", with " + with[k], true, one != null);
				if (one == null) break;
				inItsLoop(one::dispose);
				FailedStepTest.until(() -> !one.isShowing());
			}
			check(kind + ", the button " + button + ", messages after that", 0, answered(its, false).size());
			// By hand after that, to a lost slice again and again: no message more
			ENDED.clear();
			for (int k = 0; k < 2 && plugin; k++) {
				check(kind + ", back by hand", "no exception", fails(() -> imp.setSlice(16)));
				tick(imp, 5);
				settle();
				check(kind + ", " + button + ", by hand, time " + k, "21, 0 messages, []", imp.getCurrentSlice() + ", " + answered(its, false).size() + " messages, " + ENDED);
			}
			EventQueue.invokeAndWait(() -> {
				rm.reset();
				rm.close();
			});
			imp.setOverlay(null);
			closed(imp);
			settle();
		}

		/** While Multi Crop's dialog is open all that the event thread does is done within the button's work: what another plugin does then brings no message for a cause that is told. The button's own work after it does. */
		private static void lostUnderADialog() throws Exception {
			File dir = new File(path, "dialog"), crops = new File(path, "cropsdialog");
			check("a folder for the crops", true, crops.mkdir());
			RoiManager rm = new RoiManager();
			for (int n : new int[] { 16, 21 }) {
				Roi roi = new Roi(1, 1, 5, 5);
				roi.setPosition(n);
				rm.addRoi(roi);
			}
			ImagePlus imp = forty("a folder", dir);
			ij.ParallelVirtualStack its = (ij.ParallelVirtualStack) imp.getStack();
			its.setReadAhead(false);
			EventQueue.invokeAndWait(imp::show);
			imp.setSlice(16);
			settle();
			Files.delete(new File(dir, "fca.tif").toPath()); // (slice 21)
			check("under a dialog, to the slice", "exception", fails(() -> imp.setSlice(21)));
			check("under a dialog, its message", 1, answered(its, true).size());
			// Multi Measure has locked the image before its dialog: another's step meanwhile leaves it so
			rm.deselect();
			imp.setSlice(16); // (at the empty slice it would say so before its dialog)
			WindowManager.setCurrentWindow(imp.getWindow());
			press(rm, "Multi Measure");
			Dialog all = dialog(5000);
			check("under Multi Measure's dialog, it", true, all instanceof GenericDialog);
			check("under Multi Measure's dialog, locked", true, imp.isLocked());
			ENDED.clear();
			Plugin.later(imp, 16, 21);
			for (int m = 0; m < 3; m++) EventQueue.invokeAndWait(() -> { });
			check("under Multi Measure's dialog, the plugin's step", 1, ENDED.size());
			check("under Multi Measure's dialog, still locked", true, imp.isLocked());
			inItsLoop(() -> Toolkit.getDefaultToolkit().getSystemEventQueue().postEvent(new ActionEvent(((GenericDialog) all).getButtons()[1], ActionEvent.ACTION_PERFORMED, "Cancel")));
			FailedStepTest.until(() -> !all.isShowing());
			settle();
			check("after Multi Measure's dialog, locked", false, imp.isLocked());
			rm.deselect();
			WindowManager.setCurrentWindow(imp.getWindow());
			press(rm, "Multi Crop");
			Dialog d = dialog(5000);
			check("under a dialog, it", true, d instanceof GenericDialog);
			GenericDialog gd = (GenericDialog) d;
			ENDED.clear();
			int messages = 0;
			for (int k = 0; k < 4; k++) {
				Plugin.later(imp, 16, 21);
				for (int m = 0; m < 3; m++) EventQueue.invokeAndWait(() -> { });
				for (Window w : Window.getWindows())
					if (w instanceof MessageDialog && w.isShowing()) {
						messages++;
						inItsLoop(w::dispose);
						FailedStepTest.until(() -> !w.isShowing());
					}
			}
			check("under a dialog, the plugin's steps", 4, ENDED.size());
			check("under a dialog, messages", 0, messages);
			inItsLoop(() -> {
				((TextField) gd.getStringFields().get(0)).setText(crops.getPath().replace('\\', '/') + "/");
				((java.awt.Checkbox) gd.getCheckboxes().get(0)).setState(false); // (show)
				((java.awt.Checkbox) gd.getCheckboxes().get(1)).setState(true); // (save)
				Toolkit.getDefaultToolkit().getSystemEventQueue().postEvent(new ActionEvent(gd.getButtons()[0], ActionEvent.ACTION_PERFORMED, "OK"));
			});
			FailedStepTest.until(() -> !gd.isShowing());
			check("after the dialog, messages", 1, answered(its, true).size());
			EventQueue.invokeAndWait(() -> {
				rm.reset();
				rm.close();
			});
			closed(imp);
			settle();
		}

		/** The window rests at the empty slice, and the first ROI is on it: no message in a macro's batch mode, though the macro's end ends that too; and one that names the file. */
		private static void lostWhereItRests() throws Exception {
			for (boolean tiff : new boolean[] { false, true }) {
				File f = new File(path, "rests" + (tiff ? ".tif" : ".zarr"));
				if (tiff) {
					TiffFixture.write(f, 60, 40, 40, 1, false);
					// (slice 21's pixels begin behind the file's end, by its directory: an error that names no file)
					try (RandomAccessFile file = new RandomAccessFile(f, "rw")) {
						file.seek(8 + 20 * (2 + 11 * 12 + 4) + 2 + 5 * 12);
						check("the directory's entry", 273, file.read() | file.read() << 8);
						file.skipBytes(6);
						file.write(new byte[] { 0, 0, 0, 0x7f });
					}
				}
				else ZarrFixture.writeV2Zstd(f, new long[] { 40, 40, 60 }, new long[] { 1, 40, 60 }, "{\"_ARRAY_DIMENSIONS\": [\"z\", \"y\", \"x\"]}");
				RoiManager rm = new RoiManager();
				for (int n : new int[] { 21, 3 }) {
					Roi roi = new Roi(1, 1, 5, 5);
					roi.setPosition(n);
					rm.addRoi(roi);
				}
				ImagePlus imp = virtual(f);
				ij.ParallelVirtualStack its = (ij.ParallelVirtualStack) imp.getStack();
				its.setMaxBlockPlanes(1);
				if (!tiff) Files.write(new File(f, "20/0/0").toPath(), new byte[9]);
				EventQueue.invokeAndWait(imp::show);
				settle();
				String what = tiff ? "a TIFF" : "a Zarr";
				check(what + ", to the slice", "exception", fails(() -> imp.setSlice(21)));
				check(what + ", its message", 1, answered(its, true).size());
				ENDED.clear();
				Thread.UncaughtExceptionHandler before = Thread.getDefaultUncaughtExceptionHandler();
				Thread.setDefaultUncaughtExceptionHandler((t, e) -> ENDED.add(t.getName() + ": " + e));
				try {
					clearLog();
					Object end = within(macro(imp, "setBatchMode(true); roiManager(\"Deselect\"); roiManager(\"Measure\");"), 10000);
					check(what + ", a macro in batch mode", false, "went on".equals(end));
					check(what + ", messages in batch mode", 0, answered(its, false).size());
					checkLog(what + ", the Log: ", f.getName());
					checkLog(what + ", the Log: ", "The macro that came to it was ended.");
					check(what + ", the slice", "21, 0, false", imp.getCurrentSlice() + ", " + imp.getProcessor().get(2399) + ", " + imp.isLocked());
					rm.deselect();
					WindowManager.setCurrentWindow(imp.getWindow());
					EventQueue.invokeLater(() -> rm.actionPerformed(new ActionEvent(rm, ActionEvent.ACTION_PERFORMED, "Measure")));
					List<String> said = answered(its, true);
					check(what + ", the button's message: " + said, true, said.size() == 1 && said.get(0).contains("Slice 21: ") && said.get(0).contains(f.getName()));
				}
				finally {
					Thread.setDefaultUncaughtExceptionHandler(before);
				}
				EventQueue.invokeAndWait(() -> {
					rm.reset();
					rm.close();
				});
				closed(imp);
				settle();
			}
		}

		/** Delete Slice by the menu shows the lost slice that moves up only on its way to another: nothing is said until somebody goes there. */
		private static void lostBesideTheDeleted() throws Exception {
			for (int kind = 0; kind < 3; kind++) {
				boolean hyper = kind == 1, last = kind == 2;
				String what = hyper ? "a hyperstack" : last ? "a stack whose last slice is lost" : "a stack";
				File f = new File(path, "deleted" + kind + ".zarr");
				long[] shape = hyper ? new long[] { 2, 12, 40, 60 } : new long[] { 40, 40, 60 };
				ZarrFixture.writeV2Zstd(f, shape, hyper ? new long[] { 1, 1, 40, 60 } : new long[] { 1, 40, 60 }, hyper ? "{\"_ARRAY_DIMENSIONS\": [\"t\", \"z\", \"y\", \"x\"]}" : "{\"_ARRAY_DIMENSIONS\": [\"z\", \"y\", \"x\"]}");
				ImagePlus imp = virtual(f);
				ij.ParallelVirtualStack its = (ij.ParallelVirtualStack) imp.getStack();
				its.setMaxBlockPlanes(1);
				EventQueue.invokeAndWait(imp::show);
				int at = hyper ? 4 : last ? 39 : 20;
				imp.setPosition(1, at, 1); // (in a hyperstack setSlice would leave its z, which is deleted, at 1)
				settle();
				check(what + ", frames", hyper ? 2 : 1, imp.getNFrames());
				for (int n : new int[] { 9, 12, 15, 22 }) its.getProcessor(n); // (so that the one beside it is not held)
				Files.write(new File(f, (hyper ? "0/" : "") + at + "/0/0").toPath(), new byte[9]);
				clearLog();
				WindowManager.setCurrentWindow(imp.getWindow());
				new Executer("Delete Slice", null);
				if (hyper) {
					Dialog d = dialog(5000);
					check(what + ", its dialog", true, d instanceof GenericDialog);
					GenericDialog gd = (GenericDialog) d;
					inItsLoop(() -> gd.actionPerformed(new ActionEvent(gd.getButtons()[0], ActionEvent.ACTION_PERFORMED, "OK")));
				}
				check(what + ", deleted", true, FailedStepTest.until(() -> imp.getStackSize() == (hyper ? 22 : 39) && !imp.isLocked()));
				List<String> said = answered(its, false);
				check(what + ", messages: " + said, 0, said.size());
				check(what + ", the Log: " + IJ.getLog(), false, String.valueOf(IJ.getLog()).contains("Reading the Zarr failed"));
				check(what + ", the slice", hyper ? 1 : at - 1, imp.getCurrentSlice());
				short[] is = (short[]) imp.getProcessor().getPixels(), good = ZarrFixture.plane(shape, hyper ? new int[] { 3, 2, 1, -1, 0 } : new int[] { 2, 1, 0, -1, -1 }, 0, hyper ? 0 : at - 2, 0);
				check(what + ", the picture's first and last pixel", good[0] + ", " + good[2399], is[0] + ", " + is[2399]);
				check(what + ", the picture", true, Arrays.equals(good, is));
				check(what + ", to the lost one", "exception", fails(() -> imp.setSlice(at)));
				said = answered(its, true);
				check(what + ", messages there: " + said, 1, said.size());
				imp.changes = false;
				closed(imp);
				settle();
			}
		}

		/** Add Slice, which adds nothing to a virtual stack, and Delete Slice where the window is not made anew stay at the lost slice: it is told of, and a macro that goes there is ended. */
		private static void lostWhereItStays() throws Exception {
			for (boolean add : new boolean[] { true, false }) {
				String what = add ? "Alt with Add Slice" : "Delete Slice (frame)";
				File f = new File(path, "stays" + add + ".zarr");
				ZarrFixture.writeV2Zstd(f, new long[] { 40, 40, 60 }, new long[] { 1, 40, 60 }, "{\"_ARRAY_DIMENSIONS\": [\"z\", \"y\", \"x\"]}");
				ImagePlus imp = virtual(f);
				ij.ParallelVirtualStack its = (ij.ParallelVirtualStack) imp.getStack();
				its.setMaxBlockPlanes(1);
				if (!add) imp.setDimensions(1, 4, 10); // (in a plain stack's window: it is at frame 1 for ImageJ)
				EventQueue.invokeAndWait(imp::show);
				settle();
				imp.setSlice(add ? 19 : 20);
				settle();
				for (int n : new int[] { 9, 12, 15, 30 }) its.getProcessor(n); // (so that the lost one is not held)
				Files.write(new File(f, (add ? 19 : 23) + "/0/0").toPath(), new byte[9]);
				int messages = 0;
				WindowManager.setCurrentWindow(imp.getWindow());
				if (add) {
					tick(imp, 1);
					messages += answered(its, true).size();
					IJ.setKeyDown(KeyEvent.VK_ALT);
					try {
						new Executer("Add Slice", null);
						sleep(700);
					}
					finally {
						IJ.setKeyUp(KeyEvent.VK_ALT);
					}
				}
				else {
					imp.setOpenAsHyperStack(true);
					new Executer("Delete Slice", null);
					Dialog d = dialog(5000);
					check(what + ", its dialog", true, d instanceof GenericDialog);
					GenericDialog gd = (GenericDialog) d;
					inItsLoop(() -> {
						((java.awt.Choice) gd.getChoices().get(0)).select("frame");
						gd.actionPerformed(new ActionEvent(gd.getButtons()[0], ActionEvent.ACTION_PERFORMED, "OK"));
					});
					check(what + ", deleted", true, FailedStepTest.until(() -> imp.getStackSize() == 36 && !imp.isLocked()));
				}
				messages += answered(its, !add).size();
				check(what + ", messages", 1, messages);
				check(what + ", the slice", "20, 0", imp.getCurrentSlice() + ", " + imp.getProcessor().get(2399));
				check(what + ", a macro there", false, "went on".equals(within(macro(imp, "setSlice(20);"), 10000)));
				answered(its, false);
				imp.changes = false;
				closed(imp);
				settle();
			}
		}

		/** A plugin that goes to the slice shown whenever the window is the active one or the mouse comes to it, as closing a message makes it: that brings no second message, however often it goes there, also if the read takes long to fail (slow). */
		private static void lostToAListener(boolean mouse, boolean later, boolean slow) throws Exception {
			File dir = new File(path, "listener" + mouse + later + slow);
			ImagePlus imp = forty("a folder", dir);
			ij.ParallelVirtualStack its = (ij.ParallelVirtualStack) imp.getStack();
			its.setReadAhead(false);
			EventQueue.invokeAndWait(imp::show);
			imp.setSlice(16);
			settle();
			Files.delete(new File(dir, "fca.tif").toPath()); // (slice 21)
			AtomicInteger times = Plugin.follow(imp, mouse, later), slept = new AtomicInteger();
			if (slow) FolderPlanes.readsForTests = i -> {
				if (i != 20) return;
				slept.incrementAndGet();
				sleep(1500);
			};
			int messages = 0;
			try {
				tick(imp, 5);
				for (Dialog d; messages < 5 && (d = dialog(messages == 0 ? 10000 : 700)) != null; ) {
					messages++;
					Dialog one = d;
					inItsLoop(one::dispose);
					FailedStepTest.until(() -> !one.isShowing());
					// (what the system sends then: on Windows more than one, here maybe none. Activated only after its end as
					// such, or Java, for which it may be the active one still, takes no notice)
					Component on = mouse ? imp.getCanvas() : imp.getWindow();
					for (int k = 0; k < 2; k++)
						for (int id : mouse ? new int[] { MouseEvent.MOUSE_ENTERED, MouseEvent.MOUSE_MOVED } : new int[] { WindowEvent.WINDOW_DEACTIVATED, WindowEvent.WINDOW_ACTIVATED })
							Toolkit.getDefaultToolkit().getSystemEventQueue().postEvent(mouse ? new MouseEvent(on, id, System.currentTimeMillis(), 0, 5 + k, 5, 0, false) : new WindowEvent((Window) on, id));
					// (until these are through, those that they hand on, and the message that those would bring)
					for (int k = 0; k < 3; k++) EventQueue.invokeAndWait(() -> { });
				}
			}
			finally {
				FolderPlanes.readsForTests = null;
			}
			String what = "a listener" + (mouse ? " to the mouse" : "") + (later ? " by invokeLater" : "") + (slow ? ", slow to fail" : "");
			check(what + ", called " + times, true, times.get() > 1);
			if (slow) check(what + ", reads that took long: " + slept, true, slept.get() > 2);
			check(what + ", messages", 1, messages);
			answered(its, false);
			closed(imp);
			settle();
		}

		/** Orthogonal Views goes to the slices on the event thread, but as the user moves about: one message for a cause. */
		private static void lostToOrthogonalViews() throws Exception {
			File dir = new File(path, "orthogonal");
			ImagePlus imp = forty("a folder", dir);
			ij.ParallelVirtualStack its = (ij.ParallelVirtualStack) imp.getStack();
			its.setReadAhead(false);
			EventQueue.invokeAndWait(imp::show);
			WindowManager.setCurrentWindow(imp.getWindow());
			within(later(() -> {
				new Orthogonal_Views().run("");
				return null;
			}), 10000);
			settle();
			Orthogonal_Views views = Orthogonal_Views.getInstance();
			check("Orthogonal Views", true, views != null);
			ImagePlus xz = views.getXZImage();
			check("its picture", true, xz != null && FailedStepTest.until(() -> xz.getWindow() != null));
			for (String f : new String[] { "fca.tif", "fda.tif" }) Files.delete(new File(dir, f).toPath()); // (slices 21 and 31)
			for (int n = 1; n <= 40; n++) if (n < 17 || n > 34) its.getProcessor(n); // (so that they are not held)
			int messages = 0;
			StringBuilder at = new StringBuilder();
			for (int k = 0; k < 4; k++) {
				click(xz.getCanvas(), 5, xz.getCanvas().screenY(5));
				settle();
				click(xz.getCanvas(), 5, xz.getCanvas().screenY(k % 2 == 0 ? 20 : 30));
				settle();
				messages += answered(its, k == 0).size();
				at.append(imp.getCurrentSlice()).append(' ');
			}
			check("Orthogonal Views, the slices and messages", "21 31 21 31 1", at.toString() + messages);
			closed(imp);
			settle();
		}

		/** A composite in a window with another plugin's canvas, whose class is on the way of each drawing: no message for each. */
		private static void lostToAnothersCanvas() throws Exception {
			File f = new File(path, "canvas.zarr");
			ZarrFixture.writeV2Zstd(f, new long[] { 2, 12, 40, 60 }, new long[] { 1, 4, 40, 60 }, "{\"_ARRAY_DIMENSIONS\": [\"c\", \"z\", \"y\", \"x\"]}");
			ImagePlus read = virtual(f);
			ij.ParallelVirtualStack its = (ij.ParallelVirtualStack) read.getStack();
			CompositeImage imp = read instanceof CompositeImage ? (CompositeImage) read : new CompositeImage(read, IJ.COMPOSITE);
			imp.setDisplayMode(IJ.COMPOSITE);
			EventQueue.invokeAndWait(() -> new StackWindow(imp, new Plugin.Canvas(imp)));
			settle();
			Files.write(new File(f, "1/1/0/0").toPath(), new byte[9]); // (channel 2, z 5 to 8)
			int messages = 0;
			for (int k = 0; k < 4; k++) {
				check("a composite, back", "no exception", fails(() -> imp.setPosition(1, 4, 1)));
				check("a composite, the step", "exception", fails(() -> imp.setPosition(1, 5, 1)));
				messages += answered(its, k == 0).size();
				check("a composite, z", 5, imp.getZ());
				for (int r = 0; r < 3; r++) {
					// (as after B&C: its channels are read again at the next drawing)
					FailedStepTest.field(CompositeImage.class, "cip").set(imp, null);
					FailedStepTest.field(ImagePlus.class, "img").set(imp, null);
					imp.getCanvas().repaint();
					settle();
					messages += answered(its, false).size();
				}
			}
			check("another's canvas, messages", 1, messages);
			closed(imp);
			settle();
		}

		/** A plugin's own stack around the opened one, in a window: a message each time that a step of it fails, and an empty slice if the plugin hands our planes on. */
		private static void lostWithinAnother() throws Exception {
			Thread.UncaughtExceptionHandler before = Thread.getDefaultUncaughtExceptionHandler();
			Thread.setDefaultUncaughtExceptionHandler((t, e) -> ENDED.add(t.getName() + ": " + e));
			try {
				for (int way = 0; way < 3; way++) {
					File dir = new File(path, "around" + way);
					ij.ParallelVirtualStack its = (ij.ParallelVirtualStack) forty("a folder", dir).getStack();
					its.setReadAhead(false);
					ImagePlus imp = new ImagePlus("around", new Plugin.Around(its, way));
					EventQueue.invokeAndWait(imp::show);
					settle();
					File lost = new File(dir, "fca.tif"); // (slice 21)
					byte[] was = Files.readAllBytes(lost.toPath());
					Files.delete(lost.toPath());
					for (int k = 0; k < 3; k++) {
						String what = "a stack around, way " + way + ", time " + k;
						check(what + ", back", "no exception", fails(() -> imp.setSlice(20)));
						tick(imp, 1);
						List<String> said = answered(its, true);
						check(what + ", messages: " + said, 1, said.size());
						if (!said.isEmpty()) check(what + ", what it says: " + said, true, said.get(0).contains("fca.tif") && said.get(0).contains(way == 0 ? "shows an empty plane" : "may still show the plane before"));
						check(what + ", the slice", 21, imp.getCurrentSlice());
						if (way == 0) check(what + ", as data", "exception", fails(() -> Plugin.mean(imp)));
					}
					// (the plugin may give out other pixels than the file's: they are not put in their place)
					Files.write(lost.toPath(), was);
					if (way == 0) {
						check("a stack around, the file is back, as data", "exception", fails(() -> Plugin.mean(imp)));
						// (nothing is read: a plugin whose errors are dropped has its line in the Log all the same, and no other message)
						clearLog();
						for (int k = 0; k < 2; k++) EventQueue.invokeAndWait(() -> {
							try {
								Plugin.mean(imp);
								check("a stack around, on the event thread", "exception", "no exception");
							}
							catch (IllegalStateException e) {
								// (as it is to be)
							}
						});
						checkLines("a stack around, the Log: ", 2, "fca\\.tif cannot be read any more");
						check("a stack around, messages on the event thread", 0, answered(its, false).size());
					}
					check("a stack around, on", "no exception", fails(() -> imp.setSlice(22)));
					check("a stack around, on, its plane", 22, imp.getProcessor().get(5));
					closed(imp);
				}
			}
			finally {
				Thread.setDefaultUncaughtExceptionHandler(before);
			}
		}

		/**
		 * Who takes the pixels of an empty slice (across) and why it stays empty (down): the file read again and still gone, the
		 * pause after a read that was slow to fail, a stack that a plugin has around ours, the slice deleted from the stack since,
		 * the stack itself gone, and no memory for the plane though the file is back. Only the first and the last read anything,
		 * but each has to end as it does: the macro, script or plugin ended, as many lines in the Log and messages, no lock left,
		 * nothing measured or made. Each of the 48 can exist: those of the stack gone by an image that a plugin made of the
		 * processor alone.
		 */
		private static void lostByEveryWay() throws Exception {
			String[] ways = { "getValue(\"Mean\");", "run(\"Measure\");", "run(\"Duplicate...\", \"title=copy\");", "run(\"Invert\", \"slice\");", "roiManager(\"Measure\");",
				"a script's IJ.run", "a plugin's getProcessor()", "a plugin's button" };
			String[] first = new String[ways.length];
			Thread.UncaughtExceptionHandler before = Thread.getDefaultUncaughtExceptionHandler();
			Thread.setDefaultUncaughtExceptionHandler((t, e) -> ENDED.add(t.getName() + ": " + e));
			RoiManager rm = new RoiManager();
			rm.addRoi(new Roi(1, 1, 5, 5)); // (of no slice: it is measured where the image is)
			try {
				for (String reason : new String[] { "read again", "the pause", "a stack around", "the slice deleted", "the stack gone", "no memory" }) {
					File dir = new File(path, "ways" + losts++);
					ImagePlus opened = forty("a folder", dir);
					ij.ParallelVirtualStack its = (ij.ParallelVirtualStack) opened.getStack();
					its.setReadAhead(false);
					ImagePlus steps = reason.equals("a stack around") ? new ImagePlus("around", new Plugin.Around(its, 0)) : opened;
					EventQueue.invokeAndWait(steps::show);
					steps.setSlice(20);
					settle();
					Files.delete(new File(dir, "fca.tif").toPath()); // (slice 21)
					tick(steps, 1);
					check(reason + ", the step's message", 1, answered(its, true).size());
					ImageProcessor ip = (ImageProcessor) FailedStepTest.field(ImagePlus.class, "ip").get(steps);
					Object lost = UnreadPlane.emptyOf(ip).empty;
					if (reason.equals("the pause")) FailedStepTest.field(lost.getClass(), "until").set(lost, System.nanoTime() + 3_600_000_000_000L);
					if (reason.equals("the slice deleted")) its.deleteSlice(21);
					if (reason.equals("no memory")) {
						Files.copy(new File(dir, "fcb.tif").toPath(), new File(dir, "fca.tif").toPath());
						HeapFit.allocatedForTests = new ArrayList<java.lang.ref.WeakReference<Object>>() {
							private static final long serialVersionUID = 1L;

							@Override
							public boolean add(java.lang.ref.WeakReference<Object> plane) {
								throw new OutOfMemoryError("Java heap space");
							}
						};
					}
					ImagePlus imp = steps;
					if (reason.equals("the stack gone")) {
						((java.lang.ref.WeakReference<?>) FailedStepTest.field(lost.getClass(), "stack").get(lost)).clear();
						imp = new ImagePlus("alone", ip);
						EventQueue.invokeAndWait(imp::show);
						settle();
					}
					for (int k = 0; k < ways.length; k++) {
						String end = endOf(ways[k], imp, its);
						if (first[k] == null) first[k] = end;
						check(reason + ", " + ways[k], first[k], end);
						check(reason + ", " + ways[k] + ", nothing taken", true, end.contains(", 0 rows, 0 images more, unlocked, empty"));
						check(reason + ", " + ways[k] + ", went on", false, end.startsWith("went on"));
					}
					HeapFit.allocatedForTests = null;
					closed(imp);
					if (imp != steps) closed(steps);
				}
				System.out.println(String.join("\n", first));
				check("a macro's run", "ended, 1 lines, 1 of a macro's end, messages []", first[1].split(", dropped")[0]);
				check("a macro's roiManager", true, first[4].startsWith("ended, 1 lines, 1 of a macro's end, messages [Slice N: "));
				check("a plugin's button", true, first[7].startsWith("pressed, 1 lines, 0 of a macro's end, messages [Slice N: ") && first[7].contains("dropped 1"));
			}
			finally {
				HeapFit.allocatedForTests = null;
				Thread.setDefaultUncaughtExceptionHandler(before);
				EventQueue.invokeAndWait(() -> {
					rm.reset();
					rm.close();
				});
			}
		}

		/** Without memory it is the same but for the reason named. */
		private static String asIfGone(String text) {
			return text.replace("fca.tif: Not enough memory to read the plane: The heap ran short while 1 planes were allocated; they have been dropped", "fca.tif cannot be read any more: since it was opened it was moved, renamed or deleted, or its disk cannot be reached");
		}

		/** What becomes of it, and of all that it could leave behind. */
		private static String endOf(String way, ImagePlus imp, ij.ParallelVirtualStack its) throws Exception {
			clearLog();
			ENDED.clear();
			ResultsTable.getResultsTable().reset();
			imp.deleteRoi();
			WindowManager.setCurrentWindow(imp.getWindow());
			int images = WindowManager.getImageCount();
			Object end;
			if (way.endsWith(";")) end = within(macro(imp, way), 10000);
			else if (way.endsWith("IJ.run")) end = within(later(() -> {
				IJ.run(imp, "Measure", "");
				return "went on";
			}), 10000);
			else if (way.endsWith("getProcessor()")) end = within(later(() -> "went on with " + Plugin.first(imp)), 10000);
			else {
				Plugin.pressHere(imp);
				settle();
				end = "pressed";
			}
			// (what ImageJ drops has its message as that is asked for on the event thread)
			List<String> messages = new ArrayList<String>();
			for (String m : answered(its, false)) messages.add(asIfGone(m).replaceAll("(?s).*?Slice \\d+: ", "Slice N: ").replaceAll("\\s+", " "));
			linesCame();
			String log = asIfGone(String.valueOf(IJ.getLog()));
			for (Frame x : Frame.getFrames()) if (x instanceof TextWindow && x.getTitle().equals("Exception")) EventQueue.invokeAndWait(x::dispose);
			short[] pixels = (short[]) UnreadPlane.raw((ImageProcessor) FailedStepTest.field(ImagePlus.class, "ip").get(imp));
			String is = (end instanceof Throwable ? "an exception" : end == null || way.endsWith(";") && !"went on".equals(end) ? "ended" : end) + ", " + (log.split("cannot be read any more", -1).length - 1) + " lines, "
				+ (log.split("was ended\\.", -1).length - 1) + " of a macro's end, messages " + messages + ", dropped " + ENDED.size() + ", " + ResultsTable.getResultsTable().size() + " rows, "
				+ (WindowManager.getImageCount() - images) + " images more, " + (imp.isLocked() ? "locked" : "unlocked") + ", " + (pixels[2399] == 0 ? "empty" : "changed");
			if (imp.isLocked()) imp.unlock(); // (or the next would wait)
			imp.changes = false;
			return is;
		}

		/** Fiji's tools follow an image by a wheel listener that comes before ImageJ's and asks for the processor: it takes no pixels, and gets no error, which would keep the wheel at the slice. */
		private static void lostToFijisTools() throws Exception {
			File dir = new File(path, "followed");
			ImagePlus imp = forty("a folder", dir);
			ij.ParallelVirtualStack its = (ij.ParallelVirtualStack) imp.getStack();
			its.setReadAhead(false);
			EventQueue.invokeAndWait(imp::show);
			imp.setSlice(19);
			settle();
			ScrollbarWithLabel slider = (ScrollbarWithLabel) FailedStepTest.field(StackWindow.class, "zSelector").get(imp.getWindow());
			SliceObserver follows = new SliceObserver(imp, (Scrollbar) FailedStepTest.field(ScrollbarWithLabel.class, "bar").get(slider));
			AbstractTool.start(imp.getWindow(), e -> { });
			Files.delete(new File(dir, "fca.tif").toPath()); // (slice 21)
			StringBuilder at = new StringBuilder();
			int messages = 0;
			for (int by : new int[] { 1, 1, 1, 1, -1, -1, -1 }) {
				tick(imp, by);
				settle();
				at.append(imp.getCurrentSlice()).append(' ');
				// (a message keeps the window from the next turn)
				if (imp.getCurrentSlice() == 21) messages += answered(its, messages == 0).size();
			}
			// (with a ROI drawn, after a jump)
			tick(imp, 1);
			check("at the lost slice", true, FailedStepTest.until(() -> imp.getCurrentSlice() == 21));
			settle();
			LOI_Interpolator_Tool loi = new LOI_Interpolator_Tool();
			loi.sliceChanged(imp);
			check("the LOI Interpolator Tool", "one ", loi.seen.toString());
			for (Plugin.Tracks tool : new Plugin.Tracks[] { new Plugin.Tracks(), new Plugin.TracksToo() }) {
				follows.tool = tool;
				check("a plugin's tool that reads", "exception", fails(follows::tell, "fca.tif cannot be read any more"));
				check("what it got", "", tool.got.toString());
			}
			check("one of Fiji's, by itself", "exception", fails(() -> loi.reads(imp), "fca.tif cannot be read any more"));
			messages += answered(its, false).size();
			check("the wheel", "20 21 22 23 22 21 20 ", at.toString());
			FailedStepTest.until(() -> follows.seen.length() >= 27);
			check("the tool saw", "19 20 21 22 23 22 21 20 21 ", follows.seen.toString());
			check("the messages", 1, messages);
			closed(imp);
		}

		/**
		 * A plugin's listener that reads the pixels as the window goes over a lost slice gets the error, and no zeros. The window goes on by
		 * the wheel, the slider, a key and Play, and the image is not left locked. But one that is told before ImageJ is (of the wheel, once a
		 * tool of Fiji's has started) keeps ImageJ from that event: this one way stays, with a message each time, and the others leave. Nor is a
		 * second listener behind it told of that slice.
		 */
		private static void lostToReaders() throws Exception {
			Thread.UncaughtExceptionHandler before = Thread.getDefaultUncaughtExceptionHandler();
			Thread.setDefaultUncaughtExceptionHandler((t, e) -> ENDED.add(t.getName() + ": " + e));
			try {
				for (String kind : new String[] { "an image listener", "the wheel, behind", "the wheel, before", "the slider, behind", "the slider, before", "a key, behind", "a key, before", "a mouse listener", "a ROI listener" }) {
					File dir = new File(path, "readers" + losts++);
					ImagePlus imp = forty("a folder", dir);
					ij.ParallelVirtualStack its = (ij.ParallelVirtualStack) imp.getStack();
					its.setReadAhead(false);
					EventQueue.invokeAndWait(imp::show);
					imp.setSlice(20);
					settle();
					Scrollbar slider = (Scrollbar) FailedStepTest.field(ScrollbarWithLabel.class, "bar").get(FailedStepTest.field(StackWindow.class, "zSelector").get(imp.getWindow()));
					Plugin.Reader reads = new Plugin.Reader(imp, true), second = new Plugin.Reader(imp, false);
					listens(kind, imp, slider, reads, second);
					Files.delete(new File(dir, "fca.tif").toPath()); // (slice 21)
					told(kind, imp, slider, reads, second, "20");
					tick(imp, 1);
					check(kind + ", at the lost slice", true, FailedStepTest.until(() -> imp.getCurrentSlice() == 21));
					settle();
					answered(its, true);
					told(kind, imp, slider, reads, second, "error");
					answered(its, false);
					for (String by : new String[] { "the wheel", "the slider", "a key" }) {
						boolean stays = kind.equals(by + ", before");
						imp.setSlice(19);
						settle();
						StringBuilder at = new StringBuilder();
						int messages = 0;
						for (int step : new int[] { 1, 1, 1, 1, -1, -1, -1 }) {
							int from = imp.getCurrentSlice(), to = from + step;
							boolean stuck = stays && from == 21;
							if (by.equals("the wheel")) tick(imp, step);
							else if (by.equals("the slider")) slides(slider, to);
							else presses(imp, step > 0 ? KeyEvent.VK_PERIOD : KeyEvent.VK_COMMA, step > 0 ? '.' : ',');
							FailedStepTest.until(() -> imp.getCurrentSlice() == to, stuck ? 300 : 5000);
							// (ImageJ has the slice's number before it reads the slice, with the image's lock, by a key and the slider in a thread of its own)
							synchronized (imp) { }
							settle();
							at.append(imp.getCurrentSlice()).append(' ');
							if (kind.endsWith("mouse listener") || kind.endsWith("ROI listener")) tells(kind, imp, slider);
							settle();
							// (a message keeps the window from the next event)
							if (stuck || isToCome(its)) messages += answered(its, stuck).size();
						}
						check(kind + ", " + by + ", it got " + reads.got, stays ? "20 21 21 21 21 21 21 " : "20 21 22 23 22 21 20 ", at.toString());
						if (stays) check(kind + ", messages of " + messages, true, messages >= 5);
						check(kind + ", " + by + ", locked", false, imp.isLocked());
					}
					// Play, over the lost slice and on
					imp.setSlice(19);
					IJ.doCommand(imp, "Start Animation [\\]");
					check(kind + ", Play", true, FailedStepTest.until(() -> imp.getCurrentSlice() > 23));
					((StackWindow) imp.getWindow()).setAnimate(false);
					settle();
					check(kind + ", no zeros: " + reads.got, false, reads.got.contains("0"));
					ImagePlus.removeImageListener(reads);
					ImagePlus.removeImageListener(second);
					Roi.removeRoiListener(reads);
					Roi.removeRoiListener(second);
					answered(its, false);
					closed(imp);
				}
			}
			finally {
				Thread.setDefaultUncaughtExceptionHandler(before);
			}
		}

		/** Has the two listen, the second behind the first, both behind ImageJ's own listener or before it. */
		private static void listens(String kind, ImagePlus imp, Scrollbar slider, Plugin.Reader reads, Plugin.Reader second) {
			boolean first = kind.endsWith("before");
			AdjustmentListener[] sliders = slider.getAdjustmentListeners();
			KeyListener[] keys = imp.getCanvas().getKeyListeners();
			check("ImageJ's own listeners", true, sliders.length > 0 && Arrays.asList(keys).contains(IJ.getInstance()));
			if (first && kind.startsWith("the slider")) for (AdjustmentListener l : sliders) slider.removeAdjustmentListener(l);
			if (first && kind.startsWith("a key")) for (KeyListener l : keys) imp.getCanvas().removeKeyListener(l);
			for (Plugin.Reader r : new Plugin.Reader[] { reads, second }) {
				if (kind.equals("an image listener")) ImagePlus.addImageListener(r);
				else if (kind.startsWith("the wheel")) imp.getWindow().addMouseWheelListener(r);
				else if (kind.startsWith("the slider")) slider.addAdjustmentListener(r);
				else if (kind.startsWith("a key")) imp.getCanvas().addKeyListener(r);
				else if (kind.equals("a mouse listener")) imp.getCanvas().addMouseMotionListener(r);
				else Roi.addRoiListener(r);
			}
			if (first && kind.startsWith("the wheel")) AbstractTool.start(imp.getWindow(), e -> { });
			if (first && kind.startsWith("the slider")) for (AdjustmentListener l : sliders) slider.addAdjustmentListener(l);
			if (first && kind.startsWith("a key")) for (KeyListener l : keys) imp.getCanvas().addKeyListener(l);
		}

		/** An event of the kind that leaves the image where it is, so that the slice at which the listener reads is certain: what it gets, and whether the second one is told. */
		private static void told(String kind, ImagePlus imp, Scrollbar slider, Plugin.Reader reads, Plugin.Reader second, String expected) throws Exception {
			settle();
			reads.got.clear();
			second.got.clear();
			tells(kind, imp, slider);
			check(kind + ", asked", true, FailedStepTest.until(() -> !reads.got.isEmpty()));
			settle();
			check(kind + ", it gets", "[" + expected + "]", new TreeSet<String>(reads.got).toString());
			check(kind + ", the second is told after " + expected, !expected.equals("error"), !second.got.isEmpty());
		}

		private static void tells(String kind, ImagePlus imp, Scrollbar slider) {
			if (kind.equals("an image listener")) EventQueue.invokeLater(imp::updateAndDraw);
			else if (kind.startsWith("the wheel")) tick(imp, 0);
			else if (kind.startsWith("the slider")) slides(slider, imp.getCurrentSlice());
			else if (kind.startsWith("a key")) presses(imp, KeyEvent.VK_F13, KeyEvent.CHAR_UNDEFINED);
			else if (kind.equals("a mouse listener")) Toolkit.getDefaultToolkit().getSystemEventQueue().postEvent(new MouseEvent(imp.getCanvas(), MouseEvent.MOUSE_MOVED, System.currentTimeMillis(), 0, 5, 5, 0, false));
			else EventQueue.invokeLater(() -> imp.setRoi(new Roi(5, 5, 9, 9)));
		}

		private static void slides(Scrollbar slider, int to) {
			EventQueue.invokeLater(() -> {
				slider.setValue(to);
				slider.dispatchEvent(new AdjustmentEvent(slider, AdjustmentEvent.ADJUSTMENT_VALUE_CHANGED, AdjustmentEvent.TRACK, to));
			});
		}

		private static void presses(ImagePlus imp, int code, char c) {
			WindowManager.setCurrentWindow(imp.getWindow());
			Toolkit.getDefaultToolkit().getSystemEventQueue().postEvent(new Key(imp.getCanvas(), code, c));
		}

		/** A key's event, and the current one as it is handled, that goes to its component whether that has the focus or not (without a window manager none has it after a message). */
		private static final class Key extends KeyEvent implements ActiveEvent {
			private static final long serialVersionUID = 1L;

			Key(Component to, int code, char c) {
				super(to, KEY_PRESSED, System.currentTimeMillis(), 0, code, c);
			}

			@Override
			public void dispatch() {
				KeyboardFocusManager.getCurrentKeyboardFocusManager().redispatchEvent((Component) getSource(), this);
			}
		}

		/** ImageJ's Pixel Inspector is told of each change as plugins are, and only shows: it goes on, and has the values of a slice that can be read. */
		private static void lostToImageJsListener() throws Exception {
			Thread.UncaughtExceptionHandler before = Thread.getDefaultUncaughtExceptionHandler();
			Thread.setDefaultUncaughtExceptionHandler((t, e) -> ENDED.add(t.getName() + ": " + e));
			try {
				File dir = new File(path, "inspected");
				ImagePlus imp = forty("a folder", dir);
				ij.ParallelVirtualStack its = (ij.ParallelVirtualStack) imp.getStack();
				its.setReadAhead(false);
				EventQueue.invokeAndWait(imp::show);
				imp.setSlice(20);
				settle();
				Files.delete(new File(dir, "fca.tif").toPath()); // (slice 21)
				ENDED.clear();
				EventQueue.invokeAndWait(() -> new ij.plugin.tool.PixelInspectionTool().mousePressed(imp, new MouseEvent(imp.getCanvas(), MouseEvent.MOUSE_PRESSED, 0, 0, 30, 20, 1, false)));
				Frame inspector = null;
				for (Frame f : Frame.getFrames()) if (f.isShowing() && f.getClass().getName().equals("ij.plugin.tool.PixelInspector")) inspector = f;
				check("the Pixel Inspector", true, inspector != null);
				Frame shown = inspector;
				for (int n = 20; n <= 22; n++) {
					if (n > 20) tick(imp, 1);
					int messages = answered(its, n == 21).size(), at = n;
					check("messages at " + n, n == 21 ? 1 : 0, messages);
					check("the Pixel Inspector at " + n + " shows its value", true, FailedStepTest.until(() -> labels(shown).contains(at == 21 ? "0" : "" + at)));
				}
				check("the exceptions", "[]", ENDED.toString());
				EventQueue.invokeAndWait(() -> ((ij.plugin.frame.PlugInFrame) shown).close());
				closed(imp);
			}
			finally {
				Thread.setDefaultUncaughtExceptionHandler(before);
			}
		}

		private static List<String> labels(Container c) {
			List<String> all = new ArrayList<String>();
			for (Component x : c.getComponents()) {
				if (x instanceof java.awt.Label) all.add(((java.awt.Label) x).getText().trim());
				else if (x instanceof Container) all.addAll(labels((Container) x));
			}
			return all;
		}

		/** RGB Color takes the picture of each place, the first from the window: once the lost one can be read, it is that of an image that never lost one. */
		private static void lostFirstPlace() throws Exception {
			for (int mode : new int[] { IJ.COMPOSITE, IJ.COLOR }) {
				File f = new File(path, "first" + mode + ".zarr");
				ZarrFixture.writeV2Zstd(f, new long[] { 2, 12, 40, 60 }, new long[] { 1, 1, 40, 60 }, "{\"_ARRAY_DIMENSIONS\": [\"c\", \"z\", \"y\", \"x\"]}");
				int[][] found = new int[2][];
				String[] ends = new String[2];
				for (int k = 0; k < 2; k++) {
					ImagePlus read = virtual(f);
					ij.ParallelVirtualStack its = (ij.ParallelVirtualStack) read.getStack();
					its.setMaxBlockPlanes(1);
					CompositeImage imp = read instanceof CompositeImage ? (CompositeImage) read : new CompositeImage(read, mode);
					imp.setDisplayMode(mode);
					imp.setOpenAsHyperStack(true);
					EventQueue.invokeAndWait(imp::show);
					for (int c = 1; c <= 2; c++) {
						imp.setPosition(c, 1, 1);
						imp.setDisplayRange(0, 60000);
						imp.updateAndDraw();
						settle(); // (a composite takes the range of a channel as it is drawn at it)
					}
					imp.setPosition(1, 3, 1);
					settle();
					File chunk = new File(f, "0/0/0/0");
					byte[] was = Files.readAllBytes(chunk.toPath());
					for (int n : new int[] { 9, 12, 15, 18, 21, 23 }) its.getProcessor(n); // (so that the first is not held)
					if (k == 1) Files.write(chunk.toPath(), new byte[9]);
					fails(() -> imp.setPosition(1, 1, 1));
					check("messages at the first place", k, answered(its, k == 1).size());
					Files.write(chunk.toPath(), was);
					ends[k] = fails(() -> IJ.run(imp, "RGB Color", "slices keep"));
					for (LUT lut : imp.getLuts()) ends[k] += ", range " + lut.min + " to " + lut.max;
					ImagePlus rgb = WindowManager.getCurrentImage();
					check("an RGB stack", "24 12", rgb.getBitDepth() + " " + rgb.getStackSize());
					found[k] = ((int[]) rgb.getStack().getPixels(1)).clone();
					ends[k] += ", " + Integer.toHexString(found[k][0]) + ", " + Integer.toHexString(found[k][2399]);
					closed(rgb);
					closed(imp);
				}
				check("RGB Color, mode " + mode, ends[0], ends[1]);
				check("the first RGB plane, mode " + mode, true, Arrays.equals(found[0], found[1]));
			}
		}

		private static boolean waits(int threads) {
			int n = 0;
			for (StackTraceElement[] t : Thread.getAllStackTraces().values()) {
				boolean waits = false, measures = false;
				for (StackTraceElement e : t) {
					waits |= e.getMethodName().equals("invokeAndWait");
					measures |= e.getClassName().equals(RoiManager.class.getName());
				}
				if (waits && measures) n++;
			}
			return n == threads;
		}

		private static Future<?> macro(ImagePlus imp, String macro) {
			return later(() -> IJ.runMacro("selectImage(" + imp.getID() + "); " + macro + " return \"went on\";"));
		}

		/** A macro's Measure ends the macro there, and no other; Multi Measure takes no empty first slice for data; a lock that is not the ROI Manager's stays; the point tool's step to the next slice is the user's own. */
		private static void lostToTheRoiManager() throws Exception {
			File f = new File(path, "measured.zarr");
			long[] shape = { 40, 40, 60 };
			ZarrFixture.writeV2Zstd(f, shape, new long[] { 1, 40, 60 }, "{\"_ARRAY_DIMENSIONS\": [\"z\", \"y\", \"x\"]}");
			RoiManager rm = new RoiManager();
			for (int n : new int[] { 20, 25, 27 }) {
				Roi roi = new Roi(1, 1, 5, 5);
				roi.setPosition(n);
				rm.addRoi(roi);
			}
			ImagePlus imp = virtual(f), good = HeldOpening.made(12, 60, 40);
			ij.ParallelVirtualStack its = (ij.ParallelVirtualStack) imp.getStack();
			its.setMaxBlockPlanes(1);
			EventQueue.invokeAndWait(imp::show);
			EventQueue.invokeAndWait(good::show);
			settle();
			IJ.run("Set Measurements...", "mean stack redirect=None decimal=3");
			byte[] whole = Files.readAllBytes(new File(f, "24/0/0").toPath());
			Files.write(new File(f, "24/0/0").toPath(), new byte[9]); // (slice 25)
			File go = new File(path, "go");
			String measure = "roiManager(\"Deselect\"); roiManager(\"Measure\");", dir = path.replace('\\', '/');
			for (int k = 0; k < 2; k++) {
				clearLog();
				Object end = within(macro(imp, measure), 10000);
				check("a macro's Measure, time " + k, false, "went on".equals(end));
				checkLog("the Log, time " + k + ": ", "The macro that came to it was ended.");
				checkLines("the reason in the Log, time " + k + ": ", 1, "Reading the Zarr failed");
				check("locked, time " + k, false, imp.isLocked());
				List<String> said = answered(its, true);
				check("messages, time " + k + ": " + said, 1, said.size());
				check("the slice, time " + k, "25, 0", imp.getCurrentSlice() + ", " + imp.getProcessor().get(2399));
			}

			check("a macro's Measure in batch mode", false, "went on".equals(within(macro(imp, "setBatchMode(true); " + measure), 10000)));
			check("messages in batch mode", 0, answered(its, false).size());

			// ImageJ drops these failures, and the table only lacks rows: a message and a line in the Log each time.
			// (before the macros that overlap: ImageJ takes one for running ever after, and leaves out Multi Measure's dialog)
			Thread.UncaughtExceptionHandler handler = Thread.getDefaultUncaughtExceptionHandler();
			Thread.setDefaultUncaughtExceptionHandler((t, e) -> ENDED.add(t.getName() + ": " + e));
			try {
				for (String way : new String[] { "runCommand", "Measure", "Multi Measure", "Multi Measure, a row for each slice" })
					for (int k = 0; k < 3; k++) {
						// (the third time the window rests at the empty slice: Multi Measure reads that again before its dialog)
						if (k < 2) imp.setSlice(20);
						clearLog();
						rm.deselect();
						if (way.equals("runCommand")) within(later(() -> rm.runCommand(imp, "Measure")), 10000);
						else {
							WindowManager.setCurrentWindow(imp.getWindow());
							press(rm, way.startsWith("Multi") ? "Multi Measure" : way);
							if (way.startsWith("Multi") && k < 2) allSlices(way, way.endsWith("slice"));
						}
						List<String> said = answered(its, true);
						check(way + ", time " + k + ", messages: " + said, 1, said.size());
						checkLines(way + ", time " + k + ", the Log: ", 1, "Reading the Zarr failed");
						check(way + ", time " + k + ", the slice", "25, false", imp.getCurrentSlice() + ", " + imp.isLocked());
					}
				// While the message is open no other comes, but its line in the Log
				clearLog();
				for (int k = 0; k < 3; k++) within(later(() -> rm.runCommand(imp, "Measure")), 10000);
				check("three at once, messages", 1, answered(its, true).size());
				checkLines("three at once, the Log: ", 3, "Reading the Zarr failed");
				// and again as soon as it is closed
				for (int k = 0; k < 3; k++) {
					for (int m = 0; m < 3; m++) within(later(() -> rm.runCommand(imp, "Measure")), 10000);
					Dialog one = dialog(5000);
					check("three at once, again, time " + k, true, one != null);
					if (one == null) break;
					inItsLoop(one::dispose);
					FailedStepTest.until(() -> !one.isShowing());
				}
				check("three at once, again, messages after that", 0, answered(its, false).size());
			}
			finally {
				Thread.setDefaultUncaughtExceptionHandler(handler);
			}
			// (a script on a thread of its own gets the exception, and no message more)
			imp.setSlice(20);
			check("a script's Multi Measure", "exception", fails(() -> rm.multiMeasure(imp)));
			check("its messages", 0, answered(its, false).size());

			// With another macro under way it cannot be told whose it is: neither ends, and the Log says so
			clearLog();
			Future<?> other = macro(good, "while (!File.exists(\"" + dir + "/go\")) wait(5);");
			FailedStepTest.until(() -> Interpreter.getInstance() != null);
			check("beside another macro", "went on", within(macro(imp, measure), 10000));
			checkLog("the Log beside another: ", "The macro that came to it goes on, as others run beside it");
			checkLines("the reason beside another: ", 1, "Reading the Zarr failed");
			Files.write(go.toPath(), new byte[1]);
			check("the other macro", "went on", within(other, 10000));
			answered(its, false);

			// Both wait for their measurements
			clearLog();
			CountDownLatch free = new CountDownLatch(1);
			EventQueue.invokeLater(() -> await(free));
			Future<?> one = macro(imp, "roiManager(\"Measure\");");
			check("the first waits", true, FailedStepTest.until(() -> waits(1)));
			// (it is measured first: while the other waits)
			Future<?> two = macro(good, "roiManager(\"Measure\");");
			check("both wait", true, FailedStepTest.until(() -> waits(2)));
			free.countDown();
			check("two at once, the first", "went on", within(one, 10000));
			check("two at once, the other", "went on", within(two, 10000));
			checkLog("the Log of two: ", "The macro that came to it goes on, as others run beside it");
			answered(its, false);

			// A script is told by the number of rows alone, and no macro is spoken of; also while a macro runs, which goes on
			clearLog();
			check("deleted", true, go.delete());
			other = macro(good, "while (!File.exists(\"" + dir + "/go\")) wait(5);");
			FailedStepTest.until(() -> Interpreter.getInstance() != null);
			ResultsTable.getResultsTable().reset();
			check("a script", true, within(later(() -> rm.runCommand(imp, "Measure")), 10000));
			check("its rows", 1, ResultsTable.getResultsTable().size());
			check("the Log of a script: " + IJ.getLog(), false, String.valueOf(IJ.getLog()).contains("macro"));
			Files.write(go.toPath(), new byte[1]);
			check("the macro beside the script", "went on", within(other, 10000));
			answered(its, false);

			// The lock of who goes to a ROI's slice
			check("free", true, imp.lock());
			String got = "no exception";
			try {
				rm.select(imp, 1);
			}
			catch (RuntimeException e) {
				got = "exception";
			}
			check("a plugin's select", "exception, true", got + ", " + imp.isLocked());
			imp.unlock();

			// Multi Measure, the window at the empty first slice
			Files.write(new File(f, "24/0/0").toPath(), whole);
			imp.setSlice(12);
			for (int n = 20; n <= 40; n++) its.getProcessor(n); // (so that the first is not held)
			whole = Files.readAllBytes(new File(f, "0/0/0").toPath());
			Files.write(new File(f, "0/0/0").toPath(), new byte[9]);
			tick(imp, -11);
			answered(its, false);
			check("the first slice", "1, 0", imp.getCurrentSlice() + ", " + imp.getProcessor().get(2399));
			check("Multi Measure", "exception", fails(() -> rm.multiMeasure(imp)));
			check("it says so", 1, answered(its, true).size());
			check("locked by Multi Measure", false, imp.isLocked());
			check("a macro's Multi Measure", false, "went on".equals(within(macro(imp, "roiManager(\"Multi Measure\");"), 10000)));
			answered(its, true);
			check("locked by a macro's Multi Measure", false, imp.isLocked());
			Files.write(new File(f, "0/0/0").toPath(), whole);
			double[] first = { 0 };
			check("Multi Measure, the file back", "no exception", fails(() -> first[0] = rm.multiMeasure(imp).getValueAsDouble(0, 0)));
			imp.setSlice(1);
			imp.setRoi(new Roi(1, 1, 5, 5));
			check("its first row", imp.getStatistics().mean, first[0]);
			imp.deleteRoi();

			// The point tool that goes on to the next slice
			imp.setSlice(30);
			for (int n = 1; n <= 20; n++) its.getProcessor(n);
			Files.write(new File(f, "30/0/0").toPath(), new byte[9]);
			Thread.UncaughtExceptionHandler before = Thread.getDefaultUncaughtExceptionHandler();
			Thread.setDefaultUncaughtExceptionHandler((t, e) -> ENDED.add(t.getName() + ": " + e));
			java.lang.reflect.Field tool = FailedStepTest.field(ij.gui.Toolbar.class, "current"), multi = FailedStepTest.field(ij.gui.Toolbar.class, "multiPointMode");
			Object was = tool.get(null), many = multi.get(null);
			ENDED.clear();
			tool.set(null, ij.gui.Toolbar.POINT);
			multi.set(null, false);
			ij.Prefs.pointAutoNextSlice = true;
			try {
				click(imp.getCanvas(), 20, 20);
				answered(its, false); // (its cause was told before)
				check("the point tool: " + ENDED, "31, 0, false", imp.getCurrentSlice() + ", " + imp.getProcessor().get(2399) + ", " + ij.Prefs.reverseNextPreviousOrder);
				check("its exceptions", 0, ENDED.size());
			}
			finally {
				Thread.setDefaultUncaughtExceptionHandler(before);
				tool.set(null, was);
				multi.set(null, many);
				ij.Prefs.pointAutoNextSlice = ij.Prefs.reverseNextPreviousOrder = false;
			}
			ResultsTable.getResultsTable().reset();
			EventQueue.invokeAndWait(() -> {
				rm.reset();
				rm.close();
			});
			closed(good);
			closed(imp);
			settle();
		}

		/** Where the image cannot be given an empty slice, as there is no memory for one, a message says that the picture before may stay; also if that itself fails once. */
		private static void lostWithoutMemory() throws Exception {
			File f = new File(path, "net.zarr");
			ZarrFixture.writeV2Zstd(f, new long[] { 40, 40, 60 }, new long[] { 4, 40, 60 }, "{\"_ARRAY_DIMENSIONS\": [\"z\", \"y\", \"x\"]}");
			boolean[] full = { false };
			ij.ParallelVirtualStack its = new ij.ParallelVirtualStack(ZarrImage.open(f), 0, 0, 0, 60, 40, 40) {
				@Override
				protected Object[] readBox(int c0, int c1, int z0, int z1, int t0, int t1, boolean progress) {
					if (full[0]) throw new HeapFit.DoesNotFit("Java heap space");
					return super.readBox(c0, c1, z0, z1, t0, t1, progress);
				}

				@Override
				public int getWidth() {
					if (full[0]) for (StackTraceElement e : new Throwable().getStackTrace()) if (e.getMethodName().equals("unread")) throw new OutOfMemoryError("(for the empty one)");
					return super.getWidth();
				}
			};
			its.setReadAhead(false);
			its.setMaxBlockPlanes(1);
			boolean[] fails = { false };
			ImagePlus one = new ImagePlus("one", its) {
				@Override
				public int getCurrentSlice() {
					if (fails[0] && EventQueue.isDispatchThread()) for (StackTraceElement e : new Throwable().getStackTrace()) if (e.getMethodName().equals("isAt")) {
						fails[0] = false;
						throw new OutOfMemoryError("(once)");
					}
					return super.getCurrentSlice();
				}
			};
			ImagePlus two = new ImagePlus("two", its);
			for (ImagePlus imp : new ImagePlus[] { one, two }) EventQueue.invokeAndWait(imp::show);
			settle();
			full[0] = true;
			fails[0] = true;
			for (int k = 0; k < 2; k++) {
				ImagePlus imp = k == 0 ? one : two;
				Object end = within(later(() -> {
					imp.setSlice(imp == one ? 21 : 33);
					return null;
				}), 10000);
				check("what the caller gets", "Java heap space", end instanceof OutOfMemoryError ? ((OutOfMemoryError) end).getMessage() : end);
			}
			List<String> said = new ArrayList<String>(answered(its, true));
			for (long end = System.currentTimeMillis() + 5000; said.size() < 2 && System.currentTimeMillis() < end; ) said.addAll(answered(its, false));
			full[0] = false;
			check("a message for each window: " + said, 2, said.size());
			check("it failed once", false, fails[0]);
			for (int n : new int[] { 21, 33 }) check("slice " + n + ": " + said, true, said.stream().anyMatch(m -> m.contains("Slice " + n + ": ") && m.contains("Not enough memory to read the plane") && m.contains("may still show the plane before")));
			closed(two);
			closed(one);
		}

		private static int rowHeight(Frame table) throws Exception {
			return FailedStepTest.field(TextPanel.class, "iRowHeight").getInt(((TextWindow) table).getTextPanel());
		}

		private static void click(Component on, int x, int y) {
			for (int id : new int[] { MouseEvent.MOUSE_PRESSED, MouseEvent.MOUSE_RELEASED, MouseEvent.MOUSE_CLICKED })
				Toolkit.getDefaultToolkit().getSystemEventQueue().postEvent(new MouseEvent(on, id, System.currentTimeMillis(),
					id == MouseEvent.MOUSE_PRESSED ? InputEvent.BUTTON1_DOWN_MASK : 0, x, y, 1, false, MouseEvent.BUTTON1));
		}

		/** What ImageJ's message says. */
		private static String textOf(Dialog d) throws Exception {
			return d instanceof MessageDialog ? String.join(" ", (String[]) FailedStepTest.field(MultiLineLabel.class, "lines").get(FailedStepTest.field(MessageDialog.class, "label").get(d))) : d.toString();
		}

		private static String titleOf(ImagePlus imp) throws Exception {
			settle();
			return imp.getWindow().getTitle();
		}

		/** What the window's title says of the read, and that nothing else does. */
		private static void title() throws Exception {
			ImagePlus today = today(path);
			EventQueue.invokeAndWait(today::show);
			String plain = titleOf(today);
			closed(today);
			HeldOpening o = held();
			ImagePlus imp = o.imp;
			String first = titleOf(imp);
			// (it goes by the time since the read began: over 10 % on a slow machine)
			check("the title at first: " + first, true, first.matches(Pattern.quote(plain) + " \\(loading \\d{1,2} %\\)"));
			Thread.sleep(2500);
			String then = titleOf(imp);
			check("the title then: " + then, true, then.matches(Pattern.quote(plain) + " \\(loading \\d+ %\\)") && !then.equals(first));
			check("the image's title", "ij1.tif", imp.getTitle());
			String list = Arrays.toString(WindowManager.getImageTitles());
			check("ImageJ's list of images: " + list, true, list.contains("ij1.tif") && !list.contains("loading"));
			check("found by its title", imp, WindowManager.getImage("ij1.tif"));
			// Zoomed, and renamed by a script
			EventQueue.invokeAndWait(() -> {
				imp.getCanvas().setMagnification(0.5);
				check("zoomed: " + imp.getWindow().getTitle(), true, imp.getWindow().getTitle().matches("ij1\\.tif \\(50%\\) \\(loading \\d+ %\\)"));
			});
			within(later(() -> {
				imp.setTitle("renamed");
				return null;
			}), 5000);
			Thread.sleep(400);
			check("renamed: " + titleOf(imp), true, titleOf(imp).matches("renamed \\(50%\\) \\(loading \\d+ %\\)"));
			check("its title", "renamed", imp.getTitle());
			o.go();
			check("once it is read", "renamed (50%)", titleOf(imp));
			o.close();

			HeldOpening v = new HeldOpening(path, new HeapFit.DoesNotFit("held"), true);
			v.go();
			check("once it is virtual", "ij1.tif (V)" + plain.substring("ij1.tif".length()), titleOf(v.imp));
			v.close();
		}

		/** Where the event thread itself waits for the whole image, Fiji stands still, but the wait and how far the read is are seen. */
		private static void waitOnTheEventThread() throws Exception {
			ImageJ ij = IJ.getInstance();
			AtomicInteger drawn = new AtomicInteger();
			Component probe = new JLabel("drawn with the status line") {
				@Override
				public void paint(Graphics g) {
					super.paint(g);
					drawn.incrementAndGet();
				}
			};
			EventQueue.invokeAndWait(() -> {
				ij.getStatusBar().add("West", probe);
				ij.pack();
				ij.setVisible(true);
			});
			HeldOpening o = held();
			CountDownLatch begins = new CountDownLatch(1);
			Future<?> wait = later(() -> onWindows(30000, () -> {
				begins.countDown();
				return o.imp.getStack().getSize();
			}));
			// (the text comes after a second of waiting: by the wait's own beginning, which a busy machine can have late)
			check("the event thread comes to it", true, begins.await(10, TimeUnit.SECONDS));
			for (long end = System.currentTimeMillis() + 5000; System.currentTimeMillis() < end && !ImageJ.getStatusBarText().startsWith("Waiting"); ) Thread.sleep(50);
			String first = o.imp.getWindow().getTitle(), says = ImageJ.getStatusBarText();
			int before = drawn.get();
			check("the status line: " + says, true, says.matches("Waiting for ij1\\.tif: \\d+ %"));
			Thread.sleep(2000);
			String then = o.imp.getWindow().getTitle();
			check("the title goes on, from" + first + " to " + then, true, then.contains("(loading") && !then.equals(first));
			check("the status line is drawn, after " + before + " times " + drawn, true, drawn.get() > before);
			check("it waits", WAITS, within(wait, 1));
			o.go();
			check("the wait's end", 40, within(wait, 5000));
			settle();
			check("the status line then: " + ImageJ.getStatusBarText(), false, ImageJ.getStatusBarText().startsWith("Waiting"));
			o.close();
			EventQueue.invokeAndWait(() -> {
				ij.setVisible(false);
				ij.getStatusBar().remove(probe);
			});
		}

		/** Presses the button of the dialog that comes; whether one came. */
		private static boolean press(String label) throws Exception {
			for (long end = System.currentTimeMillis() + 5000; System.currentTimeMillis() < end; Thread.sleep(20))
				for (Window w : Window.getWindows())
					if (w instanceof Dialog && w.isShowing() && press(w, label)) return true;
			return false;
		}

		private static boolean press(Container c, String label) {
			for (Component b : c.getComponents()) {
				if (b instanceof Container && press((Container) b, label)) return true;
				if (!(b instanceof Button) || !((Button) b).getLabel().trim().equals(label)) continue;
				// (macOS: Java itself crashes, in its drawing thread, if a dialog of ImageJ's is closed as soon as it shows; also without the plugin)
				if (IJ.isMacOSX()) sleep(800);
				ActionEvent e = new ActionEvent(b, ActionEvent.ACTION_PERFORMED, label);
				inItsLoop(() -> {
					for (ActionListener l : ((Button) b).getActionListeners()) l.actionPerformed(e);
				});
				return true;
			}
			return false;
		}

		/**
		 * Closes a dialog, by closes, once its own loop runs. One closed before
		 * that, though it shows already, leaves its thread in Dialog.show for good,
		 * and its loop on the event thread, where it would pass for the next one's.
		 */
		private static void inItsLoop(Runnable closes) {
			inItsLoop(closes, System.currentTimeMillis() + 5000);
		}

		private static void inItsLoop(Runnable closes, long end) {
			EventQueue.invokeLater(() -> {
				boolean runs = false;
				for (StackTraceElement at : new Throwable().getStackTrace()) runs |= at.getClassName().startsWith("java.awt.WaitDispatchSupport");
				if (!runs && System.currentTimeMillis() < end) {
					sleep(1);
					inItsLoop(closes, end);
					return;
				}
				closes.run();
			});
		}

		/** The window of a changed image is closed, and "Save changes?" answered with yes: ImageJ saves on a thread of its own, which waits, and Fiji goes on. */
		private static void savedOnClosing() throws Exception {
			HeldOpening o = held();
			ImagePlus imp = o.imp;
			ImageWindow w = imp.getWindow();
			within(later(() -> {
				imp.getProcessor().set(1, 0, 77);
				imp.changes = true;
				return null;
			}), 5000);
			w.dispatchEvent(new WindowEvent(w, WindowEvent.WINDOW_CLOSING));
			check("Save changes?", true, press("Save"));
			Thread.sleep(1500);
			check("the event thread", "free", onWindows(1000, () -> "free"));
			String says = ImageJ.getStatusBarText();
			check("the status line: " + says, true, says.matches("Waiting for ij1\\.tif: \\d+ %"));
			check("its window", false, w.isClosed());
			o.go();
			check("Replace the file?", true, press("Replace"));
			for (int k = 0; !w.isClosed() && k < 500; k++) sleep(20);
			check("its window", true, w.isClosed());
			check("the change is saved", 77, today(path).getProcessor().get(1, 0));
			check("the rest", 39, id(today(path).getStack().getProcessor(40)));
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
