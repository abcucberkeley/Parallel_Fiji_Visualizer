package edu.abc.berkeley;

import java.awt.image.BufferedImage;
import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;

import ij.CompositeImage;
import ij.ImagePlus;
import ij.ImageStack;
import ij.io.FileSaver;
import ij.measure.Calibration;

/**
 * The test images, made by this program. Every plane says which one it is, in black and white stripes: a photo of the
 * screen can be read (see read), and a plane that comes out as another is noticed. The noise between makes each pixel count.
 * Used outside Fiji, where the files are written, and inside, where the plugin's image is compared with what was written.
 */
final class Pictures {
	/** Stripes: one always white, 6 for the slice, 5 for the time point, 1 for the edition, one always black. */
	static final int STRIPES = 14;
	static final int WHITE = 3000;

	final int width, height, channels, slices, frames, edition;

	/** edition: 0, or 1 for other pixels in a file of the same name. */
	Pictures(int width, int height, int channels, int slices, int frames, int edition) {
		this.width = width; this.height = height; this.channels = channels; this.slices = slices; this.frames = frames; this.edition = edition;
	}

	/** From the text that toString gives. */
	static Pictures of(String s) {
		String[] n = s.split("x");
		int[] v = new int[6];
		for (int i = 0; i < 6; i++) v[i] = Integer.parseInt(n[i]);
		return new Pictures(v[0], v[1], v[2], v[3], v[4], v[5]);
	}

	@Override
	public String toString() { return width + "x" + height + "x" + channels + "x" + slices + "x" + frames + "x" + edition; }

	int planes() { return channels * slices * frames; }

	/** The pixels of a plane; c, z and t from 0. Channel c has its stripes in the c-th band from the top, and is dark elsewhere. */
	short[] plane(int c, int z, int t) {
		int code = 1 | z << 1 | t << 7 | edition << 12;
		int salt = (c * 31 + z) * 31 + t * 7 + edition * 977;
		short[] p = new short[width * height];
		for (int y = 0, i = 0; y < height; y++) {
			boolean band = y * channels / height == c;
			for (int x = 0; x < width; x++, i++) {
				int noise = (x * 73 ^ y * 151 ^ (x + y + salt) * 37) & 255;
				p[i] = (short) (noise + (band && (code >> x * STRIPES / width & 1) != 0 ? WHITE : 0));
			}
		}
		return p;
	}

	/** Plane n of the stack, from 1, in ImageJ's order. */
	short[] plane(int n) {
		int k = n - 1;
		return plane(k % channels, k / channels % slices, k / channels / slices);
	}

	ImagePlus image(String title) {
		ImageStack s = new ImageStack(width, height);
		for (int n = 1; n <= planes(); n++) s.addSlice("plane " + n, plane(n));
		ImagePlus i = new ImagePlus(title, s);
		i.setDimensions(channels, slices, frames);
		if (channels > 1 || frames > 1) i.setOpenAsHyperStack(true);
		i.setDisplayRange(0, WHITE);
		if (channels > 1) {
			CompositeImage c = new CompositeImage(i, CompositeImage.COMPOSITE);
			for (int k = 1; k <= channels; k++) { c.setPositionWithoutUpdate(k, 1, 1); c.setDisplayRange(0, WHITE); }
			c.setPositionWithoutUpdate(1, 1, 1);
			i = c;
		}
		Calibration cal = i.getCalibration();
		cal.setUnit("um");
		cal.pixelWidth = cal.pixelHeight = 0.5;
		cal.pixelDepth = 2;
		return i;
	}

	/** Written by ImageJ's own writer. */
	void tiff(File f) throws Exception {
		ImagePlus i = image(f.getName());
		FileSaver s = new FileSaver(i);
		if (!(planes() > 1 ? s.saveAsTiffStack(f.getPath()) : s.saveAsTiff(f.getPath()))) throw new Exception("could not write " + f);
	}

