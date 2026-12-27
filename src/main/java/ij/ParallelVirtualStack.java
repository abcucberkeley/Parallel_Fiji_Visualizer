package ij;
import ij.process.*;
import ij.io.*;
import ij.plugin.FileInfoVirtualStack;
import ij.gui.ImageCanvas;
import ij.util.Tools;
import java.io.*;
import java.lang.reflect.Array;
import java.awt.*;
import java.awt.image.ColorModel;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Properties;

import edu.abc.berkeley.FailedStep;
import edu.abc.berkeley.FastPlanes;
import edu.abc.berkeley.FolderPlanes;
import edu.abc.berkeley.HeapFit;
import edu.abc.berkeley.TiffImage;
import edu.abc.berkeley.UnreadPlane;
import edu.abc.berkeley.ZarrImage;

/**
 * The planes of a Zarr or TIFF image too large for memory, or of a folder's
 * files, read as they are shown. An ImageJ VirtualStack, so that ImageJ's own commands (Save As Tiff,
 * Duplicate, Substack) treat it as one. Every public method of VirtualStack
 * is overridden, as VirtualStack's own fields describe a folder of files and
 * stay empty here; so must be any that a later ImageJ adds.
 */
public class ParallelVirtualStack extends VirtualStack {
	private static final int INITIAL_SIZE = 100;
	/** Planes of a channel fetched per block read, unless setMaxBlockPlanes says otherwise. */
	public static final int BLOCK_PLANES = 16;
	private String path;
	private int nSlices;
	private String[] names;
	private String[] labels;
	private int bitDepth;
	private Properties  properties;
	private boolean generateData;
	private int[] indexes;  // used to translate non-CZT hyperstack slice numbers
	private int[] planeOfSlice;  // once slices are deleted: the image's plane (1-based) each slice shows
	private int width;
	private int height;

	// --- Block cache ---------------------------------------------------------
	// Reading K consecutive planes costs little more than reading one: the
	// chunk row (256 planes deep for typical zarrs) must be decompressed either
	// way, and each extra plane only adds its copy-out. Measured on a
	// 11985x48696x1100 uint16 zarr with 32 cores: 20 s for 1 plane, 28.6 s for
	// 8, 80 s for 32. So planes are fetched in blocks and served from memory
	// while the user moves on. TIFFs are read the same way, in blocks of
	// consecutive planes: one read of several slices keeps every core busy,
	// where a slice alone often has too few strips to.
	//
	// Which planes make a block follows from how the planes are asked for:
	// - along z (scrolling, or a command): an aligned run of planes of one
	//   channel and time point;
	// - several channels at one place (a composite, or a command that walks the
	//   stack in its order): from the next place on, the same run of those
	//   channels, in one read;
	// - along t (the time slider): one plane of a run of time points;
	// - far away twice in a row (the slider dragged): that plane alone, and the
	//   run around it in the background once the user stays there.
	// The blocks used last are kept, so stepping back across a block boundary,
	// or going back and forth between two places, is free.
	//
	// While planes are asked for in order, one background thread reads the
	// block after the current one (before it, going back), so that crossing
	// into it does not stall the event thread for a whole block read. Reads
	// stay one at a time: a request outside the blocks held waits for the read
	// under way, which is often the very block it needs.
	private ZarrImage zarr;
	private TiffImage tiff;
	private FolderPlanes folder;
	private long x0, y0, z0;          // the window's corner in the image
	private int depth = 1, channels = 1, frames = 1;
	private int maxBlockPlanes = HeapFit.blockPlanes();   // caps the stall of a single fetch
	private final ArrayList<Block> used = new ArrayList<Block>();   // the blocks planes were served from, the last one used last
	private Block aheadBlock;           // read ahead, no plane of it served yet
	private int blockReads = 0;
	private boolean readAhead = true;   // the user's switch
	private boolean aheadFailed;        // a read ahead ran out of heap, or its thread was lost: no more for this stack
	private Thread aheadThread;         // the read ahead under way, or null
	private Box planned;                // read around the plane shown when the user stays there, or null
	private Box failedAhead;            // the last box a read ahead could not read: not tried again

	private volatile Thread ranged;     // the thread that ranged() works for, or null, and its display range
	private double[] range;
	private volatile double[] updated;  // of a folder in the place of a stack in memory: the image's display range (see update)

	private final FailedStep failedStep = new FailedStep();   // tells the user of a plane that the window could not show

	// --- The direction of travel, from the planes asked for ---
	private static final int NONE = 0, ALONG_Z = 1, ALONG_T = 2;
	private static final int TIME_STEP = 4;   // the time points a step along t may skip, and one more
	private int lastC = -1, lastT = -1, lastZ = -1;   // the plane served last (plane 1 out of turn left out)
	private int axis = NONE, sign = 1;
	private int steps;                  // in a row along axis
	private int jumps;                  // in a row
	private int timeRun = 1;            // time points in the next block along t
	private boolean planeOneAsked;      // the last request was for plane 1, out of turn
	private Channels before = new Channels(0), here = before;   // asked for at the place before, and at the current one so far
	private boolean opening = true;     // only the plane shown on opening was asked for so far
	private boolean apart;              // blocks of several channels ran out of heap: one channel at a time

	// --- The blocks to read and keep for the channels asked for (see plan) ---
	private int fromC, toC = 1;         // the channels of a block
	private int run = 1;                // its planes along z or t
	private long usedKept;              // planes kept beside the block read ahead

	// --- Whether the planes asked for follow each other (of a folder, see planesPerBlock) ---
	private static final long FEW_BYTES = 64L << 20;   // of the planes read at once after a jump
	private int asked, stride;          // the place (z, then t) asked for last, and the step to it
	private int maxChunkPlanes = Integer.MAX_VALUE;   // caps a read of a whole chunk's planes: less once the heap ran short
	private int travelled;              // steps in a row that were short, or like the one before

	/** The channels asked for at one place. */
	private static final class Channels {
		int first, last, count = 1;

		Channels(int c) {
			first = last = c;
		}

		void add(int c) {
			if (holds(c)) return;
			first = Math.min(first, c);
			last = Math.max(last, c);
			count++;
		}

		boolean holds(int c) {
			return c >= first && c <= last;
		}

		/** Whether they are side by side, with none between them left out. */
		boolean adjacent() {
			return count == last - first + 1;
		}
	}

	/** Planes [z0, z1) of channels [c0, c1) and time points [t0, t1), all 0-based. */
	private static final class Box {
		final int c0, c1, z0, z1, t0, t1;

		Box(int c0, int c1, int z0, int z1, int t0, int t1) {
			this.c0 = c0;
			this.c1 = c1;
			this.z0 = z0;
			this.z1 = z1;
			this.t0 = t0;
			this.t1 = t1;
		}

		int planes() {
			return (c1 - c0) * (z1 - z0) * (t1 - t0);
		}

