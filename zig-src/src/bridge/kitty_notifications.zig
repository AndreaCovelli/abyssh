const std = @import("std");
const ghostty = @import("ghostty-vt");

/// Kitty desktop notifications (OSC 99). Ghostty 1.4 fully parses the
/// sequence but drops the command at the stream layer ("unimplemented OSC
/// callback"), so this bridge-side watcher replays the same bytes through
/// libghostty's own OSC parser and accumulates the basic subset app-side:
/// i, d, p (title, body, close, ?, alive), w (auto-expire, forwarded to
/// Android), e=1 payloads. Chunked title and body
/// concatenate under one id, a repeat of an id replaces the notification on
/// the Android side, and a close cancels it.
///
/// The scan states below only find the OSC boundaries; every byte between
/// "99;" and the terminator goes to libghostty's parser untouched.
const max_title_bytes = 4096;
const max_body_bytes = 8192;
const max_inflight = 32;
const max_ready = 64;
const max_active = 256;

const Entry = struct {
    title: std.ArrayList(u8) = .empty,
    body: std.ArrayList(u8) = .empty,
    expire_ms: i32 = -1,
};

const Ready = struct {
    id: []u8,
    title: []u8,
    body: []u8,
    close: bool,
    report: bool,
    close_report: bool,
    expire_ms: i32 = -1,
};

const Scan = union(enum) {
    ground,
    esc,
    prefix: void, // right after ESC], matching "99;"
    skip: void, // another OSC, swallowed to its terminator
    skip_esc: void, // inside a skipped OSC, saw ESC
    kitty: void, // feeding libghostty's OSC parser
    kitty_esc: void, // inside a kitty OSC, saw ESC
};

