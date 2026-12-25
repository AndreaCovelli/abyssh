//! Pure OSC helpers of the snapshot bridge: OSC 7 file-URL decoding and the
//! OSC 9;4 progress projection the Kotlin side reads. No c and no ghostty -
//! ghostty parses the wire, the semantics live here and run in the host tests.

/// OSC 9;4 states as the snapshot drain numbers them.
pub const STATE_REMOVE: u8 = 0;
pub const STATE_SET: u8 = 1;
pub const STATE_ERROR: u8 = 2;
pub const STATE_INDETERMINATE: u8 = 3;
pub const STATE_PAUSE: u8 = 4;

/// The progress projection sent to Kotlin: a state code and a 0-100 percent,
/// or -1 when the state carries no number.
pub const Progress = struct { state: u8, progress: i16 };

/// Projects a parsed OSC 9;4 report onto the drain format. The parser has
/// already clamped a present percent to 0-100; absent rides as -1.
pub fn mapProgress(state: u8, percent: ?i64) Progress {
    return .{ .state = state, .progress = if (percent) |value| @intCast(value) else -1 };
}

/// Decodes an OSC 7 file URL into the path it reports, or null when the URL is
/// not a file:// URL carrying an absolute path. The host is ignored on
/// purpose: Abyssh terminals are remote, so a path reported for another host
/// is still the cwd the user is looking at. Percent escapes decode byte-wise;
/// a trailing incomplete escape stays literal.
pub fn decodeOsc7FilePath(url: []const u8, decoded: []u8) ?[]const u8 {
    const prefix = "file://";
    if (!std.mem.startsWith(u8, url, prefix) or url.len > decoded.len) return null;

    const host_and_path = url[prefix.len..];
    const path_start = std.mem.indexOfScalar(u8, host_and_path, '/') orelse return null;
    const encoded_path = host_and_path[path_start..];
    if (encoded_path.len == 0) return null;

    var encoded_index: usize = 0;
    var decoded_len: usize = 0;
    while (encoded_index < encoded_path.len) {
        const byte = encoded_path[encoded_index];
        if (byte == '%' and encoded_index + 2 < encoded_path.len) {
            if (hexValue(encoded_path[encoded_index + 1])) |high| {
                if (hexValue(encoded_path[encoded_index + 2])) |low| {
                    decoded[decoded_len] = high * 16 + low;
                    decoded_len += 1;
                    encoded_index += 3;
                    continue;
                }
            }
        }
        decoded[decoded_len] = byte;
        decoded_len += 1;
        encoded_index += 1;
    }

    const path = decoded[0..decoded_len];
    if (!std.mem.startsWith(u8, path, "/")) return null;
    return path;
}

fn hexValue(byte: u8) ?u8 {
    return switch (byte) {
        '0'...'9' => byte - '0',
        'a'...'f' => byte - 'a' + 10,
        'A'...'F' => byte - 'A' + 10,
        else => null,
    };
}

const std = @import("std");

test "osc7: file URLs decode to absolute paths" {
    var buf: [4096]u8 = undefined;
    try std.testing.expectEqualStrings("/home/u", decodeOsc7FilePath("file:///home/u", &buf).?);
    try std.testing.expectEqualStrings("/home/u", decodeOsc7FilePath("file://osinin/home/u", &buf).?);
    try std.testing.expectEqualStrings("/", decodeOsc7FilePath("file://osinin/", &buf).?);
    try std.testing.expectEqualStrings("/home/é", decodeOsc7FilePath("file://osinin/home/%C3%A9", &buf).?);
    try std.testing.expectEqualStrings("/a/b", decodeOsc7FilePath("file://osinin/a%2Fb", &buf).?);
}

test "osc7: non-file schemes and hostless remnants are rejected" {
    var buf: [4096]u8 = undefined;
    try std.testing.expect(decodeOsc7FilePath("http://osinin/home", &buf) == null);
    try std.testing.expect(decodeOsc7FilePath("ftp://osinin/home", &buf) == null);
    try std.testing.expect(decodeOsc7FilePath("file://osinin", &buf) == null);
    try std.testing.expect(decodeOsc7FilePath("", &buf) == null);
}

test "osc7: percent escapes decode byte-wise, trailing escapes stay literal" {
    var buf: [4096]u8 = undefined;
    try std.testing.expectEqualStrings("/a b", decodeOsc7FilePath("file://h/a%20b", &buf).?);
    try std.testing.expectEqualStrings("/a%4", decodeOsc7FilePath("file://h/a%4", &buf).?);
    try std.testing.expectEqualStrings("/a%2", decodeOsc7FilePath("file://h/a%2", &buf).?);
    try std.testing.expectEqualStrings("/a%", decodeOsc7FilePath("file://h/a%", &buf).?);
}

test "osc7: the path must carry a leading slash in the url" {
    var buf: [4096]u8 = undefined;
    try std.testing.expect(decodeOsc7FilePath("file://osininetc", &buf) == null);
    try std.testing.expect(decodeOsc7FilePath("file:osinin/etc", &buf) == null);
}

test "osc7: a url longer than the decode buffer is rejected" {
    var buf: [16]u8 = undefined;
    try std.testing.expect(decodeOsc7FilePath("file://osinin/a-long-path", &buf) == null);
    try std.testing.expectEqualStrings("/ok", decodeOsc7FilePath("file://osinin/ok", &buf).?);
}

test "progress: absent percent rides as -1, values pass through" {
    try std.testing.expectEqual(@as(i16, -1), mapProgress(STATE_ERROR, null).progress);
    try std.testing.expectEqual(@as(i16, -1), mapProgress(STATE_PAUSE, null).progress);
    try std.testing.expectEqual(@as(i16, 50), mapProgress(STATE_SET, 50).progress);
    try std.testing.expectEqual(@as(i16, 100), mapProgress(STATE_SET, 100).progress);
    try std.testing.expectEqual(STATE_REMOVE, mapProgress(STATE_REMOVE, null).state);
    try std.testing.expectEqual(STATE_SET, mapProgress(STATE_SET, 0).state);
    try std.testing.expectEqual(STATE_INDETERMINATE, mapProgress(STATE_INDETERMINATE, null).state);
}
