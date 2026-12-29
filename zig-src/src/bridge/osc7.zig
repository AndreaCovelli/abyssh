//! The working directory a shell reports with OSC 7, or with the iTerm2 and ConEmu
//! sequences that Ghostty parses into the same action.

const std = @import("std");

pub const max_url_bytes = 4096;

/// The absolute path in a shell's report: a file URL, whose percent escapes decode byte
/// by byte, a kitty-shell-cwd URL, whose path isn't encoded, or the plain path in the
/// iTerm2 and ConEmu sequences. Ignores a URL's host, which may be remote. Empty when
/// the report is, which clears the directory, and null for anything else, including a
/// path with a NUL, which would end it early in C strings.
pub fn reportedPath(url: []const u8, decoded: *[max_url_bytes]u8) ?[]const u8 {
    if (url.len > max_url_bytes) return null;
    if (url.len == 0) return url;
    const path = if (std.mem.cutPrefix(u8, url, "file://")) |host_and_path|
        percentDecode(pathAfterHost(host_and_path) orelse return null, decoded)
    else if (std.mem.cutPrefix(u8, url, "kitty-shell-cwd://")) |host_and_path|
        pathAfterHost(host_and_path) orelse return null
    else
        url;
    if (path[0] != '/' or std.mem.indexOfScalar(u8, path, 0) != null) return null;
    return path;
}

fn pathAfterHost(host_and_path: []const u8) ?[]const u8 {
    const path_start = std.mem.indexOfScalar(u8, host_and_path, '/') orelse return null;
    return host_and_path[path_start..];
}

/// Decodes `encoded` into `decoded`. An incomplete or invalid escape stays as it is.
fn percentDecode(encoded: []const u8, decoded: *[max_url_bytes]u8) []const u8 {
    var encoded_index: usize = 0;
    var decoded_len: usize = 0;
    while (encoded_index < encoded.len) {
        const byte = encoded[encoded_index];
        if (byte == '%' and encoded_index + 2 < encoded.len) {
            if (hexValue(encoded[encoded_index + 1])) |high| {
                if (hexValue(encoded[encoded_index + 2])) |low| {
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
    return decoded[0..decoded_len];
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

test "the path of a kitty-shell-cwd URL isn't encoded" {
    try expectPath("/home/u", "kitty-shell-cwd://host/home/u");
    try expectPath("/a%20b", "kitty-shell-cwd://host/a%20b");
    try expectPath(null, "kitty-shell-cwd://host");
}

test "a path with a NUL has no path" {
    try expectPath(null, "file://host/home/a%00b");
    try expectPath(null, "/home/a\x00b");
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
