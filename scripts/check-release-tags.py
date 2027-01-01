#!/usr/bin/env python3
# SPDX-FileCopyrightText: 2026 CrossWalk Data
# SPDX-License-Identifier: LicenseRef-CrossWalk-Proprietary
"""Each release tag names the version the connector's pom has at that commit (CWDI-609).

usage: check-release-tags.py [--self-test]        run in a clone with its tags

A connector is released with a tag <family>/vX.Y.Z on the release commit (see RELEASING.md). The pom of the connector
(connectors/<family>/pom.xml) is the source of truth for its version, so at the tagged commit its <version> must be
X.Y.Z. A tag for a family that has no connectors/<family>/pom.xml at that commit, or whose pom says another version,
fails. Tags that do not look like <family>/vX.Y.Z (other tag formats, pre-releases with a suffix are checked the same
way) are reported and ignored. No version file is added and no tag format changes.
"""
import re
import subprocess
import sys
import xml.etree.ElementTree as ET

TAG = re.compile(r'^([a-z0-9][a-z0-9-]*)/v(\d+\.\d+\.\d+(?:-[0-9A-Za-z.-]+)?)$')
NS = {'m': 'http://maven.apache.org/POM/4.0.0'}


def git(*args):
    return subprocess.run(['git', *args], capture_output=True, text=True)


def pom_version(xml_text):
    root = ET.fromstring(xml_text)
    v = root.find('m:version', NS)
    if v is None:  # inherited from the parent
        v = root.find('m:parent/m:version', NS)
    return v.text.strip() if v is not None and v.text else None


def check(tags, show):
    """tags: iterable of tag names; show(tag, path) -> file text or None. Returns (checked, problems, ignored)."""
    checked, problems, ignored = 0, [], []
    for tag in sorted(tags):
        m = TAG.match(tag)
        if not m:
            ignored.append(tag)
            continue
        family, version = m.groups()
        text = show(tag, 'connectors/%s/pom.xml' % family)
        checked += 1
        if text is None:
            problems.append('%s: connectors/%s/pom.xml does not exist at that tag' % (tag, family))
            continue
        found = pom_version(text)
        if found != version:
            problems.append('%s: the pom at the tag says %s, the tag says %s' % (tag, found, version))
    return checked, problems, ignored


def self_test():
    poms = {('a/v1.2.3', 'connectors/a/pom.xml'): '<project xmlns="http://maven.apache.org/POM/4.0.0"><version>1.2.3</version></project>',
            ('a/v1.2.4', 'connectors/a/pom.xml'): '<project xmlns="http://maven.apache.org/POM/4.0.0"><version>1.2.5</version></project>',
            ('b/v0.1.0', 'connectors/b/pom.xml'): '<project xmlns="http://maven.apache.org/POM/4.0.0"><parent><version>0.1.0</version></parent></project>'}
    checked, problems, ignored = check(['a/v1.2.3', 'a/v1.2.4', 'b/v0.1.0', 'c/v1.0.0', 'v9.9.9', 'snapshot'], lambda t, p: poms.get((t, p)))
    assert checked == 4, checked
    assert len(problems) == 2 and 'a/v1.2.4' in problems[0] and 'c/v1.0.0' in problems[1], problems
    assert ignored == ['snapshot', 'v9.9.9'], ignored
    print('self-test ok')


if __name__ == '__main__':
    if '--self-test' in sys.argv:
        self_test()
        sys.exit(0)
    tags = git('tag', '--list').stdout.split()

    def show(tag, path):
        r = git('show', '%s:%s' % (tag, path))
        return r.stdout if r.returncode == 0 else None

    checked, problems, ignored = check(tags, show)
    print('%d release tags checked, %d problem(s); %d tag(s) not in the <family>/vX.Y.Z form ignored %s' % (checked, len(problems), len(ignored), ignored))
    for p in problems:
        print('  ' + p)
    sys.exit(1 if problems else 0)
