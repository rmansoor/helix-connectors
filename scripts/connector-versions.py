#!/usr/bin/env python3
# SPDX-FileCopyrightText: 2026 CrossWalk Data
# SPDX-License-Identifier: LicenseRef-CrossWalk-Proprietary
"""Keeps the modules that depend on a connector on that connector's version (CWBA-1367).

  connector-versions.py check                      every dependency on a connector module of this repository names
                                                   the version that module has now (what CI and the release run)
  connector-versions.py bump <id> <version>        sets that version in every dependency on connector-<id>
  connector-versions.py --self-test

A release changes only connectors/<id>/pom.xml. A module that depends on connector-<id> (extensions/duckdb) then asks
for a version that no longer exists, and the bot's commits start no CI, so main breaks unseen. `bump` runs in the
release workflow for the release version and again for the next snapshot; `check` runs there before the push, and in
build.yml on every pull request and push.

`bump` rewrites only the <version> text of a dependency, so comments and layout stay. It refuses a dependency that is
ahead of the new version, or whose version is a ${property}: a person set that on purpose.
"""
import os
import re
import sys
import xml.etree.ElementTree as ET

GROUP = "com.crosswalkdata.helix.connectors"
NS = {"m": "http://maven.apache.org/POM/4.0.0"}
DEP = re.compile(r"<dependency>.*?</dependency>", re.S)
VERSION = re.compile(r"^(\d+)\.(\d+)\.(\d+)(-SNAPSHOT)?$")


def poms(root):
    out = []
    for base, dirs, files in os.walk(root):
        dirs[:] = [d for d in dirs if d not in ("target", ".git", "node_modules")]
        if "pom.xml" in files:
            out.append(os.path.relpath(os.path.join(base, "pom.xml"), root))
    return sorted(out)


def text_of(node, tag):
    e = node.find("m:" + tag, NS)
    return e.text.strip() if e is not None and e.text else None


def modules(root, files):
    """artifactId -> (version, pom path) of every module of the reactor."""
    found = {}
    for rel in files:
        r = ET.parse(os.path.join(root, rel)).getroot()
        parent = r.find("m:parent", NS)
        version = text_of(r, "version") or (text_of(parent, "version") if parent is not None else None)
        found[text_of(r, "artifactId")] = (version, rel)
    return found


def dependencies(source):
    """(artifactId, version text or None, start, end of the version text) of each connector dependency in a pom."""
    for m in DEP.finditer(source):
        block = m.group(0)
        if f"<groupId>{GROUP}</groupId>" not in block:
            continue
        a = re.search(r"<artifactId>([^<]+)</artifactId>", block)
        v = re.search(r"<version>([^<]*)</version>", block)
        if a:
            yield (a.group(1).strip(), v.group(1).strip() if v else None,
                   m.start() + v.start(1) if v else None, m.start() + v.end(1) if v else None)


def check(root):
    files = poms(root)
    mods = modules(root, files)
    problems = []
    for rel in files:
        with open(os.path.join(root, rel), encoding="utf-8") as f:
            source = f.read()
        for artifact, version, _, _ in dependencies(source):
            if artifact not in mods or version is None:
                continue  # not a module of this repository, or the version is managed elsewhere
            want = mods[artifact][0]
            if version != want:
                problems.append(f"{rel}: depends on {artifact} {version}, but {mods[artifact][1]} is {want}")
    return problems


def parse(v):
    m = VERSION.match(v)
    return tuple(int(x) for x in m.groups()[:3]) if m else None


def bump(root, connector, new):
    artifact = f"connector-{connector}"
    own = os.path.join("connectors", connector, "pom.xml")
    if not os.path.isfile(os.path.join(root, own)):
        raise SystemExit(f"no {own}")
    if not parse(new):
        raise SystemExit(f"{new} is not X.Y.Z or X.Y.Z-SNAPSHOT")
    changed = []
    for rel in poms(root):
        if rel == own:
            continue
        path = os.path.join(root, rel)
        with open(path, encoding="utf-8") as f:
            source = f.read()
        edits = []
        for a, version, start, end in dependencies(source):
            if a != artifact:
                continue
            if version is None or parse(version) is None:
                raise SystemExit(f"{rel}: the version of {artifact} is {version!r}, not X.Y.Z[-SNAPSHOT]; change it by hand")
            if parse(version) > parse(new):
                raise SystemExit(f"{rel}: {artifact} is {version}, ahead of {new}; change it by hand")
            if version != new:
                edits.append((start, end))
        for start, end in sorted(edits, reverse=True):
            source = source[:start] + new + source[end:]
        if edits:
            with open(path, "w", encoding="utf-8") as f:
                f.write(source)
            changed.append(rel)
    return changed


