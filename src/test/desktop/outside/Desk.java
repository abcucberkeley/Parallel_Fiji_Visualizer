package edu.abc.berkeley;

import java.io.*;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.*;

/**
 * Tries the plugin in a real Fiji on a real desktop: starts Fiji, uses it with mouse and keyboard from outside (ByHand), or lets
 * it compare the plugin's image with ImageJ's own (Beside), and writes down of every step what was expected and what was found.
 *
 * Arguments: the folder that holds Fiji, the plugin's jar, the last release's jar (or -), the folder for the results, the groups.
 * A group is one start of Fiji (arrows: one more for each of two tools of Fiji's). The groups of ByHand: mouse, quitnow, replaced, manager, firstplane, together, arrows, times; those of Beside: see there.
 * The plugin in that Fiji is replaced: give it a fresh copy, not one in use. Settings go to a folder "home" in the results.
 * run.sh compiles all this and starts it. It moves the real mouse: do not run it on a desktop in use.
 *
 * Known: a Mac's image window that stays blank. "One of five that is no image" failed twice on macOS 15 with "unreadable", once in
 * 3 runs with release 1.6.4 and once in 9 with later jars: the photos show one window white, without its text line and slider, in
 * one still at the height it had before it got the slider. A trial of 835 such drops on macOS 15 and 26 (668 with an error message
 * among them, 167 without; 3,340 images) found none. Later, on macOS 15, a window of the five was wholly white in 4 of 11 runs with
 * the jars after 1.7.0 and in 1 of 5 with 1.7.0; in a trial of 152 starts (456 drops), in 1. On macOS 26 in none of 11. Java had
 * painted it; the copy to the screen was missing, and any paint brings it. So it is older than 1.7, and lost on Java's way to the screen.
 * Such a step fails with "a white window", and says whether the image came when Java was asked to paint it again. That one step is
 * a "skip" that begins with "known" instead if it is on a Mac, in one window, and all of it came by that. A window that
 * lies under another is none: Fiji's Console, which opens for the first error message, is moved away, any other is named "covered".
 * Take another red step for this only if its photo shows a wholly white window and it does not fail when the job is run again; a wrong
 * picture, a black one, another system or a second time is a fault to look into.
 */
public final class Desk {
	static final String CHECK_JAR = "PFV_Desktop_Check.jar";

	final File launcher, plugins, out, files;
	final Hand hand;
	final List<String> javaOptions = new ArrayList<String>();
	Fiji fiji;
	String jar = "new", group, about = "";
	private final PrintWriter table;
	/** Which start of the group "times" this is, from 1. */
	int turn;
	private int failed, differing, pictures;

	private Desk(File fijiFolder, File out) throws Exception {
		this.out = out;
		Files.createDirectories(out.toPath());
		files = new File(out, "files");
		Files.createDirectories(files.toPath());
		table = new PrintWriter(new OutputStreamWriter(new FileOutputStream(new File(out, "results.tsv"), true), "UTF-8"), true);
		plugins = below(fijiFolder, "plugins", 3);
		launcher = launcher(fijiFolder);
		if (plugins == null || launcher == null) throw new IOException("no Fiji in " + fijiFolder);
		String more = System.getenv("DESK_JAVA_OPTIONS");
		if (more != null && !more.isEmpty()) javaOptions.addAll(Arrays.asList(more.split(" ")));
		hand = new Hand();
		if (Hand.MAC) MacQuestion.watch(new File(out, "questions.txt"), hand);
		// (the console the check itself runs in lies over half the screen)
		if (Hand.WINDOWS) MenuByHand.run("powershell", "-NoProfile", "-Command", "(New-Object -ComObject Shell.Application).MinimizeAll()");
	}

	private static File below(File dir, String name, int deep) {
		File f = new File(dir, name);
		if (f.isDirectory()) return f;
		File[] in = dir.listFiles(File::isDirectory);
		if (in != null && deep > 0) for (File d : in) { File g = below(d, name, deep - 1); if (g != null) return g; }
		return null;
	}