pub const KittyNotifications = struct {
    allocator: std.mem.Allocator,
    scan: Scan = .ground,
    prefix_seen: usize = 0,
    raw: std.ArrayList(u8) = .empty, // the kitty OSC body, bytes between "99;" and the terminator
    parser: ghostty.osc.Parser,
    inflight: std.StringHashMapUnmanaged(Entry) = .empty,
    ready: std.ArrayList(Ready) = .empty,
    responses: std.ArrayList(u8) = .empty,
    /// Kitty ids of the notifications posted and not yet closed, for p=alive
    /// queries. Tap reports without c=1 never reach us, so a tapped card can
    /// stay listed until the program closes it or it expires server-side.
    active: std.StringHashMapUnmanaged(void) = .empty,

    pub fn init(allocator: std.mem.Allocator) KittyNotifications {
        return .{ .allocator = allocator, .parser = ghostty.osc.Parser.init(allocator) };
    }

    pub fn deinit(self: *KittyNotifications) void {
        const a = self.allocator;
        self.parser.deinit();
        self.raw.deinit(a);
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

    /// Feeds remote output bytes; collects completed notifications, close
    /// requests, and capability query replies. Split sequences survive
    /// across calls; a failure drops the current sequence only.
    pub fn feed(self: *KittyNotifications, bytes: []const u8) void {
        for (bytes) |byte| self.feedByte(byte);
    }

    fn feedByte(self: *KittyNotifications, byte: u8) void {
        switch (self.scan) {
            .ground => if (byte == 0x1b) {
                self.scan = .esc;
            },
            .esc => switch (byte) {
                0x1b => {},
                ']' => {
                    self.parser.reset();
                    self.prefix_seen = 0;
                    self.raw.clearRetainingCapacity();
                    self.scan = .prefix;
                },
                else => self.scan = .ground,
            },
            .prefix => {
                const prefix = "99;";
                if (byte == prefix[self.prefix_seen]) {
                    self.raw.append(self.allocator, byte) catch {};
                    self.prefix_seen += 1;
                    if (self.prefix_seen == prefix.len) self.scan = .kitty;
                } else {
                    self.scan = .skip;
                }
            },
            .skip => switch (byte) {
                0x07 => self.scan = .ground,
                0x1b => self.scan = .skip_esc,
                else => {},
            },
            .skip_esc => switch (byte) {
                '\\' => self.scan = .ground,
                0x1b => self.scan = .esc,
                else => self.scan = .ground,
            },
            .kitty => switch (byte) {
                0x07 => self.dispatch(0x07),
                0x1b => self.scan = .kitty_esc,
                else => self.raw.append(self.allocator, byte) catch {},
            },
            .kitty_esc => switch (byte) {
                '\\' => self.dispatch(0x1b),
                0x1b => {
                    self.raw.clearRetainingCapacity();
                    self.scan = .esc;
                },
                else => {
                    self.raw.clearRetainingCapacity();
                    self.scan = .ground;
                },
            },
        }
    }

    /// The sequence terminated: let libghostty decode it and, if it is a
    /// kitty notification, dispatch it to the accumulator.
    fn dispatch(self: *KittyNotifications, terminator: u8) void {
        self.scan = .ground;
        defer self.raw.clearRetainingCapacity();
        self.parser.reset();
        const normalized = self.normalizedSequence() orelse return;
        defer self.allocator.free(normalized);
        for (normalized) |byte| self.parser.next(byte);
        const cmd = self.parser.end(terminator) orelse return;
        switch (cmd.*) {
            .kitty_desktop_notification => |osc| {
                self.dispatchNotification(osc);
                self.parser.reset();
            },
            else => {},
        }
    }

    /// libghostty's OSC 99 grammar keeps the metadata in the first
    /// semicolon-separated field, so `i=ID;a=report;p=title;text` would
    /// demote every option after the first into the payload. Some clients
    /// send options as several semicolon fields (the spec form is
    /// colon-joined pairs inside one field); join them into the metadata
    /// field with colons before handing the sequence to the parser. The
    /// option section ends at the first field that is not a `key=value`
    /// pair; everything after it is payload, semicolons included.
    fn normalizedSequence(self: *KittyNotifications) ?[]u8 {
        const a = self.allocator;
        const data = self.raw.items;
        if (!std.mem.startsWith(u8, data, "99;")) return null;
        var meta: std.ArrayList(u8) = .empty;
        var payload: std.ArrayList(u8) = .empty;
        defer meta.deinit(a);
        defer payload.deinit(a);
        var it = std.mem.splitScalar(u8, data[3..], ';');
        var in_payload = false;
        while (it.next()) |field| {
            if (!in_payload and isOptionField(field)) {
                if (meta.items.len > 0) meta.append(a, ':') catch return null;
                meta.appendSlice(a, field) catch return null;
            } else {
                in_payload = true;
                if (payload.items.len > 0) payload.append(a, ';') catch return null;
                payload.appendSlice(a, field) catch return null;
            }
        }
        var out: std.ArrayList(u8) = .empty;
        errdefer out.deinit(a);
        out.appendSlice(a, "99;") catch return null;
        out.appendSlice(a, meta.items) catch return null;
        out.append(a, ';') catch return null;
        out.appendSlice(a, payload.items) catch return null;
        return out.toOwnedSlice(a) catch null;
    }

    fn isOptionField(field: []const u8) bool {
        return field.len >= 2 and field[1] == '=' and
            std.ascii.isLower(field[0]) and std.ascii.isAlphabetic(field[0]);
    }

    fn dispatchNotification(self: *KittyNotifications, osc: ghostty.osc.Command.KittyDesktopNotification) void {
        const a = self.allocator;
        const kind = osc.readOption(.p);
        const id = osc.readOption(.i);
        const report = osc.readOption(.a).report;
        const close_report = osc.readOption(.c);
        switch (kind) {
            .query => {
                // Our replies carry the capabilities as their payload, and a
                // tty with echo on returns those bytes to us. Normalization
                // turns the echoed options into metadata with an empty
                // payload, so besides a non-empty payload the echo is also
                // recognized by the capability options it now carries:
                // only a bare query (no a=, no c=) gets a reply.
                if (osc.payload.len != 0) return;
                if (osc.readOption(.a).report) return;
                if (osc.readOption(.c)) return;
                // ghostty drops an option whose id violates the id charset,
                // so the echoed id is read from the raw metadata and
                // sanitized here instead of trusting readOption.
                const raw_id = metadataOption(osc.metadata, 'i') orelse "0";
                const sanitized = sanitizeId(a, raw_id) catch return;
                defer a.free(sanitized);
                // Advertise exactly what is implemented: report actions,
                // close requests, w= auto-expire, and the focus action (a
                // tap surfaces the tab that posted the card). The occasions
                // value stays o=always: the o=unfocused/invisible show
                // policies are not implemented.
                const response = std.fmt.allocPrint(
                    a,
                    "\x1b]99;i={s}:p=?;a=report,focus:c=1:o=always:w=1\x1b\\",
                    .{sanitized},
                ) catch return;
                defer a.free(response);
                self.responses.appendSlice(a, response) catch {};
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
                var first = true;
                while (live.next()) |slot| {
                    const clean = sanitizeId(a, slot.*) catch return;
                    defer a.free(clean);
                    if (!first) list.append(a, ',') catch return;
                    list.appendSlice(a, clean) catch return;
                    first = false;
                }
                const raw_id = metadataOption(osc.metadata, 'i') orelse "0";
                const sanitized = sanitizeId(a, raw_id) catch return;
                defer a.free(sanitized);
                const response = std.fmt.allocPrint(
                    a,
                    "\x1b]99;i={s}:p=alive;{s}\x1b\\",
                    .{ sanitized, list.items },
                ) catch return;
                defer a.free(response);
                self.responses.appendSlice(a, response) catch {};
            },
            .close => if (id) |i| {
                const rid = a.dupe(u8, i) catch return;
                const title = a.dupe(u8, "") catch {
                    a.free(rid);
                    return;
                };
                const body = a.dupe(u8, "") catch {
                    a.free(rid);
                    a.free(title);
                    return;
                };
                // A close also discards chunks still accumulating for the id
                // and takes it off the alive list.
                if (self.inflight.fetchRemove(i)) |kv| {
                    var stale = kv.value;
                    a.free(kv.key);
                    freeEntry(a, &stale);
                }
                self.untrackActive(i);
                const record = Ready{ .id = rid, .title = title, .body = body, .close = true, .report = false, .close_report = false };
                self.pushReady(record) catch freeReady(a, record);
            },
            .title, .body => {
                var text = osc.payload;
                var owned: ?[]const u8 = null;
                if (osc.readOption(.e)) {
                    text = decodeBase64(a, osc.payload) catch return;
                    owned = text;
                }
                defer if (owned) |decoded| a.free(decoded);
                const expire: ?i32 = if (hasOption(osc.metadata, 'w')) osc.readOption(.w) else null;
                self.appendChunk(kind == .body, id, osc.readOption(.d), report, close_report, expire, text) catch {};
            },
            // buttons, icon, and unknown payload types: not in the supported
            // subset, ignored.
            else => {},
        }
    }

    fn appendChunk(self: *KittyNotifications, is_body: bool, id: ?[]const u8, done: bool, report: bool, close_report: bool, expire: ?i32, text: []const u8) !void {
        const a = self.allocator;
        if (id == null) {
            // Unnamed notifications cannot update: each is its own, done per
            // the d default.
            var entry = Entry{};
            if (expire) |ms| entry.expire_ms = ms;
            try appendEntryText(a, &entry, is_body, text);
            try self.pushEntry("", &entry, report, close_report);
            return;
        }
        if (!self.inflight.contains(id.?) and self.inflight.count() >= max_inflight) return;
        const slot = try self.inflight.getOrPut(a, id.?);
        if (!slot.found_existing) {
            slot.key_ptr.* = a.dupe(u8, id.?) catch {
                _ = self.inflight.remove(id.?);
                return error.OutOfMemory;
            };
            slot.value_ptr.* = .{};
        }
        if (expire) |ms| slot.value_ptr.expire_ms = ms;
        try appendEntryText(a, slot.value_ptr, is_body, text);
        if (done) {
            var entry = slot.value_ptr.*;
            const key = slot.key_ptr.*;
            _ = self.inflight.remove(id.?);
            a.free(key);
            try self.pushEntry(id.?, &entry, report, close_report);
        }
    }

    fn appendEntryText(a: std.mem.Allocator, entry: *Entry, is_body: bool, text: []const u8) !void {
        if (text.len == 0) return;
        const list = if (is_body) &entry.body else &entry.title;
        const cap: usize = if (is_body) max_body_bytes else max_title_bytes;
        if (list.items.len + text.len > cap) return error.TooLong;
        try list.appendSlice(a, text);
    }

    /// Moves a finished entry into the ready queue, taking its buffers.
    fn pushEntry(self: *KittyNotifications, id: []const u8, entry: *Entry, report: bool, close_report: bool) !void {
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
        const record = Ready{ .id = id_copy, .title = title, .body = body, .close = false, .report = report, .close_report = close_report, .expire_ms = entry.expire_ms };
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
    /// them: count, then per record the close flag first and the
    /// length-prefixed id, title, and body after it, and the auto-expire in
    /// milliseconds as a trailing signed Be32 i32: an absent w and a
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

    /// Bytes to write back to the pty (capability query replies), or null.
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

/// Kitty requires ids to stay within [a-zA-Z0-9_-+.]; any reply that echoes
/// an id back strips the bytes outside that set first.
fn sanitizeId(a: std.mem.Allocator, id: []const u8) ![]u8 {
    var out: std.ArrayList(u8) = .empty;
    errdefer out.deinit(a);
    for (id) |byte| {
        const ok = std.ascii.isAlphanumeric(byte) or
            byte == '_' or byte == '-' or byte == '+' or byte == '.';
        if (ok) try out.append(a, byte);
    }
    return out.toOwnedSlice(a);
}

/// Returns the value of the first `key=value` field in the raw metadata, or
/// null. Unlike readOption this never drops the field, so a reply can echo
/// (and sanitize) even an id the parser rejected.
fn metadataOption(metadata: []const u8, key: u8) ?[]const u8 {
    var it = std.mem.splitScalar(u8, metadata, ':');
    while (it.next()) |field| {
        if (field.len >= 2 and field[0] == key and field[1] == '=') return field[2..];
    }
    return null;
}

/// True when the raw metadata carries the key at least once: readOption cannot
/// tell an absent key from its protocol default, and an expire set on an
/// earlier chunk must survive later chunks without one.
fn hasOption(metadata: []const u8, key: u8) bool {
    var it = std.mem.splitScalar(u8, metadata, ':');
    while (it.next()) |field| {
        if (field.len >= 2 and field[0] == key and field[1] == '=') return true;
    }
    return false;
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
        if (size > max_body_bytes) return error.TooLong;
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

test "simple one-shot notification becomes title" {
    var k = KittyNotifications.init(testing.allocator);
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
    var k = KittyNotifications.init(testing.allocator);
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
    var k = KittyNotifications.init(testing.allocator);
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
    var k = KittyNotifications.init(testing.allocator);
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
    var k = KittyNotifications.init(testing.allocator);
    defer k.deinit();
    k.feed("\x1b]99;e=1;SGVsbG8=\x1b\\");
    const bytes = k.drain().?;
    defer testing.allocator.free(bytes);
    try testing.expect(std.mem.indexOf(u8, bytes, "Hello") != null);
}

test "capability query writes a pty response and nothing to drain" {
    var k = KittyNotifications.init(testing.allocator);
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
    var k = KittyNotifications.init(testing.allocator);
    defer k.deinit();
    k.feed("\x1b]99;i=q1:p=?;a=focus,report:c=1:p=title,body,close\x1b\\");
    try testing.expect(k.drain() == null);
    try testing.expect(k.takeResponses() == null);
}

test "sequence split across feeds still parses" {
    var k = KittyNotifications.init(testing.allocator);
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
    var k = KittyNotifications.init(testing.allocator);
    defer k.deinit();
    k.feed("\x1b]99;i=A1:a=report:c=1;p=title;CPU\x1b\\" ++
        "\x1b]99;i=A2:a=report:c=1;p=title;Disk\x1b\\" ++
        "\x1b]99;i=A3:a=report:c=1;p=title;Mem\x1b\\" ++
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
    var k = KittyNotifications.init(testing.allocator);
    defer k.deinit();
    k.feed("\x1b]52;c;base64junk\x1b\\");
    k.feed("\x1b[2J");
    k.feed("\x1b]99;;After others\x1b\\");
    const bytes = k.drain().?;
    defer testing.allocator.free(bytes);
    try testing.expect(std.mem.indexOf(u8, bytes, "After others") != null);
}

test "bel terminator works like ST" {
    var k = KittyNotifications.init(testing.allocator);
    defer k.deinit();
    k.feed("\x1b]99;;Bell terminated\x07");
    const bytes = k.drain().?;
    defer testing.allocator.free(bytes);
    try testing.expect(std.mem.indexOf(u8, bytes, "Bell terminated") != null);
}

test "semicolon-separated options in one burst assemble a clean notification" {
    var k = KittyNotifications.init(testing.allocator);
    defer k.deinit();
    // One SSH read delivers several sequences; options arrive as several
    // semicolon-separated fields, as some clients send them. The spec form is
    // colon-joined pairs inside one metadata field; the normalizer accepts
    // both.
    const burst = "\x1b]99;i=LOG1:d=0;p=title;Лог сборки v4.2\x1b\\" ++
        "\x1b]99;i=LOG1:d=0;p=body;строка 1: компиляция ядра…\x1b\\" ++
        "\x1b]99;i=LOG1:d=0;p=body;строка 2: линковка модулей…\x1b\\" ++
        "\x1b]99;i=LOG1;p=body;строка 3: готово, тесты зелёные\x07";
    k.feed(burst);
    const bytes = k.drain() orelse return error.TestUnexpectedResult;
    defer testing.allocator.free(bytes);
    // count(Be32) + flags(1) + idLen(Be32) + id + titleLen(Be32) + title + bodyLen(Be32) + body
    const id_len = std.mem.readInt(u32, bytes[5..9], .big);
    const id = bytes[9 .. 9 + id_len];
    const tl = std.mem.readInt(u32, bytes[9 + id_len ..][0..4], .big);
    const title = bytes[13 + id_len ..][0..tl];
    const bl = std.mem.readInt(u32, bytes[13 + id_len + tl ..][0..4], .big);
    const body = bytes[17 + id_len + tl ..][0..bl];
    try testing.expectEqualStrings("LOG1", id);
    try testing.expectEqualStrings("Лог сборки v4.2", title);
    try testing.expectEqualStrings(
        "строка 1: компиляция ядра…строка 2: линковка модулей…строка 3: готово, тесты зелёные",
        body,
    );
}

test "semicolon inside payload stays payload" {
    var k = KittyNotifications.init(testing.allocator);
    defer k.deinit();
    k.feed("\x1b]99;i=X;p=body;а;б; ещё\x1b\\");
    const bytes = k.drain() orelse return error.TestUnexpectedResult;
    defer testing.allocator.free(bytes);
    const id_len = std.mem.readInt(u32, bytes[5..9], .big);
    const tl = std.mem.readInt(u32, bytes[9 + id_len ..][0..4], .big);
    const bl = std.mem.readInt(u32, bytes[13 + id_len + tl ..][0..4], .big);
    const body = bytes[17 + id_len + tl ..][0..bl];
    try testing.expectEqualStrings("а;б; ещё", body);
}

test "activation and close-report flags ride the drain flags" {
    var k = KittyNotifications.init(testing.allocator);
    defer k.deinit();
    k.feed("\x1b]99;i=tap:a=report:c=1;Hello\x1b\\");
    const bytes = k.drain().?;
    defer testing.allocator.free(bytes);
    // count(4) + flags(1): bits 1|2 = 6 (activation report + close report).
    try testing.expect(bytes[4] == 6);
    try testing.expect(std.mem.indexOf(u8, bytes, "Hello") != null);
}

test "a positive w rides the drain buffer" {
    var k = KittyNotifications.init(testing.allocator);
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
    var k = KittyNotifications.init(testing.allocator);
    defer k.deinit();
    k.feed("\x1b]99;i=W4:w=1000:d=0;a\x1b\\");
    k.feed("\x1b]99;i=W4:p=body;b\x1b\\");
    const bytes = k.drain().?;
    defer testing.allocator.free(bytes);
    try testing.expectEqual(@as(u32, 1000), std.mem.readInt(u32, bytes[bytes.len - 4 ..][0..4], .big));
}

test "realistic script stream: prompts between kitty commands" {
    var k = KittyNotifications.init(testing.allocator);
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
    var k = KittyNotifications.init(testing.allocator);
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
    var k = KittyNotifications.init(testing.allocator);
    defer k.deinit();
    k.feed("\x1b]99;i=qq:p=alive;\x1b\\");
    try testing.expect(k.drain() == null);
    try testing.expect(k.takeResponses() == null);
}

test "an echoed alive reply is not answered again" {
    var k = KittyNotifications.init(testing.allocator);
    defer k.deinit();
    k.feed("\x1b]99;i=A1:a=report;One\x1b\\");
    if (k.drain()) |bytes| testing.allocator.free(bytes);
    k.feed("\x1b]99;i=qq:p=alive;A1\x1b\\");
    try testing.expect(k.drain() == null);
    try testing.expect(k.takeResponses() == null);
}

test "unnamed notifications never join the alive list" {
    var k = KittyNotifications.init(testing.allocator);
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
    var k = KittyNotifications.init(testing.allocator);
    defer k.deinit();
    k.feed("\x1b]99;i=EXP:w=50;Gone soon\x1b\\");
    if (k.drain()) |bytes| testing.allocator.free(bytes);
    k.feed("\x1b]99;i=qq:p=alive;\x1b\\");
    const response = k.takeResponses().?;
    defer testing.allocator.free(response);
    try testing.expect(std.mem.indexOf(u8, response, "i=qq:p=alive;EXP") != null);
}

test "an option-shaped payload with no metadata section is dropped silently (known gap)" {
    // Under the two-semicolon rule `99;a=report` carries the payload
    // "a=report"; the option heuristics classify that field as metadata, the
    // payload comes out empty, and pushEntry discards it without a trace.
    var k = KittyNotifications.init(testing.allocator);
    defer k.deinit();
    k.feed("\x1b]99;a=report\x1b\\");
    try testing.expect(k.drain() == null);
    try testing.expect(k.takeResponses() == null);
}

test "capability query advertises exactly what is implemented" {
    // Spec: "If no occasions are supported, the value o=always must be sent";
    // w=1 must be announced because auto-expire is implemented; focus is
    // announced now that a tap surfaces the posting tab. The show-policy
    // occasions stay o=always until unfocused/invisible filtering lands.
    var k = KittyNotifications.init(testing.allocator);
    defer k.deinit();
    k.feed("\x1b]99;i=q1:p=?;\x1b\\");
    try testing.expect(k.drain() == null);
    const response = k.takeResponses().?;
    defer testing.allocator.free(response);
    try testing.expect(std.mem.indexOf(u8, response, "o=always") != null);
    try testing.expect(std.mem.indexOf(u8, response, "w=1") != null);
    try testing.expect(std.mem.indexOf(u8, response, "a=report,focus") != null);
    try testing.expect(std.mem.indexOf(u8, response, "focus") != null);
}

test "a close without an id is a no-op (spec)" {
    // Spec: "If no i key is specified, this must be a no-op." The close
    // must not put anything on the drain.
    var k = KittyNotifications.init(testing.allocator);
    defer k.deinit();
    k.feed("\x1b]99;p=close;\x1b\\");
    try testing.expect(k.drain() == null);
}

test "w=0 never-expire stays distinct from absent w on the wire" {
    // Spec: w=-1/absent defers to the OS policy, w=0 means never expire; the
    // drain record must keep the two apart (absent encodes as -1). Ghostty
    // clamps w=-42 to -1, and the clamp result rides the wire unchanged.
    var k = KittyNotifications.init(testing.allocator);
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
    var k = KittyNotifications.init(testing.allocator);
    defer k.deinit();
    k.feed("\x1b]99;i=bad#id:p=?;\x1b\\");
    try testing.expect(k.drain() == null);
    const response = k.takeResponses().?;
    defer testing.allocator.free(response);
    try testing.expect(std.mem.indexOf(u8, response, "bad#id") == null);
    try testing.expect(std.mem.indexOf(u8, response, "i=badid") != null);
}

test "a payload with C0 bytes is dropped by the parser (no leak)" {
    // The spec puts the no-C0/C1 burden on the client payload; libghostty
    // rejects the whole sequence ("payload is not escape code safe UTF-8"),
    // so control bytes never reach the Android notification text.
    var k = KittyNotifications.init(testing.allocator);
    defer k.deinit();
    k.feed("\x1b]99;;a\x02b\x1b\\");
    try testing.expect(k.drain() == null);
    try testing.expect(k.takeResponses() == null);
}
