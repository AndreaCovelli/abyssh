//! Kitty desktop notifications (OSC 99). Ghostty 1.4 fully parses the
//! sequence but drops the command at the stream layer ("unimplemented OSC
//! callback"), so `feed` reads the parsed command from the stream each time an
//! OSC ends and accumulates the basic subset app-side: i, d, a, c, p (title,
//! body, close, ?, alive), w (auto-expire, forwarded to Android), e=1 payloads.
//! Chunked title and body concatenate under one id, a repeat of an id replaces
//! the notification on the Android side, and a close cancels it.

const std = @import("std");
const ghostty = @import("ghostty-vt");

/// A title or body takes no more chunks once it is this long. Ghostty bounds
/// each chunk to 4096 bytes, so the text ends at most one chunk past the limit.
const max_title_bytes = 4096;
const max_body_bytes = 8192;
const max_inflight = 32;
const max_ready = 64;
const max_active = 256;
/// As in kitty, longer ids are cut to this length.
const max_id_bytes = 512;

const Entry = struct {
    title: std.ArrayList(u8) = .empty,
    body: std.ArrayList(u8) = .empty,
    focus: bool = true,
    report: bool = false,
    close_report: bool = false,
    expire_ms: i32 = -1,
};

const Ready = struct {
    id: []u8,
    title: []u8,
    body: []u8,
    close: bool,
    focus: bool = true,
    report: bool = false,
    close_report: bool = false,
    expire_ms: i32 = -1,
};

