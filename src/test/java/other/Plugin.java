package other;

import java.awt.Button;
import java.awt.Choice;
import java.awt.EventQueue;
import java.awt.Graphics;
import java.awt.Scrollbar;
import java.awt.Toolkit;
import java.awt.event.ActionEvent;
import java.awt.event.AdjustmentEvent;
import java.awt.event.AdjustmentListener;
import java.awt.event.ItemEvent;
import java.awt.event.KeyEvent;
import java.awt.event.KeyListener;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.event.MouseWheelEvent;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import javax.swing.JButton;
import javax.swing.JFrame;

import ij.IJ;
import ij.ImageListener;
import ij.ImagePlus;
import ij.ImageStack;
import ij.VirtualStack;
import ij.gui.ImageCanvas;
import ij.gui.RoiListener;
import ij.plugin.filter.PlugInFilter;
import ij.process.ImageProcessor;

/** Somebody else's plugin: a class that is neither Java's, nor ImageJ's, nor in a package of this plugin's, as FailedStep tells them apart. */
public final class Plugin {
	private Plugin() {}

	/** Presses a button of its own, which measures these slices on the event thread. */
	public static void press(ImagePlus imp, int... slices) {
		Button b = new Button();
		b.addActionListener(e -> measures(imp, slices));
		Toolkit.getDefaultToolkit().getSystemEventQueue().postEvent(new ActionEvent(b, ActionEvent.ACTION_PERFORMED, "go"));
	}

	private static void measures(ImagePlus imp, int... slices) {
		for (int n : slices) {
			imp.setSlice(n);
			IJ.run(imp, "Measure", "");
		}
	}

	/** Presses a button that measures the slice shown. */
	public static void pressHere(ImagePlus imp) {
		Button b = new Button();
		b.addActionListener(e -> IJ.run(imp, "Measure", ""));
		Toolkit.getDefaultToolkit().getSystemEventQueue().postEvent(new ActionEvent(b, ActionEvent.ACTION_PERFORMED, "go"));
	}

	/** The same by a choice, a slider, or a Swing button and the space bar, at whose release it works. */
	public static void press(String with, ImagePlus imp, int... slices) throws Exception {
		EventQueue events = Toolkit.getDefaultToolkit().getSystemEventQueue();
		if (with.equals("a choice")) {
			Choice c = new Choice();
			c.addItemListener(e -> measures(imp, slices));
			events.postEvent(new ItemEvent(c, ItemEvent.ITEM_STATE_CHANGED, "second", ItemEvent.SELECTED));
		}
		else if (with.equals("a slider")) {
			Scrollbar s = new Scrollbar();
			s.addAdjustmentListener(e -> measures(imp, slices));
			events.postEvent(new AdjustmentEvent(s, AdjustmentEvent.ADJUSTMENT_VALUE_CHANGED, AdjustmentEvent.TRACK, 2));
		}
		else {
			JFrame f = new JFrame("a plugin");
			JButton b = new JButton("go");
			b.addActionListener(e -> {
				EventQueue.invokeLater(f::dispose);
				measures(imp, slices);
			});
			f.add(b);
			EventQueue.invokeAndWait(() -> {
				f.pack();
				f.setVisible(true);
				b.requestFocus();
			});
			for (long end = System.currentTimeMillis() + 20000; !b.isFocusOwner() && System.currentTimeMillis() < end; ) Thread.sleep(20);
			if (!b.isFocusOwner()) throw new IllegalStateException("the plugin's button has no focus");
			for (int id : new int[] { KeyEvent.KEY_PRESSED, KeyEvent.KEY_RELEASED }) events.postEvent(new KeyEvent(b, id, System.currentTimeMillis(), 0, KeyEvent.VK_SPACE, ' '));
		}
	}

	/** Goes to these slices by invokeLater. */
	public static void later(ImagePlus imp, int... slices) {
		EventQueue.invokeLater(() -> {
			for (int n : slices) imp.setSlice(n);
		});
	}

	/** Goes to the slice shown each time the image's window becomes active, at once or by invokeLater, or the mouse comes or moves over its canvas; how often it did. */
	public static AtomicInteger follow(ImagePlus imp, boolean mouse, boolean later) {
		AtomicInteger times = new AtomicInteger();
		Runnable goes = () -> {
			times.incrementAndGet();
			imp.setSlice(imp.getCurrentSlice());
		};
		if (mouse) {
			MouseAdapter comes = new MouseAdapter() {
				@Override
				public void mouseEntered(MouseEvent e) {
					goes.run();
				}

				@Override
				public void mouseMoved(MouseEvent e) {
					goes.run();
				}
			};
			imp.getCanvas().addMouseListener(comes);
			imp.getCanvas().addMouseMotionListener(comes);
		}
		else imp.getWindow().addWindowListener(new WindowAdapter() {
			@Override
			public void windowActivated(WindowEvent e) {
				if (later) EventQueue.invokeLater(goes);
				else goes.run();
			}
		});
		return times;
	}

	/** A canvas that draws something over ImageJ's picture. */
	public static final class Canvas extends ImageCanvas {
		private static final long serialVersionUID = 1L;

		public Canvas(ImagePlus imp) {
			super(imp);
		}

		@Override
		public void paint(Graphics g) {
			super.paint(g);
			g.drawLine(0, 0, 5, 5);
		}
	}

	public static double mean(ImagePlus imp) {
		return imp.getStatistics().mean;
	}

	/** By the method that no processor can override. */
	public static int first(ImagePlus imp) {
		return imp.getProcessor().get(0);
	}

