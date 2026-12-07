#!/usr/bin/env python3
# Checks that every Mach-O file the plugin ships for macOS loads there. Every member under a natives/osx* folder of
# the inputs that is a Mach-O file (by its magic, whatever its name) is checked, and a .dylib there that is none fails:
#   M1: it is for arm64 only (a universal file is fine if arm64 is its only architecture).
#   M2: no run path (LC_RPATH) comes twice. macOS 26's dyld refuses such a file ("duplicate LC_RPATH '@loader_path'"),
#       and every release from 1.4.1 to 1.6.2 shipped libParallelReadC and libParallelWriteC so: GCC 13's Darwin
#       driver adds -rpath @loader_path to every link, besides the one CMake gives.
#   M3: every library it loads (LC_LOAD_DYLIB and the weak, re-exported, lazy and upward forms) is named
#       @rpath/..., @loader_path/..., /usr/lib/... or /System/...: anything else (a compiler's absolute
#       /opt/homebrew/... libgomp) is absent on users' Macs.
#   M4: the oldest macOS it runs on (LC_BUILD_VERSION's minos, or LC_VERSION_MIN_MACOSX) is no newer than 13.0, the
#       oldest the README promises (--max-minos), and is stated.
#   M5: it has a code signature (LC_CODE_SIGNATURE, pointing at an embedded signature inside the file): arm64 macOS
#       loads no unsigned library. Whether the signature is valid is left to codesign -v on a Mac.
# usage: check_macho.py [--max-minos X.Y] <folder, .zip or .jar> ...
# exit: 0 if every rule holds, 1 on a finding, 2 on bad input (or no Mach-O file under natives/osx*)
import argparse
import collections
import os
import re
import struct
import sys
import zipfile

ARCH = "arm64"
LOAD_PREFIXES = ("@rpath/", "@loader_path/", "/usr/lib/", "/System/")
CPU_TYPES = {7: "i386", 0x01000007: "x86_64", 12: "arm", 0x0100000c: "arm64", 0x0200000c: "arm64_32",
             18: "ppc", 0x01000012: "ppc64"}
LC_REQ_DYLD = 0x80000000
LC_LOAD_DYLIB, LC_LOAD_WEAK_DYLIB, LC_REEXPORT_DYLIB = 0xc, 0x18 | LC_REQ_DYLD, 0x1f | LC_REQ_DYLD
LC_LAZY_LOAD_DYLIB, LC_LOAD_UPWARD_DYLIB = 0x20, 0x23 | LC_REQ_DYLD
LOADS = (LC_LOAD_DYLIB, LC_LOAD_WEAK_DYLIB, LC_REEXPORT_DYLIB, LC_LAZY_LOAD_DYLIB, LC_LOAD_UPWARD_DYLIB)
LC_RPATH = 0x1c | LC_REQ_DYLD
LC_CODE_SIGNATURE = 0x1d
LC_VERSION_MIN_MACOSX = 0x24
LC_BUILD_VERSION = 0x32
PLATFORM_MACOS = 1
CSMAGIC_EMBEDDED_SIGNATURE = 0xfade0cc0
# A member under natives/osx*/ (zip names use /, folders the system's separator)
_OSX = re.compile(r"(?:^|[\\/!])natives[\\/]osx[^\\/]*[\\/]")


class BadInput(Exception):
    pass


def members(path):
    """Yield (name, data) of every file in a folder (recursively) or in a .zip or .jar."""
    if os.path.isdir(path):
        for root, dirs, files in os.walk(path):
            dirs.sort()
            for f in sorted(files):
                full = os.path.join(root, f)
                if os.path.isfile(full):
                    with open(full, "rb") as fh:
                        yield full, fh.read()
    elif os.path.isfile(path) and path.lower().endswith((".zip", ".jar")):
        try:
            with zipfile.ZipFile(path) as z:
                for info in z.infolist():
                    if not info.is_dir():
                        yield "%s!%s" % (path, info.filename), z.read(info)
        except (zipfile.BadZipFile, OSError) as ex:
            raise BadInput("%s: cannot read: %s" % (path, ex))
    else:
        raise BadInput("%s: not a folder, .zip or .jar" % path)


def version(v):
    """X.Y.Z, nibbles xxxx.yy.zz, as (X, Y, Z)."""
    return (v >> 16, (v >> 8) & 0xff, v & 0xff)


def show(v):
    return "%d.%d" % v[:2] + (".%d" % v[2] if v[2] else "")


def slices(data):
    """[(architecture, offset, size)] of a thin or universal Mach-O file, or None if it is none. A universal file's
    magic is shared with Java class files, whose next word (their version) is 45 or more."""
    magic = data[:4]
    if magic in (b"\xcf\xfa\xed\xfe", b"\xce\xfa\xed\xfe"):
        cpu = struct.unpack_from("<i", data, 4)[0] & 0xffffffff
        return [(CPU_TYPES.get(cpu, "cpu 0x%x" % cpu), 0, len(data))]
    if magic in (b"\xfe\xed\xfa\xcf", b"\xfe\xed\xfa\xce"):
        cpu = struct.unpack_from(">I", data, 4)[0]
        return [(CPU_TYPES.get(cpu, "cpu 0x%x" % cpu) + " (big-endian)", 0, len(data))]
    if magic in (b"\xca\xfe\xba\xbe", b"\xca\xfe\xba\xbf") and len(data) >= 8:
        n = struct.unpack_from(">I", data, 4)[0]
        if magic == b"\xca\xfe\xba\xbe" and n >= 45:
            return None
        out = []
        for i in range(n):
            if magic == b"\xca\xfe\xba\xbe":
                cpu, _, off, size, _ = struct.unpack_from(">IIIII", data, 8 + 20 * i)
            else:
                cpu, _, off, size, _, _ = struct.unpack_from(">IIQQII", data, 8 + 32 * i)
            out.append((CPU_TYPES.get(cpu, "cpu 0x%x" % cpu), off, size))
        return out
    return None


