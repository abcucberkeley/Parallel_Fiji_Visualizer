package edu.abc.berkeley;

import java.awt.Rectangle;
import java.awt.image.BufferedImage;
import java.io.File;
import java.nio.file.Files;

/**
 * macOS 15 and later ask, in the middle of the screen and above every window, whether a program may "find devices on local
 * networks"; Fiji's own use of the network brings that up. Nothing under the question can be seen or clicked on, so it is
 * answered with "Allow", as a user would: by System Events all the time, or else by the mouse before a step.
 */
final class MacQuestion {
	private static Process watcher;
	private static File said;
	private static Hand hand;

	private MacQuestion() { }

	/** Starts the program that answers it whenever it comes, once a second for at most two hours; it writes down each answer. */
	static void watch(File to, Hand by) throws Exception {
		said = to;
		hand = by;
		String script = String.join("\n",
			"set lastError to \"\"",
			"repeat 7200 times",
			"  repeat with p in {\"UserNotificationCenter\", \"CoreServicesUIAgent\", \"NotificationCenter\"}",
			"    set q to contents of p",
			"    try",
			"      tell application \"System Events\"",
			"        if exists process q then",
			"          repeat with w in windows of process q",
			"            repeat with b in entire contents of w",
			"              try",
			"                if class of b is button and name of b is \"Allow\" then",
			"                  click b",
			"                  log \"answered with Allow, in \" & q",
			"                  exit repeat",
			"                end if",
			"              end try",
			"            end repeat",
			"          end repeat",
			"        end if",
			"      end tell",
			"    on error e",
			"      if e is not lastError then log \"error in \" & q & \": \" & e",
			"      set lastError to e",
			"    end try",
			"  end repeat",
			"  delay 1",
			"end repeat");
		watcher = new ProcessBuilder("osascript", "-e", script).redirectErrorStream(true).redirectOutput(to).start();
		Runtime.getRuntime().addShutdownHook(new Thread(MacQuestion::end));
	}

	static void end() { if (watcher != null) watcher.destroyForcibly(); }

	/** Waits until it has come and been answered; at most so many seconds for it to come. */
	static String answered(int seconds) throws Exception {
		String how = Fiji.came(seconds, () -> seen() || text().contains("answered")) ? now() : "";
		return (how.isEmpty() ? text().contains("answered") ? "answered by System Events" : "it did not come" : how) + (text().isEmpty() ? "" : " (" + text().trim().replaceAll("\\s*\\n\\s*", " / ").replaceAll("^(.{600}).*", "$1...") + ")");
	}

	/** If it is there now: gives System Events four seconds, then answers it by the mouse. */
	static String now() throws Exception {
		if (!Hand.MAC || !seen()) return "";
		if (Fiji.came(4, () -> !seen())) return "answered by System Events";
		Rectangle s = new Rectangle(Hand.screen());
		for (int k = 1; k <= 3; k++) {
			hand.click(s.width / 2 + 59, 331);
			if (Fiji.came(3, () -> !seen())) return "answered by the mouse";
		}
		return "NOT ANSWERED by three clicks";
	}

	private static String text() throws Exception { return new String(Files.readAllBytes(said.toPath()), "UTF-8"); }

	/** Whether the question is on the screen: a light panel 260 wide in its middle, with a darker button on either side at the same height. */
	private static boolean seen() {
		int m = Hand.screen().width / 2;
		BufferedImage b = hand.photo(new Rectangle(m - 130, 331, 260, 1));
		int panel = grey(b, 7), left = grey(b, 25), gap = grey(b, 130), right = grey(b, 235), edge = grey(b, 252);
		return panel > 215 && near(panel, gap) && near(panel, edge) && near(left, right) && panel - left > 8 && panel - left < 60;
	}

	private static boolean near(int a, int b) { return a >= 0 && b >= 0 && Math.abs(a - b) <= 3; }

	/** Brightness of a pixel, or -1 if it has a color. */
	private static int grey(BufferedImage b, int x) {
		int p = b.getRGB(x, 0), r = p >> 16 & 255, g = p >> 8 & 255, c = p & 255;
		return Math.max(r, Math.max(g, c)) - Math.min(r, Math.min(g, c)) > 6 ? -1 : g;
	}

	/** How many sheets (such as a file dialog's field for a path) a program's windows show; 0 if System Events cannot say. */
	static int sheets(String pid) throws Exception {
		try {
			return Integer.parseInt(MenuByHand.run("osascript", "-e", "tell application \"System Events\" to tell (first process whose unix id is " + pid + ")", "-e", "set n to 0", "-e", "repeat with w in windows", "-e",
				"set n to n + (count sheets of w)", "-e", "end repeat", "-e", "return n", "-e", "end tell"));
		}
		catch (Wrong | NumberFormatException e) { return 0; }
	}
}
