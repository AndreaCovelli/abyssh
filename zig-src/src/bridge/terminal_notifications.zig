//! The notifications programs ask for, in the order they ask, and the progress
//! they report (OSC 9;4). Ghostty reads OSC 9 and OSC 777 for the bridge to
//! `add`; the rest is kitty's OSC 99. Ghostty 1.4 parses OSC 99 but drops the
//! command at the stream layer ("unimplemented OSC callback"), so `feed` reads
//! the parsed command from the stream each time an OSC ends. It supports i, d, a,
//! c, e, o, s, u, w, and the title, body, close, and ? values of p. Chunks join under
//! one id, a repeat of an id replaces the notification on the Android side, and a
//! close cancels it.

const std = @import("std");
const ghostty = @import("ghostty-vt");

const Osc99 = ghostty.osc.Command.KittyDesktopNotification;
const ProgressReport = ghostty.osc.Command.ProgressReport;

/// A title or body takes no more chunks once it is this long. Ghostty bounds
/// each chunk to 4096 bytes, so the text ends at most one chunk past the limit.
const max_title_bytes = 4096;
const max_body_bytes = 8192;
const max_inflight = 32;
/// Close requests don't count: each must reach the app, which drains the queue after
/// every write, so the length of a write bounds them.
const max_ready = 64;
/// As in kitty, longer ids are cut to this length.
const max_id_bytes = 512;

const Notification = struct {
    /// Kitty's id, or empty. Owned, as are the texts.
    id: []const u8 = "",
    title: std.ArrayList(u8) = .empty,
    body: std.ArrayList(u8) = .empty,
    /// Asks to take down the notification with this id rather than to show one.
    close: bool = false,
    focus: bool = true,
    report: bool = false,
    close_report: bool = false,
    silent: bool = false,
    /// Also shows silently. High urgency shows as normal does.
    low_urgency: bool = false,
    /// Show it only while the terminal has no focus, or isn't on screen either. The
    /// Android side, which knows, decides.
    if_unfocused: bool = false,
    if_invisible: bool = false,
    /// 0 never expires, and -1 leaves it to Android.
    expire_ms: i32 = -1,
    /// The start of a base64 group that a later chunk may finish, and whether it
    /// belongs to the body.
    group: [3]u8 = undefined,
    group_len: u2 = 0,
    group_in_body: bool = false,

    fn deinit(self: *Notification, allocator: std.mem.Allocator) void {
        allocator.free(self.id);
        self.title.deinit(allocator);
        self.body.deinit(allocator);
    }

    /// Takes the options this chunk carries. An absent one keeps the value of
    /// an earlier chunk, which readOption can't tell from the default.
    fn readOptions(self: *Notification, osc: Osc99) void {
        if (metadataOption(osc.metadata, 'a') != null) {
            const action = osc.readOption(.a);
            self.focus = action.focus;
            self.report = action.report;
        }
        if (metadataOption(osc.metadata, 'c') != null) self.close_report = osc.readOption(.c);
        // Both supported sound names are six bytes, so their base64 has no padding.
        const sound = osc.readOption(.s);
        if (std.mem.eql(u8, sound, "c2lsZW50")) self.silent = true;
        if (std.mem.eql(u8, sound, "c3lzdGVt")) self.silent = false;
        if (metadataOption(osc.metadata, 'u') != null) self.low_urgency = osc.readOption(.u) == .low;
        if (metadataOption(osc.metadata, 'o') != null) {
            const occasion = osc.readOption(.o);
            self.if_unfocused = occasion == .unfocused;
            self.if_invisible = occasion == .invisible;
        }
        if (metadataOption(osc.metadata, 'w') != null) self.expire_ms = osc.readOption(.w);
    }

    fn appendText(self: *Notification, allocator: std.mem.Allocator, in_body: bool, text: []const u8) !void {
        const list = if (in_body) &self.body else &self.title;
        const limit: usize = if (in_body) max_body_bytes else max_title_bytes;
        if (list.items.len < limit) try list.appendSlice(allocator, text);
    }

    /// Decodes a chunk's payload. As in kitty, a program may split its text before or
    /// after encoding it, so a group cut off at the end waits for the next chunk.
    /// A payload that isn't base64 adds nothing.
    fn appendBase64(self: *Notification, allocator: std.mem.Allocator, in_body: bool, payload: []const u8) !void {
        if (self.group_in_body != in_body) try self.finishGroup(allocator);
        const encoded = try std.mem.concat(allocator, u8, &.{ self.group[0..self.group_len], payload });
        defer allocator.free(encoded);
        self.group_len = 0;
        const groups, const rest = .{ encoded[0 .. encoded.len / 4 * 4], encoded[encoded.len / 4 * 4 ..] };
        const decoder = std.base64.standard.Decoder;
        const text = try allocator.alloc(u8, decoder.calcSizeForSlice(groups) catch return);
        defer allocator.free(text);
        decoder.decode(text, groups) catch return;
        try self.appendText(allocator, in_body, text);
        @memcpy(self.group[0..rest.len], rest);
        self.group_len = @intCast(rest.len);
        self.group_in_body = in_body;
    }

    /// Decodes the group that no chunk finished, as when a program leaves out the padding.
    fn finishGroup(self: *Notification, allocator: std.mem.Allocator) !void {
        const encoded = self.group[0..self.group_len];
        self.group_len = 0;
        const decoder = std.base64.standard_no_pad.Decoder;
        var text: [2]u8 = undefined;
        const len = decoder.calcSizeForSlice(encoded) catch return;
        decoder.decode(text[0..len], encoded) catch return;
        try self.appendText(allocator, self.group_in_body, text[0..len]);
    }

    /// The flags byte nativeDrainNotifications sends.
    const Flags = packed struct(u8) {
        close: bool,
        report: bool,
        close_report: bool,
        no_focus: bool,
        silent: bool,
        if_unfocused: bool,
        if_invisible: bool,
        _: u1 = 0,
    };

    fn encode(self: Notification, writer: *std.Io.Writer) !void {
        const flags: Flags = .{
            .close = self.close,
            .report = self.report,
            .close_report = self.close_report,
            .no_focus = !self.focus,
            .silent = self.silent or self.low_urgency,
            .if_unfocused = self.if_unfocused,
            .if_invisible = self.if_invisible,
        };
        try writer.writeByte(@bitCast(flags));
        for ([_][]const u8{ self.id, self.title.items, self.body.items }) |text| {
            try writer.writeInt(u32, @intCast(text.len), .big);
            try writer.writeAll(text);
        }
        try writer.writeInt(i32, self.expire_ms, .big);
    }
};

