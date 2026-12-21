//! Carries a connection made through a jump host. The jump host's SSH session holds a
//! direct-tcpip channel to the target, and libssh2 needs a socket for the target's own
//! session, so a thread copies bytes between that channel and one end of a socketpair,
//! and the target's session runs over the other end like over any TCP socket.
//!
//! While the thread runs it is the only one that may touch the jump host's session.
//! Closing the target's end of the pair stops it: it sends on what the target's session
//! wrote last, for `drain_ms` at most, and ends.
const std = @import("std");
const time = @import("time.zig");

const c = std.c;

/// How long input still waiting for the channel may take once the target's end is closed.
const drain_ms = 250;
const buffer_size = 32 * 1024;

/// What a channel's read or write did.
pub const Io = union(enum) {
    /// Moved this many bytes, at least one.
    bytes: usize,
    /// Can't go on until the channel's socket is ready.
    blocked,
    /// The channel ended or failed.
    closed,
};

/// Bytes read from one side that the other hasn't taken yet. It is filled only when empty,
/// so what is pending keeps its address and length, which libssh2 needs to retry a write.
const Buffer = struct {
    bytes: [buffer_size]u8 = undefined,
    start: usize = 0,
    end: usize = 0,

    fn isEmpty(self: *const Buffer) bool {
        return self.start == self.end;
    }

    fn pending(self: *const Buffer) []const u8 {
        return self.bytes[self.start..self.end];
    }

    fn filled(self: *Buffer, len: usize) void {
        self.start = 0;
        self.end = len;
    }

    fn consume(self: *Buffer, len: usize) void {
        self.start += len;
    }
};

/// A relay for a `Channel`, which has:
/// - `fd`: the non-blocking socket the channel runs over.
/// - `pump() bool`: takes in everything the socket holds; false when the connection failed.
/// - `read([]u8) Io` and `write([]const u8) Io`. A write that is blocked is repeated with
///   the same bytes.
/// - `wantsWrite() bool`: whether it waits for the socket to take more.
pub fn Relay(comptime Channel: type) type {
    return struct {
        const Self = @This();

        channel: Channel,
        local_fd: c_int,
        thread: std.Thread = undefined,
        to_local: Buffer = .{},
        to_remote: Buffer = .{},
        /// The target's end takes nothing more, so what the channel delivers is dropped.
        local_refuses: bool = false,
        /// The target's end is closed and everything it wrote has been read.
        local_finished: bool = false,
        /// When to give up on `to_remote`, once the target's end was seen closed.
        drain_deadline_ms: ?u64 = null,

        /// Starts copying between `channel` and `local_fd`, which must be non-blocking.
        /// The relay owns `local_fd` from here on, unless this fails.
        pub fn start(allocator: std.mem.Allocator, channel: Channel, local_fd: c_int) !*Self {
            const self = try allocator.create(Self);
            errdefer allocator.destroy(self);
            self.* = .{ .channel = channel, .local_fd = local_fd };
            self.thread = try std.Thread.spawn(.{ .stack_size = 512 * 1024 }, run, .{self});
            return self;
        }

        /// Waits for the thread to end and frees the relay. Close the other end of the pair
        /// first, which is what ends it.
        pub fn finish(self: *Self, allocator: std.mem.Allocator) void {
            self.thread.join();
            _ = c.close(self.local_fd);
            allocator.destroy(self);
        }

        fn run(self: *Self) void {
            while (true) {
                switch (self.step()) {
                    .progressed => {},
                    .blocked => if (!self.wait()) break,
                    .ended => break,
                }
            }
            // The target's session reads this as its connection closing.
            _ = c.shutdown(self.local_fd, c.SHUT.RDWR);
        }

        const Step = enum { progressed, blocked, ended };

        fn step(self: *Self) Step {
            // Reads the socket even while a write is half-sent. A server that can't send
            // stops reading, so not reading here could leave both sides waiting forever.
            if (!self.channel.pump()) return .ended;
            const sent = self.copyToRemote();
            if (sent == .ended) return .ended;
            const received = self.copyToLocal();
            if (received == .ended) return .ended;
            if (sent == .progressed or received == .progressed) return .progressed;
            // A read can consume a window adjustment without delivering any data.
            // Retry the pending write once before sleeping on a now-empty socket.
            return if (self.to_remote.isEmpty()) .blocked else self.copyToRemote();
        }

        fn copyToRemote(self: *Self) Step {
            if (self.to_remote.isEmpty()) {
                if (!self.local_finished) {
                    const rc = c.read(self.local_fd, &self.to_remote.bytes, buffer_size);
                    if (rc < 0 and wouldBlock()) return .blocked;
                    if (rc > 0) self.to_remote.filled(@intCast(rc)) else self.local_finished = true;
                }
                if (self.local_finished) return .ended;
            }
            switch (self.channel.write(self.to_remote.pending())) {
                .bytes => |len| self.to_remote.consume(len),
                .blocked => return .blocked,
                .closed => return .ended,
            }
            return .progressed;
        }

        fn copyToLocal(self: *Self) Step {
            if (self.local_refuses) return .blocked;
            if (self.to_local.isEmpty()) {
                switch (self.channel.read(&self.to_local.bytes)) {
                    .bytes => |len| self.to_local.filled(len),
                    .blocked => return .blocked,
                    .closed => return .ended,
                }
            }
            const pending = self.to_local.pending();
            const rc = c.send(self.local_fd, pending.ptr, pending.len, c.MSG.NOSIGNAL);
            if (rc < 0 and wouldBlock()) return .blocked;
            if (rc > 0) self.to_local.consume(@intCast(rc)) else self.local_refuses = true;
            return .progressed;
        }

        /// Waits until either side can go on; false when it is time to stop.
        fn wait(self: *Self) bool {
            const timeout_ms: c_int = if (self.drain_deadline_ms) |deadline| left: {
                const now = time.monotonicMillis();
                if (now >= deadline) return false;
                break :left @intCast(deadline - now);
            } else -1;

            var channel_events: i16 = c.POLL.IN;
            if (self.channel.wantsWrite()) channel_events |= c.POLL.OUT;
            var local_events: i16 = 0;
            if (self.to_remote.isEmpty()) local_events |= c.POLL.IN;
            if (!self.to_local.isEmpty() and !self.local_refuses) local_events |= c.POLL.OUT;
            var fds = [_]c.pollfd{
                .{ .fd = self.channel.fd, .events = channel_events, .revents = 0 },
                // A closed end reports a hangup on every poll, so it is polled only until
                // the first one. What it wrote can then be read without waiting.
                .{ .fd = if (self.drain_deadline_ms == null) self.local_fd else -1, .events = local_events, .revents = 0 },
            };
            if (c.poll(&fds, fds.len, timeout_ms) < 0) return wouldBlock();
            if ((fds[0].revents & c.POLL.NVAL) != 0) return false;
            if ((fds[1].revents & (c.POLL.HUP | c.POLL.ERR | c.POLL.NVAL)) != 0) {
                self.drain_deadline_ms = time.monotonicMillis() + drain_ms;
            }
            return true;
        }
    };
}

