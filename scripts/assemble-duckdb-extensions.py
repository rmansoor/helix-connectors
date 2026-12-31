#!/usr/bin/env python3
"""Lays out the optional DuckDB extension packages, one per platform (CWBA-790).

  assemble-duckdb-extensions.py --version 0.1.0 --out extensions/duckdb/target/packages [--platforms linux_amd64,...]

For each platform: <out>/<platform>/helix-plugin.json (id connector-duckdb-extensions-<platform, "_" as "-">), server/plugin.xml,
server/extensions/<name>.duckdb_extension (DuckDB's signed builds, fetched and checked against the duckdb connector's
SHA-256 pins by fetch-duckdb-extensions.py), server/licenses/ (the texts of every part) and bom.json (every file with
its SHA-256). The Plugin Manager installs the server part as pentaho-solutions/system/<id>/, where the duckdb
connector looks for it.
"""
import argparse
import hashlib
import json
import pathlib
import shutil
import subprocess
import sys

HERE = pathlib.Path(__file__).resolve().parent
MODULE = HERE.parent / "extensions/duckdb"
PINS = json.loads((HERE.parent / "connectors/duckdb/src/main/resources/com/crosswalkdata/helix/connectors/duckdb/extensions.json")
                  .read_text(encoding="utf-8"))


def sha(p):
    return hashlib.sha256(p.read_bytes()).hexdigest()


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--version", required=True)
    ap.add_argument("--out", required=True)
    ap.add_argument("--platforms", default=",".join(sorted(PINS["extensions"])))
    a = ap.parse_args()
    out = pathlib.Path(a.out)
    cache = out.parent / "duckdb-extensions"
    for platform in a.platforms.split(","):
        subprocess.run([sys.executable, str(HERE / "fetch-duckdb-extensions.py"), "--platform", platform, "--out",
                        str(cache)], check=True)
        pid = "connector-duckdb-extensions-" + platform.replace("_", "-")  # plugin ids allow no "_"
        root = out / platform
        if root.exists():
            shutil.rmtree(root)
        server = root / "server"
        (server / "extensions").mkdir(parents=True)
        shutil.copytree(MODULE / "licenses", server / "licenses")
        (server / "plugin.xml").write_text(f'<plugin name="{pid}" title="DuckDB extensions ({platform})"/>\n',
                                           encoding="utf-8")
        components = []
        for name, pin in sorted(PINS["extensions"][platform].items()):
            src = cache / platform / f"{name}.duckdb_extension"
            if sha(src) != pin:
                sys.exit(f"{src}: not the pinned build")
            dst = server / "extensions" / src.name
            shutil.copy(src, dst)
            components.append({"type": "file", "name": f"duckdb-{name}", "version": PINS["duckdb"],
                               "hashes": [{"alg": "SHA-256", "content": pin}],
                               "licenses": [{"license": {"id": "MIT"}}],
                               "externalReferences": [{"type": "distribution", "url":
                                   f"https://extensions.duckdb.org/{PINS['duckdb']}/{platform}/{name}.duckdb_extension.gz"}]})
        manifest = {
            "manifestVersion": 1, "id": pid, "name": f"DuckDB extensions for {platform}",
            "description": (f"DuckDB {PINS['duckdb']}'s signed httpfs (S3), avro and iceberg extensions for {platform}, "
                            "pinned by SHA-256. The duckdb connector loads them for connections that ask for them; "
                            "nothing is downloaded at run time."),
            "version": a.version, "vendor": "Helix", "kind": "server", "license": "none",
            "requires": {"helix": ">=1.0.0-0 <2.0.0"}}
        (root / "helix-plugin.json").write_text(json.dumps(manifest, indent=2) + "\n", encoding="utf-8")
        bom = {"bomFormat": "CycloneDX", "specVersion": "1.5", "version": 1,
               "metadata": {"component": {"type": "application", "name": pid, "version": a.version}},
               "components": components}
        (root / "bom.json").write_text(json.dumps(bom, indent=2) + "\n", encoding="utf-8")
        print(f"{pid}: {root}")


if __name__ == "__main__":
    main()
