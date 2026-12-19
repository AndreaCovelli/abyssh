"""Offline regression tests for CI selection and required device results."""

import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

import suites


class SelectionTest(unittest.TestCase):
    def test_paths(self):
        for path, expected in {
            "README.md": {"docs"},
            ".rumdl.toml": {"docs"},
            ".github/workflows/release.yml": {"actions"},
            ".github/workflows/dependency-submission.yml": {"actions"},
            ".github/workflows/ci.yml": suites.ALL,
            ".github/ci/device-results.py": suites.DEVICES | {"actions"},
            ".editorconfig": {"android"},
            "android/app/src/test/java/UnitTest.kt": {"android"},
            "android/app/src/sharedTest/java/Fixtures.kt": {"android", "debug"},
            "android/app/src/androidTest/java/UiTest.kt": {"android", "debug"},
            "android/app/src/androidTest/minified/java/Smoke.kt": suites.ANDROID,
            "android/app/src/main/assets/README.md": suites.ANDROID,
            "android/app/src/main/java/FooBridge.kt": suites.ANDROID | {"native"},
            "android/app/proguard-rules.pro": {"minified"},
            "android/app/build.gradle.kts": suites.ANDROID,
            "zig-src/src/vendor/libssh2/build.zig.zon": suites.NATIVE,
            "mise-tasks/check/native": {"native"},
        }.items():
            with self.subTest(path=path):
                self.assertEqual(suites.affected(path, "HEAD"), expected)

    def test_tools_and_tasks(self):
        self.assertEqual(suites.select(""), suites.ALL)
        self.assertEqual(suites.select("0" * 40), suites.ALL)
        for key, expected in {
            "github:rvben/rumdl": {"docs"},
            "github:kjanat/actionlint": {"actions"},
            "zig": suites.NATIVE,
            "java": suites.ANDROID | suites.NATIVE,
        }.items():
            with self.subTest(tool=key):
                before = {"tools": {key: [{"version": "1"}]}}
                after = {"tools": {key: [{"version": "2"}]}}
                self.assertEqual(suites.mise_changes(before, after), expected)
        self.assertEqual(suites.mise_changes({}, {"tasks": {"native": {}}}), suites.NATIVE)


class DeviceTest(unittest.TestCase):
    def test_reports(self):
        script = Path(__file__).with_name("device-results.py").resolve()
        with tempfile.TemporaryDirectory() as root:
            results = Path(root) / "android/app/build/outputs/androidTest-results/managedDevice"

            def check(build, cases, success):
                report = results / build / "dev34/TEST-dev34.xml"
                report.parent.mkdir(parents=True, exist_ok=True)
                report.write_text(f"<testsuite>{cases}</testsuite>")
                run = subprocess.run(
                    [sys.executable, script, build],
                    cwd=root,
                    check=False,
                    capture_output=True,
                    text=True,
                )
                self.assertEqual(run.returncode == 0, success, run.stderr)

            ssh = (
                '<testcase classname="app.SshConnectionTest" name="aKeyLoginRunsACommandInAShell"/>'
            )
            smoke = '<testcase classname="app.MinifiedSmokeTest" name="theAppStarts"/>'
            second = (
                '<testcase name="aKeyEncryptedOnThePhoneLogsIn" classname="app.SshConnectionTest">'
            )
            check("minified", "", False)
            check("minified", smoke + ssh * 2, False)
            check("minified", smoke + ssh + second + "<skipped/></testcase>", False)
            passed = smoke + ssh + second + "</testcase>"
            check("minified", passed, True)
            check("debug", passed, False)
            check("debug", passed + '<testcase classname="UiTest" name="launch"/>', True)


if __name__ == "__main__":
    unittest.main()
