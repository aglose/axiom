"""Offline checks. The real Gradle integration uses a stand-in for the simulator."""
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest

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
        self.path.write_text(json.dumps({"suites": previous}))
        self.assertEqual(pipeline.schedule(plan, self.path), ["critical", "failed", "slow", "fast", "new"])
        self.assertEqual(pipeline.schedule(plan, None), ["critical", "failed", "fast", "new", "slow"])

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

    def setup_driver(self):
        (self.tmp / "scripts").mkdir()
        (self.tmp / "scripts/instrument.py").write_text(DRIVER)
        launcher = self.tmp / "apksim"
        launcher.write_text(LAUNCHER)
        launcher.chmod(0o700)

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

        first = invoke("one")
        self.assertFalse(first["errors"], (self.tmp / "one/build.log").read_text())
        self.assertLess(first["suites"]["rates"]["start"], first["build_seconds"])
        self.assertEqual(len(list((self.tmp / "cache").glob("*.apk"))), 1)
        plan["fails"] = {"test": primary, "priority": 3, "shards": 2}
        self.path.write_text(json.dumps(plan))
        second = invoke("two", "--after-build", "--jobs", "2")
        self.assertIn("Configuration cache entry reused", (self.tmp / "two/build.log").read_text())
        self.assertIn("test exit 1", second["suites"]["fails"]["error"])
        for name in plan.keys() - {"fails"}:
            self.assertEqual(second["suites"][name]["tests"], 1)
            self.assertGreaterEqual(second["suites"][name]["start"], second["suites"]["fails"]["end"])
        third = invoke("three", "--gradle-arg=-Dskip=true", "--jobs", "2")
        self.assertEqual(third["build_exit"], 0)
        self.assertIn("rates: missing successful producer", third["errors"])
        self.assertFalse((self.tmp / "three/reports/rates").exists())


if __name__ == "__main__":
    unittest.main()