		boolean holds(int c, int z, int t) {
			return c >= c0 && c < c1 && z >= z0 && z < z1 && t >= t0 && t < t1;
		}

		boolean equals(Box b) {
			return b != null && c0 == b.c0 && c1 == b.c1 && z0 == b.z0 && z1 == b.z1 && t0 == b.t0 && t1 == b.t1;
		}
	}

	/** The planes of a box, in czt order. */
	private static final class Block {
		final Box box;
		final Object[] planes;
		/**
		 * The first plane as it was read. HeapFit counts what was read until
		 * this plane is collected, so it must live as long as the block, also
		 * when the block shows another array for it (see add).
		 */
		@SuppressWarnings("unused")
		private final Object counted;

		Block(Box box, Object[] planes) {
			this.box = box;
			this.planes = planes;
			this.counted = planes[0];
		}

		int index(int c, int z, int t) {
			return (c - box.c0) + (box.c1 - box.c0) * ((z - box.z0) + (box.z1 - box.z0) * (t - box.t0));
		}

		Object plane(int c, int z, int t) {
			return planes[index(c, z, t)];
		}
	}

	/** Upper limit on planes of a channel fetched per block read (default 16); free memory may lower it. */
	public void setMaxBlockPlanes(int planes) {
		maxBlockPlanes = maxChunkPlanes = Math.max(1, planes);
		limited = true;
	}

	private boolean limited;

	/** Takes back setMaxBlockPlanes. Called again it does nothing: a limit that the heap has set since stays. */
	public void liftMaxBlockPlanes() {
		if (!limited) return;
		limited = false;
		maxBlockPlanes = BLOCK_PLANES;
		maxChunkPlanes = Integer.MAX_VALUE;
	}

	private volatile boolean claimed;

	/**
	 * Whether an image that is being read, whose planes this stack shows
	 * meanwhile, has claimed the heap for them all: HeapFit does not count
	 * those read here then.
	 */
	public void setClaimed(boolean claimed) {
		this.claimed = claimed;
	}

	/** The planes per block with which this stack keeps no more than planes (see planesKept); 0 if there is no room for any. */
	public int blockWithin(int planes) {
		return Math.max(0, planes / (channels == 1 ? 3 : 2 * Math.min(channels, 8) + 1));
	}

	/** Number of block reads performed so far, read ahead or on request (diagnostics and tests). */
	public synchronized int getBlockReads() {
		return blockReads;
	}

	/**
	 * Whether the next block is read in the background while planes are
	 * fetched in order (default on). Off, every block is read when a plane
	 * of it is first asked for, as the tests that count reads expect.
	 */
	public synchronized void setReadAhead(boolean on) {
		readAhead = on;
	}

	/** Bytes of one plane's pixels (what they take of the heap may be twice that: HeapFit.needed). */
	private long planeBytes() {
		long bytesPerPixel = bitDepth == 24 ? 4 : Math.max(1, bitDepth / 8);
		return Math.max(1, (long) getWidth() * getHeight() * bytesPerPixel);
	}

	/** How long, in ms, the user stays at a plane jumped to before the planes around it are read. Overridable for tests. */
	protected long pauseMillis() {
		return 100;
	}

	/** The heap's limit. Overridable for tests. */
	protected long maxHeapBytes() {
		return Runtime.getRuntime().maxMemory();
	}

	/** The planes whose pixels are an eighth of the heap. */
	private long planesInAnEighth() {
		return maxHeapBytes() / 8 / planeBytes();
	}

	/**
	 * Planes of one channel per block: a fixed fraction of the heap, rounded
	 * down to a power of two so aligned blocks never straddle a chunk row.
	 * Sizing from the maximum heap (not the free heap) keeps the block size
	 * constant for the life of the stack, so blocks keep lining up and the
	 * blocks held stay reusable. Three blocks may be held (see planesKept):
	 * their pixels are at most three eighths of the heap, which large planes
	 * may take twice (HeapFit).
	 * <p>
	 * A folder's planes may each be in a file of its own, and a block then
	 * takes as many reads: after a jump 4 planes (or 64 MB of them, if that is
	 * fewer) are read at once, and up to four times as many while the planes
	 * asked for follow each other. Of a folder of Zarrs planes that lie in the
	 * same chunks are read together, however many, once the planes asked for
	 * follow each other, as long as they take no more than an eighth of the
	 * heap. (After a jump that would take several times as long.)
	 */
	private int planesPerBlock() {
		long most = Math.min(maxBlockPlanes, planesInAnEighth());
		if (folder != null) {
			int times = travelled < 8 ? 1 : travelled < 16 ? 2 : 4;
			most = Math.min(most, Math.min(4 * times, FEW_BYTES * times / planeBytes()));
			int chunk = folder.planesPerChunk;
			if (chunk > most && travelled >= 8) {
				long room = Math.min(maxChunkPlanes, maxHeapBytes() / 8 / HeapFit.needed(1, planeBytes()));
				if (room >= chunk) return chunk;
				most = Math.max(most, room);
			}
		}
		return Integer.highestOneBit((int) Math.max(1, most));
	}

	/** Notes that plane n is asked for. Its place counts, whatever the channel: a composite asks for several at each. */
	private void travel(int n) {
		int at = (n - 1) / channels;
		// (plane 1 again and again is no move, see planeOne)
		if (at == asked || (n == 1 && lastC >= 0)) return;
		int step = at - asked;
		travelled = Math.abs(step) <= 16 || step == stride ? travelled + 1 : 0;
		stride = step;
		asked = at;
	}

	/**
	 * The most planes kept when channels channels are asked for at each place,
	 * the block read ahead included: three blocks of one channel (the current
	 * one, the one before it and the one read ahead), or, if that is more,
	 * enough for the current block and the one read ahead to hold up to eight
	 * channels, and one of plane 1 beside them (see planeOne), but then no
	 * more than take an eighth of the heap, as HeapFit counts it: what a
	 * virtual stack keeps counts against the next image opened, which should
	 * not open as a virtual stack for it. Where that leaves no room for the block of plane
	 * 1, the plane alone is kept, one more than said here; when the user turns
	 * to more channels, a few planes more may stay until the next read.
	 */
	private long planesKept(int channels) {
		long k = planesPerBlock();
		return Math.max(3 * k, Math.min(channels == 1 ? 0 : (2 * Math.min(channels, 8) + 1) * k, maxHeapBytes() / 8 / HeapFit.needed(1, planeBytes())));
	}

