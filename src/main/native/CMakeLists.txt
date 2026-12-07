cmake_minimum_required(VERSION 3.18)

project(ParallelFijiVisualizerNatives LANGUAGES CXX)

if(NOT CMAKE_BUILD_TYPE)
  set(CMAKE_BUILD_TYPE Release)
endif()
set(CMAKE_CXX_STANDARD 11)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# Only the JNI headers are needed (the shims never link libjvm), so accept
# both a full JDK and a headers-only JAVA_HOME -- e.g. an include/ directory
# rsync'd onto the cluster where no JDK with headers is installed.
find_package(JNI)
if(JNI_FOUND)
  set(PFV_JNI_INCLUDE_DIRS ${JNI_INCLUDE_DIRS})
else()
  set(_java_home "$ENV{JAVA_HOME}")
  if(_java_home AND EXISTS "${_java_home}/include/jni.h")
    set(PFV_JNI_INCLUDE_DIRS "${_java_home}/include")
    foreach(_md linux darwin win32)
      if(EXISTS "${_java_home}/include/${_md}")
        list(APPEND PFV_JNI_INCLUDE_DIRS "${_java_home}/include/${_md}")
      endif()
    endforeach()
    message(STATUS "Using JNI headers from JAVA_HOME: ${_java_home}/include")
  else()
    message(FATAL_ERROR "JNI headers not found. Set JAVA_HOME to a JDK, or to "
      "any directory containing include/jni.h and include/<platform>/jni_md.h.")
  endif()
endif()
find_package(OpenMP REQUIRED)
include(ExternalProject)

# ---------------------------------------------------------------------------
# Configurable paths (the Maven -Pnative profile passes these; the defaults
# match the repository layout so a manual cmake invocation also works).
# ---------------------------------------------------------------------------
get_filename_component(REPO_ROOT "${CMAKE_CURRENT_SOURCE_DIR}/../../.." ABSOLUTE)
set(JNI_HEADERS_DIR "${REPO_ROOT}/target/generated-jni-headers" CACHE PATH
    "Directory containing the javac -h generated JNI headers")
set(NATIVES_OUTPUT_DIR "${REPO_ROOT}/target/classes/natives" CACHE PATH
    "Base directory the libraries are installed into (a platform subdir is appended)")
