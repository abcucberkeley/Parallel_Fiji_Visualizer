package edu.abc.berkeley;

import java.awt.Rectangle;
import java.io.*;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/** A running Fiji, seen from outside: started by its own launcher as a user starts it, asked through DeskPlugin. */
final class Fiji {
	/** One image open in Fiji. */
	static final class Image {
		String id, title, size, axes, at, bits, kind, windowTitle;

		int[] position() { return Arrays.stream(at.split("/")).mapToInt(Integer::parseInt).toArray(); }

		@Override
		public String toString() { return title + " " + size + " " + axes + " " + bits + " bits " + kind; }
	}

	final Process process;
	final File tmp;
	/** What its launcher and native code print, what Java prints (see UpdateQuestion), and the folder of the run that Java takes for the user's home. */
	private final File said, saidJava, home;
	private final File out, answers;
	private final String name;
	private int port;
	private String pid = "?";
	private final int[] read = new int[2];
	private static boolean askedAlready;

	/** Starts Fiji; name: of its files in out, among them the temporary folder it gets; over: options that go before the launcher's own, or "". */
	Fiji(File launcher, File out, String name, List<String> javaOptions, String over) throws Exception {
		this.out = out;
		this.name = name;
		tmp = new File(out, "tmp_" + name);
		Files.createDirectories(tmp.toPath());
		said = new File(out, name + ".fiji.txt");
		saidJava = new File(out, name + ".java.txt");
		Files.deleteIfExists(saidJava.toPath());
		// ImageJ keeps its settings there; a Mac's in a folder that it takes to be there
		home = new File(out, "home");
		Files.createDirectories(new File(home, "Library/Preferences").toPath());
		answers = new File(out, name + ".port");
		Files.deleteIfExists(answers.toPath());
		ProcessBuilder b = new ProcessBuilder(launcher.getPath(), "--", "-run", "PFV Desktop Check");
		b.directory(launcher.getParentFile());
		b.environment().put("DESK_PORT", answers.getPath());
		// (java.io.tmpdir this way, as neither a Mac's nor a Linux's Java asks an environment variable for it)
		List<String> options = new ArrayList<String>(javaOptions);
		options.add("-Djava.io.tmpdir=" + tmp.getPath());
		options.add("-Duser.home=" + home.getPath());
		options.add("-Ddesk.home=" + home.getPath());
		options.add("-Ddesk.said=" + saidJava.getPath());
		options.add("-XX:ErrorFile=" + new File(out, name + ".crash_%p.txt").getPath());
		options.add("-javaagent:" + new File(out, "classes/agent.jar").getPath());
		b.environment().put("JAVA_TOOL_OPTIONS", String.join(" ", options));
		if (!over.isEmpty()) b.environment().put("_JAVA_OPTIONS", over);
		b.redirectErrorStream(true).redirectOutput(said);
		process = b.start();
	}

	/** Fiji's main method ended with an error in which nothing of the plugin's appears. */
	static final class Broken extends Exception {
		private static final long serialVersionUID = 1;

		Broken(String error) { super(error); }
	}

	private static final String MAIN_FAILED = "[ClassLauncher] Error while executing the main method";
	/** The plugin's classes, as Java names them in a stack trace or in an error about a class (and the check's own, in the same package). */
	private static final Pattern PLUGIN = Pattern.compile("(" + Pattern.quote(Fiji.class.getPackage().getName()) + "|" + Pattern.quote(Fiji.class.getPackage().getName().replace('.', '/')) + "|ij[./]plugin[./]Parallel)");

