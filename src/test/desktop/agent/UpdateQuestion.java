import java.awt.Dialog;
import java.awt.EventQueue;
import java.awt.Window;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.lang.instrument.Instrumentation;

/**
 * A Java agent that puts away Fiji's question whether to update. It comes some seconds after a start, sometimes before Fiji runs
 * the command it was started with, waits for an answer, and lets nothing past it: neither that command nor a drop.
 * Before anything of Fiji runs it also makes sure that Fiji cannot write into the user's own settings, and has what Java prints
 * written to a file, as Windows' launchers pass nothing on.
 */
public final class UpdateQuestion {
	private UpdateQuestion() { }

	public static void premain(String arg, Instrumentation java) throws IOException {
		File home = new File(System.getProperty("desk.home")), is = new File(System.getProperty("user.home"));
		if (!home.getCanonicalFile().equals(is.getCanonicalFile())) {
			// (an option of the user's own, in _JAVA_OPTIONS for example, has the last word)
			try (PrintStream p = new PrintStream(new FileOutputStream(home.getPath() + ".refused"), true, "UTF-8")) { p.print("user.home is " + is + ", not the folder of this run, " + home); }
			Runtime.getRuntime().halt(1);
		}
		PrintStream said = new PrintStream(new FileOutputStream(System.getProperty("desk.said"), true), true, "UTF-8");
		System.setOut(said);
		System.setErr(said);
		Thread t = new Thread(() -> {
			try {
				// (asked for its windows before Fiji has set it up, Java would draw them otherwise, on a Mac above all)
				while (!loaded(java, "ij.ImageJ")) Thread.sleep(300);
				for (; ; Thread.sleep(100)) for (Window w : Window.getWindows())
					if (w instanceof Dialog && w.isShowing() && String.valueOf(((Dialog) w).getTitle()).contains("updates available")) {
						// (Java says that it shows before it has blocked the other windows for it. Put away between the two, it would leave
						// Fiji's main window blocked for good)
						Thread.sleep(500);
						System.out.println("desk: put away Fiji's question about updates");
						EventQueue.invokeLater(w::dispose);
						System.setProperty("desk.asked", "true"); // (DeskPlugin's answer to "asked")
						Thread.sleep(500);
					}
			}
			catch (InterruptedException e) { /* the end */ }
		}, "desk update question");
		t.setDaemon(true);
		t.start();
	}

	private static boolean loaded(Instrumentation java, String name) {
		for (Class<?> c : java.getAllLoadedClasses()) if (c.getName().equals(name)) return true;
		return false;
	}
}