	/**
	 * Chooses the channels and planes of the blocks to read for channel c, and
	 * how many to keep, from the channels asked for at the place before.
	 * Channels side by side are read together if two such blocks can be kept.
	 * Where those would have to be shorter than one channel's, two channels
	 * are read one by one: they do as well with a block each, and short blocks
	 * decompress their chunks more often. Channels read one by one get blocks
	 * short enough to keep one of each.
	 */
	private void plan(int c) {
		int k = planesPerBlock(), count = Math.max(before.count, here.count);
		long kept = planesKept(count);
		long together = apart || before.count == 1 || !before.adjacent() || !before.holds(c) ? 0 : Math.min(k, kept / (2 * before.count));
		if (together == k || (together > 0 && before.count > 2)) {
			fromC = before.first;
			toC = before.last + 1;
			run = blockOf(together, k);
			usedKept = kept - before.count * run + 1;
		}
		else {
			fromC = c;
			toC = c + 1;
			run = blockOf(kept / (count + 1), k);
			usedKept = kept - run;
		}
	}

	/** A block of k planes, or if there is room for fewer only, the power of two below. */
	private static int blockOf(long room, int k) {
		return room >= k ? k : Integer.highestOneBit((int) Math.max(1, room));
	}

	/**
	 * The heap free right now, garbage counted as used: a read ahead only
	 * starts when the heap can take its block without a collection, so it
	 * never competes with the event thread (or another image) for the last
	 * of it. Overridable for tests.
	 */
	protected long freeHeapBytes() {
		Runtime r = Runtime.getRuntime();
		return r.maxMemory() - (r.totalMemory() - r.freeMemory());
	}

	/** Whether planes may be read ahead now: an eighth of the heap stays free beside them, garbage counted as used. */
	private boolean mayReadAhead(int planes) {
		return readAhead && !aheadFailed && freeHeapBytes() - HeapFit.needed(planes, planeBytes()) >= maxHeapBytes() / 8;
	}

	/**
	 * Reads planes [start, end) along z of channel c and time point t
	 * (0-based), with a progress bar when the user waits for them.
	 * Overridable for tests.
	 */
	protected Object[] readBlock(int c, int t, int start, int end, boolean showProgress) {
		if (tiff != null) return tiff.readBlock(start, end, showProgress ? "Reading " + tiff.title : null);
		return readZarr(c, c + 1, start, end, t, t + 1, showProgress);
	}

	/**
	 * Reads planes [zStart, zEnd) of channels [cStart, cEnd) and time points
	 * [tStart, tEnd), in czt order: every read of the stack. Those of one
	 * channel and time point (all of a TIFF's) go through readBlock.
	 * Overridable for tests.
	 */
	protected Object[] readBox(int cStart, int cEnd, int zStart, int zEnd, int tStart, int tEnd, boolean showProgress) {
		if (folder != null) return folder.read(cStart, cEnd, zStart, zEnd, tStart, tEnd, showProgress);
		if (cEnd - cStart == 1 && tEnd - tStart == 1) return readBlock(cStart, tStart, zStart, zEnd, showProgress);
		return readZarr(cStart, cEnd, zStart, zEnd, tStart, tEnd, showProgress);
	}

	private Object[] readZarr(int cStart, int cEnd, int zStart, int zEnd, int tStart, int tEnd, boolean showProgress) {
		long[] from = { x0, y0, z0 + zStart, cStart, tStart }, to = { x0 + getWidth(), y0 + getHeight(), z0 + zEnd, cEnd, tEnd };
		try {
			return showProgress ? zarr.read(from, to, "Reading " + zarr.title) : zarr.read(from, to);
		}
		catch (RuntimeException e) {
			throw zarr.whyNotRead(e);
		}
	}

	private Block read(Box b, boolean showProgress) {
		Object[] planes = readBox(b.c0, b.c1, b.z0, b.z1, b.t0, b.t1, showProgress);
		if (claimed) HeapFit.forget(planes);
		return new Block(b, planes);
	}

	/** The pixels of plane n (1-based, in czt order), reading its block if needed. Called holding this stack's lock. */
	private Object pixelsOf(int n) {
		if (!hasImage()) throw new IllegalStateException("This virtual stack has no image to read");
		int i = n - 1;
		int c = i % channels, z = (i / channels) % depth, t = i / (channels * depth);
		// One read at a time: wait for the one under way, then look again
		if (!isThere(c, z, t)) awaitReadAhead();
		if (i == 0 && lastC >= 0) return planeOne();
		moveTo(c, z, t);
		plan(c);
		Object pixels = heldPixels(c, z, t);
		if (pixels == null) pixels = readOnRequest(c, z, t);
		lookAhead(c, z, t);
		return pixels;
	}

	/**
	 * Plane 1 when it is not the first plane asked for. ImageJ's commands ask
	 * for it again and again, wherever they are (a projection for every
	 * channel and time point, to learn the type), so it is no move. It is
	 * read alone where its block would push out one of several channels.
	 */
	private Object planeOne() {
		planeOneAsked = true;
		opening = false;
		plan(lastC);
		Object pixels = heldPixels(0, 0, 0);
		if (pixels != null) return pixels;
		if (isHeld(0, 0, 0)) return readAlone(0, 0, 0);
		int k = planesPerBlock();
		boolean room = toC - fromC == 1 || usedKept - (toC - fromC) * run >= k;
		return readOnRequest(0, 0, 0, runAlongZ(0, 1, 0, 0, room ? k : 1));
	}

	// --- The blocks held ---

	/** Plane z of channel c and time point t from the blocks held, its block becoming the one used last; null if none has it. */
	private Object heldPixels(int c, int z, int t) {
		// Any block holding it will do: blocks that overlap share their arrays (see add)
		for (int i = 0; i < used.size(); i++) {
			Block b = used.get(i);
			if (b.box.holds(c, z, t) && b.plane(c, z, t) != null) {
				used.remove(i);
				used.add(b);
				return b.plane(c, z, t);
			}
		}
		if (aheadBlock == null || !aheadBlock.box.holds(c, z, t)) return null;
		Block b = aheadBlock;
		aheadBlock = null;
		makeRoom(b.box.planes());
		add(b);
		return b.plane(c, z, t);
	}

	/**
	 * Keeps a block as the one used last. Planes of it that are held already
	 * keep their arrays, which ImageJ may be showing, with the user's changes.
	 * Planes that could not be read with the others of a block (of a folder's
	 * files, see FolderPlanes.read) are null in it: such a block counts as
	 * holding them where blocks to read are chosen (isHeld), so that it is
	 * read once, and each of them is read alone when it is asked for.
	 */
	private void add(Block b) {
		Box n = b.box;
		for (Block h : used)
			for (int t = Math.max(n.t0, h.box.t0); t < Math.min(n.t1, h.box.t1); t++)
				for (int z = Math.max(n.z0, h.box.z0); z < Math.min(n.z1, h.box.z1); z++)
					for (int c = Math.max(n.c0, h.box.c0); c < Math.min(n.c1, h.box.c1); c++)
						if (h.plane(c, z, t) != null) b.planes[b.index(c, z, t)] = h.plane(c, z, t);
		used.add(b);
	}

