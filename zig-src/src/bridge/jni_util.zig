//! Shared JNI handle, string, and array helpers for the native bridges.
const std = @import("std");
const c = @import("c");
const jni_string = @import("jni_string.zig");

/// Recovers a typed native pointer from a JNI `jlong` handle, or null when zero.
pub fn fromHandle(comptime T: type, handle: c.jlong) ?*T {
    if (handle == 0) return null;
    const raw_handle: u64 = @bitCast(handle);
    return @ptrFromInt(@as(usize, @truncate(raw_handle)));
}

/// Encodes a native pointer into a JNI `jlong` handle.
pub fn toHandle(ptr: anytype) c.jlong {
    const raw_ptr: u64 = @intCast(@intFromPtr(ptr));
    return @bitCast(raw_ptr);
}

/// Copies `s` as UTF-8 owned by `allocator`. Returns null on null input, OOM, or an
/// embedded NUL byte that would cut a C string short.
pub fn dupString(env: *c.JNIEnv, allocator: std.mem.Allocator, s: c.jstring) ?[]u8 {
    const bytes = jni_string.dupUtf8(env, allocator, s) orelse return null;
    if (std.mem.indexOfScalar(u8, bytes, 0) != null) {
        std.crypto.secureZero(u8, bytes);
        allocator.free(bytes);
        return null;
    }
    return bytes;
}

/// Allocates a NUL-terminated copy of `bytes` owned by `allocator`.
pub fn dupSentinel(allocator: std.mem.Allocator, bytes: []const u8) ?[:0]u8 {
    const out = allocator.allocSentinel(u8, bytes.len, 0) catch return null;
    @memcpy(out[0..bytes.len], bytes);
    return out;
}

/// Allocates a Java string holding `bytes`, or `""` when empty.
pub fn newString(env: *c.JNIEnv, allocator: std.mem.Allocator, bytes: []const u8) c.jstring {
    return jni_string.newString(env, allocator, bytes);
}

/// Allocates a Java string holding `bytes`, or null when `bytes` is empty.
pub fn newStringOrNull(env: *c.JNIEnv, allocator: std.mem.Allocator, bytes: []const u8) c.jstring {
    if (bytes.len == 0) return null;
    return jni_string.newString(env, allocator, bytes);
}

/// Allocates a Java `byte[]` copying `bytes`, or null on allocation failure.
pub fn newByteArray(env: *c.JNIEnv, bytes: []const u8) c.jbyteArray {
    const array = env.*.*.NewByteArray.?(env, @intCast(bytes.len)) orelse return null;
    if (bytes.len > 0) {
        env.*.*.SetByteArrayRegion.?(env, array, 0, @intCast(bytes.len), @ptrCast(bytes.ptr));
    }
    return array;
}

/// Allocates a zero-length Java `byte[]`, or null on allocation failure.
pub fn emptyByteArray(env: *c.JNIEnv) c.jbyteArray {
    return newByteArray(env, &.{});
}

/// Allocates a Java `int[]` copying `values`, or null on allocation failure.
pub fn newIntArray(env: *c.JNIEnv, values: []const c.jint) c.jintArray {
    const array = env.*.*.NewIntArray.?(env, @intCast(values.len)) orelse return null;
    if (values.len > 0) {
        env.*.*.SetIntArrayRegion.?(env, array, 0, @intCast(values.len), values.ptr);
    }
    return array;
}
