#!/usr/bin/env python3
"""Run fixture-backed Android journeys on one clean, authorized device.

Owns only packages it installed and one adb reverse mapping. Never clears or
replaces an existing installation. The final APK is built before this is called.
"""
import argparse
from datetime import datetime, timezone
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import threading
import uuid

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT))
from fixtures.server import create_server

PACKAGES = {
    "app.kleer": "dist/kleer-foundation-debug.apk",
    "app.kleer.test": "app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk",
    "app.kleer.core.test": "core-bridge/build/outputs/apk/androidTest/debug/core-bridge-debug-androidTest.apk",
    "app.kleer.playback.test": "playback/build/outputs/apk/androidTest/debug/playback-debug-androidTest.apk",
}
RUNNER = "androidx.test.runner.AndroidJUnitRunner"
FOUNDATION = "app.kleer.FoundationJourneyTest#configuredAddonCatalogPlaybackAcrossProcessRestart"
APP_TESTS = [
    "app.kleer.addons.AddonInstallTest#previewCancelInstallRestartManageAndRemoveFixtureConfigurations",
    "app.kleer.addons.AddonInstallTest#configurationQrKeepsPrivateProtectedUrlExactly",
    "app.kleer.addons.AddonInstallTest#systemRoutesProtectedAndConfiguredHttpsLinksToInstaller",
    "app.kleer.addons.AddonInstallTest#shareColdLaunchAndWarmViewAcceptOnlyManifestInput",
    "app.kleer.addons.AddonTvInputTest",
    "app.kleer.browse.BrowseJourneyTest#phoneCatalogEpisodeSourceJourney",
    "app.kleer.browse.BrowseJourneyTest#televisionCatalogEpisodeSourceJourneyWithDelayedAddonAndFailedInstall",
]


def command(argv, timeout=600, check=True):
    result = subprocess.run([str(value) for value in argv], capture_output=True, text=True, timeout=timeout)
    if check and result.returncode:
        raise RuntimeError(f"Command failed ({Path(str(argv[0])).name}): {result.stdout}{result.stderr}")
    return result


def select_device(adb, serial=None):
    lines = command([adb, "devices"]).stdout.splitlines()[1:]
    devices = [line.split()[0] for line in lines if len(line.split()) >= 2 and line.split()[1] == "device"]
    if serial:
        if serial not in devices:
            raise RuntimeError("Requested Android device is absent, offline or unauthorized; runtime validation did not run.")
        return serial
    if len(devices) != 1:
        raise RuntimeError("Runtime validation requires exactly one authorized Android device, or ANDROID_SERIAL/--serial. No device checks passed.")
    return devices[0]


def instrumentation_passed(output):
    # adb can exit zero for assertion failure, process crash, or no tests found.
    return bool(re.search(r"^OK \([1-9][0-9]* tests?\)\s*$", output, re.MULTILINE)) and not any(
        marker in output for marker in ("FAILURES!!!", "INSTRUMENTATION_FAILED", "Process crashed", "INSTRUMENTATION_ABORTED"))


