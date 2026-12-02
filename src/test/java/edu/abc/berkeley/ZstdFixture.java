package edu.abc.berkeley;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.Random;

/**
 * Writes zstd frames without a compressor, for the fixtures: the content in
 * raw blocks (RFC 8878), which every zstd decoder reads through the same
 * streaming decoder as compressed data; and frames of matches, whose
 * matches reach beyond their window ({@link #beyondWindow}), which zstd 1.6.0
 * refuses, or stay inside it ({@link #withinWindow}).
 */
final class ZstdFixture {

	private ZstdFixture() {
	}

	/** The largest block zstd allows (Block_Maximum_Size), and the window of frames without a content size. */
	private static final int BLOCK = 128 * 1024;

	/**
	 * The content a frame that names its size must stay under. A frame that
	 * names its size declares a window of that size, and a streaming decoder
	 * keeps a buffer of up to it, which cpp-zarr's decoders keep for later
	 * reads in the process: the frames of {@link #beyondWindow} are refused
	 * only by a decoder whose buffer is smaller than they are.
	 */
	static final int SIZED_LIMIT = 4 << 20;

	/** {@link #frame(byte[], boolean)} naming its content size. */
	static byte[] frame(byte[] content) {
		return frame(content, true);
	}

	/**
	 * One frame holding content: the magic number, a header (no checksum, no
	 * dictionary), then the content in raw blocks of at most 128 KiB, the last
	 * one marked. With sized, the header names the content size (single
	 * segment, 4 bytes), as Zarr writers write chunks, which lets a decoder
	 * given room for all of it decode it in one pass; without, it declares a
	 * window of 128 KiB instead, as libtiff writes strips, which zstd decodes
	 * through its streaming decoder (ZSTD_decompressContinue) whatever room it
	 * is given.
	 */
	static byte[] frame(byte[] content, boolean sized) {
		if (content.length == 0) throw new IllegalArgumentException("a frame of raw blocks needs content");
		if (sized && content.length >= SIZED_LIMIT)
			throw new IllegalArgumentException("a frame naming its size of " + content.length + " bytes, not under " + SIZED_LIMIT);
		final int blocks = (content.length + BLOCK - 1) / BLOCK;
		ByteBuffer b = ByteBuffer.allocate(4 + (sized ? 5 : 2) + blocks * 3 + content.length).order(ByteOrder.LITTLE_ENDIAN);
		header(b, sized ? content.length : -1);
		rawBlocks(b, content, 0, content.length, true);
		return b.array();
	}

	/** How far back the matches of {@link #beyondWindow} reach: 192 KiB, beyond the window of 128 KiB. */
	static final int REACH = 192 * 1024;

	/** How far back the matches of {@link #withinWindow} reach: 64 KiB, inside the window. */
	static final int INSIDE = 64 * 1024;

	/** The least size of a frame of {@link #beyondWindow} that cpp-zarr reads: far above {@link #SIZED_LIMIT}. */
	static final int POOLED_BEYOND = 4 * SIZED_LIMIT;

	/**
	 * What a frame of {@link #matches} reaching reach bytes back holds: reach
	 * bytes of pseudo-random values, then the same again and again.
	 */
	static byte[] periodic(int size, int reach) {
		byte[] c = new byte[size];
		byte[] head = new byte[Math.min(size, reach)];
		new Random(20261202).nextBytes(head);
		System.arraycopy(head, 0, c, 0, head.length);
		for (int i = reach; i < size; i++) c[i] = c[i - reach];
		return c;
	}

	/**
	 * A frame no conforming encoder writes, of the kind zstd 1.6.0 refuses
	 * (CVE-2026-124851): {@link #matches} reaching REACH bytes back, beyond
	 * the window. zstd's streaming decoder keeps the window in a buffer that
	 * it starts again from its beginning when it is full; once it has, a match
	 * beyond the window reaches into what it held before. zstd before 1.6.0
	 * copied from there, decoding this frame to its content with no error (and
	 * a frame made for it could so copy bytes of earlier frames, or never
	 * written, into the output); 1.6.0 reports it. So the frame is refused
	 * only when the decoder's buffer is smaller than the frame: that buffer is
	 * as big as the biggest any frame decoded before on the same decoder
	 * needed (cpp-zarr keeps its decoders for later reads in the process;
	 * libtiff makes one per file), with nothing before it about 384 KiB, and
	 * for a frame naming its size up to that size, which
	 * {@link #SIZED_LIMIT} bounds for the fixtures' frames.
	 */
	static byte[] beyondWindow(int size) {
		return matches(size, REACH);
	}

