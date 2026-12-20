//! Remote path names the SFTP bridge makes up.
const std = @import("std");

/// The most bytes of the original name an aside name keeps, so it stays within a
/// server's 255-byte name limit.
const max_kept_name = 200;

/// A hidden name beside `path` for the file there while another one replaces it, made
/// unique by `nonce`: `dir/.name.<nonce hex>.abyssh-old`. The caller frees it.
pub fn asideName(gpa: std.mem.Allocator, path: []const u8, nonce: u64) ![]u8 {
    const slash = std.mem.lastIndexOfScalar(u8, path, '/');
    const dir = if (slash) |i| path[0 .. i + 1] else "";
    const name = if (slash) |i| path[i + 1 ..] else path;
    return std.fmt.allocPrint(gpa, "{s}.{s}.{x}.abyssh-old", .{ dir, utf8Prefix(name, max_kept_name), nonce });
}

/// The longest prefix of `bytes` no longer than `max` that doesn't end inside a UTF-8
/// sequence.
fn utf8Prefix(bytes: []const u8, max: usize) []const u8 {
    if (bytes.len <= max) return bytes;
    var end = max;
    // Back off continuation bytes (10xxxxxx) to the start of the cut sequence.
    while (end > 0 and bytes[end] & 0xC0 == 0x80) end -= 1;
    return bytes[0..end];
}

test "aside name sits beside the file and is hidden" {
    const gpa = std.testing.allocator;
    const name = try asideName(gpa, "/home/me/notes.txt", 0xabc);
    defer gpa.free(name);
    try std.testing.expectEqualStrings("/home/me/.notes.txt.abc.abyssh-old", name);
}

test "aside name of a relative path stays relative" {
    const gpa = std.testing.allocator;
    const name = try asideName(gpa, "notes.txt", 1);
    defer gpa.free(name);
    try std.testing.expectEqualStrings(".notes.txt.1.abyssh-old", name);
}

test "aside name shortens a long name without splitting a character" {
    const gpa = std.testing.allocator;
    // 199 ASCII bytes, then a two-byte character across the 200-byte cut.
    var long: [199 + "\u{e9}tail".len]u8 = undefined;
    @memset(long[0..199], 'a');
    @memcpy(long[199..], "\u{e9}tail");
    const path = try std.fmt.allocPrint(gpa, "/d/{s}", .{&long});
    defer gpa.free(path);
    const expected = try std.fmt.allocPrint(gpa, "/d/.{s}.2.abyssh-old", .{long[0..199]});
    defer gpa.free(expected);
    const name = try asideName(gpa, path, 2);
    defer gpa.free(name);
    try std.testing.expectEqualStrings(expected, name);
}
