#!/usr/bin/env bash
set -euo pipefail

# Query the latest jobs so a device-only rerun can see the earlier native build.
native_status() {
  gh api "repos/$GITHUB_REPOSITORY/actions/runs/$GITHUB_RUN_ID/jobs" \
    --jq '.jobs[] | select(.name == "Native x86_64") | .conclusion // "pending"'
}

# On a cache hit the library usually arrives during setup. In that case
# leave everything to the single Gradle invocation that runs the tests.
result=$(native_status)
if [[ -z "$result" || "$result" == pending ]]; then
  # Even assembling just the test APK would merge the app's JNI inputs.
  # Stop at dexing instead. Minifying the tests also runs R8 on the app.
  if [[ "$BUILD" == minified ]]; then
    args=(-PtestBuildType=minified minifyMinifiedAndroidTestWithR8)
  else
    args=(mergeProjectDexDebug mergeExtDexDebug
          mergeProjectDexDebugAndroidTest mergeExtDexDebugAndroidTest)
  fi
  env -u GH_TOKEN ./gradlew dev34Setup "${args[@]}" --console=plain \
    -Pkotlin.daemon.jvmargs="-Xmx1g -XX:ReservedCodeCacheSize=320m" \
    -Pandroid.testoptions.manageddevices.emulator.gpu=swiftshader_indirect &
  gradle_pid=$!
  trap 'kill "$gradle_pid" 2>/dev/null || true' EXIT

  # Fail as soon as either build fails, even if the other is still running.
  while [[ -z "$result" || "$result" == pending ]]; do
    sleep 10
    if [[ -v gradle_pid ]] && ! kill -0 "$gradle_pid" 2>/dev/null; then
      wait "$gradle_pid"
      trap - EXIT
      unset gradle_pid
    fi
    result=$(native_status)
  done
fi

if [[ "$result" != success ]]; then
  echo "::error::Native x86_64 finished with $result"
  exit 1
fi
if [[ -v gradle_pid ]]; then
  wait "$gradle_pid"
  trap - EXIT
fi
