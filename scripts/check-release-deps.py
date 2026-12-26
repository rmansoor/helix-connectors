#!/usr/bin/env python3
"""Refuses a connector release that builds on an unreleased dependency (reviewer, 2026-12-26).

  check-release-deps.py <dependency-list.txt>      (mvn dependency:list -DoutputFile=...)
  check-release-deps.py --self-test

A release may not depend, in any scope but test, on a -SNAPSHOT version, with one exception: a helix-plugin-core
artifact (group org.pentaho.helix) whose version X.Y.Z-SNAPSHOT already has the release vX.Y.Z of
rmansoor/helix-plugin-core. Its API is then released, and the connectors' build still names the snapshot. So the files
connector, on helix-plugin-core 0.2.0-SNAPSHOT, waits until v0.2.0 exists; connectors on 0.1.0-SNAPSHOT (v0.1.0
released) don't. The released tags are given by HELIX_PLUGIN_CORE_RELEASES (space-separated, such as "v0.1.0"), which
the release workflow reads from GitHub.
"""
import os
import re
import sys

LINE = re.compile(r"^\s*([\w.\-]+):([\w.\-]+):[\w.\-]+(?::[\w.\-]+)?:([\w.\-]+):(\w+)")


def problems(lines, released):
    out = []
    for raw in lines:
        m = LINE.match(raw)
        if not m:
            continue
        group, artifact, version, scope = m.groups()
        if scope == "test" or not version.endswith("-SNAPSHOT"):
            continue
        base = version[: -len("-SNAPSHOT")]
        if group == "org.pentaho.helix" and "v" + base in released:
            continue
        why = (f"helix-plugin-core v{base} isn't released yet" if group == "org.pentaho.helix"
               else "a snapshot")
        out.append(f"{group}:{artifact}:{version} ({scope}): {why}; release it, or build on a released version")
    return out


def self_test():
    deps = [
        "   org.pentaho.helix:helix-plugin-core:jar:0.1.0-SNAPSHOT:provided",
        "   org.pentaho.helix:helix-plugin-core:jar:0.2.0-SNAPSHOT:provided -- module helix.plugin.core",
        "   org.pentaho.helix:connector-testkit:jar:0.2.0-SNAPSHOT:test",
        "   com.example:lib:jar:1.0-SNAPSHOT:compile",
        "   com.example:lib:jar:tests:1.0-SNAPSHOT:runtime",
        "   org.apache.avro:avro:jar:1.12.2:compile",
        "The following files have been resolved:",
    ]
    got = problems(deps, {"v0.1.0"})
    assert len(got) == 3, got
    assert "0.2.0-SNAPSHOT (provided): helix-plugin-core v0.2.0 isn't released" in got[0], got
    assert got[1].startswith("com.example:lib:1.0-SNAPSHOT (compile)"), got
    assert problems(deps[:1] + deps[5:], {"v0.1.0"}) == []
    assert len(problems(deps[:2], {"v0.1.0", "v0.2.0"})) == 0
    print("self-test passed")


def main():
    if sys.argv[1:] == ["--self-test"]:
        self_test()
        return 0
    released = set(os.environ.get("HELIX_PLUGIN_CORE_RELEASES", "").split())
    with open(sys.argv[1], encoding="utf-8") as f:
        found = problems(f.readlines(), released)
    for p in found:
        print("::error::" + p)
    if found:
        print(f"Refused: {len(found)} unreleased dependenc{'y' if len(found) == 1 else 'ies'}")
        return 1
    print("No unreleased dependency")
    return 0


if __name__ == "__main__":
    sys.exit(main())
