# Parallel Fiji Visualizer: instructions for coding agents

> **Keep this file current.** It describes the branch or tag you are reading it on. A change that alters
> anything stated here (an install step, a command or option, an environment variable, a supported system or
> version, a build, test or release step) updates this file in the same commit, and
> `python3 .github/scripts/check_agents_md.py` must pass. If something here is wrong, fix it; do not work around it.
>
> Checked against release `1.7.0`.

## What this is

A Fiji/ImageJ plugin that reads and writes TIFF files and Zarr arrays with every CPU core, through native
libraries (JNI) built on the packages `cpp-tiff` and `cpp-zarr`, which are bundled inside the plugin jar.

- Ships: the plugin jar `Parallel_Fiji_Visualizer-<version>.jar`, with the menu command Plugins › Parallel Fiji Visualizer.
- Runs on: Fiji (its Java 8 or newer); Windows 10 or later x64, Linux x64 (Ubuntu 22.04 and most current
  distributions), macOS 13 or later on Apple silicon only. Needs: nothing else.
- Status: maintained. License: BSD-3-Clause (`LICENSE`). Docs: `README.md`.

## Use it

### Install and check

Fiji's updater is the channel. In Fiji: Help › Update…, Manage Update Sites, Add Unlisted Site (name
`Parallel-Fiji-Visualizer`, URL `https://sites.imagej.net/Parallel-Fiji-Visualizer/`), Apply and Close, Apply
Changes, restart. Without a desktop, from the Fiji folder (checked with the stable Linux download's launcher;
others are named differently):

```sh
./ImageJ-linux64 --update add-update-site Parallel-Fiji-Visualizer https://sites.imagej.net/Parallel-Fiji-Visualizer/
./ImageJ-linux64 --update update                           # fetches every site's updates (network)
./ImageJ-linux64 --headless --run pfv_check.groovy         # the check below: prints 64 x 48 x 5
```

```groovy
// pfv_check.groovy: reads a synthetic TIFF with the plugin's reader
import ij.IJ
import edu.abc.berkeley.PRT
def f = File.createTempFile("pfv_check", ".tif")
IJ.saveAsTiff(IJ.createImage("check", "16-bit ramp", 64, 48, 5), f.path)
def imp = new PRT(f.path, false).getImp()  // false: return the image, do not show it
println("${imp.width} x ${imp.height} x ${imp.stackSize}")
f.delete()
```

Without network: copy the release's jar (GitHub release) into Fiji's `plugins` folder; it then never updates.
From a clone: `mvn -B -ntp package -Pnative` (see "Build"), then copy `target/Parallel_Fiji_Visualizer-<version>.jar`
(not the `-sources` or `-tests` jar); it holds this system's natives only. List them:
`jar tf "$(ls target/Parallel_Fiji_Visualizer-*.jar | grep -v -e -sources -e -tests)" | grep natives/`.
A jar copied into `plugins` by hand keeps the updater from replacing it: delete it first. On a Mac, Fiji must
run an Apple-silicon Java (the classic Fiji runs an Intel Java; the plugin then says so).

### Run it

```text
Plugins › Parallel Fiji Visualizer        # opens the window; needs a display
run("Parallel Fiji Visualizer");          # the same from an ImageJ macro
```

- Close the window, or quit Fiji, to stop it. Only the window needs a display: under `--headless`, the
  `run(...)` above fails with a `HeadlessException` (Fiji still exits 0); scripts that call the readers work.
- Messages (an image opened as a virtual stack and why, files skipped or ending early) go to ImageJ's Log
  window; errors of the window's opens and saves show in a dialog.
  Settings, and learned read and write speeds (`pfv.rate2.*`), are kept in ImageJ's preferences.
- From a clone, `ParallelFijiVisualizer`'s `main()` starts ImageJ with the plugin (from an IDE: `README.md`).

### Main entry points

- **The window:** drop a TIFF file (`.tif`, `.tiff`, any case), a Zarr folder (it holds `.zarray`, `zarr.json`
  or `.zgroup`, or is named `.zarr`) or a folder of images (opened as one stack by `ParallelFolderOpener`).
  Buttons: Save as Tiff and Save as Zarr save the current image in the background; Import from Text List
  opens the files and Zarr folders listed in a text file, one per line. "Zarr axis order" sets the order
  of unnamed Zarr axes.
