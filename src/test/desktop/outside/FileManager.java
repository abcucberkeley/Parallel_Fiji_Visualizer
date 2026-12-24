package edu.abc.berkeley;

import java.awt.Rectangle;
import java.io.File;
import java.nio.file.Files;

/** A window of the system's own file manager (Explorer or Finder), and where a file's icon is in it. */
final class FileManager {
	private FileManager() { }

	/** Opens the folder in a window at the upper left; the place of the file's icon on the screen. */
	static Rectangle show(File folder, String file) throws Exception {
		int[] r = Fiji.numbers(Hand.MAC ? finder(folder, file) : explorer(folder, file));
		return new Rectangle(r[0], r[1], r[2], r[3]);
	}

	static void close() throws Exception {
		if (Hand.MAC) MenuByHand.run("osascript", "-e", "tell application \"Finder\" to close every window");
		else powershell("(New-Object -ComObject Shell.Application).Windows() | ForEach-Object { $_.Quit() }");
	}

	/** Finder says where an icon's middle is below its window's bar with the title, which is 28 points high (no tool bar, no side bar). */
	private static String finder(File folder, String file) throws Exception {
		return MenuByHand.run("osascript", "-e", "tell application \"Finder\"", "-e", "activate", "-e", "set w to make new Finder window to (POSIX file \"" + folder.getPath() + "\" as alias)",
			"-e", "set toolbar visible of w to false", "-e", "set statusbar visible of w to false", "-e", "set current view of w to icon view", "-e", "set bounds of w to {10, 110, 390, 400}",
			"-e", "set arrangement of icon view options of w to not arranged", "-e", "set icon size of icon view options of w to 64", "-e", "set position of file \"" + file + "\" of w to {120, 100}", "-e", "delay 2",
			"-e", "set {x, y} to position of file \"" + file + "\" of w", "-e", "set {l, t, r, b} to bounds of w", "-e", "return ((l + x - 10) as text) & \" \" & (t + 28 + y - 10) & \" 20 20\"", "-e", "end tell");
	}

	/** Explorer's windows are found by the shell, the file in it by what Windows offers to screen readers. */
	private static String explorer(File folder, String file) throws Exception {
		return powershell(
			"Add-Type -AssemblyName UIAutomationClient, UIAutomationTypes",
			"Start-Process explorer.exe '\"" + folder.getPath() + "\"'",
			"$shell = New-Object -ComObject Shell.Application; $w = $null",
			"for ($k = 0; $k -lt 40 -and -not $w; $k++) { Start-Sleep -Milliseconds 500; $w = $shell.Windows() | Where-Object { $_.LocationURL -like '*" + folder.getName() + "*' } | Select-Object -First 1 }",
			"if (-not $w) { throw 'no Explorer window came' }",
			"$w.Left = 5; $w.Top = 100; $w.Width = 500; $w.Height = 420; Start-Sleep -Seconds 2",
			"$root = [System.Windows.Automation.AutomationElement]::FromHandle([IntPtr]$w.HWND)",
			"$type = New-Object System.Windows.Automation.PropertyCondition([System.Windows.Automation.AutomationElement]::ControlTypeProperty, [System.Windows.Automation.ControlType]::ListItem)",
			"$item = $root.FindAll([System.Windows.Automation.TreeScope]::Descendants, $type) | Where-Object { $_.Current.Name -like '" + file.replaceAll("\\.[^.]*$", "") + "*' } | Select-Object -First 1",
			"if (-not $item) { throw 'the file is not in the window' }",
			"$b = $item.Current.BoundingRectangle; \"$([int]$b.X) $([int]$b.Y) $([Math]::Min(80, [int]$b.Width)) $([int]$b.Height)\"");
	}

	private static String powershell(String... script) throws Exception {
		File f = File.createTempFile("manager", ".ps1");
		Files.write(f.toPath(), ("$ErrorActionPreference = 'Stop'\r\n" + String.join("\r\n", script)).getBytes("UTF-8"));
		try { return MenuByHand.run("powershell", "-NoProfile", "-ExecutionPolicy", "Bypass", "-File", f.getPath()); }
		finally { f.delete(); }
	}
}