pub const KittyNotifications = struct {
    allocator: std.mem.Allocator,
    /// Notifications waiting for their last chunk, oldest first.
    inflight: std.array_hash_map.String(Entry) = .empty,
    ready: std.ArrayList(Ready) = .empty,
    responses: std.ArrayList(u8) = .empty,
    /// Kitty ids of the notifications posted and not yet closed, for p=alive
    /// queries. Tap reports without c=1 never reach us, so a tapped card can
    /// stay listed until the program closes it or it expires server-side.
    active: std.StringHashMapUnmanaged(void) = .empty,

    pub fn init(allocator: std.mem.Allocator) KittyNotifications {
        return .{ .allocator = allocator };
    }

    pub fn deinit(self: *KittyNotifications) void {
        const a = self.allocator;
        var it = self.inflight.iterator();
        while (it.next()) |slot| {
            a.free(slot.key_ptr.*);
            freeEntry(a, slot.value_ptr);
        }
        self.inflight.deinit(a);
        for (self.ready.items) |record| freeReady(a, record);
        self.ready.deinit(a);
        self.responses.deinit(a);
        var active_it = self.active.iterator();
        while (active_it.next()) |slot| a.free(slot.key_ptr.*);
        self.active.deinit(a);
    }

    /// Feeds remote output to the terminal's `stream` and collects the completed
    /// notifications, close requests, and query replies it contains.
    pub fn feed(self: *KittyNotifications, stream: anytype, bytes: []const u8) void {
        var rest = bytes;
        while (stream.nextSliceUntil(rest, .initOne(.osc_end))) |stop| {
            // The parser keeps the command until the next OSC starts, and has
            // `.invalid` here when this one was malformed or cancelled.
            switch (stream.parser.osc_parser.command) {
                .kitty_desktop_notification => |osc| self.handle(osc),
                else => {},
            }
            rest = rest[stop.consumed..];
        }
    }

    fn handle(self: *KittyNotifications, osc: ghostty.osc.Command.KittyDesktopNotification) void {
        const a = self.allocator;
        const kind = osc.readOption(.p);
        var id_buffer: [max_id_bytes]u8 = undefined;
        const id = readId(osc.metadata, &id_buffer);
        const reply_id = if (id.len == 0) "0" else id;
        switch (kind) {
            .query => {
                // A reply carries the capabilities as its payload, and a tty
                // with echo on returns those bytes to us: ignore it.
                if (osc.payload.len != 0) return;
                // Advertise exactly what is implemented. The occasions value
                // stays o=always: the o=unfocused/invisible show policies are
                // not implemented.
                self.respond(
                    "\x1b]99;i={s}:p=?;a=report,focus:c=1:o=always:p=title,body,close,alive,?:w=1\x1b\\",
                    .{reply_id},
                );
            },
            .alive => {
                // A reply carries the id list as its payload; ignore it. An
                // empty alive list also stays silent: an empty reply echoed
                // back by a tty with echo on looks exactly like this query.
                if (osc.payload.len != 0) return;
                if (self.active.count() == 0) return;
                var list: std.ArrayList(u8) = .empty;
                defer list.deinit(a);
                var live = self.active.keyIterator();
                while (live.next()) |slot| {
                    if (list.items.len > 0) list.append(a, ',') catch return;
                    list.appendSlice(a, slot.*) catch return;
                }
                self.respond("\x1b]99;i={s}:p=alive;{s}\x1b\\", .{ reply_id, list.items });
            },
            .close => if (id.len > 0) {
                // A close also discards chunks still accumulating for the id
                // and takes it off the alive list.
                if (self.inflight.fetchOrderedRemove(id)) |kv| {
                    var stale = kv.value;
                    a.free(kv.key);
                    freeEntry(a, &stale);
                }
                self.untrackActive(id);
                const record = Ready{ .id = a.dupe(u8, id) catch return, .title = &.{}, .body = &.{}, .close = true };
                self.pushReady(record) catch freeReady(a, record);
            },
            .title, .body => {
                // A payload that doesn't decode adds no text, but its chunk
                // still counts: it may be the one that completes the entry.
                const decoded: ?[]u8 = if (osc.readOption(.e)) decodeBase64(a, osc.payload) catch &.{} else null;
                defer if (decoded) |text| a.free(text);
                self.appendChunk(osc, id, kind == .body, decoded orelse osc.payload) catch {};
            },
            // Not shown, but their chunk can still complete the notification.
            .icon, .buttons, .unknown => self.appendChunk(osc, id, false, "") catch {},
        }
    }

    fn respond(self: *KittyNotifications, comptime format: []const u8, args: anytype) void {
        self.responses.print(self.allocator, format, args) catch {};
    }

    fn appendChunk(
        self: *KittyNotifications,
        osc: ghostty.osc.Command.KittyDesktopNotification,
        id: []const u8,
        is_body: bool,
        text: []const u8,
    ) !void {
        const a = self.allocator;
        if (id.len == 0) {
            // Unnamed notifications cannot update: each is its own, done per
            // the d default.
            var entry = Entry{};
            readEntryOptions(&entry, osc);
            try appendEntryText(a, &entry, is_body, text);
            try self.pushEntry("", &entry);
            return;
        }
        if (!self.inflight.contains(id) and self.inflight.count() >= max_inflight) {
            const oldest = self.inflight.keys()[0];
            freeEntry(a, &self.inflight.values()[0]);
            self.inflight.orderedRemoveAt(0);
            a.free(oldest);
        }
        const slot = try self.inflight.getOrPut(a, id);
        if (!slot.found_existing) {
            slot.key_ptr.* = a.dupe(u8, id) catch {
                _ = self.inflight.pop();
                return error.OutOfMemory;
            };
            slot.value_ptr.* = .{};
        }
        readEntryOptions(slot.value_ptr, osc);
        try appendEntryText(a, slot.value_ptr, is_body, text);
        if (osc.readOption(.d)) {
            var done = self.inflight.fetchOrderedRemove(id).?;
            a.free(done.key);
            try self.pushEntry(id, &done.value);
        }
    }

    /// Takes the options this chunk carries. An absent one keeps the value of
    /// an earlier chunk, which readOption can't tell from the default.
    fn readEntryOptions(entry: *Entry, osc: ghostty.osc.Command.KittyDesktopNotification) void {
        if (metadataOption(osc.metadata, 'a') != null) {
            const action = osc.readOption(.a);
            entry.focus = action.focus;
            entry.report = action.report;
        }
        if (metadataOption(osc.metadata, 'c') != null) entry.close_report = osc.readOption(.c);
        if (metadataOption(osc.metadata, 'w') != null) entry.expire_ms = osc.readOption(.w);
    }

    fn appendEntryText(a: std.mem.Allocator, entry: *Entry, is_body: bool, text: []const u8) !void {
        const list = if (is_body) &entry.body else &entry.title;
        const limit: usize = if (is_body) max_body_bytes else max_title_bytes;
        if (list.items.len >= limit) return;
        try list.appendSlice(a, text);
    }

    /// Moves a finished entry into the ready queue, taking its buffers.
    fn pushEntry(self: *KittyNotifications, id: []const u8, entry: *Entry) !void {
        const a = self.allocator;
        if (entry.title.items.len == 0 and entry.body.items.len == 0) {
            freeEntry(a, entry);
            return;
        }
        const title = entry.title.toOwnedSlice(a) catch {
            freeEntry(a, entry);
            return;
        };
        const body = entry.body.toOwnedSlice(a) catch {
            a.free(title);
            freeEntry(a, entry);
            return;
        };
        const id_copy = a.dupe(u8, id) catch {
            a.free(title);
            a.free(body);
            return;
        };
        const record = Ready{ .id = id_copy, .title = title, .body = body, .close = false, .focus = entry.focus, .report = entry.report, .close_report = entry.close_report, .expire_ms = entry.expire_ms };
        try self.pushReady(record);
        if (id_copy.len > 0) self.trackActive(id_copy);
    }

    fn trackActive(self: *KittyNotifications, id: []const u8) void {
        const a = self.allocator;
        if (self.active.contains(id)) return;
        if (self.active.count() >= max_active) {
            var it = self.active.keyIterator();
            if (it.next()) |slot| {
                const victim = slot.*;
                _ = self.active.remove(victim);
                a.free(victim);
            }
        }
        const copy = a.dupe(u8, id) catch return;
        self.active.put(a, copy, {}) catch a.free(copy);
    }

    fn untrackActive(self: *KittyNotifications, id: []const u8) void {
        if (self.active.fetchRemove(id)) |kv| self.allocator.free(kv.key);
    }

    fn pushReady(self: *KittyNotifications, record: Ready) !void {
        if (self.ready.items.len >= max_ready) {
            freeReady(self.allocator, self.ready.orderedRemove(0));
        }
        try self.ready.append(self.allocator, record);
    }

    /// Encodes the ready records the way nativeDrainKittyNotifications sends
    /// them: count, then per record the flags (1 close, 2 report, 4 close
    /// report, 8 no focus), the length-prefixed id, title, and body, and the
    /// auto-expire in milliseconds as a trailing signed Be32 i32: an absent w and a
    /// ghostty-clamped negative encode as -1 (OS policy), an explicit w=0
    /// (never expire) stays 0. Frees the records; null
    /// when nothing is ready. A broken append leaves a truncated record for
    /// the decoder to drop.
    pub fn drain(self: *KittyNotifications) ?[]u8 {
        const a = self.allocator;
        if (self.ready.items.len == 0) return null;
        var out: std.ArrayList(u8) = .empty;
        appendU32Be(a, &out, @intCast(self.ready.items.len)) catch {
            out.deinit(a);
            return null;
        };
        var broken = false;
        for (self.ready.items) |record| {
            if (broken) break;
            var flags: u8 = 0;
            if (record.close) flags |= 1;
            if (record.report) flags |= 2;
            if (record.close_report) flags |= 4;
            if (!record.focus) flags |= 8;
            out.append(a, flags) catch {
                broken = true;
            };
            if (!broken) appendU32Be(a, &out, @intCast(record.id.len)) catch {
                broken = true;
            };
            if (!broken) out.appendSlice(a, record.id) catch {
                broken = true;
            };
            if (!broken) appendU32Be(a, &out, @intCast(record.title.len)) catch {
                broken = true;
            };
            if (!broken) out.appendSlice(a, record.title) catch {
                broken = true;
            };
            if (!broken) appendU32Be(a, &out, @intCast(record.body.len)) catch {
                broken = true;
            };
            if (!broken) out.appendSlice(a, record.body) catch {
                broken = true;
            };
            if (!broken) appendU32Be(a, &out, @bitCast(record.expire_ms)) catch {
                broken = true;
            };
        }
        for (self.ready.items) |record| freeReady(a, record);
        self.ready.clearRetainingCapacity();
        return out.toOwnedSlice(a) catch {
            out.deinit(a);
            return null;
        };
    }

    /// Query replies to write back to the pty, or null.
    /// The caller frees the returned slice.
    pub fn takeResponses(self: *KittyNotifications) ?[]u8 {
        if (self.responses.items.len == 0) return null;
        return self.responses.toOwnedSlice(self.allocator) catch null;
    }
};

