#!/usr/bin/env python3
"""CWBA-1106: fails a release whose connector ran no conformance-kit test, or whose signed package wasn't checked.

Reads connectors/<id>/target/failsafe-reports/TEST-*.xml after the kit step. Every connector runs at least
PackageConformanceIT (the kit's package checks, no database); a connector whose own kit test needs a database CI doesn't
have runs only those. With --signed, the signature test must have run and passed, not been skipped.

usage: check-kit-ran.py <connector-id> [--signed]
"""
import glob
import sys
import xml.etree.ElementTree as ET

SIGNATURE_TEST = "packageIsSigned"


def main(argv):
    if not argv or argv[0].startswith("-"):
        print(__doc__.strip().splitlines()[-1], file=sys.stderr)
        return 2
    cid, signed = argv[0], "--signed" in argv[1:]
    reports = sorted(glob.glob(f"connectors/{cid}/target/failsafe-reports/TEST-*.xml"))
    ran, skipped, signature = 0, 0, None
    for path in reports:
        root = ET.parse(path).getroot()
        for case in root.iter("testcase"):
            kind = "ran"
            if case.find("skipped") is not None:
                kind = "skipped"
            elif case.find("failure") is not None or case.find("error") is not None:
                kind = "failed"
            if kind == "skipped":
                skipped += 1
            else:
                ran += 1
            if case.get("name", "").startswith(SIGNATURE_TEST):
                signature = kind
    print(f"{cid}: {ran} kit tests ran, {skipped} skipped, in {len(reports)} report(s)")
    if ran == 0:
        print(f"::error::{cid} ran no conformance-kit test. Every connector runs PackageConformanceIT "
              f"(connector-parent, profile connector); check that the kit step ran failsafe for it.")
        return 1
    if signed and signature != "ran":
        print(f"::error::{cid}'s package is signed, but the kit's signature check "
              f"{'did not run' if signature is None else 'was ' + signature}.")
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
