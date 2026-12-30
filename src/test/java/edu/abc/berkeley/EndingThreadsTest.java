package edu.abc.berkeley;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * Threads that read with several cores and then end, as those that read ahead
 * for a virtual stack and those of macros do. On a Mac, GCC's OpenMP runtime
 * writes into memory it has given back when such a thread ends, which can change
 * a value of whatever has that memory by then, or crash Fiji later, in any
 * code (endTeamWithThread in jni_marshal.h, which makes it far rarer, tells how).
 * The child process runs under Apple's guard malloc, where touching memory given
 * back ends it at once: without that function, within a few seconds on a Mac of
 * 10 cores. On GitHub's Macs, of 3, one run in three passes without it (4 of 12,
 * macOS 15 and 26), and with it none of 12 failed: one pass there proves little.
 */
public class EndingThreadsTest {

	private static final String GUARD_MALLOC = "/usr/lib/libgmalloc.dylib";
	private static final int W = 8, H = 8, PLANES = 16;
	/** t, c, z, y, x */
	private static final long[] SHAPE = { 1, 1, PLANES, H, W };
	/** The threads of a read, whatever cores there are: each is one more to end with the thread that read. */
	private static final int TEAM = 10;
	private static final int SECONDS = 15, LIMIT_SECONDS = 180;

	@Rule
	public TemporaryFolder tmp = new TemporaryFolder();

	/** Runs Java with args under guard malloc; its exit value, or null if it did not end. Its output goes to log. */
	private Integer guarded(File log, String... args) throws Exception {
		List<String> command = new ArrayList<>();
		command.add(new File(System.getProperty("java.home"), "bin/java").getPath());
		// Java does not find room for its archive of classes, nor for compressed pointers, where guard malloc leaves it
		command.addAll(Arrays.asList("-Xmx256m", "-Xshare:off", "-XX:+IgnoreUnrecognizedVMOptions", "-XX:-UseCompressedOops",
			"-XX:-UseCompressedClassPointers", "-XX:ErrorFile=" + new File(tmp.getRoot(), "crash.log"), "-Djava.awt.headless=true",
			"-Duser.home=" + tmp.getRoot(), "-Djava.io.tmpdir=" + System.getProperty("java.io.tmpdir")));
		command.addAll(Arrays.asList(args));
		ProcessBuilder builder = new ProcessBuilder(command).directory(tmp.getRoot()).redirectErrorStream(true).redirectOutput(log);
		builder.environment().put("DYLD_INSERT_LIBRARIES", GUARD_MALLOC);
		Process child = builder.start();
		boolean ended = child.waitFor(LIMIT_SECONDS, TimeUnit.SECONDS);
		if (!ended) child.destroyForcibly().waitFor();
		return ended ? child.exitValue() : null;
	}

