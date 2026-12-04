#!/usr/bin/env python3
# Checks that the natives carry exactly one zstd in each of cpp-tiff's and cpp-zarr's libraries, of the version the
# pins bring, and no other copy. It follows the idea of cpp-zarr's checker
# (https://github.com/abcucberkeley/cpp-zarr/blob/main/.github/scripts/check_zstd.py), which cannot be used as is:
# it fails any library with undefined ZSTD_trace_* references, and libcppTiff.so has four weak ones by design.
# Every member of the inputs that is an ELF, Mach-O or PE file (by its magic, whatever its name) is checked. Holders
# are the files whose base name starts with libcppTiff. or libcppZarr.; each links its own zstd.
#   Z1: each holder holds the version text 1.6.0. A version text is \d{1,3}.\d{1,3}.\d{1,3} followed by NUL and
#       not preceded by a printable character.
#   Z2: each holder defines ZSTD_decompressStream exactly once, and holds zstd's error text "Unknown frame
#       descriptor". The definitions are counted in the file's full symbol table, local symbols included (nm without
#       -D: the release builds' -Wl,-S strips only debug information), so that a second copy of zstd shows; a
#       linker merges identical strings, so the error text shows only that some zstd is there. ELF and Mach-O: nm
#       (or llvm-nm), each architecture of a universal Mach-O on its own; PE: nm on the COFF symbol table MinGW
#       keeps, or else the export table (read here), which shows only the copy that is exported. Where no tool on
#       the machine knows a Mach-O or PE file's format (binutils' nm reads no Mach-O), or a Mach-O holder or a file
#       that is no holder has no symbol table (as the bundled libgomp.so.1), its symbols are "not checked": that
#       does not fail, but the summary counts the holders left so, and --require-symbols fails them. A holder whose
#       symbols a tool that knows its format fails to read (a damaged file) fails, as an ELF holder without a
#       symbol table does.
#   Z3: no holder holds a version text of zstd's release form, 0 or 1, a one-digit minor, then a release (every zstd
#       from 0.1.0 to 1.6.0 has it), other than 1.6.0, except 1.3.1: that is zlib 1.3.1's ZLIB_VERSION, which
#       cpp-tiff's libtiff compiles against (and, until cpp-zarr 1.8.2, c-blosc and cpp-zarr did; they now compile
#       against c-blosc2's zlib-ng, whose 1.2.11.zlib-ng is not of that form) (a zstd 1.3.1 would also fail Z1 or,
#       beside 1.6.0, Z2). The holders' other version texts are not of that form: 1.10.0 is LZ4's, 1.21.6
#       c-blosc's, 2.23.1 c-blosc2's, 2.0.7 zlib-ng's (from c-blosc2's sources), 2.5.1 and 2.5.3 BloscLZ's (in
#       c-blosc and c-blosc2).
#   Z4: no file that is not a holder holds that error text, or defines ZSTD_decompressStream.
#   Z5: no ELF file exports (nm -D --defined-only) a symbol starting ZSTD, ZDICT, HUF_ or FSE_. Mach-O and PE
#       holders export zstd by design, so their exports are not checked.
# Undefined ZSTD_trace_* references in ELF holders are counted for information only.
# Every platform (ELF, Mach-O, PE) present must have both holders.
# usage: check_natives_zstd.py [--require-symbols] <folder, .zip or .jar> ...
# exit: 0 if every rule holds, 1 on a finding, 2 on bad input (or no nm when an ELF file is checked)
import argparse
import os
import re
import shutil
import struct
import subprocess
import sys
import tempfile
import zipfile

ZSTD_VERSION = b"1.6.0"
ERROR_TEXT = b"Unknown frame descriptor"
ENTRY = "ZSTD_decompressStream"
HOLDERS = ("libcppTiff.", "libcppZarr.")
EXPORT_PREFIXES = ("ZSTD", "ZDICT", "HUF_", "FSE_")
# Version texts of zstd's form that belong to another library (Z3)
NOT_ZSTD = {b"1.3.1": "zlib"}
NM_TOOLS = ("nm", "llvm-nm")
_VERSION_TEXT = re.compile(rb"(?<![\x20-\x7e])(\d{1,3}\.\d{1,3}\.\d{1,3})\x00")
_ZSTD_FORM = re.compile(rb"^[01]\.\d\.\d+$")
_ARCH = re.compile(r"\(for architecture ([^)]+)\):$")
# What binutils' nm (in either case, by version) and llvm-nm say of a file whose format they do not know (rather
# than one they cannot read)
_UNKNOWN_FORMAT = ("file format not recognized", "not recognized as a valid object file")


class BadInput(Exception):
    pass


