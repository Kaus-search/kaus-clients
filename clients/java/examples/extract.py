#!/usr/bin/env python3
"""Rewrites examples/Roundtrip.java from the first java block of README.md.

The example in the README is the one people copy, so it is the one that has
to compile and run. CI extracts it and runs it against a live server; a
README that drifted from the API fails the build.
"""
import pathlib
import re
import sys

here = pathlib.Path(__file__).resolve().parent
readme = (here.parent / "README.md").read_text()
block = re.search(r"```java\n(.*?)```", readme, re.S)
if not block:
    sys.exit("README.md has no java block")
code = block.group(1)
if "class Roundtrip" not in code:
    sys.exit("the first java block in README.md is not the Roundtrip example")

header = (
    "// Extracted from README.md. Do not edit here: edit the README's first\n"
    "// java block, and `mvn -B verify` in CI re-extracts and runs this.\n"
)
out = here / "Roundtrip.java"
want = header + code
if out.exists() and out.read_text() == want:
    print("examples/Roundtrip.java is up to date")
else:
    out.write_text(want)
    print("rewrote examples/Roundtrip.java")
