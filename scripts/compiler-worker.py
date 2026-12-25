#!/usr/bin/env python3
"""Gradle command for a dedicated trusted Linux or Mac compilation worker."""
import fcntl
import hashlib
import os
from pathlib import Path
import subprocess
import sys


def fingerprint():
    digest = hashlib.sha256()
    java_home = os.getenv("JAVA_HOME")
    java = str(Path(java_home, "bin/java")) if java_home else "java"
    digest.update(subprocess.check_output([java, "-version"], stderr=subprocess.STDOUT))
    digest.update(str(Path.cwd()).encode())
    for name in ("JAVA_HOME", "AXIOM_GRADLE", "AXIOM_TOOLCHAIN_ID", "GRADLE_OPTS", "JAVA_TOOL_OPTIONS"):
        digest.update((name + "=" + os.getenv(name, "") + "\0").encode())
    # Include uncommitted edits and removals, without hashing ordinary source on every build.
    paths = subprocess.check_output(["git", "ls-files", "-coz", "--exclude-standard"])
    for file in sorted(paths.split(b"\0")):
        if not file:
            continue
        path = Path(os.fsdecode(file))
        if set(path.parts) & {"build", ".gradle", ".kotlin"}:
            continue
        if (path.name.endswith((".gradle", ".gradle.kts", ".toml")) or path.name == "gradle.properties"
                or set(path.parts) & {"buildSrc", "build-logic", "gradle", "processor", "processors"}):
            if path.is_file():
                digest.update(file + b"\0")
                digest.update(hashlib.sha256(path.read_bytes()).digest())
    return digest.hexdigest()


def main():
    if os.getenv("GITHUB_ACTIONS") and not (
        os.getenv("GITHUB_EVENT_NAME") == "push"
        and os.getenv("GITHUB_REF") == "refs/heads/" + os.getenv("AXIOM_TRUSTED_BRANCH", "main")
    ):
        sys.exit("Use an ephemeral runner for untrusted builds")
    if not os.getenv("AXIOM_COMPILER_HOME"):
        sys.exit("Set AXIOM_COMPILER_HOME to an empty dedicated Gradle user home outside the checkout")
    home = Path(os.environ["AXIOM_COMPILER_HOME"]).resolve()
    if home == Path.cwd() or Path.cwd() in home.parents or home == Path.home() / ".gradle":
        sys.exit("Refusing a shared or in-checkout compiler home")
    home.mkdir(parents=True, exist_ok=True, mode=0o700)
    marker = home / ".axiom-worker"
    if not marker.exists() and any(home.iterdir()):
        sys.exit("Refusing to take over a nonempty Gradle user home")
    os.environ["GRADLE_USER_HOME"] = str(home)
    gradle = os.getenv("AXIOM_GRADLE", "./gradlew")
    with marker.open("a+") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        lock.seek(0)
        old = lock.read()
        key = fingerprint()
        if old != key:
            if old:
                print("Restarting dedicated worker after configuration or toolchain change", flush=True)
                subprocess.run([gradle, "--stop"], check=True)
            lock.truncate(0)
            lock.write(key)
            lock.flush()
        # One bounded JVM, with Kotlin compiled in the Gradle daemon. Gradle's
        # own incremental compiler and task input checks still run on every edit.
        return subprocess.call([gradle, *sys.argv[1:], "--daemon",
                                "-Dorg.gradle.daemon.idletimeout=120000",
                                "-Dorg.gradle.jvmargs=-Xmx1g -XX:MaxMetaspaceSize=512m",
                                "-Pkotlin.compiler.execution.strategy=in-process"])


if __name__ == "__main__":
    sys.exit(main())