fn wouldBlock() bool {
    return switch (@as(c.E, @fromBackingInt(@intCast(c._errno().*)))) {
        .AGAIN, .INTR => true,
        else => false,
    };
}

const testing = std.testing;

/// A channel whose far end is a socket the test holds.
const TestChannel = struct {
    fd: c_int,

    pub fn pump(_: TestChannel) bool {
        return true;
    }

    pub fn read(self: TestChannel, buffer: []u8) Io {
        const rc = c.read(self.fd, buffer.ptr, buffer.len);
        if (rc > 0) return .{ .bytes = @intCast(rc) };
        return if (rc < 0 and wouldBlock()) .blocked else .closed;
    }

    pub fn write(self: TestChannel, bytes: []const u8) Io {
        const rc = c.send(self.fd, bytes.ptr, bytes.len, c.MSG.NOSIGNAL);
        if (rc > 0) return .{ .bytes = @intCast(rc) };
        return if (rc < 0 and wouldBlock()) .blocked else .closed;
    }

    pub fn wantsWrite(_: TestChannel) bool {
        return false;
    }
};

const TestRelay = struct {
    relay: *Relay(TestChannel),
    channel_fd: c_int,
    /// The target session's end, and the far end of the channel; both block.
    target: c_int,
    server: c_int,

    fn start() !TestRelay {
        const local = try pair();
        const remote = try pair();
        return .{
            .relay = try .start(testing.allocator, .{ .fd = remote[0] }, local[0]),
            .channel_fd = remote[0],
            .target = local[1],
            .server = remote[1],
        };
    }

    /// A socketpair whose first end doesn't block.
    fn pair() ![2]c_int {
        var fds: [2]c_int = undefined;
        if (c.socketpair(c.AF.UNIX, c.SOCK.STREAM, 0, &fds) != 0) return error.SocketPair;
        const flags = c.fcntl(fds[0], c.F.GETFL, @as(c_int, 0));
        const nonblock: c_int = @bitCast(c.O{ .NONBLOCK = true });
        if (c.fcntl(fds[0], c.F.SETFL, flags | nonblock) != 0) return error.NonBlocking;
        return fds;
    }

    fn finish(self: TestRelay) void {
        self.relay.finish(testing.allocator);
        _ = c.close(self.channel_fd);
    }
};

