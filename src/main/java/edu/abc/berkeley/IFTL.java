package edu.abc.berkeley;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import ij.IJ;
import ij.ImagePlus;
import ij.Prefs;

/**
 * Opens the TIFF files and Zarr folders listed in a text file, one per line,
 * and shows them in the list's order. Small files are read several at a time
 * ({@link FolderPrefetch}).
 */
public class IFTL {
	IFTL(String fileName){
		List<String> lines = new ArrayList<String>();
		IOException unread = null;
		try (BufferedReader br = new BufferedReader(new FileReader(fileName))) {
			String line;
			while ((line = br.readLine()) != null) {
				line = line.trim(); // remove whitespace
				if (!line.isEmpty()) lines.add(line);
			}
		}
		catch (IOException e) {
			// The lines before it are opened
			unread = e;
		}
		open(lines);
		if (unread != null) unread.printStackTrace();
	}

	private static void open(List<String> lines) {
		boolean[] image = new boolean[lines.size()];
		FolderPrefetch.lookUp(image.length, i -> image[i] = isImage(lines.get(i)));
		List<String> images = new ArrayList<String>();
		for (int i = 0; i < image.length; i++)
			if (image[i]) images.add(lines.get(i));
		// (null: they are opened one after another, each with every core)
		FolderPrefetch prefetch = FolderPrefetch.startList(images.toArray(new String[0]));
		if (prefetch != null) ProgressEstimator.beginBatch(images.size());
		try {
			int taken = 0;
			for (int i = 0; i < image.length; i++) {
				String line = lines.get(i);
				if (prefetch != null && Prefs.useInvertingLut) {
					// (switched on meanwhile: see FolderPrefetch.startList)
					prefetch.close();
					ProgressEstimator.endBatch();
					prefetch = null;
				}
				if (!image[i]) IJ.log(line + " is not a TIFF file (.tif or .tiff) or a Zarr folder; skipped.");
				else {
					try {
						if (prefetch != null) {
							ProgressEstimator.batchItem(taken + 1);
							ImagePlus imp = prefetch.take(taken++);
							imp.show();
						}
						else if (PRT.isTiff(line)) new PRT(line);
						else new PRZ(line);
					}
					catch (OutOfMemoryError e) {
						// Not even as a virtual stack: the import ends here, the images before it stay
						throw new RuntimeException(line + " was not opened: Fiji's memory is full.\n"
							+ "The list's images before it are open, those after it are not. Close images, and import the rest", e);
					}
				}
			}
		}
		finally {
			if (prefetch != null) {
				prefetch.close();
				ProgressEstimator.endBatch();
			}
		}
	}

	private static boolean isImage(String line) {
		return PRT.isTiff(line) || ZarrMetadata.isZarr(new File(line)) || line.toLowerCase(Locale.ROOT).endsWith(".zarr");
	}
}