def kind(data):
    """'ELF', 'Mach-O' or 'PE' by the magic, or None."""
    if data[:4] == b"\x7fELF":
        return "ELF"
    if data[:4] in (b"\xfe\xed\xfa\xce", b"\xfe\xed\xfa\xcf", b"\xce\xfa\xed\xfe", b"\xcf\xfa\xed\xfe"):
        return "Mach-O"
    # A universal Mach-O shares its magic with Java class files; its next word is an architecture count, where a
    # class file has its version (45 or more). A 64-bit universal one (offsets of 64 bits) has a magic of its own.
    if data[:4] == b"\xca\xfe\xba\xbe" and len(data) >= 8 and struct.unpack(">I", data[4:8])[0] < 45:
        return "Mach-O"
    if data[:4] == b"\xca\xfe\xba\xbf":
        return "Mach-O"
    if data[:2] == b"MZ" and len(data) >= 64:
        pe = struct.unpack_from("<I", data, 0x3c)[0]
        if data[pe:pe + 4] == b"PE\0\0":
            return "PE"
    return None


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


def run_nm(data, args):
    """('ok', tool, its listing) from the first of NM_TOOLS on this machine that reads the file with args;
    ('failed', tool, its error) when none reads it and one that knows its format failed on it; ('none', None, why)
    when none is installed or none knows its format."""
    tools = [shutil.which(t) for t in NM_TOOLS if shutil.which(t)]
    if not tools:
        return "none", None, "no nm installed"
    failed = None
    fd, tmp = tempfile.mkstemp(suffix=".bin")
    try:
        with os.fdopen(fd, "wb") as fh:
            fh.write(data)
        for t in tools:
            r = subprocess.run([t] + args + [tmp], stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                               universal_newlines=True)
            if r.returncode == 0:
                return "ok", os.path.basename(t), r.stdout
            error = " ".join(r.stderr.replace(tmp, "<file>").split()) or "exit %d" % r.returncode
            if failed is None and not any(m in error.lower() for m in _UNKNOWN_FORMAT):
                failed = (os.path.basename(t), error)
    finally:
        os.remove(tmp)
    if failed:
        return "failed", failed[0], failed[1]
    return "none", None, "no tool here knows its format"


def dynamic_symbols(data, flag):
    """Dynamic symbol names of an ELF file that nm lists with the flag (--defined-only or --undefined-only)."""
    if not any(shutil.which(t) for t in NM_TOOLS):
        raise BadInput("nm not found; it is needed for ELF files")
    status, tool, out = run_nm(data, ["-D", flag])
    if status != "ok":
        raise BadInput("nm cannot read an ELF file's dynamic symbols: %s" % out)
    return [line.split()[-1] for line in out.splitlines() if line.split()]


def definitions(listing, k):
    """{architecture ('' for a file of one): definitions of ENTRY} in nm's listing of a full symbol table; None
    when it lists no symbol (the file has no symbol table)."""
    counts, arch, symbols = {}, "", 0
    for line in listing.splitlines():
        m = _ARCH.search(line)
        if m:
            arch = m.group(1)
            counts.setdefault(arch, 0)
            continue
        parts = line.split()
        # (address, type, name): undefined symbols have no address
        if len(parts) != 3 or len(parts[1]) != 1:
            continue
        symbols += 1
        name = parts[2].split("@")[0]
        if k == "Mach-O" and name.startswith("_"):
            name = name[1:]
        counts[arch] = counts.get(arch, 0) + (name == ENTRY and parts[1] not in "Uu")
    return counts if symbols else None


def pe_exports(data):
    """The names a PE file's export table lists; ValueError or struct.error when it cannot be read."""
    pe = struct.unpack_from("<I", data, 0x3c)[0]
    nsections, optsize = struct.unpack_from("<H", data, pe + 6)[0], struct.unpack_from("<H", data, pe + 20)[0]
    opt = pe + 24
    magic = struct.unpack_from("<H", data, opt)[0]
    if magic not in (0x10b, 0x20b):
        raise ValueError("unknown optional header 0x%x" % magic)
    dirs = opt + (112 if magic == 0x20b else 96)
    if struct.unpack_from("<I", data, dirs - 4)[0] < 1:
        return []
    rva = struct.unpack_from("<I", data, dirs)[0]
    if rva == 0:
        return []
    sections = []
    for i in range(nsections):
        vsize, vaddr, rawsize, rawptr = struct.unpack_from("<IIII", data, opt + optsize + 40 * i + 8)
        sections.append((vaddr, max(vsize, rawsize), rawptr))

    def offset(r):
        for vaddr, size, rawptr in sections:
            if vaddr <= r < vaddr + size:
                return rawptr + r - vaddr
        raise ValueError("address 0x%x outside every section" % r)

    exp = offset(rva)
    count, names = struct.unpack_from("<I", data, exp + 24)[0], offset(struct.unpack_from("<I", data, exp + 32)[0])
    out = []
    for i in range(count):
        at = offset(struct.unpack_from("<I", data, names + 4 * i)[0])
        out.append(data[at:data.index(b"\0", at)].decode("latin-1"))
    return out


