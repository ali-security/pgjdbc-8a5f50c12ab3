#!/usr/bin/env python3
"""Seal build helper: print a test summary and a per-reason skip report from JUnit XML results.

Usage: seal-test-report.py <root-dir>   (scans <root>/**/TEST-*.xml)
"""
import collections
import os
import re
import sys
import xml.etree.ElementTree as ET

GENERIC = re.compile(r"(assumption is not (true|false)|Assumption failed:?\s*$|AssumptionViolatedException\s*$|^got: |^$)", re.I)
GUARD = re.compile(r"assume|Assume|@Disabled|@Enabled|@Ignore")

# Why the CI environment makes a guard false (shown next to the guard).
NOTES = [
    ("DATASOURCE_SSL_CERT", "upstream main.yml never exports DATASOURCE_SSL_CERT; the env-var variant only runs when a user sets it"),
    ("getenv(envVarName)", "upstream main.yml never exports DATASOURCE_SSL_CERT; the env-var variant only runs when a user sets it"),
    ("isReplicationInstanceAvailable", "no secondary servers: upstream main.yml's sed deletes the 5433/5434 replica ports from docker-compose, so upstream CI skips this class too"),
    ("SSPI not supported", "SSPI authentication exists only on Windows"),
    ("os.contains(\"windows\")", "SSPI authentication exists only on Windows"),
    ("canBind(unassignableAddress)", "the CI host allows binding non-local addresses, so the bind-failure path cannot be provoked"),
    ("assumeSslTestsEnabled", "this matrix leg runs with ssl=no (enable_ssl_tests=false); the ssl=yes legs run it"),
    ("assumeBinaryMode", "needs a different binary-transfer setting than this matrix leg's"),
    ("QueryMode", "needs a different preferQueryMode than this matrix leg's"),
    ("ServerVersion", "the PostgreSQL server of this matrix leg is older/newer than the test requires"),
    ("EnabledForServerVersionRange", "the PostgreSQL server of this matrix leg is outside the required version range"),
    ("@Disabled", "disabled in the upstream source"),
    ("POSIX", "Windows filesystem has no POSIX permissions"),
    ("autosave", "this matrix leg's autosave setting does not match"),
    ("reWriteBatchedInserts", "this matrix leg runs with reWriteBatchedInserts=true"),
    ("isReWriteBatchedInserts", "this matrix leg runs with reWriteBatchedInserts=true"),
]


def find_sources(root):
    idx = {}
    for d, _, files in os.walk(root):
        if "build" in d.split(os.sep) or ".git" in d or "node_modules" in d:
            continue
        for fn in files:
            if fn.endswith(".java"):
                p = os.path.join(d, fn).replace(os.sep, "/")
                m = re.search(r"/java/(.+)\.java$", p)
                if m:
                    idx.setdefault(m.group(1).replace("/", "."), p)
                idx.setdefault(fn[:-5], p)
    return idx


def _body(lines, start):
    depth, seen, out = 0, False, []
    for ln in lines[start:]:
        out.append(ln)
        depth += ln.count("{") - ln.count("}")
        if "{" in ln:
            seen = True
        if seen and depth <= 0:
            break
    return out


def _guards(chunk):
    res = []
    for i, ln in enumerate(chunk):
        t = ln.strip()
        if t.startswith(("import", "//", "*", "/*")) or not GUARD.search(t):
            continue
        stmt = t
        j = i
        while not stmt.rstrip().endswith((";", ")", "{")) and j + 1 < len(chunk) and j - i < 4:
            j += 1
            stmt += " " + chunk[j].strip()
        if t.startswith("@") or re.search(r"\bassume\w*\s*\(|Assumptions?\.\w+\s*\(", stmt):
            res.append(re.sub(r"\s+", " ", stmt)[:220])
    return res


def _annotations_above(lines, idx):
    out = []
    k = idx - 1
    while k >= 0 and (lines[k].strip().startswith("@") or lines[k].strip().startswith(("*", "/**", "*/", ")", "\"")) or lines[k].strip() == ""):
        if lines[k].strip().startswith("@"):
            out.append(lines[k].strip())
        k -= 1
    return [a for a in out if GUARD.search(a)]


