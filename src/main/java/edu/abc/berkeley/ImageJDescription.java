package edu.abc.berkeley;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.concurrent.atomic.AtomicInteger;

import ij.IJ;
import ij.io.FileInfo;
import ij.io.Opener;
import ij.io.RandomAccessStream;
import ij.io.TiffDecoder;

/**
 * ImageJ's own description of a TIFF ({@link Opener#getTiffFileInfo}), from
 * one open of the file that reads it in blocks. ImageJ's decoder asks the
 * system for one byte at a time: about 150 requests for a small file, and for
 * a plain stack, whose every directory it reads, 0.45 s for 7,000 of them
 * where the blocks take 0.02 s. The decoder is ImageJ's (the version Fiji
 * has), so its answer is too: nothing it reads is left out, as it gives no
 * description at all of a file with any directory it refuses.
 */
final class ImageJDescription {

	private ImageJDescription() {}

	/** How many files have been asked for; before the first, Java has ImageJ's decoder to load, 0.01 s. */
	static final AtomicInteger asked = new AtomicInteger();

	/**
	 * What Opener.getTiffFileInfo(path) returns, but null for a BigTIFF. ImageJ
	 * cannot read those (cpp-tiff writes nothing else): 1.54f misreads them into
	 * nonsense, for some files taking half a minute. directories is how many the
	 * file has: ImageJ would follow the links of a damaged one that lead back
	 * to a directory read before until its memory is full; such a file has no
	 * description either.
	 */
	static FileInfo[] read(String path, long directories) {
		return read(path, directories, null);
	}

	/** {@link #read(String, long)} through opened, the same file already open (null: none); it stays open. */
	static FileInfo[] read(String path, long directories, Blocks opened) {
		try {
			return Decoder.read(path, directories, opened);
		}
		catch (IOException e) {
			// as Opener answers for a file it cannot read
			return null;
		}
		catch (LinkageError e) {
			// An ImageJ whose decoder cannot be given the file: it opens it itself
			return PRT.isBigTiff(path) ? null : Opener.getTiffFileInfo(path);
		}
		finally {
			asked.incrementAndGet();
		}
	}

	/** ImageJ's decoder, reading from {@link Blocks} instead of a file it opens. */
	private static final class Decoder extends TiffDecoder {

		/**
		 * More than the decoder's seeks in one directory: to it, and to and from
		 * the values of its at most 1000 entries (a few have more to seek to).
		 */
		private static final long SEEKS = 2100;

		private Decoder(String directory, String name, Blocks file) {
			super(directory, name);
			in = new RandomAccessStream(file);
		}

		static FileInfo[] read(String path, long directories, Blocks opened) throws IOException {
			// The file named as Opener does: the description holds the parts
			Opener o = new Opener();
			String directory = o.getDir(path), name = o.getName(path);
			File f = new File(IJ.addSeparator(directory) + name);
			// (of a file in the root folder, Opener loses the folder)
			if (opened != null && opened.of.equals(f)) return read(directory, name, opened, directories);
			try (Blocks file = new Blocks(f)) {
				return read(directory, name, file, directories);
			}
		}

		private static FileInfo[] read(String directory, String name, Blocks file, long directories) throws IOException {
			file.seeksLeft = Long.MAX_VALUE;
			if (file.isBigTiff()) return null;
			file.seeksLeft = (directories + 1) * SEEKS;
			Decoder decoder = new Decoder(directory, name, file);
			if (IJ.debugMode) decoder.enableDebugging();
			return decoder.getTiffInfo();
		}
	}

	/**
	 * A file read a block at a time: 4 KB (a page of the system's cache, which
	 * holds a whole directory of most files), doubled up to 64 KB while the
	 * reading goes on from one block into the next, as through many labels.
	 */
	static final class Blocks extends RandomAccessFile {
		private static final int SMALLEST = 4 << 10, LARGEST = 64 << 10;

		private byte[] block = new byte[SMALLEST];
		/** The file's bytes [start, start + held) are in the block; the next byte read is the one at at. */
		private long start = 0, at = 0;
		private int held = 0;
		/**
		 * Where the file ends, once something past it was asked for: a damaged
		 * file may claim millions of strips there, which ImageJ asks for byte
		 * by byte.
		 */
		private long end = Long.MAX_VALUE;
		/** The seeks after which the reading goes round in circles. */
		long seeksLeft = Long.MAX_VALUE;
		/** The file read. */
		final File of;
		/** Only {@link #closeFile} closes the file. */
		private volatile boolean kept = false;

		/** For tests: how many files have been opened. */
		static final AtomicInteger opened = new AtomicInteger();

		Blocks(File f) throws IOException {
			super(f, "r");
			of = f;
			opened.incrementAndGet();
		}

		/** The file stays open when ImageJ's decoder, which closes what it has read, is done with it. */
		void keepOpen() {
			kept = true;
		}

		/** Closes the file, after a read of it that another thread is at. */
		synchronized void closeFile() {
			kept = false;
			try {
				super.close();
			}
			catch (IOException e) {
				// it was only read
			}
		}

		@Override
		public void close() throws IOException {
			if (!kept) super.close();
		}

		/** What has been read is read from the file again. */
		void forget() {
			held = 0;
			end = Long.MAX_VALUE;
		}

		/** Whether the file starts with the BigTIFF header ("II" 43 0 or "MM" 0 43). */
		boolean isBigTiff() throws IOException {
			seek(0);
			int a = read(), b = read(), c = read(), d = read();
			seek(0);
			return a == 'I' && b == 'I' && c == 43 && d == 0 || a == 'M' && b == 'M' && c == 0 && d == 43;
		}

		/** Whether the next byte is in the block, after reading its block if need be: not past the end of the file. */
		private boolean ready() throws IOException {
			if (at >= start && at < start + held) return true;
			if (at >= end) return false;
			boolean goesOn = held > 0 && at == start + held;
			int size = goesOn ? Math.min(LARGEST, 2 * block.length) : SMALLEST;
			if (size != block.length) block = new byte[size];
			// (what lies just before a directory is often read after it)
			start = goesOn ? at : at & -SMALLEST;
			held = 0;
			// (SmallTiff reads the pixels through the same file)
			synchronized (this) {
				super.seek(start);
				held = Math.max(0, super.read(block, 0, block.length));
			}
			if (at < start + held) return true;
			end = length();
			return false;
		}

		@Override
		public int read() throws IOException {
			return ready() ? block[(int) (at++ - start)] & 0xFF : -1;
		}

		@Override
		public int read(byte[] b, int off, int len) throws IOException {
			if (len == 0) return 0;
			if (!ready()) return -1;
			int n = (int) Math.min(len, start + held - at);
			System.arraycopy(block, (int) (at - start), b, off, n);
			at += n;
			return n;
		}

		@Override
		public int read(byte[] b) throws IOException {
			return read(b, 0, b.length);
		}

		@Override
		public void seek(long pos) throws IOException {
			if (pos < 0) throw new IOException("Negative seek offset");
			if (--seeksLeft < 0) throw new IOException("The directories lead back to one read before");
			at = pos;
		}

		@Override
		public long getFilePointer() {
			return at;
		}
	}
}
