#!/usr/bin/env python3
"""The desktop check's results (Markdown): a short table, system by group, and what failed, each cause once.

    python3 table.py <folder with a folder of results for each system> [<file for the details> [<file with GitHub's jobs>]]

A folder's name is the system's, up to the first comma: "Windows, part 2" and "Windows, part 3" are one column. The details
are every step done by hand on every system, every failure with all that was expected and found, and every note. Exit status 1
if a step failed, a part has no results, did not come to its end or tried nothing, a job failed though no step of its did, there
are no parts at all, or the jobs' file is named but not there or empty (nobody knows then what is missing). A line of the jobs'
file: the job's name, its conclusion, that of the step that tries the plugin, and its minutes, with tabs between; what was
stopped from outside is told from what failed.
"""
import os
import re
import sys

BY_HAND = ("mouse", "quitnow", "replaced", "manager", "firstplane", "together", "arrows", "times")
TOO = "FAIL, the last release too"
SAME = "the same as the last release makes"


def read(folder):
    """{system: {(group, step): [(jar, result, expected, found, photo, about)]}}, what is missing, and the parts with a failed step"""
    systems, missing, red = {}, [], set()
    for part in sorted(os.listdir(folder)):
        where = os.path.join(folder, part)
        if not os.path.isdir(where):
            continue
        steps = systems.setdefault(part.split(",")[0], {})
        results = os.path.join(where, "results.tsv")
        if not os.path.exists(results):
            missing.append("%s: no results" % part)
            continue
        if not os.path.exists(os.path.join(where, "finished")):
            missing.append("%s: the check did not come to its end" % part)
        tried = False
        with open(results, encoding="utf-8") as lines:
            for line in lines:
                p = line.rstrip("\n").split("\t")
                if len(p) == 9:
                    steps.setdefault((p[0], p[2]), []).append((p[1], p[3], p[4], p[5], p[7], p[8]))
                    tried |= p[1] == "new" and p[3] in ("ok", "FAIL") and p[2] not in ("the group's jar", "Fiji starts", "the group")
                    if p[3] == "FAIL" and (p[1] == "new" or p[4].startswith(SAME)):
                        red.add(part)
        if not tried and part not in red:
            missing.append("%s: nothing was tried" % part)
    return systems, missing, red


def stopped(jobs, folder, red):
    """Parts without results, as GitHub tells of them; the parts that were stopped from outside"""
    told, lost = [], set()
    with open(jobs, encoding="utf-8") as lines:
        for line in lines:
            name, conclusion, tried, minutes = line.rstrip("\n").split("\t")
            if ", " not in name or conclusion == "success" and os.path.isdir(os.path.join(folder, name)):
                continue
            if tried == "cancelled" or conclusion == "cancelled":
                lost.add(name)
                why = "its machine was lost, somebody cancelled it, or its time was over"
                if name.startswith("macOS"):
                    why += "; GitHub's virtual Macs can lose their window system while many windows open, with every version of the plugin: \"WindowServer event port death\" in the job's log"
                told.append("%s: stopped from outside after %s minutes (%s); its steps are not known: this part has to be run again" % (name, minutes, why))
            elif not os.path.isdir(os.path.join(folder, name)):
                told.append("%s: no results; %s" % (name, "its results were not uploaded" if tried else "the job failed before the check began"))
            elif name not in red:
                told.append("%s: its job failed (%s) though no step did" % (name, conclusion))
    return told, lost


def verdict(rows):
    """Of a step's rows on one system: "ok", "skip", "FAIL", "FAIL, the last release too", or "" (not done there)"""
    new = [r for r in rows if r[0] == "new" and r[1] != "note"]
    last = [r for r in rows if r[0] == "last" and r[1] == "FAIL"]
    if any(r[1] == "FAIL" for r in rows if r[0] == "last" and r[2].startswith(SAME)):
        return "FAIL"  # (a comparison of the two)
    if any(r[1] == "FAIL" for r in new):
        return TOO if last else "FAIL"
    if any(r[1] == "skip" for r in new):
        return "skip"
    return "ok" if new else ""


def cell(text, most=400):
    text = text.replace("|", "\\|").replace("<", "&lt;")
    return text if len(text) <= most else text[:most] + "..."


def cause(rows):
    """What failures of one reason have in common: what was expected and found, without the numbers"""
    row = next((r for r in rows if r[0] == "new" and r[1] == "FAIL"), None) or next(r for r in rows if r[1] == "FAIL")
    return re.sub(r"\b(?=[0-9a-f]*\d)[0-9a-f]{6,8}\b|-?\d[\d.]*(E\d+)?", "#", row[2] + "\t" + row[3]), row


