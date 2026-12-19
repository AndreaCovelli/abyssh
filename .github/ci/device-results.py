"""Reject empty, skipped or incomplete device runs, even if Gradle succeeded."""

import sys
import xml.etree.ElementTree as ET
from pathlib import Path

results = Path("android/app/build/outputs/androidTest-results/managedDevice") / sys.argv[1]
passed = set()
for report in results.rglob("TEST-*.xml"):
    for case in ET.parse(report).iter("testcase"):
        if not any(child.tag in {"skipped", "failure", "error"} for child in case):
            passed.add((case.attrib["classname"].split(".")[-1], case.attrib["name"]))

required = {
    ("SshConnectionTest", "aKeyLoginRunsACommandInAShell"),
    ("SshConnectionTest", "aKeyEncryptedOnThePhoneLogsIn"),
}
if missing := required - passed:
    sys.exit(f"::error::Missing successful SSH tests in {results}: {sorted(missing)}")
if not any(cls == "MinifiedSmokeTest" for cls, _ in passed):
    sys.exit("::error::No successful smoke tests")
if sys.argv[1] == "debug" and not any(
    cls not in {"SshConnectionTest", "MinifiedSmokeTest"} for cls, _ in passed
):
    sys.exit("::error::No successful debug-only tests")
print(f"{len(passed)} distinct device tests passed")