	/** Today's Fiji may start no further then, and stay without a window. */
	private void mainFailed() throws Exception {
		if (!(text(said) + text(saidJava)).contains(MAIN_FAILED)) return;
		Thread.sleep(1500); // (until all of it is written)
		String all = text(said) + text(saidJava), error = all.substring(all.indexOf(MAIN_FAILED));
		// (whatever of the plugin's was printed in this start, not only in that error)
		if (PLUGIN.matcher(all).find()) throw new Wrong("Fiji starts", "its main method failed, with the plugin's code in what was printed: " + error.substring(0, Math.min(1500, error.length())));
		String[] lines = error.split("\r?\n");
		throw new Broken(lines[0] + (lines.length > 1 ? " " + lines[1] : "") + " (" + (text(saidJava).contains(MAIN_FAILED) ? saidJava : said).getName() + ")");
	}

	/** Waits until Fiji is there and answers. */
	void started() throws Exception {
		long end = System.nanoTime() + 180_000_000_000L;
		File refused = new File(home.getPath() + ".refused");
		while (!answers.exists()) {
			if (refused.exists()) {
				Thread.sleep(300);
				System.out.println("THE CHECK DOES NOT START FIJI: " + new String(Files.readAllBytes(refused.toPath()), "UTF-8") + ". Fiji would change your own ImageJ settings. Take -Duser.home out of _JAVA_OPTIONS and DESK_JAVA_OPTIONS.");
				Files.delete(refused.toPath());
				kill();
				System.exit(1);
			}
			mainFailed();
			if (System.nanoTime() > end) throw new Wrong("Fiji's window within 180 s", "nothing; Fiji said: " + tail());
			if (!process.isAlive() && process.exitValue() != 0) throw new Wrong("Fiji starts", "it ended with " + process.exitValue() + ": " + tail());
			Thread.sleep(100);
		}
		port = Integer.parseInt(new String(Files.readAllBytes(answers.toPath()), "US-ASCII").trim());
		pid = ask("pid");
		until("Fiji's main window", 60, () -> ask("ready").equals("true"));
		// (its question about updates would come between the first steps; it is asked at the first start only, and not without
		// newer files or network)
		if (!askedAlready) {
			askedAlready = true;
			came(20, () -> ask("asked").equals("true"));
			Thread.sleep(700);
			if (Hand.MAC) System.out.println("macOS' question about local networks: " + MacQuestion.answered(30));
		}
	}

	private static String text(File f) throws IOException { return f.exists() ? new String(Files.readAllBytes(f.toPath()), "UTF-8") : ""; }

	/** Whether Java crashed: the report it leaves, or what it prints then; null if it did not. */
	String crash() throws IOException {
		File[] l = out.listFiles((d, n) -> n.startsWith(name + ".crash_"));
		if (l != null && l.length > 0) return "Java crashed: " + l[0].getName();
		return (text(said) + text(saidJava)).contains("fatal error has been detected") ? "Java crashed: see " + said.getName() : null;
	}

	/** What the process ended with that was started here: Java's own value where the launcher runs Java in itself. */
	String exit() { return process.isAlive() ? "no exit value yet" : "exit value " + process.exitValue() + (pid.equals("" + process.pid()) ? "" : " (its launcher's)"); }

	String tail() throws IOException {
		String s = text(said) + text(saidJava);
		return s.substring(Math.max(0, s.length() - 1500));
	}

	/** Asks DeskPlugin; an answer that does not come within 40 s is a hang. */
	String ask(String... question) throws Exception {
		try (Socket s = new Socket()) {
			s.connect(new InetSocketAddress("127.0.0.1", port), 10_000);
			s.setSoTimeout(40_000);
			Writer w = new OutputStreamWriter(s.getOutputStream(), "UTF-8");
			w.write(String.join("\t", question) + "\n");
			w.flush();
			ByteArrayOutputStream b = new ByteArrayOutputStream();
			byte[] buffer = new byte[65536];
			for (int n; (n = s.getInputStream().read(buffer)) > 0;) b.write(buffer, 0, n);
			String a = b.toString("UTF-8");
			if (a.isEmpty()) throw new Wrong("an answer to " + String.join(" ", question), "none");
			if (a.charAt(0) == '-') throw new Wrong("an answer to \"" + String.join(" ", question) + "\"", a.substring(1));
			return a.substring(1);
		}
	}

