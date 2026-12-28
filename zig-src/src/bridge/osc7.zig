//! The working directory a shell reports with OSC 7, or with the iTerm2 and ConEmu
//! sequences that Ghostty parses into the same action.

const std = @import("std");

pub const max_url_bytes = 4096;

/// The absolute path in a shell's report, which is a file URL, or the plain path in the
/// iTerm2 and ConEmu sequences. Empty when the report is, which clears the directory,
/// and null for anything else. Ignores the URL's host, which may be remote. Percent
/// escapes in a URL decode byte by byte, and an incomplete one stays as it is.
pub fn reportedPath(url: []const u8, decoded: *[max_url_bytes]u8) ?[]const u8 {
    if (url.len > max_url_bytes) return null;
    if (url.len == 0 or url[0] == '/') return url;
    const prefix = "file://";
    if (!std.mem.startsWith(u8, url, prefix)) return null;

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

fn expectPath(expected: ?[]const u8, url: []const u8) !void {
    var decoded: [max_url_bytes]u8 = undefined;
    try std.testing.expectEqualDeep(expected, reportedPath(url, &decoded));
}

test "the path of a file URL, whatever its host" {
    try expectPath("/home/u", "file:///home/u");
    try expectPath("/home/u", "file://host/home/u");
    try expectPath("/", "file://host/");
}

test "percent escapes decode byte by byte" {
    try expectPath("/a b", "file://h/a%20b");
    try expectPath("/home/é", "file://h/home/%C3%A9");
    try expectPath("/a/b", "file://h/a%2Fb");
}

test "an incomplete or invalid escape stays as it is" {
    try expectPath("/a%4", "file://h/a%4");
    try expectPath("/a%", "file://h/a%");
    try expectPath("/a%zz", "file://h/a%zz");
}

test "a plain absolute path stays as it is" {
    try expectPath("/home/u", "/home/u");
    try expectPath("/a%20b", "/a%20b");
}

test "an empty report has an empty path" {
    try expectPath("", "");
}

test "anything without an absolute path has no path" {
    try expectPath(null, "home/u");
    try expectPath(null, "C:\\Users");
    try expectPath(null, "http://host/home");
    try expectPath(null, "file:/home");
    try expectPath(null, "file://host");
}

test "a URL longer than the limit has no path" {
    const path: [max_url_bytes - "file://".len]u8 = @splat('/');
    try expectPath(&path, "file://" ++ &path);
    try expectPath(null, "file://" ++ &path ++ "a");
}