fn writeAll(fd: c_int, bytes: []const u8) !void {
    var sent: usize = 0;
    while (sent < bytes.len) {
        const rc = c.send(fd, bytes[sent..].ptr, bytes.len - sent, c.MSG.NOSIGNAL);
        if (rc <= 0) return error.Write;
        sent += @intCast(rc);
    }
}

fn expectRead(fd: c_int, expected: []const u8) !void {
    const actual = try testing.allocator.alloc(u8, expected.len);
    defer testing.allocator.free(actual);
    var got: usize = 0;
    while (got < actual.len) {
        const rc = c.read(fd, actual[got..].ptr, actual.len - got);
        if (rc <= 0) return error.EndOfStream;
        got += @intCast(rc);
    }
    try testing.expectEqualSlices(u8, expected, actual);
}

fn expectEnd(fd: c_int) !void {
    var byte: [1]u8 = undefined;
    try testing.expectEqual(0, c.read(fd, &byte, 1));
}

test "bytes go both ways" {
    const t = try TestRelay.start();
    try writeAll(t.target, "hello");
    try expectRead(t.server, "hello");
    try writeAll(t.server, "welcome");
    try expectRead(t.target, "welcome");
    _ = c.close(t.target);
    t.finish();
    _ = c.close(t.server);
}

test "a read that only enlarged the send window unblocks a pending write before polling" {
    const WindowChannel = struct {
        writable: *bool,

        pub fn pump(_: @This()) bool {
            return true;
        }

        pub fn read(self: @This(), _: []u8) Io {
            self.writable.* = true;
            return .blocked;
        }

        pub fn write(self: @This(), bytes: []const u8) Io {
            return if (self.writable.*) .{ .bytes = bytes.len } else .blocked;
        }
    };
    var writable = false;
    var relay: Relay(WindowChannel) = .{ .channel = .{ .writable = &writable }, .local_fd = -1 };
    relay.to_remote.bytes[0] = 'x';
    relay.to_remote.filled(1);
    try testing.expect(relay.step() == .progressed);
    try testing.expect(relay.to_remote.isEmpty());
}

test "more than the buffers hold arrives whole when the reader is slow" {
    const t = try TestRelay.start();
    const data = try testing.allocator.alloc(u8, 4 * 1024 * 1024);
    defer testing.allocator.free(data);
    for (data, 0..) |*byte, i| byte.* = @truncate(i *% 31 +% (i >> 8));
    const Writer = struct {
        fn run(fd: c_int, bytes: []const u8) void {
            writeAll(fd, bytes) catch {};
        }
    };
    const up = try std.Thread.spawn(.{}, Writer.run, .{ t.target, data });
    const down = try std.Thread.spawn(.{}, Writer.run, .{ t.server, data });
    try expectRead(t.server, data);
    try expectRead(t.target, data);
    up.join();
    down.join();
    _ = c.close(t.target);
    t.finish();
    _ = c.close(t.server);
}

test "what the target wrote last still goes out after it closes" {
    const t = try TestRelay.start();
    try writeAll(t.target, "bye");
    _ = c.close(t.target);
    t.finish();
    try expectRead(t.server, "bye");
    try expectEnd(t.server);
    _ = c.close(t.server);
}

test "the target reads the server's last bytes and then the end" {
    const t = try TestRelay.start();
    try writeAll(t.server, "last words");
    _ = c.close(t.server);
    try expectRead(t.target, "last words");
    try expectEnd(t.target);
    _ = c.close(t.target);
    t.finish();
}

test "closing the target ends the relay although the server reads nothing" {
    const t = try TestRelay.start();
    const flags = c.fcntl(t.target, c.F.GETFL, @as(c_int, 0));
    const nonblock: c_int = @bitCast(c.O{ .NONBLOCK = true });
    _ = c.fcntl(t.target, c.F.SETFL, flags | nonblock);
    // Fills every buffer on the way, until the relay itself is stuck writing.
    const chunk: [4096]u8 = @splat('x');
    var refused: usize = 0;
    while (refused < 20) {
        if (c.send(t.target, &chunk, chunk.len, c.MSG.NOSIGNAL) > 0) {
            refused = 0;
        } else {
            refused += 1;
            _ = c.poll(&.{}, 0, 5);
        }
    }
    _ = c.close(t.target);
    const started = time.monotonicMillis();
    t.finish();
    try testing.expect(time.monotonicMillis() - started < 10 * drain_ms);
    _ = c.close(t.server);
}
