"""Offline regression tests for required device results and repository scripts."""

import os
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path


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


class PrepareDeviceTest(unittest.TestCase):
    def prepare(self, statuses, gradle="exit 0", build="debug"):
        with tempfile.TemporaryDirectory() as root:
            def command(name, body):
                path = Path(root) / name
                path.write_text("#!/bin/bash\n" + body + "\n")
                path.chmod(0o755)

            # Return one job result per poll. An unexpected poll fails the test.
            Path(root, "statuses").write_text("\n".join(statuses) + "\n")
            command("gh", 'read -r result < statuses || exit 2; sed -i 1d statuses; echo "$result"')
            command("sleep", "/bin/sleep 0.05")
            command("gradlew", 'echo "$@" >> tasks\n' + gradle)
            run = subprocess.run(
                ["bash", ROOT / ".github/ci/prepare-device.sh"],
                cwd=root,
                env={
                    **os.environ,
                    "PATH": root + os.pathsep + os.environ["PATH"],
                    "BUILD": build,
                    "GITHUB_REPOSITORY": "owner/repo",
                    "GITHUB_RUN_ID": "123",
                },
                capture_output=True,
                text=True,
                timeout=5,
            )
            tasks = Path(root, "tasks")
            return run.returncode, tasks.read_text().splitlines() if tasks.exists() else []

    def test_ready_library_skips_preparation(self):
        self.assertEqual(self.prepare(["success"]), (0, []))

    def test_build_once_while_waiting(self):
        for build, task in (
            ("debug", "mergeProjectDexDebug"),
            ("minified", "minifyMinifiedAndroidTestWithR8"),
        ):
            code, tasks = self.prepare(["", "pending", "success"], build=build)
            self.assertEqual(code, 0)
            self.assertEqual(len(tasks), 1)
            self.assertIn(task, tasks[0].split())

    def test_native_failure_stops_gradle(self):
        code, _ = self.prepare(["pending", "failure"], "exec /bin/sleep 30")
        self.assertEqual(code, 1)

    def test_gradle_failure_fails_preparation(self):
        code, _ = self.prepare(["pending", "success"], "exit 7")
        self.assertEqual(code, 7)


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
