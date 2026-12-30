# Third-party notices

Parallel Fiji Visualizer is BSD 3-Clause (`LICENSE`). Its jar also holds native libraries, under
`natives/<platform>/` (`linux_64`, `osx_arm64`, `windows_64`), which contain or are the works below. Each one's
license is kept, as its authors distribute it, in the file named under `licenses/`. In the jar, `LICENSE`, this file
and `licenses/` are in `META-INF/`.

The texts and the facts about cpp-tiff's and cpp-zarr's parts are those of cpp-tiff 1.9.0 and cpp-zarr 1.9.0, the
versions `src/main/native/CMakeLists.txt` pins. What is said of the compilers is true of the released jar. A jar built
from a clone holds one system's libraries, or none, and the runtime libraries of the compiler that built it.

## The native libraries

| Library | Files | What it is |
|---|---|---|
| cppTiff | `libcppTiff.so`, `libcppTiff.dylib`, `libcppTiff.dll` | cpp-tiff 1.9.0, with libtiff, zlib, libdeflate and Zstandard inside |
| cppZarr | `libcppZarr.so`, `libcppZarr.dylib`, `libcppZarr.dll` | cpp-zarr 1.9.0, with c-blosc, c-blosc2, Zstandard, zlib-ng, nlohmann/json and (not on Windows) libuuid inside |
| ParallelReadC, ParallelWriteC | `libParallelReadC.*`, `libParallelWriteC.*` | this plugin's own code (`src/main/native/`) |
| libgomp | `libgomp.so.1`, `libgomp.1.dylib`, `libgomp-1.dll` | GCC's OpenMP runtime |
| libgcc | `libgcc_s_seh-1.dll` | GCC's support library (Windows only) |
| winpthreads | `libwinpthread-1.dll` | mingw-w64's POSIX threads library (Windows only) |

Parts of GCC's runtime libraries, and on Windows of the mingw-w64 runtime, are also inside cppTiff, cppZarr,
ParallelReadC and ParallelWriteC (see below).

## The components