def main():
    systems, missing, red = read(sys.argv[1])
    if not systems:
        missing.append("no results of any system")
    if len(sys.argv) > 3 and not (os.path.exists(sys.argv[3]) and os.path.getsize(sys.argv[3])):
        missing.append("GitHub's list of the jobs is missing or empty: a part without results is not named here")
    elif len(sys.argv) > 3:
        told, lost = stopped(sys.argv[3], sys.argv[1], red)
        missing = [m for m in missing if m.split(":")[0] not in lost] + told
    names = list(systems)
    steps, groups, causes, details = [], [], {}, []
    for name in names:
        steps += [s for s in systems[name] if s not in steps]
    for group, _ in steps:
        if group and group not in groups:
            groups.append(group)
    verdicts = {(n, s): verdict(systems[n].get(s, [])) for n in names for s in steps}
    for name in names:
        for step, rows in systems[name].items():
            v = verdicts[name, step]
            if v.startswith("FAIL"):
                key, row = cause(rows)
                causes.setdefault((step[1] if step[0] in BY_HAND else "", key), []).append((name, step, v, row))
    failed = sum(len(c) for c in causes.values())
    new = sum(x[2] == "FAIL" for c in causes.values() for x in c)
    if failed or missing:
        print("**%d steps failed, %d of them not with the last release, for %d causes; %d parts are missing or did not come to their end.**\n" % (failed, new, len(causes), len(missing)))
    else:
        print("**Every step that was tried passed.**\n")
    skipped = {}
    for name in names:
        for step, rows in systems[name].items():
            for r in rows:
                if verdicts[name, step] == "skip" and r[0] == "new" and r[1] == "skip":
                    skipped.setdefault((step, r[3]), []).append(name)
    for (step, why), where in skipped.items():
        print("- Skipped: %s, on %s: %s" % (cell(", ".join(step)), ", ".join(where), cell(why)))
    for m in missing:
        print("- **%s**" % m)
    print("\n| | %s |\n|---|%s" % (" | ".join(names), "---|" * len(names)))
    about = [next((r[-1] for rows in systems[n].values() for r in rows if r[-1]), "") for n in names]
    print("| | %s |" % " | ".join(cell(a) for a in about))
    for group in groups:
        total = []
        for name in names:
            v = [verdicts[name, s] for s in steps if s[0] == group]
            bad = sum(x.startswith("FAIL") for x in v)
            noted = sum(r[0] == "new" and r[1] == "note" for s in steps if s[0] == group for r in systems[name].get(s, []))
            total.append("%d ok%s%s%s" % (v.count("ok"), ", %d skipped" % v.count("skip") if "skip" in v else "", ", %d notes" % noted if noted else "", ", **%d failed**" % bad if bad else "") if any(v) else "")
        print("| %s | %s |" % (group, " | ".join(total)))
    times = [(s, n, r) for s in steps if s[0] == "times" for n in names for r in systems[n].get(s, []) if r[1] == "ok" and s[1].endswith(", medians")]
    if times:
        print("\n### Seconds from the drop\n\nEach jar in two starts of Fiji (this one, the last release twice, this one) on shared machines: small differences mean nothing.\n")
    for step, name, row in times:
        print("- %s, %s, %s: %s" % (step[1][:-len(", medians")], name, "this jar" if row[0] == "new" else "the last release", row[3]))
    if causes:
        print("\n### What failed, each cause once\n\n\"New\" is what did not fail with the last release.\n")
    # What is new first, then what failed most often
    order = sorted(causes.values(), key=lambda c: (not any(x[2] == "FAIL" for x in c), -len(c)))
    for c in order[:40]:
        where = []
        for name in names:
            of = [x for x in c if x[0] == name]
            if of:
                fresh = sum(x[2] == "FAIL" for x in of)
                where.append("%s (%d%s)" % (name, len(of), ", new" if fresh == len(of) else ", %d of them new" % fresh if fresh else ""))
        named = []
        for _, step, _, _ in c:
            if ", ".join(step) not in named:
                named.append(", ".join(step))
        row = c[0][3]
        print("- **%s**%s on %s" % (cell(named[0], 150), " and %d other steps" % (len(named) - 1) if len(named) > 1 else "", ", ".join(where)))
        print("  - expected %s; found %s%s" % (cell(row[2], 250), cell(row[3], 250), " (photo: %s, %s)" % (c[0][0], row[4]) if row[4] else ""))
    if len(order) > 40:
        print("- and %d more causes: see the details" % (len(order) - 40))

    details.append("| | %s |\n|---|%s" % (" | ".join(names), "---|" * len(names)))
    for step in steps:
        v = [verdicts[name, step] for name in names]
        if step[0] in BY_HAND and any(v):
            details.append("| %s, %s | %s |" % (step[0], cell(step[1]), " | ".join("**%s**" % x if x.startswith("FAIL") else x for x in v)))
    details.append("")
    for name in names:
        for step, rows in systems[name].items():
            if verdicts[name, step].startswith("FAIL"):
                details.append("- **%s, %s, %s** (%s)" % (name, step[0], cell(step[1]), rows[0][-1]))
                for jar, result, expected, found, photo, _ in rows:
                    if result == "FAIL":
                        details.append("  - %s jar: expected %s; found %s%s" % (jar, cell(expected), cell(found, 900), " (photo: %s)" % photo if photo else ""))
    details.append("\n### Notes: neither right nor wrong\n")
    for name in names:
        for step, rows in systems[name].items():
            for r in rows:
                if r[0] == "new" and r[1] == "note":
                    details.append("- %s, %s, %s: %s" % (name, step[0], cell(step[1]), cell(r[3])))
    if len(sys.argv) > 2:
        with open(sys.argv[2], "w", encoding="utf-8") as f:
            f.write("\n".join(details) + "\n")
    return 1 if failed or missing else 0


if __name__ == "__main__":
    sys.exit(main())
