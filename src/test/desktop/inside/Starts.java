package edu.abc.berkeley;

import java.awt.Menu;
import java.awt.MenuItem;
import java.awt.Window;
import java.awt.event.ActionEvent;

import javax.swing.JFrame;

import ij.IJ;
import ij.ImagePlus;
import ij.Menus;

/** The plugin's start: its menu entry, twice at once, an image dropped at once. (ByHand's group quitnow quits Fiji while the plugin gets ready.) */
final class Starts extends Beside {
	static void start(String kind) throws Exception {
		if (kind.equals("menu")) menu();
		else if (kind.equals("twice")) twice();
		else if (kind.equals("now")) early();
		else check("group", "a group of this name", false, "start" + kind);
	}

	private static void menu() throws Exception {
		String command = String.valueOf(Menus.getCommands().get("Parallel Fiji Visualizer"));
		check("the menu entry's class", "ParallelFijiVisualizer", command.startsWith("edu.abc.berkeley.ParallelFijiVisualizer"), command);
		MenuItem item = null;
		for (int m = 0; m < Menus.getMenuBar().getMenuCount(); m++) if (Menus.getMenuBar().getMenu(m).getLabel().equals("Plugins"))
			for (int k = 0; k < Menus.getMenuBar().getMenu(m).getItemCount(); k++) if (Menus.getMenuBar().getMenu(m).getItem(k).getLabel().equals("Parallel Fiji Visualizer")) item = ((Menu) Menus.getMenuBar().getMenu(m).getItem(k)).getItem(0);
		check("the menu entry", "Plugins > Parallel Fiji Visualizer > Parallel Fiji Visualizer", item != null, String.valueOf(item));
		IJ.getInstance().actionPerformed(new ActionEvent(item, ActionEvent.ACTION_PERFORMED, item.getLabel()));
		check("the plugin's window", "it opens within 20 s", until(20000, () -> window("Parallel Fiji Visualizer") != null), "");
		ready();
		check("Fiji says nothing", "no dialog, no Log", said.isEmpty() && IJ.getLog() == null, said + " " + IJ.getLog());
	}

	private static void twice() throws Exception {
		TestFiles.make();
		IJ.doCommand("Parallel Fiji Visualizer");
		IJ.doCommand("Parallel Fiji Visualizer");
		check("started twice at once", "two windows", until(10000, () -> windows() == 2), windows() + " windows");
		pfv = window("Parallel Fiji Visualizer");
		ready();
		pair("hyper.tif");
		closeAll();
	}

	private static int windows() {
		int n = 0;
		for (Window w : Window.getWindows()) if (w.isVisible() && w instanceof JFrame && "Parallel Fiji Visualizer".equals(((JFrame) w).getTitle())) n++;
		return n;
	}

	/** An image dropped while the start-up thread works is drawn by ImageJ's way first, then by the plugin's. */
	private static void early() throws Exception {
		TestFiles.make();
		IJ.doCommand("Parallel Fiji Visualizer");
		boolean opened = until(20000, () -> window("Parallel Fiji Visualizer") != null);
		check("the plugin's window", "it opens within 20 s", opened, "");
		if (!opened) return;
		pfv = window("Parallel Fiji Visualizer");
		boolean[] atWork = { false };
		String[] when = { "?" };
		Thread watch = new Thread(() -> {
			try {
				until(20000, () -> !ids().isEmpty());
				atWork[0] = alive("PFV start-up");
				when[0] = "the start-up thread " + (atWork[0] ? "at work" : "done") + ", compiled " + field("FastDrawing", "compiled");
			}
			catch (InterruptedException e) { /* never */ }
		});
		watch.start();
		ImagePlus a = open("edge.tif"), b = byImageJ("edge.tif");
		watch.join();
		String first = "an image comes while the plugin gets ready";
		if (atWork[0]) check(first, "the start-up thread at work", true, when[0]);
		else skip(first, "the plugin was ready before the image came: " + when[0]);
		place(a, b);
		same("dropped at once", a, b, ALL);
		ready();
		for (int k = 1; k <= 3; k++) {
			int z = k;
			both("dropped at once, later slice " + z, a, b, SHOWN, i -> i.setPosition(2, z, 1));
		}
		both("dropped at once, later in color", a, b, SHOWN, i -> i.setDisplayMode(IJ.COLOR));
		closeAll();
	}
}
