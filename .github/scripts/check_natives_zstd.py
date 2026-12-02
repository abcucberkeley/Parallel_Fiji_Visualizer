#!/usr/bin/env python3
# Checks that the natives carry exactly one zstd in each of cpp-tiff's and cpp-zarr's libraries, of the version the
# pins bring, and no other copy. It follows the idea of cpp-zarr's checker
# (https://github.com/abcucberkeley/cpp-zarr/blob/main/.github/scripts/check_zstd.py), which cannot be used as is:
# it fails any library with undefined ZSTD_trace_* references, and libcppTiff.so has four weak ones by design.
# Every member of the inputs that is an ELF, Mach-O or PE file (by its magic, whatever its name) is checked. Holders
# are the files whose base name starts with libcppTiff. or libcppZarr.; each links its own zstd.
#   Z1: each holder holds the version text 1.6.0. A version text is \d{1,3}.\d{1,3}.\d{1,3} followed by NUL and
#       not preceded by a printable character.
#   Z2: each holder holds zstd's error text "Unknown frame descriptor" exactly once (once per linked copy).
#   Z3: no checked file holds a version text starting 1.5.
#   Z4: no file that is not a holder holds that error text.
#   Z5: no ELF file exports (nm -D --defined-only) a symbol starting ZSTD, ZDICT, HUF_ or FSE_. Mach-O and PE
#       holders export zstd by design, so their exports are not checked.
# Undefined ZSTD_trace_* references in ELF holders are counted for information only.
# Every platform (ELF, Mach-O, PE) present must have both holders.
# usage: check_natives_zstd.py <folder, .zip or .jar> ...
# exit: 0 if every rule holds, 1 on a finding, 2 on bad input (or nm missing when an ELF file is checked)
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
HOLDERS = ("libcppTiff.", "libcppZarr.")
EXPORT_PREFIXES = ("ZSTD", "ZDICT", "HUF_", "FSE_")
_VERSION_TEXT = re.compile(rb"(?<![\x20-\x7e])(\d{1,3}\.\d{1,3}\.\d{1,3})\x00")


class BadInput(Exception):
    pass


def kind(data):
    """'ELF', 'Mach-O' or 'PE' by the magic, or None."""
    if data[:4] == b"\x7fELF":
        return "ELF"
    if data[:4] in (b"\xfe\xed\xfa\xce", b"\xfe\xed\xfa\xcf", b"\xce\xfa\xed\xfe", b"\xcf\xfa\xed\xfe"):
        return "Mach-O"
    # A universal Mach-O shares its magic with Java class files; its next word is an architecture count, where a
    # class file has its version (45 or more)
    if data[:4] == b"\xca\xfe\xba\xbe" and len(data) >= 8 and struct.unpack(">I", data[4:8])[0] < 45:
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


def nm_symbols(data, flag):
    """Dynamic symbol names nm lists with the flag (--defined-only or --undefined-only)."""
    nm = shutil.which("nm")
    if nm is None:
        raise BadInput("nm not found; it is needed for ELF files")
    fd, tmp = tempfile.mkstemp(suffix=".so")
    try:
        with os.fdopen(fd, "wb") as fh:
            fh.write(data)
        r = subprocess.run([nm, "-D", flag, tmp], stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                           universal_newlines=True)
    finally:
        os.remove(tmp)
    if r.returncode != 0:
        raise BadInput("nm failed: %s" % r.stderr.strip())
    return [line.split()[-1] for line in r.stdout.splitlines() if line.split()]


def check(name, data, k):
    """Print the file's line; return (findings, is_holder)."""
    holder = os.path.basename(name.replace("\\", "/").split("!")[-1]).startswith(HOLDERS)
    versions = sorted(set(m.group(1) for m in _VERSION_TEXT.finditer(data)))
    errors = data.count(ERROR_TEXT)
    why = []
    if holder and ZSTD_VERSION not in versions:
        why.append("no version text %s" % ZSTD_VERSION.decode())
    if holder and errors != 1:
        why.append("error text %d times, not once" % errors)
    old = [v.decode() for v in versions if v.startswith(b"1.5.")]
    if old:
        why.append("version text %s" % ", ".join(old))
    if not holder and errors:
        why.append("error text in a file that is no holder")
    extra = ""
    if k == "ELF":
        exported = [s for s in nm_symbols(data, "--defined-only") if s.startswith(EXPORT_PREFIXES)]
        exports = "%d zstd exports" % len(exported)
        if exported:
            why.append("%d zstd exports (%d ZSTD_)" % (len(exported), sum(s.startswith("ZSTD_") for s in exported)))
        if holder:
            trace = [s for s in nm_symbols(data, "--undefined-only") if s.startswith("ZSTD_trace_")]
            extra = ", info: %d undefined ZSTD_trace_* references" % len(trace)
    else:
        exports = "exports not checked"
    print("%s %s: %s, versions [%s], error text %d, %s%s%s" % (
        "FAIL" if why else "ok", name, k, ", ".join(v.decode() for v in versions), errors, exports, extra,
        "".join("; " + w for w in why)))
    return len(why), holder


def main(argv):
    if not argv:
        print("usage: check_natives_zstd.py <folder, .zip or .jar> ...", file=sys.stderr)
        return 2
    findings, files, nholders, holders = 0, 0, 0, {}
    try:
        for path in argv:
            for name, data in members(path):
                k = kind(data)
                if k is None:
                    continue
                files += 1
                n, holder = check(name, data, k)
                findings += n
                nholders += holder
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
    print("%s: %d binaries, %d holders, %d findings" % (
        "FAIL" if findings else "ok", files, nholders, findings))
    return 1 if findings else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