- **Macros** can only open the window (`run(...)` above) and set the axis order:
  `call("ij.Prefs.set", "pfv.zarrAxisOrder", "tzyxc");` (under `--headless`,
  for that run only); not open or save a given path.
- **Scripts** (Groovy, Jython and the like in Fiji, also under `--headless`) can call the readers in the
  package `edu.abc.berkeley`: `new PRT(path, false).getImp()` opens a TIFF (as `pfv_check.groovy` above) and
  `new PRZ(path, false).getImp()` a Zarr folder; `true` also shows the image;
  `ij.plugin.ParallelFolderOpener.open(path, null)` a folder. Saving is only through the window.
- `PRZ(path, startX, startY, startZ, endX, endY, endZ, show)` reads a window: X is the rows (y) and Y the
  columns (x), ends are exclusive, and -1 means the end of the image. Every channel and time point is read.
- Unnamed Zarr axes are guessed (`README.md`, "Opening Zarr"): Zarr v2 in MATLAB's order (y, x, z, c, t),
  but in NumPy's (t, c, z, y, x) when the first chunk size is 1 and the last is not, or, when the two do not
  tell (both 1, or neither), for 4D and 5D arrays in C order; Zarr v3 as (t, z, y, x, c), or (t, c, z, y, x)
  when the last axis is longer than 8. A wrong guess opens silently with mixed-up axes: set the axis order.
- Saved Zarr arrays are Zarr v2 in MATLAB's order (y, x, z) or (y, x, z, c, t), axis names recorded, chunk
  files (blosc, zstd level 1) in nested folders. Types ImageJ lacks open as 32-bit float (bool as 0 and 1).

### Environment variables and settings

| Name | Effect |
|---|---|
| `pfv.zarrAxisOrder` | ImageJ preference: axis orders for unnamed Zarr arrays, e.g. `yxz, tzyxc`; default `Auto` (guess) |
| `-Dpfv.tiffReadAhead=false` | no reading ahead of large TIFFs (default: on) |
| `-Dpfv.forceVirtual=true` | every image but a folder's opens as a virtual stack |
| `-Dpfv.folderReaders=<n>` | files of a folder or list read at once (default: by size and count; 1: none ahead) |
| `-Dpfv.natives.dir=<folder>` | load the native libraries from that folder instead of the jar |
| `-Dpfv.requireNatives=true` | tests: a test that needs the natives fails instead of skipping when they cannot load; `-Pnative` sets it |
| `-Dnative.build.dir=<folder>` | Maven property: where the CMake build tree goes (default `target/native-build`) |
| `PFV_TIMING` | any value: timing lines of the reads and writes on standard error |

Java properties in Fiji: `./ImageJ-linux64 -Dpfv.forceVirtual=true -- <options>`.

### Threads and memory

- Native reads and writes use OpenMP: every core, unless `OMP_NUM_THREADS` was set when Fiji started. A TIFF
  read uses at most about one thread per MiB it reads.
- Opening a folder reads up to 8 files at once (at most half the cores). Of small files it reads more after about 16:
  32 to 64 of up to 1 MB (twice the cores, at most one for 8 files; not on a Mac's disk), 8 to 32 of up to 16 MB (one
  per core), fewer when those read ahead would pass 4 GiB or an eighth of the heap. Each reader thread's OpenMP count
  is cores ÷ readers, at least 1, whatever `OMP_NUM_THREADS` says.
- A text list's files are read so too (no limit by 8), after the first two, and shown in the list's order; one at a
  time while they are big, once the heap is nearly full, and while ImageJ has a global calibration.
- An image that does not fit in Fiji's memory, or runs out of it while being read, opens as a virtual stack,
  read a block of planes at a time.
- A virtual stack reads blocks along the axis its planes are asked for in (z, time, or the channels shown together)
  and keeps the last ones: at most three blocks of 16 planes (fewer for large planes), or, for channels shown
  together, two blocks of up to 8 channels and slice 1's, within an eighth of Fiji's memory, if that is more.
  Where a TIFF's directories lie is looked up once, until its file changes.
- To make room for an image the plugin may run a Java collection. With G1 it keeps the heap at its size (the JVM flag
  `MaxHeapFreeRatio` is 100 meanwhile, then what it was), so closed images' memory serves the next.
