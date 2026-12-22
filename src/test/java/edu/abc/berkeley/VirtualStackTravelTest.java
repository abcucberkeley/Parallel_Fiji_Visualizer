package edu.abc.berkeley;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.File;
import java.nio.file.Files;

import org.junit.After;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import ij.ParallelVirtualStack;

/**
 * The virtual stack reads along the direction its planes are asked for in:
 * every channel in one read when several are asked for at each place, a run
 * of time points for the time slider, on into the next time point at the last
 * z; and ImageJ's repeated requests for plane 1 cost next to nothing. Counted
 * in reads, not timed, with every plane compared with the file's. Only what
 * the stack offers its users is called here (VirtualStackReadAheadTest looks
 * at the boxes read), so that the counts of any version can be compared.
 */
public class VirtualStackTravelTest {

	private static final int W = 6, H = 5;
	private static final int BLOCK = 16;   // planes of one channel per block, by default
	private static final int[] TCZYX = ZarrAxisOrder.roles("tczyx");

	@Rule
	public TemporaryFolder tmp = new TemporaryFolder();

	@BeforeClass
	public static void nativesRequired() {
		Natives.required();
	}

	/** No thread holds a file of the test's folder when it is deleted. */
	@After
	public void readersEnd() throws InterruptedException {
		for (Thread t : Thread.getAllStackTraces().keySet())
			if (t.getName().equals("PFV block read-ahead")) t.join(60000);
	}

	/** An image of c channels, z slices and t time points and its virtual stack, each request compared with the file. */
	private final class Image {
		final int c, z, t;
		final long[] shape;
		final File dir;
		final ParallelVirtualStack stack;

		Image(int c, int z, int t) throws Exception {
			this.c = c;
			this.z = z;
			this.t = t;
			shape = new long[] { t, c, z, H, W };
			dir = new File(tmp.getRoot(), c + "_" + z + "_" + t + ".zarr");
			if (!dir.exists()) ZarrFixture.writeV3Zstd(dir, shape, new long[] { 1, 1, Math.min(z, 16), H, W }, new String[] { "t", "c", "z", "y", "x" });
			stack = new ParallelVirtualStack(ZarrImage.open(dir), 0, 0, 0, W, H, z) {
				@Override
				protected long freeHeapBytes() {
					return Long.MAX_VALUE / 4;   // not as earlier tests left it
				}
			};
			ask(0, 0, 0);   // as opening it does
		}

		/** Asks for a plane (0-based), as ImageJ does. */
		void ask(int ci, int zi, int ti) {
			short[] p = (short[]) stack.getProcessor(1 + ci + c * (zi + z * ti)).getPixels();
			assertArrayEquals(c + " channels: c" + ci + " z" + zi + " t" + ti, ZarrFixture.plane(shape, TCZYX, ci, zi, ti), p);
		}

		void assertReads(String what, int most) {
			int reads = stack.getBlockReads();
			assertTrue(what + " of " + c + " channels, " + z + " slices, " + t + " time points: " + reads + " reads, at most " + most + " expected", reads <= most);
		}
	}

	/** Duplicate, statistics and composites ask for every channel at each z: one read per 16 slices of all of them, once the first z has shown which. */
	@Test
	public void stackOrderReadsEveryChannelAtOnce() throws Exception {
		for (int c : new int[] { 2, 3, 7 }) {
			Image image = new Image(c, 128, 1);
			for (int z = 0; z < 128; z++)
				for (int ci = 0; ci < c; ci++) image.ask(ci, z, 0);
			image.assertReads("walking", c + 128 / BLOCK);
		}
	}

	/** The same without reading ahead, as saves go. */
	@Test
	public void stackOrderWithoutReadingAhead() throws Exception {
		Image image = new Image(3, 128, 1);
		image.stack.setReadAhead(false);
		for (int z = 0; z < 128; z++)
			for (int c = 0; c < 3; c++) image.ask(c, z, 0);
		image.assertReads("walking without reading ahead", 3 + 128 / BLOCK);
	}

	/** Fewer slices than a block, a last block cut short, and on through the time points. */
	@Test
	public void stackOrderOfUnevenSizes() throws Exception {
		for (int[] s : new int[][] { { 3, 5, 6 }, { 2, 37, 3 }, { 7, 17, 2 }, { 3, 1, 40 } }) {
			Image image = new Image(s[0], s[1], s[2]);
			for (int t = 0; t < s[2]; t++)
				for (int z = 0; z < s[1]; z++)
					for (int c = 0; c < s[0]; c++) image.ask(c, z, t);
			// A single slice per time point: runs of time points
			int blocks = s[1] == 1 ? 6 : (s[1] + BLOCK - 1) / BLOCK * s[2];
			image.assertReads("walking", s[0] + blocks);
		}
	}

