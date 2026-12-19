#!/usr/bin/env bash
# A tag can arrive before its push run exists. Only the latest main push
# attempt for the tagged SHA and the CI workflow may authorize publishing.
set -euo pipefail

api="repos/$GITHUB_REPOSITORY/actions"
while ((SECONDS < 1800)); do
  run=$(gh api "$api/workflows/ci.yml/runs?event=push&branch=main&head_sha=$GITHUB_SHA" \
    --jq '.workflow_runs | max_by(.run_number)')
  if [[ $(jq -r '.status' <<<"$run") == completed ]]; then
    conclusion=$(jq -r '.conclusion' <<<"$run")
    if [[ "$conclusion" != success ]]; then
      echo "::error::Main CI finished as $conclusion on $GITHUB_SHA"
      exit 1
    fi

    attempt=$(jq -r '"\(.id)/attempts/\(.run_attempt)"' <<<"$run")
    if gh api "$api/runs/$attempt/jobs?per_page=100" |
      jq -e 'any(.jobs[]; .name == "Validate" and .conclusion == "success")' >/dev/null; then
      echo "Main CI passed on $GITHUB_SHA"
      exit 0
    fi
    echo "::error::Missing successful Validate job on $GITHUB_SHA"
    exit 1
  fi
  sleep 30
done
echo "::error::Main CI did not finish on $GITHUB_SHA within 30 minutes. Re-run after CI completes."
exit 1
