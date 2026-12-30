# Parallel Fiji Visualizer: instructions for coding agents

> **Keep this file current.** It describes the branch or tag you are reading it on. A change that alters
> anything stated here updates it in the same commit, and `python3 .github/scripts/check_agents_md.py` must pass.
> If something here is wrong, fix it; do not work around it.
>
> Checked against release `1.8.4`.

## What this is

A Fiji/ImageJ plugin that reads and writes TIFF files and Zarr arrays with every CPU core, through native
libraries (JNI) built on `cpp-tiff` and `cpp-zarr`, bundled in its jar.

- Ships: the plugin jar `Parallel_Fiji_Visualizer-<version>.jar`.
- Runs on: Fiji (its Java 8 or newer); Windows 10 or later x64, Linux x64 (Ubuntu 22.04 and most current
  distributions), macOS 13 or later on Apple silicon only.
- Status: maintained. License: BSD-3-Clause (`LICENSE`); the bundled code's:
  `THIRD_PARTY_NOTICES.md`, `licenses/` (all in the jar's `META-INF`). Docs: `README.md`.

## Use it

### Install and check

Fiji's updater is the channel. In Fiji: Help › Update…, Manage Update Sites, Add Unlisted Site (name
`Parallel-Fiji-Visualizer`, URL `https://sites.imagej.net/Parallel-Fiji-Visualizer/`), Apply and Close, Apply
Changes, restart. Without a desktop, from the Fiji folder (stable Linux download; other launchers differ):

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

