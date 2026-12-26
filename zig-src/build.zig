const std = @import("std");
const builtin = @import("builtin");
const ndk = @import("src/ndk.zig");
const Translator = @import("translate_c").Translator;

// aarch64 stays on the generic CPU. Zig chooses its AES implementation at compile
// time, so +aes would make backups crash with SIGILL on ARMv8 cores without the
// optional crypto extension. They are small enough for software AES.
//
// No 32-bit x86: Ghostty 1.4 fails a comptime layout assert there under Zig 0.17
// (u64 is 4-byte aligned on i386), and x86 devices are not a supported target.
const default_build_targets: []const std.Target.Query = &.{
    .{ .cpu_arch = .aarch64, .os_tag = .linux, .abi = .android, .android_api_level = 31 },
    .{ .cpu_arch = .arm, .os_tag = .linux, .abi = .androideabi, .android_api_level = 31 },
    .{ .cpu_arch = .x86_64, .os_tag = .linux, .abi = .android, .android_api_level = 31 },
};

/// Builds `module` and every static library it links as position-independent code,
/// which a shared library needs. Zig turns PIC on by itself only below Android API 29,
/// where thread-locals go through libc.
fn usePic(module: *std.Build.Module) void {
    module.pic = true;
    for (module.link_objects.items) |object| switch (object) {
        .other_step => |step| usePic(step.root_module),
        else => {},
    };
}

fn resolveBuildTargets(b: *std.Build) []const std.Target.Query {
    const maybe_target = b.option(
        []const u8,
        "target",
        "Android target triple (default: all supported ABIs)",
    ) orelse return default_build_targets;

    var query = std.Target.Query.parse(.{ .arch_os_abi = maybe_target }) catch |err| {
        std.debug.panic("invalid -Dtarget '{s}': {s}", .{ maybe_target, @errorName(err) });
    };
    if (query.android_api_level == null) query.android_api_level = 31;

    const targets = b.allocator.alloc(std.Target.Query, 1) catch @panic("OOM");
    targets[0] = query;
    return targets;
}

fn ndkPrebuiltTag() []const u8 {
    const os_part = switch (builtin.os.tag) {
        .macos => "darwin",
        .linux => "linux",
        .windows => "windows",
        else => @panic("Unsupported host OS for Android NDK prebuilt toolchain"),
    };

    // NDK only provides x86_64 prebuilt tools for macOS (works on Apple Silicon via Rosetta 2)
    const arch_part = switch (builtin.cpu.arch) {
        .x86_64 => "x86_64",
        .aarch64 => if (builtin.os.tag == .macos) "x86_64" else "aarch64",
        else => @panic("Unsupported host architecture for Android NDK prebuilt toolchain"),
    };

    return std.fmt.comptimePrint("{s}-{s}", .{ os_part, arch_part });
}

fn resolveNdkHome(b: *std.Build, ndk_root: []const u8) []const u8 {
    if (ndk_root.len == 0) return ndk_root;

    const toolchains_path = b.pathJoin(&.{ ndk_root, "toolchains", "llvm" });
    const io = b.graph.io;
    std.Io.Dir.cwd().access(io, toolchains_path, .{}) catch {
        var dir = std.Io.Dir.cwd().openDir(io, ndk_root, .{ .iterate = true }) catch return ndk_root;
        defer dir.close(io);

        var iter = dir.iterate();
        while (iter.next(io) catch null) |entry| {
            if (entry.kind != .directory) continue;
            return b.pathJoin(&.{ ndk_root, entry.name });
        }
        return ndk_root;
    };

    return ndk_root;
}

