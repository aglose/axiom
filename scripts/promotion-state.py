"""Authenticate nothing: only a trusted default-branch job can publish a cache.
Checksums catch partial and corrupted restores. Persist no raw launch metadata.
"""
import base64
import hashlib
import os
from pathlib import Path
import sys


def add_file(digest, path):
    if path.is_symlink() or not path.is_file():
        raise ValueError(f"Not a regular file: {path}")
    with path.open("rb") as source:
        while chunk := source.read(1 << 20):
            digest.update(chunk)


def inventory_key(manifest):
    # Only ordinary JVM discovery qualifies. Fingerprint task definitions,
    # test outputs (including generated classes), and the capture tool.
    digest = hashlib.sha256()
    for name in ("IN_TARGET", "IN_TEST_TASKS", "IN_GRADLE_ARGS", "AXIOM_PACKAGES", "AXIOM_ISOLATION"):
        digest.update((name + "=" + os.getenv(name, "") + "\0").encode())
    add_file(digest, Path(os.environ["AXIOM_HOME"]) / "libexec/axiom-agent-all.jar")
    add_file(digest, manifest)
    roots = set()
    for row in manifest.read_text().splitlines():
        launch = base64.b64decode(row.split("\t")[6], validate=True).decode()
        for line in launch.splitlines():
            if line.startswith("testClassesDir="):
                roots.add(Path(line.split("=", 1)[1]))
    if not any(root.is_dir() for root in roots):
        raise ValueError("No test outputs")
    for root in sorted(roots):
        if root.is_symlink():
            raise ValueError("Linked test output")
        if not root.exists():
            continue
        def abort(error):
            raise error
        for directory, dirs, files in os.walk(root, onerror=abort):
            dirs.sort()
            if any((Path(directory) / entry).is_symlink() for entry in dirs):
                raise ValueError("Linked test output directory")
            for name in sorted(files):
                path = Path(directory) / name
                digest.update(f"{path}\0{path.stat().st_size}\0".encode())
                add_file(digest, path)
    return digest.hexdigest()


def bundle(directory):
    names = ["revision", "golden.axb", "inventory"]
    names += ["baseline.json", "deps.json"] if os.environ["IN_MODE"] == "apksim-promote" else ["inputs"]
    for name in names:
        digest = hashlib.sha256()
        add_file(digest, directory / name)
        print(digest.hexdigest(), name)


if __name__ == "__main__":
    path = Path(sys.argv[2])
    if sys.argv[1] == "bundle":
        bundle(path)
    else:
        try:
            print(inventory_key(path))
        except (OSError, ValueError, IndexError):
            print("No reusable inventory fingerprint", file=sys.stderr)