fn appendU32Be(a: std.mem.Allocator, list: *std.ArrayList(u8), value: u32) !void {
    try list.appendSlice(a, &.{
        @intCast(value >> 24 & 0xff),
        @intCast(value >> 16 & 0xff),
        @intCast(value >> 8 & 0xff),
        @intCast(value & 0xff),
    });
}

fn freeEntry(a: std.mem.Allocator, entry: *Entry) void {
    entry.title.deinit(a);
    entry.body.deinit(a);
}

/// The id in the metadata, or an empty one. Kitty requires a terminal to strip
/// the bytes outside [a-zA-Z0-9_-+.] before it sends an id back; readOption
/// drops such an id altogether.
fn readId(metadata: []const u8, buffer: *[max_id_bytes]u8) []const u8 {
    var len: usize = 0;
    for (metadataOption(metadata, 'i') orelse "") |byte| {
        if (len == buffer.len) break;
        switch (byte) {
            'a'...'z', 'A'...'Z', '0'...'9', '_', '-', '+', '.' => {
                buffer[len] = byte;
                len += 1;
            },
            else => {},
        }
    }
    return buffer[0..len];
}

/// Returns the value of the first `key=value` field in the raw metadata, or
/// null when the key is absent.
fn metadataOption(metadata: []const u8, key: u8) ?[]const u8 {
    var it = std.mem.splitScalar(u8, metadata, ':');
    while (it.next()) |field| {
        if (field.len >= 2 and field[0] == key and field[1] == '=') return field[2..];
    }
    return null;
}

fn freeReady(a: std.mem.Allocator, record: Ready) void {
    a.free(record.id);
    a.free(record.title);
    a.free(record.body);
}

