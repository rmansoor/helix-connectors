#!/usr/bin/env python3
"""CWBA-1106: fails a release whose connector ran no conformance-kit test, or whose signed package wasn't checked.

Reads connectors/<id>/target/failsafe-reports/TEST-*.xml after the kit step. Every connector runs at least
PackageConformanceIT (the kit's package checks, no database); a connector whose own kit test needs a database CI doesn't
have runs only those. With --signed, the signature test must have run and passed, not been skipped.

With --database <db> (CWBA-1244: a module whose ci.json lists several databases, one CI job each), the kit test of that
database must have run: a test class whose name starts with the database's name (CockroachdbConformanceIT for
cockroachdb, PostgresqlConformanceIT for postgres), and no other database's kit test may have run against it.

The signature test (packageIsSigned) is in PackageConformanceIT and in every database's kit class, and a database's
class is all skipped in the other database's pass. So with --signed the check counts every run of it: one failure
fails, and at least one must have run; with --database, it must have run in that database's own kit class.

A release with several databases keeps each pass's reports in connectors/<id>/target/kit-passes/<db>/ (CWBA-1244);
without --database the check reads those and the current failsafe-reports together.

usage: check-kit-ran.py <connector-id> [--signed] [--database <db>]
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
    database = None
    if "--database" in argv[1:]:
        i = argv.index("--database")
        if i + 1 >= len(argv):
            print(__doc__.strip().splitlines()[-1], file=sys.stderr)
            return 2
        database = argv[i + 1].lower()
    classes = {}
    reports = sorted(glob.glob(f"connectors/{cid}/target/failsafe-reports/TEST-*.xml"))
    if database is None:
        reports += sorted(glob.glob(f"connectors/{cid}/target/kit-passes/*/TEST-*.xml"))
    ran, skipped = 0, 0
    signatures = []  # (class name, ran/skipped/failed), every run of the signature test
    for path in reports:
        root = ET.parse(path).getroot()
        for case in root.iter("testcase"):
            kind = "ran"
            if case.find("skipped") is not None:
                kind = "skipped"
            elif case.find("failure") is not None or case.find("error") is not None:
                kind = "failed"
            if kind != "skipped" and not case.get("classname", "").endswith(".PackageConformanceIT"):
                name = case.get("classname", "").rsplit(".", 1)[-1]
                classes[name] = classes.get(name, 0) + 1
            if kind == "skipped":
                skipped += 1
            else:
                ran += 1
            if case.get("name", "").startswith(SIGNATURE_TEST):
                signatures.append((case.get("classname", "").rsplit(".", 1)[-1], kind))
    print(f"{cid}: {ran} kit tests ran, {skipped} skipped, in {len(reports)} report(s)")
    if ran == 0:
        print(f"::error::{cid} ran no conformance-kit test. Every connector runs PackageConformanceIT "
              f"(connector-parent, profile connector); check that the kit step ran failsafe for it.")
        return 1
    if database is not None:
        own = [c for c in classes if c.lower().startswith(database)]
        other = [c for c in classes if not c.lower().startswith(database)]
        if not own:
            print(f"::error::{cid} ran no kit test of the database {database}: no test class named "
                  f"{database.capitalize()}...ConformanceIT ran (check its @EnabledIfEnvironmentVariable and KIT_DB_KIND).")
            return 1
        if other:
            print(f"::error::{cid}: kit tests of another database ran against {database}: {', '.join(sorted(other))}")
            return 1
        print(f"{cid}: {database}'s kit ran ({', '.join(sorted(own))})")
    if database is not None:
        signatures = [(c, k) for c, k in signatures if c.lower().startswith(database)]
    kinds = {k for _, k in signatures}
    signature = "failed" if "failed" in kinds else "ran" if "ran" in kinds else "skipped" if kinds else None
    if signed and signature != "ran":
        print(f"::error::{cid}'s package is signed, but the kit's signature check "
              f"{'did not run' if signature is None else 'was ' + signature}.")
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