	/** Drops the blocks used longest ago until planes more may be kept, and a block read ahead that is larger than those read now. */
	private void makeRoom(int planes) {
		long kept = planes;
		for (Block b : used) kept += b.box.planes();
		while (kept > usedKept && !used.isEmpty()) kept -= used.remove(0).box.planes();
		if (aheadBlock != null && aheadBlock.box.planes() > (toC - fromC) * run) aheadBlock = null;
	}

	private boolean isHeld(int c, int z, int t) {
		for (int i = 0; i < used.size(); i++)
			if (used.get(i).box.holds(c, z, t)) return true;
		return aheadBlock != null && aheadBlock.box.holds(c, z, t);
	}

	/** Whether the plane is held and could be read. */
	private boolean isThere(int c, int z, int t) {
		for (Block b : used)
			if (b.box.holds(c, z, t) && b.plane(c, z, t) != null) return true;
		return aheadBlock != null && aheadBlock.box.holds(c, z, t) && aheadBlock.plane(c, z, t) != null;
	}

	/** Whether every plane of the box is held, for the one channel c. */
	private boolean isHeld(int c, Box b) {
		for (int t = b.t0; t < b.t1; t++)
			for (int z = b.z0; z < b.z1; z++)
				if (!isHeld(c, z, t)) return false;
		return true;
	}

	/** The box without the first and last channels held already; null if all are. */
	private Box missing(Box b) {
		int c0 = b.c0, c1 = b.c1;
		while (c0 < c1 && isHeld(c0, b)) c0++;
		while (c1 > c0 && isHeld(c1 - 1, b)) c1--;
		return c0 == c1 ? null : c0 == b.c0 && c1 == b.c1 ? b : new Box(c0, c1, b.z0, b.z1, b.t0, b.t1);
	}

	/** Whether a plane of channel c and time point t within a block of z is held. */
	private boolean isHeldNear(int c, int z, int t) {
		for (int i = Math.max(0, z - run); i <= Math.min(depth - 1, z + run); i++)
			if (isHeld(c, i, t)) return true;
		return false;
	}

	// --- The direction of travel ---

	/** Notes the step from the plane served last to this one. */
	private void moveTo(int c, int z, int t) {
		if (z != lastZ || t != lastT) cancelPlanned();
		if (lastC < 0) {
			here = new Channels(c);
			noteLast(c, z, t);
			return;
		}
		// From plane 1 on: that was a move after all
		if (planeOneAsked && c == 0 && z == 1 && t == 0) {
			here = new Channels(0);
			noteLast(0, 0, 0);
		}
		planeOneAsked = false;
		int dz = z - lastZ, dt = t - lastT;
		if (dz == 0 && dt == 0) {
			// The channel shown on opening counts once it is asked for again
			if (opening) here = new Channels(c);
			else here.add(c);
			opening = false;
			lastC = c;
			return;
		}
		opening = false;
		before = here;
		here = new Channels(c);
		boolean sameChannels = before.holds(c);
		if (sameChannels && dt == 0 && Math.abs(dz) <= run) step(ALONG_Z, dz);
		else if (sameChannels && dz == 0 && Math.abs(dt) <= TIME_STEP) step(ALONG_T, dt);
		else if (sameChannels && dt == 1 && z == 0 && lastZ == depth - 1) step(ALONG_Z, 1);   // on into the next time point
		else {
			axis = NONE;
			steps = 0;
			jumps++;
		}
		noteLast(c, z, t);
	}

	private void noteLast(int c, int z, int t) {
		lastC = c;
		lastZ = z;
		lastT = t;
	}

	private void step(int along, int by) {
		if (axis != along) {
			steps = 0;
			// One plane of a time point takes its chunks whole: a first step
			// reads no other's, and the blocks grow with the travel
			timeRun = 1;
		}
		axis = along;
		sign = by > 0 ? 1 : -1;
		steps++;
		jumps = 0;
	}

	/** The aligned run of k planes around plane z. */
	private Box runAlongZ(int c0, int c1, int z, int t, int k) {
		if (folder != null) {
			int[] of = folder.runAround(z, k);
			return new Box(c0, c1, of[0], of[1], t, t + 1);
		}
		int start = (z / k) * k;
		return new Box(c0, c1, start, Math.min(start + k, depth), t, t + 1);
	}

	/** Time points from t on, in the direction of travel, to the end of its aligned run; the next run is longer. */
	private Box runAlongT(int c0, int c1, int z, int t) {
		int k = Math.min(timeRun, run), start = (t / k) * k;
		timeRun = 2 * k;
		return sign > 0 ? new Box(c0, c1, z, z + 1, t, Math.min(start + k, frames)) : new Box(c0, c1, z, z + 1, start, t + 1);
	}

	/** The box to read now that plane z of channel c and time point t, which is not held, is asked for. */
	private Box boxFor(int c, int z, int t) {
		// Near a plane held it is travel along z, whatever came between (two
		// places compared, or asked for by two threads)
		boolean near = isHeldNear(c, z, t);
		Box b;
		if (axis == ALONG_T && !near) b = runAlongT(fromC, toC, z, t);
		else if (jumps > 1 && !near && mayReadAhead((toC - fromC) * run)) b = new Box(fromC, toC, z, z + 1, t, t + 1);
		else b = runAlongZ(fromC, toC, z, t, run);
		return missing(b);   // plane z of c is not held, so there is some
	}

	// --- Reading ---

	/** Reads the block of plane z of channel c and time point t while the caller waits. */
	private Object readOnRequest(int c, int z, int t) {
		if (isHeld(c, z, t)) return readAlone(c, z, t);
		Box b = damagedAt(c, z, t);
		if (b == null) b = boxFor(c, z, t);
		if (b.c1 - b.c0 > 1 || b.t1 - b.t0 > 1)
			try {
				return readOnRequest(c, z, t, b);
			}
			catch (RuntimeException e) {
				// A chunk of another channel or time point may be the one that cannot be read
				b = runAlongZ(c, c + 1, z, t, run);
			}
		try {
			Object pixels = readOnRequest(c, z, t, b);
			damaged.remove(b);
			return pixels;
		}
		catch (RuntimeException e) {
			isDamaged(b, e);
			throw e;
		}
	}

	/**
	 * The blocks, of one channel and time point, in which damage was seen. A plane of
	 * such a block is only given with the whole block: read alone it may come without
	 * an error though it is damaged itself, or with an error of its neighbour's lost.
	 */
	private final ArrayList<Box> damaged = new ArrayList<Box>();

	private Box damagedAt(int c, int z, int t) {
		for (Box b : damaged) if (b.holds(c, z, t)) return b;
		return null;
	}

	/** Notes the block that could not be read because of e. Not of a folder, whose planes are read each for itself, nor if the file is gone or another one now, which TiffImage and ZarrImage tell by an IllegalStateException. */
	private void isDamaged(Box b, Throwable e) {
		if (folder != null || !(e instanceof RuntimeException) || e instanceof IllegalStateException || b.planes() == 1 || b.c1 - b.c0 > 1 || b.t1 - b.t0 > 1) return;
		for (Box d : damaged) if (d.equals(b)) return;
		damaged.add(b);
	}