	/** Fiji's own launcher for this system: today's (fiji-...) or the stable one's (ImageJ-...). Never the Mac's x64 one: Intel Macs are not supported. */
	private static File launcher(File dir) {
		String[] names = Hand.MAC ? new String[] { "fiji-macos", "fiji-macos-arm64" } : Hand.WINDOWS ? new String[] { "fiji-windows-x64.exe", "ImageJ-win64.exe" } : new String[] { "fiji-linux-x64", "ImageJ-linux64" };
		for (String n : names) {
			Deque<File> look = new ArrayDeque<File>(Collections.singleton(dir));
			for (int k = 0; k < 400 && !look.isEmpty(); k++) {
				File[] in = look.poll().listFiles();
				if (in != null) for (File f : in) {
					if (f.isFile() && f.getName().equals(n)) return f;
					if (f.isDirectory() && !f.getName().matches("jars|java|plugins|macros|lib|licenses|luts|scripts|retro|samples|images")) look.add(f);
				}
			}
		}
		return null;
	}

	public static void main(String[] a) throws Exception {
		Desk d = new Desk(new File(a[0]).getAbsoluteFile(), new File(a[3]).getAbsoluteFile());
		System.out.println("Fiji's launcher: " + d.launcher);
		d.note("wheel", d.hand.calibrate());
		File last = a[2].equals("-") ? null : new File(a[2]);
		for (String g : a[4].split("[ ,]+")) {
			d.group = g;
			int before = d.failed;
			boolean beside = !Arrays.asList(ByHand.GROUPS).contains(g);
			if (g.equals("times")) {
				d.times(new File(a[1]), last);
				continue;
			}
			d.run(new File(a[1]), "new", beside);
			// What fails with the last release too is not new; what only a hash can compare needs both
			if (last != null && (d.failed > before || beside && BesideGroup.NEEDS_BOTH.contains(g))) {
				int failed = d.failed, differing = d.differing;
				d.run(last, "last", beside);
				if (beside && BesideGroup.NEEDS_BOTH.contains(g)) BesideGroup.uncompared(d, g);
				d.failed = failed + d.differing - differing; // (what the last release does wrong does not count, what differs from it does)
			}
			else if (last == null && BesideGroup.NEEDS_BOTH.contains(g)) d.row("compared with the last release", "skip", BesideGroup.SAME, "no jar of the last release was given", 0, "");
		}
		d.table.close();
		MacQuestion.end();
		Files.write(new File(d.out, "finished").toPath(), new byte[0]); // (table.py looks for it)
		System.out.println(d.failed + " steps failed");
		System.exit(d.failed == 0 ? 0 : 1);
	}

	/** Each jar in two starts of Fiji, in an order that favours none when the machine gets slower or faster meanwhile. */
	private void times(File jar, File last) {
		for (String which : last == null ? new String[] { "new", "new" } : new String[] { "new", "last", "last", "new" }) {
			int before = failed;
			turn++;
			run(which.equals("new") ? jar : last, which, false);
			if (which.equals("last")) failed = before;
		}
		ByHand.medians(this);
	}

	/** The group with one of the jars; what goes wrong between its steps is a failed step too, and the next group goes on. */
	private void run(File from, String which, boolean beside) {
		jar = which;
		fiji = null;
		about = "";
		if (!step("the group's jar", "it takes the place of the one before", () -> install(from, which))) return;
		step("the group", "it comes to its end", () -> {
			if (beside) new BesideGroup(this).run(group); else new ByHand(this).run(group);
			String[] crashes = out.list((d, n) -> n.startsWith(group + "_" + which) && n.contains(".crash_"));
			if (crashes.length > 0) throw new Wrong("Java does not crash", "it left " + Arrays.toString(crashes));
			return "it did";
		});
		if (fiji != null) fiji.kill();
	}

	private String install(File from, String which) throws Exception {
		for (File f : plugins.listFiles((dir, n) -> n.startsWith("Parallel_Fiji_Visualizer"))) {
			// (Windows keeps a file a moment longer than the process that used it)
			IOException[] why = { null };
			if (!Fiji.came(20, () -> {
				try { Files.deleteIfExists(f.toPath()); return true; }
				catch (IOException e) { why[0] = e; return false; }
			})) throw why[0];
		}
		Files.copy(from.toPath(), new File(plugins, "Parallel_Fiji_Visualizer-" + (which.equals("new") ? "9.9.9" : "0.0.1") + ".jar").toPath(), StandardCopyOption.REPLACE_EXISTING);
		return from.getName();
	}

