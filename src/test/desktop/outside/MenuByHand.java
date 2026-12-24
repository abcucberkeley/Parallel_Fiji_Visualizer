package edu.abc.berkeley;

import java.awt.Rectangle;
import java.awt.event.KeyEvent;
import java.io.File;
import java.nio.file.Files;
import java.util.concurrent.TimeUnit;

/**
 * Chooses a command of Fiji's menus with the mouse. Java does not say where a menu is, as the system draws it: Windows and the
 * Mac are asked themselves, on Linux Java's own drawing is. An item that is not on the screen is reached by the arrow keys.
 */
final class MenuByHand {
	private final Desk desk;
	private final Hand hand;
	private final Fiji fiji;

	MenuByHand(Desk desk, Fiji fiji) { this.desk = desk; hand = desk.hand; this.fiji = fiji; }

	/** Chooses the first item of a menu that is an item of a menu in the bar. */
	String choose(String menu, String item) throws Exception {
		int[] n = Fiji.numbers(fiji.ask("menu", menu, item));
		fiji.ask("front", "#ImageJ");
		Rectangle w = fiji.place("bounds", "#ImageJ");
		hand.click(w.x + w.width / 2, w.y + 12); // (its title: a Mac shows the menus of the program last clicked on)
		Thread.sleep(500);
		Rectangle bar = where(menu, item, n, 0);
		hand.click(bar);
		Thread.sleep(700);
		String how = "menu at " + bar.x + "," + bar.y;
		if (Hand.MAC) desk.photo("open menu");
		Rectangle at = where(menu, item, n, 1);
		if (onScreen(at)) {
			hand.click(at);
			Thread.sleep(700);
			at = where(menu, item, n, 2);
			if (onScreen(at)) { hand.click(at); return how + ", its item by the mouse at " + at.x + "," + at.y; }
			hand.key(KeyEvent.VK_RIGHT);
			hand.key(KeyEvent.VK_ENTER);
			return how + ", its item by the arrow keys";
		}
		for (int k = 0; k <= n[2]; k++) hand.key(KeyEvent.VK_DOWN);
		hand.key(KeyEvent.VK_RIGHT);
		hand.key(KeyEvent.VK_ENTER);
		return how + ", its item, not on the screen, by " + (n[2] + 1) + " times the arrow key";
	}

	/** The same by the Mac's System Events, without the mouse. */
	String byTheSystem(String menu, String item) throws Exception {
		run("osascript", "-e", "tell application \"System Events\" to tell (first process whose unix id is " + fiji.ask("pid") + ")", "-e",
			"click menu item 1 of menu 1 of menu item \"" + item + "\" of menu 1 of menu bar item \"" + menu + "\" of menu bar 1", "-e", "end tell");
		return "";
	}

	private static boolean onScreen(Rectangle r) { return r.width > 0 && r.y >= 0 && r.y + r.height < Hand.screen().height - 5; }

	/** The place of the menu in the bar (depth 0), of its item (1), of that one's first item (2). */
	private Rectangle where(String menu, String item, int[] n, int depth) throws Exception {
		int[] r;
		if (Hand.WINDOWS) r = Fiji.numbers(windows(n[0], n[1], depth));
		else if (Hand.MAC) r = Fiji.numbers(tell((depth == 2 ? "menu item 1 of menu 1 of " : "") + (depth > 0 ? "menu item \"" + item + "\" of menu 1 of " : "") + "menu bar item \"" + menu + "\" of menu bar 1"));
		else r = java.util.Arrays.copyOfRange(Fiji.numbers(fiji.ask("menu", menu, item)), 3 + 4 * depth, 7 + 4 * depth);
		return new Rectangle(r[0], r[1], r[2], r[3]);
	}

	/** Position and size of a part of Fiji's window, from the Mac's System Events. */
	private String tell(String what) throws Exception {
		return run("osascript", "-e", "tell application \"System Events\" to tell (first process whose unix id is " + fiji.ask("pid") + ")", "-e", "set {x, y} to position of " + what, "-e", "set {w, h} to size of " + what,
			"-e", "return (x as text) & \" \" & y & \" \" & w & \" \" & h", "-e", "end tell");
	}

	/** The place of menu m in the bar, of its item i, or of that one's first item, from Windows. */
	private String windows(int m, int i, int depth) throws Exception {
		String[] script = {
			"Add-Type @'",
			"using System; using System.Runtime.InteropServices;",
			"public static class M {",
			"  [StructLayout(LayoutKind.Sequential)] public struct R { public int l, t, r, b; }",
			"  [DllImport(\"user32.dll\")] public static extern IntPtr GetMenu(IntPtr w);",
			"  [DllImport(\"user32.dll\")] public static extern IntPtr GetSubMenu(IntPtr m, int i);",
			"  [DllImport(\"user32.dll\")] public static extern bool GetMenuItemRect(IntPtr w, IntPtr m, uint i, out R r);",
			"  [DllImport(\"user32.dll\", CharSet = CharSet.Unicode)] public static extern IntPtr FindWindow(string c, string t);",
			"  [DllImport(\"user32.dll\")] public static extern bool SetProcessDPIAware();",
			"}",
			"'@",
			"[void][M]::SetProcessDPIAware()",
			"$w = [M]::FindWindow([NullString]::Value, '" + title() + "'); $m = [M]::GetMenu($w); $r = New-Object M+R",
			depth == 0 ? "[void][M]::GetMenuItemRect($w, $m, " + m + ", [ref]$r)" : "[void][M]::GetMenuItemRect([IntPtr]::Zero, " + (depth == 1 ? "[M]::GetSubMenu($m, " + m + "), " + i : "[M]::GetSubMenu([M]::GetSubMenu($m, " + m + "), " + i + "), 0") + ", [ref]$r)",
			"\"$($r.l) $($r.t) $($r.r - $r.l) $($r.b - $r.t)\"" };
		File f = File.createTempFile("menu", ".ps1");
		Files.write(f.toPath(), String.join("\r\n", script).getBytes("UTF-8"));
		try { return run("powershell", "-NoProfile", "-ExecutionPolicy", "Bypass", "-File", f.getPath()); }
		finally { f.delete(); }
	}

	private String title() throws Exception {
		for (String w : fiji.ask("windows").split("\n")) if (w.startsWith("ij.ImageJ\t") || w.contains("ImageJ\t(Fiji Is Just)")) return w.split("\t")[1];
		throw new Wrong("Fiji's main window", fiji.ask("windows"));
	}

	/** What a program prints; it gets 30 s. */
	static String run(String... command) throws Exception {
		File o = File.createTempFile("said", ".txt");
		try {
			Process p = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(o).start();
			if (!p.waitFor(30, TimeUnit.SECONDS)) { p.destroyForcibly(); throw new Wrong("an answer of " + command[0] + " within 30 s", "none"); }
			String s = new String(Files.readAllBytes(o.toPath()), "UTF-8").trim();
			if (p.exitValue() != 0) throw new Wrong(command[0] + " answers", s);
			return s;
		}
		finally { o.delete(); }
	}
}