Without network: copy the GitHub release's jar into Fiji's `plugins` folder; it then never updates.
From a clone: `mvn -B -ntp package -Pnative` (see "Build"), then copy `target/Parallel_Fiji_Visualizer-<version>.jar`
(not the `-sources` or `-tests` jar); it holds this system's natives only (`jar tf <jar> | grep natives/`).
The updater does not replace a jar copied into `plugins` by hand: delete it first. On a Mac, Fiji needs an
Apple-silicon Java (the classic Fiji's is Intel; the plugin then says so).

### Run it

```text
Plugins › Parallel Fiji Visualizer › Parallel Fiji Visualizer  # opens the window; needs a display
run("Parallel Fiji Visualizer");  # the same from a macro
```

- Close the window, or quit Fiji, to stop it. Only the window needs a display: under `--headless`, `run(...)`
  above fails with a `HeadlessException` (Fiji still exits 0); scripts calling the readers work.
- Messages (an image opened as a virtual stack and why, files skipped or ending early) go to ImageJ's Log
  window; errors of the window's opens and saves, and why a virtual stack's plane cannot be shown, in dialogs.
  Settings and learned speeds (`pfv.rate2.*`): ImageJ's preferences.
- In a clone, `ParallelFijiVisualizer`'s `main()` starts ImageJ with the plugin (IDEs: `README.md`).

### Main entry points

- **The window:** drop a TIFF file (`.tif`, `.tiff`, any case), a Zarr folder (it holds `.zarray`, `zarr.json`
  or `.zgroup`, or is named `.zarr`) or a folder of images (one stack, after a dialog).
  Buttons: Save as Tiff and Save as Zarr save the current image in the background; Import from Text List opens
  what a text file lists, one path a line. "Zarr axis order" is for unnamed Zarr axes.
- **Macros** can only open the window (`run(...)` above) and set the axis order:
  `call("ij.Prefs.set", "pfv.zarrAxisOrder", "tzyxc");` (under `--headless`, for that run only); not open or save.
- **Scripts** (Groovy, Jython and the like, also under `--headless`) can call the readers in `edu.abc.berkeley`:
  `new PRT(path, false).getImp()` opens a TIFF, `new PRZ(path, false).getImp()` a Zarr folder; `true` also shows it;
  `ij.plugin.ParallelFolderOpener.open(path, null)` a folder. Saving is only through the window.
- `PRZ(path, startX, startY, startZ, endX, endY, endZ, show)` reads a window (X: rows, y; Y: columns, x; ends
  exclusive, -1 for the image's end) of every channel and time point.
- Unnamed Zarr axes are guessed (`README.md`, "Opening Zarr"): Zarr v2 in MATLAB's order (y, x, z, c, t),
  but in NumPy's (t, c, z, y, x) when the first chunk size is 1 and the last is not, or, when the two do not
  tell (both 1, or neither), for 4D and 5D arrays in C order; Zarr v3 as (t, z, y, x, c), or (t, c, z, y, x)
  when the last axis is longer than 8. A wrong guess mixes up the axes silently: set the order.
- Saved Zarr arrays are Zarr v2 in MATLAB's order (y, x, z) or (y, x, z, c, t), axis names recorded, chunk
  files (blosc, zstd level 1) in nested folders. Types ImageJ lacks open as 32-bit float (bool as 0 and 1).

### Environment variables and settings

| Name | Effect |
|---|---|
| `pfv.zarrAxisOrder` | ImageJ preference: axis orders for unnamed Zarr arrays, e.g. `yxz, tzyxc`; default `Auto` (guess) |
| `pfv.firstPlane` | ImageJ preference, the window's checkbox: a TIFF, Zarr or folder of 1 GB or more dropped there shows its first plane (file) at once, read behind it (`Opening`); default off |
| `-Dpfv.tiffReadAhead=false` | no reading ahead of large TIFFs (default: on) |
| `-Dpfv.forceVirtual=true` | every image but a folder's opens as a virtual stack |
| `-Dpfv.folderReaders=<n>` | files of a folder, list or drop read at once (default: by size and count; 1: none ahead) |
| `-Dpfv.natives.dir=<folder>` | load the native libraries from there, not from the jar |
| `-Dpfv.requireNatives=true` | tests that cannot load the natives fail instead of skipping; `-Pnative` sets it |
| `-Dnative.build.dir=<folder>` | Maven property: where the CMake build tree goes (default `target/native-build`) |
| `PFV_TIMING` | any value: timing lines of reads and writes on stderr, first four of `WarmUp` |

Java properties in Fiji: `./ImageJ-linux64 -Dpfv.forceVirtual=true -- <options>`.

### Threads and memory

- Native reads and writes use OpenMP: every core, unless `OMP_NUM_THREADS` was set when Fiji started. A TIFF
  read uses about one per MiB at most.
- Opening a folder reads up to 8 files at once (at most half the cores). Of small files it reads more after about 16:
  32 to 64 of up to 1 MB (twice the cores, at most one for 8 files; not on a Mac's disk), 8 to 32 of up to 16 MB (one
  per core), fewer when those read ahead would pass 4 GiB or an eighth of the heap. Each reader's OpenMP count
  is cores ÷ readers, at least 1, whatever `OMP_NUM_THREADS` says (but for a much bigger image among dropped ones).
- A text list's files are read so too (no limit by 8), after the first two, shown in its order; one at a time while
  they are big, once the heap is nearly full, and under ImageJ's global calibration or inverting LUT.
- So are 3 or more TIFFs and Zarrs dropped together (`Dropped`), from the first on; each is shown once read, in the
  order dropped unless one takes long. If the images do not all fit, the first leave the others room as virtual
  stacks (those of a single plane open until the memory is full). A thread each get files over 256 MB or much bigger
  than the others, Zarr groups, and all if the typical file passes 1/32 of the heap, or under a global calibration
  or inverting LUT.
- An image that does not fit in Fiji's memory, or runs out of it while being read, opens as a virtual stack. So does
  a folder of TIFFs or Zarrs of one type (`FolderPlanes`), always with the virtual box. Other folders are cut short,
  with a Log line, and with the box are ImageJ's `VirtualStack`. After a first TIFF of one plane the box describes
  TIFFs too short for several only when shown, and those of another size or type are read through that class.
- A virtual stack reads blocks along the axis its planes are asked for in (z, time, channels shown together),
  keeps the last few: 16 planes each, fewer for large ones or in short memory, at first in folders; whole chunks of
  a folder's Zarrs, up to an eighth of the heap; up to 8 channels together.
- A TIFF's directories are located once, until its file changes.
- To make room for an image the plugin may run a Java collection. With G1 the heap keeps its size meanwhile
  (`MaxHeapFreeRatio` 100): closed images' memory serves the next.
- A save holds a run of planes, not the whole image: about 1 GB (TIFF) to 5 GB (Zarr) beside Fiji's memory,
  for Zarr at least 256 planes (17 GB of 8192 × 4096 16-bit ones). Saving a virtual stack as TIFF reads the next
  run while one is written: 2 GB, or half of it if that is not free.
- Once the window is open, a thread unpacks the natives to a temporary folder (else the first use does), reads
  a tiny TIFF there (`WarmUp`) and readies `FastDrawing`: images (not RGB) opened later, of 131,072 pixels a plane
  or more, are drawn by every core.
- Copies of such images' whole planes (Duplicate) use every core from the 4th in a row and 8 MB on, into arrays made
  ahead: at most a 16th of the heap or 512 MB, dropped after a second or when memory is needed.

### Limits and pitfalls

- RGB images, and images from ImageJ's TIFFs, are saved as ImageJ's own writer saves them (byte for byte;
  `ImageJTiffWriter`, or ImageJ's `FileSaver` under 512 MB), and RGB cannot be saved as Zarr. Complex Zarr arrays do not open.
- Saves write under a temporary name beside the chosen one and rename it when complete, but ImageJ's format
  (above), and Save as Zarr into a folder that is not empty, write in place: a failed save leaves it partly
  overwritten. Both refuse a virtual stack's own sources.
- A native library that does not load raises `UnsatisfiedLinkError`: what was looked for and where.
- An ImageJ stack whose file is shorter than its slices (`images=` in its description) opens the whole ones,
  as ImageJ does, with a Log line; with none it does not open.
- An ImageJ TIFF whose size, type or layout changes while open as a virtual stack: open it again.

## Work on it

### Layout

```text
src/main/java/           the plugin: PRT, PRZ (read), PWT, PWZ (save), DragDropFrame (the window); ij/ extensions
src/main/native/         CMake superbuild: pinned cpp-tiff and cpp-zarr sources, the JNI libraries ParallelReadC, ParallelWriteC
src/main/resources/      plugins.config: the Plugins menu entry
src/test/java/           JUnit 4 tests; their images are made by the tests (TiffFixture, ZarrFixture)
src/test/desktop/        the check in a real Fiji (not in the Maven build)
.github/scripts/         checks of the built natives, and this file's check
```

Generated, never edited: `target/generated-jni-headers` (`javac -h`), the natives in
`target/classes/natives/<platform>` (packaged) and `target/natives/<platform>` (IDE runs).
<!-- check-agents-md: ignore target/generated-jni-headers target/native-build target/classes/natives target/natives.zip natives/ zarr.json ./ImageJ-linux64 .claude/CLAUDE.md CLAUDE.local.md helperfunctions.h .md -->

### Build

Needs JDK 16 or newer (CI uses 21), Maven, CMake 3.18 or newer, a C++ compiler with OpenMP, and network on
the first native build (for the pinned cpp-tiff, cpp-zarr and their dependencies).
Compilers as CI uses them: GCC on Linux; MinGW-w64 GCC 12.2 on Windows (`CMAKE_GENERATOR`:
`MinGW Makefiles`); Homebrew `gcc@13` on macOS (`CC=gcc-13 CXX=g++-13`; Apple clang has no OpenMP).

```sh
mvn -B -ntp package -Pnative     # natives, jar, every test; network on the first run (costs below)
mvn -B -ntp clean package        # Java only: a jar without natives; tests that need them skip
mvn process-classes -Pnative     # natives only, for IDE runs (after mvn clean, run it again)
```

- Costs on 24 cores: first `-Pnative` build 224 s, a repeat 166 to 181 s (nearly all tests), Java-only 47 s;
  largest process 1.6 GB; `target` 200 MB, the Maven repository 70 MB.
- `mvn clean` also deletes the native build tree (`target/native-build`): the next `-Pnative` build fetches and
  builds all again, on every core. Without `clean`, a Java-only `package` reuses staged natives.

### Test

```sh
mvn -B -ntp test -Dtest=PackagingTest     # quick (seconds, no natives): Java 8 class files, menu entry, licenses
mvn -B -ntp package -Pnative              # the suite, as CI runs it
python3 .github/scripts/check_agents_md.py   # this file's check: Python 3.8 or newer, seconds
```

- A pass is `BUILD SUCCESS`; needed with `-Pnative` before a commit. No linter: follow the surrounding code.
- It needs no display (`OpeningWindowTest` skips; tests of stepping skip with one); unset `DISPLAY` remotely
  (an unreachable X server fails tests).
- Without `-Pnative` the tests that need the natives skip (on Linux 108 of 214).
- CI checks the staged natives, zipped: `python3 -m zipfile -c target/natives.zip target/classes/natives`,
  then `python3 .github/scripts/check_natives_zstd.py target/natives.zip` (others: `tests.yml`).

### Tests that CI does not run

| Tests | Need | Run |
|---|---|---|
| the plugin in a real Fiji, by mouse and keyboard and beside ImageJ's images | an unused desktop, Fiji, JDK 11+ | the workflow `desktop.yml`, or `src/test/desktop/run.sh <a fresh copy of Fiji> <jar> - <results> mouse` (groups: `Desk.java`) |
| ImageJ TIFFs over 4 GB (two files of 4.6 GB at a time) | 10 GB in the temporary folder | `mvn -B -ntp package -Pnative -Dpfv.testBigFiles=true` |
| a release's jar (all three systems' natives) | the GitHub release asset or the update site's jar | `python3 .github/scripts/check_macho.py --max-minos 13.0 <jar>`, `python3 .github/scripts/check_natives_zstd.py <jar>` |

### CI

- `.github/workflows/tests.yml`: every push but those of only `.md` files (notices, licenses: run), and by hand. Builds
  the natives, runs the suite on ubuntu-24.04, windows-2025 and macos-15, checks the natives (build paths, zstd,
  OpenMP symbol versions, Mach-O load commands), then tests macOS 15's on macos-26: 45 to 70 minutes.
  It publishes nothing.
- `.github/workflows/agents-md.yml`: every push, Markdown-only ones included, and by hand: this file's check.
- `.github/workflows/desktop.yml`: by hand, before each release: tries the jar in Fiji on Windows (Java 21 and 8),
  macOS 15 and 26, Linux, beside the last release (`LAST` in it); read its summary.

### Conventions

- What the plugin reads and saves (pixels, dimensions, calibration, metadata, files) stays the same unless a
  change means to alter it; the code builds with all compilers above.
- Each JNI source sees only its own library's headers: both have a `helperfunctions.h` with the same include guard.
- The natives name no folder of the build machine.
- JNI calls that start OpenMP threads begin with `pfv::endTeamWithThread()` (`jni_marshal.h`).
- Bumping cpp-tiff or cpp-zarr: `CPP_TIFF_VERSION`, `CPP_ZARR_VERSION` and their `SHA256` pins in
  `src/main/native/CMakeLists.txt`, the zstd version `check_natives_zstd.py` expects (`ZSTD_VERSION`), and
  `licenses/` and `THIRD_PARTY_NOTICES.md`, from both upstreams' at the new tags (without pybind11's).
- Commit messages: one past-tense sentence, what and why. Comments: why.

### Releases

- The version is `<version>` in `pom.xml`; the jar's name and the "Checked against release" line follow it.
- A release is a tag `vX.Y.Z`, the jar with all three systems' natives on the ImageJ update site, and a GitHub
  release with that jar. The release build is not in this repository.

## Never

- Never commit data files, credentials, or a site's host names, paths, user names or dataset names.
- Never raise the class files above Java 8 (`maven.compiler.release` in `pom.xml`): stock Fiji could not load them.
- Never loosen or skip a test, or drop `-Dpfv.requireNatives`, to make a build pass: find the cause.
- Never tag, publish or upload without a maintainer's go for that release; never force-push.
- Never add a `CLAUDE.md`, `.claude/CLAUDE.md`, `CLAUDE.local.md` or `AGENTS.override.md`: tools read them in place
  of this file (except a root `CLAUDE.md` whose first line is `@AGENTS.md`).

<!-- agents-md: template 1; modules: app compute -->