	static int[] numbers(String s) { return Arrays.stream(s.trim().split("\\s+")).mapToInt(Integer::parseInt).toArray(); }

	Rectangle place(String... question) throws Exception {
		int[] n = numbers(ask(question));
		return new Rectangle(n[0], n[1], n[2], n[3]);
	}

	List<Image> images() throws Exception {
		List<Image> l = new ArrayList<Image>();
		for (String line : ask("images").split("\n")) {
			String[] p = line.split("\t", -1);
			if (p.length < 8) continue;
			Image i = new Image();
			i.id = p[0]; i.title = p[1]; i.size = p[2]; i.axes = p[3]; i.at = p[4]; i.bits = p[5]; i.kind = p[6]; i.windowTitle = p[7];
			l.add(i);
		}
		return l;
	}

	boolean has(String title) throws Exception { return ask("windows").contains("\t" + title + "\t"); }

	/** What Java and Fiji printed since the last call. */
	String printed() throws IOException {
		String news = "";
		for (int k = 0; k < 2; k++) {
			String s = text(k == 0 ? said : saidJava);
			news += s.substring(Math.min(read[k], s.length()));
			read[k] = s.length();
		}
		return news;
	}

	interface Test { boolean ok() throws Exception; }

	/** Waits for a condition; if it does not come in time, that is what is wrong. */
	static void until(String what, int seconds, Test ok) throws Exception {
		if (!came(seconds, ok)) throw new Wrong(what + " within " + seconds + " s", "it did not come");
	}

	static boolean came(int seconds, Test ok) throws Exception {
		for (long end = System.nanoTime() + seconds * 1_000_000_000L; System.nanoTime() < end; Thread.sleep(50)) if (ok.ok()) return true;
		return ok.ok();
	}

	/** Seconds until Fiji has ended, or -1. (Its launcher may be another process than Java, or the same.) */
	double ended(int seconds) throws Exception {
		long t = System.nanoTime();
		Optional<ProcessHandle> java = ProcessHandle.of(Long.parseLong(pid));
		if (java.isPresent()) try { java.get().onExit().get(seconds, TimeUnit.SECONDS); }
			catch (java.util.concurrent.TimeoutException e) { return -1; }
		return process.waitFor(seconds, TimeUnit.SECONDS) ? (System.nanoTime() - t) / 1e9 : -1;
	}

	/** What every thread does, by Fiji itself or, if it does not answer any more, by the JDK's jstack. */
	void threads(File to) {
		try {
			if (port == 0) { pid = "" + process.descendants().map(ProcessHandle::pid).reduce((a, b) -> b).orElse(process.pid()); throw new IOException("no answer yet"); }
			Files.write(to.toPath(), ask("threads").getBytes("UTF-8"));
		}
		catch (Exception e) {
			try {
				new ProcessBuilder(System.getProperty("java.home") + File.separator + "bin" + File.separator + "jstack", pid).redirectErrorStream(true).redirectOutput(to).start().waitFor(30, TimeUnit.SECONDS);
			}
			catch (Exception x) { System.out.println("no thread dump: " + x); }
		}
	}

	/** Ends Fiji, its launcher and all they started, and waits until they are gone: until then Windows lets nobody exchange the plugin's jar. */
	void kill() {
		Set<ProcessHandle> all = new LinkedHashSet<ProcessHandle>();
		try { ProcessHandle.of(Long.parseLong(pid)).ifPresent(p -> { all.add(p); p.descendants().forEach(all::add); }); }
		catch (NumberFormatException e) { /* it never said its number */ }
		process.descendants().forEach(all::add);
		all.add(process.toHandle());
		all.forEach(ProcessHandle::destroyForcibly);
		for (ProcessHandle p : all) try { p.onExit().get(20, TimeUnit.SECONDS); }
			catch (Exception e) { System.out.println("process " + p.pid() + " of Fiji's does not end: " + e); }
	}
}
