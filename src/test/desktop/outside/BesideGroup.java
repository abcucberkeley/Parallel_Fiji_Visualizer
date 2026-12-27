package edu.abc.berkeley;

import java.io.File;
import java.nio.file.Files;
import java.util.*;
import java.util.regex.Pattern;

/** One of Beside's groups, seen from outside: starts it in a Fiji of its own, takes over its results, and ends it if it hangs. */
final class BesideGroup {
	/** What these open or write has no counterpart in ImageJ: it is compared with what the last release makes of the same files. */
	static final List<String> NEEDS_BOTH = Arrays.asList("folder", "save");
	/** Seconds without a new result after which a group is taken for hung. */
	private static final int SILENCE = 180;
	/** How the comparisons with it begin what they expect; table.py knows them by it. */
	static final String SAME = "the same as the last release makes";
	/** What the plugin prints where a group spoils files on purpose. */
	private static final String SPOILED = "has changed since it was opened|cannot be read any more|Decompression error";
	/** A line of a stack trace in the plugin's code; the check's own classes, in the same package, are none of it. */
	private static final Pattern PLUGIN = Pattern.compile("\\sat [^\n]*(" + Pattern.quote(BesideGroup.class.getPackage().getName() + ".") + "(?!(Beside|Boxed|Copies|DeskPlugin|Drawing|Folders|Lost|Others|Pictures|Saves|Starts|TestFiles|Virtual)\\b)|ij\\.plugin\\.Parallel)");
	/** The new jar's results of this group, for the comparison with the last release's. */
	private static final Map<String, String> MADE = new HashMap<String, String>();

	private final Desk desk;

	BesideGroup(Desk desk) { this.desk = desk; }

	void run(String group) throws Exception {
		File results = new File(desk.out, group + "_" + desk.jar + ".steps.txt");
		Files.deleteIfExists(results.toPath());
		if (!desk.step("Fiji starts", "Fiji's window", () -> { Fiji f = desk.start(""); return desk.about + ", plugin " + f.ask("jar"); })) { if (desk.fiji != null) desk.fiji.kill(); return; }
		Fiji fiji = desk.fiji;
		File own = new File(desk.files, "beside"); // (ByHand has other files of the same names)
		Files.createDirectories(own.toPath());
		fiji.ask("group", group, results.getPath(), own.getPath());
		int read = 0;
		boolean end = false;
		long last = System.nanoTime();
		while (!end) {
			List<String> lines = results.exists() ? Files.readAllLines(results.toPath()) : new ArrayList<String>();
			// (the last line may be only half written)
			for (; read < lines.size() && lines.get(read).endsWith("\t."); read++) {
				last = System.nanoTime();
				String[] p = lines.get(read).split("\t", -1);
				if (p[0].equals("END")) end = true;
				else if (p[0].equals("made")) made(group, p[1], p[2]);
				else desk.row(p[1], p[0], p[2], p[3], Double.parseDouble(p[4]), p[5]);
			}
			if (end) break;
			if (!fiji.process.isAlive()) {
				desk.step("the group's end", "Fiji runs until the group is done", () -> { throw new Wrong("Fiji runs until the group is done", "it ended, " + fiji.exit() + "; " + (fiji.crash() == null ? "" : fiji.crash() + "; ") + fiji.tail()); });
				break;
			}
			if (System.nanoTime() - last > SILENCE * 1e9) {
				desk.step("the group's end", "a new result within " + SILENCE + " s", () -> { throw new Wrong("a new result within " + SILENCE + " s", "Fiji hangs"); });
				break;
			}
			Thread.sleep(200);
		}
		String printed = fiji.printed();
		String faults = faults(printed, group.equals("changed") || group.equals("lost") ? SPOILED : null);
		if (!faults.isEmpty()) desk.step("printed by Java", "no error of the plugin's", () -> { throw new Wrong("no error of the plugin's", faults.replaceAll("(?s)^(.{1200}).*", "$1")); });
		else if (printed.contains("Exception")) desk.note("printed by Java", printed.substring(Math.max(0, printed.indexOf("Exception") - 100)).replaceAll("(?s)^(.{1200}).*", "$1"));
		fiji.kill();
	}

	private void made(String group, String name, String hash) {
		String key = group + "\t" + name;
		if (desk.jar.equals("new")) { MADE.put(key, hash); return; }
		String is = MADE.remove(key);
		desk.row(name + COMPARED, hash.equals(is) ? "ok" : "FAIL", SAME + ": " + hash, is == null ? "this jar did not make it" : is, 0, "");
	}

	private static final String COMPARED = ", compared with the last release";

	/** After both jars: what the new one made and the last one did not is not compared, and so not known to be right. */
	static void uncompared(Desk desk, String group) {
		for (String key : new TreeSet<String>(MADE.keySet())) if (key.startsWith(group + "\t")) {
			desk.row(key.substring(group.length() + 1) + COMPARED, "FAIL", SAME, "not compared: the last release's jar did not make it", 0, "");
			MADE.remove(key);
		}
	}

	/** The errors that Java printed with the plugin's code in their stack trace, but for those that are expected (null: none). */
	static String faults(String printed, String expected) {
		StringBuilder all = new StringBuilder(), one = new StringBuilder();
		for (String line : (printed + "\nend").split("\r?\n")) {
			if (!line.matches("\\s+(at |\\.\\.\\. ).*|Caused by: .*")) {
				if (PLUGIN.matcher(one).find() && (expected == null || !Pattern.compile(expected).matcher(one).find())) all.append(one);
				one.setLength(0);
			}
			one.append(line).append('\n');
		}
		return all.toString();
	}
}