/// The progress reports the app hasn't taken. An error, a pause, or an
/// indeterminate state without a percentage keeps the one before it, so the last
/// report alone may not say what to show.
pub const ProgressReports = struct {
    /// The last report that doesn't depend on an earlier one.
    base: ?ProgressReport = null,
    /// The last report, when it depends on the one before.
    dependent: ?ProgressReport = null,

    pub fn add(self: *ProgressReports, report: ProgressReport) void {
        const independent = report.progress != null or report.state == .remove or report.state == .set;
        if (independent) self.* = .{ .base = report } else self.dependent = report;
    }
};

pub const TerminalNotifications = struct {
    allocator: std.mem.Allocator,
    /// Kitty notifications waiting for their last chunk. The one that has
    /// waited longest since its latest chunk is first.
    inflight: std.ArrayList(Notification) = .empty,
    ready: std.ArrayList(Notification) = .empty,
    responses: std.ArrayList(u8) = .empty,
    progress: ProgressReports = .{},

    pub fn init(allocator: std.mem.Allocator) TerminalNotifications {
        return .{ .allocator = allocator };
    }

    pub fn deinit(self: *TerminalNotifications) void {
        for ([_]*std.ArrayList(Notification){ &self.inflight, &self.ready }) |list| {
            for (list.items) |*notification| notification.deinit(self.allocator);
            list.deinit(self.allocator);
        }
        self.responses.deinit(self.allocator);
    }

    /// Drops everything collected so far.
    pub fn reset(self: *TerminalNotifications) void {
        const allocator = self.allocator;
        self.deinit();
        self.* = .init(allocator);
    }

    /// Adds an OSC 9 or OSC 777 notification, copying its texts.
    pub fn add(self: *TerminalNotifications, title: []const u8, body: []const u8) !void {
        var notification: Notification = .{};
        errdefer notification.deinit(self.allocator);
        try notification.title.appendSlice(self.allocator, title);
        try notification.body.appendSlice(self.allocator, body);
        try self.pushReady(notification);
    }

    pub fn takeProgress(self: *TerminalNotifications) ProgressReports {
        defer self.progress = .{};
        return self.progress;
    }

    /// Feeds remote output to `stream`, the terminal's or a ScanStream, and collects
    /// the kitty notifications, close requests, and query replies it contains.
    pub fn feed(self: *TerminalNotifications, stream: anytype, bytes: []const u8) void {
        var rest = bytes;
        while (stream.nextSliceUntil(rest, .initOne(.osc_end))) |stop| {
            // The parser keeps the command until the next OSC starts, and has
            // `.invalid` here when this one was malformed or cancelled.
            switch (stream.parser.osc_parser.command) {
                // Without memory for it, the notification is lost.
                .kitty_desktop_notification => |osc| self.handle(osc) catch {},
                else => {},
            }
            rest = rest[stop.consumed..];
        }
    }

    fn handle(self: *TerminalNotifications, osc: Osc99) !void {
        const a = self.allocator;
        const kind = osc.readOption(.p);
        var id_buffer: [max_id_bytes]u8 = undefined;
        const id = readId(osc.metadata, &id_buffer);
        switch (kind) {
            .query => {
                // A reply carries the capabilities as its payload, and a tty
                // with echo on returns those bytes to us: ignore it.
                if (osc.payload.len != 0) return;
                // Advertise exactly what is implemented. u leaves out 2, which shows as 1 does.
                try self.responses.print(
                    a,
                    "\x1b]99;i={s}:p=?;a=report,focus:c=1:o=always,unfocused,invisible:p=title,body,close,?:s=system,silent:u=0,1:w=1\x1b\\",
                    .{replyId(id)},
                );
            },
            .close => if (id.len > 0) {
                // A close also discards the chunks that came before it.
                var chunks = self.takeInflight(id) orelse Notification{};
                chunks.deinit(a);
                var notification: Notification = .{ .id = try a.dupe(u8, id), .close = true };
                errdefer notification.deinit(a);
                try self.pushReady(notification);
            },
            .title, .body => try self.addChunk(osc, id, kind == .body, osc.payload),
            // Not shown, but their chunk can still complete the notification.
            .icon, .buttons, .unknown => try self.addChunk(osc, id, false, ""),
            // Not advertised: the bridge doesn't know what is still on screen.
            .alive => {},
        }
    }

    fn addChunk(self: *TerminalNotifications, osc: Osc99, id: []const u8, in_body: bool, payload: []const u8) !void {
        const a = self.allocator;
        // Chunks without an id join only when nothing with an id comes between
        // them, as in kitty, or they could join another program's.
        if (id.len > 0) {
            var unnamed = self.takeInflight("") orelse Notification{};
            unnamed.deinit(a);
        }
        var notification = self.takeInflight(id) orelse Notification{ .id = try a.dupe(u8, id) };
        errdefer notification.deinit(a);
        notification.readOptions(osc);
        if (osc.readOption(.e)) {
            try notification.appendBase64(a, in_body, payload);
        } else {
            try notification.finishGroup(a);
            try notification.appendText(a, in_body, payload);
        }

        if (!osc.readOption(.d)) {
            try self.pushInflight(notification);
            return;
        }
        try notification.finishGroup(a);
        if (notification.title.items.len == 0 and notification.body.items.len == 0) {
            notification.deinit(a);
        } else {
            try self.pushReady(notification);
        }
    }

    fn takeInflight(self: *TerminalNotifications, id: []const u8) ?Notification {
        for (self.inflight.items, 0..) |notification, index| {
            if (std.mem.eql(u8, notification.id, id)) return self.inflight.orderedRemove(index);
        }
        return null;
    }

    /// Adds an unfinished notification, in place of the first when there are too many.
    fn pushInflight(self: *TerminalNotifications, notification: Notification) !void {
        if (self.inflight.items.len >= max_inflight) {
            var first = self.inflight.orderedRemove(0);
            first.deinit(self.allocator);
        }
        try self.inflight.append(self.allocator, notification);
    }

    /// Adds a close request, or a finished notification in place of the first when there
    /// are too many. A dropped notification whose program asked to hear when it closes
    /// becomes a close with its options: the app reports it, and takes down the version
    /// on screen, if any, unless the program didn't want it shown now.
    fn pushReady(self: *TerminalNotifications, notification: Notification) !void {
        try self.ready.append(self.allocator, notification);
        if (notification.close) return;
        const index = self.overflow() orelse return;
        const dropped = &self.ready.items[index];
        if (dropped.close_report and !self.updated(index)) {
            dropped.close = true;
            dropped.title.clearAndFree(self.allocator);
            dropped.body.clearAndFree(self.allocator);
        } else {
            var removed = self.ready.orderedRemove(index);
            removed.deinit(self.allocator);
        }
    }

    /// The index of the first notification when there are more than `max_ready`.
    fn overflow(self: *const TerminalNotifications) ?usize {
        var first: ?usize = null;
        var count: usize = 0;
        for (self.ready.items, 0..) |queued, index| {
            if (queued.close) continue;
            if (first == null) first = index;
            count += 1;
        }
        return if (count > max_ready) first else null;
    }

    /// Whether a later notification in the queue replaces the one at `index`.
    fn updated(self: *const TerminalNotifications, index: usize) bool {
        const id = self.ready.items[index].id;
        if (id.len == 0) return false;
        for (self.ready.items[index + 1 ..]) |later| {
            if (std.mem.eql(u8, later.id, id)) return !later.close;
        }
        return false;
    }

    /// The finished notifications the way nativeDrainNotifications sends them, or
    /// null when there are none: the count, then for each the flags byte, the
    /// length-prefixed id, title, and body, and the expiry in milliseconds, all
    /// big-endian. The caller frees the slice.
    pub fn drain(self: *TerminalNotifications) ?[]u8 {
        if (self.ready.items.len == 0) return null;
        defer {
            for (self.ready.items) |*notification| notification.deinit(self.allocator);
            self.ready.clearRetainingCapacity();
        }
        var out: std.Io.Writer.Allocating = .init(self.allocator);
        defer out.deinit();
        self.encodeReady(&out.writer) catch return null;
        return out.toOwnedSlice() catch null;
    }

    fn encodeReady(self: *TerminalNotifications, writer: *std.Io.Writer) !void {
        try writer.writeInt(u32, @intCast(self.ready.items.len), .big);
        for (self.ready.items) |notification| try notification.encode(writer);
    }

    /// Query replies and close reports to write back to the pty, or null.
    /// The caller frees the returned slice.
    pub fn takeResponses(self: *TerminalNotifications) ?[]u8 {
        if (self.responses.items.len == 0) return null;
        return self.responses.toOwnedSlice(self.allocator) catch null;
    }
};

