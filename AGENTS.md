# AGENTS.md

## Design

- Make architectural decisions as if you were building Abyssh from scratch. Choose the
  cleanest design that meets the requirements.

## Checks

- Run `mise run check` before every commit. It leaves out:
  - `mise run check:native`, needed after changing a `*Bridge.kt` or `zig-src/`. It
    finds the pinned NDK through `ANDROID_HOME` and leaves a fresh arm64 library in
    `jniLibs/`.
  - `python3 -B .github/ci/test_ci.py`, needed after changing `.github/ci/`,
    `mise-tasks/release`, or `mise-tasks/check/native`.
  - Device tests, which it only compiles.
- Run one Gradle build at a time.
- Format with `mise run format`, and Zig with `cd zig-src && zig build fmt`.

## Device tests

- On a phone, use `mise run test:device`. Calling `connectedDebugAndroidTest` directly
  uninstalls the app afterwards, with the hosts and keys saved in it.
- Without a phone, use the Gradle-managed emulator: build its library with
  `mise run native -Dtarget=x86_64-linux-android`, which needs `ANDROID_NDK_HOME` set to
  the pinned NDK, then run `cd android && ./gradlew dev34DebugAndroidTest`. Rebuild that
  library after every Zig change, since `check:native` refreshes only arm64.
- `SshConnectionTest` skips itself unless it gets a server through instrumentation
  arguments; its KDoc explains the setup. A local pass may not have covered SSH.
- Tests in `androidTest/minified/` also run against the R8 build, so they can call only
  code that the app itself uses.
- After changing the bridge, SSH, or the terminal, also open a connection on a device
  and check `adb logcat` for crashes. Say so when no device was available.

## Kotlin and Zig

- `check:native` compares only the names of JNI exports. Nothing checks these pairs, so
  change both sides together:
  - parameter and return types of an `external fun` and its export
  - the snapshot buffers written by `abyssh_snapshot.zig` and read by
    `TerminalSnapshot.kt`; the JVM tests build their own buffers and pass regardless
  - `GhosttyKey.kt` and the order of Ghostty's `Key` enum, when updating Ghostty
- A new bridge file is compiled only once the `comptime` block in `zignal_png.zig`
  imports it.
- JVM tests run without the native library. Check `isLoaded()` before calling a bridge.
- Treat every value that crosses JNI as untrusted: check lengths and null handles.
- Put logic that needs no Android in a file that doesn't import `c`, and add its tests
  to the `test` step in `build.zig`. Tests in a file missing there never run.
- Check Zig 0.17 APIs against the source in `zig env`'s `std_dir`, and dependencies in
  `zig-src/zig-pkg/`, not from memory. The bridges have no `std.Io` instance: use
  `time.zig` for clocks and `std.c` for the rest.
- The NDK version is pinned in `android/app/build.gradle.kts`,
  `mise-tasks/check/native`, `ci.yml`, and `release.yml` (twice). Change them together.

## Stored data

- To change the schema, bump the version in `AppDatabase.kt`, add an `AutoMigration`,
  build, commit the generated schema JSON, and extend `MigrationPathTest`.
- A new `HostProfile` or `SshKey` field is silently lost from backups until you add it to
  `AbysshBackupModels.kt` and `AbysshBackupCodec.kt`. Bump `PAYLOAD_VERSION` and keep
  reading the older versions.
- Seal a new secret column in its DAO with its own `SecretBox.Slot`, and leave it out of
  the entity's `toString()`.
- Never put passwords, keys, passphrases, or session output in logs, exceptions, or test
  failure messages.
- Update `PRIVACY.md` when a change affects what the app stores, sends, or asks
  permission for.

## Android conventions

- Don't add a DI framework: use `getInstance(context)` singletons and a
  `factory(application)` per ViewModel.
- Build screens from the `Abyss*` components, not the Material 3 widgets they wrap.
  Set literal values such as hosts, paths, and commands in monospace. Add icons as
  vector drawables, not Canvas drawings or Unicode glyphs.
- When code crosses a Detekt threshold, split it. Only the JNI bridges suppress
  `TooManyFunctions`. A `TooGenericExceptionCaught` suppression needs a comment saying
  why.
- Change `compileSdk`, `targetSdk`, or `minSdk` in a commit of its own, and ask before
  raising `minSdk`.

## CI

- Add every new job in `ci.yml` to the `needs` of `Validate`, the only check that `main`
  requires. A failure in a job missing there doesn't block a merge.
- The `paths` lists in `ci.yml` map changed files to jobs, and a path in no list runs
  none. Add new top-level files and directories there.

## Git and releases

- Use Conventional Commits with a scope, `<type>(<scope>): <description>`, and `!` for
  breaking changes. Pull requests are squashed, so their titles follow the same format.
  `mise run release` computes the next version from these subjects.
- Release only when asked, with `mise run release`. Never tag by hand.
- `upstream` is jossephus/chuchu, fetch only. When porting a change from it:
  - Rename `com.jossephus.chuchu` to `io.github.andreacovelli.abyssh`, `Chuchu` to
    `Abyssh`, other `Chu*` classes to `Abyss*`, and `chuchu` to `abyssh`, including in
    Zig file names and JNI exports.
  - Write a new migration instead of copying one. The two schemas share version 11 and
    differ from 12 on.
  - Skip Mosh, which this repository removed.
