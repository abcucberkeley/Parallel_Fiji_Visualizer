package other;

import java.awt.Button;
import java.awt.EventQueue;
import java.awt.Graphics;
import java.awt.Toolkit;
import java.awt.event.ActionEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.util.concurrent.atomic.AtomicInteger;

import ij.IJ;
import ij.ImagePlus;
import ij.gui.ImageCanvas;

/** Somebody else's plugin: a class that is neither Java's, nor ImageJ's, nor in a package of this plugin's, as FailedStep tells them apart. */
public final class Plugin {
	private Plugin() {}

	/** Presses a button of its own, which measures these slices on the event thread. */
	public static void press(ImagePlus imp, int... slices) {
		Button b = new Button();
		b.addActionListener(e -> {
			for (int n : slices) {
				imp.setSlice(n);
				IJ.run(imp, "Measure", "");
			}
		});
		Toolkit.getDefaultToolkit().getSystemEventQueue().postEvent(new ActionEvent(b, ActionEvent.ACTION_PERFORMED, "go"));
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
}