/// Reads output that no terminal draws, such as a tmux pane's while the pane is
/// being captured, for `feed` to collect the notifications and progress in it.
pub const ScanStream = ghostty.Stream(struct {
    notifications: *TerminalNotifications,

    pub fn deinit(_: *@This()) void {}

    pub fn vt(self: *@This(), comptime action: ghostty.StreamAction.Tag, value: ghostty.StreamAction.Value(action)) void {
        switch (action) {
            .show_desktop_notification => self.notifications.add(value.title, value.body) catch {},
            .progress_report => self.notifications.progress.add(value),
            else => {},
        }
    }
});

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

/// What a reply calls a notification: its id, or `0` when it has none.
fn replyId(id: []const u8) []const u8 {
    return if (id.len == 0) "0" else id;
}

/// Returns the value of the first `key=value` field in the raw metadata, or
/// null when the key is absent. Spaces around either don't count, as in readOption.
fn metadataOption(metadata: []const u8, key: u8) ?[]const u8 {
    var it = std.mem.splitScalar(u8, metadata, ':');
    while (it.next()) |field| {
        const separator = std.mem.indexOfScalar(u8, field, '=') orelse continue;
        const name = std.mem.trim(u8, field[0..separator], &std.ascii.whitespace);
        if (std.mem.eql(u8, name, &.{key})) return std.mem.trim(u8, field[separator + 1 ..], &std.ascii.whitespace);
    }
    return null;
}

