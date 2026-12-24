package edu.abc.berkeley;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.junit.Assume.assumeTrue;

import java.io.File;
import java.lang.management.ManagementFactory;
import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.junit.After;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.rules.Timeout;

/**
 * On Windows the big native buffer of a read is freed on a thread of its own
 * (freed_aside.h): one at a time, only while there is memory for what others
 * may want meanwhile, and waited for by a read whose own buffer does not fit
 * beside it. Neither the end of Java nor the unloading of the library waits
 * for that thread or is harmed by it.
 */
public class FreedAsideTest {
	@Rule
	public final TemporaryFolder tmp = new TemporaryFolder();
	@Rule
	public final Timeout limit = new Timeout(180, TimeUnit.SECONDS);

	private static final int W = 256, H = 200, SLICES = 20;
	private static final long PLENTY = 1L << 50;

	private final ParallelReadNative reader = new ParallelReadNative();

	@BeforeClass
	public static void windowsOnly() {
		Natives.required();
		assumeTrue("Windows only", System.getProperty("os.name").startsWith("Windows"));
	}

	@Before
	@After
	public void noneLeft() throws Exception {
		ParallelReadNative.freedAsideForTests(0, -1, -1, 0);
		while (freeing() > 0) Thread.sleep(5);
	}

	private static long freeing() {
		return ParallelReadNative.freedAside()[0];
	}

	private static long count() {
		return ParallelReadNative.freedAside()[1];
	}

	private static long waits() {
		return ParallelReadNative.freedAside()[2];
	}

	/** Through each of the three buffers: cpp-tiff's of a whole TIFF, that of an ImageJ stack's slabs, and that of a Zarr. */
	private interface Read {
		void run() throws Exception;
	}

	private List<Read> reads() throws Exception {
		List<Read> all = new ArrayList<>();
		for (boolean block : new boolean[] { false, true }) {
			String path = TiffFixture.write(tmp.newFile(), W, H, SLICES, 2, block).getPath();
			all.add(() -> {
				short[][] planes = reader.parallelReadTiffUINT16(path);
				assertEquals(2 * SLICES, planes.length);
				for (int p = 0; p < planes.length; p++)
					for (int i = 0; i < W * H; i++)
						if (planes[p][i] != TiffFixture.value(p / 2, p % 2, i)) fail("block " + block + ", plane " + p + ", pixel " + i);
			});
		}
		long[] shape = { 200, 256, 20 };
		int[] axes = ZarrAxisOrder.roles("yxz");
		String zarr = ZarrFixture.writeV2(new File(tmp.getRoot(), "a" + System.nanoTime() + ".zarr"), shape, new long[] { 64, 64, 10 }, 'F', null).getPath();
		short[][] stored = ZarrFixture.planes(shape, axes, new long[3], shape);
		all.add(() -> assertArrayEquals(stored, reader.parallelReadZarrUINT16(zarr, new long[3], shape, axes)));
		return all;
	}

	/** While one buffer waits to be freed, other reads go on, right in every pixel, and free their own. */
	@Test
	public void oneAtATime() throws Exception {
		for (Read first : reads()) {
			noneLeft();
			ParallelReadNative.freedAsideForTests(1, PLENTY, PLENTY, 3000);
			long before = count(), waited = waits(), began = System.nanoTime();
			first.run();
			long bytes = freeing();
			assertTrue("being freed: " + bytes, bytes >= (long) W * H * 2 * SLICES);
			for (Read next : reads()) next.run();
			if (System.nanoTime() - began < 2_500_000_000L) {
				assertEquals("still the first", bytes, freeing());
				assertEquals(before + 1, count());
			}
			assertEquals("no read waited", waited, waits());
		}
	}

	/** A read whose buffer does not fit beside the one being freed waits for it. */
	@Test
	public void waitsWhenItDoesNotFit() throws Exception {
		for (Read first : reads())
			for (Read next : reads()) for (boolean physical : new boolean[] { true, false }) {
				noneLeft();
				ParallelReadNative.freedAsideForTests(1, PLENTY, PLENTY, 1000);
				long waited = waits(), before = count();
				first.run();
				assertTrue(freeing() > 0);
				ParallelReadNative.freedAsideForTests(1, physical ? 1 << 20 : PLENTY, physical ? PLENTY : 1 << 20, 1000);
				next.run();
				assertEquals("waited", waited + 1, waits());
				assertEquals("and freed its own, as there is no room", 0, freeing());
				assertEquals(before + 1, count());
			}
	}

	/** With too little memory for what Java or another read may want meanwhile, and for small buffers, all is as without the thread. */
	@Test
	public void freedAtOnce() throws Exception {
		long heap = Runtime.getRuntime().maxMemory() - Runtime.getRuntime().totalMemory();
		for (Read read : reads()) {
			long before = count();
			for (long room : new long[] { 0, 511L << 20, Math.max(0, heap - (64L << 20)) }) {
				ParallelReadNative.freedAsideForTests(1, PLENTY, room, 0);
				read.run();
			}
			ParallelReadNative.freedAsideForTests(1, 512L << 20, PLENTY, 0);
			read.run();
			ParallelReadNative.freedAsideForTests(0, PLENTY, PLENTY, 0);
			read.run();
			assertEquals(before, count());
		}
	}