	/** For the window to show, never as data: plane n of a block in which damage was seen, read alone, with a line over it that says so. Null if there is none. */
	private ImageProcessor besideDamage(int n, String name) {
		int i = planeOf(n) - 1, c = i % channels, z = (i / channels) % depth, t = i / (channels * depth);
		Object pixels;
		synchronized (this) {
			if (damagedAt(c, z, t) == null) return null;
			try {
				pixels = readBox(c, c + 1, z, z + 1, t, t + 1, false)[0];
			}
			catch (RuntimeException | OutOfMemoryError e) {
				return null;
			}
		}
		if (pixels == null) return null;
		ImageProcessor ip = UnreadPlane.processor(getWidth(), getHeight(), pixels, getColorModel());
		return says(ip, "Damage beside it, may be wrong: " + name, Color.black);
	}

	/** Reads a plane that could not be read with those of its block, or says why it cannot be. */
	private Object readAlone(int c, int z, int t) {
		return readOnRequest(c, z, t, new Box(c, c + 1, z, z + 1, t, t + 1), true);
	}

	private Object readOnRequest(int c, int z, int t, Box b) {
		return readOnRequest(c, z, t, b, false);
	}

	private Object readOnRequest(int c, int z, int t, Box b, boolean alone) {
		cancelPlanned();
		blockReads++;
		boolean prompt = HeapFit.isPrompt();
		for (;;) {
			// The blocks dropped here become garbage before the read allocates. (For
			// a plane that may fail again none is dropped before it was read)
			if (!alone) makeRoom(b.planes());
			try {
				Block block = read(b, true);
				if (alone) makeRoom(b.planes());
				add(block);
				Object pixels = block.plane(c, z, t);
				return pixels != null ? pixels : readAlone(c, z, t);
			}
			catch (OutOfMemoryError e) {
				// Not enough heap for blocks this size: halve them for the rest
				// of the session and try again, with nothing else kept.
				boolean kept = !used.isEmpty() || aheadBlock != null;
				used.clear();
				aheadBlock = null;
				int run = Math.max(b.z1 - b.z0, b.t1 - b.t0);
				if (run > 1) {
					int fewer = Integer.highestOneBit(run - 1);
					maxBlockPlanes = Math.min(maxBlockPlanes, fewer);
					maxChunkPlanes = fewer;
					b = runAlongZ(b.c0, b.c1, z, t, fewer);
				}
				else if (b.c1 - b.c0 > 1) {
					apart = true;
					b = new Box(c, c + 1, z, z + 1, t, t + 1);
				}
				else if (!kept && !prompt) throw e;
				else prompt = false;
				// (before the retry, which would count the blocks just dropped; for a user who waits, only when one plane did not fit)
				if (!prompt) HeapFit.collect();
			}
		}
	}

	/** How long a wait for the read ahead lasts, in ms, before its thread is looked at again. */
	private static final long LOOK_MILLIS = 500;

	/**
	 * Waits for the read ahead under way to end. With the heap full Java can
	 * end its thread without its last lines (see HeapFit): then it is
	 * forgotten, and nothing more is read ahead for this stack.
	 */
	private void awaitReadAhead() {
		boolean interrupted = false;
		while (aheadThread != null) {
			if (!aheadThread.isAlive()) {
				aheadThread = null;
				aheadFailed = true;
				break;
			}
			try {
				wait(LOOK_MILLIS);
			}
			catch (InterruptedException e) {
				// The read cannot be stopped, and the next must not overlap it
				interrupted = true;
			}
		}
		if (interrupted) Thread.currentThread().interrupt();
	}

	/**
	 * After plane z of channel c and time point t was served: reads the block
	 * beyond the current one in the direction of travel in the background,
	 * unless it is held already or the heap is short. After a jump there is no
	 * direction, and nothing is read ahead; after several, which read single
	 * planes, the block around the plane is, once the user stays there.
	 * Channels read one by one read nothing ahead either, and those read
	 * together only once as many are asked for here as at the place before:
	 * the user may have turned to fewer.
	 */
	private void lookAhead(int c, int z, int t) {
		if (!readAhead || aheadFailed || aheadThread != null || (toC - fromC == 1 && (before.count > 1 || here.count > 1))) return;
		if (here.count < before.count) return;
		if (axis == NONE) {
			if (jumps < 2 || planned != null) return;
			final Box around = missing(runAlongZ(fromC, toC, z, t, run));
			if (around == null || around.equals(failedAhead) || !mayReadAhead(around.planes())) return;
			planned = around;
			Thread waiting = startReader(new Runnable() {
				public void run() {
					readWhenStayed(around);
				}
			});
			if (waiting == null) planned = null;
			return;
		}
		// A step in time may be the only one; two are travel
		if (axis == ALONG_T && steps < 2) return;
		Box next = axis == ALONG_Z ? nextAlongZ(z, t) : nextAlongT(z, t);
		final Box b = next == null ? null : missing(next);
		if (b == null || b.equals(failedAhead) || !mayReadAhead(b.planes())) return;
		cancelPlanned();
		// (not in place of the block in use, read for more channels than now)
		if (used.get(used.size() - 1).box.planes() > usedKept) return;
		Thread reader = startReader(new Runnable() {
			public void run() {
				readBoxAhead(b);
			}
		});
		if (reader != null) beginReadAhead(reader);
	}

	/** The run holding the first plane not held in the next run planes of travel along z; null if none, or a block read ahead comes before it. */
	private Box nextAlongZ(int z, int t) {
		for (int i = 1; i <= run; i++) {
			int p = z + sign * i, pt = t;
			if (p < 0) return null;
			if (p >= depth) {
				// On into the next time point, as commands that walk the stack go
				// (a single step may be anything)
				if (steps < 2 || toC - fromC < channels || t + 1 >= frames) return null;
				p = 0;
				pt = t + 1;
			}
			Box place = new Box(fromC, toC, p, p + 1, pt, pt + 1);
			if (isReadAhead(place)) return null;
			if (missing(place) != null) return runAlongZ(fromC, toC, p, pt, run);
			if (pt > t) return null;
		}
		return null;
	}

	/** The same along t. */
	private Box nextAlongT(int z, int t) {
		for (int i = 1; i <= run; i++) {
			int p = t + sign * i;
			if (p < 0 || p >= frames) return null;
			Box place = new Box(fromC, toC, z, z + 1, p, p + 1);
			if (isReadAhead(place)) return null;
			if (missing(place) != null) return runAlongT(fromC, toC, z, p);
		}
		return null;
	}

	/** Whether the block read ahead holds a channel of this place (a box of one z and t). */
	private boolean isReadAhead(Box place) {
		if (aheadBlock == null) return false;
		Box a = aheadBlock.box;
		return a.c0 < place.c1 && place.c0 < a.c1 && a.holds(a.c0, place.z0, place.t0);
	}

