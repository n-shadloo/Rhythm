"""Validate Gradle reports and run the complete AndroidJUnitRunner suites on the fixture AVD."""

import json
import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET
from pathlib import Path

AVD = "Rhythm_API_35"
REPORTS = Path("build/verification")
FLAVORS = ("fdroid", "github")


def require(condition, message):
    if not condition:
        sys.exit(message)


def report(path):
    require(path.is_file() and path.stat().st_mtime_ns >= (REPORTS / "start").stat().st_mtime_ns,
            f"Missing or stale report: {path}")
    return ET.parse(path).getroot()


def check_host():
    for module, variant in (("app", "fdroidDebug"), ("app", "githubDebug"), ("native-audio", "debug")):
        build = Path(module) / "build"
        lint = report(build / f"reports/lint-results-{variant}.xml")
        require(lint.tag == "issues" and all(i.get("severity") in ("Warning", "Information")
                                            for i in lint), f"Invalid or failed lint: {module}/{variant}")
        print(f"{module}/{variant} lint: {len(lint)} findings, 0 errors")

        task = f"test{variant[0].upper()}{variant[1:]}UnitTest"
        files = list((build / "test-results" / task).glob("TEST-*.xml"))
        total = 0
        for path in files:
            suite = report(path)
            cases = suite.findall("testcase")
            require(suite.tag == "testsuite" and int(suite.get("tests")) == len(cases)
                    and all(suite.get(k) == "0" for k in ("errors", "failures", "skipped"))
                    and not any(suite.findall(f".//{k}") for k in ("error", "failure", "skipped")),
                    f"Invalid, failed or skipped tests: {path}")
            total += len(cases)
        require(total, f"No test results for {module}:{task}")
        # One missing XML file can still leave a plausible, nonzero suite count.
        summary = (build / "reports/tests" / task / "index.html").read_text()
        count = re.search(r'<div class="counter">(\d+)</div>\s*<p>tests</p>', summary)
        require(count and int(count[1]) == total, f"Incomplete XML for {module}:{task}")
        print(f"{module}:{task}: {len(files)} suites, {total} passed, 0 skipped")


def output(*args):
    return subprocess.check_output(args, text=True).strip()


def discover():
    matches = []
    for serial in re.findall(r"^(emulator-[0-9]+)\s+device$", output("adb", "devices"), re.M):
        if output("adb", "-s", serial, "emu", "avd", "name").splitlines() == [AVD, "OK"]:
            matches.append(serial)
    require(len(matches) <= 1, f"Ambiguous {AVD} serials: {matches}")
    return matches[0] if matches else None


def emulator():
    serial = discover()
    if not serial:
        cli = Path.home() / ".android/bin/android-cli"
        require(cli.is_file() and AVD in output(cli, "emulator", "list").splitlines(),
                f"Missing AVD: {AVD}")
        subprocess.run([cli, "emulator", "start", AVD], check=True)
    for _ in range(90):
        serial = discover()
        if serial and output("adb", "-s", serial, "shell", "getprop", "sys.boot_completed") == "1":
            return serial
        time.sleep(2)
    sys.exit(f"{AVD} did not finish booting")


def apk(directory, abi=None):
    metadata = json.loads((directory / "output-metadata.json").read_text())
    filters = [{"filterType": "ABI", "value": abi}] if abi else []
    files = [directory / e["outputFile"] for e in metadata["elements"] if e["filters"] == filters]
    require(len(files) == 1 and files[0].is_file(), f"Missing or ambiguous APK in {directory}")
    return files[0], metadata["applicationId"]


def instrument(serial, flavor):
    adb = ["adb", "-s", serial]
    require(discover() == serial, f"Lost {AVD}")
    for prop, expected in {"ro.kernel.qemu": "1", "ro.boot.qemu": "1", "ro.build.version.sdk": "35",
                           "sys.boot_completed": "1", "ro.product.cpu.abi": "arm64-v8a"}.items():
        require(output(*adb, "shell", "getprop", prop) == expected, f"Unexpected {prop} on {serial}")

    root = Path("app/build/outputs/apk")
    app, package = apk(root / flavor / "debug", "arm64-v8a")
    tests, runner = apk(root / "androidTest" / flavor / "debug")
    require(package.endswith(".debug") and runner == package + ".test", "Unexpected debug package")
    for file in (app, tests):
        subprocess.run([*adb, "install", "-r", "-t", file], check=True)

    log = REPORTS / f"{flavor}.log"
    with log.open("w") as stream:
        subprocess.run([*adb, "shell", "am", "instrument", "-w", "-r",
                        f"{runner}/androidx.test.runner.AndroidJUnitRunner"], stdout=stream, check=True)
    result = log.read_text()
    codes = re.findall(r"^INSTRUMENTATION_STATUS_CODE: (.+)$", result, re.M)
    counts = re.findall(r"^INSTRUMENTATION_STATUS: numtests=(.+)$", result, re.M)
    total = codes.count("0")
    passed = (total > 0 and codes == ["1", "0"] * total and set(counts) == {str(total)}
              and not re.search(r"^(INSTRUMENTATION_(FAILED|ABORTED)|FAILURES!!!|INSTRUMENTATION_RESULT: shortMsg=)", result, re.M)
              and re.search(rf"^OK \({total} tests?\)$", result, re.M)
              and result.strip().splitlines()[-1] == "INSTRUMENTATION_CODE: -1")
    if passed:
        print(f"{flavor} on {serial}: {total} passed, 0 skipped")
    else:
        print(f"{flavor} instrumentation failed, skipped tests or incomplete. See {log}", file=sys.stderr)
    return bool(passed)


if __name__ == "__main__":
    check_host()
    if sys.argv[1] == "full":
        target = emulator()
        results = [instrument(target, flavor) for flavor in FLAVORS]
        sys.exit(0 if all(results) else 1)