const testing = std.testing;

const TestTerminal = struct {
    notifications: TerminalNotifications,
    stream: ScanStream,

    fn init() TestTerminal {
        return .{
            .notifications = .init(testing.allocator),
            .stream = .init(.{ .handler = .{ .notifications = undefined }, .allocator = testing.allocator }),
        };
    }

    fn deinit(self: *TestTerminal) void {
        self.stream.deinit();
        self.notifications.deinit();
    }

    fn feed(self: *TestTerminal, bytes: []const u8) void {
        // Set here because init returns the terminal by value.
        self.stream.handler.notifications = &self.notifications;
        self.notifications.feed(&self.stream, bytes);
    }

    /// Drains the terminal and compares every field.
    fn expectNotifications(self: *TestTerminal, expected: []const TestNotification) !void {
        const bytes = self.notifications.drain() orelse {
            return testing.expectEqual(expected.len, 0);
        };
        defer testing.allocator.free(bytes);
        var reader: std.Io.Reader = .fixed(bytes);
        try testing.expectEqual(expected.len, try reader.takeInt(u32, .big));
        for (expected) |notification| {
            try testing.expectEqual(notification.flags, try reader.takeByte());
            for ([_][]const u8{ notification.id, notification.title, notification.body }) |text| {
                try testing.expectEqualStrings(text, try reader.take(try reader.takeInt(u32, .big)));
            }
            try testing.expectEqual(notification.expire_ms, try reader.takeInt(i32, .big));
        }
        try testing.expectEqual(bytes.len, reader.seek);
    }

    fn expectProgress(self: *TestTerminal, expected: ProgressReports) !void {
        try testing.expectEqualDeep(expected, self.notifications.takeProgress());
    }

    fn expectResponse(self: *TestTerminal, expected: ?[]const u8) !void {
        const response = self.notifications.takeResponses();
        defer if (response) |bytes| testing.allocator.free(bytes);
        try testing.expectEqualDeep(expected, @as(?[]const u8, response));
    }
};

const close_flag = 1;
const report_flag = 2;
const close_report_flag = 4;
const no_focus_flag = 8;
const silent_flag = 16;
const if_unfocused_flag = 32;
const if_invisible_flag = 64;

const TestNotification = struct {
    flags: u8 = 0,
    id: []const u8 = "",
    title: []const u8 = "",
    body: []const u8 = "",
    expire_ms: i32 = -1,
};

test "a sequence without metadata is a title" {
    var t: TestTerminal = .init();
    defer t.deinit();
    t.feed("\x1b]99;;Hello world\x1b\\");
    try t.expectNotifications(&.{.{ .title = "Hello world" }});
    try t.expectNotifications(&.{});
}

