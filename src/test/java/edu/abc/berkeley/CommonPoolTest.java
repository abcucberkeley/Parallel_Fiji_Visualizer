package edu.abc.berkeley;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import ij.ParallelVirtualStack;

/**
 * Java's common pool belongs to all of Fiji: its threads may be busy, or wait
 * for a virtual stack that is reading, while planes are allocated. The
 * allocation uses those that come and waits for no other. In Java processes
 * of their own, with pools of none to three threads, as computers of one to
 * four cores have them; one that hangs shows its threads and ends.
 */
public class CommonPoolTest {

	private static final int W = 40, H = 30, PLANES = 48;
	/** t, c, z, y, x */
	private static final long[] SHAPE = { 1, 1, PLANES, H, W };
	private static final int LIMIT_SECONDS = 60;

	@Rule
	public TemporaryFolder tmp = new TemporaryFolder();

	private void inPoolsOf(String how, int... sizes) throws Exception {
		Natives.required();
		TiffFixture.write(new File(tmp.getRoot(), "a.tif"), W, H, PLANES, 1, false);
		ZarrFixture.writeV3(new File(tmp.getRoot(), "a.zarr"), SHAPE, new long[] { 1, 1, 2, H, W }, 'C', new String[] { "t", "c", "z", "y", "x" });
		for (int size : sizes) {
			List<String> command = new ArrayList<>();
			command.add(new File(System.getProperty("java.home"), "bin/java").getPath());
			command.addAll(Arrays.asList("-Xmx256m", "-Djava.awt.headless=true", "-Djava.io.tmpdir=" + System.getProperty("java.io.tmpdir"),
				"-Djava.util.concurrent.ForkJoinPool.common.parallelism=" + size));
			String natives = System.getProperty("pfv.natives.dir");
			if (natives != null) command.add("-Dpfv.natives.dir=" + natives);
			command.addAll(Arrays.asList("-cp", System.getProperty("java.class.path"), Child.class.getName(), how, tmp.getRoot().getPath()));
			File log = new File(tmp.getRoot(), how + size + ".log");
			Process child = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log).start();
			boolean ended = child.waitFor(2 * LIMIT_SECONDS, TimeUnit.SECONDS);
			if (!ended) child.destroyForcibly().waitFor();
			String out = new String(Files.readAllBytes(log.toPath()), StandardCharsets.UTF_8);
			assertTrue(how + ", a pool of " + size + " threads: did not end; its output:\n" + out, ended);
			assertEquals(how + ", a pool of " + size + " threads; its output:\n" + out, 0, child.exitValue());
		}
	}

	/** Another plugin or a script asks one stack for its planes in a parallel stream. */
	@Test
	public void aParallelStreamOverAVirtualStack() throws Exception {
		inPoolsOf("stream", 0, 1, 2, 3);
	}

	/** Every thread of the pool is busy with something that does not end, and tasks go on being given to it. */
	@Test
	public void aPlaneWhileThePoolIsBlocked() throws Exception {
		inPoolsOf("blocked", 0, 1, 2, 3);
	}

	/** The work goes on without helpers, takes those that come, and does not end before one that has begun. */
	@Test(timeout = 60000)
	public void allThatBegunIsWaitedForAndNoMore() {
		for (int round = 0; round < 2000; round++) {
			AtomicInteger running = new AtomicInteger(), begun = new AtomicInteger();
			HeapFit.fromAllCores(4, () -> {
				begun.incrementAndGet();
				running.incrementAndGet();
				Thread.yield();
				running.decrementAndGet();
			}, () -> { });
			assertEquals("still at work", 0, running.get());
			int then = begun.get();
			assertTrue("begun by " + then, then >= 1 && then <= 4);
			Thread.yield();
			assertEquals("begun after the end", then, begun.get());
		}
	}

	/** With the heap full Java can end a pool's thread without a word (see HeapFit): the work it had begun is over. */
	@Test
	public void aLostThreadsWorkIsOver() throws Exception {
		HeapFit.Helper helper = new HeapFit.Helper(() -> { }, Thread.currentThread());
		helper.by = Thread.currentThread();
		assertFalse(helper.ended());
		Thread lost = new Thread(() -> { });
		lost.start();
		lost.join();
		helper.by = lost;
		assertTrue(helper.ended());
	}

	/**
	 * A thread can also lose the helper's end and live on (a task of another
	 * plugin that joined and caught the error, a thread that is not the
	 * pool's): the caller does not wait for it. One still at work it does.
	 */
	@Test(timeout = 60000)
	public void aLivingThreadsLostWorkIsOver() throws Exception {
		long before = HeapFit.stackNanos;
		HeapFit.stackNanos = 20_000_000L;
		CountDownLatch begun = new CountDownLatch(1), over = new CountDownLatch(1);
		Thread worker = new Thread(() -> {
			HeapFit.Helper h = new HeapFit.Helper(() -> begun.countDown(), Thread.currentThread());
			h.compute();
			try {
				over.await();
			}
			catch (InterruptedException e) {
				// ends
			}
		});
		try {
			worker.start();
			begun.await();
			// Begun by the worker, which is at something else by now and will never say that it is done
			HeapFit.Helper lost = new HeapFit.Helper(() -> { }, Thread.currentThread());
			lost.by = worker;
			assertFalse("the thread lives", lost.ended());
			assertFalse("interrupted", lost.await(HeapFit.stackNanos));

			// At work through many looks at its stack: until the caller waits (it has taken the interrupt) and a while longer
			AtomicBoolean done = new AtomicBoolean();
			CountDownLatch end = new CountDownLatch(1);
			Thread caller = Thread.currentThread();
			Thread ends = new Thread(() -> {
				try {
					while (caller.isInterrupted()) Thread.sleep(1);
					Thread.sleep(300);
				}
				catch (InterruptedException e) {
					// ends
				}
				end.countDown();
			});
			HeapFit.Helper busy = new HeapFit.Helper(() -> {
				try {
					end.await();
				}
				catch (InterruptedException e) {
					throw new RuntimeException(e);
				}
				done.set(true);
			}, Thread.currentThread());
			Thread works = new Thread(() -> busy.compute());
			works.start();
			while (busy.by == null) Thread.yield();
			caller.interrupt();
			ends.start();
			assertTrue("the interrupt was not told", busy.await(HeapFit.stackNanos));
			assertTrue("not waited for", done.get());
		}
		finally {
			HeapFit.stackNanos = before;
			over.countDown();
		}
	}

	/**
	 * Looks at a thread's stack with ever more room, from none to all of the
	 * heap, and a wait with the heap full break nothing: Java 9 and later load a class for the first
	 * stack given, and when that ran out of memory every later look threw, and
	 * every later exception's trace.
	 */
	@Test
	public void looksWithTheHeapFullBreakNothing() throws Exception {
		File log = new File(tmp.getRoot(), "looks.log");
		Process child = new ProcessBuilder(new File(System.getProperty("java.home"), "bin/java").getPath(), "-Xmx32m", "-XX:+UseSerialGC",
			"-Djava.awt.headless=true", "-cp", System.getProperty("java.class.path"), Looks.class.getName()).redirectErrorStream(true)
			.redirectOutput(log).start();
		boolean ended = child.waitFor(2 * LIMIT_SECONDS, TimeUnit.SECONDS);
		if (!ended) child.destroyForcibly().waitFor();
		String out = new String(Files.readAllBytes(log.toPath()), StandardCharsets.UTF_8);
		assertTrue("did not end:\n" + out, ended);
		assertEquals(out, 0, child.exitValue());
	}

	/** The Java process of the test above. */
	public static final class Looks {
		/** The heap: a chain of arrays, each holding the next at 0, the smallest first. */
		static volatile Object[] hold;
		static volatile boolean full = false;

		private static void fill() {
			for (int size : new int[] { 1 << 14, 14, 2 }) {
				// (64 KB in small ones, to be given back bit by bit)
				if (size == 14) hold = (Object[]) hold[0];
				try {
					for (;;) {
						Object[] next = new Object[size];
						next[0] = hold;
						hold = next;
					}
				}
				catch (OutOfMemoryError e) {
					// the next smaller size
				}
			}
		}

		public static void main(String[] args) throws Exception {
			Thread worker = new Thread(() -> {
				try {
					Thread.sleep(Long.MAX_VALUE);
				}
				catch (InterruptedException e) {
					// ends
				}
			});
			worker.setDaemon(true);
			worker.start();
			// (this also has Java initialize HeapFit, as any helper of the plugin's has been begun by it)
			HeapFit.stackNanos = 0;
			HeapFit.Helper lost = new HeapFit.Helper(() -> { }, Thread.currentThread());
			lost.by = worker;
			fill();
			int looks = 0;
			long given = 0;
			// (200 bytes and 2 % more each time; no method is first called here, which can take memory)
			while (hold != null && given < 1 << 20) {
				try {
					lost.left();
				}
				catch (OutOfMemoryError e) {
					// (await looks again)
				}
				looks++;
				long more = given + 200 + given / 50;
				while (hold != null && given < more) {
					given += 16 + 4 * hold.length;
					hold = (Object[]) hold[0];
				}
			}
			hold = null;
			assertTrue("the thread's work is not seen to be over, after " + looks + " looks", lost.left());
			try {
				Arrays.asList(1).forEach(i -> {
					throw new IllegalStateException("shown");
				});
			}
			catch (IllegalStateException e) {
				assertTrue(e.getStackTrace().length > 0);
			}
			Thread frees = new Thread(() -> {
				try {
					// (what it does with the heap full it has done before, and needs no memory)
					while (!full) Thread.sleep(1);
					Thread.sleep(300);
				}
				catch (InterruptedException e) {
					// ends
				}
				hold = null;
			});
			frees.start();
			full = false;
			Thread.sleep(50);
			// The first wait of all, most of it with the heap full, neither throws nor goes on for ever
			fill();
			full = true;
			lost.await(HeapFit.stackNanos);
			hold = null;
			frees.join();
			System.out.println(looks + " looks");
			System.exit(0);
		}
	}

	/** What fails in a helper or the caller is thrown once the others are done; an interrupt is kept. */
	@Test(timeout = 60000)
	public void failuresAndInterruptsReachTheCaller() {
		Thread caller = Thread.currentThread();
		for (boolean inCaller : new boolean[] { true, false }) {
			AtomicBoolean stopped = new AtomicBoolean(), helped = new AtomicBoolean();
			String thrown = "nothing";
			caller.interrupt();
			try {
				HeapFit.fromAllCores(2, () -> {
					if (inCaller == (Thread.currentThread() == caller)) {
						helped.set(true);
						throw new IllegalStateException("failed");
					}
					// (the caller gives a busy pool's thread the time to come)
					long until = System.nanoTime() + 20_000_000_000L;
					while (!inCaller && !helped.get() && System.nanoTime() < until) Thread.yield();
				}, () -> stopped.set(true));
			}
			catch (IllegalStateException e) {
				thrown = e.getMessage();
			}
			assertTrue("the interrupt was lost", Thread.interrupted());
			assertEquals("failed", thrown);
			assertEquals(inCaller, stopped.get());
		}
	}

	/** The Java process: args are what to do and the folder with the images. */
	public static final class Child {
		public static void main(String[] args) throws Exception {
			Thread watch = new Thread(() -> {
				try {
					Thread.sleep(LIMIT_SECONDS * 1000L);
				}
				catch (InterruptedException e) {
					return;
				}
				System.out.println("HANGS:");
				for (ThreadInfo t : ManagementFactory.getThreadMXBean().dumpAllThreads(false, false)) System.out.print(t);
				Runtime.getRuntime().halt(3);
			}, "watch");
			watch.setDaemon(true);
			watch.start();
			ParallelVirtualStack[] first = { stack(args[1], false), stack(args[1], true) };
			short[][][] expected = new short[2][PLANES][];
			for (int k = 0; k < 2; k++)
				for (int n = 0; n < PLANES; n++) expected[k][n] = ((short[]) first[k].getPixels(n + 1)).clone();
			if (args[0].equals("stream")) {
				// (one thread alone, in a pool of none, takes minutes for all rounds: as many as fit)
				long until = System.nanoTime() + 10_000_000_000L;
				int round = 0;
				for (; round < 300 && System.nanoTime() < until; round++) {
					int k = round % 2;
					ParallelVirtualStack stack = stack(args[1], k == 1);
					IntStream.range(0, 4 * PLANES).parallel().forEach(i -> check(stack, expected[k], i * (i / 7 % 2 == 0 ? 1 : 5) % PLANES));
				}
				System.out.println(round + " rounds");
			}
			else blocked(args[1], expected);
			System.out.println("done");
			System.exit(0);
		}

		private static void check(ParallelVirtualStack stack, short[][] expected, int n) {
			assertArrayEquals("plane " + n, expected[n], (short[]) stack.getPixels(n + 1));
		}

		private static ParallelVirtualStack stack(String dir, boolean zarr) {
			ParallelVirtualStack stack = zarr ? new ParallelVirtualStack(ZarrImage.open(new File(dir, "a.zarr")), 0, 0, 0, W, H, PLANES) {
				@Override
				protected long freeHeapBytes() {
					return Long.MAX_VALUE / 4;
				}
			} : new ParallelVirtualStack(TiffImage.open(new File(dir, "a.tif").getPath())) {
				@Override
				protected long freeHeapBytes() {
					return Long.MAX_VALUE / 4;
				}
			};
			stack.setMaxBlockPlanes(4);
			return stack;
		}

		private static void blocked(String dir, short[][][] expected) throws Exception {
			ForkJoinPool pool = ForkJoinPool.commonPool();
			int size = Integer.getInteger("java.util.concurrent.ForkJoinPool.common.parallelism");
			CountDownLatch begun = new CountDownLatch(size), end = new CountDownLatch(1);
			for (int i = 0; i < size; i++) pool.execute(() -> {
				begun.countDown();
				try {
					end.await();
				}
				catch (InterruptedException e) {
					// ends
				}
			});
			begun.await();
			// (a few at a time: none is run before the end)
			AtomicBoolean over = new AtomicBoolean();
			for (int i = 0; i < 4; i++) {
				Thread t = new Thread(() -> {
					for (int k = 0; k < 20000 && !over.get(); k++) {
						pool.execute(() -> { });
						if (k % 20 == 0) Thread.yield();
					}
				});
				t.setDaemon(true);
				t.start();
			}
			for (int round = 0; round < 40; round++) {
				ParallelVirtualStack stack = stack(dir, round % 2 == 1);
				for (int n = 0; n < PLANES; n++) check(stack, expected[round % 2], n);
			}
			over.set(true);
			end.countDown();
		}
	}
}
