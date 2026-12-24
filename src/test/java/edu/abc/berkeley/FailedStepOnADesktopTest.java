package edu.abc.berkeley;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;
import static org.junit.Assume.assumeFalse;

import java.awt.GraphicsEnvironment;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.concurrent.TimeUnit;

import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.JUnitCore;
import org.junit.runner.Result;
import org.junit.runner.notification.Failure;

/**
 * Runs FailedStepTest, StepsTest and SlidersTest where Java has a display, as on Windows and the Mac, in
 * a Java of its own without one: its windows are made without their
 * constructors, and would be drawn here. Elsewhere they run by themselves.
 */
public class FailedStepOnADesktopTest {
	@Rule
	public final TemporaryFolder tmp = new TemporaryFolder();

	@BeforeClass
	public static void natives() {
		Natives.required();
	}

	@Test
	public void failedStepsWithoutTheDisplay() throws Exception {
		assumeFalse("(they run by themselves)", GraphicsEnvironment.isHeadless());
		File java = new File(System.getProperty("java.home"), "bin/java.exe");
		if (!java.exists()) java = new File(System.getProperty("java.home"), "bin/java");
		String natives = System.getProperty("pfv.natives.dir");
		File log = tmp.newFile("log.txt");
		Process p = new ProcessBuilder(java.getPath(), "-Xmx512m", "-Djava.awt.headless=true",
			natives == null ? "-Dpfv.requireNatives=true" : "-Dpfv.natives.dir=" + natives,
			"-cp", System.getProperty("java.class.path"), Run.class.getName()).redirectErrorStream(true).redirectOutput(log).start();
		boolean ended = p.waitFor(600, TimeUnit.SECONDS);
		if (!ended) p.destroyForcibly().waitFor(10, TimeUnit.SECONDS);
		String out = new String(Files.readAllBytes(log.toPath()), StandardCharsets.UTF_8);
		if (!ended) fail("not ended after 600 s; its output:\n" + out);
		assertEquals("exit code; its output:\n" + out, 0, p.exitValue());
		System.out.print(out);
	}

	/** That Java's program: exits with 0 only if every test ran and passed. */
	public static final class Run {
		public static void main(String[] args) {
			Result r = new JUnitCore().run(FailedStepTest.class, StepsTest.class, SlidersTest.class);
			for (Failure f : r.getFailures()) System.out.println(f.getTestHeader() + ": " + f.getTrace());
			System.out.println(r.getRunCount() + " run, " + r.getFailureCount() + " failed, " + r.getAssumptionFailureCount() + " skipped");
			System.exit(r.wasSuccessful() && r.getRunCount() >= 39 && r.getAssumptionFailureCount() == 0 ? 0 : 1);
		}
	}
}
