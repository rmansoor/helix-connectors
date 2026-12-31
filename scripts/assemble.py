#!/usr/bin/env python3
"""Lays out a connector module's package part, server/, and checks its licences (CWBA-630). Run by the build.

  assemble.py --module connectors/<m> --lib target/connector-lib --out target/server [--extra=|CDDL-1.1]

For every folder src/main/connector/<id>/ (connector.json, icon.svg): server/connectors/<id>/ gets those files, the
jars from --lib in lib/ (none for a customer-installed driver: then only the module's own jar, below) and the module's
licenses/ folder. The manifest's provides.connectors must name exactly those ids. Then check-licences.py runs on each connector.

A module with code of its own (src/main/java, for example a driver wrapper) gets it as lib/helix-<module>-connector.jar,
from target/classes, with the repository's LICENSE (Apache-2.0) as its licence text, and listed in target/bom.json
(made just before this, in the same phase) with its SHA-256.
"""
import argparse
import hashlib
import json
import pathlib
import shutil
import subprocess
import sys
import zipfile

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
    own = own_jar(module, out)
    if own:
        list_in_sbom(module, own)
    status = 0
    for cid in ids:
        src = module / "src/main/connector" / cid
        dst = out / "connectors" / cid
        shutil.copytree(src, dst)
        desc = json.loads((dst / "connector.json").read_text(encoding="utf-8"))
        if desc.get("id") != cid:
            print(f"src/main/connector/{cid}/connector.json has id {desc.get('id')}", file=sys.stderr)
            return 1
        customer = desc.get("driver", {}).get("source") == "customer"
        # a customer-installed driver's connector carries no driver, only its own code (a wrapper), if any
        ship = ([] if customer else jars) + ([own] if own else [])
        if ship:
            (dst / "lib").mkdir()
            for j in ship:
                shutil.copy(j, dst / "lib" / j.name)
        if (module / "licenses").is_dir():
            shutil.copytree(module / "licenses", dst / "licenses")
        if own and (dst / "lib").is_dir():
            (dst / "licenses").mkdir(exist_ok=True)
            shutil.copy(HERE.parent / "LICENSE", dst / "licenses" / (own.stem + "-LICENSE.txt"))
        r = subprocess.run([sys.executable, str(HERE / "check-licences.py"), "--connector", str(dst), "--module",
                            str(module), f"--extra={a.extra}"])
        status = status or r.returncode
    if status == 0:
        print(f"Assembled {len(ids)} connector(s): {', '.join(ids)}")
    return status


def list_in_sbom(module, jar):
    bom = module / "target" / "bom.json"
    if not bom.is_file():
        return
    doc = json.loads(bom.read_text(encoding="utf-8"))
    meta = doc.get("metadata", {}).get("component", {})
    name = jar.stem
    comps = [c for c in doc.get("components", []) if c.get("name") != name]
    comps.append({"type": "library", "group": meta.get("group", "com.crosswalkdata.helix.connectors"), "name": name,
                  "version": meta.get("version", ""), "description": "Helix's own code in this connector package",
                  "hashes": [{"alg": "SHA-256", "content": hashlib.sha256(jar.read_bytes()).hexdigest()}],
                  "licenses": [{"license": {"id": "Apache-2.0"}}]})
    doc["components"] = comps
    bom.write_text(json.dumps(doc, indent=2) + "\n", encoding="utf-8")


def own_jar(module, out):
    """The module's own classes as one jar next to out/, or None when it has none."""
    classes = module / "target" / "classes"
    files = sorted(p for p in classes.rglob("*") if p.is_file()) if classes.is_dir() else []
    if not any(p.suffix == ".class" for p in files):
        return None
    jar = out.parent / f"helix-{module.resolve().name}-connector.jar"
    with zipfile.ZipFile(jar, "w", zipfile.ZIP_DEFLATED) as z:
        z.writestr("META-INF/MANIFEST.MF", "Manifest-Version: 1.0\n")
        for p in files:
            info = zipfile.ZipInfo(p.relative_to(classes).as_posix(), date_time=(2026, 1, 1, 0, 0, 0))
            info.compress_type = zipfile.ZIP_DEFLATED
            z.writestr(info, p.read_bytes())
    return jar


if __name__ == "__main__":
    sys.exit(main())