- A save holds a run of planes, not a copy of the image: about 1 GB (TIFF) to 5 GB (Zarr) beside Fiji's
  memory; a Zarr save holds at least 256 planes, about 17 GB for planes of 8192 × 4096 16-bit pixels.
  Saving a virtual stack as TIFF reads the next run while one is written: 2 GB, only if that is free beside all
  the heap may still grow by (or else runs of half the size).
- Once the window is open, a thread unpacks the natives to a temporary folder (else the first use does), reads
  a tiny TIFF there (`WarmUp`) and readies `FastDrawing`: images (not RGB) opened later, of 131,072 pixels a
  plane or more, are drawn by every core, as ImageJ would.

### Limits and pitfalls

- RGB images, and images from ImageJ's TIFFs, are saved as ImageJ's own writer saves them (byte for byte;
  `ImageJTiffWriter`, or ImageJ's `FileSaver` under 512 MB), and RGB cannot be saved as Zarr. Complex Zarr arrays do not open.
  Intel Macs are not supported. A jar built from a clone holds the natives of its own system only.
- Saves write under a temporary name next to the chosen one and rename it when complete, except: ImageJ's
  format (above) goes straight to the chosen file, and Save as Zarr into a folder that is not empty
  writes in place, so a failed save leaves it partly overwritten. Both refuse a virtual stack's own source.
- A missing or unloadable native library raises `UnsatisfiedLinkError` with what was looked for and where.
- An ImageJ stack whose file is shorter than its slices (`images=` in its description) opens the slices the file
  holds whole, as ImageJ does, with a line in the Log; one that holds none does not open.
- An ImageJ TIFF whose size, type or layout changes while open as a virtual stack must be opened again.

## Work on it

### Layout

```text
src/main/java/           the plugin: PRT, PRZ (read), PWT, PWZ (save), DragDropFrame (the window); ij/ extensions
src/main/native/         CMake superbuild: pinned cpp-tiff and cpp-zarr sources, the JNI libraries ParallelReadC, ParallelWriteC
src/main/resources/      plugins.config: the Plugins menu entry
src/test/java/           JUnit 4 tests; their images are made by the tests (TiffFixture, ZarrFixture)
.github/scripts/         checks of the built natives, and this file's check
```

Generated by the build, never edited: `target/generated-jni-headers` (JNI headers, `javac -h`), the natives in
`target/classes/natives/<platform>` (packaged) and `target/natives/<platform>` (for IDE runs).
<!-- check-agents-md: ignore target/generated-jni-headers target/native-build target/classes/natives target/natives.zip natives/ zarr.json ./ImageJ-linux64 .claude/CLAUDE.md CLAUDE.local.md helperfunctions.h .md -->

### Build

Needs JDK 16 or newer (CI uses 21), Maven, CMake 3.18 or newer, a C++ compiler with OpenMP, and network on
the first native build (it downloads the pinned cpp-tiff and cpp-zarr releases and their dependencies).
Compilers as CI uses them: GCC on Linux; MinGW-w64 GCC 12.2 on Windows (with `CMAKE_GENERATOR` set to
`MinGW Makefiles`); Homebrew `gcc@13` on macOS (`CC=gcc-13 CXX=g++-13`; Apple clang has no OpenMP).

```sh
mvn -B -ntp package -Pnative     # natives, jar, every test; network on the first run (costs below)
mvn -B -ntp clean package        # Java only: a jar without natives; tests that need them skip
mvn process-classes -Pnative     # natives only, for IDE runs (after mvn clean, run it again)
```

- Costs on 24 cores: the first `-Pnative` build 155 s (empty Maven repository), a repeat 106 s (tests: 80 s), the
  Java-only build 20 s; largest process 1.5 to 1.6 GB; `target` about 200 MB, the Maven repository 70 MB.
- `mvn clean` also deletes the native build tree (`target/native-build`): the next `-Pnative` build fetches
  and builds the dependencies again. Without `clean`, a Java-only `package` reuses natives staged before.
- The native build (`cmake --build --parallel`) takes every core it can.

### Test

```sh
mvn -B -ntp test -Dtest=PackagingTest     # quick (seconds, no natives): Java 8 class files, the menu entry
mvn -B -ntp package -Pnative              # the suite, as CI runs it (costs under "Build")
python3 .github/scripts/check_agents_md.py   # this file's check: Python 3.8 or newer, seconds
```

- A pass is `BUILD SUCCESS` with no failures or errors (some tests skip on other systems). Before a commit the
  suite passes with `-Pnative`. There is no linter or formatter: keep the surrounding code's style.
- The suite needs no display; unset `DISPLAY` when running remotely (an unreachable X server fails tests).
- Without `-Pnative` the Java-only tests run and those that need the natives skip (156 run, 68 of them skipped,
  on Linux); `-Dpfv.requireNatives=true` makes the latter fail instead.
- CI checks the staged natives after zipping them: `python3 -m zipfile -c target/natives.zip target/classes/natives`,
  then `python3 .github/scripts/check_natives_zstd.py target/natives.zip` (the others, with their arguments: `tests.yml`).

### Tests that CI does not run

| Tests | Need | Run |
|---|---|---|
| the plugin in Fiji: window, drag and drop, buttons, menu | a desktop, Fiji, a person | install the built jar; open and save a TIFF and a Zarr |
| ImageJ TIFFs over 4 GB (two files of 4.6 GB at a time) | 10 GB in the temporary folder | `mvn -B -ntp package -Pnative -Dpfv.testBigFiles=true` |
| Fiji's Java 8 at run time | Fiji with Java 8 (CI tests on Java 21) | as above; `PackagingTest` checks only class file versions |
| a release's jar (all three systems' natives) | the GitHub release asset or the update site's jar | `python3 .github/scripts/check_macho.py --max-minos 13.0 <jar>`, `python3 .github/scripts/check_natives_zstd.py <jar>` |

