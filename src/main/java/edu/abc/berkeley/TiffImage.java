package edu.abc.berkeley;

import static edu.abc.berkeley.ParallelReadNative.TIFF_BITS;
import static edu.abc.berkeley.ParallelReadNative.TIFF_HEIGHT;
import static edu.abc.berkeley.ParallelReadNative.TIFF_SAMPLES;
import static edu.abc.berkeley.ParallelReadNative.TIFF_SAMPLE_FORMAT;
import static edu.abc.berkeley.ParallelReadNative.TIFF_SLICES;
import static edu.abc.berkeley.ParallelReadNative.TIFF_WIDTH;

import java.io.File;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A TIFF file as ImageJ planes, read with cpp-tiff from one description of
 * the file (getTiffInfo), so that reading a few slices of a deep stack, as the
 * virtual stack does, does not walk its directories again. 8-bit color shows
 * as ImageJ RGB; other images with several samples per pixel (16-bit or
 * float color, for example) as one channel per sample, as ImageJ shows them.
 */
public final class TiffImage {

	public final String path;
	/** The file's name, for the window title. */
	public final String title;
	public final int width, height;
	/** The file's slices: its directories, or the images of an ImageJ stack. */
	public final long slices;
	/** Bits and samples per pixel, and the sample format (1 = unsigned, 2 = signed, 3 = float). */
	public final int bits, samples, sampleFormat;
	private final long[] info;
	/** Reads a cold file ahead until the first read returns (see TiffReadAhead); null then, or if none. */
	private final AtomicReference<TiffReadAhead> readAhead = new AtomicReference<TiffReadAhead>();

	/**
	 * @throws RuntimeException when the file cannot be read as a TIFF
	 */
	public static TiffImage open(String path) {
		// A cold file is read into the page cache while its directories are
		// walked and its planes allocated, so that both find it there
		TiffReadAhead ahead = TiffReadAhead.arm(path);
		try {
			TiffImage tiff = new TiffImage(path);
			if (ahead != null) {
				// An image whose planes do not fit in the heap opens as a virtual
				// stack (PRT decides by the same rule), which reads only what is shown
				if (HeapFit.fits(tiff.planes(), tiff.bytesPerPlane()) && ahead.described(tiff.planeBytes(), tiff.storedBytes())) tiff.readAhead.set(ahead);
				else ahead.close();
			}
			return tiff;
		}
		catch (RuntimeException | Error e) {
			if (ahead != null) ahead.close();
			throw e;
		}
	}

	private TiffImage(String path) {
		this.path = path;
		this.title = new File(path).getName();
		this.info = new ParallelReadNative().getTiffInfo(path);
		long w = info[TIFF_WIDTH], h = info[TIFF_HEIGHT];
		if (w * h > Integer.MAX_VALUE - 8)
			throw new IllegalArgumentException(title + " is too large for ImageJ: its slices are " + w + " x " + h + " pixels");
		this.width = (int) w;
		this.height = (int) h;
		this.slices = info[TIFF_SLICES];
		this.bits = (int) info[TIFF_BITS];
		this.samples = (int) info[TIFF_SAMPLES];
		this.sampleFormat = (int) info[TIFF_SAMPLE_FORMAT];
		if (bits != 8 && bits != 16 && bits != 32 && bits != 64)
			throw new IllegalArgumentException(title + " has " + bits + "-bit samples, which the plugin cannot read");
		// (an ImageJ stack's images= count can be any number: one of 2^63 or
		// more arrives negative, and its product with the channels could wrap)
		if (slices < 1 || slices > Integer.MAX_VALUE / Math.max(1, channels()))
			throw new IllegalArgumentException(title + " has more planes than ImageJ can show (" + Long.toUnsignedString(slices) + " slices)");
	}

	/**
	 * Whether the file is long enough for the slices an ImageJ stack claims
	 * (its images= count): false for a stack cut short, or one whose count is
	 * more than the file can hold. Other files, and files whose length Java
	 * cannot tell, are taken to hold their slices (the reads check them).
	 */
	boolean holdsSlices() {
		if (info[ParallelReadNative.TIFF_IMAGEJ] == 0) return true;
		long length = new File(path).length();
		if (length <= 0) return true;
		try {
			return Math.multiplyExact(slices, (long) width * height * samples * (bits / 8)) <= length;
		}
		catch (ArithmeticException e) {
			return false;
		}
	}

	/** Stops reading the file ahead, for an image that will not be read. */
	void dropReadAhead() {
		TiffReadAhead ahead = readAhead.getAndSet(null);
		if (ahead != null) ahead.close();
	}

	/** 8-bit color, shown as ImageJ RGB. */
	public boolean isRgb() {
		return bits == 8 && (samples == 3 || samples == 4);
	}

	/** ImageJ channels per slice: one per sample, except for 8-bit color. */
	public int channels() {
		return isRgb() ? 1 : samples;
	}

	/** ImageJ planes: a slice's channels, then the next slice's. */
	public long planes() {
		return slices * channels();
	}