	private boolean broken;

	/**
	 * Starts Fiji, and once in a run of the check a second time if Fiji's main method ended with an error that has nothing of the
	 * plugin's. Known: "this.legacyService is null", once in 442 starts, on Windows. Fiji looks at "-run" on its command line, by which
	 * the check gets into it, with an object it has not filled in. SciJava fills it from a HashMap (ClassUtils) that several of
	 * its threads use without a common lock, so probably an entry was missing (not proven).
	 */
	Fiji start(String name) throws Exception {
		try { launch(name); }
		catch (Fiji.Broken e) {
			if (broken) throw new Wrong("Fiji starts", "Fiji's own main method failed for the second time in this run: " + e.getMessage());
			broken = true;
			note("Fiji started a second time", "Fiji's own main method failed, with nothing of the plugin's in what it printed: " + e.getMessage());
			fiji.kill();
			try { launch(name.isEmpty() ? "second" : name + "_second"); }
			catch (Fiji.Broken again) { throw new Wrong("Fiji starts", "Fiji's own main method failed twice: " + again.getMessage()); }
		}
		about = fiji.ask("about");
		System.out.println(about);
		return fiji;
	}

	private void launch(String name) throws Exception {
		fiji = new Fiji(launcher, out, group + "_" + jar + (name.isEmpty() ? "" : "_" + name), javaOptions, group.equals("toobig") ? "-Xmx900m" : "");
		fiji.started();
	}

	/** A step; returns what it found, or throws. */
	interface Step { String run() throws Exception; }

	/** Runs a step and writes down what came of it; false if it failed. A failure leaves a photo of the screen, and a list of what every thread did. */
	boolean step(String name, String expected, Step s) {
		long t = System.nanoTime();
		try {
			MacQuestion.now();
			String found = s.run();
			row(name, "ok", expected, found, (System.nanoTime() - t) / 1e9, "");
			return true;
		}
		catch (Skipped e) {
			row(name, "skip", expected, e.getMessage(), (System.nanoTime() - t) / 1e9, "");
			return true;
		}
		catch (Throwable e) {
			String want = e instanceof Wrong ? ((Wrong) e).expected : expected, found = e instanceof Wrong ? ((Wrong) e).found : e.toString();
			if (!(e instanceof Wrong)) e.printStackTrace(System.out);
			String photo = photo(name);
			if (fiji != null && fiji.process.isAlive()) fiji.threads(new File(out, photo.replace(".png", ".threads.txt")));
			row(name, "FAIL", want.equals(expected) ? expected : expected + " (" + want + ")", found, (System.nanoTime() - t) / 1e9, photo);
			return false;
		}
	}

	String photo(String name) {
		String f = String.format("%s_%s_%02d_%s.png", group, jar, ++pictures, name.replaceAll("[^A-Za-z0-9]+", "_"));
		hand.photo(new File(out, f));
		return f;
	}

	/** Something worth knowing that is neither right nor wrong. */
	void note(String name, String found) { row(name, "note", "", found, 0, ""); }

	void row(String name, String result, String expected, String found, double seconds, String photo) {
		if (result.equals("FAIL")) failed++;
		if (result.equals("FAIL") && expected.startsWith(BesideGroup.SAME)) differing++;
		String[] p = { group == null ? "" : group, jar, name, result, expected, found, String.format(Locale.ROOT, "%.1f", seconds), photo, about };
		for (int k = 0; k < p.length; k++) p[k] = p[k].trim().replaceAll("\\s*[\\r\\n]+\\s*", " / ").replace('\t', ' ');
		table.println(String.join("\t", p));
		System.out.printf("%-4s %s, %s [%s]: %s%s (%s s)%n", result, p[0], name, jar, result.equals("FAIL") ? "expected " + p[4] + "; found " : "", p[5], p[6]);
	}
}
