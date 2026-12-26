# JVM selection preparation

A manifest tells Axiom which module JARs each task can load. A selection previously opened the entire module JAR cache, even for a build with just one dependency. A single new entry caused a full rewrite. In a profile of a generated 32-module project, loading that cache alone took about 50 ms more than starting with a small cache. The file grows with the history of projects on the machine.

## Change

Selection now groups entries by the first hexadecimal digit of the JAR digest. It reads a bucket only when a manifest needs it and writes only changed buckets. Tasks share loaded buckets within the process. A change of cache directory starts a new in-memory cache. The first run after upgrading repopulates entries from JARs as needed. The old single cache file is left untouched. This cache change alone preserves selections. The recording changes in v0.13.0 require a new baseline.

The first digit only picks a file. Hits still require a match on the full raw SHA-256 and each packaged class must have one matching loose bytecode digest. Partial or unreadable files are discarded, including those missing the gzip trailer. Both memory and disk hold at most 250 entries and 18,750 class records per bucket. A JAR larger than that is rehashed on each invocation. Concurrent writers in separate processes can evict each other's entries, causing extra work on a subsequent run.

The classpath directory scan uses attributes already collected during traversal. It still includes symbolic links, including dangling links, and sorts paths before hashing.

## Experiment

The [fixture](../scripts/bench/jvm-prep.py) records 9,600 JUnit 4 tests in 32 Gradle modules, with 6,400 compiled classes. One method in a leaf module changes after capture. Each measured process must select exactly its single failing test. Axiom must report the intended cache hit or miss. The benchmark alternates the old and new JARs between pairs and uses isolated cache directories.

- **Small cache** contains the single required module JAR.
- **Populated cache** adds 750 versions of a 100-class JAR. The versions have different packaged resources and are hashed by Axiom itself. They model prior builds on the same machine.
- **Miss** starts every pair from copies of the populated cache without the required JAR. It measures both hashing and updating the disk cache.

The measurement starts a fresh JVM for every selection. It includes startup and reading the baseline. Capture, compilation, seeding the cache and test execution are outside the timed interval. The task column measures the task environment phase from `--profile-out`. Resident memory comes from `/usr/bin/time`.

## Local measurements on 25 December 2026

Pre-release build before the cache optimization, macOS arm64, Java 17, Gradle 8.14.2, six processors visible to the JVM, 768 MiB heap. Two batches of seven pairs per condition used the same prepared fixture. All 84 measured selections named exactly the changed method's failing test. The table shows medians by version. The paired column is the median of the 14 differences within pairs.

| Cache state | Task environment ms, before → after | Full selection process ms, before → after | Paired change in wall ms | Peak RSS MiB, before → after |
|---|---:|---:|---:|---:|
| Small | 95.5 → 103 | 1,153 → 1,219 | −4 | 224 → 224 |
| Populated | 136 → 104 | 1,096 → 981 | −18 | 249 → 236 |
| Miss | 249.5 → 111 | 1,255 → 1,086 | −169 | 235 → 219 |

The host was busy with other builds. Treat wall times as exploratory. Misses improved in the affected phase on all 14 pairs and for the whole command on 12. Populated hits improved in the phase on 13 pairs, while whole-command results varied. Small-cache wall time was inconclusive, with seven wins each. No comparison with Develocity PTS was run here.

The small-cache result warranted an isolated warm check. In six alternating pairs of two-processor JVMs with serial GC and a 192 MiB heap, each JVM prepared task environments 12 times using the same precomputed class hashes. The last eight iterations of each measured manifest preparation and task fingerprinting together. The median over 48 measurements per version fell from 43.3 to 30.5 ms wall and 64.9 to 50.8 ms process CPU. All six pairs improved by median wall time. Median peak RSS across six JVMs went from 132.9 to 132.7 MiB. This check isolates the directory scan and warm in-memory cache. JVM startup and compilation are excluded from the task timings.

## Reproduce

Use two builds with the same capture and baseline formats. To isolate this change in a disposable checkout of v0.13.0, restore only `jvm/axiom-agent/src/main/java/dev/axiom/hash/TaskEnvironments.java` from v0.12.1, build `:jvm:axiom-agent:shadowJar` and save that shadow JAR as `/tmp/before.jar`. Restore that file from v0.13.0 before building the candidate. An unmodified v0.12.1 binary cannot read the new baseline format. In the candidate checkout run the following commands with a new output directory. Use a JDK 17 installation, Gradle 8.14.2, Python 3 and the macOS or GNU time executable.

```sh
gradle :jvm:axiom-agent:shadowJar :jvm:axiom-boot:jar
python3 scripts/bench/jvm-prep.py /tmp/selection-sample /tmp/before.jar \
    jvm/axiom-agent/build/libs/axiom-agent-all.jar
```

The output directory contains `measurements.csv`, the profiles, selected IDs, timing logs, fixture and isolated caches. For more pairs on the same fixture and the same two binaries, use a new output directory and add `--prepared /tmp/selection-sample`. Keep the original directory in place because the manifest contains absolute paths. The fixture assumes one Gradle environment and local paths without classpath separators.


For the smaller warm check, alternate the two JARs in new JVMs, using `before-small` and `after-small` respectively. The columns are elapsed milliseconds, process CPU milliseconds and the task map's Java hash code. The command below shows one baseline iteration on macOS.

```sh
work=/tmp/selection-sample
javac -cp /tmp/before.jar -d "$work" scripts/bench/WarmTaskEnvironments.java
/usr/bin/time -l java -XX:+UseSerialGC -XX:ActiveProcessorCount=2 -XX:TieredStopAtLevel=1 -Xmx192m \
    -Daxiom.cacheDir="$work/before-small" -cp "$work:/tmp/before.jar" WarmTaskEnvironments "$work"
```
