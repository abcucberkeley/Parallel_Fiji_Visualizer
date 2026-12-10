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
    	new DragDropFrame();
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