fn decodeBase64(a: std.mem.Allocator, payload: []const u8) ![]u8 {
    const decoders = [_]std.base64.Base64Decoder{
        std.base64.standard.Decoder,
        std.base64.standard_no_pad.Decoder,
    };
    for (decoders) |decoder| {
        const size = decoder.calcSizeForSlice(payload) catch continue;
        const decoded = try a.alloc(u8, size);
        decoder.decode(decoded, payload) catch {
            a.free(decoded);
            continue;
        };
        return decoded;
    }
    return error.BadBase64;
}

const testing = std.testing;

/// A stream whose handler does nothing, with the notifications read from it.
const TestTerminal = struct {
    const Handler = struct {
        pub fn deinit(_: *Handler) void {}
        pub fn vt(_: *Handler, comptime action: ghostty.StreamAction.Tag, _: ghostty.StreamAction.Value(action)) void {}
    };

    stream: ghostty.Stream(Handler),
    kitty: KittyNotifications,

    fn init() TestTerminal {
        return .{
            .stream = .init(.{ .handler = .{}, .allocator = testing.allocator }),
            .kitty = .init(testing.allocator),
        };
    }

    fn deinit(self: *TestTerminal) void {
        self.stream.deinit();
        self.kitty.deinit();
    }

    fn feed(self: *TestTerminal, bytes: []const u8) void {
        self.kitty.feed(&self.stream, bytes);
    }

    fn drain(self: *TestTerminal) ?[]u8 {
        return self.kitty.drain();
    }

    fn takeResponses(self: *TestTerminal) ?[]u8 {
        return self.kitty.takeResponses();
    }
};

const TestRecord = struct { flags: u8, id: []const u8 = "", title: []const u8 = "", body: []const u8 = "" };

/// Drains the terminal and compares every field but the expiry.
fn expectRecords(terminal: *TestTerminal, expected: []const TestRecord) !void {
    const bytes = terminal.drain() orelse return error.TestUnexpectedResult;
    defer testing.allocator.free(bytes);
    var reader: std.Io.Reader = .fixed(bytes);
    try testing.expectEqual(expected.len, try reader.takeInt(u32, .big));
    for (expected) |record| {
        try testing.expectEqual(record.flags, try reader.takeByte());
        for ([_][]const u8{ record.id, record.title, record.body }) |field| {
            try testing.expectEqualStrings(field, try reader.take(try reader.takeInt(u32, .big)));
        }
        _ = try reader.takeInt(i32, .big);
    }
    try testing.expectEqual(bytes.len, reader.seek);
}

test "simple one-shot notification becomes title" {
    var k = TestTerminal.init();
    defer k.deinit();
    k.feed("\x1b]99;;Hello world\x1b\\");
    const bytes = k.drain().?;
    defer testing.allocator.free(bytes);
    try testing.expectEqual(@as(u32, 1), std.mem.readInt(u32, bytes[0..4], .big));
    // count(4) + flags(1) + idLen(4) + titleLen(4) = 13, then the title.
    try testing.expectEqualStrings("Hello world", bytes[13..][0..11]);
    try testing.expect(bytes[8] == 0);
}

test "chunked title and body under one id complete on the default done flag" {
    var k = TestTerminal.init();
    defer k.deinit();
    k.feed("\x1b]99;i=1:d=0;Hello world\x1b\\");
    try testing.expect(k.drain() == null);
    k.feed("\x1b]99;i=1:p=body;This is cool\x1b\\");
    const bytes = k.drain().?;
    defer testing.allocator.free(bytes);
    try testing.expect(std.mem.indexOf(u8, bytes, "1") != null);
    try testing.expect(std.mem.indexOf(u8, bytes, "Hello world") != null);
    try testing.expect(std.mem.indexOf(u8, bytes, "This is cool") != null);
}

test "close request carries the id and a flag" {
    var k = TestTerminal.init();
    defer k.deinit();
    k.feed("\x1b]99;i=test-1:p=close;\x1b\\");
    const bytes = k.drain().?;
    defer testing.allocator.free(bytes);
    // count(4) + flags(1) + idLen(4) + id("test-1") = 15; the close flag is
    // the byte right after the count.
    try testing.expect(bytes[4] == 1);
    try testing.expect(std.mem.indexOf(u8, bytes, "test-1") != null);
}

test "close discards chunks still accumulating for the id" {
    var k = TestTerminal.init();
    defer k.deinit();
    k.feed("\x1b]99;i=up:d=0;partial\x1b\\");
    k.feed("\x1b]99;i=up:p=close;\x1b\\");
    k.feed("\x1b]99;i=up:d=1;more\x1b\\");
    const bytes = k.drain().?;
    defer testing.allocator.free(bytes);
    // Exactly two records ride the wire: the close event, then the fresh d=1
    // notification; the discarded `partial` chunk must not appear anywhere.
    try testing.expectEqual(@as(u32, 2), std.mem.readInt(u32, bytes[0..4], .big));
    try testing.expect(bytes[4] == 1);
    // The close record occupies its fixed 19 bytes, so the byte at 4+19 is
    // the fresh record's close flag; it must be 0.
    try testing.expect(bytes[4 + 19] == 0);
    try testing.expect(std.mem.indexOf(u8, bytes, "partial") == null);
}