	/** The process's memory does not grow over many reads, among them ones that are stopped or fail. */
	@Test
	public void everyBufferIsFreed() throws Exception {
		File whole = TiffFixture.write(tmp.newFile(), 1024, 1024, 16, 1, false), cut = tmp.newFile();
		byte[] all = Files.readAllBytes(whole.toPath());
		Files.write(cut.toPath(), java.util.Arrays.copyOf(all, all.length - 3 * 1024 * 1024));
		short[][] planes = new short[16][1024 * 1024];
		ParallelReadNative.freedAsideForTests(1, PLENTY, PLENTY, 0);
		long before = 0, began = count();
		for (int i = 0; i < 60; i++) {
			if (i == 15) before = committed();
			String path = (i % 3 == 1 ? cut : whole).getPath();
			StopFlag stop = new StopFlag();
			if (i % 3 == 2) stop.raiseAtForTests(2);
			try {
				stop.during(() -> reader.parallelReadTiffUINT16(path, planes));
				assertEquals(0, i % 3);
			}
			catch (RuntimeException e) {
				assertTrue(i + ": " + e, i % 3 != 0);
			}
		}
		noneLeft();
		assertTrue("some on the thread", count() > began);
		long grew = committed() - before;
		assertTrue("45 reads of 32 MB each left " + (grew >> 20) + " MB", grew < 300L << 20);
	}

	private static long committed() {
		return ((com.sun.management.OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean()).getCommittedVirtualMemorySize();
	}

	/** Java ends at once while the thread still has a buffer to free, and the library may be unloaded meanwhile. */
	@Test
	public void endsAndUnloads() throws Exception {
		String path = TiffFixture.write(tmp.newFile(), W, H, SLICES, 1, false).getPath();
		for (String how : new String[] { "end", "unload" }) {
			List<String> command = new ArrayList<>();
			command.add(Paths.get(System.getProperty("java.home"), "bin", "java").toString());
			if (System.getProperty("pfv.natives.dir") != null) command.add("-Dpfv.natives.dir=" + System.getProperty("pfv.natives.dir"));
			command.add("-Djava.awt.headless=true");
			command.add("-cp");
			command.add(System.getProperty("java.class.path"));
			command.add(Child.class.getName());
			command.add(how);
			command.add(path);
			File out = tmp.newFile();
			Process p = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(out).start();
			if (!p.waitFor(60, TimeUnit.SECONDS)) {
				p.destroyForcibly();
				fail(how + ": still running after a minute");
			}
			long ended = System.currentTimeMillis();
			String said = new String(Files.readAllBytes(out.toPath()));
			assertEquals(how + ": " + said, 0, p.exitValue());
			assertTrue(how + ": " + said, said.contains("DONE "));
			if (how.equals("end")) {
				long took = ended - Long.parseLong(said.replaceAll("(?s).*DONE (\\d+).*", "$1"));
				assertTrue("ended after " + took + " ms", took < 10_000);
			}
		}
	}

	/** A Java of its own: ends while a buffer waits for 30 s to be freed, or drops the plugin's classes, and with them the library, while one waits for 3 s. Both end as Fiji does (Java 8 hangs where main returns after the natives were unloaded, with any read). */
	public static class Child {
		public static void main(String[] a) throws Exception {
			if (a[0].equals("end")) {
				read(ParallelReadNative.class, a[1], 30_000);
				System.out.println("DONE " + System.currentTimeMillis());
				System.exit(0);
			}
			WeakReference<ClassLoader> loader = readInAnotherLoader(a[1]);
			for (int i = 0; i < 25 && loader.get() != null; i++) {
				System.gc();
				System.runFinalization();
				Thread.sleep(50);
			}
			boolean gone = loader.get() == null;
			Thread.sleep(4000);
			// (Java 21 keeps them, whatever natives are loaded: there only that nothing breaks is tested)
			System.out.println(gone || !System.getProperty("java.version").startsWith("1.8") ? "DONE 0" : "The classes were not unloaded");
			System.exit(0);
		}

		private static WeakReference<ClassLoader> readInAnotherLoader(String path) throws Exception {
			List<URL> urls = new ArrayList<>();
			for (String p : System.getProperty("java.class.path").split(File.pathSeparator)) urls.add(new File(p).toURI().toURL());
			ClassLoader loader = new URLClassLoader(urls.toArray(new URL[0]), ClassLoader.getSystemClassLoader().getParent());
			read(loader.loadClass(ParallelReadNative.class.getName()), path, 3000);
			return new WeakReference<>(loader);
		}

		private static void read(Class<?> natives, String path, int hold) throws Exception {
			Object reader = natives.getConstructor().newInstance();
			Method set = natives.getDeclaredMethod("freedAsideForTests", long.class, long.class, long.class, int.class), state = natives.getDeclaredMethod("freedAside");
			set.setAccessible(true);
			state.setAccessible(true);
			set.invoke(null, 1L, PLENTY, PLENTY, hold);
			natives.getMethod("parallelReadTiffUINT16", String.class).invoke(reader, path);
			if (((long[]) state.invoke(null))[0] == 0) throw new IllegalStateException("Nothing is being freed");
		}
	}
}