	/** ImageJ's bit depth: 24 for color, 32 for the types ImageJ shows as float. */
	public int displayBits() {
		return isRgb() ? 24 : bits <= 16 ? bits : 32;
	}

	/** Signed integers, which are read shifted into ImageJ's unsigned range. */
	public boolean isSigned() {
		return sampleFormat == 2 && bits <= 16;
	}

	/** The bytes of one of the image's planes: 4 per pixel for color, else a sample's, up to 4 (float). */
	long bytesPerPlane() {
		return (long) width * height * (isRgb() ? 4 : Math.min(bits, 32) / 8);
	}

	/** The bytes of the image's planes (whether they fit in the heap PRT decides by {@link HeapFit}). */
	long planeBytes() {
		return planes() * bytesPerPlane();
	}

	/**
	 * The bytes of the native buffer a whole read holds beside the planes (the
	 * read-ahead's guard counts them): none for an ImageJ stack whose planes
	 * take its samples as stored (read straight into them), at most a slab of
	 * 1 GiB of whole slices for other ImageJ stacks, and for the files
	 * cpp-tiff reads, a slab as reader_tiff.cpp's tiffSlabSlices cuts them:
	 * the whole image under 8 GiB, else one slab per 4 GiB of the image, at
	 * most 8 and at most one per MiB of a slice (but 2 in any case).
	 */
	long storedBytes() {
		long slice = (long) width * height * samples * (bits / 8), bytes = slices * slice;
		if (info[ParallelReadNative.TIFF_IMAGEJ] != 0) {
			boolean asStored = samples == 1 && (bits <= 16 ? sampleFormat != 2 : bits == 32 && sampleFormat == 3);
			return asStored ? 0 : Math.min(bytes, Math.max(1L << 30, slice));
		}
		long slabs = Math.min(Math.min(8, bytes / (4L << 30)), Math.max(2, slice >> 20));
		return slabs <= 1 ? bytes : (slices + slabs - 1) / slabs * slice;
	}

	/**
	 * ImageJ planes [first, last), as pixel arrays.
	 *
	 * @throws OutOfMemoryError (HeapFit.DoesNotFit) when the heap cannot hold
	 * them; the planes allocated by then have been dropped
	 */
	public Object[] read(long first, long last) {
		TiffReadAhead ahead = readAhead.get();
		if (ahead != null) ahead.reading();
		try {
			int c = channels();
			long z0 = first / c, z1 = (last + c - 1) / c;
			Object[] planes = readSlices(z0, z1);
			int from = (int) (first - z0 * c);
			if (from == 0 && planes.length == last - first) return planes;
			return Arrays.copyOfRange(planes, from, from + (int) (last - first));
		}
		finally {
			// The file has been read, or cannot be
			if (ahead != null && readAhead.compareAndSet(ahead, null)) ahead.close();
		}
	}

	/** {@link #read(long, long)}, showing the progress bar labeled with what. */
	public Object[] read(long first, long last, String what) {
		int c = channels();
		long z = (last + c - 1) / c - first / c;
		ProgressEstimator progress = ProgressEstimator.begin("readTiff", z * width * height * samples * (bits / 8), z, what);
		try {
			Object[] planes = read(first, last);
			progress.finish();
			return planes;
		}
		finally {
			progress.abort();
		}
	}

	private Object[] readSlices(long z0, long z1) {
		ParallelReadNative r = new ParallelReadNative();
		long n = (long) width * height, planes = (z1 - z0) * channels();
		if (isRgb()) return r.parallelReadTiffRGB8(path, info, z0, z1, HeapFit.intPlanes(planes, n));
		switch (bits) {
			case 8:
				// Signed bytes are shifted to 0-255; a calibration maps them back
				if (sampleFormat == 2) return r.parallelReadTiffINT8(path, info, z0, z1, HeapFit.bytePlanes(planes, n));
				return r.parallelReadTiffUINT8(path, info, z0, z1, HeapFit.bytePlanes(planes, n));
			case 16:
				if (sampleFormat == 2) return r.parallelReadTiffINT16(path, info, z0, z1, HeapFit.shortPlanes(planes, n));
				return r.parallelReadTiffUINT16(path, info, z0, z1, HeapFit.shortPlanes(planes, n));
			case 32:
				if (sampleFormat == 2) return r.parallelReadTiffINT32(path, info, z0, z1, HeapFit.floatPlanes(planes, n));
				if (sampleFormat == 1) return r.parallelReadTiffUINT32(path, info, z0, z1, HeapFit.floatPlanes(planes, n));
				return r.parallelReadTiffFLOAT(path, info, z0, z1, HeapFit.floatPlanes(planes, n));
			default:
				// ImageJ has no double or 64-bit integer type; all become float
				if (sampleFormat == 2) return r.parallelReadTiffINT64(path, info, z0, z1, HeapFit.floatPlanes(planes, n));
				if (sampleFormat == 1) return r.parallelReadTiffUINT64(path, info, z0, z1, HeapFit.floatPlanes(planes, n));
				return r.parallelReadTiffDOUBLE(path, info, z0, z1, HeapFit.floatPlanes(planes, n));
		}
	}
}