test "OSC 9, 777, and 99 notifications keep their order" {
    var t: TestTerminal = .init();
    defer t.deinit();
    t.feed("\x1b]9;One\x1b\\\x1b]99;i=a;Two\x1b\\\x1b]777;notify;Three;Body\x1b\\\x1b]99;i=a:p=close;\x1b\\\x1b]9;Four\x07");
    try t.expectNotifications(&.{
        .{ .body = "One" },
        .{ .id = "a", .title = "Two" },
        .{ .title = "Three", .body = "Body" },
        .{ .flags = close_flag, .id = "a" },
        .{ .body = "Four" },
    });
}

test "the latest progress report is taken once" {
    var t: TestTerminal = .init();
    defer t.deinit();
    t.feed("\x1b]9;4;1;40\x1b\\\x1b]9;4;2;80\x1b\\");
    try t.expectProgress(.{ .base = .{ .state = .@"error", .progress = 80 } });
    try t.expectProgress(.{});
    try t.expectNotifications(&.{});
}

test "a progress report without a percentage keeps the one it depends on" {
    var t: TestTerminal = .init();
    defer t.deinit();
    t.feed("\x1b]9;4;1;40\x1b\\\x1b]9;4;4\x1b\\\x1b]9;4;2\x1b\\");
    try t.expectProgress(.{ .base = .{ .state = .set, .progress = 40 }, .dependent = .{ .state = .@"error" } });
    t.feed("\x1b]9;4;1;40\x1b\\\x1b]9;4;0;\x1b\\\x1b]9;4;2\x1b\\");
    try t.expectProgress(.{ .base = .{ .state = .remove }, .dependent = .{ .state = .@"error" } });
}

test "a full queue drops the oldest notification" {
    var t: TestTerminal = .init();
    defer t.deinit();
    t.feed("\x1b]99;;Dropped\x1b\\");
    var expected: [max_ready]TestNotification = undefined;
    for (&expected) |*notification| {
        t.feed("\x1b]99;;Kept\x1b\\");
        notification.* = .{ .title = "Kept" };
    }
    try t.expectNotifications(&expected);
}

test "a full queue keeps every close, and closes the notifications it drops on their occasion" {
    var t: TestTerminal = .init();
    defer t.deinit();
    t.feed("\x1b]99;i=up:p=close:c=1:o=invisible;\x1b\\\x1b]99;i=a:c=1:o=invisible;Dropped\x1b\\\x1b]99;c=1;Dropped\x1b\\\x1b]99;i=b:c=1;Old\x1b\\\x1b]99;i=b:c=1;New\x1b\\");
    var expected: [max_ready + 3]TestNotification = undefined;
    expected[0] = .{ .flags = close_flag, .id = "up" };
    expected[1] = .{ .flags = close_flag | close_report_flag | if_invisible_flag, .id = "a" };
    expected[2] = .{ .flags = close_flag | close_report_flag };
    expected[3] = .{ .flags = close_report_flag, .id = "b", .title = "New" };
    for (expected[4..]) |*notification| {
        t.feed("\x1b]99;;Kept\x1b\\");
        notification.* = .{ .title = "Kept" };
    }
    try t.expectNotifications(&expected);
    try t.expectResponse(null);
}

test "a write keeps every close it asks for" {
    var t: TestTerminal = .init();
    defer t.deinit();
    const count = 2000;
    for (0..count) |_| t.feed("\x1b]99;i=a:p=close;\x1b\\");
    try t.expectNotifications(&@as([count]TestNotification, @splat(.{ .flags = close_flag, .id = "a" })));
}

test "chunks without an id join until one with an id comes" {
    var t: TestTerminal = .init();
    defer t.deinit();
    t.feed("\x1b]99;d=0;Title\x1b\\\x1b]99;p=body;Body\x1b\\\x1b]99;;Next\x1b\\");
    t.feed("\x1b]99;d=0;Lost\x1b\\\x1b]99;i=a;Named\x1b\\\x1b]99;p=body;Alone\x1b\\");
    try t.expectNotifications(&.{
        .{ .title = "Title", .body = "Body" },
        .{ .title = "Next" },
        .{ .id = "a", .title = "Named" },
        .{ .body = "Alone" },
    });
}

test "spaces around a key or its value don't count" {
    var t: TestTerminal = .init();
    defer t.deinit();
    t.feed("\x1b]99; i = a : w = 5000 : c=1: a =report;Title\x1b\\");
    try t.expectNotifications(&.{
        .{ .flags = report_flag | close_report_flag, .id = "a", .title = "Title", .expire_ms = 5000 },
    });
}

test "a reset drops everything collected" {
    var t: TestTerminal = .init();
    defer t.deinit();
    t.feed("\x1b]99;i=a:d=0;Old\x1b\\\x1b]9;Done\x1b\\\x1b]9;4;1;40\x1b\\\x1b]99;p=?;\x1b\\");
    t.notifications.reset();
    t.feed("\x1b]99;i=a;New\x1b\\");
    try t.expectNotifications(&.{.{ .id = "a", .title = "New" }});
    try t.expectProgress(.{});
    try t.expectResponse(null);
}

