#!/usr/bin/env python3
"""Licence check of one connector's package part (CWBA-630), run by the build after lib/ is filled.

  check-licences.py --connector target/server/connectors/<id> --module connectors/<id> [--extra=|CDDL-1.1]

Fails when:
- a jar in lib/ is a driver Helix never ships (GPL, LGPL or vendor licence: those are customer-installed, CWBA-772);
- a jar in lib/ has no licence text in licenses/ (a file whose name starts with the jar's name without its version);
- the module allows an extra licence (licence.extra) that isn't an ASF Category-B licence, or licenses/EXCEPTIONS.md
  doesn't record it;
- licenses/EXCEPTIONS.md names a licence that isn't Category B, or whose text (licenses/<LICENCE-ID>.txt) is missing.

licenses/EXCEPTIONS.md records the unmodified third-party parts under EPL, MPL, CDDL or CC-BY that a vendor's own
Apache-2.0 driver bundles (user decision 2026-12-22), one table row each:

  | Part | Where | Licence taken | Other option not taken | Why it may ship |
"""
import argparse
import json
import pathlib
import re
import sys

# Category B (https://www.apache.org/legal/resolved.html): may ship unmodified, in binary form.
CATEGORY_B = {"EPL-1.0", "EPL-2.0", "MPL-1.1", "MPL-2.0", "CDDL-1.0", "CDDL-1.1", "CC-BY-2.5", "CC-BY-3.0",
              "CC-BY-4.0"}
# Drivers never bundled: their connectors use a customer-installed driver.
NEVER = re.compile(r"^(mysql-connector|mariadb-java-client|singlestore-jdbc|ojdbc|ucp|orai18n|ngdbc|jcc|db2jcc|"
                   r"terajdbc|tdgssconfig|x-pack-sql-jdbc|exasol-jdbc|jaybird|jtds|vertica-jdbc|athena-jdbc|"
                   r"sqljdbc|SparkJDBC|DatabricksJDBC|GoogleBigQueryJDBC|jconn|ifxjdbc|nzjdbc|iijdbc|intersystems-jdbc)",
                   re.I)


def base(jar):
    m = re.match(r"^(.*?)-\d", jar)
    return (m.group(1) if m else jar[:-4]).lower()


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--connector", required=True)
    ap.add_argument("--module", required=True)
    ap.add_argument("--extra", default="")
    a = ap.parse_args()
    cdir = pathlib.Path(a.connector)
    lib = cdir / "lib"
    lic = cdir / "licenses"
    errors = []
    texts = [p.name.lower() for p in lic.iterdir()] if lic.is_dir() else []
    jars = sorted(p.name for p in lib.glob("*.jar")) if lib.is_dir() else []
    for jar in jars:
        if NEVER.match(jar):
            errors.append(f"{jar}: this driver is never bundled (GPL, LGPL or vendor licence); make the connector's "
                          f"driver customer-installed (driver.source \"customer\")")
        if not any(t.startswith(base(jar)) for t in texts):
            errors.append(f"{jar}: no licence text in licenses/ (add {base(jar)}-LICENSE.txt)")
    extra = [x for x in a.extra.split("|") if x.strip()]
    recorded = []
    exc = lic / "EXCEPTIONS.md"
    if exc.is_file():
        for line in exc.read_text(encoding="utf-8").splitlines():
            cells = [c.strip() for c in line.strip().strip("|").split("|")]
            if not line.startswith("|") or len(cells) < 5 or cells[0] in ("Part", "") or set(cells[0]) <= {"-", " "}:
                continue
            recorded.append(cells[2])
            if cells[2] not in CATEGORY_B:
                errors.append(f"EXCEPTIONS.md: {cells[0]} is under {cells[2]}, which isn't an ASF Category-B licence")
            elif not any(t.startswith(cells[2].lower()) for t in texts):
                errors.append(f"EXCEPTIONS.md: no text for {cells[2]} in licenses/ (add {cells[2]}.txt)")
            if not cells[4]:
                errors.append(f"EXCEPTIONS.md: {cells[0]} has no reason")
    for x in extra:
        if x not in CATEGORY_B:
            errors.append(f"licence.extra allows {x}, which isn't an ASF Category-B licence")
        elif x not in recorded:
            errors.append(f"licence.extra allows {x}, but licenses/EXCEPTIONS.md records no part under it")
    desc = json.loads((cdir / "connector.json").read_text(encoding="utf-8"))
    customer = desc.get("driver", {}).get("source") == "customer"
    # the module's own code (a driver wrapper, Apache-2.0) is the only jar a customer-driver connector may carry
    own = f"helix-{pathlib.Path(a.module).resolve().name}-connector.jar"
    if customer and [j for j in jars if j != own]:
        errors.append("the driver is customer-installed, yet lib/ has jars: " + ", ".join(j for j in jars if j != own))
    if not jars and not customer and not (pathlib.Path(a.module) / "src/main/java").is_dir():
        errors.append("lib/ is empty: a bundled-driver connector needs its driver as a dependency")
    if errors:
        print("Licence check failed:\n  " + "\n  ".join(errors), file=sys.stderr)
        return 1
    print(f"Licence check: {len(jars)} jar(s) in lib/, each with a licence text"
          + (f"; Category-B parts recorded: {', '.join(sorted(set(recorded)))}" if recorded else ""))
    return 0


if __name__ == "__main__":
    sys.exit(main())
