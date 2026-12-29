#!/usr/bin/env python3
"""Build, preview, and deploy the Axiomatic documentation site (https://axiom-ci.web.app).

Usage:
  scripts/docs-site.py            # build static site into work/site/out
  scripts/docs-site.py --serve    # local preview at http://localhost:8000
  scripts/docs-site.py --deploy   # build and deploy to Firebase Hosting (project axiom-ci)
"""

import argparse
import os
import shutil
import subprocess
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
WORK = os.path.join(ROOT, "work", "site")
FIREBASE_PROJECT = "axiom-ci"
VERSION = "0.16.0"


def find_zensical():
    candidates = [
        os.path.join(ROOT, "work", "site-venv", "bin", "zensical"),
        os.path.expanduser("~/apksim/work/site-venv/bin/zensical"),
        shutil.which("zensical"),
    ]
    for c in candidates:
        if c and os.path.isfile(c):
            return c
    sys.exit(
        "docs-site: zensical not found. Install it with:\n"
        "  python3 -m venv work/site-venv && work/site-venv/bin/pip install -r website/requirements.txt"
    )


def assemble():
    docs_dst = os.path.join(WORK, "docs")
    out_dst = os.path.join(WORK, "out")
    if os.path.exists(WORK):
        shutil.rmtree(WORK)
    os.makedirs(docs_dst, exist_ok=True)

    shutil.copytree(os.path.join(ROOT, "website", "overrides"), os.path.join(WORK, "overrides"))

    # Copy shared site assets
    shutil.copytree(
        os.path.join(ROOT, "website", "assets"),
        os.path.join(docs_dst, "site-assets"),
        dirs_exist_ok=True,
    )

    # Copy architecture SVG diagram so markdown pages can reference architecture.svg directly
    arch_svg = os.path.join(ROOT, "docs", "architecture.svg")
    if os.path.isfile(arch_svg):
        shutil.copy2(arch_svg, os.path.join(docs_dst, "architecture.svg"))

    # Copy website/pages/*.md with @VERSION@ substitution
    pages_src = os.path.join(ROOT, "website", "pages")
    for fname in sorted(os.listdir(pages_src)):
        if not fname.endswith(".md"):
            continue
        with open(os.path.join(pages_src, fname), encoding="utf-8") as f:
            content = f.read().replace("@VERSION@", VERSION)
        with open(os.path.join(docs_dst, fname), "w", encoding="utf-8") as f:
            f.write(content)

    # Copy mkdocs.yml and firebase.json into WORK
    shutil.copy2(os.path.join(ROOT, "website", "mkdocs.yml"), os.path.join(WORK, "mkdocs.yml"))
    shutil.copy2(os.path.join(ROOT, "website", "firebase.json"), os.path.join(WORK, "firebase.json"))
    return out_dst


def main():
    parser = argparse.ArgumentParser(description="Build and deploy the Axiomatic documentation site.")
    parser.add_argument("--serve", action="store_true", help="Serve locally on http://localhost:8000")
    parser.add_argument("--deploy", action="store_true", help="Deploy built site to Firebase Hosting")
    args = parser.parse_args()

    zensical = find_zensical()
    assemble()

    if args.serve:
        sys.exit(subprocess.call([zensical, "serve", "-a", "127.0.0.1:8000"], cwd=WORK))

    rc = subprocess.call([zensical, "build"], cwd=WORK)
    if rc != 0:
        sys.exit(rc)
    print(f"[axiom-site] Built static site in {os.path.join(WORK, 'out')}")

    if args.deploy:
        firebase = shutil.which("firebase")
        if not firebase:
            sys.exit("docs-site: firebase CLI not found (npm install -g firebase-tools)")
        rc = subprocess.call(
            [firebase, "deploy", "--only", "hosting", "--project", FIREBASE_PROJECT],
            cwd=WORK,
        )
        sys.exit(rc)


if __name__ == "__main__":
    main()