### CI

- `.github/workflows/tests.yml`: every push except those that change only `.md` files, and by hand. Builds the
  natives and runs the suite on ubuntu-24.04, windows-2025 and macos-15, checks the natives (build paths,
  zstd, OpenMP symbol versions, Mach-O load commands), then runs the tests on macos-26 with macOS 15's
  natives. Recent runs took 4 to 7 minutes with the dependency builds cached. It publishes nothing.
- `.github/workflows/agents-md.yml`: every push, Markdown-only ones included, and by hand: this file's check.

### Conventions

- Class files stay Java 8 (`maven.compiler.release` in `pom.xml`): stock Fiji runs Java 8.
- What the plugin reads and saves (pixels, dimensions, calibration, metadata, files) stays the same unless a
  change is meant to alter it; the code builds on Linux, Windows (MinGW GCC 12) and macOS arm64 (GCC 13).
- Each JNI source sees only its own library's headers: cpp-tiff and cpp-zarr each have a `helperfunctions.h`
  with the same include guard. JNI headers come from `javac -h`, never by hand.
- The natives name no folder of the machine that built them (CI checks it).
- Bumping cpp-tiff or cpp-zarr: `CPP_TIFF_VERSION`, `CPP_ZARR_VERSION` and their `SHA256` pins in
  `src/main/native/CMakeLists.txt`, with the zstd version `check_natives_zstd.py` expects (`ZSTD_VERSION`).
- Commit messages are one past-tense sentence: what changed, and why. Comments say why.

### Releases

- The version is `<version>` in `pom.xml` (the jar's name follows); the "Checked against release" line follows it.
- A release is a tag `vX.Y.Z`, the jar with the natives of Linux x64, Windows x64 and macOS arm64 on the
  ImageJ update site, and a GitHub release with that jar. The release build is not part of this repository.
- Agents prepare a release; they tag, upload and publish only on a maintainer's go for that release.

## Never

- Never commit data files, credentials, or a site's host names, paths, user names or dataset names.
- Never raise the Java release above 8: stock Fiji could not load the plugin.
- Never loosen or skip a test, or drop `-Dpfv.requireNatives`, to make a build pass: find the cause.
- Never tag, publish or upload without a maintainer's go for that release; never force-push.
- Never add a `CLAUDE.md`, `.claude/CLAUDE.md`, `CLAUDE.local.md` or `AGENTS.override.md`: tools read them in place
  of this file. The one exception: a root `CLAUDE.md` whose first line is `@AGENTS.md`.

<!-- agents-md: template 1; modules: app compute -->