test "chunks under one id complete on the default done flag" {
    var t: TestTerminal = .init();
    defer t.deinit();
    t.feed("\x1b]99;i=1:d=0;Hello world\x1b\\");
    try t.expectNotifications(&.{});
    t.feed("\x1b]99;i=1:p=body;This is cool\x1b\\");
    try t.expectNotifications(&.{.{ .id = "1", .title = "Hello world", .body = "This is cool" }});
}

test "a close discards the chunks before it" {
    var t: TestTerminal = .init();
    defer t.deinit();
    t.feed("\x1b]99;i=up:d=0;partial\x1b\\" ++
        "\x1b]99;i=up:p=close;\x1b\\" ++
        "\x1b]99;i=up:d=1;more\x1b\\");
    try t.expectNotifications(&.{ .{ .flags = close_flag, .id = "up" }, .{ .id = "up", .title = "more" } });
}

test "a close without an id does nothing" {
    var t: TestTerminal = .init();
    defer t.deinit();
    t.feed("\x1b]99;p=close;\x1b\\");
    try t.expectNotifications(&.{});
}

test "a base64 payload decodes" {
    var t: TestTerminal = .init();
    defer t.deinit();
    t.feed("\x1b]99;e=1;SGVsbG8=\x1b\\\x1b]99;e=1;SGVsbG8\x1b\\");
    try t.expectNotifications(&.{ .{ .title = "Hello" }, .{ .title = "Hello" } });
}

test "base64 split across chunks decodes, whether it was split before or after encoding" {
    var t: TestTerminal = .init();
    defer t.deinit();
    t.feed("\x1b]99;i=a:d=0:e=1;SGV\x1b\\\x1b]99;i=a:e=1;sbG8=\x1b\\");
    t.feed("\x1b]99;i=b:d=0:e=1;SGVsbG8=\x1b\\\x1b]99;i=b:e=1;IQ==\x1b\\");
    t.feed("\x1b]99;i=c:d=0:e=1;SGk\x1b\\\x1b]99;i=c:d=0:p=body:e=1;Qm9\x1b\\\x1b]99;i=c:p=body:e=1;keQ\x1b\\");
    t.feed("\x1b]99;i=d:d=0:e=1;SGk\x1b\\\x1b]99;i=d; there\x1b\\");
    try t.expectNotifications(&.{
        .{ .id = "a", .title = "Hello" },
        .{ .id = "b", .title = "Hello!" },
        .{ .id = "c", .title = "Hi", .body = "Body" },
        .{ .id = "d", .title = "Hi there" },
    });
}

const capabilities = "a=report,focus:c=1:o=always,unfocused,invisible:p=title,body,close,?:s=system,silent:u=0,1:w=1\x1b\\";

test "a query is answered with what is implemented" {
    var t: TestTerminal = .init();
    defer t.deinit();
    t.feed("\x1b]99;i=q1:p=?;\x1b\\\x1b]99;p=?;\x1b\\");
    try t.expectNotifications(&.{});
    try t.expectResponse("\x1b]99;i=q1:p=?;" ++ capabilities ++ "\x1b]99;i=0:p=?;" ++ capabilities);
    try t.expectResponse(null);
}

test "an echoed reply is not answered again" {
    var t: TestTerminal = .init();
    defer t.deinit();
    t.feed("\x1b]99;i=q1:p=?;" ++ capabilities);
    try t.expectNotifications(&.{});
    try t.expectResponse(null);
}

test "a reply strips the id of bytes that kitty doesn't allow" {
    var t: TestTerminal = .init();
    defer t.deinit();
    t.feed("\x1b]99;i=bad#id:p=?;\x1b\\");
    try t.expectResponse("\x1b]99;i=badid:p=?;" ++ capabilities);
}

test "a query for live notifications is not answered" {
    var t: TestTerminal = .init();
    defer t.deinit();
    t.feed("\x1b]99;i=a;Shown\x1b\\\x1b]99;i=q:p=alive;\x1b\\");
    try t.expectNotifications(&.{.{ .id = "a", .title = "Shown" }});
    try t.expectResponse(null);
}

test "a sequence split across writes still parses" {
    var t: TestTerminal = .init();
    defer t.deinit();
    t.feed("\x1b]99;i=");
    t.feed("split:d=0;Hel");
    t.feed("lo\x1b\\");
    t.feed("\x1b]99;i=split:p=body; world\x1b\\");
    try t.expectNotifications(&.{.{ .id = "split", .title = "Hello", .body = " world" }});
}

test "a finished id starts a new notification" {
    var t: TestTerminal = .init();
    defer t.deinit();
    t.feed("\x1b]99;i=A1;CPU\x1b\\\x1b]99;i=A2;Disk\x1b\\\x1b]99;i=A1:p=body;any\x1b\\");
    try t.expectNotifications(&.{
        .{ .id = "A1", .title = "CPU" },
        .{ .id = "A2", .title = "Disk" },
        .{ .id = "A1", .body = "any" },
    });
}