def entry_definitions(data, k):
    """({architecture: definitions of ENTRY}, where they were counted), or (None, why not, whether a tool failed
    on the file) as a third item."""
    status, tool, out = run_nm(data, [])
    counts = definitions(out, k) if status == "ok" else None
    if counts is not None:
        return counts, "%s, symbol table" % tool, False
    if status == "failed":
        return None, "%s failed: %s" % (tool, out), True
    if k == "PE":
        try:
            return {"": pe_exports(data).count(ENTRY)}, "export table", False
        except (ValueError, struct.error) as ex:
            return None, "export table unreadable: %s" % ex, True
    return None, out if status == "none" else "no symbol table", False


def check(name, data, k, require_symbols):
    """Print the file's line; return (findings, is_holder, whether it is a holder whose symbols were not checked)."""
    holder = os.path.basename(name.replace("\\", "/").split("!")[-1]).startswith(HOLDERS)
    versions = sorted(set(m.group(1) for m in _VERSION_TEXT.finditer(data)))
    errors = data.count(ERROR_TEXT)
    why = []
    if holder and ZSTD_VERSION not in versions:
        why.append("no version text %s" % ZSTD_VERSION.decode())
    if holder and not errors:
        why.append("no error text")
    if holder:
        other = [v.decode() for v in versions if _ZSTD_FORM.match(v) and v != ZSTD_VERSION and v not in NOT_ZSTD]
        if other:
            why.append("version text %s" % ", ".join(other))
    if not holder and errors:
        why.append("error text in a file that is no holder")
    counts, where, broken = entry_definitions(data, k)
    unchecked = False
    if counts is None:
        defs = "%s not checked (%s)" % (ENTRY, where)
        # (the ELF holders keep their symbol table; libgomp.so.1 comes stripped)
        if holder and (broken or k == "ELF"):
            why.append("%s not counted (%s)" % (ENTRY, where))
        elif holder:
            unchecked = True
            if require_symbols:
                why.append("%s not counted (%s), and --require-symbols" % (ENTRY, where))
    else:
        want = 1 if holder else 0
        items = sorted(counts.items())
        each = ["%s%d" % (a + " " if a else "", n) for a, n in items]
        defs = "%s defined %s (%s)" % (ENTRY, ", ".join(each), where)
        bad = [e for e, (a, n) in zip(each, items) if n != want]
        if bad:
            why.append("%s defined %s times, not %d" % (ENTRY, ", ".join(bad), want))
    extra = ""
    if k == "ELF":
        exported = [s for s in dynamic_symbols(data, "--defined-only") if s.startswith(EXPORT_PREFIXES)]
        exports = "%d zstd exports" % len(exported)
        if exported:
            why.append("%d zstd exports (%d ZSTD_)" % (len(exported), sum(s.startswith("ZSTD_") for s in exported)))
        if holder:
            trace = [s for s in dynamic_symbols(data, "--undefined-only") if s.startswith("ZSTD_trace_")]
            extra = ", info: %d undefined ZSTD_trace_* references" % len(trace)
    else:
        exports = "exports not checked"
    print("%s %s: %s, versions [%s], error text %d, %s, %s%s%s" % (
        "FAIL" if why else "ok", name, k, ", ".join(v.decode() for v in versions), errors, defs, exports, extra,
        "".join("; " + w for w in why)))
    return len(why), holder, unchecked


def main(argv):
    parser = argparse.ArgumentParser(description="Checks the zstd the natives carry.")
    parser.add_argument("--require-symbols", action="store_true",
                        help="fail a holder whose symbols no tool on this machine reads")
    parser.add_argument("inputs", nargs="+", metavar="<folder, .zip or .jar>")
    args = parser.parse_args(argv)
    findings, files, nholders, unchecked, holders = 0, 0, 0, 0, {}
    try:
        for path in args.inputs:
            for name, data in members(path):
                k = kind(data)
                if k is None:
                    continue
                files += 1
                n, holder, left = check(name, data, k, args.require_symbols)
                findings += n
                nholders += holder
                unchecked += left
                if holder:
                    base = os.path.basename(name.replace("\\", "/").split("!")[-1])
                    holders.setdefault(k, set()).add(base.split(".")[0])
                else:
                    holders.setdefault(k, set())
    except BadInput as ex:
        print(ex, file=sys.stderr)
        return 2
    if files == 0:
        print("no ELF, Mach-O or PE files in the input", file=sys.stderr)
        return 2
    for k in sorted(holders):
        missing = [h.rstrip(".") for h in HOLDERS if h.rstrip(".") not in holders[k]]
        if missing:
            findings += 1
            print("FAIL %s: no %s" % (k, ", ".join(missing)))
    print("%s: %d binaries, %d holders (%d with symbols not checked), %d findings" % (
        "FAIL" if findings else "ok", files, nholders, unchecked, findings))
    return 1 if findings else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