test "base64 payload decodes" {
    var k = TestTerminal.init();
    defer k.deinit();
    k.feed("\x1b]99;e=1;SGVsbG8=\x1b\\");
    const bytes = k.drain().?;
    defer testing.allocator.free(bytes);
    try testing.expect(std.mem.indexOf(u8, bytes, "Hello") != null);
}

test "capability query writes a pty response and nothing to drain" {
    var k = TestTerminal.init();
    defer k.deinit();
    k.feed("\x1b]99;i=q1:p=?;\x1b\\");
    try testing.expect(k.drain() == null);
    const response = k.takeResponses().?;
    defer testing.allocator.free(response);
    // Only the mechanics here: a reply is written to the pty and nothing
    // reaches the drain buffer. Which capabilities the reply may advertise is
    // asserted against the spec by "capability query advertises exactly what
    // is implemented".
    try testing.expect(std.mem.indexOf(u8, response, "i=q1:p=?;") != null);
}

test "an echoed reply is not answered again" {
    var k = TestTerminal.init();
    defer k.deinit();
    k.feed("\x1b]99;i=q1:p=?;a=report,focus:c=1:o=always:p=title,body,close,alive,?:w=1\x1b\\");
    try testing.expect(k.drain() == null);
    try testing.expect(k.takeResponses() == null);
}

test "sequence split across feeds still parses" {
    var k = TestTerminal.init();
    defer k.deinit();
    k.feed("\x1b]99;i=");
    k.feed("split:d=0;Hel");
    k.feed("lo\x1b\\");
    try testing.expect(k.drain() == null);
    k.feed("\x1b]99;i=split:p=body; world\x1b\\");
    const bytes = k.drain().?;
    defer testing.allocator.free(bytes);
    try testing.expect(std.mem.indexOf(u8, bytes, "split") != null);
    try testing.expect(std.mem.indexOf(u8, bytes, "Hello") != null);
    try testing.expect(std.mem.indexOf(u8, bytes, " world") != null);
}

test "storm of three one-shots plus a body repeat yields four records" {
    var k = TestTerminal.init();
    defer k.deinit();
    k.feed("\x1b]99;i=A1:a=report:c=1:p=title;CPU\x1b\\" ++
        "\x1b]99;i=A2:a=report:c=1:p=title;Disk\x1b\\" ++
        "\x1b]99;i=A3:a=report:c=1:p=title;Mem\x1b\\" ++
        "\x1b]99;i=A1:a=report:c=1:p=body;tap any\x1b\\");
    const bytes = k.drain().?;
    defer testing.allocator.free(bytes);
    try testing.expectEqual(@as(u32, 4), std.mem.readInt(u32, bytes[0..4], .big));
    try testing.expect(std.mem.indexOf(u8, bytes, "CPU") != null);
    try testing.expect(std.mem.indexOf(u8, bytes, "Disk") != null);
    try testing.expect(std.mem.indexOf(u8, bytes, "Mem") != null);
    try testing.expect(std.mem.indexOf(u8, bytes, "tap any") != null);
}

test "other OSC sequences are swallowed without breaking the next kitty one" {
    var k = TestTerminal.init();
    defer k.deinit();
    k.feed("\x1b]52;c;base64junk\x1b\\");
    k.feed("\x1b[2J");
    k.feed("\x1b]99;;After others\x1b\\");
    const bytes = k.drain().?;
    defer testing.allocator.free(bytes);
    try testing.expect(std.mem.indexOf(u8, bytes, "After others") != null);
}

test "bel terminator works like ST" {
    var k = TestTerminal.init();
    defer k.deinit();
    k.feed("\x1b]99;;Bell terminated\x07");
    const bytes = k.drain().?;
    defer testing.allocator.free(bytes);
    try testing.expect(std.mem.indexOf(u8, bytes, "Bell terminated") != null);
}

test "semicolon inside payload stays payload" {
    var k = TestTerminal.init();
    defer k.deinit();
    k.feed("\x1b]99;i=X:p=body;а;б; ещё\x1b\\");
    const bytes = k.drain() orelse return error.TestUnexpectedResult;
    defer testing.allocator.free(bytes);
    const id_len = std.mem.readInt(u32, bytes[5..9], .big);
    const tl = std.mem.readInt(u32, bytes[9 + id_len ..][0..4], .big);
    const bl = std.mem.readInt(u32, bytes[13 + id_len + tl ..][0..4], .big);
    const body = bytes[17 + id_len + tl ..][0..bl];
    try testing.expectEqualStrings("а;б; ещё", body);
}