test "text and other sequences around a notification don't matter" {
    var t: TestTerminal = .init();
    defer t.deinit();
    t.feed("\x1b]52;c;base64junk\x1b\\\x1b[2J$ printf '\\033]99;;typed\\033\\\\'\r\n" ++
        "\x1b]99;;тело\x1b\\\r\n$ \x1b]99;;Bell\x07");
    try t.expectNotifications(&.{ .{ .title = "тело" }, .{ .title = "Bell" } });
}

test "an expiry survives later chunks, and never differs from unset" {
    var t: TestTerminal = .init();
    defer t.deinit();
    t.feed("\x1b]99;i=a:w=3000:d=0;Title\x1b\\\x1b]99;i=a:p=body;Body\x1b\\" ++
        "\x1b]99;w=0;Never\x1b\\\x1b]99;;Unset\x1b\\\x1b]99;w=-42;Negative\x1b\\");
    try t.expectNotifications(&.{
        .{ .id = "a", .title = "Title", .body = "Body", .expire_ms = 3000 },
        .{ .title = "Never", .expire_ms = 0 },
        .{ .title = "Unset" },
        .{ .title = "Negative" },
    });
}

test "control bytes never reach the text" {
    var t: TestTerminal = .init();
    defer t.deinit();
    t.feed("\x1b]99;;a\x02b\x1b\\");
    try t.expectNotifications(&.{.{ .title = "ab" }});
}

test "options on the first chunk survive later chunks without them" {
    var t: TestTerminal = .init();
    defer t.deinit();
    t.feed("\x1b]99;i=F:d=0:a=-focus,report:c=1;Title\x1b\\\x1b]99;i=F:p=body;Body\x1b\\");
    const flags = report_flag | close_report_flag | no_focus_flag;
    try t.expectNotifications(&.{.{ .flags = flags, .id = "F", .title = "Title", .body = "Body" }});
}

test "silence applies to the whole notification but not to its replacements" {
    var t: TestTerminal = .init();
    defer t.deinit();
    t.feed("\x1b]99;i=a:d=0:s=c2lsZW50:a=report;Job\x1b\\\x1b]99;i=a:p=body;Running\x1b\\");
    t.feed("\x1b]99;i=a;Question\x1b\\");
    t.feed("\x1b]99;i=a:s=c2lsZW50;Running\x1b\\\x1b]99;i=a:s=c3lzdGVt;Done\x1b\\");
    try t.expectNotifications(&.{
        .{ .flags = silent_flag | report_flag, .id = "a", .title = "Job", .body = "Running" },
        .{ .id = "a", .title = "Question" },
        .{ .flags = silent_flag, .id = "a", .title = "Running" },
        .{ .id = "a", .title = "Done" },
    });
}

test "only a recognized sound overrides silence on an earlier chunk" {
    var t: TestTerminal = .init();
    defer t.deinit();
    t.feed("\x1b]99;i=a:d=0:s=c2lsZW50;A\x1b\\\x1b]99;i=a:s=c3lzdGVt;B\x1b\\");
    t.feed("\x1b]99;i=b:d=0:s=c2lsZW50;C\x1b\\\x1b]99;i=b:s=!!!;D\x1b\\");
    try t.expectNotifications(&.{
        .{ .id = "a", .title = "AB" },
        .{ .flags = silent_flag, .id = "b", .title = "CD" },
    });
}

test "low urgency is silent, whatever the sound" {
    var t: TestTerminal = .init();
    defer t.deinit();
    t.feed("\x1b]99;i=a:d=0:u=0;Low\x1b\\\x1b]99;i=a:p=body:s=c3lzdGVt;Body\x1b\\");
    t.feed("\x1b]99;u=1;Normal\x1b\\\x1b]99;u=2;High\x1b\\\x1b]99;u=2:s=c2lsZW50;Silent\x1b\\");
    try t.expectNotifications(&.{
        .{ .flags = silent_flag, .id = "a", .title = "Low", .body = "Body" },
        .{ .title = "Normal" },
        .{ .title = "High" },
        .{ .flags = silent_flag, .title = "Silent" },
    });
}

test "the occasion survives later chunks but not a replacement" {
    var t: TestTerminal = .init();
    defer t.deinit();
    t.feed("\x1b]99;i=a:d=0:o=unfocused;Title\x1b\\\x1b]99;i=a:p=body;Body\x1b\\");
    t.feed("\x1b]99;i=a:o=invisible;Hidden\x1b\\\x1b]99;i=a:o=always;Always\x1b\\\x1b]99;i=a;Unset\x1b\\");
    try t.expectNotifications(&.{
        .{ .flags = if_unfocused_flag, .id = "a", .title = "Title", .body = "Body" },
        .{ .flags = if_invisible_flag, .id = "a", .title = "Hidden" },
        .{ .id = "a", .title = "Always" },
        .{ .id = "a", .title = "Unset" },
    });
}

