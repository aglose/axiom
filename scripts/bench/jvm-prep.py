#!/usr/bin/env python3
"""Compare fresh JVM selection processes on the same recorded Gradle build. See docs/jvm-prep-performance.md."""
import argparse
import csv
import os
import re
import shutil
import statistics
import subprocess
import sys
import time
import zipfile
from pathlib import Path


def fixture(repo):
    repo.mkdir()
    modules = range(32)
    (repo / "settings.gradle").write_text("rootProject.name='rates'\n" +
                                          "".join(f"include 'm{i}'\n" for i in modules))
    (repo / "build.gradle").write_text("""subprojects {
    apply plugin: 'java-library'
    repositories { mavenCentral() }
    dependencies { testImplementation 'junit:junit:4.13.2' }
    if (name != 'm0') dependencies { implementation project(':m0') }
    test { maxHeapSize='160m' }
}
""")
    for i in modules:
        package = f"rates.m{i}"
        src = repo / f"m{i}/src"
        main = src / "main/java" / package.replace(".", "/")
        tests = src / "test/java" / package.replace(".", "/")
        for directory in (main, tests):
            directory.mkdir(parents=True)
        for j in range(100):
            methods = "".join(f"public static int price{k}(int n) {{ return n + {k}; }}\n" for k in range(8))
            checks = "".join(f"@org.junit.Test public void check{k}() "
                             f"{{org.junit.Assert.assertEquals({k+1}, Price{j}.price{k}(1));}}\n" for k in range(3))
            (main / f"Price{j}.java").write_text(f"package {package};\npublic class Price{j} {{\n{methods}}}\n")
            (tests / f"Price{j}Test.java").write_text(f"package {package};\npublic class Price{j}Test {{\n{checks}}}\n")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("work", type=Path, help="new output directory")
    parser.add_argument("before", type=Path, help="baseline shadow JAR")
    parser.add_argument("after", type=Path, help="candidate shadow JAR")
    parser.add_argument("--prepared", type=Path, help="reuse sample, baseline and primed caches from a previous run")
    parser.add_argument("--pairs", type=int, default=7)
    parser.add_argument("--history", type=int, default=750, help="previous versions of a 100-class JAR")
    args = parser.parse_args()
    if args.pairs < 1 or args.history < 1:
        parser.error("pairs and history must be positive")
    root = Path(__file__).resolve().parents[2]
    jars = [args.before.resolve(strict=True), args.after.resolve(strict=True)]
    work = args.work.resolve()
    work.mkdir(parents=True)
    prepared = args.prepared.resolve(strict=True) if args.prepared else work
    repo = prepared / "sample"
    manifest = prepared / "classpath.tsv"
    history = prepared / "history.tsv"
    java = ["java", "-Xmx768m", "-XX:ActiveProcessorCount=6", "-jar"]
    env = dict(os.environ, AXIOM_CACHE_DIR=str(work / "snapshot-cache"))
    if not args.prepared:
        fixture(repo)
        gradle = ["gradle", "-p", repo, "--parallel", "--max-workers=3"]
        subprocess.run([*gradle, "-I", root / "gradle/axiom-export.init.gradle.kts",
                        "-I", root / "gradle/axiom-shadow.init.gradle.kts", f"-Daxiom.home={root}",
                        f"-Daxiom.witness.dir={work}/witnesses", "-Daxiom.isolation=jvm",
                        f"-Daxiom.manifest={manifest}", "test", "axiomExportClasspath"], check=True)
        subprocess.run([*java, jars[0], "snapshot", "--repo", repo, "--manifest", manifest,
                        "--witness-dir", work / "witnesses", "--out", work / "base.axg"], check=True, env=env)
        subprocess.run([*java, jars[0], "pack", "--golden", work / "base.axg", "--out", work / "base.axb"],
                       check=True, env=env)
        price = repo / "m5/src/main/java/rates/m5/Price1.java"
        price.write_text(price.read_text().replace("n + 0;", "n + 1;"))
        subprocess.run([*gradle, ":m5:classes"], check=True)

        # Seed both caches using actual Axiom hashing. Each version has distinct resources.
        jar = repo / "m0/build/libs/m0.jar"
        variants = []
        for n in range(args.history):
            variant = jar.with_name(f"price-{n}.jar")
            shutil.copyfile(jar, variant)
            with zipfile.ZipFile(variant, "a") as archive:
                archive.writestr("rates/version.txt", str(n))
            variants.append(str(variant))
        history_rows = manifest.read_text().replace(str(jar), variants[0]).splitlines()
        row = history_rows[0].split("\t")
        row[3] = os.pathsep.join([row[3], *variants])
        history_rows[0] = "\t".join(row)
        history.write_text("\n".join(history_rows) + "\n")

    def select(label, variant, cp, cache):
        out = work / (label + ".ids")
        profile = work / (label + ".profile")
        mem = work / (label + ".time")
        mac = sys.platform == "darwin"
        command = ["/usr/bin/time", "-l" if mac else "-v", "-o", mem,
                   *java, jars[variant], "select", "--repo", repo, "--manifest", cp,
                   "--golden", prepared / "base.axb", "--out", out, "--profile-out", profile]
        start = time.monotonic()
        with (work / (label + ".log")).open("w") as log:
            subprocess.run(command, check=True, stdout=log, stderr=subprocess.STDOUT,
                           env=dict(env, AXIOM_CACHE_DIR=str(cache), LC_ALL="C"))
        elapsed = time.monotonic() - start
        pattern = r"(\d+)\s+maximum resident set size" if mac else r"Maximum resident set size \(kbytes\):\s*(\d+)"
        rss = int(re.search(pattern, mem.read_text()).group(1)) / (1024**2 if mac else 1024)
        data = dict(line.split("=", 1) for line in profile.read_text().splitlines() if "=" in line)
        if cp == manifest:
            if data["goldenTests"] != "9600" or out.read_text().splitlines() != ["rates.m5.Price1Test#check0"]:
                raise RuntimeError(f"unexpected selection in {label}")
        return dict(wall_ms=round(elapsed * 1000, 1), task_ms=int(data["taskEnvironmentsMs"]),
                    peak_mib=round(rss, 1), hits=int(data["taskModJarCacheHits"]),
                    misses=int(data["taskModJarCacheMisses"]))

    versions = ["before", "after"]
    for index, version in enumerate(versions):
        if args.prepared:
            for state in ("small", "populated", "miss"):
                path = f"{version}-{state}"
                shutil.copytree(prepared / path, work / path)
            continue
        for state in ("small", "populated"):
            cache = work / f"{version}-{state}"
            if state == "populated":
                seeded = select(version + "-seed", index, history, cache)
                if seeded["misses"] != args.history:
                    raise RuntimeError(f"expected {args.history} prior versions, got {seeded}")
                shutil.copytree(cache, work / f"{version}-miss")
            select(version + "-prime-" + state, index, manifest, cache)

    rows = []
    for state in ("small", "populated", "miss"):
        for pair in range(args.pairs):
            for index in ([0, 1] if pair % 2 == 0 else [1, 0]):
                version = versions[index]
                cache = work / f"{version}-{state}"
                if state == "miss":
                    cache = shutil.copytree(cache, work / f"{version}-miss-{pair}")
                result = select(f"{version}-{state}-{pair}", index, manifest, cache)
                if (result["hits"], result["misses"]) != ((0, 1) if state == "miss" else (1, 0)):
                    raise RuntimeError(f"unexpected cache result for {state}, {version}: {result}")
                rows.append(dict(state=state, version=version, pair=pair, **result))
    with (work / "measurements.csv").open("w", newline="") as stream:
        writer = csv.DictWriter(stream, fieldnames=rows[0])
        writer.writeheader()
        writer.writerows(rows)
    for state in ("small", "populated", "miss"):
        for version in versions:
            group = [r for r in rows if r["state"] == state and r["version"] == version]
            print(state, version, {k: statistics.median(r[k] for r in group)
                                   for k in ("wall_ms", "task_ms", "peak_mib")})


if __name__ == "__main__":
    main()
