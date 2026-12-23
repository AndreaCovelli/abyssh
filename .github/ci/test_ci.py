"""Offline regression tests for CI selection, required device results, and repository scripts."""

import os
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
            "mise-tasks/check/native": {"native", "actions"},
            "mise-tasks/release": {"actions"},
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

    def test_emulator_library_inputs(self):
        config = {"tools": {"zig": "1"}, "tasks": {"native": {"run": "zig build jni"}}}
        lock = {"tools": {"zig": [{"checksum": "abc"}]}}
        key = suites.native_mise_hash(config, lock)
        config["tools"]["github:rvben/rumdl"] = "2"
        lock["tools"]["github:rvben/rumdl"] = [{"checksum": "def"}]
        config["tasks"]["check:android"] = {"run": "./gradlew check"}
        self.assertEqual(suites.native_mise_hash(config, lock), key)

        for change in (
            {"tools": {"zig": "2"}},
            {"tools": {"zig": "1", "unknown": "1"}},
            {"tasks": {"native": {"run": "zig build -Doptimize=ReleaseFast jni"}}},
            {"settings": {"lockfile": True}},
        ):
            with self.subTest(change=change):
                self.assertNotEqual(suites.native_mise_hash(config | change, lock), key)
        lock["tools"]["zig"][0]["checksum"] = "updated"
        self.assertNotEqual(suites.native_mise_hash(config, lock), key)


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


ROOT = Path(__file__).resolve().parents[2]


class JniNamesTest(unittest.TestCase):
    def test_private_external_fun(self):
        with tempfile.TemporaryDirectory() as root:
            (Path(root) / "Bridge.kt").write_text(
                "package io.example.my_app\n"
                "\n"
                "class FooBridge {\n"
                "    private external fun nativeDo_Thing(handle: Long): Int\n"
                "}\n"
            )
            run = subprocess.run(
                ["bash", ROOT / "mise-tasks/check/native", "--declared", root],
                check=False,
                capture_output=True,
                text=True,
            )
        self.assertEqual(run.returncode, 0, run.stderr)
        self.assertEqual(run.stdout, "Java_io_example_my_1app_FooBridge_nativeDo_1Thing\n")


class ReleaseTest(unittest.TestCase):
    """The commit that sets the bump is the newest, with over 64 KB of log after it."""

    FILLER = 2000

    def release(self, last, subject, body=""):
        with tempfile.TemporaryDirectory() as repo:
            env = {
                **os.environ,
                "GIT_CONFIG_GLOBAL": os.devnull,
                "GIT_CONFIG_NOSYSTEM": "1",
                "GIT_AUTHOR_NAME": "Test",
                "GIT_AUTHOR_EMAIL": "test@example.com",
                "GIT_COMMITTER_NAME": "Test",
                "GIT_COMMITTER_EMAIL": "test@example.com",
            }

            def git(*args, **kwargs):
                return subprocess.run(
                    ["git", *args], cwd=repo, env=env, check=True, capture_output=True, **kwargs
                )

            git("init", "-q", "-b", "main")
            messages = ["chore: start"]
            messages += [f"fix: change {i:04} of the filler history\n\n{'x' * 60}" for i in range(self.FILLER)]
            messages.append(f"{subject}\n\n{body}" if body else subject)
            stream = []
            for mark, message in enumerate(messages, 1):
                data = message.encode()
                stream.append(
                    f"commit refs/heads/main\nmark :{mark}\n"
                    f"committer Test <test@example.com> {1700000000 + mark} +0000\n"
                    f"data {len(data)}\n".encode()
                    + data
                    + b"\n"
                )
            stream.append(f"reset refs/tags/{last}\nfrom :1\n".encode())
            git("fast-import", "--quiet", input=b"".join(stream))
            run = subprocess.run(
                ["bash", ROOT / "mise-tasks/release"],
                cwd=repo,
                env=env,
                check=False,
                capture_output=True,
                text=True,
            )
            self.assertEqual(run.returncode, 0, run.stderr)
            return git("tag", "-l", "--sort=-v:refname", "v*", text=True).stdout.split()[0]

    def test_breaking_subject_before_1_0_bumps_minor(self):
        self.assertEqual(self.release("v0.3.2", "feat!: drop the old format"), "v0.4.0")

    def test_breaking_change_footer(self):
        self.assertEqual(
            self.release("v0.3.2", "fix: rename the setting", "BREAKING CHANGE: the old name is gone"),
            "v0.4.0",
        )

    def test_feat_after_1_0_bumps_minor(self):
        self.assertEqual(self.release("v1.2.3", "feat(files): add uploads"), "v1.3.0")

    def test_fixes_bump_patch(self):
        self.assertEqual(self.release("v1.2.3", "fix: a typo"), "v1.2.4")


if __name__ == "__main__":
    unittest.main()