	/** The composite's z slider, backwards, and turning round on the way. */
	@Test
	public void compositeBackwardsAndTurningRound() throws Exception {
		Image image = new Image(3, 128, 1);
		for (int z = 127; z >= 0; z--)
			for (int c = 0; c < 3; c++) image.ask(c, z, 0);
		image.assertReads("walking backwards", 1 + 3 + 128 / BLOCK);

		image = new Image(3, 128, 1);
		for (int z = 0; z < 40; z++)
			for (int c = 0; c < 3; c++) image.ask(c, z, 0);
		for (int z = 39; z >= 0; z--)
			for (int c = 0; c < 3; c++) image.ask(c, z, 0);
		image.assertReads("walking to slice 40 and back", 10);
	}

	/** The time slider, one channel and composite, forwards and backwards: runs of 1, 2, 4, 8 and then 16 time points. */
	@Test
	public void timeSliderReadsRunsOfTimePoints() throws Exception {
		Image image = new Image(3, 32, 48);
		int opened = image.stack.getBlockReads();
		for (int t = 0; t < 48; t++) image.ask(0, 16, t);
		image.assertReads("the time slider", opened + 1 + 6);

		image = new Image(3, 32, 48);
		for (int t = 47; t >= 0; t--) image.ask(1, 16, t);
		image.assertReads("the time slider backwards", opened + 1 + 6);

		image = new Image(3, 32, 48);
		for (int t = 0; t < 48; t++)
			for (int c = 0; c < 3; c++) image.ask(c, 16, t);
		image.assertReads("the time slider of a composite", opened + 3 + 6);
	}

	/** A projection asks for plane 1 before every channel and time point: one read each time at most, and nothing in use is lost for it. */
	@Test
	public void planeOneAskedForAgainAndAgain() throws Exception {
		Image image = new Image(2, 64, 4);
		for (int t = 0; t < 4; t++)
			for (int c = 0; c < 2; c++) {
				image.ask(0, 0, 0);
				for (int z = 0; z < 64; z++) image.ask(c, z, t);
			}
		image.assertReads("a projection", 8 * 64 / BLOCK + 8);

		// Between any two planes of a walk, too
		image = new Image(3, 64, 2);
		for (int t = 0; t < 2; t++)
			for (int z = 0; z < 64; z++)
				for (int c = 0; c < 3; c++) {
					image.ask(c, z, t);
					image.ask(0, 0, 0);
				}
		image.assertReads("walking with plane 1 between", 3 + 2 * 64 / BLOCK + 3);
	}

	/** One channel reads as it did in 1.6.4: jumps, the scroll after one, turning round, one time point, small and large z. */
	@Test
	public void oneChannelReadsNoMoreThanBefore() throws Exception {
		for (int c : new int[] { 1, 3 }) {
			Image image = new Image(c, 128, 1);
			for (int z = 0; z < 128; z++) image.ask(0, z, 0);
			image.assertReads("scrolling", 128 / BLOCK);

			image = new Image(c, 128, 1);
			for (int z = 0; z < 20; z++) image.ask(0, z, 0);   // 0-15, 16-31, 32-47 ahead
			for (int z = 90; z < 120; z++) image.ask(0, z, 0);   // 80-95, 96-111, 112-127
			image.assertReads("a jump and scrolling on", 6);
			for (int z = 119; z >= 81; z--) image.ask(0, z, 0);   // 80-95 again, 64-79
			image.assertReads("turning round", 8);
		}
	}

	/** Two places far apart compared plane by plane (or read by two threads): blocks, not single planes. */
	@Test
	public void twoPlacesInTurnReadBlocks() throws Exception {
		Image image = new Image(1, 128, 2);
		for (int z = 0; z < 48; z++) {
			image.ask(0, z, 0);
			image.ask(0, z + 64, 0);
		}
		image.assertReads("two places in turn", 2 * 3 + 2);
		image = new Image(1, 128, 2);
		for (int z = 0; z < 48; z++) {
			image.ask(0, z, 0);
			image.ask(0, z, 1);
		}
		image.assertReads("two time points in turn", 2 * 3 + 2);
	}

	/** A chunk that cannot be read fails its own planes only, not those that would have been read with them. */
	@Test
	public void anUnreadableChunkFailsItsOwnPlanesOnly() throws Exception {
		Image image = new Image(3, 32, 12);
		// Channel 1, slices 16-31, of time point 5
		Files.write(new File(image.dir, "c/5/1/1/0/0").toPath(), new byte[] { 1, 2, 3, 4, 5, 6, 7, 8 });
		for (int t = 0; t < 12; t++)
			for (int c = 0; c < 3; c++) {
				if (c != 1 || t != 5) image.ask(c, 20, t);
				else {
					try {
						image.stack.getProcessor(1 + c + 3 * (20 + 32 * t));
					}
					catch (RuntimeException e) {
						continue;
					}
					fail("the unreadable chunk was read");
				}
			}
		for (int z = 0; z < 16; z++)
			for (int c = 0; c < 3; c++) image.ask(c, z, 5);
	}
}