test "activation and close-report flags ride the drain flags" {
    var k = TestTerminal.init();
    defer k.deinit();
    k.feed("\x1b]99;i=tap:a=report:c=1;Hello\x1b\\");
    const bytes = k.drain().?;
    defer testing.allocator.free(bytes);
    // count(4) + flags(1): bits 1|2 = 6 (activation report + close report).
    try testing.expect(bytes[4] == 6);
    try testing.expect(std.mem.indexOf(u8, bytes, "Hello") != null);
}

test "a positive w rides the drain buffer" {
    var k = TestTerminal.init();
    defer k.deinit();
    k.feed("\x1b]99;i=W1:w=3000:a=report;Fast\x1b\\");
    const bytes = k.drain().?;
    defer testing.allocator.free(bytes);
    // Record layout: count(4) flags(1) idLen(4) "W1"(2) titleLen(4) "Fast"(4)
    // bodyLen(4) body(0) expire(4); the trailing Be32 carries the w value.
    // How values <= 0 encode is asserted by "w=0 never-expire stays distinct
    // from absent w on the wire".
    const w1 = 4 + 1 + 4 + 2 + 4 + 4 + 4 + 0;
    try testing.expectEqual(@as(u32, 3000), std.mem.readInt(u32, bytes[w1..][0..4], .big));
}

test "w on an inflight chunk survives later chunks without w" {
    var k = TestTerminal.init();
    defer k.deinit();
    k.feed("\x1b]99;i=W4:w=1000:d=0;a\x1b\\");
    k.feed("\x1b]99;i=W4:p=body;b\x1b\\");
    const bytes = k.drain().?;
    defer testing.allocator.free(bytes);
    try testing.expectEqual(@as(u32, 1000), std.mem.readInt(u32, bytes[bytes.len - 4 ..][0..4], .big));
}

test "realistic script stream: prompts between kitty commands" {
    var k = TestTerminal.init();
    defer k.deinit();
    // Step 6-7 of the demo as the app receives them: separate writes per SSH
    // packet, shell prompts and echoes between, Cyrillic payloads.
    k.feed("\r\n$ \x1b]99;;Kitty \xd0\xb1\xd0\xb5\xd0\xb7 id\x1b\\\r\n");
    const first = k.drain().?;
    defer testing.allocator.free(first);
    try testing.expect(std.mem.indexOf(u8, first, "Kitty") != null);

    k.feed("$ printf '\\033]99;i=kit:d=0;Kitty\\033\\\\'\r\n");
    k.feed("\x1b]99;i=kit:d=0;Kitty\x1b\\\r\n");
    try testing.expect(k.drain() == null);
    try testing.expect(k.takeResponses() == null);

    k.feed("\x1b]99;i=kit:p=body;\xd1\x82\xd0\xb5\xd0\xbb\xd0\xbe \xd1\x87\xd0\xb0\xd0\xbd\xd0\xba\xd0\xb0\x1b\\\r\n");
    const second = k.drain().?;
    defer testing.allocator.free(second);
    try testing.expect(std.mem.indexOf(u8, second, "Kitty") != null);
    try testing.expect(std.mem.indexOf(u8, second, "\xd1\x82\xd0\xb5\xd0\xbb\xd0\xbe") != null);

    k.feed("\x1b]99;i=kit:p=close;\x1b\\\r\n");
    const closed = k.drain().?;
    defer testing.allocator.free(closed);
    try testing.expect(closed[4] == 1);

    k.feed("\x1b]99;i=probe:p=?;\x1b\\\r\n");
    const response = k.takeResponses().?;
    defer testing.allocator.free(response);
    try testing.expect(std.mem.indexOf(u8, response, "i=probe") != null);
}

test "alive query lists posted ids and shrinks after a close" {
    var k = TestTerminal.init();
    defer k.deinit();
    k.feed("\x1b]99;i=A1:a=report;One\x1b\\" ++
        "\x1b]99;i=A2:a=report;Two\x1b\\");
    if (k.drain()) |bytes| testing.allocator.free(bytes);
    k.feed("\x1b]99;i=A1:p=close;\x1b\\");
    if (k.drain()) |bytes| testing.allocator.free(bytes);
    k.feed("\x1b]99;i=qq:p=alive;\x1b\\");
    const response = k.takeResponses().?;
    defer testing.allocator.free(response);
    try testing.expect(std.mem.indexOf(u8, response, "i=qq:p=alive;A2") != null);
}

test "an empty alive list stays silent (spec gap)" {
    // Known gap: the spec expects a list reply even when nothing is alive,
    // but an empty reply echoed back by a tty with echo on is byte-identical
    // to the query itself and would loop — so silence wins. A fix must give
    // the echo guard another distinguishing feature before replying.
    var k = TestTerminal.init();
    defer k.deinit();
    k.feed("\x1b]99;i=qq:p=alive;\x1b\\");
    try testing.expect(k.drain() == null);
    try testing.expect(k.takeResponses() == null);
}