/// Translates a C header into a Zig module. Zig 0.17 removed @cImport; the
/// translate-c package replaces it and reads headers from the NDK libc file.
fn translateCHeader(
    b: *std.Build,
    target: std.Build.ResolvedTarget,
    optimize: std.builtin.OptimizeMode,
    header: std.Build.LazyPath,
    libc_file: std.Build.LazyPath,
    include_dirs: []const std.Build.LazyPath,
) *std.Build.Module {
    const translator: Translator = .init(b.dependency("translate_c", .{}), .{
        .c_source_file = header,
        .target = target,
        .optimize = optimize,
        .libc_file = libc_file,
    });
    // Bionic declares a second, overloaded ioctl for clang, which translate-c
    // rejects as a redefinition. This macro drops the overload.
    translator.defineCMacro("BIONIC_IOCTL_NO_SIGNEDNESS_OVERLOAD", "1");
    for (include_dirs) |dir| translator.addIncludePath(dir);
    return translator.mod;
}

fn buildNativeLibrary(
    b: *std.Build,
    target: std.Build.ResolvedTarget,
    optimize: std.builtin.OptimizeMode,
) *std.Build.Step.Compile {
    const ghostty_dep = b.dependency("ghostty", .{
        .target = target,
        .optimize = optimize,
        .simd = false,
    });
    const zigimg_dep = b.dependency("zigimg", .{
        .target = target,
        .optimize = optimize,
    });

    const ndk_root = b.graph.environ_map.get("ANDROID_NDK_HOME") orelse b.graph.environ_map.get("ANDROID_NDK_ROOT").?;
    const ndk_home = resolveNdkHome(b, ndk_root);

    const android_target = ndk.getAndroidTriple(target.result) catch {
        std.debug.panic("target must be Android", .{});
    };
    std.debug.assert(target.result.os.tag == .linux);
    const android_api_version: u32 = target.result.os.version_range.linux.android;

    const ndk_sysroot = b.pathJoin(&.{
        ndk_home,
        "toolchains",
        "llvm",
        "prebuilt",
        ndkPrebuiltTag(),
        "sysroot",
    });

    const libc_config = ndk.createLibC(
        b,
        android_target,
        android_api_version,
        ndk_sysroot,
    );

    const include_dir = b.pathJoin(&.{ ndk_sysroot, "usr", "include" });
    const target_include_dir = b.pathJoin(&.{ include_dir, android_target });

    // Build libssh2 (configured to use openssl-zig)
    const libssh2_dep = b.dependency("libssh2", .{
        .target = target,
        .optimize = optimize,
        .libc_file = libc_config,
    });

    const libssh2 = libssh2_dep.artifact("ssh2");
    usePic(libssh2.root_module);

    // Get upstream libssh2 for include paths
    const libssh2_upstream = libssh2_dep.builder.dependency("libssh2_upstream", .{
        .target = target,
        .optimize = optimize,
    });

    const root_module = b.createModule(.{
        .root_source_file = b.path("src/bridge/zignal_png.zig"),
        .target = target,
        .optimize = optimize,
        .link_libc = true,
        // Built with debug info. AGP strips the copy it packages and keeps the symbols
        // for crash reports (debugSymbolLevel in android/app/build.gradle.kts).
        .strip = false,
        // Unwind tables let Android's crash reports walk the native stack past the
        // crashing function. Frame pointers stay off; crash reports don't need them.
        .unwind_tables = .async,
        .omit_frame_pointer = true,
    });
    root_module.addIncludePath(b.path("src/bridge"));
    root_module.addIncludePath(libssh2_upstream.path("include"));
    root_module.addImport("c", translateCHeader(
        b,
        target,
        optimize,
        b.path("src/bridge/abyssh_c.h"),
        libc_config,
        &.{ b.path("src/bridge"), libssh2_upstream.path("include") },
    ));
    root_module.addImport("ghostty-vt", ghostty_dep.module("ghostty-vt"));
    root_module.addImport("zigimg", zigimg_dep.module("zigimg"));

    const lib = b.addLibrary(.{
        .linkage = .dynamic,
        .name = "abyssh_jni",
        .root_module = root_module,
    });
    lib.link_function_sections = true;
    lib.link_data_sections = true;
    lib.link_gc_sections = true;
    lib.link_eh_frame_hdr = true;
    lib.lto = .thin;
    // Align segments to 16 KB, which Android 15 devices with 16 KB pages need. The
    // linker's default for x86_64 is 4 KB; check:native checks every built library.
    lib.link_z_max_page_size = 16 * 1024;

    root_module.addIncludePath(.{ .cwd_relative = include_dir });
    root_module.addIncludePath(.{ .cwd_relative = target_include_dir });

    const api_dir = b.fmt("{d}", .{android_api_version});
    const lib_dir = b.pathJoin(&.{ ndk_sysroot, "usr", "lib", android_target, api_dir });
    root_module.addLibraryPath(.{ .cwd_relative = lib_dir });

    lib.setLibCFile(libc_config);
    root_module.linkLibrary(libssh2);
    root_module.linkSystemLibrary("log", .{});
    // AHardwareBuffer, which holds Kitty images in GPU memory.
    root_module.linkSystemLibrary("android", .{});
    lib.setVersionScript(b.path("src/bridge/version-script.map"));

    b.installArtifact(lib);
    return lib;
}

