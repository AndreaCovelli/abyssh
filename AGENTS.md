# AGENTS.md

## Commands

Run `mise install` once; `mise tasks ls` lists the tasks.

- Run `mise run check` before every commit. When every file changed since the merge
  base with `origin/main` is Markdown, it runs only `check:docs`; pass `--full` to run
  everything. Markdown prose wraps at 90 columns.
- Run `mise run check:native` after changing a bridge or Zig code.
- `mise run native` needs `ANDROID_NDK_HOME` set to one NDK version, such as
  `$ANDROID_HOME/ndk/28.2.13676358`. Building every ABI takes several minutes; while
  iterating, build arm64 only with `-Dtarget=aarch64-linux-android`.
- Run one Gradle build at a time.
- Format Zig sources with `cd zig-src && zig build fmt`.
- Release with `mise run release`. Never tag by hand.

## The native bridge

Kotlin bridge classes (`*Bridge.kt`) declare `external fun native*` methods. Zig
implements each one as
`export fn Java_io_github_andreacovelli_abyssh_<package>_<Class>_<method>` in
`zig-src/src/bridge/abyssh_*.zig`.

- The JNI symbol name encodes the Kotlin package, class, and method. Renaming or moving
  any of them in Kotlin without renaming the Zig export compiles cleanly and then fails
  at runtime with `UnsatisfiedLinkError`. Change both sides and run
  `mise run check:native`, which rebuilds the arm64 library and fails on any
  `external fun` without a matching export. It handles `external fun`s that are
  members of a top-level class, as all bridges are, and rejects overloads.
- Keep the Kotlin and Zig signatures in step: JNI types (`jlong`, `jbyteArray`, …) map
  to Kotlin `Long`, `ByteArray`, and so on, and nothing checks them at build time.
- A new bridge file is compiled only if `src/bridge/zignal_png.zig`, the root module,
  imports it in its `comptime` block.
- `src/bridge/version-script.map` exports only `Java_*`, `abyssh_*`, and a few named
  symbols. Name new exported C functions `abyssh_*` or add them to the map.
- Each bridge class loads the library inside `runCatching` and exposes `isLoaded()`.
  CI and unit tests run without the native library, so Kotlin code must check
  `isLoaded()` rather than assume the library is there.
- The Zig package name and fingerprint are in `zig-src/build.zig.zon`. Renaming the
  package invalidates the fingerprint; `zig build` prints the new value to use.

## Android conventions

- There is no DI framework. Repositories and stores are singletons reached through
  `getInstance(context)`, and each ViewModel provides a `factory(application)`. Follow
  that pattern rather than adding Hilt or Koin.
- The UI uses Material 3 (`androidx.compose.material3`). `AbyssTheme` maps the active
  Ghostty theme onto a Material color scheme and the bundled Inter font
  (`res/font/inter_*.ttf`) onto the Material type scale. The terminal and the `code`
  and `codeSmall` styles use the monospace font chosen in settings; use them for
  literal values such as hosts, paths, keys, and commands, and pass
  `monospace = true` to `AbyssTextField` for fields that hold them. UI text uses
  sentence case. Build screens from the `Abyss*` components in `ui/components/`
  (buttons, icon buttons, text fields, cards, dialogs, switches, segmented controls),
  with colors from `AbyssColors.current` and type from `AbyssTypography`. Icons are
  vector drawables in `res/drawable/` shown with `Icon` or `AbyssIconButton`; don't
  draw icons with Canvas or Unicode glyphs. Dense rows such as the accessory bar use
  `AbyssKey`, which has no minimum button width.
- User-visible text goes in `res/values/strings.xml`, with plurals for counts. Read it
  with `stringResource` in composables and with `LocalResources.current` inside
  callbacks; Lint rejects `LocalContext.current.getString`. Product names, key caps,
  and log or exception messages stay in code.
- ViewModels expose `StateFlow`; screens collect it with `collectAsStateWithLifecycle`.
- Declare every dependency in `android/gradle/libs.versions.toml`.
- Change compileSdk, targetSdk, or minSdk only in a dedicated commit, and ask before
  raising minSdk.
- Only the JNI bridges (`GhosttyBridge`, `NativeSshBridge`) suppress Detekt's
  `TooManyFunctions`, because each method mirrors a native export. Split anything else
  that crosses a size or complexity threshold into collaborator classes or smaller
  composables rather than suppress it. A broad catch at a native or transport boundary
  carries `@Suppress("TooGenericExceptionCaught")` with a comment saying why.
- Database changes: bump `version` in `data/db/AppDatabase.kt`, add an `AutoMigration`
  (with a spec for renames and deletes), build to generate the new schema JSON, and
  commit it. Version 11 is the baseline; there are no migrations from older versions.
- Passwords, key passphrases, and private keys are sealed with AES-GCM
  (`data/secure/SecretBox`) before they reach the database. The DAOs seal on write and
  open on read, so new secret columns must go through them too. The data key lives in
  `no_backup/`, wrapped by an Android Keystore key (`data/secure/DataKeyStore`); when a
  new key is created, the database is deleted because nothing sealed before can be read.