set(NATIVES_DEV_DIR "${REPO_ROOT}/target/natives" CACHE PATH
    "Secondary staging tree for IDE runs (empty to disable). IDEs wipe
     target/classes on full builds; NativeLibraries falls back to this tree.")
set(EXTRA_RUNTIME_LIBS "" CACHE STRING
    "Optional ;-list of extra runtime library files to bundle (e.g. MinGW DLLs)")
# A release can bundle a libgomp other than the compiler's: one built in a
# neutral place, old enough for every system the release supports, and the
# same one cpp-tiff and cpp-zarr ship. Its hash is required so a stray or
# changed file never goes into a release unnoticed.
set(PFV_LIBGOMP "" CACHE FILEPATH
    "Linux: a libgomp.so.1 to bundle instead of the compiler's (empty: the compiler's)")
set(PFV_LIBGOMP_SHA256 "" CACHE STRING "SHA-256 of PFV_LIBGOMP (required with it)")
if(PFV_LIBGOMP)
  if(WIN32 OR APPLE)
    message(FATAL_ERROR "PFV_LIBGOMP replaces the Linux libgomp.so.1 only")
  endif()
  if(NOT EXISTS "${PFV_LIBGOMP}")
    message(FATAL_ERROR "PFV_LIBGOMP does not exist: ${PFV_LIBGOMP}")
  endif()
  if(NOT PFV_LIBGOMP_SHA256)
    message(FATAL_ERROR "PFV_LIBGOMP needs PFV_LIBGOMP_SHA256")
  endif()
  file(SHA256 "${PFV_LIBGOMP}" _gomp_sha256)
  string(TOLOWER "${PFV_LIBGOMP_SHA256}" _gomp_sha256_want)
  if(NOT _gomp_sha256 STREQUAL _gomp_sha256_want)
    message(FATAL_ERROR "PFV_LIBGOMP ${PFV_LIBGOMP} has SHA-256 ${_gomp_sha256}, "
      "not PFV_LIBGOMP_SHA256 ${_gomp_sha256_want}")
  endif()
endif()

# ---------------------------------------------------------------------------
# Platform id -- must match org.scijava.nativelib.NativeLibraryUtil.Architecture
# (lowercased), because NativeLibraries.java looks libraries up under
# natives/<platform>/ inside the plugin jar.
# ---------------------------------------------------------------------------
if(WIN32)
  set(NATIVES_PLATFORM "windows_64")
elseif(APPLE)
  if(CMAKE_SYSTEM_PROCESSOR MATCHES "arm64|aarch64")
    set(NATIVES_PLATFORM "osx_arm64")
  else()
    set(NATIVES_PLATFORM "osx_64")
  endif()
else()
  if(CMAKE_SYSTEM_PROCESSOR MATCHES "aarch64|arm64")
    set(NATIVES_PLATFORM "linux_arm64")
  else()
    set(NATIVES_PLATFORM "linux_64")
  endif()
endif()
set(STAGE_DIRS "${NATIVES_OUTPUT_DIR}/${NATIVES_PLATFORM}")
if(NATIVES_DEV_DIR)
  list(APPEND STAGE_DIRS "${NATIVES_DEV_DIR}/${NATIVES_PLATFORM}")
endif()
message(STATUS "Native libraries will be staged into: ${STAGE_DIRS}")

# ---------------------------------------------------------------------------
# Upstream libraries: pinned release sources, each built in its own isolated
# CMake invocation (superbuild). Isolation is required, not cosmetic: it
# contains cpp-tiff's FORCE'd cache writes (BUILD_SHARED_LIBS,
# SKIP_INSTALL_ALL, ...), which would leak into this build under
# add_subdirectory/FetchContent. (Up to cpp-zarr 1.8.3 the two projects
# could not share one CMake tree at all: up to 1.8.2 cpp-tiff's stock zlib
# and cpp-zarr's c-blosc2 zlib-ng made targets of the same names
# (zlib/zlibstatic), from 1.8.1 through 1.8.3 both declared zstd with
# FetchContent_Declare(zstd), and through 1.8.3 cpp-zarr FORCE-set cache
# entries such as BUILD_SHARED, BUILD_TESTS and ZSTD_LIBRARY. From 1.8.4
# cpp-zarr fetches its zstd as cppzarr_zstd and leaves those entries alone.)
# ---------------------------------------------------------------------------
set(CPP_TIFF_VERSION v1.8.1)
set(CPP_TIFF_SHA256 97181eaeef6a998d031e8c3e3ed05a388d925667ef5a4544854891191f1b2999)
set(CPP_ZARR_VERSION v1.8.4)
set(CPP_ZARR_SHA256 25f8c9d0af62152e9b1b0de0f3704311074058f2eaabe364ecbc22bd392b2c32)

set(DEPS_PREFIX "${CMAKE_CURRENT_BINARY_DIR}/deps")
set(TIFF_PREFIX "${DEPS_PREFIX}/cpp-tiff")
set(ZARR_PREFIX "${DEPS_PREFIX}/cpp-zarr")

# Forward the toolchain so the sub-builds compile the same way we do.
set(EP_TOOLCHAIN_ARGS -DCMAKE_CXX_COMPILER=${CMAKE_CXX_COMPILER})
foreach(v CMAKE_C_COMPILER CMAKE_OSX_ARCHITECTURES CMAKE_OSX_DEPLOYMENT_TARGET CMAKE_MAKE_PROGRAM)
  if(DEFINED ${v})
    list(APPEND EP_TOOLCHAIN_ARGS "-D${v}=${${v}}")
  endif()
endforeach()

# What ships names no folder of the build machine. __FILE__ (asserts, libtiff's
# and c-blosc2's messages) and debug information name the build tree, so it
# and the repository are mapped to neutral relative names. GCC uses the last
# map that matches, so the build tree, which can lie inside the repository
# (target/native-build), comes last.
set(PFV_PREFIX_MAP_FLAGS "")
foreach(_map "${REPO_ROOT}=pfv" "${CMAKE_CURRENT_BINARY_DIR}=native-build")
  string(REGEX REPLACE "=[^=]*$" "" _map_dir "${_map}")
  # The flags reach the sub-builds as one space-separated string, and GCC
  # splits the map at its first '='
  if(_map_dir MATCHES "[ \t;=]")
    message(STATUS "Not mapping ${_map_dir} out of __FILE__ strings: "
      "its path holds a space, ';' or '='")
  else()
    list(APPEND PFV_PREFIX_MAP_FLAGS "-ffile-prefix-map=${_map}")
  endif()
endforeach()
# Release builds ship no debug information either: the statically linked
# libstdc++ and libgcc bring their own, naming the folders the compiler was
# built in. -S is --strip-debug for GNU ld (ELF and PE) and Apple's ld alike.
string(TOUPPER "${CMAKE_BUILD_TYPE}" _build_type)
if(_build_type MATCHES "^(RELEASE|MINSIZEREL)$")
  set(PFV_STRIP_DEBUG ON)
else()
  set(PFV_STRIP_DEBUG OFF)
endif()
# Added to the flags this build was given, which the sub-builds then get too
# (C is not enabled here, so its flags come from the cache or CFLAGS). cpp-zarr
# and the dependencies append to these; cpp-tiff sets its own CMAKE_CXX_FLAGS,
# but the libtiff it builds is C.
list(JOIN PFV_PREFIX_MAP_FLAGS " " _map_flags)
if(_map_flags)
  if(DEFINED CMAKE_C_FLAGS)
    set(_ep_c_flags "${CMAKE_C_FLAGS}")
  else()
    set(_ep_c_flags "$ENV{CFLAGS}")
  endif()
  string(STRIP "${_ep_c_flags} ${_map_flags}" _ep_c_flags)
  string(STRIP "${CMAKE_CXX_FLAGS} ${_map_flags}" _ep_cxx_flags)
  list(APPEND EP_TOOLCHAIN_ARGS "-DCMAKE_C_FLAGS=${_ep_c_flags}"
                                "-DCMAKE_CXX_FLAGS=${_ep_cxx_flags}")
endif()
if(PFV_STRIP_DEBUG)
  # cpp-tiff and cpp-zarr build shared libraries only, no modules
  string(STRIP "${CMAKE_SHARED_LINKER_FLAGS} -Wl,-S" _ep_shared_flags)
  list(APPEND EP_TOOLCHAIN_ARGS "-DCMAKE_SHARED_LINKER_FLAGS=${_ep_shared_flags}")
endif()

# Upstream artifact locations within each install prefix. On MinGW the DLL is
# a RUNTIME artifact (installed to bin/) and linking uses the import library.
if(WIN32)
  set(CPPTIFF_SHARED "bin/libcppTiff.dll")
  set(CPPTIFF_LINK   "lib/libcppTiff.dll.a")
  set(CPPZARR_SHARED "bin/libcppZarr.dll")
  set(CPPZARR_LINK   "lib/libcppZarr.dll.a")
else()
  set(CPPTIFF_SHARED "lib/libcppTiff${CMAKE_SHARED_LIBRARY_SUFFIX}")
  set(CPPTIFF_LINK   "${CPPTIFF_SHARED}")
  set(CPPZARR_SHARED "lib/libcppZarr${CMAKE_SHARED_LIBRARY_SUFFIX}")
  set(CPPZARR_LINK   "${CPPZARR_SHARED}")
endif()

# Note: -DCMAKE_INSTALL_LIBDIR/-DCMAKE_INSTALL_INCLUDEDIR are load-bearing for
# cpp-tiff: its install() rules reference the variables without including
# GNUInstallDirs, so they must be defined from the outside.
ExternalProject_Add(cpp_tiff
  URL      https://github.com/abcucberkeley/cpp-tiff/archive/refs/tags/${CPP_TIFF_VERSION}.tar.gz
  URL_HASH SHA256=${CPP_TIFF_SHA256}
  PREFIX   ${CMAKE_CURRENT_BINARY_DIR}/cpp-tiff
  CMAKE_ARGS
    -DCMAKE_INSTALL_PREFIX=${TIFF_PREFIX}
    -DCMAKE_BUILD_TYPE=Release
    -DCMAKE_INSTALL_LIBDIR=lib
    -DCMAKE_INSTALL_INCLUDEDIR=include
    ${EP_TOOLCHAIN_ARGS}
  BUILD_BYPRODUCTS
    ${TIFF_PREFIX}/${CPPTIFF_SHARED}
    ${TIFF_PREFIX}/${CPPTIFF_LINK}
)

ExternalProject_Add(cpp_zarr
  URL      https://github.com/abcucberkeley/cpp-zarr/archive/refs/tags/${CPP_ZARR_VERSION}.tar.gz
  URL_HASH SHA256=${CPP_ZARR_SHA256}
  PREFIX   ${CMAKE_CURRENT_BINARY_DIR}/cpp-zarr
  CMAKE_ARGS
    -DCMAKE_INSTALL_PREFIX=${ZARR_PREFIX}
    -DCMAKE_BUILD_TYPE=Release
    -DCMAKE_INSTALL_LIBDIR=lib
    -DCMAKE_INSTALL_INCLUDEDIR=include
    ${EP_TOOLCHAIN_ARGS}
  BUILD_BYPRODUCTS
    ${ZARR_PREFIX}/${CPPZARR_SHARED}
    ${ZARR_PREFIX}/${CPPZARR_LINK}
)

# ---------------------------------------------------------------------------
# The two JNI libraries. Four shims -> two libraries:
#   libParallelReadC : reader_tiff.cpp + reader_zarr.cpp
#   libParallelWriteC: writer_tiff.cpp + writer_zarr.cpp
# ---------------------------------------------------------------------------
add_library(ParallelReadC SHARED reader_tiff.cpp reader_zarr.cpp)
add_library(ParallelWriteC SHARED writer_tiff.cpp writer_zarr.cpp)

# Each source file sees ONLY its own upstream's headers: cpp-tiff and cpp-zarr
# both install a helperfunctions.h with the identical include guard
# (HELPERFUNCTIONS_H), so their include dirs must never appear on the same
# compile line.
set_source_files_properties(reader_tiff.cpp writer_tiff.cpp PROPERTIES
    INCLUDE_DIRECTORIES "${TIFF_PREFIX}/include")
set_source_files_properties(reader_zarr.cpp writer_zarr.cpp PROPERTIES
    INCLUDE_DIRECTORIES "${ZARR_PREFIX}/include")

if(APPLE)
  include(CheckLinkerFlag)
  check_linker_flag(CXX -nodefaultrpaths PFV_NODEFAULTRPATHS)
  # Upstream GCC up to 13 and Apple clang reject the flag but add no run paths
  # of their own, so this is no error
  if(CMAKE_CXX_COMPILER_ID STREQUAL "GNU" AND NOT PFV_NODEFAULTRPATHS)
    message(WARNING "${CMAKE_CXX_COMPILER} rejects -nodefaultrpaths: if it adds "
      "run paths of its own to every link, @loader_path may come twice in "
      "libParallelReadC/libParallelWriteC, which macOS 26 refuses to load")
  endif()
endif()
foreach(t ParallelReadC ParallelWriteC)
  target_include_directories(${t} PRIVATE
      ${PFV_JNI_INCLUDE_DIRS}
      ${JNI_HEADERS_DIR}
      ${CMAKE_CURRENT_SOURCE_DIR})
  target_link_libraries(${t} PRIVATE
      ${TIFF_PREFIX}/${CPPTIFF_LINK}
      ${ZARR_PREFIX}/${CPPZARR_LINK}
      OpenMP::OpenMP_CXX
      -static-libstdc++)
  target_compile_options(${t} PRIVATE ${PFV_PREFIX_MAP_FLAGS})
  if(PFV_STRIP_DEBUG)
    target_link_options(${t} PRIVATE -Wl,-S)
  endif()
  # On Linux, cpp-tiff and cpp-zarr unwind exceptions with the system's
  # libgcc_s (since v1.7.3), so ours do too: a cpp-zarr exception passing
  # through our frames must stay in one unwinder, not continue in a private
  # static copy that may come from another GCC than the system's. macOS and
  # Windows keep the static libgcc, as cpp-tiff and cpp-zarr do there.
  if(APPLE OR WIN32)
    target_link_libraries(${t} PRIVATE -static-libgcc)
  endif()
  add_dependencies(${t} cpp_tiff cpp_zarr)
  if(MINGW)
    # libcppTiff/libcppZarr are built with -static-libgcc, and MinGW DLLs
    # auto-export every global symbol -- including the statically linked
    # unwinder (_Unwind_Resume etc.). Linking their import libs together with
    # our own static libgcc trips "multiple definition"; first-defined wins.
    # Same workaround cpp-zarr itself uses on MinGW.
    target_link_options(${t} PRIVATE -Wl,--allow-multiple-definition)
  endif()
  if(APPLE)
    # libcppTiff/libcppZarr carry @rpath install names; resolve them next to us.
    set_target_properties(${t} PROPERTIES
        BUILD_RPATH "@loader_path" INSTALL_RPATH "@loader_path")
    # Homebrew's GCC 13 driver adds run paths of its own to every link (as
    # far as we know, upstream GCC embeds run paths only from GCC 14): its
    # "darwin_rpaths" spec gives -rpath @loader_path and one -rpath per library
    # folder of the compiler (Homebrew's Cellar), unless -nodefaultrpaths. With
    # ours, @loader_path came twice, and macOS 26's dyld refuses to load a
    # library that has a run path twice ("duplicate LC_RPATH").
    if(PFV_NODEFAULTRPATHS)
      target_link_options(${t} PRIVATE -nodefaultrpaths)
    endif()
  elseif(UNIX)
    set_target_properties(${t} PROPERTIES
        BUILD_RPATH "\$ORIGIN" INSTALL_RPATH "\$ORIGIN")
  endif()
endforeach()

# ---------------------------------------------------------------------------
# Staging: everything the plugin needs at runtime goes into one flat dir per
# destination -- target/classes/natives/<platform> (packaged into the jar) and
# target/natives/<platform> (survives IDE full builds; loader dev fallback).
# ---------------------------------------------------------------------------
foreach(_dest IN LISTS STAGE_DIRS)
  install(TARGETS ParallelReadC ParallelWriteC
          LIBRARY DESTINATION ${_dest}
          RUNTIME DESTINATION ${_dest})
  install(FILES
          ${TIFF_PREFIX}/${CPPTIFF_SHARED}
          ${ZARR_PREFIX}/${CPPZARR_SHARED}
          DESTINATION ${_dest})
endforeach()

# On Linux the four libraries look for each other and the bundled libgomp
# next to themselves and nowhere else. Some compilers add their own lib folder
# to every link (a Spack GCC's specs file has "*link_libgcc_rpath: -rpath
# <prefix>/lib64"), which CMake's install-time rewrite keeps and which would
# load that compiler's libgomp first wherever the folder exists; so the run
# path is set outright once installed.
if(UNIX AND NOT APPLE)
  if(CMAKE_VERSION VERSION_LESS 3.21)
    message(STATUS "CMake ${CMAKE_VERSION} < 3.21: the libraries keep the run "
      "path the linker gave them (\$ORIGIN, plus any the compiler adds)")
  else()
    get_filename_component(_tiff_name "${CPPTIFF_SHARED}" NAME)
    get_filename_component(_zarr_name "${CPPZARR_SHARED}" NAME)
    foreach(_dest IN LISTS STAGE_DIRS)
      foreach(_lib "$<TARGET_FILE_NAME:ParallelReadC>" "$<TARGET_FILE_NAME:ParallelWriteC>"
                   ${_tiff_name} ${_zarr_name})
        install(CODE "file(RPATH_SET FILE \"\$ENV{DESTDIR}${_dest}/${_lib}\" NEW_RPATH \"\\\$ORIGIN\")")
      endforeach()
    endforeach()
  endif()
endif()

# Bundle the OpenMP runtime when the compiler can point us at it, so systems
# without a GCC runtime still work (the upstream libs link it dynamically and
# find the bundled copy through their $ORIGIN run path / Windows preload).
if(WIN32)
  set(_runtime_names libgomp-1.dll libwinpthread-1.dll libgcc_s_seh-1.dll)
elseif(APPLE)
  # GCC's libgomp has an absolute install name, which the libraries linked
  # against it record; they are pointed at the bundled copy once installed
  # (below).
  set(_runtime_names libgomp.1.dylib)
else()
  set(_runtime_names libgomp.so.1)
endif()
foreach(_rt ${_runtime_names})
  if(_rt STREQUAL "libgomp.so.1" AND PFV_LIBGOMP)
    get_filename_component(_rt_path "${PFV_LIBGOMP}" ABSOLUTE)
  else()
    execute_process(COMMAND ${CMAKE_CXX_COMPILER} -print-file-name=${_rt}
                    OUTPUT_VARIABLE _rt_path OUTPUT_STRIP_TRAILING_WHITESPACE
                    ERROR_QUIET)
  endif()
  if(NOT (_rt_path AND IS_ABSOLUTE "${_rt_path}" AND EXISTS "${_rt_path}"))
    # MinGW keeps its runtime DLLs next to the compiler itself, where
    # -print-file-name does not look.
    get_filename_component(_cc_dir "${CMAKE_CXX_COMPILER}" DIRECTORY)
    if(EXISTS "${_cc_dir}/${_rt}")
      set(_rt_path "${_cc_dir}/${_rt}")
    endif()
  endif()
  if(_rt_path AND IS_ABSOLUTE "${_rt_path}" AND EXISTS "${_rt_path}")
    get_filename_component(_rt_real "${_rt_path}" REALPATH)
    message(STATUS "Bundling runtime library ${_rt} (${_rt_real})")
    foreach(_dest IN LISTS STAGE_DIRS)
      install(FILES ${_rt_real} DESTINATION ${_dest} RENAME ${_rt})
    endforeach()
    if(APPLE AND _rt STREQUAL "libgomp.1.dylib")
      execute_process(COMMAND otool -D "${_rt_real}"
                      OUTPUT_VARIABLE _gomp_id OUTPUT_STRIP_TRAILING_WHITESPACE
                      RESULT_VARIABLE _otool_result)
      # otool -D prints "<file>:" and then the install name
      string(REGEX REPLACE "^[^\n]*\n" "" _gomp_id "${_gomp_id}")
      if(_otool_result OR NOT _gomp_id)
        message(FATAL_ERROR "Cannot read the install name of ${_rt_real}")
      endif()
    endif()
  else()
    message(STATUS "Runtime library ${_rt} not found via compiler; not bundling")
  endif()
endforeach()
if(EXTRA_RUNTIME_LIBS)
  foreach(_dest IN LISTS STAGE_DIRS)
    install(FILES ${EXTRA_RUNTIME_LIBS} DESTINATION ${_dest})
  endforeach()
endif()

# On macOS the four libraries load the bundled libgomp next to them, not the
# compiler's (absent on users' Macs): its absolute install name is changed to
# @loader_path/libgomp.1.dylib in the installed copies. Arm64 macOS loads no
# library without a valid signature. Apple's current install_name_tool signs a
# linker-signed file again itself, but the one found first may not be Apple's
# (the release Mac puts MacPorts first on PATH), so each is signed again here
# (ad hoc).
if(APPLE AND _gomp_id AND NOT _gomp_id MATCHES "^@")
  get_filename_component(_tiff_name "${CPPTIFF_SHARED}" NAME)
  get_filename_component(_zarr_name "${CPPZARR_SHARED}" NAME)
  foreach(_dest IN LISTS STAGE_DIRS)
    foreach(_lib "$<TARGET_FILE_NAME:ParallelReadC>" "$<TARGET_FILE_NAME:ParallelWriteC>"
                 ${_tiff_name} ${_zarr_name})
      install(CODE "
        set(_f \"\$ENV{DESTDIR}${_dest}/${_lib}\")
        execute_process(COMMAND install_name_tool -change \"${_gomp_id}\" @loader_path/libgomp.1.dylib \"\${_f}\"
                        RESULT_VARIABLE _r)
        if(_r)
          message(FATAL_ERROR \"install_name_tool failed on \${_f}\")
        endif()
        execute_process(COMMAND codesign -f -s - \"\${_f}\" RESULT_VARIABLE _r)
        if(_r)
          message(FATAL_ERROR \"codesign failed on \${_f}\")
        endif()")
    endforeach()
  endforeach()
endif()
