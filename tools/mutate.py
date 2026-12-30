#!/usr/bin/env python3
"""Mutation run over the pure decision core: does a test notice each small change to it?

    python3 -I tools/mutate.py [--list] [--only 3,7,12]

One change at a time is made to Decide.kt / FlipPolicy.kt, the unit tests are run (:app:testDebugUnitTest --offline,
with JAVA_HOME and ANDROID_HOME from the environment), and the file is put back. A mutant is killed when a test fails
that passes on the unchanged code (some tests fail there already: open defects), survived when none does, and does not
count when it does not compile. Exit status 0 when at least TARGET of the mutants that compile are killed.

Changes: comparisons (the boundary, and the other way round), && / ||, every number up and down by one, a dropped "!",
and an early return at the start of a function. Killed by hand (Ctrl-C) it restores the file; after kill -9, use git.
"""
import argparse
import glob
import os
import re
import signal
import subprocess
import sys
import xml.etree.ElementTree as ET

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
CORE = ["app/src/main/java/eu/coredo/flipcalls/Decide.kt", "app/src/main/java/eu/coredo/flipcalls/FlipPolicy.kt"]
RESULTS = os.path.join(ROOT, "app/build/test-results/testDebugUnitTest")
TARGET = 0.90

COMPARE = {"<": ["<=", ">"], "<=": ["<", ">="], ">": [">=", "<"], ">=": [">", "<="], "==": ["!="], "!=": ["=="]}
# What an early return gives back, by the function's return type; a nullable type gives null.
EARLY = {"Boolean": ["true", "false"], "Card": ["Card.SHOW", "Card.NONE_RINGING"], "Seen": ["Seen()"],
         "Int": ["0"], "Long": ["0L"], "Pair<Long, Boolean>": ["0L to false"]}


def blank(source):
    """The source with comments and string and character literals turned to spaces, offsets and lines unchanged."""
    out = list(source)
    i, n = 0, len(source)

    def wipe(a, b):
        for k in range(a, b):
            if out[k] != "\n":
                out[k] = " "

    while i < n:
        if source.startswith("//", i):
            j = source.find("\n", i)
            j = n if j < 0 else j
        elif source.startswith("/*", i):   # Kotlin's block comments nest
            depth, j = 1, i + 2
            while j < n and depth:
                if source.startswith("/*", j):
                    depth, j = depth + 1, j + 2
                elif source.startswith("*/", j):
                    depth, j = depth - 1, j + 2
                else:
                    j += 1
        elif source[i] in "\"'":
            quote, j = source[i], i + 1
            while j < n and source[j] != quote:
                j += 2 if source[j] == "\\" else 1
            j += 1
        else:
            i += 1
            continue
        wipe(i, j)
        i = j
    return "".join(out)


def closing_paren(code, i):
    depth = 0
    for j in range(i, len(code)):
        depth += {"(": 1, ")": -1}.get(code[j], 0)
        if depth == 0:
            return j
    return -1


def early_returns(code):
    """(offset, inserted text, description) for each function whose return type has an obvious value."""
    for m in re.finditer(r"\bfun\s+(\w+)\s*\(", code):
        end = closing_paren(code, m.end() - 1)
        head = re.compile(r"\s*:\s*([\w.]+(?:<[^={]*>)?\??)\s*([={])").match(code, end + 1)
        if not head:
            continue
        kind, body = head.group(1), head.group(2)
        for value in ["null"] if kind.endswith("?") else EARLY.get(kind, []):
            text = " return %s;" % value if body == "{" else " if (true) %s else" % value
            yield head.end(), text, "return early (%s) from %s" % (value, m.group(1))