## Testing

- Unit tests live in `android/app/src/test/` and run on the JVM; Robolectric covers
  code that needs Android classes. Put new tests there unless they need a real device.
- `ui/theme/ThemeScreenshotTest` renders components with Roborazzi into
  `android/app/build/outputs/roborazzi/`. Pass `-Proborazzi.test.record=true` to write
  the images; nothing compares them automatically.
- Instrumented tests in `android/app/src/androidTest/` need a device to run. Say so
  when none was available. `mise run check` compiles them without one, so a changed
  signature can't leave them broken. Without a phone, run them on the Gradle-managed
  emulator with `cd android && ./gradlew dev34DebugAndroidTest`, after building the
  x86_64 native library (`mise run native -Dtarget=x86_64-linux-android`). CI runs
  them there too.
- The R8-minified `minified` build type runs only the smoke tests in
  `src/androidTest/minified/`, with
  `./gradlew -PtestBuildType=minified dev34MinifiedAndroidTest`. They start the app and
  call the bridges, which catches R8 removing or renaming what the native code reaches
  over JNI. R8 removes the app code that only tests call, so these tests use only
  what the app itself uses. The debug run includes them too.
- `zig build test` runs the Zig `test` blocks on the host. Put bridge logic that
  doesn't need Android in its own file, outside the JNI files, and test it there; test
  the rest of the bridge logic through its Kotlin callers.
- The instrumented `MigrationPathTest` migrates a version 11 database through every
  version and checks each against the committed schema. Extend it when you add a
  migration.
- Changes to the bridge, SSH, or the terminal need a check on a device: build the native
  library, run `mise run install`, open a connection, and read `adb logcat` for
  `UnsatisfiedLinkError` or crashes.

## Zig

- The code targets Zig 0.17, whose standard library differs from older docs and
  examples. Check APIs against the installed source (`zig env` prints `std_dir`)
  rather than from memory.
  - `std.ArrayList` is unmanaged: initialize with `.empty` and pass the allocator
    to every call. Format into one with `list.print(gpa, fmt, args)`.
  - Files, clocks, randomness, and networking moved behind `std.Io`. The bridges
    have no `Io` of their own, so they call libc through `std.c`: `time.zig` for
    timestamps and `std.c.arc4random_buf` for random bytes. Ghostty's terminal
    takes `ghostty.TinyIo.init.io()`.
- `@cImport` is gone. C headers for the bridges are listed in
  `src/bridge/abyssh_c.h`, which `build.zig` translates with the `translate_c`
  package into the `c` module (`const c = @import("c");`). Add new headers there.
- `zig build` unpacks dependencies into `zig-src/zig-pkg/`, which git ignores.
  After changing a dependency, `zig fetch <url>` prints the hash for
  `build.zig.zon`.
- Pass allocators explicitly and pair allocations with `defer` or `errdefer`.
- Log through `__android_log_print` with a tag such as `AbyssKittyNative`; stdout and
  stderr are discarded on Android.
- Every value that crosses JNI is untrusted: check lengths and null handles before
  using them.

## Security

- Never log or print passwords, private keys, passphrases, or session output.
- `res/xml/backup_rules.xml` and `res/xml/data_extraction_rules.xml` keep credentials
  out of Android backup and device transfer. Preserve those exclusions when adding
  stored data; credentials leave the device only through the encrypted export.
- Never commit `local.properties`, keystores, signing passwords, or API keys. Keep the
  release keystore outside the repository. Release signing reads its path
  (`KEYSTORE_PATH`), passwords, and alias from environment variables in
  `android/app/build.gradle.kts`.

## Git

- Use Conventional Commits: `<type>(<scope>): <description>`, with `!` for breaking
  changes.
- `origin` is AndreaCovelli/abyssh. `upstream` is jossephus/chuchu, fetch only; push is
  disabled. When porting an upstream change, apply the rename:
  `com.jossephus.chuchu` → `io.github.andreacovelli.abyssh`, `chuchu` → `abyssh`,
  `Chuchu` → `Abyssh`, `Chu*` classes → `Abyss*`, and upstream's `chuchu_*` Zig files and
  `Java_com_jossephus_chuchu_*` exports to their `abyssh` names.
- GitHub Actions: the `Validate` job in `ci.yml` is the only check the `main` ruleset
  requires, so add any new CI job to its `needs`. The signing secrets live in the
  `release` environment, which admits only `main` and `v*` tags; a job that signs must
  declare `environment: release`. Pin actions to a full commit SHA with a version
  comment, and run `mise run check:actions` after editing workflows.
- Renovate does not update Zig, the dependencies in `build.zig.zon`, or the NDK version;
  update those by hand. `forkProcessing` is enabled because GitHub still lists this
  repository as a fork.
- Merge pull requests by squash; `main` keeps a linear history.