	/** A thread doing work, started; null with none to spare: planes are then read when asked for. */
	private static Thread startReader(Runnable work) {
		Thread reader = new Thread(work, "PFV block read-ahead");   // not TiffReadAhead's "PFV read-ahead"
		reader.setDaemon(true);
		try {
			reader.start();
			return reader;
		}
		catch (Throwable e) {
			return null;
		}
	}

	/** Marks reader's read as the one under way, the block read ahead earlier giving way to it. This stack's lock held. */
	private void beginReadAhead(Thread reader) {
		aheadBlock = null;
		makeRoom(0);
		aheadThread = reader;
		blockReads++;
	}

	/** The background thread's work after jumps: reads the box if it is still planned when the user has stayed a while. */
	private void readWhenStayed(Box b) {
		synchronized (this) {
			long pause = pauseMillis(), end = System.nanoTime() + pause * 1000000;
			try {
				for (long left = pause; planned == b && left > 0; left = (end - System.nanoTime()) / 1000000) wait(left);
			}
			catch (InterruptedException e) {
				// nobody interrupts it; read now
			}
			if (planned != b) return;
			planned = null;
			if (aheadThread != null || !mayReadAhead(b.planes())) return;
			beginReadAhead(Thread.currentThread());
		}
		readBoxAhead(b);
	}

	/** Forgets the box planned around a plane jumped to. */
	private void cancelPlanned() {
		if (planned == null) return;
		planned = null;
		notifyAll();   // its thread ends
	}

	/** The background thread's work: reads the box and offers it to the requests. */
	private void readBoxAhead(Box b) {
		Block block = null;
		boolean outOfMemory = false, failed = false;
		Throwable why = null;
		try {
			block = read(b, false);
		}
		catch (OutOfMemoryError e) {
			// The planes read so far are dropped with the error
			outOfMemory = true;
		}
		catch (Throwable e) {
			// The read on request will report it
			failed = true;
			why = e;
		}
		synchronized (this) {
			if (outOfMemory) aheadFailed = true;
			if (failed) failedAhead = b;
			if (failed) isDamaged(b, why);
			if (block != null) aheadBlock = block;
			aheadThread = null;
			notifyAll();
		}
	}

	/**
	 * Whether the stack is known to give every plane an array of its own, so
	 * that a plane may still be held when the next is asked for: ImageJ's
	 * plain stack and FastPlanes' one, whose planes are in memory, ImageJ's
	 * virtual stack of a TIFF or raw file, which reads each plane from the file
	 * into a new array, and this one, which reads every block of planes into
	 * new arrays. Any other class may give one array for every plane, filled
	 * anew each time, or take turns with a few, as nothing in ImageJ forbids:
	 * also any other subclass of these, and one that says it is not virtual. A
	 * plane of such a stack is copied before the next is asked for, or it
	 * becomes another plane.
	 */
	public static boolean givesOwnArrays(ImageStack stack) {
		Class<?> c = stack.getClass();
		return c == ImageStack.class || c == ParallelVirtualStack.class || c == FileInfoVirtualStack.class || FastPlanes.isStack(stack);
	}

	/** Default constructor. */
	public ParallelVirtualStack() { }
	
	public ParallelVirtualStack(int width, int height) {
		super(width, height);
	}

	/** Creates an empty virtual stack.
	 * @param width		image width
	 * @param height	image height
	 * @param cm	ColorModel or null
	 * @param path	file path of directory containing the images
	 * @see #addSlice(String)
	 * @see <a href="http://wsr.imagej.net/macros/js/OpenAsVirtualStack.js">OpenAsVirtualStack.js</a>
	*/
	public ParallelVirtualStack(int width, int height, ColorModel cm, String path) {
		super(width, height);
		setColorModel(cm);
		path = IJ.addSeparator(path);
		this.path = path;
		names = new String[INITIAL_SIZE];
		labels = new String[INITIAL_SIZE];
	}

	/**
	 * The Zarr image in the folder path: its planes [0, depth) of every channel
	 * and time point, width x height from the corner.
	 */
	public ParallelVirtualStack(int width, int height, int depth, ColorModel cm, String path) {
		this(ZarrImage.open(new File(path)), 0, 0, 0, width, height, depth);
	}

	/**
	 * A window of a Zarr image, read as it is shown: width x height from
	 * (x0, y0), the planes [z0, z0 + depth) of every channel and time point,
	 * in ImageJ's czt order.
	 */
	public ParallelVirtualStack(ZarrImage zarr, long x0, long y0, long z0, int width, int height, int depth) {
		super(width, height);
		this.zarr = zarr;
		this.x0 = x0;
		this.y0 = y0;
		this.z0 = z0;
		this.width = width;
		this.height = height;
		this.depth = depth;
		this.channels = (int) zarr.channels();
		this.frames = (int) zarr.frames();
		this.path = IJ.addSeparator(zarr.path);
		this.bitDepth = zarr.displayBits();
		nSlices = channels * depth * frames;
		names = new String[Math.max(1, nSlices)];
		labels = new String[Math.max(1, nSlices)];
		Arrays.fill(names, "");
	}

	/**
	 * Every plane of a TIFF file, in its order (for an ImageJ hyperstack, its
	 * czt order; for several samples per pixel, a slice's samples together).
	 */
	public ParallelVirtualStack(TiffImage tiff) {
		super(tiff.width, tiff.height);
		this.tiff = tiff;
		this.width = tiff.width;
		this.height = tiff.height;
		// Blocks are runs of planes: one channel and time point of tiff.planes() planes
		this.depth = (int) tiff.planes();
		File f = new File(tiff.path);
		this.path = IJ.addSeparator(f.getAbsoluteFile().getParent());
		this.bitDepth = tiff.displayBits();
		nSlices = depth;
		names = new String[Math.max(1, nSlices)];
		labels = new String[Math.max(1, nSlices)];
		Arrays.fill(names, "");
	}

	/** The planes of a folder's files, in ImageJ's czt order. */
	public ParallelVirtualStack(FolderPlanes folder) {
		super(folder.width, folder.height);
		this.folder = folder;
		this.width = folder.width;
		this.height = folder.height;
		this.channels = folder.channels;
		this.depth = folder.depth;
		this.frames = folder.frames;
		this.path = folder.directory;
		this.bitDepth = folder.bits;
		nSlices = folder.planes;
	}

	/** Creates a virtual stack with no backing storage.
	This example creates a one million slice virtual
	stack that uses just 1MB of RAM:
	<pre>
    stack = new VirtualStack(1024,1024,1000000);
    new ImagePlus("No Backing Store Virtual Stack",stack).show();
	*/
	public ParallelVirtualStack(int width, int height, int slices) {
		this(width, height, slices, "8-bit");
	}