| Component | Version | License (SPDX) | In | License file(s) |
|---|---|---|---|---|
| cpp-tiff | 1.9.0 | BSD-3-Clause | cppTiff | `LICENSE` (the same text) |
| cpp-zarr | 1.9.0 | BSD-3-Clause | cppZarr | `LICENSE` (the same text) |
| libtiff | 4.7.1 | libtiff (its `tif_lzw.c` also carries the University of California's notice, in the same file) | cppTiff | `licenses/libtiff-4.7.1/LICENSE.md` |
| zlib | 1.3.1 | Zlib | cppTiff | `licenses/zlib-1.3.1/LICENSE` |
| libdeflate | 1.25 | MIT | cppTiff | `licenses/libdeflate-1.25/COPYING` |
| Zstandard (zstd) | 1.6.0 | BSD-3-Clause (of its BSD-3-Clause OR GPL-2.0-only) | cppTiff, cppZarr | `licenses/zstd-1.6.0/LICENSE` |
| divsufsort (libdivsufsort-lite), in Zstandard's dictionary builder | as in zstd 1.6.0 | MIT | cppZarr | `licenses/zstd-1.6.0/divsufsort.c-header.txt` |
| c-blosc | 1.21.6 | BSD-3-Clause | cppZarr | `licenses/c-blosc-1.21.6/LICENSE.txt` |
| c-blosc2 | 2.23.1 | BSD-3-Clause | cppZarr | `licenses/c-blosc2-2.23.1/LICENSE.txt` |
| LZ4, in c-blosc2 | 1.10.0 | BSD-2-Clause | cppZarr | `licenses/c-blosc2-2.23.1/LICENSES/LZ4.txt` |
| BloscLZ (from FastLZ), in c-blosc2 | as in c-blosc2 2.23.1 | MIT | cppZarr | `licenses/c-blosc2-2.23.1/LICENSES/FASTLZ.txt` |
| bitshuffle, in c-blosc and c-blosc2 | as in each | MIT | cppZarr | `licenses/c-blosc-1.21.6/LICENSES/BITSHUFFLE.txt`, `licenses/c-blosc2-2.23.1/LICENSES/BITSHUFFLE.txt` |
| zfp, in c-blosc2's plugins | 0.5.5 | BSD-3-Clause | cppZarr | `licenses/zfp-0.5.5/LICENSE` |
| xxHash, in c-blosc2's plugins | 0.8.2 | BSD-2-Clause | cppZarr | `licenses/xxHash-0.8.2/LICENSE` |
| POSIX threads for Windows (Andrzej K. Haczewski), in c-blosc and c-blosc2 | as in each | MIT | cppZarr (Windows) | `licenses/c-blosc-1.21.6/win32-pthread.c-header.txt` |
| zlib-ng | 2.0.7 | Zlib | cppZarr | `licenses/zlib-ng-2.0.7/LICENSE.md` |
| nlohmann/json | 3.12.0 | MIT | cppZarr | `licenses/nlohmann_json-3.12.0/LICENSE.MIT` |
| libuuid (of util-linux) | 1.0.3 | BSD-3-Clause | cppZarr (Linux, macOS) | `licenses/libuuid-1.0.3/COPYING`, `licenses/libuuid-1.0.3/gen_uuid.c-header.txt` |
| GCC runtime libraries (libgomp, libgcc, libstdc++) | see below | GPL-3.0-or-later WITH GCC-exception-3.1 | see below | `licenses/gcc-runtime/COPYING3`, `licenses/gcc-runtime/COPYING.RUNTIME` |
| mingw-w64 winpthreads | mingw-w64 v10 | MIT AND BSD-3-Clause | winpthreads | `licenses/mingw-w64-winpthreads/COPYING` |
| mingw-w64 runtime | mingw-w64 v10 | ZPL-2.1, with parts under other permissive licenses (see the file) | every Windows library | `licenses/mingw-w64-runtime/COPYING.MinGW-w64-runtime.txt` |

The folders `licenses/c-blosc-1.21.6/LICENSES/` and `licenses/c-blosc2-2.23.1/LICENSES/` are kept whole, as cpp-zarr
keeps them: they also hold texts for code that is not in the library (Snappy, `STDINT.txt`, c-blosc's own LZ4 and
zlib copies).

In the plugin's own Java code, `ij.plugin.ParallelFolderOpener` and `ij.ParallelVirtualStack` began as ImageJ's
FolderOpener and VirtualStack (https://imagej.net/ij/, public domain).

## Sources

- cpp-tiff: https://github.com/abcucberkeley/cpp-tiff/archive/refs/tags/v1.9.0.tar.gz
- cpp-zarr: https://github.com/abcucberkeley/cpp-zarr/archive/refs/tags/v1.9.0.tar.gz
- libtiff: https://download.osgeo.org/libtiff/tiff-4.7.1.tar.gz
- zlib: https://github.com/madler/zlib/releases/download/v1.3.1/zlib-1.3.1.tar.gz
- libdeflate: https://github.com/ebiggers/libdeflate/releases/download/v1.25/libdeflate-1.25.tar.gz
- Zstandard, with divsufsort: https://github.com/meta/zstd/releases/download/v1.6.0/zstd-1.6.0.tar.gz
- c-blosc: https://github.com/Blosc/c-blosc/archive/refs/tags/v1.21.6.tar.gz
- c-blosc2, with LZ4, BloscLZ, bitshuffle, zfp, xxHash and zlib-ng (`internal-complibs/zlib-ng-2.0.7/`):
  https://github.com/Blosc/c-blosc2/archive/refs/tags/v2.23.1.tar.gz
- nlohmann/json: https://github.com/nlohmann/json/archive/refs/tags/v3.12.0.tar.gz
- libuuid: `dependencies/libuuid-1.0.3.tar.gz` in cpp-zarr's sources
- the GCC runtime libraries and mingw-w64: below

## GCC runtime libraries

libgomp, libgcc and libstdc++, under the GNU General Public License, version 3, with the GCC Runtime Library
Exception, version 3.1, which allows programs compiled with GCC and linked with these libraries to be distributed
under licenses of their own. GCC's sources are at https://gcc.gnu.org and https://ftp.gnu.org/gnu/gcc/.

- **Linux** (`linux_64`): cppTiff, cppZarr, ParallelReadC and ParallelWriteC link libstdc++ statically, from GCC
  13.2.0 (https://ftp.gnu.org/gnu/gcc/gcc-13.2.0/), and use the system's `libgcc_s.so.1`. `libgomp.so.1` is AlmaLinux
  8's, unchanged, from its package libgomp-8.5.0-28.el8_10.alma.1 (sources:
  https://repo.almalinux.org/vault/8/BaseOS/Source/Packages/gcc-8.5.0-28.el8_10.alma.1.src.rpm).
- **macOS** (`osx_arm64`): the four libraries link libstdc++ and libgcc statically, from Homebrew's gcc@13, GCC 13.3.0
  (built from https://ftp.gnu.org/gnu/gcc/gcc-13.3.0/ with Homebrew's patch, named in its formula of then:
  https://github.com/Homebrew/homebrew-core/blob/6a22b23a09/Formula/g/gcc@13.rb); `libgomp.1.dylib` is from the same.
- **Windows** (`windows_64`): the four libraries link parts of libstdc++ and libgcc statically, from MinGW-builds GCC
  12.2.0 (x86_64, posix threads, seh, ucrt, release 12.2.0-rt_v10-rev2,
  https://github.com/niXman/mingw-builds-binaries; GCC's own sources are at
  https://ftp.gnu.org/gnu/gcc/gcc-12.2.0/, MinGW-builds' patches for them at https://github.com/niXman/mingw-builds);
  `libgomp-1.dll` and `libgcc_s_seh-1.dll` are from the same.

## mingw-w64

Source: https://sourceforge.net/projects/mingw-w64/files/mingw-w64/mingw-w64-release/ (mingw-w64 v10, as built by
MinGW-builds 12.2.0-rt_v10-rev2)

- **winpthreads**: the POSIX threads library of the Windows toolchain, which GCC's runtime libraries use, as
  `libwinpthread-1.dll`.
- **runtime**: the C runtime startup code and import libraries of the Windows toolchain, linked statically into every
  Windows library. Some of its parts require their notices in binary distributions; the file lists them.
