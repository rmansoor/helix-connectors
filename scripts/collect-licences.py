#!/usr/bin/env python3
"""Fills a connector module's licenses/ folder with the licence and NOTICE texts of the jars it bundles.

    scripts/collect-licences.py connectors/<id>        (after: mvn -pl connectors/<id> -am package -DskipTests)

For each jar in target/connector-lib it writes, unless the file is already there:
  <base>-LICENSE.txt   the licence text the jar carries (META-INF/LICENSE*), else the one in its sources jar on Maven
                       Central, else, for an Apache-2.0 jar, the Apache-2.0 text with a line naming the jar;
  <base>-NOTICE.txt    the jar's own NOTICE, when it has one (Apache-2.0 section 4(d): it must be passed on).
A BSD or MIT jar with no text anywhere is listed for a person to add: those texts carry the authors' copyright line, so
a generic text is not enough. Read what this writes before committing it; scripts/check-licences.py checks the result
at build time.
"""
import io
import pathlib
import re
import sys
import urllib.request
import zipfile

ROOT = pathlib.Path(__file__).resolve().parent.parent
LICENCE_NAMES = re.compile(r"(^|/)(LICEN[SC]E|COPYING)([._-][^/]*)?$", re.I)
NOTICE_NAMES = re.compile(r"(^|/)NOTICE([._-][^/]*)?$", re.I)
APACHE = re.compile(r"apache", re.I)
CENTRAL = "https://repo1.maven.org/maven2"


def base(jar):
    m = re.match(r"^(.*?)-\d", jar)
    return (m.group(1) if m else jar[:-4]).lower()


def third_party(module):
    """jar file name prefix (artifact-version) -> (licence names, group:artifact:version), from license-maven-plugin."""
    out = {}
    f = module / "target" / "THIRD-PARTY.txt"
    if not f.is_file():
        return out
    for line in f.read_text(encoding="utf-8").splitlines():
        m = re.match(r"\s*((?:\([^)]*\)\s*)+).*?\(([^:() ]+):([^:() ]+):([^ )]+)", line)
        if m:
            licences = re.findall(r"\(([^)]*)\)", m.group(1))
            g, a, v = m.group(2), m.group(3), m.group(4)
            out[f"{a}-{v}"] = (licences, f"{g}:{a}:{v}")
    return out


def texts_in(data):
    lic, notice = [], []
    with zipfile.ZipFile(io.BytesIO(data)) as z:
        for n in sorted(z.namelist()):
            if n.endswith("/") or n.endswith(".class"):
                continue
            if LICENCE_NAMES.search(n):
                lic.append((n, z.read(n).decode("utf-8", "replace")))
            elif NOTICE_NAMES.search(n):
                notice.append((n, z.read(n).decode("utf-8", "replace")))
    return lic, notice


def sources_jar(gav):
    g, a, v = gav.split(":")
    url = f"{CENTRAL}/{g.replace('.', '/')}/{a}/{v}/{a}-{v}-sources.jar"
    try:
        with urllib.request.urlopen(url, timeout=60) as r:
            return url, r.read()
    except Exception:
        return url, None


def joined(parts):
    return "\n\n".join(f"==== {n}\n{t.strip()}" for n, t in parts) + "\n"


def main():
    if len(sys.argv) != 2:
        sys.exit(__doc__)
    module = pathlib.Path(sys.argv[1]).resolve()
    lib = module / "target" / "connector-lib"
    lic = module / "licenses"
    lic.mkdir(exist_ok=True)
    known = third_party(module)
    apache_text = (ROOT / "LICENSE").read_text(encoding="utf-8")
    manual = []
    for jar in sorted(p.name for p in lib.glob("*.jar")):
        b = base(jar)
        target = lic / f"{b}-LICENSE.txt"
        info = next((v for k, v in known.items() if jar.startswith(k)), ([], ""))
        licences, gav = info
        lic_texts, notices = texts_in((lib / jar).read_bytes())
        where = f"inside {jar}"
        if not lic_texts and gav:
            url, data = sources_jar(gav)
            if data:
                lic_texts, src_notices = texts_in(data)
                notices = notices or src_notices
                where = f"in its sources jar, {url}"
        if notices and not (lic / f"{b}-NOTICE.txt").exists():
            (lic / f"{b}-NOTICE.txt").write_text(f"NOTICE of {gav or jar}, as {where}:\n\n" + joined(notices),
                                                 encoding="utf-8")
        if target.exists() or any(p.name.lower().startswith(b) and "licen" in p.name.lower() for p in lic.iterdir()):
            continue
        head = f"{gav or jar}: {', '.join(licences) or 'licence from its POM unknown'}.\n"
        if lic_texts:
            target.write_text(head + f"The licence text below is {where}.\n\n" + joined(lic_texts), encoding="utf-8")
            print(f"{jar}: text {where}")
        elif any(APACHE.search(x) for x in licences):
            target.write_text(head + "The jar carries no licence text; its POM names the Apache License 2.0, "
                              "whose text follows.\n\n" + apache_text, encoding="utf-8")
            print(f"{jar}: Apache-2.0 text (its POM)")
        else:
            manual.append(f"{jar} ({', '.join(licences) or '?'}; {gav or 'no coordinates'})")
    if manual:
        print("Add these texts by hand, with the authors' copyright line, from the project's own repository:")
        for m in manual:
            print("  " + m)
        sys.exit(1)


if __name__ == "__main__":
    main()