test "an echoed alive reply is not answered again" {
    var k = TestTerminal.init();
    defer k.deinit();
    k.feed("\x1b]99;i=A1:a=report;One\x1b\\");
    if (k.drain()) |bytes| testing.allocator.free(bytes);
    k.feed("\x1b]99;i=qq:p=alive;A1\x1b\\");
    try testing.expect(k.drain() == null);
    try testing.expect(k.takeResponses() == null);
}

test "unnamed notifications never join the alive list" {
    var k = TestTerminal.init();
    defer k.deinit();
    k.feed("\x1b]99;;Lonely\x1b\\");
    if (k.drain()) |bytes| testing.allocator.free(bytes);
    k.feed("\x1b]99;i=qq:p=alive;\x1b\\");
    try testing.expect(k.drain() == null);
    try testing.expect(k.takeResponses() == null);
}

test "a drained w= record never leaves the alive set (known gap)" {
    // The client side dismisses the card when its w= window runs out, but
    // nothing reports that back to the bridge, so the id stays alive here and
    // p=alive keeps listing it.
    var k = TestTerminal.init();
    defer k.deinit();
    k.feed("\x1b]99;i=EXP:w=50;Gone soon\x1b\\");
    if (k.drain()) |bytes| testing.allocator.free(bytes);
    k.feed("\x1b]99;i=qq:p=alive;\x1b\\");
    const response = k.takeResponses().?;
    defer testing.allocator.free(response);
    try testing.expect(std.mem.indexOf(u8, response, "i=qq:p=alive;EXP") != null);
}

test "capability query advertises exactly what is implemented" {
    // Spec: "If no occasions are supported, the value o=always must be sent";
    // w=1 must be announced because auto-expire is implemented; focus is
    // announced now that a tap surfaces the posting tab. The show-policy
    // occasions stay o=always until unfocused/invisible filtering lands.
    var k = TestTerminal.init();
    defer k.deinit();
    k.feed("\x1b]99;i=q1:p=?;\x1b\\");
    try testing.expect(k.drain() == null);
    const response = k.takeResponses().?;
    defer testing.allocator.free(response);
    try testing.expect(std.mem.indexOf(u8, response, "o=always") != null);
    try testing.expect(std.mem.indexOf(u8, response, "w=1") != null);
    try testing.expect(std.mem.indexOf(u8, response, "a=report,focus") != null);
    try testing.expect(std.mem.indexOf(u8, response, ":p=title,body,close,alive,?") != null);
}

test "a close without an id is a no-op (spec)" {
    // Spec: "If no i key is specified, this must be a no-op." The close
    // must not put anything on the drain.
    var k = TestTerminal.init();
    defer k.deinit();
    k.feed("\x1b]99;p=close;\x1b\\");
    try testing.expect(k.drain() == null);
}

test "w=0 never-expire stays distinct from absent w on the wire" {
    // Spec: w=-1/absent defers to the OS policy, w=0 means never expire; the
    // drain record must keep the two apart (absent encodes as -1). Ghostty
    // clamps w=-42 to -1, and the clamp result rides the wire unchanged.
    var k = TestTerminal.init();
    defer k.deinit();
    k.feed("\x1b]99;i=Z0:w=0;Hold\x1b\\" ++
        "\x1b]99;i=ZA;Policy\x1b\\" ++
        "\x1b]99;i=ZN:w=-42;Clamped\x1b\\");
    const bytes = k.drain().?;
    defer testing.allocator.free(bytes);
    // Record layout: count(4) then flags(1) idLen(4) id titleLen(4) title
    // bodyLen(4) body expire(4); the trailing Be32 carries the w value.
    const z0 = 4 + 1 + 4 + 2 + 4 + 4 + 4 + 0;
    try testing.expectEqual(@as(u32, 0), std.mem.readInt(u32, bytes[z0..][0..4], .big));
    const z1 = z0 + 4 + 1 + 4 + 2 + 4 + 6 + 4 + 0;
    try testing.expectEqual(@as(i32, -1), std.mem.readInt(i32, bytes[z1..][0..4], .big));
    const z2 = z1 + 4 + 1 + 4 + 2 + 4 + 7 + 4 + 0;
    try testing.expectEqual(@as(i32, -1), std.mem.readInt(i32, bytes[z2..][0..4], .big));
}

test "query response sanitizes the echoed id" {
    // Spec MUST: ids outside [a-zA-Z0-9_-+.] must be sanitized before they
    // are sent back; '#' is legal in the metadata grammar, illegal in an id,
    // and passes through today.
    var k = TestTerminal.init();
    defer k.deinit();
    k.feed("\x1b]99;i=bad#id:p=?;\x1b\\");
    try testing.expect(k.drain() == null);
    const response = k.takeResponses().?;
    defer testing.allocator.free(response);
    try testing.expect(std.mem.indexOf(u8, response, "bad#id") == null);
    try testing.expect(std.mem.indexOf(u8, response, "i=badid") != null);
}

