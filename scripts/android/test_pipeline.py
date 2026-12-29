"""Offline checks. Set AXIOM_TEST_APKSIM to include the real headless fixture."""
from collections import Counter
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest

import benchmark_loop
import pipeline


LAUNCHER = """#!/usr/bin/env python3
import sys
assert '--headless' in sys.argv and '--no-network' in sys.argv
assert sys.argv[-1].endswith('.apk')
print('''INSTRUMENTATION_STATUS: class=RateTest
INSTRUMENTATION_STATUS: test=price
INSTRUMENTATION_STATUS: numtests=1
INSTRUMENTATION_STATUS_CODE: 0
INSTRUMENTATION_CODE: -1''')
"""

DRIVER = """import sys
from pathlib import Path
assert sys.argv[-3:] == ['--', '--headless', '--no-network']
assert '-e' not in sys.argv
report = Path(sys.argv[sys.argv.index('--xml')+1])
assert (Path(sys.argv[1]).read_text(), Path(sys.argv[2]).read_text()) == ('apk', 'apk')
Path('started').touch()
report.write_text('<testsuite tests="1" failures="0"><testcase classname="RateTest" name="price"/></testsuite>')
if report.parent.name == 'fails':
    sys.exit(1)
"""

GRADLE = """
def skip = providers.systemProperty("skip")
def output = layout.buildDirectory.file("test.apk")
tasks.register("packageTest") {
    outputs.file(output)
    onlyIf { !skip.isPresent() }
    doLast { output.get().asFile.text = "apk" }
}
tasks.register("packageLater") {
    dependsOn("packageTest")
    def later = layout.buildDirectory.file("later.apk")
    def started = layout.projectDirectory.file("started")
    outputs.file(later)
    doLast {
        for (int i = 0; i < 100 && !started.asFile.exists(); ++i) Thread.sleep(50)
        if (!started.asFile.exists()) throw new GradleException("no overlap")
        later.get().asFile.text = "apk"
    }
}
"""


class PipelineTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.tmp = Path(temp.name)
        self.path = self.tmp / "plan.json"

    def test_invalid_plan(self):
        pair = [":packageTest", "build/test.apk"]
        for data in [{}, {"x": {"test": pair, "shards": 0}}, {"x": {"test": pair, "shards": 3}},
                     {"x": {"test": pair, "class_shards": 0}}, {"x": {"test": pair, "class_shards": True}},
                     {"x": {"test": pair, "class_shards": 3}}, {"x": {"test": pair, "class_shards": 1, "shards": 1}},
                     {"x": {"test": pair, "prio": 9}}, {"x": {"test": [":task", "../old.apk"]}},
                     {"x": {"test": pair, "app": [":other", "build/test.apk"]}},
                     {"x": {"test": ["relative", "file.apk"]}}]:
            self.path.write_text(json.dumps(data))
            with self.subTest(data=data), self.assertRaises(ValueError):
                pipeline.load_plan(self.path, 2)
        self.path.write_text('{"x": {}, "x": {}}')
        with self.assertRaisesRegex(ValueError, "duplicate"):
            pipeline.load_plan(self.path, 2)

    def test_history_only_orders_work(self):
        plan = {name: {"priority": int(name == "critical")} for name in
                ("slow", "critical", "failed", "new", "fast")}
        previous = {"slow": {"start": 2, "end": 104}, "failed": {"error": "failure"},
                    "fast": {"start": 0, "end": 1}, "gone": {"error": "old"}}
        self.assertEqual(pipeline.schedule(plan, previous), ["critical", "failed", "slow", "fast", "new"])
        self.assertEqual(pipeline.schedule(plan, {}), ["critical", "failed", "fast", "new", "slow"])

    def test_directory_must_name_one_current_apk(self):
        apk = self.tmp / "rates.apk"
        manifest = self.tmp / "output-metadata.json"
        def valid():
            return pipeline.is_output(apk, [self.tmp])
        self.assertFalse(valid())
        for names in [["old.apk"], ["rates.apk", "split.apk"], ["rates.apk"]]:
            manifest.write_text(json.dumps({"elements": [{"outputFile": n} for n in names]}))
            self.assertEqual(valid(), names == ["rates.apk"])
        self.assertFalse(pipeline.is_output(apk, [self.tmp / "other"]))

    def test_class_shards_use_timings_but_only_current_names(self):
        ids = {"Price#price[1, 2]", "Price#price[3, 4]", "Tax#tax", "Cart#total",
               "Suite$Child#other", "bad,name#opaque"}
        filters = pipeline.named_groups(ids, 2, {"Cart": 30, "Price": 1, "Retired": 90})
        self.assertEqual(filters, [["Tax", "Price"]])
        self.assertEqual(pipeline.named_groups({"One#a", "One#b"}, 4, {}), [])
        self.assertEqual(pipeline.named_groups({"One#a", "Two#b"}, 1, {}), [])
        self.assertEqual(pipeline.named_groups({"Z" * 100000 + "#a", "A#b"}, 2, {}), [])

    def test_class_shard_reports_must_agree_with_the_full_inventory(self):
        self.setup_driver()
        (self.tmp / "apksim").write_text("""#!/usr/bin/env python3
import sys
assert '--headless' in sys.argv and '--no-network' in sys.argv
cases = [('Cart', 'total'), ('Custom', 'tax'), ('Price', 'price'), ('Disabled', 'null')]
if 'notClass' in sys.argv:
    # This runner ignores the exclusion for Custom. Its test must stay on this shard alone.
    assert set(sys.argv[sys.argv.index('notClass')+1].split(',')) == {'Custom', 'Price'}
    cases = [c for c in cases if c[0] != 'Price']
for cls, method in cases:
    print('INSTRUMENTATION_STATUS: class=' + cls)
    print('INSTRUMENTATION_STATUS: test=' + method)
    print('INSTRUMENTATION_STATUS: numtests=' + str(len(cases)))
    print('INSTRUMENTATION_STATUS_CODE: ' + ('-3' if cls == 'Disabled' else '0'))
print('INSTRUMENTATION_CODE: -1')
""")
        (self.tmp / "scripts/instrument.py").write_text("""import sys, os
from pathlib import Path
assert sys.argv[-3:] == ['--', '--headless', '--no-network']
report = Path(sys.argv[sys.argv.index('--xml')+1])
mode, classes = sys.argv[sys.argv.index('-e')+1:-3]
assert classes == 'Price'
problem = os.environ['PROBLEM']
if mode == 'notClass':
    data = '<testcase classname="Cart" name="total"/><testcase classname="Custom" name="tax"/>'
    if problem != 'missing':
        data += '<testcase classname="Disabled" name="null"><skipped/></testcase>'
else:
    assert mode == 'class'
    data = '<testcase classname="Price" name="price" time="3.5"/>'
    if problem == 'duplicate':
        data += '<testcase classname="Cart" name="total"/>'
    if problem == 'retry':
        data = data[:-2] + '><properties><property name="apksim.shared_failure"/></properties></testcase>'
count = data.count('<testcase') + int(problem == 'count')
report.write_text(f'<testsuite tests="{count}" failures="0" skipped="{data.count("<skipped/>")}">{data}</testsuite>')
if problem == 'exit' and mode == 'class':
    sys.exit(1)
""")
        for problem in ["", "missing", "duplicate", "retry", "count", "exit"]:
            folder = self.tmp / ("run-" + problem)
            folder.mkdir()
            with self.subTest(problem=problem):
                durations = Counter()
                run = pipeline.SuiteRun(self.tmp, "app.apk", "test.apk", folder, dict(os.environ, PROBLEM=problem))

                def invoke():
                    return run.run({"class_shards": 2}, None, {"Cart": 5, "Custom": 1, "Price": 1}, durations)
                if problem:
                    with self.assertRaises(ValueError):
                        invoke()
                    self.assertFalse((folder / "junit.xml").exists())
                else:
                    self.assertEqual(invoke(), {"tests": 4, "skipped": 1, "class_shards": 2})
                    self.assertEqual(durations["Price"], 3.5)
                    self.assertEqual(list(folder.rglob("*.xml")), [folder / "junit.xml"])

    def test_bad_listing_runs_without_filters_but_cannot_pass(self):
        self.setup_driver()
        (self.tmp / "apksim").write_text(LAUNCHER.replace("numtests=1", "numtests=2"))
        apk = self.tmp / "test.apk"
        apk.write_text("apk")
        # The stand-in asserts that no class filter was supplied.
        driver = self.tmp / "scripts/instrument.py"
        driver.write_text(DRIVER.replace("Path('started').touch()", ""))
        run = pipeline.SuiteRun(self.tmp, apk, apk, self.tmp, os.environ)
        with self.assertRaisesRegex(ValueError, "Incomplete"):
            run.run({"class_shards": 4}, None, {}, Counter())
        self.assertTrue((self.tmp / "junit.xml").is_file())

    def test_immutable_snapshot_heals_bad_cache(self):
        self.path.write_bytes(b"one")
        target = pipeline.snapshot(self.path, self.tmp)
        before = target.stat().st_ino
        self.assertEqual(before, pipeline.snapshot(self.path, self.tmp).stat().st_ino)
        target.chmod(0o600)
        target.write_bytes(b"damaged")
        self.assertEqual(pipeline.snapshot(self.path, self.tmp).read_bytes(), b"one")
        self.path.write_bytes(b"two")
        self.assertNotEqual(pipeline.snapshot(self.path, self.tmp), target)
        self.assertEqual(target.read_bytes(), b"one")

    def test_fail_closed_on_ambiguous_xml(self):
        case = '<testcase classname="RateTest" name="price">{}</testcase>'
        for item in ["<failure/>", "<error/>", "<skipped/>",
                     '<properties><property name="apksim.shared_failure"/></properties>', ""]:
            xml = case.format(item)
            if not item:
                xml += xml
            self.path.write_text(f'<testsuite tests="{1 if item else 2}" failures="0">{xml}</testsuite>')
            with self.subTest(item=item), self.assertRaises(ValueError):
                pipeline.check_report(self.path, {"RateTest#price"})
        self.path.write_text(f'<testsuite tests="1" failures="0">{case.format("")}</testsuite>')
        with self.assertRaisesRegex(ValueError, "inventory drift"):
            pipeline.check_report(self.path, {"RateTest#price", "RateTest#other"})

    def test_missing_empty_and_shrunken_inventory(self):
        with self.assertRaises(FileNotFoundError):
            pipeline.check_report(self.path, {"RateTest#price"})
        self.path.write_text('<testsuite tests="0" failures="0"/>')
        with self.assertRaises(ValueError):
            pipeline.check_report(self.path, set())
        self.path.write_text('<testsuite tests="1" failures="0">'
                             '<testcase classname="RateTest" name="price"/></testsuite>')
        with self.assertRaisesRegex(ValueError, "required tests"):
            pipeline.check_report(self.path, {"RateTest#price"}, {"RateTest#price", "RateTest#retail"})

    def test_reference_inventory_catches_a_new_skip_with_unchanged_totals(self):
        folder = self.tmp / "reports" / "rates"
        folder.mkdir(parents=True)
        xml = folder / "junit.xml"
        run = {"suites": {"rates": {}}, "run_dir": self.tmp}
        template = ('<testsuite tests="2" failures="0" skipped="1">'
                    '<testcase classname="RateTest" name="price">{}</testcase>'
                    '<testcase classname="RateTest" name="retail">{}</testcase></testsuite>')
        xml.write_text(template.format("", "<skipped/>"))
        before = benchmark_loop.outcomes(run)
        benchmark_loop.write_inventories(self.tmp / "executed", before)
        required = self.tmp / "executed/rates.txt"
        self.assertEqual(required.read_text(), "RateTest#price\n")
        xml.write_text(template.format("<skipped/>", ""))
        self.assertNotEqual(before, benchmark_loop.outcomes(run))
        with self.assertRaisesRegex(ValueError, "required tests"):
            pipeline.check_report(xml, {"RateTest#price", "RateTest#retail"}, set(required.read_text().splitlines()))

    def test_benchmark_rejects_a_hidden_failure_in_the_reference(self):
        folder = self.tmp / "reports" / "rates"
        folder.mkdir(parents=True)
        (folder / "junit.xml").write_text(
            '<testsuite tests="1" failures="0"><testcase classname="RateTest" name="price">'
            '<properties><property name="apksim.shared_failure"/></properties></testcase></testsuite>')
        with self.assertRaisesRegex(ValueError, "failed result"):
            benchmark_loop.outcomes({"suites": {"rates": {}}, "run_dir": self.tmp})

    def setup_driver(self):
        (self.tmp / "scripts").mkdir()
        (self.tmp / "scripts/instrument.py").write_text(DRIVER)
        launcher = self.tmp / "apksim"
        launcher.write_text(LAUNCHER)
        launcher.chmod(0o700)

    def test_loop_overlaps_discovery_and_rechecks_unchanged_apks(self):
        self.setup_driver()
        self.path.write_text(json.dumps({"rates": {"test": [":packageTest", "test.apk"]}}))
        build = self.tmp / "build"
        build.write_text("""#!/usr/bin/env python3
import os
from pathlib import Path
out = Path(os.environ["AXIOM_APK_EVENTS"])
target = Path.cwd() / "test.apk"
target.write_text("apk")
marker = out / "test.tmp"
marker.write_text(":packageTest" + chr(10) + str(target))
marker.rename(out / "test.ready")
""")
        build.chmod(0o700)
        # A serial listing would time out. A cached one would miss the later failure.
        (self.tmp / "apksim").write_text(LAUNCHER + """
import os, time
from pathlib import Path
state = Path(os.environ["APKSIM_HOME"])
assert state == Path.cwd() / "loop/state"
for _ in range(100):
    if Path("started").exists():
        break
    time.sleep(0.02)
else:
    sys.exit(3)
if Path("bad-listing").exists():
    sys.exit(4)
""")
        (self.tmp / "scripts/instrument.py").write_text(DRIVER + """
if Path('regression').exists():
    report.write_text('<testsuite tests="1" failures="1">'
                      '<testcase classname="RateTest" name="price"><failure/></testcase></testsuite>')
    sys.exit(1)
""")
        command = [sys.executable, pipeline.__file__, self.path, "--gradle", build,
                   "--apksim", self.tmp, "--loop", "loop", "--jobs", "3"]
        runs = set()
        env = dict(os.environ)
        env.pop("APKSIM_HOME", None)
        for flag in [None, "regression", "bad-listing"]:
            (self.tmp / "started").unlink(missing_ok=True)
            if flag:
                (self.tmp / flag).touch()
            run = subprocess.run(command, cwd=self.tmp, env=env, capture_output=True, text=True, timeout=15)
            self.assertEqual(run.returncode, int(flag is not None), run.stderr)
            summary = json.loads(run.stdout)
            out = Path(summary["run_dir"])
            self.assertNotIn(out, runs)
            runs.add(out)
            self.assertEqual(json.loads((out / "summary.json").read_text()), summary)
            self.assertTrue((out / "reports/rates/junit.xml").is_file())
            result = summary["suites"]["rates"]
            self.assertTrue(result["parallel_discovery"])
            if flag == "regression":
                self.assertEqual(result["failed_ids"], ["RateTest#price"])
            elif flag == "bad-listing":
                self.assertIn("discovery exit 4, test exit 0", result["error"])
            else:
                self.assertEqual(result["tests"], 1)
            if flag:
                (self.tmp / flag).unlink()
        self.assertEqual(len(list((self.tmp / "loop/apks").glob("*.apk"))), 1)

    def test_late_build_failure_and_mutation_cannot_pass(self):
        self.setup_driver()
        self.path.write_text(json.dumps({"rates": {"test": [":packageTest", "test.apk"]}}))
        build = self.tmp / "build"
        build.write_text("""#!/usr/bin/env python3
import os
import sys
import time
from pathlib import Path
out = Path(os.environ["AXIOM_APK_EVENTS"])
target = Path.cwd() / "test.apk"
target.write_text("apk")
marker = out / "test.tmp"
marker.write_text(":packageTest" + chr(10) + str(target))
marker.rename(out / "test.ready")
for _ in range(100):
    if Path("started").exists():
        break
    time.sleep(0.05)
if "fail" in sys.argv:
    sys.exit(1)
target.write_text("new")
""")
        build.chmod(0o700)
        for label, message in (("fail", "Gradle exit 1"), ("edit", "changed after publication")):
            (self.tmp / "started").unlink(missing_ok=True)
            work = self.tmp / label
            command = [sys.executable, pipeline.__file__, self.path, "--gradle", build,
                       "--gradle-arg", label, "--apksim", self.tmp, "--out", work]
            run = subprocess.run(command, cwd=self.tmp, capture_output=True, text=True, timeout=15,
                                 env=dict(os.environ, APKSIM_HOME=str(self.tmp / "state")))
            self.assertEqual(run.returncode, 1, run.stderr)
            summary = json.loads((work / "summary.json").read_text())
            self.assertEqual(summary["suites"]["rates"]["tests"], 1)
            self.assertIn(message, run.stderr)

    @unittest.skipUnless(os.environ.get("AXIOM_TEST_APKSIM"), "needs a built APKSim tree with testapks")
    def test_real_headless_loop_catches_changed_process(self):
        root = Path(os.environ["AXIOM_TEST_APKSIM"]).resolve()
        fixtures = root / "testapks/manifest-fixture"
        (self.tmp / "settings.gradle").write_text('rootProject.name = "install"')
        shutil.copyfile(fixtures / "manifest-fixture-test.apk", self.tmp / "tests.apk")
        (self.tmp / "build.gradle").write_text("""
def sources = ["app.apk", "tests.apk"].collect { layout.projectDirectory.file(it) }
def apks = sources.collect { layout.buildDirectory.file(it.asFile.name) }
tasks.register("packageApp") {
    inputs.files(sources)
    outputs.files(apks)
    doLast {
        sources.eachWithIndex { source, i -> apks[i].get().asFile.bytes = source.asFile.bytes }
    }
}
""")
        suite = {"app": [":packageApp", "build/app.apk"], "test": [":packageApp", "build/tests.apk"],
                 "class_shards": 2}
        self.path.write_text(json.dumps({"install": suite}))
        cmd = [sys.executable, pipeline.__file__, self.path, "--gradle", "gradle", "--apksim", root,
               "--gradle-arg=--offline", "--gradle-arg=--configuration-cache", "--loop", "loop", "--jobs", "3"]
        env = dict(os.environ, APKSIM_HOME=str(self.tmp / "state"))
        for variant in ("", "-process", ""):
            # The tests expect the app's default process. Only the middle APK names its own.
            shutil.copyfile(fixtures / f"manifest-fixture{variant}.apk", self.tmp / "app.apk")
            run = subprocess.run(cmd, cwd=self.tmp, env=env, capture_output=True, text=True, timeout=120)
            self.assertEqual(run.returncode, int(bool(variant)), run.stderr)
            result = json.loads(run.stdout)["suites"]["install"]
            if variant:
                self.assertTrue(any(t.endswith("#theApplicationNamesItsProcess") for t in result["failed_ids"]))
            else:
                self.assertEqual((result["tests"], result["skipped"]), (4, 0))

    @unittest.skipUnless(shutil.which("gradle"), "requires installed Gradle")
    def test_shared_build_cache_and_pinned_replay(self):
        self.setup_driver()
        shared = self.tmp / "gradle-cache"
        snapshots = self.tmp / "apks"
        plan = {"rates": {"test": [":packageTest", "build/test.apk"]}}
        self.path.write_text(json.dumps(plan))
        main, agent = self.tmp / "main", self.tmp / "agent"
        for root in (main, agent):
            root.mkdir()
            (root / "settings.gradle").write_text('rootProject.name = "rates"')
            (root / "source.txt").write_text("apk")
            (root / "build.gradle").write_text("""
def output = layout.buildDirectory.file("test.apk")
def source = layout.projectDirectory.file("source.txt")
tasks.register("packageTest") {
    inputs.file(source).withPathSensitivity(PathSensitivity.RELATIVE)
    outputs.file(output)
    outputs.cacheIf { true }
    doLast { output.get().asFile.bytes = source.asFile.bytes }
}
""")

        def invoke(root, *options, failure=None):
            command = [sys.executable, pipeline.__file__, self.path, "--loop", "loop", "--apksim", self.tmp,
                       "--apk-cache", snapshots, *options]
            run = subprocess.run(command, cwd=root, capture_output=True, text=True, timeout=120)
            self.assertEqual(run.returncode, int(failure is not None), run.stderr)
            if failure is not None:
                self.assertIn(failure, run.stderr)
            return json.loads(run.stdout)

        build = ["--gradle", "gradle", "--shared-build-cache", shared,
                 "--gradle-arg=--configuration-cache", "--gradle-arg=--offline"]
        seed = invoke(main, *build)
        self.assertEqual(seed["build_mode"], "gradle")
        self.assertTrue(any(shared.iterdir()))
        fresh = invoke(agent, *build)
        self.assertIn(":packageTest FROM-CACHE", (Path(fresh["run_dir"]) / "build.log").read_text())
        self.assertEqual(seed["apks"], fresh["apks"])
        # The agent replaced a file while preserving its size and modification time.
        source = agent / "source.txt"
        stamp = source.stat()
        source.write_text("bad")
        os.utime(source, ns=(stamp.st_atime_ns, stamp.st_mtime_ns))
        changed = invoke(agent, *build, "--fresh-inputs", failure="test exit 1")
        self.assertTrue(changed["fresh_inputs"])
        self.assertNotEqual(changed["apks"], seed["apks"])
        source.write_text("apk")
        # An existing output with no execution history can prevent Gradle from restoring a hit.
        (agent / "build/test.apk").unlink()
        restored = invoke(agent, *build, "--fresh-inputs")
        self.assertEqual(restored["apks"], seed["apks"])
        self.assertIn(":packageTest FROM-CACHE", (Path(restored["run_dir"]) / "build.log").read_text())

        # No wrapper or build outputs are available in this checkout.
        checkout = self.tmp / "checkout"
        checkout.mkdir()
        replay = ["--replay-apks", Path(seed["run_dir"]) / "summary.json"]
        result = invoke(checkout, *replay)
        self.assertEqual(result["build_mode"], "replay")
        self.assertIsNone(result["build_exit"])
        self.assertEqual(result["apks"], seed["apks"])
        self.assertTrue((checkout / "started").exists())
        invoke(checkout, "--replay-apks", Path(changed["run_dir"]) / "summary.json", failure="successful Gradle")
        invoke(checkout, "--replay-apks", Path(result["run_dir"]) / "summary.json", failure="successful Gradle")

        # Always discover and evaluate the current inventory, including new required tests.
        (checkout / "ids").write_text("RateTest#added\n")
        plan["rates"]["required_ids"] = "ids"
        self.path.write_text(json.dumps(plan))
        invoke(checkout, *replay, failure="required tests did not execute")
        del plan["rates"]["required_ids"]
        plan["rates"]["test"][0] = ":other"
        self.path.write_text(json.dumps(plan))
        invoke(checkout, *replay, failure="same suites and APK producers")
        plan["rates"]["test"][0] = ":packageTest"
        self.path.write_text(json.dumps(plan))
        cached = snapshots / (seed["apks"]["build/test.apk"] + ".apk")
        cached.unlink()
        cached.write_text("bad")
        (checkout / "started").unlink()
        invoke(checkout, *replay, failure="missing or corrupt")
        self.assertFalse((checkout / "started").exists())

    @unittest.skipUnless(shutil.which("gradle"), "requires installed Gradle")
    def test_streamed_gradle_and_cached_replay(self):
        self.setup_driver()
        (self.tmp / "settings.gradle").write_text('rootProject.name = "rates"')
        (self.tmp / "build.gradle").write_text(GRADLE)
        primary = [":packageTest", "build/test.apk"]
        later = [":packageLater", "build/later.apk"]
        plan = {"rates": {"test": primary}, "summary": {"app": primary, "test": later}}
        self.path.write_text(json.dumps(plan))

        def invoke(label, *extra):
            out = self.tmp / label
            command = [sys.executable, pipeline.__file__, self.path, "--gradle", "gradle",
                       "--gradle-arg=--offline", "--gradle-arg=--configuration-cache",
                       "--apksim", self.tmp, "--out", out, "--apk-cache", self.tmp / "cache", *extra]
            env = dict(os.environ, APKSIM_HOME=str(self.tmp / "state"))
            run = subprocess.run(command, cwd=self.tmp, env=env, capture_output=True, text=True, timeout=120)
            summary = json.loads((out / "summary.json").read_text())
            self.assertEqual(run.returncode, int(bool(summary["errors"])), run.stderr)
            return summary

        # A pre-existing CI plan with spare slots still discovers before executing.
        first = invoke("one", "--jobs", "3")
        self.assertFalse(first["errors"], (self.tmp / "one/build.log").read_text())
        for suite in first["suites"].values():
            self.assertFalse(suite["parallel_discovery"])
            self.assertNotIn("class_shards", suite)
        self.assertLess(first["suites"]["rates"]["start"], first["build_seconds"])
        self.assertEqual(len(list((self.tmp / "cache").glob("*.apk"))), 1)
        plan["fails"] = {"test": primary, "priority": 3, "shards": 2}
        self.path.write_text(json.dumps(plan))
        second = invoke("two", "--after-build", "--jobs", "2")
        self.assertIn("Configuration cache entry reused", (self.tmp / "two/build.log").read_text())
        self.assertIn("test exit 1", second["suites"]["fails"]["error"])
        self.assertFalse(any(s["parallel_discovery"] for s in second["suites"].values()))
        for name in plan.keys() - {"fails"}:
            self.assertEqual(second["suites"][name]["tests"], 1)
            self.assertGreaterEqual(second["suites"][name]["start"], second["suites"]["fails"]["end"])
        third = invoke("three", "--gradle-arg=-Dskip=true", "--jobs", "2")
        self.assertEqual(third["build_exit"], 0)
        self.assertIn("rates: missing successful producer", third["errors"])
        self.assertFalse((self.tmp / "three/reports/rates").exists())


if __name__ == "__main__":
    unittest.main()
