#!/usr/bin/env python3
"""Fetches the vetted DuckDB extensions of one platform and checks each against its SHA-256 pin (CWBA-790).

  fetch-duckdb-extensions.py --platform linux_amd64 --out target/duckdb-extensions [--pins <extensions.json>]
  fetch-duckdb-extensions.py --platform current --out ...

The pins are the duckdb connector's own (connectors/duckdb/src/main/resources/.../extensions.json): the build of the
extension packages and the driver read the same file. A file already in --out with the right SHA-256 is kept; a
download whose SHA-256 differs fails, and nothing is written for it.
"""
import argparse
import gzip
import hashlib
import json
import pathlib
import platform as plat
import sys
import urllib.request

HERE = pathlib.Path(__file__).resolve().parent
PINS = HERE.parent / "connectors/duckdb/src/main/resources/com/crosswalkdata/helix/connectors/duckdb/extensions.json"


def current():
    s, m = plat.system().lower(), plat.machine().lower()
    x64, arm = m in ("x86_64", "amd64"), m in ("aarch64", "arm64")
    if s == "linux" and (x64 or arm):
        return "linux_amd64" if x64 else "linux_arm64"
    if s == "darwin" and arm:
        return "osx_arm64"
    if s == "windows" and x64:
        return "windows_amd64"
    sys.exit(f"no vetted DuckDB extensions for {s}/{m}")


def sha(data):
    return hashlib.sha256(data).hexdigest()


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--platform", required=True)
    ap.add_argument("--out", required=True)
    ap.add_argument("--pins", default=str(PINS))
    a = ap.parse_args()
    doc = json.loads(pathlib.Path(a.pins).read_text(encoding="utf-8"))
    p = current() if a.platform == "current" else a.platform
    pins = doc["extensions"].get(p)
    if not pins:
        sys.exit(f"no pins for {p}")
    out = pathlib.Path(a.out) / p
    out.mkdir(parents=True, exist_ok=True)
    for name, want in sorted(pins.items()):
        f = out / f"{name}.duckdb_extension"
        if f.is_file() and sha(f.read_bytes()) == want:
            print(f"{p}/{name}: kept")
            continue
        url = f"https://extensions.duckdb.org/{doc['duckdb']}/{p}/{name}.duckdb_extension.gz"
        req = urllib.request.Request(url, headers={"User-Agent": "helix-connectors-build"})
        with urllib.request.urlopen(req, timeout=300) as r:
            data = gzip.decompress(r.read())
        got = sha(data)
        if got != want:
            sys.exit(f"{url}: SHA-256 {got} isn't the pinned {want}; not written")
        f.write_bytes(data)
        print(f"{p}/{name}: fetched, SHA-256 matches")
    print(out)


if __name__ == "__main__":
    main()
