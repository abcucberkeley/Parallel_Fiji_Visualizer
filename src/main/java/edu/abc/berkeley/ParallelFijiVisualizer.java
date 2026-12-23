/*
 * Copyright (c) 2022, Advanced Bioimaging Center
 * All rights reserved.
 *
 * Licensed under the BSD 3-Clause License: see the LICENSE file at the root
 * of this repository.
 */

package edu.abc.berkeley;

import ij.ImageJ;
import ij.ImagePlus;
import ij.io.Opener;
import ij.plugin.PlugIn;



public class ParallelFijiVisualizer implements PlugIn {
    //
	// Feel free to add more parameters here...
	//

	//@Parameter
    //private Dataset currentData;

    //@Parameter
    //private UIService uiService;

    //@Parameter
    //private OpService opService;


	@Override
    public void run(final String args ) {
    	
    	// Create a drag and drop frame that will open dropped files
		start(() -> new DragDropFrame());
    }

	/** Opens the window, then prepares the first open; returns the thread that does. */
	static Thread start(Runnable window) {
		window.run();
		return prepare();
	}

	/**
	 * Loads what the first open needs on a thread of its own while the user
	 * looks for a file: the native libraries, which are unpacked from the jar
	 * first, and the classes that read (a small image then opens in 0.01 s
	 * instead of 0.1). An open that starts meanwhile waits for the libraries.
	 * What fails here is not said: the first open tries again and explains it,
	 * as without this thread. So the libraries are loaded by themselves, not by
	 * a class that needs them, which Java would not initialize a second time.
	 * Then what opens a folder is run once, and last, as an image is opened
	 * before it is drawn, what draws large planes is checked and compiled.
	 */
	static Thread prepare() {
		Thread t = new Thread(() -> {
			try {
				NativeLibraries.load();
				ParallelReadNative.threadLimit();
				HeapFit.fits(1, 1);
				HeapFit.forget(HeapFit.shortPlanes(1, 1));
				ImageJDescription.read("", 1); // (of no file: null)
				for (Class<?> c : new Class<?>[] { PRT.class, TiffImage.class, TiffReadAhead.class, ProgressEstimator.class, PRZ.class, ZarrImage.class,
					ZarrMetadata.class, Json.class }) Class.forName(c.getName());
				WarmUp.run();
				FastDrawing.prepare();
			}
			catch (Throwable e) {
				// the first open's to explain
			}
		}, "PFV start-up");
		t.setDaemon(true);
		t.start();
		return t;
	}

    /**
     * This main function serves for development purposes.
     * It allows you to run the plugin immediately out of
     * your integrated development environment (IDE).
     *
     * @param args whatever, it's ignored
     * @throws Exception
     */

	public static void main(final String... args) throws Exception {
		//ImagePlus imp = (new Opener()).openImage("/data/primary/image.tif");
    	new ImageJ();
    	new ParallelFijiVisualizer().run("");
        //ij.ui().showUI();
        //PRZ test = new PRZ("/data/primary/test.zarr", 0, 0, 0, 1800, 512, 1, true);
        //if(true) return;
        //ImagePlus imp = (new Opener()).openImage("/data/primary/image_MIP_z.tif");
        //imp.show();
        //imp.
        //FileSaver fs = new FileSaver(imp);
        //fs.save();
        
        //FolderOpener.open(null);
        //ParallelFolderOpener.open(null, null);
        /*
        ImagePlus imp = new ImagePlus();
        new Opener();
		FileInfo[] info = Opener.getTiffFileInfo("/data/primary/image_merged.tif");
        FileOpener fo = new FileOpener(info[0]);
        
        ImagePlus test = fo.open(false);
        */
        //imp.show();


    	//ij.command().run(ParallelFijiVisualizer.class, true);

        
    }

}
