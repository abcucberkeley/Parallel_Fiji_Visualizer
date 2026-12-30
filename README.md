[![DOI](https://zenodo.org/badge/DOI/10.5281/zenodo.7613251.svg)](https://doi.org/10.5281/zenodo.7613251)
[![Tests](https://github.com/abcucberkeley/Parallel_Fiji_Visualizer/actions/workflows/tests.yml/badge.svg)](https://github.com/abcucberkeley/Parallel_Fiji_Visualizer/actions/workflows/tests.yml)
# Parallel_Fiji_Visualizer
An efficient TIFF/Zarr reader/writer for ImageJ/Fiji that can utilize all the cores of your CPU!

The heavy lifting is done by the native
[cpp-tiff](https://github.com/abcucberkeley/cpp-tiff) and
[cpp-zarr](https://github.com/abcucberkeley/cpp-zarr) libraries, which are
bundled inside the plugin jar and loaded automatically.

License: BSD 3-Clause (`LICENSE`); the licenses of the other code in the jar are listed in [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).

## Limitations
1. RGB images are saved as ImageJ's own tiff files rather than by the parallel writer, and cannot be saved as zarr
2. Complex-valued zarr arrays cannot be opened. Data types ImageJ lacks are converted: float16, bfloat16, 32- and 64-bit integers and doubles open as 32-bit float images, and bool arrays as images of 0 and 1

## Quick Start Guide

### Prerequisites
1. An up-to-date installation of Fiji which can be downloaded from here: https://imagej.net/software/fiji/downloads
2. OS versions supported: Windows 10 or later, Ubuntu 22.04 (Most modern Linux distributions should also work), and macOS 13 or later (Apple Silicon/M-series only. Intel Macs are not supported as of v1.3.0)
3. **On Macs, use the Apple silicon Fiji download.** The classic/"stable" Fiji ships an Intel Java and runs through Rosetta even on M-series Macs, so it cannot load the plugin's ARM natives (the plugin will show an error explaining this)

### Install
Install the plugin through Fiji's updater. Fiji then keeps it up to date along with everything else.

1. In Fiji, open **Help › Update…** and click **Manage Update Sites**.
2. Click **Add Unlisted Site** and fill in the new row:
   - **Name:** `Parallel-Fiji-Visualizer`
   - **URL:** `https://sites.imagej.net/Parallel-Fiji-Visualizer/`
3. Click **Apply and Close**, then **Apply Changes**, and restart Fiji.

The plugin is then in the menu under **Plugins › Parallel Fiji Visualizer › Parallel Fiji Visualizer**.

**Copied the plugin jar into Fiji by hand before?** Delete `Parallel_Fiji_Visualizer-<version>.jar` from Fiji's `plugins` folder first. Otherwise Fiji may keep your copy and never update it.

**No internet on the Fiji machine?** Copy `Parallel_Fiji_Visualizer-<version>.jar` from the [latest release](https://github.com/abcucberkeley/Parallel_Fiji_Visualizer/releases) into Fiji's `plugins` folder instead. It will not update itself.

**Upgrading from 1.2.x or older?** Delete the old
`Parallel_Fiji_Visualizer_lib` folder from `Fiji.app/lib/<os>` and the old
`Parallel_Fiji_Visualizer_plugin` jar from `Fiji.app/plugins` first; they are
no longer used.

### Opening Zarr
Drag a Zarr folder onto the plugin window. A folder is a Zarr if it holds Zarr
metadata (`.zarray`, `zarr.json` or `.zgroup`). The
plugin opens:
- Zarr v2 and v3 arrays with 2 to 5 axes, as hyperstacks with channel and time sliders
- OME-Zarr images (their full-resolution level, with its pixel size)
- groups that hold a single image

Axis names come from the metadata: Zarr v3 `dimension_names`, xarray's
`_ARRAY_DIMENSIONS`, or the OME-Zarr axes. Arrays without names are read as:
- **Zarr v2:** MATLAB's order (y, x, z, c, t), as PetaKit5D and this plugin
  write them. A chunk size of 1 on the first axis but not on the last means
  NumPy's order (t, c, z, y, x) instead. When the chunks do not tell, so does C
  storage order for 4D and 5D arrays.
- **Zarr v3:** (t, z, y, x, c), or (t, c, z, y, x) when the last axis is longer than 8,
  so arrays with more than 8 channels last need their axis names (or the
  **Zarr axis order** below).

Arrays with fewer axes leave out the ones they lack: a 4D Zarr v2 array is
(y, x, z, t), and a 3D Zarr v3 volume (z, y, x).

**Axes mixed up?** Set **Zarr axis order** at the bottom of the plugin window
to the array's axes in order, using x, y, z, c (channel) and t (time), e.g.
`tzyxc`, and open it again. An order applies to unnamed arrays with that many
axes, so give one per number of axes, separated by commas: `yxz, tzyxc`.
**Auto** goes back to the rules above. Macros can set it with
`call("ij.Prefs.set", "pfv.zarrAxisOrder", "tzyxc");`.

### Folders and lists of files
Drag a folder of images onto the plugin window and confirm the dialog to open it
as one stack, or use
**Import from Text List** to open the files and Zarr folders a text file lists,
one per line. Unless the files are big, several are read at once, ahead of the
one being opened; the images are the same, in the same order.

A folder of TIFFs or Zarrs that does not fit in Fiji's memory opens whole, as a
virtual stack, and a line in the **Log** window says so. You can scroll,
measure, project, duplicate a part and save it. Changes to its pixels are not
kept, and the files must stay where they are: see [what a virtual stack can and
cannot do](#virtual-stacks). A folder that holds other formats or images of
different types too, or is converted or scaled in the dialog, is cut short where
the memory ends, and the Log says how many files are missing.

With **Use virtual stack** ticked in the dialog, a folder's images are read only
when they are shown, a few files at a time. The plugin reads TIFFs and Zarrs of
one size and type this way: every slice of every file, BigTIFFs too, as a
hyperstack if the names tell channels and time points. The slices that lie in
the same chunks of a Zarr are read together. If the first of a folder of TIFFs
has one slice, the others are opened only when they are shown, but for those
long enough to hold several, so that thousands are there at once. One of another
size or type is then shown as in ImageJ's own virtual stack: cut or filled up to
the first one's size, and converted to its type. If ImageJ cannot open it, as a
BigTIFF, it is an empty slice with its name, and an error for a macro. Of a
compressed one with several slices that is too short to tell, only the first
slice is shown, and the Log says so. In a folder with Zarrs, files of another
size than the first are left out, and the Log names them. Other folders (other
formats, long files or a first one of several slices among files of different
sizes or types, another type chosen in the dialog, or an overlay in the first
file) open with ImageJ's own virtual stack, which shows one slice of each file
unless the first has several, and cannot read BigTIFFs or Zarrs: it shows Zarrs
blank, and the Log says so. If only later files have overlays, these are not
shown. A folder that opens as a virtual stack because it does not fit in memory
shows no overlays, but when memory runs short partway, those of the files read
so far.

Drop several TIFF files and Zarr folders together to open each as an image of
its own. From three on they are read a few at a time too, and each appears as
soon as it is read: in the order they were dropped, except that one that takes
long does not hold up the others. Read all at once are files of more than
256 MB, or much bigger than the others, folders that hold several Zarr arrays
(OME-Zarr), and all files if they are typically more than 1/32 of Fiji's memory
or if ImageJ has a global calibration or uses inverting lookup tables. When the
images do not all fit in Fiji's memory, some open as virtual stacks (see below),
so that there is room for each (images of a single plane open until the memory
is full). For many large files that are read all at once (see above) no room is
kept: with Java 8 half of them or more may not open, and with newer Java some may
not, each with a message, so drop fewer at a time, or a folder of them, which
opens as one image. A file that cannot be opened does not keep the others from
opening.

### The first plane at once
Tick **Show the first plane while the rest is read** in the plugin window, and
the next TIFF file or Zarr folder of 1 GB or more that you drop on it appears
with its first plane at once, and a folder of TIFFs or Zarrs of one type that
large as soon as its first file is read. You can scroll through it, zoom, set
the contrast and draw selections while the rest is read, and the image is then
the same as without this setting. Meanwhile:

- the title of its window ends in "(loading 43 %)", an estimate; the image's own
  name stays as it is;
- commands that need the whole image (Duplicate, a projection, a save) start by
  themselves once it is there; after a second the status line says
  "Waiting for" and the file's name;
- closing the image ends the commands that wait for it, but for those that lock
  it (filters, Z Project, saves): the read then goes on to its end for them;
- if the file changes while it is read, a line in the **Log** window says so
  (not for chunks of a Zarr written over in folders within its own);
- if memory runs short, the image goes on as a virtual stack, and a line in the
  **Log** window says so. Changes to its pixels, those made before that too, are
  then lost when a plane is read again.

The display range and the calibration of a folder's image are those of all its
files, so they can change when the last one has been read, unless you have
changed them yourself. The Escape key ends the opening of a folder only until its
image is there; close the image after that.

With this setting on, a script that calls `WindowManager.closeAllWindows()`
while an image is being opened can stop Fiji.

The setting is off at first. Text lists and scripts open images as before.
Macros can set it with `call("ij.Prefs.set", "pfv.firstPlane", "true");`.

### Large images and color
TIFF and Zarr images that do not fit in Fiji's memory (**Edit › Options ›
Memory & Threads**) open as virtual stacks, which read a block of planes at a
time as they are shown, and read the next block ahead while you scroll or play
them. For a Zarr the block follows what you do: along z, along time, or the
channels shown together for a composite. Where the slices of a TIFF lie in
its file is looked up once and again only when the file has changed, so that
jumps through thousands of slices are fast. The plugin counts what an image really needs in Java's memory (large
planes can take up to twice their size) beside the images already open, and a
line in the **Log** window says when an image opens as a virtual stack, and
why. If memory runs short while an image is being read, it opens as a virtual
stack instead of failing. When the plugin has to free the memory of closed
images first, Fiji keeps that memory for the next image instead of giving it
back to the system, which makes opening one big image after another faster.
To give it back, close the images and click the status bar of ImageJ's window.
Virtual stacks are ordinary ImageJ images: you can measure, project, duplicate
and save them. What to take care with is under "Virtual stacks" below. If a TIFF
that ImageJ saved is replaced by one of another size or type while it is open as
a virtual stack, open it again. If the window comes to a slice that can no
longer be read, it shows an empty slice that says so, and a message says why.
Measuring there, or a macro or script that goes there, reads the slice again, or
stops with an error; the exceptions are under "Virtual stacks".

Large planes (131,072 pixels or more, such as 512 × 256) of 8, 16 and 32 bits
are drawn with every core, pixel for pixel as ImageJ draws them, which makes
stepping through composites of several channels faster. Copies of many such
planes in a row, as Duplicate makes them, use every core too. This holds for
images opened a moment after the plugin's window has appeared, or later.

8-bit color TIFFs open as RGB images, and 16-bit or float color as one channel
per color, as ImageJ shows them.

### Virtual stacks
A virtual stack is not in memory: its slices are read from the files each time
you come to them.

- You can scroll and play it, measure, project, plot, duplicate all of it or a
  part, and save it. One projection fails, in ImageJ itself: **Average
  Intensity** of a 32-bit virtual stack. Duplicate the stack first, or divide the
  Sum Slices projection by the number of slices.
- **Changes to its pixels are not kept.** What you draw or filter in the slice
  shown is gone when that slice is next read from its file; until then a save
  holds it. ImageJ's menus refuse to filter all slices, except of a composite,
  where they, like **a macro or script that runs a filter with the option
  `stack`, change only some of the slices, or none, and not always the one
  shown, and no message says so.** What you then measure, project or save can mix
  filtered and unfiltered slices. Duplicate the stack first: the copy is in
  memory, if it fits. `is("Virtual Stack")` in a macro, or
  `imp.getStack().isVirtual()` in a script, tells whether a stack is virtual.
- **The files must stay where they are, and as they are,** while it is open. A
  file of a folder that is rewritten meanwhile can go on showing its old pixels:
  open the folder again.
- The plugin's saves do not destroy the files that a virtual stack is read from:
  they refuse, or replace a file only once the new one is complete. **ImageJ's
  own Save As can destroy them: choose a new name there.** It does not check for
  a folder's files at all, and for a single TIFF it refuses only the full path,
  not a link, a relative path or another spelling.
- A file of a folder that is damaged in its pixels, or gone since the folder
  was opened, does not keep the others from being shown. In its place the
  window shows an empty slice with the file's name; a message says why, once
  for each cause, and the Log lists every such file. (The ROI Manager's Measure
  and its buttons that go over slices say so each time, also in the Log, as
  rows, a plot or files are missing then. A plugin's button does so too if its
  own handler moves the image or measures the slice shown; what else a plugin
  does on Java's event thread has a line in the Log each time, but one message
  for each cause. A plugin that works on a thread of its own is told of only
  once for each cause, and one that reads the stack without moving the image not
  at all: check for missing rows.)
  **The empty slice is not data:** a command, macro, script or
  plugin that takes the pixels of the slice shown (Measure, Crop, saving it as
  PNG, Show Info) has it read again. If it can be read by then, it gets the
  slice, and the window shows it too; else it stops with an error, as does what
  reads the slice from the files (a projection over the folder, a save, a macro
  or script that goes to it). Lookup tables, the B&C window and the zoom go on
  working; Enhance Contrast, Edit LUT, Fit Ellipse and Fit Circle need the
  pixels, and stop. A disk that takes more than a second to fail is not tried
  again for three times as long, unless you go to another slice and back. In a
  stack that another plugin has put around the opened one the error stays, also
  when the file is back, until you go to another slice and back. All this holds
  for the slices of a single TIFF or Zarr too, but the Log names a
  TIFF once for all its slices, except where it is said each time. One damaged
  part there makes good slices around it unreadable too: slices are read up to
  16 at a time. The window shows what can be read of those under a line that
  says so; they are not data either. Damage is noticed only where the data can
  no longer be decompressed. Otherwise a slice shows wrong pixels, often zeros,
  without a message: if one slice of a TIFF or Zarr is reported, check the
  others before you measure. **A chunk file that is missing from a Zarr is not
  noticed at all:** Zarr has it stand for its fill value, mostly zeros. After you
  have copied a Zarr, check that all its files have arrived.

  **In these cases the empty slice, or the slice before, is still taken for data
  without an error:**
  - An image into which a macro (by `setupUndo()` and Undo), a script or a plugin
    (by `imp.setProcessor`) has put a processor of its own: Measure where the
    wheel or the slider has stopped takes the zeros. A macro or script that goes
    to the slice itself gets the error.
  - An image whose stack a plugin or script has put around the opened one can keep
    the slice before: with a window if it hands on copies of the planes, and a
    message says so; without a window always, and only the first step to the
    slice gives an error.
  - A script or plugin that measures an image while something else moves it, also
    a plugin that measures at each change, can get parts of the empty slice. Let
    one and the same script move the image and measure.
  - A script or command that has the image's processor as a parameter
    (`#@ ij.process.ImageProcessor ip`), and a plugin that keeps it from before,
    get the zeros if they read it with `get` or `getf`, also when the file is
    back. In a script take `#@ ImagePlus imp` and `imp.getProcessor()` instead.
  - ImageJ's live plot and live histogram, the Pixel Inspector, the value under
    the mouse and the automatic threshold of the Threshold window take the zeros,
    for as long as the window is there.
  - Saving as JPEG, saving a composite as PNG, a screenshot and a script's
    `imp.getImage()` take the picture in the window: the empty slice or channel,
    with the text over it. With ImageJ's Undo switched off
    (`Prefs.disableUndo`) a filter changes that picture without an error.

  A plugin that reads the pixels at each turn of the wheel, and is told of it
  before ImageJ is (starting one of Fiji's tools puts ImageJ last), gets the error
  and keeps the wheel at the empty slice, with a message at each turn: go on by
  the slider, the arrow keys or Play. The same holds for keys and the slider.
  Plugins that listen behind one that got the error are not told of that slice.

  In these an error is easy to miss:
  - `setAutoThreshold` in a macro or script sets no threshold there and goes on:
    ImageJ writes the error to the Log only.
  - A macro that runs beside another one, calls another macro or uses `doCommand`
    can go on after the error: look into the Log. It gets no pixels of the empty
    slice.
  - A script's or plugin's `rm.runCommand(imp, "Measure")` returns `true` also when
    it stopped at such a slice: compare the number of rows with that of the ROIs. (A
    macro's `roiManager("Measure")` ends the macro, also when it only goes back to
    such a slice at the end.)
- If the first file cannot be read, the folder does not open. A TIFF that is empty
  or was cut short, or a Zarr without valid metadata, can keep the folder from
  opening wherever it is: move it away. Two such TIFFs can also show wrong data
  without a message: with an empty one the folder may open as ImageJ's own virtual
  stack, whose white slice macros measure as data, and one that was cut short and
  has another size or type than the first is filled up with zeros.
- A folder has the display range and the pixel size of its first file. (In
  memory the range covers all its files, so that a conversion to 8-bit gives
  other values.) Its slices are labelled with the files' names, without the text
  that ImageJ's Info and slice labels hold in memory. With **Use virtual stack**
  ticked and a first file of one slice, movies, image sequences and conversions
  take each slice with the display range that its own file states, if it states
  one, and with its own color table, if that is not the first file's. (If all
  files have the same, a table you choose in the window counts.) A slice's label
  then holds its file's Info once the slice has been read. All but the choice is
  as in ImageJ's own virtual stack.
- A script gets a virtual stack from `ParallelFolderOpener.open(path, null)` too
  when the folder does not fit. To open only a part of the files, into memory,
  name them: `ParallelFolderOpener.open(path, "filter=_t00", null)`.

### Saving
**Save as Tiff** and **Save as Zarr** save in the background, so Fiji stays
usable while they run. The image is locked until it has been saved, as ImageJ
locks the images its commands are working on: its sliders are greyed out and
other commands leave it alone.

Images are saved a run of planes at a time, so a save needs about 1 GB (TIFF)
to 5 GB (Zarr) of memory beside Fiji's instead of a second copy of the image,
and virtual stacks larger than memory can be saved too: a TIFF bigger than
memory can be saved as Zarr, for example. A Zarr save holds at least 256
planes (all of them, if fewer) at once, which is more for large planes: about
17 GB for planes of 8192 × 4096 16-bit pixels. While a run of a virtual stack
is written to a TIFF, the next one is read, if the computer has twice that
memory free beside all that Fiji may still use, or else in runs of half the
size.

Save as Zarr, and Save as Tiff through the plugin's own writer, write under a
temporary name next to the file you chose and rename it when it is complete,
so a save that fails leaves nothing under that name, and a file saved there
before stays as it was; saving over a file needs free space for both until the
save ends. The exception is Save as Zarr into a folder that already holds
something (an array saved before): it writes into that folder in place, so a
save that fails there leaves the array partly overwritten. Such a save also
removes the chunk files of regions that are now all zeros (Zarr stores them as
no file). If one cannot be removed (for example, on Linux and macOS, when its
folder may not be written to; on Windows, when the file is read-only, or is
held open by another program or by Fiji itself for more than 2 seconds), the
save fails with a message naming the file; up to 1.6.1 the old file was left
and went on being read as the old pixels. If the rename fails, on any system,
the finished save is kept under its temporary name and the message says where.
On Windows, while another program (a virus scanner, the search indexer) has
the file or folder open, the rename, and the removal of an empty folder of the
chosen name, are each retried for up to 30 seconds. A save to a name taken by
something of the other kind (a file for a Zarr, a folder for a TIFF) is
refused before anything is written, as is a TIFF save over a file you may not
write (on Windows, one marked read-only). A TIFF saved over a file keeps its
permission bits and, where you may, its group (on Linux and macOS), but
becomes yours and loses any ACLs. A TIFF saved to a symbolic link is written
to the file the link leads to; a link that leads nowhere is refused. RGB
images, and images opened from TIFFs that ImageJ saved, are saved as ImageJ's
own Save As Tiff saves them, straight to the file you chose: the same file,
byte for byte. ImageJ's encoder writes all but the pixels, which several
threads convert and write. ImageJ's writer does it all for images under 512 MB,
FFTs, plots, and images ImageJ saves as 48-bit color, or if the ImageJ that
Fiji runs is found to write a different file.

A virtual stack is read while it is saved. So those of the plugin's saves that
write straight to the file or folder you chose (RGB images, images from TIFFs
that ImageJ saved, and Save as Zarr into a folder that already holds something)
refuse the one the stack is read from, and the folder of its OME-Zarr image. Up
to 1.6.4 such a save could destroy the original. ImageJ's own Save As still can:
see "Virtual stacks".

### Saving as Zarr
**Save as Zarr** writes a Zarr v2 array in MATLAB's axis order, as PetaKit5D
does: (y, x, z), or (y, x, z, c, t) for a hyperstack, with the axis names
recorded so the plugin (and xarray) read the hyperstack back as it was. Chunk
files go in nested folders (`0/0/0`), which writes much faster to network file
systems than one folder of them all, and are compressed by blosc with zstd at
its level 1. Up to 1.7.0 it was level 5, which took several times as long.
Microscope images take about as much space at level 1; label images and masks,
whose files are small, can take several times as much.

## Building from Source

Coding agents (and people new to the code): [AGENTS.md](AGENTS.md) has the build, test and release commands and rules in one place.

Requirements:
- JDK 16+ and Maven
- CMake ≥ 3.18 and a C++ toolchain with OpenMP (g++ on Linux/Windows-MinGW,
  Homebrew gcc on macOS)
- Network access on the first build (the native build downloads pinned
  releases of cpp-tiff, cpp-zarr and their dependencies)

```sh
# Java only: a jar without natives (without "clean", with those built before):
mvn clean package

# Java + native libraries for the current platform:
mvn clean package -Pnative
```

The result is `target/Parallel_Fiji_Visualizer-<version>.jar` containing the
natives for the platform you built on. Release jars are produced by a Jenkins
pipeline that runs the `-Pnative` build on Linux, Windows and macOS and merges
the three native sets into one cross-platform jar.

### Tests

`src/test/java` holds regression tests for the JNI layer and the Java glue:
native round trips for every data type, end-to-end reads through the plugin's
readers, Zarr v2, v3 and OME-Zarr layouts and their axes, color and ImageJ
TIFFs, saving stacks and hyperstacks as Zarr, saving ImageJ's images (byte by
byte the files of ImageJ's own writer), folder and hyperstack opening,
the virtual stacks, reads and saves in slabs (each compared plane by plane, or
byte by byte, with a read or save in one piece), images that do not fit in
memory, paths with non-ASCII characters, and checks that the plugin still
loads in a stock Fiji. `mvn package -Pnative` builds the natives
and runs every test; a test that needs the natives fails if they were built but
cannot be loaded. Without `-Pnative` those tests are skipped and the Java-only
tests still run.

[GitHub Actions](.github/workflows/tests.yml) runs the same build and tests on
Linux x64, Windows x64 and macOS arm64 for every push that changes more than
documentation.

### Developing in an IDE (Eclipse)

Import the repository root via *File → Import → Maven → Existing Maven
Projects*, then run `ParallelFijiVisualizer` as a Java Application — its
`main()` starts ImageJ with the plugin loaded.

Build the natives once with `mvn process-classes -Pnative`. They are staged
both into `target/classes/natives/` (packaged into the jar) and into
`target/natives/` — IDE full builds wipe the former, and the plugin
automatically falls back to the latter, so Eclipse cleans don't break native
loading. After `mvn clean` (which removes both), rerun
`mvn process-classes -Pnative`. To point at natives somewhere else entirely,
set `-Dpfv.natives.dir=/path/to/libs` on the run configuration.

### Repository layout

```
pom.xml                  Maven build; javac -h generates the JNI headers
src/main/java/           the ImageJ plugin (edu.abc.berkeley) + ij.* extensions
src/main/native/         CMake superbuild: fetches pinned cpp-tiff/cpp-zarr
                         releases and compiles the two JNI libraries
                         (libParallelReadC, libParallelWriteC)
src/main/resources/      plugins.config (Fiji menu entry)
```

To bump the native library versions, edit `CPP_TIFF_VERSION` /
`CPP_ZARR_VERSION` (and their SHA256 pins) in `src/main/native/CMakeLists.txt`.

## Reference

Please cite our software if you find it useful in your work:

Xiongtao Ruan, Matthew Mueller, Gaoxiang Liu, Frederik Görlitz, Tian-Ming Fu, Daniel E. Milkie, Joshua L. Lillvis, Alexander Kuhn, Chu Yi Aaron Herr, Wilmene Hercule, Marc Nienhaus, Alison N. Killilea, Eric Betzig, Srigokul Upadhyayula. Image processing tools for petabyte-scale light sheet microscopy data. Nature Methods (2024). https://doi.org/10.1038/s41592-024-02475-4
