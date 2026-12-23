#!/usr/bin/env python3
"""Lays out a connector module's package part, server/, and checks its licences (CWBA-630). Run by the build.

  assemble.py --module connectors/<m> --lib target/connector-lib --out target/server [--extra=|CDDL-1.1]

For every folder src/main/connector/<id>/ (connector.json, icon.svg): server/connectors/<id>/ gets those files, the
jars from --lib in lib/ (none for a customer-installed driver) and the module's licenses/ folder. The manifest's
provides.connectors must name exactly those ids. Then check-licences.py runs on each connector.
"""
import argparse
import json
import pathlib
import shutil
import subprocess
import sys

HERE = pathlib.Path(__file__).resolve().parent


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--module", required=True)
    ap.add_argument("--lib", required=True)
    ap.add_argument("--out", required=True)
    ap.add_argument("--extra", default="")
    a = ap.parse_args()
    module = pathlib.Path(a.module)
    out = pathlib.Path(a.out)
    lib = pathlib.Path(a.lib)
    if out.exists():
        shutil.rmtree(out)
    (out / "connectors").mkdir(parents=True)
    shutil.copy(module / "src/main/hpk/plugin.xml", out / "plugin.xml")
    manifest = json.loads((module / "src/main/hpk/helix-plugin.json").read_text(encoding="utf-8"))
    provided = set(manifest.get("provides", {}).get("connectors", []))
    ids = sorted(p.name for p in (module / "src/main/connector").iterdir() if p.is_dir())
    if set(ids) != provided:
        print(f"helix-plugin.json provides.connectors {sorted(provided)} must equal the folders in "
              f"src/main/connector/ {ids}", file=sys.stderr)
        return 1
    jars = sorted(lib.glob("*.jar")) if lib.is_dir() else []
    status = 0
    for cid in ids:
        src = module / "src/main/connector" / cid
        dst = out / "connectors" / cid
        shutil.copytree(src, dst)
        desc = json.loads((dst / "connector.json").read_text(encoding="utf-8"))
        if desc.get("id") != cid:
            print(f"src/main/connector/{cid}/connector.json has id {desc.get('id')}", file=sys.stderr)
            return 1
        if desc.get("driver", {}).get("source") != "customer":
            (dst / "lib").mkdir()
            for j in jars:
                shutil.copy(j, dst / "lib" / j.name)
        if (module / "licenses").is_dir():
            shutil.copytree(module / "licenses", dst / "licenses")
        r = subprocess.run([sys.executable, str(HERE / "check-licences.py"), "--connector", str(dst), "--module",
                            str(module), f"--extra={a.extra}"])
        status = status or r.returncode
    if status == 0:
        print(f"Assembled {len(ids)} connector(s): {', '.join(ids)}")
    return status


if __name__ == "__main__":
    sys.exit(main())
