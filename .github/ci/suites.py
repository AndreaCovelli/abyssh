"""Select suites from the checkout GitHub will test, including both sides of renames."""

import hashlib
import json
import os
import subprocess
import tomllib
from pathlib import Path

DEVICES = {"debug", "minified"}
ANDROID = {"android"} | DEVICES
NATIVE = {"native"} | DEVICES
ALL = ANDROID | NATIVE | {"docs", "actions"}
MISE_SUITES = {
    "github:rvben/rumdl": {"docs"},
    "github:kjanat/actionlint": {"actions"},
    "gitleaks": set(),  # Secrets always runs.
    "java": ANDROID | NATIVE,
    "zig": NATIVE,
    "native": NATIVE,
    "deps:zig": {"native"},
    "check:android": {"android"},
    "check:actions": {"actions"},
    "check:docs": {"docs"},
}


def git(*args):
    return subprocess.check_output(["git", *args])


def mise_changes(before, after):
    """Tool-only bumps (including lock metadata) need only the affected suites."""
    changed = set()
    for section in before.keys() | after.keys():
        old, new = before.get(section, {}), after.get(section, {})
        if old == new:
            continue
        if section not in {"tools", "tasks"}:
            return ALL
        for key in old.keys() | new.keys():
            if old.get(key) != new.get(key):
                changed |= MISE_SUITES.get(key, ALL)
    return changed


def native_mise_hash(config, lock):
    """Keep global settings and unknown inputs. Ignore tools and tasks unrelated to devices."""
    inputs = []
    for data in (config, lock):
        filtered = data.copy()
        for section in ("tools", "tasks"):
            if section in data:
                filtered[section] = {
                    key: value
                    for key, value in data[section].items()
                    if MISE_SUITES.get(key, ALL) & DEVICES
                }
        inputs.append(filtered)
    return hashlib.sha256(json.dumps(inputs).encode()).hexdigest()


def affected(path, base):
    if path in {"mise.toml", "mise.lock"}:
        return mise_changes(
            tomllib.loads(git("show", f"{base}:{path}").decode()),
            tomllib.loads(Path(path).read_text()),
        )
    if path in {".github/workflows/ci.yml", ".github/ci/suites.py", ".gitattributes"}:
        return ALL
    if path == ".github/ci/device-results.py":
        # The Actions job runs test_ci.py, which covers its failure cases.
        return DEVICES | {"actions"}
    if path.startswith((".github/workflows/", ".github/actionlint.", ".github/ci/")):
        return {"actions"}
    if path.startswith("zig-src/"):
        return NATIVE
    if path == "mise-tasks/check/native":
        # test_ci.py checks its JNI name parser.
        return {"native", "actions"}
    if path == "mise-tasks/release":
        # test_ci.py checks its version bumps.
        return {"actions"}
    if path == "mise-tasks/check/_default":
        return {"docs", "actions", "android"}
    if path == ".editorconfig" or path.startswith(
        ("android/config/detekt/", "android/app/src/test/")
    ):
        return {"android"}
    if path.startswith(
        (
            "android/app/src/androidTest/java/",
            "android/app/src/sharedTest/",
            "android/app/src/debug/",
            "android/app/schemas/",
        )
    ):
        return {"android", "debug"}
    if path.startswith(("android/app/proguard-", "android/app/src/minified/")):
        return {"minified"}
    if path.startswith("android/app/src/main/java/") and path.endswith(".kt"):
        # Check both revisions so removing a declaration still checks the exports.
        match = subprocess.run(
            ["git", "grep", "-qF", "external fun", base, "HEAD", "--", f":(literal){path}"],
            check=False,
        )
        if path.endswith("Bridge.kt") or match.returncode != 1:  # Includes Git errors.
            return ANDROID | {"native"}
    if path.startswith("android/"):
        return ANDROID
    if path.endswith(".md") or path in {".rumdl.toml", ".gitignore"}:
        return {"docs"}
    return set()


def select(base):
    if not base or base == "0" * 40:
        return ALL
    try:
        paths = git("diff", "--name-only", "--no-renames", "-z", base, "HEAD").split(b"\0")
        suites = set()
        for path in filter(None, paths):
            suites |= affected(os.fsdecode(path), base)
        return suites
    except (subprocess.CalledProcessError, OSError, ValueError):
        print("::warning::Cannot compare build inputs. Running all suites.")
        return ALL


if __name__ == "__main__":
    suites = select(os.environ["BASE"])
    print("Selected suites:", sorted(suites))
    with open(os.environ["GITHUB_OUTPUT"], "a") as out:
        for suite in sorted(ALL - DEVICES):
            print(f"{suite}={str(suite in suites).lower()}", file=out)
        print(f"devices={json.dumps(sorted(suites & DEVICES))}", file=out)
        print("zig_tree=" + git("rev-parse", "HEAD:zig-src").decode().strip(), file=out)
        if suites & DEVICES:
            try:
                config = tomllib.loads(Path("mise.toml").read_text())
                lock = tomllib.loads(Path("mise.lock").read_text())
                print("native_mise=" + native_mise_hash(config, lock), file=out)
            except (OSError, ValueError, TypeError):
                print("::warning::Cannot read native build inputs. Skipping the library cache.")