	private static String text(File f) throws Exception {
		return f.exists() ? new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8) : "";
	}

	/** Where Java says it crashed: the frames of its crash log up to the first empty line. */
	private static String frames(String crash) {
		int from = crash.indexOf("Native frames:");
		if (from < 0) return "";
		int to = crash.indexOf("\n\n", from);
		return crash.substring(from, to < 0 ? crash.length() : to);
	}

	@Test
	public void threadsThatReadAndEndTouchNoMemoryGivenBack() throws Exception {
		Assume.assumeTrue("Only macOS has the OpenMP runtime this is about", System.getProperty("os.name").startsWith("Mac"));
		Assume.assumeTrue("This macOS has no guard malloc (" + GUARD_MALLOC + ")", new File(GUARD_MALLOC).exists());
		Natives.required();
		// Guard malloc says on stderr that it is there. macOS leaves it out, without a word, of a Java that is not
		// signed as one that takes DYLD_INSERT_LIBRARIES
		File log = new File(tmp.getRoot(), "version.log");
		Integer exit = guarded(log, "-version");
		Assume.assumeTrue("This Java's signature does not let guard malloc in (it lacks the entitlement "
			+ "com.apple.security.cs.allow-dyld-environment-variables)", text(log).contains("GuardMalloc["));
		assertEquals("Java does not start under guard malloc:\n" + text(log), Integer.valueOf(0), exit);

		ZarrFixture.writeV3(new File(tmp.getRoot(), "a.zarr"), SHAPE, new long[] { 1, 1, 1, H, W }, 'C', new String[] { "t", "c", "z", "y", "x" });
		List<String> args = new ArrayList<>();
		String natives = System.getProperty("pfv.natives.dir");
		if (natives != null) args.add("-Dpfv.natives.dir=" + new File(natives).getAbsolutePath());
		StringBuilder classPath = new StringBuilder();
		for (String p : System.getProperty("java.class.path").split(File.pathSeparator))
			classPath.append(classPath.length() == 0 ? "" : File.pathSeparator).append(new File(p).getAbsolutePath());
		args.addAll(Arrays.asList("-cp", classPath.toString(), Child.class.getName(), new File(tmp.getRoot(), "a.zarr").getPath()));
		log = new File(tmp.getRoot(), "child.log");
		exit = guarded(log, args.toArray(new String[0]));
		assertEquals("Java crashed (memory given back was used) or failed (null: did not end) while threads that had read ended; "
			+ frames(text(new File(tmp.getRoot(), "crash.log"))) + "\nIts output:\n" + text(log), Integer.valueOf(0), exit);
	}

	/** The Java process: args are the Zarr. */
	public static final class Child {
		public static void main(String[] args) throws Exception {
			ZarrImage image = ZarrImage.open(new File(args[0]));
			AtomicReference<Throwable> failed = new AtomicReference<>();
			Runnable read = () -> {
				try {
					ParallelReadNative.limitThreads(TEAM);
					Object[] planes = image.readPlanes(0, PLANES);
					for (int z = 0; z < PLANES; z++)
						assertArrayEquals("plane " + z, ZarrFixture.plane(SHAPE, new int[] { 4, 3, 2, 1, 0 }, 0, z, 0), (short[]) planes[z]);
				}
				catch (Throwable e) {
					failed.compareAndSet(null, e);
				}
			};
			// The reads do use several threads: they stay while the thread that read does
			final int lasting = 4;
			int before = threads();
			CountDownLatch done = new CountDownLatch(lasting), end = new CountDownLatch(1);
			for (int i = 0; i < lasting; i++) new Thread(() -> {
				read.run();
				done.countDown();
				try {
					end.await();
				}
				catch (InterruptedException e) {
					// ends
				}
			}).start();
			done.await();
			int more = threads() - before;
			end.countDown();
			System.out.println(more + " threads more after " + lasting + " reads");
			// (Java may start or end some of its own meanwhile)
			assertTrue("the reads use one thread each: " + more + " more", more >= lasting * TEAM / 2);

			long until = System.nanoTime() + SECONDS * 1_000_000_000L;
			int reads = 0;
			// One at a time and three together, in turn: either way crashed in seconds
			for (int n = 1; System.nanoTime() < until; n = 4 - n) {
				Thread[] some = new Thread[n];
				for (int i = 0; i < n; i++) (some[i] = new Thread(read)).start();
				for (Thread t : some) t.join();
				reads += n;
			}
			System.out.println(reads + " reads by threads that ended");
			if (failed.get() != null) failed.get().printStackTrace(System.out);
			// (thousands on a Mac of 10 cores; a few would show nothing, and on slow cores also many can pass without the function)
			assertTrue("only " + reads + " reads", reads >= 100);
			System.exit(failed.get() == null ? 0 : 1);
		}

		/** All threads of this process, also those Java does not know. */
		private static int threads() throws Exception {
			String pid = ManagementFactory.getRuntimeMXBean().getName().split("@")[0];
			ProcessBuilder builder = new ProcessBuilder("/bin/ps", "-M", "-p", pid).redirectErrorStream(true);
			builder.environment().remove("DYLD_INSERT_LIBRARIES");
			Process ps = builder.start();
			int lines = 0;
			try (BufferedReader out = new BufferedReader(new InputStreamReader(ps.getInputStream(), StandardCharsets.UTF_8))) {
				while (out.readLine() != null) lines++;
			}
			assertEquals("ps", 0, ps.waitFor());
			// (the first line is the heading)
			return lines - 1;
		}
	}
}