test "a later chunk changes the options it carries" {
    var t: TestTerminal = .init();
    defer t.deinit();
    t.feed("\x1b]99;i=F:d=0:a=report:c=1;Title\x1b\\\x1b]99;i=F:c=0:p=body;Body\x1b\\");
    try t.expectNotifications(&.{.{ .flags = report_flag, .id = "F", .title = "Title", .body = "Body" }});
}

test "everything after the metadata is payload" {
    var t: TestTerminal = .init();
    defer t.deinit();
    t.feed("\x1b]99;;x=5 is the answer\x1b\\" ++
        "\x1b]99;i=T;p=close\x1b\\" ++
        "\x1b]99;i=T:p=body;a=report;p=title;x\x1b\\");
    try t.expectNotifications(&.{
        .{ .title = "x=5 is the answer" },
        .{ .id = "T", .title = "p=close" },
        .{ .id = "T", .body = "a=report;p=title;x" },
    });
}

test "unfinished notifications give way to new ones, oldest first" {
    var t: TestTerminal = .init();
    defer t.deinit();
    var buffer: [32]u8 = undefined;
    for (0..max_inflight + 1) |i| {
        t.feed(try std.fmt.bufPrint(&buffer, "\x1b]99;i=N{d}:d=0;Title\x1b\\", .{i}));
    }
    t.feed("\x1b]99;i=N0:p=body;Body\x1b\\\x1b]99;i=N32:p=body;Body\x1b\\");
    try t.expectNotifications(&.{
        .{ .id = "N0", .body = "Body" },
        .{ .id = "N32", .title = "Title", .body = "Body" },
    });
}

test "text past the limit is cut off and the notification still completes" {
    var t: TestTerminal = .init();
    defer t.deinit();
    const chunk: [2048]u8 = @splat('x');
    for (0..5) |_| t.feed("\x1b]99;i=L:d=0:p=body;" ++ &chunk ++ "\x1b\\");
    t.feed("\x1b]99;i=L;Title\x1b\\");
    const body: [max_body_bytes]u8 = @splat('x');
    try t.expectNotifications(&.{.{ .id = "L", .title = "Title", .body = &body }});
}

test "a last chunk without usable text completes the notification" {
    var t: TestTerminal = .init();
    defer t.deinit();
    t.feed("\x1b]99;i=I:d=0;Icon\x1b\\\x1b]99;i=I:p=icon:e=1;AAAA\x1b\\" ++
        "\x1b]99;i=B:d=0;Base64\x1b\\\x1b]99;i=B:p=body:e=1;*\x1b\\" ++
        "\x1b]99;i=U:d=0;Unknown\x1b\\\x1b]99;i=U:p=new;Text\x1b\\");
    try t.expectNotifications(&.{
        .{ .id = "I", .title = "Icon" },
        .{ .id = "B", .title = "Base64" },
        .{ .id = "U", .title = "Unknown" },
    });
}

test "a long id is cut" {
    var t: TestTerminal = .init();
    defer t.deinit();
    const id: [max_id_bytes]u8 = @splat('i');
    t.feed("\x1b]99;i=" ++ &id ++ "more;Title\x1b\\");
    try t.expectNotifications(&.{.{ .id = &id, .title = "Title" }});
}

test "a sequence right after an unterminated one is read" {
    var t: TestTerminal = .init();
    defer t.deinit();
    t.feed("\x1b]0;title\x1b]99;;Shown\x1b\\");
    try t.expectNotifications(&.{.{ .title = "Shown" }});
}

test "CAN and SUB cancel a sequence" {
    var t: TestTerminal = .init();
    defer t.deinit();
    t.feed("\x1b]99;;One\x18\x1b]99;;Two\x1a\x1b]99;;Three\x07");
    try t.expectNotifications(&.{.{ .title = "Three" }});
    t.feed("\x1b]9;Ha");
    t.feed("\x18lf\x07");
    try t.expectNotifications(&.{});
}

test "running out of memory loses notifications but leaks nothing" {
    try testing.checkAllAllocationFailures(testing.allocator, struct {
        fn run(allocator: std.mem.Allocator) !void {
            var notifications: TerminalNotifications = .init(allocator);
            defer notifications.deinit();
            try notifications.add("Title", "Body");
            try notifications.handle(.{ .metadata = "i=a:d=0", .payload = "Title", .terminator = .st });
            try notifications.handle(.{ .metadata = "i=a:d=0:p=body:e=1", .payload = "SGVsb", .terminator = .st });
            try notifications.handle(.{ .metadata = "i=a:p=body:e=1", .payload = "G8=", .terminator = .st });
            try notifications.handle(.{ .metadata = "i=a:p=close", .payload = "", .terminator = .st });
            allocator.free(notifications.drain() orelse return error.OutOfMemory);
        }
    }.run, .{});
}