def verify(serial=None, adb=None, report_path=None):
    adb = adb or shutil.which("adb")
    if not adb:
        raise RuntimeError("adb is unavailable; attach an authorized Android API 28+ device. Runtime validation did not run.")
    serial = select_device(adb, serial or os.environ.get("ANDROID_SERIAL"))
    prefix = [adb, "-s", serial]
    def device(*arguments, **kwargs):
        return command(prefix + list(arguments), **kwargs)

    # All destructive cleanup below is bounded by this ownership preflight.
    installed_before = device("shell", "pm", "list", "packages").stdout.splitlines()
    for package in PACKAGES:
        if f"package:{package}" in installed_before:
            raise RuntimeError(f"Refusing to overwrite existing {package}. Use a disposable device/profile without Kleer or its test packages.")
    if any("tcp:8765" == field for line in device("reverse", "--list").stdout.splitlines() for field in line.split()[1:2]):
        raise RuntimeError("Device tcp:8765 already has an adb reverse mapping; refusing to replace it.")
    sdk = device("shell", "getprop", "ro.build.version.sdk").stdout.strip()
    if not sdk.isdigit() or int(sdk) < 28:
        raise RuntimeError("Foundation instrumentation requires Android API 28 or later.")
    if not (ROOT / PACKAGES["app.kleer"]).is_file():
        raise RuntimeError("Distribution APK is missing; run scripts/android-build.sh verify-build first.")

    print("Building instrumentation APKs for the already-built native libraries.", flush=True)
    command([ROOT / "scripts/android-build.sh", "gradle", ":app:assembleDebugAndroidTest",
             ":core-bridge:assembleDebugAndroidTest", ":playback:assembleDebugAndroidTest",
             "-x", ":core-bridge:buildNative"])
    report = {
        "startedUtc": datetime.now(timezone.utc).isoformat(), "status": "running", "checks": [],
        "device": {"serial": serial, "api": int(sdk),
                   "model": device("shell", "getprop", "ro.product.model").stdout.strip(),
                   "abis": device("shell", "getprop", "ro.product.cpu.abilist").stdout.strip(),
                   "features": device("shell", "pm", "list", "features").stdout.splitlines()},
        "apkSha256": hashlib.sha256((ROOT / PACKAGES["app.kleer"]).read_bytes()).hexdigest(),
        "run": uuid.uuid4().hex,
        "scope": "Synthetic fixtures; controller integration, Compose input and real Media3. Physical TV, codecs/HDR and live services require separate runs.",
    }
    report_path = Path(report_path or ROOT / "dist/foundation-device-validation.json")
    installed = []
    attempted_packages = []
    attempted_reverse = None
    server = create_server("127.0.0.1", 0, "http://127.0.0.1:8765")
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    try:
        # Record before sending: adb may lose the response after Android applied it.
        attempted_reverse = f"tcp:{server.server_port}"
        device("reverse", "--no-rebind", "tcp:8765", attempted_reverse)
        for package, path in PACKAGES.items():
            attempted_packages.append(package)
            result = device("install", "-t", ROOT / path)
            if "Success" not in result.stdout:
                raise RuntimeError(f"Install did not report success: {package}")
            installed.append(package)

        def instrument(package, test=None, phase=None):
            arguments = ["shell", "am", "instrument", "-w", "-r", "-e", "fixtureBase", "http://127.0.0.1:8765"]
            if test:
                arguments += ["-e", "class", test]
            if phase:
                arguments += ["-e", "foundationPhase", phase, "-e", "foundationRun", report["run"]]
            arguments += [f"{package}/{RUNNER}"]
            result = device(*arguments)
            output = result.stdout + result.stderr
            passed = instrumentation_passed(output)
            name = test or package
            report["checks"].append({"test": name, "phase": phase, "passed": passed, "output": output})
            print(f"{'PASS' if passed else 'FAIL'} {name}{' [' + phase + ']' if phase else ''}", flush=True)
            if not passed:
                raise RuntimeError(f"Instrumentation did not pass: {name}\n{output}")

        instrument("app.kleer.core.test")
        instrument("app.kleer.playback.test")
        # Native singleton ownership cannot be reset by reopening an Activity. Each
        # app method receives a separate instrumentation process, with explicit stops.
        for test in APP_TESTS:
            device("shell", "am", "force-stop", "app.kleer")
            instrument("app.kleer.test", test)
        # This package was freshly installed by this runner. Only this owned data is cleared.
        device("shell", "am", "force-stop", "app.kleer")
        if "Success" not in device("shell", "pm", "clear", "app.kleer").stdout:
            raise RuntimeError("Could not reset this runner's fresh app data before the process-restart journey.")
        instrument("app.kleer.test", FOUNDATION, "seed")
        device("shell", "am", "force-stop", "app.kleer")
        remaining = device("shell", "pidof", "app.kleer", check=False)
        if remaining.returncode != 1 or remaining.stdout.strip() or remaining.stderr.strip():
            raise RuntimeError("Could not establish app process absence after am force-stop; resume evidence would be invalid.")
        report["checks"].append({"test": "am force-stop app.kleer and pidof absence", "passed": True})
        instrument("app.kleer.test", FOUNDATION, "resume")
        report["status"] = "passed"
    except BaseException as error:
        report["status"] = "failed"
        report["error"] = str(error)
        raise
    finally:
        cleanup_errors = []
        for package in reversed(attempted_packages):
            try:
                if package not in installed:
                    # The clean preflight bounds the namespace, while the APK hash
                    # distinguishes our uncertain install from another install.
                    found = device("shell", "pm", "path", package, check=False, timeout=60)
                    if found.returncode in (0, 1) and not found.stdout.strip() and not found.stderr.strip():
                        continue
                    paths = found.stdout.strip().splitlines()
                    if found.returncode or found.stderr.strip() or len(paths) != 1 or not re.fullmatch(
                            r"package:/data/app/[A-Za-z0-9_./=+~-]+\.apk", paths[0]):
                        raise RuntimeError("Installed APK location could not be established")
                    remote_apk = paths[0].removeprefix("package:")
                    checksum = device("shell", "sha256sum", remote_apk, timeout=60).stdout.split()
                    expected = hashlib.sha256((ROOT / PACKAGES[package]).read_bytes()).hexdigest()
                    if not checksum or checksum[0] != expected:
                        raise RuntimeError("Installed APK differs from the attempted fixture APK; preserved")
                result = device("uninstall", package, check=False, timeout=60)
                if result.returncode or "Success" not in result.stdout:
                    cleanup_errors.append(f"Could not uninstall owned package {package}")
            except (OSError, RuntimeError, subprocess.TimeoutExpired) as error:
                cleanup_errors.append(f"Could not reconcile/clean attempted package {package}: {error}. "
                                      f"Reconnect this device and inspect 'pm path {package}' before manual removal.")
        if attempted_reverse is not None:
            try:
                mappings = [line.split() for line in device("reverse", "--list", timeout=60).stdout.splitlines()]
                matching = [fields for fields in mappings if len(fields) == 3 and fields[1] == "tcp:8765"]
                if matching:
                    if len(matching) != 1 or matching[0][2] != attempted_reverse:
                        raise RuntimeError("Reverse tcp:8765 now points elsewhere; preserved")
                    result = device("reverse", "--remove", "tcp:8765", check=False, timeout=60)
                    if result.returncode:
                        cleanup_errors.append("Could not remove owned reverse tcp:8765")
            except (OSError, RuntimeError, subprocess.TimeoutExpired) as error:
                cleanup_errors.append(f"Could not reconcile/clean attempted reverse tcp:8765: {error}. "
                                      f"Reconnect this device and inspect 'adb reverse --list'; only remove tcp:8765 if it still targets {attempted_reverse}.")
        server.shutdown()
        server.server_close()
        thread.join(timeout=5)
        report["cleanupErrors"] = cleanup_errors
        report["attemptedPackages"] = attempted_packages
        report["attemptedReverse"] = {"local": "tcp:8765", "remote": attempted_reverse} if attempted_reverse else None
        report["finishedUtc"] = datetime.now(timezone.utc).isoformat()
        if cleanup_errors:
            report["status"] = "failed"
        report_path.parent.mkdir(parents=True, exist_ok=True)
        report_path.write_text(json.dumps(report, indent=2) + "\n")
        if cleanup_errors:
            raise RuntimeError("; ".join(cleanup_errors))
    print(f"Foundation runtime journeys passed; evidence: {report_path}", flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", help="Authorized adb serial; defaults to ANDROID_SERIAL or the sole device")
    parser.add_argument("--report", type=Path, help="Runtime evidence output; contains device serial and synthetic fixture test output")
    options = parser.parse_args()
    try:
        verify(options.serial, report_path=options.report)
    except (RuntimeError, OSError, subprocess.TimeoutExpired) as error:
        print(str(error), file=sys.stderr)
        sys.exit(1)