def guard_for(src_idx, cache, classname, method):
    simple = classname.split(".")[-1].split("$")[-1]
    path = src_idx.get(classname.split("$")[0]) or src_idx.get(simple)
    if not path:
        return []
    if path not in cache:
        try:
            cache[path] = open(path, encoding="utf-8", errors="replace").read().splitlines()
        except OSError:
            cache[path] = []
    lines = cache[path]
    m = re.sub(r"[\[(].*$", "", method or "").strip()
    found = []
    for i, ln in enumerate(lines):
        if m and re.search(r"\b(void|[A-Z]\w*)\s+" + re.escape(m) + r"\s*\(", ln):
            found = _annotations_above(lines, i) + _guards(_body(lines, i))
            break
    if not found:
        for i, ln in enumerate(lines):
            if re.match(r"\s*@(BeforeEach|BeforeAll|Before|BeforeClass)\b", ln):
                found += _guards(_body(lines, i + 1))
            elif re.search(r"\bvoid\s+(setUp|setUpClass|beforeEach|beforeAll|init)\w*\s*\(", ln):
                found += _guards(_body(lines, i))
    if not found:
        for i, ln in enumerate(lines):
            if re.match(r"\s*(public |final |abstract )*class\s+" + re.escape(simple) + r"\b", ln):
                found = _annotations_above(lines, i)
                break
    return found


def explain(msg, guards):
    text = msg + " " + " ".join(guards)
    notes = []
    for key, note in NOTES:
        if key in text and note not in notes:
            notes.append(note)
    return notes


def main():
    root = sys.argv[1] if len(sys.argv) > 1 else "."
    totals = collections.Counter()
    skips = collections.defaultdict(list)
    files = 0
    for d, _, fns in os.walk(root):
        for fn in fns:
            if not (fn.startswith("TEST-") and fn.endswith(".xml")):
                continue
            files += 1
            try:
                tree = ET.parse(os.path.join(d, fn))
            except ET.ParseError:
                continue
            for tc in tree.iter("testcase"):
                totals["tests"] += 1
                if tc.find("failure") is not None:
                    totals["failed"] += 1
                elif tc.find("error") is not None:
                    totals["errors"] += 1
                elif tc.find("skipped") is not None:
                    totals["skipped"] += 1
                    sk = tc.find("skipped")
                    msg = (sk.get("message") or "").strip()
                    if not msg:
                        text_lines = (sk.text or "").strip().splitlines()
                        msg = text_lines[0].strip() if text_lines else ""
                    skips[(tc.get("classname", "?"), msg[:200])].append(tc.get("name", "?"))
                else:
                    totals["passed"] += 1
    src_idx = find_sources(".") if skips else {}
    cache = {}
    grouped = collections.defaultdict(list)
    for (cls, msg), names in skips.items():
        for name in names:
            guards = guard_for(src_idx, cache, cls, name) if (GENERIC.search(msg or "") or not msg) else []
            reason = msg if msg else "no message"
            if guards:
                reason += " -- guard: " + " | ".join(dict.fromkeys(guards))
            notes = explain(msg, guards)
            if notes:
                reason += " -- why: " + "; ".join(notes)
            grouped[(cls, reason)].append(name)
    print("=" * 30 + " SKIPPED TESTS (one line per class and reason) " + "=" * 30)
    for (cls, reason), names in sorted(grouped.items()):
        uniq = sorted(set(names))
        sample = ", ".join(uniq[:4]) + (" ..." if len(uniq) > 4 else "")
        print(f"SKIP x{len(names)} {cls} [{sample}]: {reason}")
    print("=" * 30 + " TEST SUMMARY " + "=" * 30)
    print(f"Result files: {files}")
    print(f"Tests run: {totals['tests']}, Passed: {totals['passed']}, Failures: {totals['failed']}, "
          f"Errors: {totals['errors']}, Skipped: {totals['skipped']}")


if __name__ == "__main__":
    main()