def mutants(path, source):
    """Each mutant of one file: (path, offset, length replaced, replacement, description)."""
    code = blank(source)
    out = []

    def add(at, length, new, what=None):
        out.append((path, at, length, new, what or "%s -> %s" % (source[at:at + length], new or "(dropped)")))

    # comparisons are written with spaces around them; generics (List<Pair<…>>) are not
    for m in re.finditer(r"(?<= )(<=|>=|==|!=|<|>)(?=[ \n])", code):
        for new in COMPARE[m.group(1)]:
            add(m.start(), len(m.group(1)), new)
    for m in re.finditer(r"&&|\|\|", code):
        add(m.start(), 2, "||" if m.group() == "&&" else "&&")
    for m in re.finditer(r"(?<![\w.])(\d[\d_]*)([Lf]?)(?![\w.])", code):
        value = int(m.group(1).replace("_", ""))
        for new in (value + 1, value - 1):
            add(m.start(), len(m.group()), "%d%s" % (new, m.group(2)))
    for m in re.finditer(r"(?<!!)!(?![=!])(?=[\w(])", code):
        add(m.start(), 1, "", "! dropped")
    for at, text, what in early_returns(code):
        add(at, 0, text, what)
    return sorted(out, key=lambda x: x[1])


def run_tests():
    """(compiled, names of the failing tests)."""
    for f in glob.glob(os.path.join(RESULTS, "*.xml")):
        os.remove(f)
    env = dict(os.environ, FLIP_NO_SHRINK="1")   # a failing property reports at once, without minimising
    try:
        p = subprocess.run(["./gradlew", "--offline", "-q", ":app:testDebugUnitTest"], cwd=ROOT, env=env,
                           capture_output=True, text=True, timeout=600)
    except subprocess.TimeoutExpired:
        return True, {"(timed out)"}
    reports = glob.glob(os.path.join(RESULTS, "*.xml"))
    if not reports:
        if "e: file:" in p.stdout + p.stderr:
            return False, set()
        sys.exit("the tests did not run:\n" + (p.stdout + p.stderr)[-3000:])
    failed = set()
    for f in reports:
        for case in ET.parse(f).getroot().findall("testcase"):
            if case.find("failure") is not None or case.find("error") is not None:
                failed.add("%s: %s" % (case.get("classname").rsplit(".", 1)[-1], case.get("name")))
    return True, failed


def main():
    ap = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    ap.add_argument("--list", action="store_true", help="print the mutants, run nothing")
    ap.add_argument("--only", help="numbers of the mutants to run, comma separated")
    args = ap.parse_args()

    originals = {}
    todo = []
    for rel in CORE:
        with open(os.path.join(ROOT, rel), encoding="utf-8") as f:
            originals[rel] = f.read()
        todo += mutants(rel, originals[rel])

    def where(m):
        source = originals[m[0]]
        line = source.count("\n", 0, m[1]) + 1
        return "%s:%d  %s  | %s" % (os.path.basename(m[0]), line, m[4], source.split("\n")[line - 1].strip()[:110])

    numbers = [int(x) for x in args.only.split(",")] if args.only else range(1, len(todo) + 1)
    if args.list:
        for i in numbers:
            print(i, where(todo[i - 1]))
        return 0

    signal.signal(signal.SIGTERM, lambda *_: sys.exit(1))
    compiled, baseline = run_tests()
    if not compiled:
        sys.exit("the unchanged code does not compile")
    print("unchanged code: %d failing tests" % len(baseline))
    for name in sorted(baseline):
        print("  " + name)
    print("%d mutants" % len(numbers), flush=True)

    killed, survived, invalid = [], [], []
    for n, i in enumerate(numbers, 1):
        m = todo[i - 1]
        rel, at, length, new, _ = m
        path = os.path.join(ROOT, rel)
        source = originals[rel]
        try:
            with open(path, "w", encoding="utf-8") as f:
                f.write(source[:at] + new + source[at + length:])
            compiled, failed = run_tests()
        finally:
            with open(path, "w", encoding="utf-8") as f:
                f.write(source)
        fate, into = (("does not compile", invalid) if not compiled else
                      ("killed", killed) if failed - baseline else ("SURVIVED", survived))
        into.append(i)
        print("[%d/%d] #%d %s: %s" % (n, len(numbers), i, fate, where(m)), flush=True)

    run_tests()   # leave the build as the unchanged code makes it
    counted = len(killed) + len(survived)
    score = len(killed) / counted if counted else 0.0
    print("\nmutation score: %d of %d killed = %.1f%% (%d more did not compile)"
          % (len(killed), counted, 100 * score, len(invalid)))
    print("survivors:" if survived else "no survivors")
    for i in survived:
        print("  #%d %s" % (i, where(todo[i - 1])))
    return 0 if score >= TARGET else 1


if __name__ == "__main__":
    sys.exit(main())
