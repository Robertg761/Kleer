import importlib.util
import contextlib
import io
import hashlib
import json
from pathlib import Path
import subprocess
import tempfile
import unittest
import zipfile
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[2]


def load(name, path):
    spec = importlib.util.spec_from_file_location(name, ROOT / path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


runner = load("foundation_runner", "scripts/verify-foundation.py")
exporter = load("foundation_exporter", "scripts/export-foundation.py")


class FakeServer:
    server_port = 45678
    def serve_forever(self): pass
    def shutdown(self): pass
    def server_close(self): pass


class FoundationRunnerTests(unittest.TestCase):
    def test_adb_zero_exit_is_not_enough_to_pass_instrumentation(self):
        for text in ("", "OK (0 tests)", "FAILURES!!!\nTests run: 1, Failures: 1", "INSTRUMENTATION_FAILED", "Process crashed"):
            self.assertFalse(runner.instrumentation_passed(text))
        self.assertTrue(runner.instrumentation_passed("\nOK (1 test)\nINSTRUMENTATION_CODE: -1\n"))
        self.assertTrue(runner.instrumentation_passed("OK (3 tests)\n"))

    def test_missing_device_fails_explicitly(self):
        with patch.object(runner, "command", return_value=subprocess.CompletedProcess([], 0, "List of devices attached\n", "")):
            with self.assertRaisesRegex(RuntimeError, "authorized Android device"):
                runner.select_device("adb")

    def test_multiple_devices_require_selection(self):
        output = "List of devices attached\na\tdevice\nb\tdevice\n"
        with patch.object(runner, "command", return_value=subprocess.CompletedProcess([], 0, output, "")):
            with self.assertRaisesRegex(RuntimeError, "exactly one"):
                runner.select_device("adb")
            self.assertEqual(runner.select_device("adb", "b"), "b")
            with self.assertRaisesRegex(RuntimeError, "absent"):
                runner.select_device("adb", "c")

    def simulate(self, *, existing=False, reverse=False, fail_test=False, fail_cleanup=False,
                 uncertain_install=False, uncertain_reverse=False, foreign_install=False,
                 foreign_reverse=False, disconnected_cleanup=False):
        calls = []
        packages = {"com.example.unrelated"}
        if existing:
            packages.add("app.kleer")
        mappings = {"tcp:9999": "tcp:9998"}
        if reverse:
            mappings["tcp:8765"] = "tcp:9999"
        def command(arguments, **kwargs):
            args = [str(arg) for arg in arguments]
            calls.append(args)
            if fail_cleanup and "uninstall" in args:
                raise subprocess.TimeoutExpired(args, 60)
            if disconnected_cleanup and (args[-4:-1] == ["shell", "pm", "path"] or
                                         args[-2:] == ["reverse", "--list"] and "tcp:8765" in mappings):
                raise RuntimeError("Device disconnected")
            output = ""
            if args == ["adb", "devices"]:
                output = "List of devices attached\nfixture-device\tdevice\n"
            elif args[-3:] == ["pm", "list", "packages"]:
                output = "\n".join(f"package:{package}" for package in sorted(packages)) + "\n"
            elif args[-2:] == ["reverse", "--list"]:
                output = "\n".join(f"fixture-device {local} {remote}" for local, remote in mappings.items()) + "\n"
            elif "--no-rebind" in args:
                mappings[args[-2]] = "tcp:44444" if foreign_reverse else args[-1]
                if uncertain_reverse:
                    raise subprocess.TimeoutExpired(args, 600)
            elif "--remove" in args:
                mappings.pop(args[-1])
            elif "install" in args:
                package = next(package for package, path in runner.PACKAGES.items() if args[-1].endswith(path))
                packages.add(package)
                if uncertain_install:
                    raise subprocess.TimeoutExpired(args, 600)
                output = "Success\n"
            elif args[-4:-1] == ["shell", "pm", "path"]:
                if args[-1] in packages:
                    output = f"package:/data/app/fixture/{args[-1]}/base.apk\n"
            elif "sha256sum" in args:
                digest = hashlib.sha256(b"foreign APK" if foreign_install else b"synthetic APK").hexdigest()
                output = f"{digest}  {args[-1]}\n"
            elif "uninstall" in args:
                packages.remove(args[-1])
                output = "Success\n"
            elif args[-1] == "ro.build.version.sdk": output = "35\n"
            elif args[-1] == "ro.product.model": output = "Synthetic device\n"
            elif args[-1] == "ro.product.cpu.abilist": output = "arm64-v8a\n"
            elif "clear" in args: output = "Success\n"
            elif "instrument" in args:
                output = "FAILURES!!!\n" if fail_test else "OK (1 test)\n"
            return subprocess.CompletedProcess(args, 1 if "pidof" in args else 0, output, "")
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            for file in runner.PACKAGES.values():
                path = root / file
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_bytes(b"synthetic APK")
            with patch.object(runner, "ROOT", root), patch.object(runner, "command", side_effect=command), patch.object(runner, "create_server", return_value=FakeServer()):
                error = None
                try:
                    with contextlib.redirect_stdout(io.StringIO()):
                        runner.verify(serial="fixture-device", adb="adb")
                except (RuntimeError, subprocess.TimeoutExpired) as failure:
                    error = failure
                path = root / "dist/foundation-device-validation.json"
                report = json.loads(path.read_text()) if path.is_file() else None
            self.assertIn("com.example.unrelated", packages)
            self.assertEqual(mappings.get("tcp:9999"), "tcp:9998")
            return calls, error, report

    def test_preexisting_user_installation_is_never_mutated(self):
        calls, error, report = self.simulate(existing=True)
        self.assertIn("Refusing to overwrite", str(error))
        self.assertFalse(any("install" in call or "clear" in call or "uninstall" in call for call in calls))
        self.assertIsNone(report)

    def test_preexisting_reverse_mapping_is_preserved(self):
        calls, error, _ = self.simulate(reverse=True)
        self.assertIn("refusing to replace", str(error))
        self.assertFalse(any("--remove" in call or "--no-rebind" in call for call in calls))

    def test_real_restart_boundary_has_no_data_clear_between_phases(self):
        calls, error, report = self.simulate()
        self.assertIsNone(error)
        self.assertEqual(report["status"], "passed")
        seed = next(i for i, call in enumerate(calls) if "foundationPhase" in call and "seed" in call)
        resume = next(i for i, call in enumerate(calls) if "foundationPhase" in call and "resume" in call)
        between = calls[seed + 1:resume]
        self.assertTrue(any(call[-3:] == ["am", "force-stop", "app.kleer"] for call in between))
        self.assertTrue(any(call[-2:] == ["pidof", "app.kleer"] for call in between))
        self.assertFalse(any("clear" in call or "install" in call or "uninstall" in call for call in between))
        self.assertEqual(sum("uninstall" in call for call in calls), len(runner.PACKAGES))
        self.assertTrue(any(call[-3:] == ["reverse", "--remove", "tcp:8765"] for call in calls))

    def test_failed_instrumentation_reports_failure_and_cleans_owned_state(self):
        calls, error, report = self.simulate(fail_test=True)
        self.assertIn("Instrumentation did not pass", str(error))
        self.assertEqual(report["status"], "failed")
        self.assertEqual(sum("uninstall" in call for call in calls), len(runner.PACKAGES))
        self.assertTrue(any("--remove" in call for call in calls))
        self.assertFalse(any("resume" in call for call in calls))

    def test_cleanup_timeout_still_removes_mapping_and_writes_failed_evidence(self):
        calls, error, report = self.simulate(fail_cleanup=True)
        self.assertIn("Could not reconcile/clean attempted package", str(error))
        self.assertEqual(report["status"], "failed")
        self.assertEqual(len(report["cleanupErrors"]), len(runner.PACKAGES))
        self.assertTrue(any("--remove" in call for call in calls))

    def test_install_applied_then_host_timeout_is_reconciled_and_cleaned(self):
        calls, error, report = self.simulate(uncertain_install=True)
        self.assertIsInstance(error, subprocess.TimeoutExpired)
        self.assertEqual(report["status"], "failed")
        self.assertEqual(report["attemptedPackages"], ["app.kleer"])
        self.assertEqual(report["cleanupErrors"], [])
        self.assertTrue(any("sha256sum" in call for call in calls))
        self.assertEqual([call[-1] for call in calls if "uninstall" in call], ["app.kleer"])
        self.assertTrue(any("--remove" in call for call in calls))

    def test_reverse_applied_then_host_timeout_is_reconciled_and_cleaned(self):
        calls, error, report = self.simulate(uncertain_reverse=True)
        self.assertIsInstance(error, subprocess.TimeoutExpired)
        self.assertEqual(report["status"], "failed")
        self.assertEqual(report["cleanupErrors"], [])
        self.assertEqual(report["attemptedPackages"], [])
        self.assertEqual(report["attemptedReverse"], {"local": "tcp:8765", "remote": "tcp:45678"})
        self.assertFalse(any("install" in call or "uninstall" in call for call in calls))
        self.assertTrue(any("--remove" in call for call in calls))

    def test_uncertain_install_preserves_different_apk_and_reports_recovery(self):
        calls, error, report = self.simulate(uncertain_install=True, foreign_install=True)
        self.assertIn("differs from the attempted fixture APK; preserved", str(error))
        self.assertIn("pm path app.kleer", report["cleanupErrors"][0])
        self.assertFalse(any("uninstall" in call for call in calls))
        self.assertTrue(any("--remove" in call for call in calls))

    def test_uncertain_reverse_preserves_different_target_and_reports_recovery(self):
        calls, error, report = self.simulate(uncertain_reverse=True, foreign_reverse=True)
        self.assertIn("now points elsewhere; preserved", str(error))
        self.assertIn("adb reverse --list", report["cleanupErrors"][0])
        self.assertFalse(any("--remove" in call for call in calls))

    def test_disconnection_records_unresolved_ownership_without_blind_cleanup(self):
        calls, error, report = self.simulate(uncertain_install=True, disconnected_cleanup=True)
        self.assertIn("Device disconnected", str(error))
        self.assertEqual(report["status"], "failed")
        self.assertEqual(len(report["cleanupErrors"]), 2)
        self.assertFalse(any("uninstall" in call or "--remove" in call for call in calls))


class FoundationExportTests(unittest.TestCase):
    # Relevant lines captured from the pinned aapt2 dump badging of app-debug.apk.
    BADGING = """package: name='app.kleer' versionCode='1' versionName='0.1.0-dev' platformBuildVersionName='15' platformBuildVersionCode='35' compileSdkVersion='35' compileSdkVersionCodename='15'
minSdkVersion:'28'
targetSdkVersion:'35'
launchable-activity: name='app.kleer.MainActivity'  label='' icon=''
leanback-launchable-activity: name='app.kleer.MainActivity'  label='' icon='' banner=''
"""

    def export_fixture(self, badging, apk, dist):
        with zipfile.ZipFile(apk, "w") as archive:
            for bundled, source in exporter.NOTICES.items():
                archive.writestr(f"assets/third_party/{bundled}", (ROOT / source).read_bytes())

        def output(*arguments):
            if arguments[0] == "python3":
                return "Native inspection passed\n"
            if arguments[:3] == ("aapt2", "dump", "badging"):
                return badging
            if arguments[:3] == ("aapt2", "dump", "xmltree"):
                return "AndroidManifest.xml inspection\n"
            if arguments == ("git", "rev-parse", "HEAD"):
                return "fixture-commit\n"
            if arguments == ("git", "status", "--porcelain"):
                return ""
            raise AssertionError(f"Unexpected export command: {arguments}")

        with patch.object(exporter, "output", side_effect=output), contextlib.redirect_stdout(io.StringIO()):
            exporter.export(apk, dist, "aapt2")

    def test_pinned_aapt2_minimum_api_output_exports_evidence(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            apk, dist = root / "source.apk", root / "dist"
            self.export_fixture(self.BADGING, apk, dist)
            self.assertEqual((dist / "kleer-foundation-debug.apk").read_bytes(), apk.read_bytes())
            self.assertIn(self.BADGING, (dist / "foundation-manifest.txt").read_text())
            record = json.loads((dist / "foundation-build.json").read_text())
            self.assertEqual(record["sha256"], hashlib.sha256(apk.read_bytes()).hexdigest())

    def test_wrong_or_missing_minimum_api_preserves_distribution(self):
        for replacement in ("minSdkVersion:'27'", "minSdkVersion:'29'", "sdkVersion:'28'", ""):
            with self.subTest(minimum_api=replacement), tempfile.TemporaryDirectory() as temporary:
                root = Path(temporary)
                apk, dist = root / "source.apk", root / "dist"
                dist.mkdir()
                delivered = dist / "kleer-foundation-debug.apk"
                delivered.write_bytes(b"previous APK")
                badging = self.BADGING.replace("minSdkVersion:'28'", replacement)
                with self.assertRaisesRegex(ValueError, "manifest evidence missing"):
                    self.export_fixture(badging, apk, dist)
                self.assertEqual(delivered.read_bytes(), b"previous APK")
                self.assertEqual(list(dist.iterdir()), [delivered])

    def test_missing_and_changed_primary_notices_are_rejected(self):
        with tempfile.TemporaryDirectory() as temporary:
            apk = Path(temporary) / "fixture.apk"
            with zipfile.ZipFile(apk, "w") as archive:
                archive.writestr("assets/third_party/THIRD_PARTY_NOTICES.md", b"not the notice inventory")
            with self.assertRaisesRegex(ValueError, "differs from source"):
                exporter.inspect_notices(apk)
            with zipfile.ZipFile(apk, "w") as archive:
                archive.writestr("empty", b"")
            with self.assertRaisesRegex(ValueError, "missing bundled notice"):
                exporter.inspect_notices(apk)

    def test_exact_primary_notices_pass(self):
        with tempfile.TemporaryDirectory() as temporary:
            apk = Path(temporary) / "fixture.apk"
            with zipfile.ZipFile(apk, "w") as archive:
                for bundled, source in exporter.NOTICES.items():
                    archive.writestr(f"assets/third_party/{bundled}", (ROOT / source).read_bytes())
            exporter.inspect_notices(apk)

    def test_missing_or_changed_torrent_notices_are_rejected(self):
        for missing in (True, False):
            with self.subTest(missing=missing), tempfile.TemporaryDirectory() as temporary:
                apk = Path(temporary) / "fixture.apk"
                notice = "torrent/libdatachannel-source-notices.txt"
                with zipfile.ZipFile(apk, "w") as archive:
                    for bundled, source in exporter.NOTICES.items():
                        if bundled != notice:
                            archive.writestr(f"assets/third_party/{bundled}", (ROOT / source).read_bytes())
                    if not missing:
                        archive.writestr(f"assets/third_party/{notice}", b"altered covered-source notice")
                with self.assertRaisesRegex(ValueError, "bundled notice"):
                    exporter.inspect_notices(apk)

    def test_failed_manifest_inspection_does_not_replace_distribution(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            apk = root / "source.apk"
            apk.write_bytes(b"invalid new APK")
            dist = root / "dist"
            dist.mkdir()
            delivered = dist / "kleer-foundation-debug.apk"
            delivered.write_bytes(b"previous APK")
            with patch.object(exporter, "output", return_value=""):
                with self.assertRaisesRegex(ValueError, "manifest evidence missing"):
                    exporter.export(apk, dist, "aapt2")
            self.assertEqual(delivered.read_bytes(), b"previous APK")
            self.assertEqual(list(dist.iterdir()), [delivered])


if __name__ == "__main__":
    unittest.main()
