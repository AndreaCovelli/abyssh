//! Shared Android logcat writers scoped to a fixed log tag.
const std = @import("std");
const c = @import("c");

/// Returns log helpers that write to Android logcat under `tag`.
pub fn scoped(comptime tag: [:0]const u8) type {
    return struct {
        pub fn write(prio: c_int, comptime fmt: []const u8, args: anytype) void {
            var buf: [256]u8 = undefined;
            const line = std.fmt.bufPrint(&buf, fmt, args) catch return;
            _ = c.__android_log_print(prio, tag.ptr, "%.*s", @as(c_int, @intCast(line.len)), line.ptr);
        }

        pub fn info(comptime fmt: []const u8, args: anytype) void {
            write(c.ANDROID_LOG_INFO, fmt, args);
        }

        pub fn warn(comptime fmt: []const u8, args: anytype) void {
            write(c.ANDROID_LOG_WARN, fmt, args);
        }

        pub fn err(comptime fmt: []const u8, args: anytype) void {
            write(c.ANDROID_LOG_ERROR, fmt, args);
        }
    };
}
