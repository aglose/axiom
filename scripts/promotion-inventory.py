"""Discover the current test inventory for the GitHub action, without running test bodies."""
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import xml.etree.ElementTree as ET


def test_id(cls, method):
    if not cls or not method or method in ("null", "initializationError"):
        raise ValueError(f"Invalid discovery result: {cls!r} {method!r}")
    result = f"{cls}#{method}"
    if any(ch in result for ch in "\t\r\n"):
        raise ValueError(f"Invalid test ID: {result!r}")
    return result


def xml_ids(directory, jvm, executed=False):
    for report in directory.rglob("*.xml"):
        root = ET.parse(report).getroot()
        cases = list(root.iter("testcase"))
        if root.tag not in ("testsuite", "testsuites") or int(root.get("tests", len(cases))) != len(cases):
            raise ValueError(f"Incomplete test report: {report}")
        for case in cases:
            if executed and case.find("skipped") is not None:
                continue
            method = case.attrib["name"]
            if jvm and method.endswith("()"):
                # Gradle adds () to Jupiter method names. Axiomatic uses MethodSource.
                method = method[:-2]
            yield test_id(case.attrib["classname"], method)


def recorded_ids(work):
    # A display name may differ from the canonical method ID. Verify execution
    # counts before using the recorder's IDs for a complete unfiltered run.
    expected = sum(1 for _ in xml_ids(work / "executed", True, executed=True))
    records = []
    for path in (work / "witness").rglob("*.jsonl"):
        with path.open() as stream:
            for line in stream:
                if line.strip():
                    records.append(json.loads(line)["test"])
    if len(records) != expected:
        raise ValueError(f"Gradle ran {expected} tests but Axiomatic recorded {len(records)}")
    return set(records)


def apk_pair(variant):
    # Only accept a single unambiguous app/test pair from the same module and variant.
    pairs = {}
    for metadata in Path.cwd().glob("**/build/outputs/apk/**/output-metadata.json"):
        data = json.loads(metadata.read_text())
        name = data.get("variantName", "")
        if name not in (variant, variant + "AndroidTest"):
            continue
        output = next(p for p in metadata.parents if p.parts[-3:] == ("build", "outputs", "apk"))
        test = name.endswith("AndroidTest") or "androidTest" in metadata.relative_to(output).parts
        files = pairs.setdefault(output, ([], []))[int(test)]
        for element in data["elements"]:
            apk = metadata.parent / element["outputFile"]
            if apk.is_file() and apk.suffix == ".apk":
                files.append(apk)
    matches = [(apps[0], tests[0]) for apps, tests in pairs.values() if len(apps) == len(tests) == 1]
    if len(matches) == 1 and sum(bool(tests) for _, tests in pairs.values()) == 1:
        return matches[0]
    return None


def listing_ids(lines, ignored=None):
    block = {}
    counts = set()
    finished = 0
    ids = set()
    complete = False
    for line in lines:
        if line.startswith("INSTRUMENTATION_STATUS: "):
            key, _, value = line[len("INSTRUMENTATION_STATUS: "):].partition("=")
            block[key] = value
            if key == "numtests":
                counts.add(int(value))
        elif line.startswith("INSTRUMENTATION_STATUS_CODE: "):
            code = int(line.split(": ", 1)[1])
            if code != 1:
                finished += 1
            if code == 0:
                name = test_id(block.get("class"), block.get("test"))
                if name in ids or (ignored is not None and name in ignored):
                    raise ValueError(f"Duplicate APKSim ID: {name}")
                ids.add(name)
            elif code in (-3, -4) and ignored is not None:
                # A class-level @Ignore has no method. It still needs a corresponding XML result.
                cls, method = block.get("class"), block.get("test")
                name = cls + "#null" if cls and method == "null" else test_id(cls, method)
                if name in ids or name in ignored:
                    raise ValueError(f"Duplicate APKSim ID: {name}")
                ignored.add(name)
            elif code not in (1, -3, -4):
                raise ValueError(f"APKSim listing failed with status {code}")
            block = {}
        elif line.startswith("INSTRUMENTATION_CODE: "):
            complete = line == "INSTRUMENTATION_CODE: -1"
    if not complete or not ids or counts != {finished}:
        raise ValueError("Incomplete or ambiguous APKSim listing")
    return ids


def main(mode, arg, previous=None):
    if mode == "reconcile":
        listed = set((Path(arg) / "listed").read_text().splitlines())
        selected = set((Path(arg) / "ids").read_text().splitlines())
        known = set(Path(previous).read_text().splitlines())
        return 0 if listed and listed == known | selected else 3
    if mode == "apksim":
        launcher = shutil.which("apksim")
        if not launcher and os.environ.get("APKSIM"):
            launcher = shutil.which(str(Path(os.environ["APKSIM"]) / "apksim"))
        pair = apk_pair(arg) if launcher else None
        if not pair:
            return 3
        app, test = pair
        result = subprocess.run([launcher, "--headless", "--instrument", test,
                                 "-e", "log", "true", "-e", "apksimListIgnored", "true", app],
                                check=True, stdout=subprocess.PIPE, text=True)
        ids = listing_ids(result.stdout.splitlines())
    elif mode == "recorded":
        ids = recorded_ids(Path(arg))
    else:
        ids = set(xml_ids(Path(arg), mode == "jvm"))
    if not ids and mode != "jvm":
        raise ValueError("Empty test inventory")
    for name in sorted(ids):
        print(name)
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main(*sys.argv[1:]))
    except (ValueError, KeyError, OSError, ET.ParseError, subprocess.CalledProcessError) as error:
        sys.exit(f"Inventory discovery failed: {error}")