test "control bytes never reach the text" {
    var k = TestTerminal.init();
    defer k.deinit();
    k.feed("\x1b]99;;a\x02b\x1b\\");
    try expectRecords(&k, &.{.{ .flags = 0, .title = "ab" }});
}

test "options on the first chunk survive later chunks without them" {
    var k = TestTerminal.init();
    defer k.deinit();
    k.feed("\x1b]99;i=F:d=0:a=-focus,report:c=1;Title\x1b\\");
    k.feed("\x1b]99;i=F:p=body;Body\x1b\\");
    try expectRecords(&k, &.{.{ .flags = 2 | 4 | 8, .id = "F", .title = "Title", .body = "Body" }});
}

test "a later chunk changes the options it carries" {
    var k = TestTerminal.init();
    defer k.deinit();
    k.feed("\x1b]99;i=F:d=0:a=report:c=1;Title\x1b\\");
    k.feed("\x1b]99;i=F:c=0:p=body;Body\x1b\\");
    try expectRecords(&k, &.{.{ .flags = 2, .id = "F", .title = "Title", .body = "Body" }});
}

test "everything after the metadata is payload" {
    var k = TestTerminal.init();
    defer k.deinit();
    k.feed("\x1b]99;;x=5 is the answer\x1b\\" ++
        "\x1b]99;i=T;p=close\x1b\\" ++
        "\x1b]99;i=T:p=body;a=report;p=title;x\x1b\\");
    try expectRecords(&k, &.{
        .{ .flags = 0, .title = "x=5 is the answer" },
        .{ .flags = 0, .id = "T", .title = "p=close" },
        .{ .flags = 0, .id = "T", .body = "a=report;p=title;x" },
    });
}

test "unfinished notifications give way to new ones, oldest first" {
    var k = TestTerminal.init();
    defer k.deinit();
    var buffer: [32]u8 = undefined;
    for (0..max_inflight + 1) |i| {
        k.feed(try std.fmt.bufPrint(&buffer, "\x1b]99;i=N{d}:d=0;Title\x1b\\", .{i}));
    }
    k.feed("\x1b]99;i=N0:p=body;Body\x1b\\" ++
        "\x1b]99;i=N32:p=body;Body\x1b\\");
    try expectRecords(&k, &.{
        .{ .flags = 0, .id = "N0", .body = "Body" },
        .{ .flags = 0, .id = "N32", .title = "Title", .body = "Body" },
    });
}

test "text past the limit is cut off and the notification still completes" {
    var k = TestTerminal.init();
    defer k.deinit();
    const chunk: [2048]u8 = @splat('x');
    for (0..5) |_| k.feed("\x1b]99;i=L:d=0:p=body;" ++ &chunk ++ "\x1b\\");
    k.feed("\x1b]99;i=L;Title\x1b\\");
    const body: [max_body_bytes]u8 = @splat('x');
    try expectRecords(&k, &.{.{ .flags = 0, .id = "L", .title = "Title", .body = &body }});
}

test "a last chunk without usable text completes the notification" {
    var k = TestTerminal.init();
    defer k.deinit();
    k.feed("\x1b]99;i=I:d=0;Icon\x1b\\\x1b]99;i=I:p=icon:e=1;AAAA\x1b\\" ++
        "\x1b]99;i=B:d=0;Base64\x1b\\\x1b]99;i=B:p=body:e=1;*\x1b\\" ++
        "\x1b]99;i=U:d=0;Unknown\x1b\\\x1b]99;i=U:p=new;Text\x1b\\");
    try expectRecords(&k, &.{
        .{ .flags = 0, .id = "I", .title = "Icon" },
        .{ .flags = 0, .id = "B", .title = "Base64" },
        .{ .flags = 0, .id = "U", .title = "Unknown" },
    });
}

test "a long id is cut" {
    var k = TestTerminal.init();
    defer k.deinit();
    const id: [max_id_bytes]u8 = @splat('i');
    k.feed("\x1b]99;i=" ++ &id ++ "more;Title\x1b\\");
    try expectRecords(&k, &.{.{ .flags = 0, .id = &id, .title = "Title" }});
}

test "a sequence right after an unterminated one is read" {
    var k = TestTerminal.init();
    defer k.deinit();
    k.feed("\x1b]0;title\x1b]99;;Shown\x1b\\");
    try expectRecords(&k, &.{.{ .flags = 0, .title = "Shown" }});
}

test "CAN and SUB cancel a sequence" {
    var k = TestTerminal.init();
    defer k.deinit();
    k.feed("\x1b]99;;One\x18\x1b]99;;Two\x1a");
    try testing.expect(k.drain() == null);
    k.feed("\x1b]99;;Three\x07");
    try expectRecords(&k, &.{.{ .flags = 0, .title = "Three" }});
}
