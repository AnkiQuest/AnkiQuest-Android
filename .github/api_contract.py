#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-or-later

"""Checks and explains the results of AnkiquestApiContractTest (docs/ankiquest-server-data.md).

check <Gradle test task>
    Fails unless the report is complete and every contract test in the source passed.
compare <Gradle test task> <base commit>
    Repeats a failed run on the base commit with the same server data and says which tests fail
    there too. It only explains: a test that fails on both can still hide a regression.
"""

import argparse
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET

CLASS = "com.ichi2.anki.ankiquest.AnkiquestApiContractTest"
SOURCE = Path("AnkiDroid/src/test/java", *CLASS.split(".")).with_suffix(".kt")
DATA = Path("ankiquest-core/src/test/resources")


def report_path(root, task):
    return root / "AnkiDroid/build/test-results" / task / f"TEST-{CLASS}.xml"


def expected_tests(source):
    """The names of the test functions in Kotlin [source]."""
    names = re.findall(r"^\s*@Test\n(?:\s*@.*\n)*\s*fun (?:`([^`]+)`|(\w+))\(", source, re.MULTILINE)
    names = [quoted or plain for quoted, plain in names]
    if not names or len(names) != len(re.findall(r"^\s*@Test\b", source, re.MULTILINE)):
        raise ValueError(f"could not read every test name in {SOURCE.name}")
    return names


def read_results(report):
    """Each (name, result) in [report]. A missing or incomplete report raises."""
    suite = ET.parse(report).getroot()
    if suite.tag != "testsuite" or suite.get("name") != CLASS:
        raise ValueError("the report is not the contract test's")
    results = []
    # Only direct children are results: a test's output is part of the report too.
    for test in suite.findall("testcase"):
        name = test.get("name")
        if not name:
            raise ValueError("the report has a test without a name")
        if test.get("classname") != CLASS:
            raise ValueError(f"the report has a test that is not the contract test's: {name}")
        tags = {child.tag for child in test}
        if tags & {"failure", "error"}:
            result = "failed"
        elif "skipped" in tags:
            result = "skipped"
        else:
            result = "passed"
        results.append((name, result))

    counted = [len(results), *(sum(result == wanted for _, result in results) for wanted in ("failed", "skipped"))]
    declared = [int(suite.get("tests", -1)), int(suite.get("failures", -1)) + int(suite.get("errors", -1)), int(suite.get("skipped", -1))]
    if counted != declared:
        raise ValueError(f"the report declares {declared} tests, failures and skips but has {counted}")
    return results


def check(task):
    try:
        expected = expected_tests(SOURCE.read_text(encoding="utf-8"))
        results = read_results(report_path(Path(), task))
    except (OSError, ValueError, ET.ParseError) as error:
        return [f"No usable contract test results: {error}"]
    names = [name for name, _ in results]
    problems = [f"{result}: {name}" for name, result in results if result != "passed"]
    problems += [f"did not run: {name}" for name in expected if name not in names]
    problems += [f"not in {SOURCE.name}: {name}" for name in names if name not in expected]
    problems += [f"ran more than once: {name}" for name in sorted(set(names)) if names.count(name) > 1]
    return problems


def failed_tests(report):
    return {name for name, result in read_results(report) if result == "failed"}


def copy_server_data(base):
    """Gives [base] this checkout's server data; the catalog (names.json) stays its own."""
    shutil.copytree(DATA / "ankiquest", base / DATA / "ankiquest", dirs_exist_ok=True)
    for example in (DATA / "ankiquest-api").glob("*.json"):
        if example.name != "names.json":
            shutil.copy(example, base / DATA / "ankiquest-api")


def compare(task, commit):
    here = failed_tests(report_path(Path(), task))
    with tempfile.TemporaryDirectory() as folder:
        base = Path(folder, "base")
        subprocess.run(["git", "worktree", "add", "--quiet", "--detach", base, commit], check=True)
        try:
            copy_server_data(base)
            subprocess.run(["./gradlew", f":AnkiDroid:{task}", "--tests", CLASS, "--daemon"], cwd=base, check=False)
            there = failed_tests(report_path(base, task))
        finally:
            subprocess.run(["git", "worktree", "remove", "--force", base], check=True)
    if here & there:
        print(
            "::notice title=Also failing on the base commit::Probably a server change, but it can hide a "
            f"regression in the same test: {', '.join(sorted(here & there))}"
        )
    if here - there:
        print(f"::notice title=Failing only here::Probably a regression: {', '.join(sorted(here - there))}")


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    commands = parser.add_subparsers(dest="command", required=True)
    commands.add_parser("check").add_argument("task")
    comparison = commands.add_parser("compare")
    comparison.add_argument("task")
    comparison.add_argument("commit")
    args = parser.parse_args()
    if args.command == "compare":
        compare(args.task, args.commit)
        return 0
    problems = check(args.task)
    for problem in problems:
        print(f"::error title=API contract::{problem}")
    return 1 if problems else 0


if __name__ == "__main__":
    sys.exit(main())