	/** The same of the array, by a processor that it was handed before. */
	public static int firstOfArray(ImageProcessor ip) {
		return java.lang.reflect.Array.getInt(ip.getPixels(), 0);
	}

	/** A filter that reads once it is let. */
	public static final class ReadsLater implements PlugInFilter {
		/** It runs; it may read. */
		public static volatile CountDownLatch runs, may;
		/** The opened image, whose lock it has as it reads; or null. */
		public static volatile ImagePlus locks;
		/** The opened image, which it brings to this slice instead; or null. */
		public static volatile ImagePlus steps;
		public static volatile int to;

		@Override
		public int setup(String arg, ImagePlus imp) {
			return DOES_ALL | NO_CHANGES;
		}

		@Override
		public void run(ImageProcessor ip) {
			ImagePlus locked = locks, stepped = steps;
			locks = steps = null; // (or their planes would be there for ever, and other tests count those)
			runs.countDown();
			try {
				if (!may.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("not let");
			}
			catch (InterruptedException e) {
				throw new IllegalStateException(e);
			}
			if (stepped != null) stepped.setSlice(to);
			else if (locked == null) ip.getPixel(0, 0);
			else synchronized (locked) {
				ip.getPixel(0, 0);
			}
		}
	}

	/** A filter that reads the first pixel of the last row. */
	public static final class Reads implements PlugInFilter {
		/** What it read, or null. */
		public static Float read;

		@Override
		public int setup(String arg, ImagePlus imp) {
			read = null;
			return DOES_ALL | NO_CHANGES;
		}

		@Override
		public void run(ImageProcessor ip) {
			read = ip.getf(0, ip.getHeight() - 1);
		}
	}

	/** Measures the image once, when it is told of a change of it, as a live plot does: what it got. */
	public static String[] listens(ImagePlus imp) {
		String[] got = new String[1];
		ImagePlus.addImageListener(new ImageListener() {
			@Override
			public void imageUpdated(ImagePlus i) {
				if (i != imp) return;
				ImagePlus.removeImageListener(this);
				try {
					got[0] = "" + i.getProcessor().getf(0);
				}
				catch (RuntimeException e) {
					got[0] = e.getClass().getSimpleName();
				}
			}

			@Override
			public void imageOpened(ImagePlus i) { }

			@Override
			public void imageClosed(ImagePlus i) { }
		});
		return got;
	}

	/** A plugin's tool that reads the pixels it is handed, by the method that no processor can override; the class it is of is told of the slice by SliceObserver. */
	public static class Tracks extends fiji.tool.AbstractTrackingTool {
		public final StringBuffer got = new StringBuffer();

		@Override
		protected void optimizeRoi(ij.process.ImageProcessor ip) {
			got.append(ip.get(1)).append(' ');
		}
	}

	/** One that has a sliceChanged of its own, as Fiji's have. */
	public static final class TracksToo extends Tracks {
		@Override
		public void sliceChanged(ImagePlus image) {
			super.sliceChanged(image);
		}
	}

	/** Notes each time it is told of something, and what it got if it reads a pixel then. */
	public static final class Reader extends MouseAdapter implements ImageListener, AdjustmentListener, KeyListener, RoiListener {
		private final ImagePlus imp;
		private final boolean reads;
		public final List<String> got = new CopyOnWriteArrayList<String>();

		public Reader(ImagePlus imp, boolean reads) {
			this.imp = imp;
			this.reads = reads;
		}

		private void reads() {
			if (!reads) {
				got.add("told");
				return;
			}
			try {
				got.add("" + imp.getProcessor().getPixel(1, 1));
			}
			catch (RuntimeException e) {
				got.add("error");
				throw e;
			}
		}

		@Override
		public void mouseWheelMoved(MouseWheelEvent e) {
			reads();
		}

		@Override
		public void mouseMoved(MouseEvent e) {
			reads();
		}

		@Override
		public void adjustmentValueChanged(AdjustmentEvent e) {
			reads();
		}

		@Override
		public void imageUpdated(ImagePlus i) {
			if (i == imp) reads();
		}

		@Override
		public void roiModified(ImagePlus i, int id) {
			if (i == imp) reads();
		}

		@Override
		public void keyPressed(KeyEvent e) {
			reads();
		}

		@Override
		public void keyReleased(KeyEvent e) { }

		@Override
		public void keyTyped(KeyEvent e) { }

		@Override
		public void imageOpened(ImagePlus i) { }

		@Override
		public void imageClosed(ImagePlus i) { }
	}

	/** A stack of its own around another: it hands on what that one gives (0), copies of it (1) or 8-bit ones (2). */
	public static final class Around extends VirtualStack {
		private final ImageStack in;
		private final int way;

		public Around(ImageStack in, int way) {
			super(in.getWidth(), in.getHeight(), null, "");
			this.in = in;
			this.way = way;
		}

		@Override
		public ImageProcessor getProcessor(int n) {
			ImageProcessor ip = in.getProcessor(n);
			return way == 0 ? ip : way == 1 ? ip.duplicate() : ip.convertToByte(false);
		}

		@Override
		public int getSize() {
			return in.getSize();
		}

		@Override
		public int size() {
			return in.size();
		}

		@Override
		public Object getPixels(int n) {
			return getProcessor(n).getPixels();
		}

		@Override
		public int getBitDepth() {
			return way == 2 ? 8 : in.getBitDepth();
		}

		@Override
		public String getSliceLabel(int n) {
			return null;
		}
	}
}
