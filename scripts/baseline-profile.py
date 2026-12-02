"""Turns `adb shell cmd package dump-profiles` output into app/src/main/baseline-prof.txt.

The dump is ART's human-readable profile (Java-style signatures). A baseline profile wants JVM
descriptors with H (hot), S (startup) and P (post-startup) flags. See docs/baseline-profile.md for
the whole recipe (record with the `capture` build, never with the minified one: R8 renames).

  python scripts/baseline-profile.py dump.txt app/src/main/baseline-prof.txt [package/prefix]

With a prefix (the app's own, "dev/dineos") only those classes are kept. AndroidX libraries ship
their own profiles, which the build merges in, so repeating them here only makes a big file.
"""
import re
import sys

PRIMITIVES = {"int": "I", "long": "J", "boolean": "Z", "byte": "B", "char": "C", "short": "S", "float": "F", "double": "D", "void": "V"}
METHOD = re.compile(r"^\s+(\S+) (\S+?)\.(<init>|<clinit>|[^.\s(]+)\((.*?)\)(?:\[|,|\s*$)")
# D8 and R8 generate these at build time; they have no name a profile rule could use.
SYNTHETIC = ("$$ExternalSyntheticLambda", "$$Lambda", "$$ExternalSynthetic")


def desc(java: str) -> str:
    dims = 0
    while java.endswith("[]"):
        dims += 1
        java = java[:-2]
    base = PRIMITIVES.get(java) or "L" + java.replace(".", "/") + ";"
    return "[" * dims + base


def main(src: str, out: str, prefix: str = "") -> None:
    flags: dict[str, set[str]] = {}
    classes: set[str] = set()
    section = None
    for line in open(src, encoding="utf-8", errors="replace"):
        text = line.strip()
        if text.startswith("hot methods"):
            section = "H"
        elif text.startswith("startup methods"):
            section = "S"
        elif text.startswith("post startup methods"):
            section = "P"
        elif text.startswith("classes"):
            section = "C"
        elif text.startswith("base.apk") or text.startswith("==="):
            section = None
        elif section == "C" and text and not any(s in text for s in SYNTHETIC) and " " not in text and "(" not in text:
            if text.replace(".", "/").startswith(prefix):
                classes.add("L" + text.replace(".", "/") + ";")
        elif section in ("H", "S", "P"):
            m = METHOD.match(line)
            if not m or any(s in line for s in SYNTHETIC):
                continue
            ret, cls, name, params = m.groups()
            if not cls.replace(".", "/").startswith(prefix):
                continue
            args = "".join(desc(p) for p in params.split(", ")) if params else ""
            key = "L%s;->%s(%s)%s" % (cls.replace(".", "/"), name, args, desc(ret))
            flags.setdefault(key, set()).add(section)
    lines = sorted("".join(f for f in "HSP" if f in fl) + key for key, fl in flags.items())
    lines += sorted(classes)
    with open(out, "w", encoding="utf-8", newline="\n") as f:
        f.write("\n".join(lines) + "\n")
    print(f"{len(flags)} methods, {len(classes)} classes, {len(lines)} lines")


main(sys.argv[1], sys.argv[2], *sys.argv[3:4])