pub fn build(b: *std.Build) void {
    const optimize = b.standardOptimizeOption(.{});
    const build_targets = resolveBuildTargets(b);
    const has_android_ndk = b.graph.environ_map.get("ANDROID_NDK_HOME") != null or b.graph.environ_map.get("ANDROID_NDK_ROOT") != null;

    const native_step = b.step("native", "Build native JNI library");
    const jni_step = b.step("jni", "Build native library and copy to jniLibs");

    if (has_android_ndk) {
        const copy_jni_libs = b.addUpdateSourceFiles();
        for (build_targets) |target_query| {
            const resolved_target = b.resolveTargetQuery(target_query);
            const native_lib = buildNativeLibrary(b, resolved_target, optimize);
            native_step.dependOn(&native_lib.step);

            const abi_name = ndk.getOutputDir(resolved_target.result) catch unreachable;
            copy_jni_libs.addCopyFileToSource(
                native_lib.getEmittedBin(),
                b.fmt("../android/app/src/main/jniLibs/{s}/libabyssh_jni.so", .{abi_name}),
            );
        }
        jni_step.dependOn(&copy_jni_libs.step);
    } else {
        // Fail rather than build nothing, which would leave a stale library in jniLibs.
        const no_ndk = b.addFail("set ANDROID_NDK_HOME or ANDROID_NDK_ROOT to an installed NDK version");
        native_step.dependOn(&no_ndk.step);
        jni_step.dependOn(&no_ndk.step);
    }

    // Zig tests that need no JNI or NDK, on the host: the backup container format, the
    // fling cap for full-screen programs, how a paused SSH channel is read, when an SSH
    // connection that hears nothing counts as lost, the relay behind a jump host, the scaling of oversized Kitty
    // images, the Kitty image cache, which runs Ghostty's terminal, the notifications of
    // terminal programs, the key encoding options, checked against Ghostty's encoder, and
    // the decoding of OSC 7 paths.
    const test_step = b.step("test", "Run the backup, scroll, output pause, keepalive, SFTP path, jump host relay, Kitty image, notification, key encoding, and OSC 7 tests on the host");
    const host = b.graph.host;
    const backup_tests = b.addTest(.{
        .name = "backup-tests",
        .root_module = b.createModule(.{
            .root_source_file = b.path("src/bridge/backup_container.zig"),
            .target = host,
            // Safety checks stay on; Debug makes the 210,000 PBKDF2 rounds and Argon2 slow.
            .optimize = .safe,
            .link_libc = true,
        }),
    });
    test_step.dependOn(&b.addRunArtifact(backup_tests).step);
    const scroll_tests = b.addTest(.{
        .name = "scroll-momentum-tests",
        .root_module = b.createModule(.{
            .root_source_file = b.path("src/bridge/scroll_momentum.zig"),
            .target = host,
        }),
    });
    test_step.dependOn(&b.addRunArtifact(scroll_tests).step);
    const output_pause_tests = b.addTest(.{
        .name = "output-pause-tests",
        .root_module = b.createModule(.{
            .root_source_file = b.path("src/bridge/output_pause.zig"),
            .target = host,
        }),
    });
    test_step.dependOn(&b.addRunArtifact(output_pause_tests).step);
    const keepalive_tests = b.addTest(.{
        .name = "keepalive-tests",
        .root_module = b.createModule(.{
            .root_source_file = b.path("src/bridge/keepalive.zig"),
            .target = host,
        }),
    });
    test_step.dependOn(&b.addRunArtifact(keepalive_tests).step);
    const osc7_tests = b.addTest(.{
        .name = "osc7-tests",
        .root_module = b.createModule(.{
            .root_source_file = b.path("src/bridge/osc7.zig"),
            .target = host,
        }),
    });
    test_step.dependOn(&b.addRunArtifact(osc7_tests).step);
    const sftp_paths_tests = b.addTest(.{
        .name = "sftp-paths-tests",
        .root_module = b.createModule(.{
            .root_source_file = b.path("src/bridge/sftp_paths.zig"),
            .target = host,
        }),
    });
    test_step.dependOn(&b.addRunArtifact(sftp_paths_tests).step);
    const terminal_notifications_module = b.createModule(.{
        .root_source_file = b.path("src/bridge/terminal_notifications.zig"),
        .target = host,
        .link_libc = true,
    });
    terminal_notifications_module.addImport("ghostty-vt", b.dependency("ghostty", .{
        .target = host,
        .simd = false,
    }).module("ghostty-vt"));
    const terminal_notifications_tests = b.addTest(.{ .name = "terminal-notifications-tests", .root_module = terminal_notifications_module });
    test_step.dependOn(&b.addRunArtifact(terminal_notifications_tests).step);
    const jump_relay_tests = b.addTest(.{
        .name = "ssh-jump-relay-tests",
        .root_module = b.createModule(.{
            .root_source_file = b.path("src/bridge/ssh_jump_relay.zig"),
            .target = host,
            .link_libc = true,
        }),
    });
    test_step.dependOn(&b.addRunArtifact(jump_relay_tests).step);
    const downscale_module = b.createModule(.{
        .root_source_file = b.path("src/bridge/image_downscale.zig"),
        .target = host,
    });
    // zigimg decodes whole images, the reference for decoding while scaling.
    downscale_module.addImport("zigimg", b.dependency("zigimg", .{ .target = host }).module("zigimg"));
    const downscale_tests = b.addTest(.{ .name = "image-downscale-tests", .root_module = downscale_module });
    test_step.dependOn(&b.addRunArtifact(downscale_tests).step);
    const kitty_cache_module = b.createModule(.{
        .root_source_file = b.path("src/bridge/kitty_image_cache.zig"),
        .target = host,
        .link_libc = true,
    });
    kitty_cache_module.addImport("ghostty-vt", b.dependency("ghostty", .{
        .target = host,
        .simd = false,
    }).module("ghostty-vt"));
    kitty_cache_module.addImport("zigimg", b.dependency("zigimg", .{ .target = host }).module("zigimg"));
    const kitty_cache_tests = b.addTest(.{ .name = "kitty-image-cache-tests", .root_module = kitty_cache_module });
    test_step.dependOn(&b.addRunArtifact(kitty_cache_tests).step);
    const key_encode_module = b.createModule(.{
        .root_source_file = b.path("src/bridge/key_encode_options.zig"),
        .target = host,
        .link_libc = true,
    });
    key_encode_module.addImport("ghostty-vt", b.dependency("ghostty", .{
        .target = host,
        .simd = false,
    }).module("ghostty-vt"));
    const key_encode_tests = b.addTest(.{ .name = "key-encode-options-tests", .root_module = key_encode_module });
    test_step.dependOn(&b.addRunArtifact(key_encode_tests).step);

    const fmt_check = b.addFmt(.{ .paths = &.{ b.path("src"), b.path("build.zig"), b.path("build.zig.zon") } });
    const fmt_step = b.step("fmt", "Format Zig files");
    fmt_step.dependOn(&fmt_check.step);
}
