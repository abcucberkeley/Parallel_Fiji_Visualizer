package edu.abc.berkeley;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Writes zstd frames without a compressor, for the fixtures: the content in
 * raw blocks (RFC 8878), which every zstd decoder reads through the same
 * streaming decoder as compressed data.
 */
final class ZstdFixture {

	private ZstdFixture() {
	}

	/** The largest block zstd allows (Block_Maximum_Size). */
	private static final int BLOCK = 128 * 1024;

	/**
	 * One frame holding content: the magic number, a header naming the content
	 * size (single segment, 4-byte size, no checksum, no dictionary), then the
	 * content in raw blocks of at most 128 KiB, the last one marked.
	 */
	static byte[] frame(byte[] content) {
		if (content.length == 0) throw new IllegalArgumentException("a frame of raw blocks needs content");
		final int blocks = (content.length + BLOCK - 1) / BLOCK;
		ByteBuffer b = ByteBuffer.allocate(9 + blocks * 3 + content.length).order(ByteOrder.LITTLE_ENDIAN);
		b.putInt(0xFD2FB528);                                  // bytes 28 B5 2F FD
		b.put((byte) 0xA0);                                    // 4-byte content size, single segment
		b.putInt(content.length);
		for (int at = 0; at < content.length; at += BLOCK) {
			final int size = Math.min(BLOCK, content.length - at);
			final int header = size << 3 | (at + size == content.length ? 1 : 0); // block type 0: raw
			b.put((byte) header).put((byte) (header >>> 8)).put((byte) (header >>> 16));
			b.put(content, at, size);
		}
		return b.array();
	}
}