	public ParallelVirtualStack(int width, int height, int slices, String options) {
		super(width, height);
		nSlices = slices;
		int depth = 8;
  		if (options.contains("16-bit")) depth=16;
 	    if (options.contains("RGB")) depth=24;
        if (options.contains("32-bit")) depth=32;
        this.generateData = options.contains("fill");
		this.bitDepth = depth;
	}

	/** Whether the planes are read by the plugin (from a Zarr, a TIFF or a folder's files) rather than there being none. */
	private boolean hasImage() {
		return zarr != null || tiff != null || folder != null;
	}

	/** The image's plane (1-based) that slice n shows. */
	private int planeOf(int n) {
		n = translate(n);  // update n for hyperstacks not in the default CZT order
		return planeOfSlice != null ? planeOfSlice[n-1] : n;
	}

	/** Does work, for which the calling thread gets this stack's processors with the display range min to max. */
	public void ranged(double min, double max, Runnable work) {
		range = new double[] { min, max };
		ranged = Thread.currentThread();
		try {
			work.run();
		}
		finally {
			ranged = null;
		}
	}

	/** The image that the plugin has made of this stack (see FailedStep). */
	public void isShownBy(ImagePlus imp) {
		failedStep.isShownBy(imp);
	}

	/** Adds an image to the end of the stack. The argument 
	 * can be a full file path (e.g., "C:/Users/wayne/dir1/image.tif")
	 * if the 'path' argument in the constructor is "". File names
	 * that start with '.' are ignored. Does nothing when the planes
	 * come from an image.
	*/
	@Override
	public void addSlice(String fileName) {
		if (fileName==null) 
			throw new IllegalArgumentException("'fileName' is null!");
		if (fileName.startsWith(".") || hasImage())
			return;
		nSlices++;
	   if (nSlices==names.length) {
			String[] tmp = new String[nSlices*2];
			System.arraycopy(names, 0, tmp, 0, nSlices);
			names = tmp;
			tmp = new String[nSlices*2];
			System.arraycopy(labels, 0, tmp, 0, nSlices);
			labels = tmp;
		}
		names[nSlices-1] = fileName;
	}

   /** Does nothing. */
	@Override
	public void addSlice(String sliceLabel, Object pixels) {
	}

	/** Does nothing.. */
	@Override
	public void addSlice(String sliceLabel, ImageProcessor ip) {
	}
	
	/** Does noting. */
	@Override
	public void addSlice(String sliceLabel, ImageProcessor ip, int n) {
	}

	/**
	 * Deletes the specified slice, were 1<=n<=nslices, from the stack
	 * only (the file is not changed): the slices after it move up with
	 * their planes. ImageJ's Delete Slice and Make Substack delete through
	 * here, and its hyperstack delete then checks that the stack shrank.
	 */
	@Override
	public void deleteSlice(int n) {
		if (nSlices<1)
			return;
		if (n<1 || n>nSlices)
			throw new IllegalArgumentException("Argument out of range: "+n);
		deleted = n;
		if (hasImage()) {
			if (planeOfSlice == null) {
				planeOfSlice = new int[nSlices];
				for (int i=0; i<nSlices; i++) planeOfSlice[i] = i+1;
			}
			System.arraycopy(planeOfSlice, n, planeOfSlice, n-1, nSlices-n);
		}
		if (names!=null) {
			for (int i=n; i<nSlices; i++) {
				names[i-1] = names[i];
				labels[i-1] = labels[i];
			}
			names[nSlices-1] = null;
			labels[nSlices-1] = null;
		}
		nSlices--;
	}
	
	private int deleted;

	/** The slice that was deleted last: the one that has its number now was the next. */
	public int deleted() {
		return deleted;
	}

	/** Deletes the last slice in the stack. */
	@Override
	public void deleteLastSlice() {
		int n = size();
		if (n>0)
			deleteSlice(n);
	}
	   
   /** Returns the pixel array for the specified slice, were 1<=n<=nslices. */
	@Override
	public Object getPixels(int n) {
		ImageProcessor ip = getProcessor(n);
		if (ip!=null)
			return ip.getPixels();
		else
			return null;
	}		
	
	 /** Assigns a pixel array to the specified slice,
		were 1<=n<=nslices. */
	@Override
	public void setPixels(Object pixels, int n) {
		UnreadPlane.handed(pixels, n);
	}

   /** Returns an ImageProcessor for the specified slice,
		were 1<=n<=nslices. Returns null if the stack is empty.
	*/
	@Override
	public ImageProcessor getProcessor(int n) {
		if (path==null) {  //Help>Examples?JavaScript>Terabyte VirtualStack
			ImageProcessor ip = null;
			int w=getWidth(), h=getHeight();
			switch (bitDepth) {
				case 8: ip = new ByteProcessor(w,h); break;
				case 16: ip = new ShortProcessor(w,h); break;
				case 24: ip = new ColorProcessor(w,h); break;
				case 32: ip = new FloatProcessor(w,h); break;
			}
			if (generateData) {
				int value = 0;
				ImagePlus img = WindowManager.getCurrentImage();
				if (img!=null && img.getStackSize()==nSlices)
					value = img.getCurrentSlice()-1;
				if (bitDepth==16)
					value *= 256;
				if (bitDepth!=32) {
					for (int i=0; i<ip.getPixelCount(); i++)
						ip.set(i,value++);
				}
			}
			label(ip, ""+n, Color.white, null);
			return ip;
		}
		int after = nSlices - n, slice = n;
		n = planeOf(n);
		Object pixels;
		try {
			synchronized (this) {
				travel(n);
				pixels = pixelsOf(n);
			}
		}
		catch (RuntimeException | OutOfMemoryError e) {
			return failed(slice, e);
		}
		ColorModel own = folder != null ? folder.colors(n-1) : null;
		ImageProcessor ip = processor(pixels, own != null ? own : getColorModel(), after);
		// (as ImageJ's virtual stack does; the image keeps it up to date, see ImageStack.update)
		if (cTable != null)
			ip.setCalibrationTable(cTable);
		double[] range = ranged == Thread.currentThread() ? this.range : folder == null ? null : folder.forMemory ? updated : folder.range(n-1);
		if (range != null && !(ip instanceof ColorProcessor)) ip.setMinAndMax(range[0], range[1]);
		return ip;
	}

	/**
	 * The image hands its processor over whenever it is asked for its stack.
	 * ImageJ's stack in memory gives every plane its display range, so that
	 * conversions and movies look as the window does; its virtual stack keeps
	 * nothing of it, as each file has its own. (ImageStack's fields of it
	 * cannot be seen from here, as Fiji loads this class with the plugin's.)
	 */
	@Override
	public void update(ImageProcessor ip) {
		super.update(ip);
		if (ip!=null && folder!=null && folder.forMemory) updated = new double[] { ip.getMin(), ip.getMax() };
	}

	/** Whether its planes are those of a folder's files. */
	public boolean isFolder() {
		return folder != null;
	}