	/** A folder of TIFFs of one plane each: the slices of channel 1 and time point 1. */
	void folder(File dir) throws Exception {
		Files.createDirectories(dir.toPath());
		for (int z = 0; z < slices; z++) {
			ImageStack s = new ImageStack(width, height);
			s.addSlice(null, plane(0, z, 0));
			ImagePlus i = new ImagePlus("p", s);
			i.setDisplayRange(0, WHITE);
			new FileSaver(i).saveAsTiff(new File(dir, String.format("plane_%03d.tif", z)).getPath());
		}
	}

	/** Plane n as a BigTIFF, which ImageJ cannot open: one strip, not compressed. */
	void bigTiff(File f, int n) throws Exception {
		int[][] tags = { { 256, 4, width }, { 257, 4, height }, { 258, 3, 16 }, { 259, 3, 1 }, { 262, 3, 1 }, { 273, 4, 16 + 8 + 9 * 20 + 8 }, { 277, 3, 1 }, { 278, 4, height }, { 279, 4, 2 * width * height } };
		ByteBuffer b = ByteBuffer.allocate(tags[5][2] + 2 * width * height).order(ByteOrder.LITTLE_ENDIAN);
		b.put((byte) 'I').put((byte) 'I').putShort((short) 43).putShort((short) 8).putShort((short) 0).putLong(16).putLong(tags.length);
		for (int[] t : tags) b.putShort((short) t[0]).putShort((short) t[1]).putLong(1).putLong(t[2]);
		b.putLong(0);
		b.asShortBuffer().put(plane(n));
		Files.write(f.toPath(), b.array());
	}

	/** An uncompressed Zarr v2 array (t, c, z, y, x) with named axes, one chunk a plane: written here, not by the plugin. */
	void zarr(File dir) throws Exception {
		Files.createDirectories(dir.toPath());
		String shape = frames + "," + channels + "," + slices + "," + height + "," + width;
		text(new File(dir, ".zarray"), "{\"zarr_format\":2,\"shape\":[" + shape + "],\"chunks\":[1,1,1," + height + "," + width
			+ "],\"dtype\":\"<u2\",\"compressor\":null,\"fill_value\":0,\"order\":\"C\",\"filters\":null}");
		text(new File(dir, ".zattrs"), "{\"_ARRAY_DIMENSIONS\":[\"t\",\"c\",\"z\",\"y\",\"x\"]}");
		for (int t = 0; t < frames; t++) for (int c = 0; c < channels; c++) for (int z = 0; z < slices; z++) {
			ByteBuffer b = ByteBuffer.allocate(2 * width * height).order(ByteOrder.LITTLE_ENDIAN);
			b.asShortBuffer().put(plane(c, z, t));
			Files.write(new File(dir, t + "." + c + "." + z + ".0.0").toPath(), b.array());
		}
	}

	static void text(File f, String s) throws Exception { Files.write(f.toPath(), s.getBytes("UTF-8")); }

	/**
	 * Which plane a photo of an image's canvas shows: for each channel's band "z,t" (from 1), with "'" after it for edition 1,
	 * "dark" for a band without stripes, "torn" if a band's rows do not agree.
	 */
	static String read(BufferedImage photo, int channels) {
		StringBuilder all = new StringBuilder();
		for (int c = 0; c < channels; c++) {
			String band = null;
			for (int row = 1; row <= 5; row++) {
				int y = (int) ((c + row / 6.0) * photo.getHeight() / channels), code = 0;
				for (int s = 0; s < STRIPES; s++) {
					int rgb = photo.getRGB((int) ((s + 0.5) * photo.getWidth() / STRIPES), y);
					if (Math.max(rgb >> 16 & 255, Math.max(rgb >> 8 & 255, rgb & 255)) > 110) code |= 1 << s;
				}
				String is = code == 0 ? "dark" : (code & 1) == 0 || code >> STRIPES - 1 != 0 ? "unreadable" : ((code >> 1 & 63) + 1) + "," + ((code >> 7 & 31) + 1) + ((code >> 12 & 1) != 0 ? "'" : "");
				if (band == null) band = is;
				else if (!band.equals(is)) { band = "torn"; break; }
			}
			all.append(c == 0 ? "" : " ").append(band);
		}
		return all.toString();
	}
}
