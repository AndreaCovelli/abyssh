#!/usr/bin/env bash
set -euo pipefail

# Include merged side branches and the patch introduced by a merge resolution.
# The zero SHA on a new branch and unreachable tips after force pushes have no
# usable range. The full history includes detached HEAD on a manual run.
range="--all HEAD"
if [[ -n "$BASE" && -n "$TIP" ]] && git rev-parse --verify -q "$BASE^{commit}" >/dev/null &&
    git rev-parse --verify -q "$TIP^{commit}" >/dev/null; then
  range="$BASE..$TIP"
fi
gitleaks git --redact --config .gitleaks.toml --log-opts="--full-history --diff-merges=first-parent $range"