	/** Slice n, which could not be read because of e: an empty plane for a step of the window's; who else asked gets e, and the image that was to show it the empty plane (see FailedStep). */
	public ImageProcessor failed(int n, Throwable e) {
		if (n >= 1 && n <= nSlices && hasImage()) {
			String name = folder != null ? folder.fileName(planeOf(n) - 1) : tiff != null ? tiff.title : zarr.title;
			ImageProcessor empty = failedStep.instead(this, n, planeOf(n), name, e, () -> {
				String what = folder != null ? name : "slice " + n + " of " + name;
				ImageProcessor beside = besideDamage(n, what);
				return beside != null ? beside : unread(what);
			});
			if (empty != null) return empty;
			e = failedStep.toCaller(name, e);
		}
		if (e instanceof Error) throw (Error) e;
		throw (RuntimeException) e;
	}

	/**
	 * What the window shows of a plane that cannot be read, as
	 * ImageJ's virtual stack does: an empty plane that says so. An exception
	 * would end the slider's thread, and hide the folder's other files.
	 */
	private ImageProcessor unread(String name) {
		int w = getWidth(), h = getHeight();
		ImageProcessor ip = UnreadPlane.processor(w, h, bitDepth == 8 ? new byte[w * h] : bitDepth == 16 ? new short[w * h] : bitDepth == 24 ? new int[w * h] : new float[w * h], getColorModel());
		return says(ip, "Cannot be read: " + name, null);
	}

	private ImageProcessor says(ImageProcessor ip, String msg, Color behind) {
		// (the text is as bright as the range allows, and the window has its own)
		if (bitDepth == 16 || bitDepth == 32) ip.setMinAndMax(0, bitDepth == 16 ? 65535 : Float.MAX_VALUE);
		label(ip, msg, Color.white, behind);
		return ip;
	}

	private ImageProcessor processor(Object pixels, ColorModel cm, int after) {
		int w = getWidth(), h = getHeight();
		ImageProcessor fast = FastPlanes.processor(w, h, pixels, cm, after);
		if (fast != null)
			return fast;
		return UnreadPlane.processor(w, h, pixels, cm);
	}

	/** The pixels of the image's plane, read again; e if its slice was deleted since. */
	public Object again(int plane, RuntimeException e) {
		for (int n = 1; n <= nSlices; n++) if (planeOf(n) == plane) return UnreadPlane.raw(getProcessor(n));
		throw e;
	}

	 private void label(ImageProcessor ip, String msg, Color color, Color behind) {
		int size = getHeight()/20;
		if (size<9) size=9;
		Font font = new Font("Helvetica", Font.PLAIN, size);
		ip.setFont(font);
		ip.setAntialiasedText(true);
		ip.setColor(color);
		if (behind == null) ip.drawString(msg, size, size*2);
		else ip.drawString(msg, size, size*2, behind);
	}
 
	/** Currently not implemented */
	@Override
	public int saveChanges(int n) {
		return -1;
	}
	
	/** Returns the number of slices in this stack. */
	@Override
	public int size() {
		return getSize();
	}

	@Override
	public int getSize() {
		asked();
		return nSlices;
	}

	/** Returns the label of the Nth image. */
	@Override
	public String getSliceLabel(int n) {
		if (folder!=null)
			return folder.label(planeOf(n)-1);
		if (labels==null)
			return null;
		String label = labels[n-1];
		if (label==null)
			return names[n-1];
		else {
			if (label.startsWith("Label: "))  // slice label
				return label.substring(7,label.length());
			else
				return names[n-1]+"\n"+label;
		}
	}
	
	/** Returns null. */
	@Override
	public Object[] getImageArray() {
		return null;
	}

   /** Does nothing. */
	@Override
	public void setSliceLabel(String label, int n) {
	}

	/** Always return true. */
	@Override
	public boolean isVirtual() {
		asked();
		return true;
	}

	/** See FailedStep.asked. (ImageJ's constructors may ask before there is one.) */
	private void asked() {
		if (failedStep != null && failedStep.hasEmpty()) failedStep.asked(this);
	}

   /** Does nothing. */
	@Override
	public void trim() {
	}
	
	/** The TIFF file or the Zarr array's folder that the planes are read from, or null for the files of a folder (see getFileName). */
	public String source() {
		return tiff != null ? tiff.path : zarr != null ? zarr.path : null;
	}

	/** The names of all files of the folder whose planes these are, or null for any other stack. */
	public String[] fileNames() {
		return folder != null ? folder.fileNames() : null;
	}

	/** What the planes of such a folder are read from. */
	public String[] filePaths() {
		return folder != null ? folder.paths() : null;
	}

	/** Returns the path to the directory containing the images. */
	@Override
	public String getDirectory() {
		return IJ.addSeparator(path);
	}
		
	/** Returns the file name of the specified slice, were 1<=n<=nslices. */
	@Override
	public String getFileName(int n) {
		if (folder!=null)
			return folder.fileName(planeOf(n)-1);
		return names[n-1];
	}
	
	/** Sets the bit depth (8, 16, 24 or 32). */
	@Override
	public void setBitDepth(int bitDepth) {
		this.bitDepth = bitDepth;
	}

	/** Returns the bit depth (8, 16, 24 or 32), or 0 if the bit depth is not known. */
	@Override
	public int getBitDepth() {
		return bitDepth;
	}
	
	/** Sorts a stack of DICOM files by image number; the planes of an image keep their order. */
	@Override
	public ImageStack sortDicom(String[] strings, String[] info, int maxDigits) {
		if (hasImage())
			return this;
		int n = size();
		String[] names2 = new String[n];
		for (int i=0; i<n; i++)
			names2[i] = names[i];
		for (int i=0; i<n; i++) {
			int slice = (int)Tools.parseDouble(strings[i].substring(strings[i].length()-maxDigits), 0.0);
			if (slice==0) return null;
			names[i] = names2[slice-1];
			labels[i] = info[slice-1];
		}
		return this;
	}
	
	/** Returns the ImagePlus Properties assoctated with the current slice, or null. */
	@Override
	public Properties getProperties() {
		return properties;
	}
	
	/** Sets the table that translates slice numbers of hyperstacks not in default CZT order. */
	@Override
	public void setIndexes(int[] indexes) {
		this.indexes = indexes;
	}
	
	/** Translates slice numbers of hyperstacks not in default CZT order. */
	@Override
	public int translate(int n) {
		int n2 = (indexes!=null&&indexes.length==getSize()) ? indexes[n-1]+1 : n;
		//IJ.log("translate: "+n+" "+n2+" "+getSize()+" "+(indexes!=null?indexes.length:null));
		return n2;
	}

	/**
	 * Does nothing: ImageJ's Reduce then makes a reduced copy of the stack
	 * in memory, as it does for any stack.
	 */
	@Override
	public void reduce(int factor) {
	}

} 