def self_test():
    import shutil
    import tempfile

    def pom(artifact, version, deps=(), parent=None):
        p = (f"<parent><groupId>{GROUP}</groupId><artifactId>connector-parent</artifactId><version>0.1.0-SNAPSHOT</version></parent>"
             if parent else "")
        body = "".join(f"<dependency><groupId>{g}</groupId><artifactId>{a}</artifactId>{v}<scope>test</scope></dependency>"
                       for g, a, v in deps)
        ver = f"<version>{version}</version>" if version else ""
        return (f'<project xmlns="http://maven.apache.org/POM/4.0.0"><!-- keep --><modelVersion>4.0.0</modelVersion>{p}'
                f"<artifactId>{artifact}</artifactId>{ver}<dependencies>{body}</dependencies></project>")

    def tree(files):
        d = tempfile.mkdtemp()
        for rel, content in files.items():
            os.makedirs(os.path.dirname(os.path.join(d, rel)), exist_ok=True)
            with open(os.path.join(d, rel), "w", encoding="utf-8") as f:
                f.write(content)
        return d

    dep = lambda a, v: (GROUP, a, f"<version>{v}</version>")
    base = {
        "connector-parent/pom.xml": pom("connector-parent", "0.1.0-SNAPSHOT"),
        "connectors/duckdb/pom.xml": pom("connector-duckdb", "0.1.4-SNAPSHOT", parent=True),
        "connectors/files/pom.xml": pom("connector-files", "0.2.0-SNAPSHOT", parent=True),
        "extensions/duckdb/pom.xml": pom("connector-duckdb-extensions", None, [dep("connector-duckdb", "0.1.4-SNAPSHOT")], parent=True),
        "target/x/pom.xml": pom("junk", "9.9.9", [dep("connector-duckdb", "0.0.1")]),
    }
    d = tree(base)
    assert check(d) == [], check(d)
    # a release moved the connector, and the dependant is stale
    stale = dict(base, **{"connectors/duckdb/pom.xml": pom("connector-duckdb", "0.1.5-SNAPSHOT", parent=True)})
    d = tree(stale)
    got = check(d)
    assert len(got) == 1 and "extensions/duckdb/pom.xml" in got[0] and "0.1.4-SNAPSHOT" in got[0] and "0.1.5-SNAPSHOT" in got[0], got
    # bump fixes it, keeps the rest of the file, and changes nothing else
    assert bump(d, "duckdb", "0.1.5-SNAPSHOT") == ["extensions/duckdb/pom.xml"]
    assert check(d) == []
    assert "<!-- keep -->" in open(os.path.join(d, "extensions/duckdb/pom.xml")).read()
    assert bump(d, "duckdb", "0.1.5-SNAPSHOT") == []          # again: nothing to do
    assert bump(d, "files", "0.2.0") == []                    # a connector nobody depends on
    # release version, then the next snapshot
    assert bump(d, "duckdb", "0.1.5") == ["extensions/duckdb/pom.xml"]
    assert bump(d, "duckdb", "0.1.6-SNAPSHOT") == ["extensions/duckdb/pom.xml"]
    # a dependant ahead of the release, a property, and a missing connector are refused
    for deps, why in (([dep("connector-duckdb", "0.2.0-SNAPSHOT")], "ahead"), ([dep("connector-duckdb", "${duckdb.version}")], "not X.Y.Z")):
        files = dict(base, **{"extensions/duckdb/pom.xml": pom("connector-duckdb-extensions", None, deps, parent=True)})
        try:
            bump(tree(files), "duckdb", "0.1.5")
        except SystemExit as e:
            assert why in str(e), e
        else:
            raise AssertionError("expected a refusal: " + why)
    try:
        bump(d, "nope", "1.0.0")
    except SystemExit as e:
        assert "no connectors/nope/pom.xml" in str(e)
    else:
        raise AssertionError("expected a refusal for a missing connector")
    # a dependency on something that is not a module here, or with a managed version, is not checked
    files = dict(base, **{"extensions/duckdb/pom.xml": pom("connector-duckdb-extensions", None,
                          [dep("connector-other", "1.0.0"), (GROUP, "connector-duckdb", "")], parent=True)})
    assert check(tree(files)) == []
    for p in (d,):
        shutil.rmtree(p, ignore_errors=True)
    print("self-test passed")


def main(argv):
    root = os.getcwd()
    if argv == ["--self-test"]:
        self_test()
        return 0
    if argv == ["check"]:
        found = check(root)
        for p in found:
            print("::error::" + p)
        if found:
            print(f"Refused: {len(found)} dependenc{'y' if len(found) == 1 else 'ies'} on a connector version that is not the module's own")
            return 1
        print("Every dependency on a connector module names that module's version")
        return 0
    if len(argv) == 3 and argv[0] == "bump":
        changed = bump(root, argv[1], argv[2])
        print(f"connector-{argv[1]} {argv[2]}: " + (", ".join(changed) if changed else "no dependant to change"))
        return 0
    print(__doc__)
    return 2


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