def load_commands(data):
    """(command, its bytes) of a thin little-endian Mach-O file."""
    is64 = data[:4] == b"\xcf\xfa\xed\xfe"
    ncmds, sizeofcmds = struct.unpack_from("<II", data, 16)
    off = 32 if is64 else 28
    end = off + sizeofcmds
    for _ in range(ncmds):
        cmd, size = struct.unpack_from("<II", data, off)
        if size < 8 or off + size > end:
            raise ValueError("load command 0x%x at %d runs past the load commands" % (cmd, off))
        yield cmd, data[off:off + size]
        off += size


def lc_string(lc):
    """The string a load command holds at the offset in its third word."""
    at = struct.unpack_from("<I", lc, 8)[0]
    return lc[at:].split(b"\0")[0].decode("utf-8", "replace")


def check_slice(data, max_minos):
    """(summary, [findings]) of one thin Mach-O file."""
    why = []
    if data[:4] not in (b"\xcf\xfa\xed\xfe", b"\xce\xfa\xed\xfe"):
        return "big-endian", ["a big-endian Mach-O file"]
    rpaths, loads, minos, signature = [], [], None, None
    for cmd, lc in load_commands(data):
        if cmd == LC_RPATH:
            rpaths.append(lc_string(lc))
        elif cmd in LOADS:
            loads.append(lc_string(lc))
        elif cmd == LC_BUILD_VERSION:
            platform, v = struct.unpack_from("<II", lc, 8)
            if platform != PLATFORM_MACOS:
                why.append("built for platform %d, not macOS" % platform)
            minos = version(v)
        elif cmd == LC_VERSION_MIN_MACOSX and minos is None:
            minos = version(struct.unpack_from("<I", lc, 8)[0])
        elif cmd == LC_CODE_SIGNATURE:
            signature = struct.unpack_from("<II", lc, 8)
    for p, n in sorted(collections.Counter(rpaths).items()):
        if n > 1:
            why.append("LC_RPATH %s %d times" % (p, n))
    for name in loads:
        if not name.startswith(LOAD_PREFIXES):
            why.append("loads %s" % name)
    if minos is None:
        why.append("no minimum macOS version (LC_BUILD_VERSION or LC_VERSION_MIN_MACOSX)")
    elif minos > max_minos:
        why.append("minos %s, newer than %s" % (show(minos), show(max_minos)))
    if signature is None:
        why.append("no LC_CODE_SIGNATURE")
    else:
        off, size = signature
        if size < 12 or off + size > len(data) or struct.unpack_from(">I", data, off)[0] != CSMAGIC_EMBEDDED_SIGNATURE:
            why.append("LC_CODE_SIGNATURE points at no embedded signature")
    summary = "minos %s, %d loads, rpaths [%s], %s" % (
        show(minos) if minos else "none", len(loads), ", ".join(rpaths),
        "signed" if signature else "unsigned")
    return summary, why


def check(name, data, max_minos):
    """Print the file's lines; return its number of findings."""
    parts = slices(data)
    if parts is None:
        print("FAIL %s: not a Mach-O file" % name)
        return 1
    why, summaries = [], []
    archs = [a for a, _, _ in parts]
    if archs != [ARCH]:
        why.append("architectures %s, not %s only" % (", ".join(archs), ARCH))
    for arch, off, size in parts:
        try:
            summary, found = check_slice(data[off:off + size], max_minos)
        except (ValueError, struct.error, IndexError) as ex:
            summary, found = "unreadable", ["cannot read its load commands: %s" % ex]
        prefix = "%s: " % arch if len(parts) > 1 else ""
        summaries.append(prefix + summary)
        why.extend(prefix + w for w in found)
    for w in why:
        print("FAIL %s: %s" % (name, w))
    if not why:
        print("ok %s: %s, %s" % (name, ", ".join(archs), "; ".join(summaries)))
    return len(why)


def main(argv):
    parser = argparse.ArgumentParser(description="Checks the Mach-O files under natives/osx*.")
    parser.add_argument("--max-minos", default="13.0", metavar="X.Y",
                        help="the newest minimum macOS version allowed (default 13.0)")
    parser.add_argument("inputs", nargs="+", metavar="<folder, .zip or .jar>")
    args = parser.parse_args(argv)
    m = re.match(r"^(\d+)\.(\d+)(?:\.(\d+))?$", args.max_minos)
    if not m:
        parser.error("--max-minos: not X.Y or X.Y.Z: %s" % args.max_minos)
    max_minos = tuple(int(g or 0) for g in m.groups())
    findings, files = 0, 0
    try:
        for path in args.inputs:
            for name, data in members(path):
                if not _OSX.search(name.replace("\\", "/")):
                    continue
                if slices(data) is None and not name.lower().endswith(".dylib"):
                    continue
                files += 1
                findings += check(name, data, max_minos)
    except BadInput as ex:
        print(ex, file=sys.stderr)
        return 2
    if files == 0:
        print("no Mach-O files under natives/osx* in the input", file=sys.stderr)
        return 2
    print("%s: %d Mach-O files, %d findings" % ("FAIL" if findings else "ok", files, findings))
    return 1 if findings else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