	/**
	 * {@link #matches} reaching INSIDE bytes back, inside the window: the
	 * same frame as {@link #beyondWindow} but for its reach, which every zstd
	 * decodes to {@link #periodic}.
	 */
	static byte[] withinWindow(int size) {
		return matches(size, INSIDE);
	}

	/**
	 * A frame of {@link #periodic} content that declares a window of 128 KiB
	 * and no content size, holds its first reach bytes in raw blocks, then the
	 * rest in compressed blocks of one match each that copies from reach bytes
	 * back.
	 */
	static byte[] matches(int size, int reach) {
		final int rest = size - reach;
		if (rest < 3 || rest % BLOCK != 0 && rest % BLOCK < 3) throw new IllegalArgumentException("no whole matches for " + size + " bytes");
		final byte[] content = periodic(size, reach);
		ByteBuffer b = ByteBuffer.allocate(64 + reach + (rest / BLOCK + 1) * 32).order(ByteOrder.LITTLE_ENDIAN);
		header(b, -1);
		rawBlocks(b, content, 0, reach, false);
		for (int at = reach; at < size; at += BLOCK)
			matchBlock(b, reach, Math.min(BLOCK, size - at), at + BLOCK >= size);
		return Arrays.copyOf(b.array(), b.position());
	}

	/** The magic number and a frame header: the content size, or for size -1 none and a window of 128 KiB. */
	private static void header(ByteBuffer b, int size) {
		b.putInt(0xFD2FB528);                                  // bytes 28 B5 2F FD
		if (size >= 0) {
			b.put((byte) 0xA0);                                // 4-byte content size, single segment
			b.putInt(size);
		}
		else {
			b.put((byte) 0x00);                                // no content size: a window descriptor follows
			b.put((byte) (7 << 3));                            // a window of 2^(10+7) bytes
		}
	}

	/** content[from, to) in raw blocks of at most 128 KiB; with last, the last one marked. */
	private static void rawBlocks(ByteBuffer b, byte[] content, int from, int to, boolean last) {
		for (int at = from; at < to; at += BLOCK) {
			final int size = Math.min(BLOCK, to - at);
			final int header = size << 3 | (last && at + size == to ? 1 : 0); // block type 0: raw
			b.put((byte) header).put((byte) (header >>> 8)).put((byte) (header >>> 16));
			b.put(content, at, size);
		}
	}

	// Match_Length codes 32-52: their baselines and extra bits (RFC 8878, 3.1.1.3.2.1.1)
	private static final int[] ML_BASE = { 35, 37, 39, 41, 43, 47, 51, 59, 67, 83, 99, 131, 259, 515, 1027, 2051, 4099, 8195, 16387, 32771, 65539 };
	private static final int[] ML_BITS = { 1, 1, 1, 1, 2, 2, 3, 3, 4, 4, 5, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16 };

	/**
	 * A compressed block of length decoded bytes: no literals, and one
	 * sequence (literal length 0, a match of length bytes from offset bytes
	 * back), its three codes in RLE mode, so that only their extra bits are
	 * in the bitstream.
	 */
	private static void matchBlock(ByteBuffer b, int offset, int length, boolean last) {
		int mlCode = length - 3, mlBits = 0, mlExtra = 0;
		if (length > 34) {
			mlCode = 52;
			while (ML_BASE[mlCode - 32] > length) mlCode--;
			mlBits = ML_BITS[mlCode - 32];
			mlExtra = length - ML_BASE[mlCode - 32];
		}
		final int ofValue = offset + 3, ofCode = 31 - Integer.numberOfLeadingZeros(ofValue), ofExtra = ofValue - (1 << ofCode);
		// The decoder reads the bitstream backward from its last bit set: the
		// offset's extra bits first, then the match length's (the literal
		// length has none, nor have the states of RLE codes)
		final long bits = 1L << (ofCode + mlBits) | (long) ofExtra << mlBits | mlExtra;
		final int bitBytes = (ofCode + mlBits + 8) / 8;
		final int size = 6 + bitBytes;
		final int header = size << 3 | 2 << 1 | (last ? 1 : 0);   // block type 2: compressed
		b.put((byte) header).put((byte) (header >>> 8)).put((byte) (header >>> 16));
		b.put((byte) 0x00);                                    // raw literals, none
		b.put((byte) 1);                                       // one sequence
		b.put((byte) 0x54);                                    // literal length, offset and match length codes: RLE
		b.put((byte) 0).put((byte) ofCode).put((byte) mlCode);
		for (int i = 0; i < bitBytes; i++) b.put((byte) (bits >>> (8 * i)));
	}
}
