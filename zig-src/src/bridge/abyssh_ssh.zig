const std = @import("std");
const time = @import("time.zig");

const c = @import("c");
const android_log = @import("android_log.zig");
const jni_util = @import("jni_util.zig");
const wake = @import("abyssh_wake.zig");
const output_pause = @import("output_pause.zig");
const keepalive = @import("keepalive.zig");
const sftp_paths = @import("sftp_paths.zig");
const jump_relay = @import("ssh_jump_relay.zig");

const allocator = std.heap.c_allocator;
const log = android_log.scoped("AbyssKittySSH");
const verbose_ssh_logs = false;

fn logInfo(comptime fmt: []const u8, args: anytype) void {
    if (!verbose_ssh_logs) return;
    log.info(fmt, args);
}
const setup_wait_timeout_ms = 10_000;
// How long a resize waits for room in the send buffer before it is left for later.
const resize_wait_timeout_ms = 1_000;
// How long one address may take to accept the TCP connection before the next is tried.
const tcp_connect_timeout_ms = 15_000;
const cancelled_message = "Connection cancelled";
const io_wait_timeout_ms = 120;
// The most one read returns; Kotlin asks for 64 KiB at most.
const max_read_bytes = 1024 * 1024;
// SFTP servers may make progress between short 120ms socket waits; use a
// longer idle cap before failing directory listing/realpath as truly stalled.
const sftp_idle_limit_ms: i64 = 15_000;
// The most one read hands back, however much the caller asks for.
const sftp_max_read_chunk: usize = 256 * 1024;

const NativeSshSession = struct {
    socket_fd: c_int = -1,
    session: ?*c.LIBSSH2_SESSION = null,
    channel: ?*c.LIBSSH2_CHANNEL = null,
    sftp: ?*c.LIBSSH2_SFTP = null,
    upload_handle: ?*c.LIBSSH2_SFTP_HANDLE = null,
    download_handle: ?*c.LIBSSH2_SFTP_HANDLE = null,
    username: ?[]u8 = null,
    hostkey_type: c_int = 0,
    hostkey_copy: ?[]u8 = null,
    last_error: std.ArrayList(u8) = .empty,
    // The last error is a status the SFTP server sent back, so the connection still works.
    last_error_is_sftp_status: bool = false,
    // An eventfd Kotlin signals to cancel the connection; Kotlin owns and closes it. Once
    // signalled it stays readable, so every later socket wait fails at once.
    cancel_fd: c_int = -1,
    cancelled: bool = false,
    // Kept between reads, which the read loop makes for every chunk of output.
    read_buffer: []u8 = &.{},
    // A window-change libssh2 holds half-sent. The next resize must finish it first,
    // because libssh2 resends the held packet and ignores the new size until it has.
    resize_in_flight: bool = false,
    // Whether the channel's output is paused: reads process the socket but leave the
    // output queued, so the receive window stays shut once the queue fills it. Belongs
    // to the channel, so opening another one clears it.
    output_paused: bool = false,
    // The host's keepalive, set once the shell is open, any probe that runs beside it,
    // and when the socket last delivered bytes: what decides when reads fail.
    keepalive: keepalive.State = .{},
    // The password keyboard-interactive auth answers with, while that auth runs.
    keyboard_auth: ?*KeyboardAuthContext = null,
    // The logged-in session of the jump host this one connects through, which it owns, and
    // the relay that carries this session over it. While the relay runs, only its thread
    // may use the jump session's libssh2 session.
    jump: ?*NativeSshSession = null,
    relay: ?*JumpRelay = null,
};

const JumpRelay = jump_relay.Relay(JumpChannel);

/// The direct-tcpip channel to the target on a jump host's session, for the relay.
const JumpChannel = struct {
    fd: c_int,
    session: *c.LIBSSH2_SESSION,
    channel: *c.LIBSSH2_CHANNEL,

    pub fn pump(self: JumpChannel) bool {
        return c.ssh2ext_channel_pump(self.channel) >= 0;
    }

    pub fn read(self: JumpChannel, buffer: []u8) jump_relay.Io {
        const rc = c.libssh2_channel_read_ex(self.channel, 0, buffer.ptr, buffer.len);
        if (rc > 0) return .{ .bytes = @intCast(rc) };
        if (rc == c.LIBSSH2_ERROR_EAGAIN) return .blocked;
        return if (rc == 0 and c.libssh2_channel_eof(self.channel) == 0) .blocked else .closed;
    }

    pub fn write(self: JumpChannel, bytes: []const u8) jump_relay.Io {
        const rc = c.libssh2_channel_write_ex(self.channel, 0, bytes.ptr, bytes.len);
        if (rc > 0) return .{ .bytes = @intCast(rc) };
        return if (rc == 0 or rc == c.LIBSSH2_ERROR_EAGAIN) .blocked else .closed;
    }

    pub fn wantsWrite(self: JumpChannel) bool {
        return (c.libssh2_session_block_directions(self.session) & c.LIBSSH2_SESSION_BLOCK_OUTBOUND) != 0;
    }
};

/// The session that `nativeConnect` gave libssh2 as the session's abstract pointer.
fn sessionFromAbstract(abstract: ?*?*anyopaque) ?*NativeSshSession {
    const holder = abstract orelse return null;
    return @ptrCast(@alignCast(holder.* orelse return null));
}

/// libssh2's own socket read, which also notes when bytes arrive, for the keepalive check.
/// Errors go back as negative errno values, with the retryable ones as EAGAIN.
fn recvHook(socket: c.libssh2_socket_t, buffer: ?*anyopaque, length: usize, flags: c_int, abstract: ?*?*anyopaque) callconv(.c) isize {
    const rc = c.recv(socket, buffer, length, flags);
    if (rc < 0) {
        const err = c.__errno().*;
        if (err == c.EINTR or err == c.EAGAIN or err == c.ENOENT) return -c.EAGAIN;
        return -err;
    }
    if (rc > 0) {
        if (sessionFromAbstract(abstract)) |session| session.keepalive.last_received_ms = time.monotonicMillis();
    }
    return rc;
}

fn keepaliveLost(session: *NativeSshSession) bool {
    return session.keepalive.lostAfterS(time.monotonicMillis()) != null;
}

/// Sets the last error and returns true when the host's keepalive count or a probe's
/// ran out with nothing received.
fn failIfKeepaliveLost(session: *NativeSshSession) bool {
    const silent_s = session.keepalive.lostAfterS(time.monotonicMillis()) orelse return false;
    setError(session, "Connection lost: no reply to keepalives for {} seconds", .{silent_s});
    return true;
}

/// Has libssh2 send keepalives at the shorter of the host's interval and a probe's.
fn applyKeepaliveInterval(session: *NativeSshSession, ssh_session: *c.LIBSSH2_SESSION) void {
    c.libssh2_keepalive_config(ssh_session, 1, @intCast(session.keepalive.sendIntervalS()));
}

// How soon a keepalive that couldn't go out is tried again.
const keepalive_retry_ms = 1_000;

/// Sends a keepalive when one is due and caps `timeout_ms` so the wait ends in time for
/// the next one, or for the moment the session counts as lost.
///
/// It sends only when no packet is half-sent and the socket has room. libssh2 finishes a
/// half-sent packet only for a caller that passes the same buffer again, and the
/// keepalive's buffer is on libssh2's stack, so a half-sent keepalive would hold back
/// every channel write until the next keepalive.
fn keepaliveWaitMs(session: *NativeSshSession, ssh_session: *c.LIBSSH2_SESSION, timeout_ms: c_int) c_int {
    if (session.keepalive.msUntilLost(time.monotonicMillis()) == null) return timeout_ms;
    var next_ms: u64 = keepalive_retry_ms;
    const sending = (c.libssh2_session_block_directions(ssh_session) & c.LIBSSH2_SESSION_BLOCK_OUTBOUND) != 0;
    if (!sending and socketWritable(session.socket_fd)) {
        var next_s: c_int = 0;
        // A failed send shows up as a failed read soon after.
        if (c.libssh2_keepalive_send(ssh_session, &next_s) == 0) {
            next_ms = @as(u64, @intCast(@max(next_s, 1))) * std.time.ms_per_s;
        }
    }
    const lost_in_ms = session.keepalive.msUntilLost(time.monotonicMillis()) orelse next_ms;
    const cap = @max(@min(next_ms, lost_in_ms), 1);
    if (timeout_ms < 0) return @intCast(@min(cap, std.math.maxInt(c_int)));
    return @intCast(@min(@as(u64, @intCast(timeout_ms)), cap));
}

fn socketWritable(fd: c_int) bool {
    var poll_fd: c.struct_pollfd = .{ .fd = fd, .events = c.POLLOUT, .revents = 0 };
    return c.poll(&poll_fd, 1, 0) == 1 and (poll_fd.revents & c.POLLOUT) != 0;
}

fn sessionFromHandle(handle: c.jlong) ?*NativeSshSession {
    return jni_util.fromHandle(NativeSshSession, handle);
}

fn setError(session: *NativeSshSession, comptime fmt: []const u8, args: anytype) void {
    session.last_error_is_sftp_status = false;
    session.last_error.clearRetainingCapacity();
    // After a cancel, the timeouts and failures that follow are only its effects.
    if (session.cancelled) {
        session.last_error.appendSlice(allocator, cancelled_message) catch return;
        return;
    }
    session.last_error.print(allocator, fmt, args) catch return;
}

/// Polls `fd` for `events` and the session's cancel eventfd together. Returns the poll
/// result for `fd`, or null once the cancel eventfd has been signalled. A signal that
/// interrupts the wait restarts it for the time that is left.
fn pollCancellable(session: *NativeSshSession, fd: c_int, events: c_short, timeout_ms: c_int) ?struct { rc: c_int, revents: c_short } {
    const deadline_ms: ?i64 = if (timeout_ms < 0) null else nowMs() + timeout_ms;
    var wait_ms = timeout_ms;
    while (true) {
        if (session.cancelled) return null;
        var poll_fds: [2]c.struct_pollfd = .{
            .{ .fd = fd, .events = events, .revents = 0 },
            .{ .fd = session.cancel_fd, .events = c.POLLIN, .revents = 0 },
        };
        const count: c.nfds_t = if (session.cancel_fd >= 0) 2 else 1;
        const rc = c.poll(&poll_fds, count, wait_ms);
        if (rc < 0 and c.__errno().* == c.EINTR) {
            if (deadline_ms) |deadline| wait_ms = @intCast(@max(0, deadline - nowMs()));
            continue;
        }
        if (count == 2 and poll_fds[1].revents != 0) {
            session.cancelled = true;
            return null;
        }
        return .{ .rc = rc, .revents = poll_fds[0].revents };
    }
}

fn setLibssh2Error(session: *NativeSshSession, prefix: []const u8, rc: c_int) void {
    var errmsg_ptr: [*c]const u8 = null;
    var errmsg_len: c_int = 0;
    if (session.session) |ssh_session| {
        _ = c.libssh2_session_last_error(ssh_session, @ptrCast(&errmsg_ptr), &errmsg_len, 0);
    }
    if (errmsg_ptr != null and errmsg_len > 0) {
        setError(session, "{s}: {s} (rc={})", .{ prefix, errmsg_ptr[0..@intCast(errmsg_len)], rc });
    } else {
        setError(session, "{s}: rc={}", .{ prefix, rc });
    }
    session.last_error_is_sftp_status = rc == c.LIBSSH2_ERROR_SFTP_PROTOCOL;
}

fn sftpStatusName(code: c_ulong) []const u8 {
    return switch (code) {
        c.LIBSSH2_FX_OK => "ok",
        c.LIBSSH2_FX_EOF => "eof",
        c.LIBSSH2_FX_NO_SUCH_FILE => "no such file",
        c.LIBSSH2_FX_PERMISSION_DENIED => "permission denied",
        c.LIBSSH2_FX_FAILURE => "failure",
        c.LIBSSH2_FX_BAD_MESSAGE => "bad message",
        c.LIBSSH2_FX_NO_CONNECTION => "no connection",
        c.LIBSSH2_FX_CONNECTION_LOST => "connection lost",
        c.LIBSSH2_FX_OP_UNSUPPORTED => "operation unsupported",
        c.LIBSSH2_FX_INVALID_HANDLE => "invalid handle",
        c.LIBSSH2_FX_NO_SUCH_PATH => "no such path",
        c.LIBSSH2_FX_FILE_ALREADY_EXISTS => "file already exists",
        c.LIBSSH2_FX_WRITE_PROTECT => "write protected",
        c.LIBSSH2_FX_NO_MEDIA => "no media",
        c.LIBSSH2_FX_NO_SPACE_ON_FILESYSTEM => "no space on filesystem",
        c.LIBSSH2_FX_QUOTA_EXCEEDED => "quota exceeded",
        c.LIBSSH2_FX_UNKNOWN_PRINCIPAL => "unknown principal",
        c.LIBSSH2_FX_LOCK_CONFLICT => "lock conflict",
        c.LIBSSH2_FX_DIR_NOT_EMPTY => "directory not empty",
        c.LIBSSH2_FX_NOT_A_DIRECTORY => "not a directory",
        c.LIBSSH2_FX_INVALID_FILENAME => "invalid filename",
        c.LIBSSH2_FX_LINK_LOOP => "link loop",
        else => "unknown status",
    };
}

fn setSftpError(session: *NativeSshSession, sftp: *c.LIBSSH2_SFTP, prefix: []const u8, rc: c_int) void {
    var errmsg_ptr: [*c]const u8 = null;
    var errmsg_len: c_int = 0;
    if (session.session) |ssh_session| {
        _ = c.libssh2_session_last_error(ssh_session, @ptrCast(&errmsg_ptr), &errmsg_len, 0);
    }
    const status = c.libssh2_sftp_last_error(sftp);
    const detail = if (errmsg_ptr != null and errmsg_len > 0) errmsg_ptr[0..@intCast(errmsg_len)] else "libssh2 SFTP error";
    setError(session, "{s}: {s} (SFTP status {d}: {s}, rc={d})", .{ prefix, detail, status, sftpStatusName(status), rc });
    session.last_error_is_sftp_status = rc == c.LIBSSH2_ERROR_SFTP_PROTOCOL;
}

fn closeSocket(fd: c_int) void {
    if (fd >= 0) _ = c.close(fd);
}

fn setSocketNonBlocking(fd: c_int) void {
    const flags = c.fcntl(fd, c.F_GETFL, @as(c_int, 0));
    if (flags < 0) {
        return;
    }
    if (c.fcntl(fd, c.F_SETFL, flags | c.O_NONBLOCK) != 0) {
        return;
    }
}

fn clearHostKeyCopy(session: *NativeSshSession) void {
    if (session.hostkey_copy) |copy| allocator.free(copy);
    session.hostkey_copy = null;
    session.hostkey_type = 0;
}

const SocketWait = enum { ready, timeout, failed };

fn pollSocket(session: *NativeSshSession, timeout_ms: c_int) SocketWait {
    const ssh_session = session.session orelse return .failed;
    if (session.socket_fd < 0) return .failed;

    const directions = c.libssh2_session_block_directions(ssh_session);
    var events: c_short = 0;
    if ((directions & c.LIBSSH2_SESSION_BLOCK_INBOUND) != 0) {
        events |= c.POLLIN;
    }
    if ((directions & c.LIBSSH2_SESSION_BLOCK_OUTBOUND) != 0) {
        events |= c.POLLOUT;
    }
    if (events == 0) {
        events = c.POLLIN | c.POLLOUT;
    }

    const polled = pollCancellable(session, session.socket_fd, events, timeout_ms) orelse return .failed;
    if (polled.rc < 0) return .failed;
    if (polled.rc == 0) return .timeout;

    const revents = polled.revents;
    if ((revents & (c.POLLIN | c.POLLOUT)) != 0) return .ready;
    if ((revents & (c.POLLERR | c.POLLHUP | c.POLLNVAL)) != 0) return .failed;
    return .ready;
}

fn waitSocket(session: *NativeSshSession, timeout_ms: c_int) bool {
    return pollSocket(session, timeout_ms) == .ready;
}

/// Waits for the socket while authenticating. Auth runs in non-blocking mode so that a
/// server that stalls can't hold the session thread past `deadline_ms`, and a cancel
/// ends the wait at once. Returns false, with the error set, when the wait ends.
fn awaitAuthSocket(session: *NativeSshSession, deadline_ms: i64, what: []const u8) bool {
    const left_ms = deadline_ms - nowMs();
    if (left_ms > 0) {
        switch (pollSocket(session, @intCast(left_ms))) {
            .ready => return true,
            .timeout => {},
            .failed => {
                setError(session, "{s} failed: connection lost", .{what});
                return false;
            },
        }
    }
    setError(session, "{s} timed out", .{what});
    return false;
}

const AuthMethods = union(enum) {
    /// The comma-separated methods the server accepts, owned by libssh2 until its next call.
    methods: []const u8,
    /// The server accepted the "none" request that asking for the list sends.
    authenticated,
    failed,
};

/// Asks the server which auth methods it accepts, which also tries "none" auth.
fn queryAuthMethods(session: *NativeSshSession, ssh_session: *c.LIBSSH2_SESSION, username: []const u8, deadline_ms: i64, what: []const u8) AuthMethods {
    while (true) {
        const list = c.libssh2_userauth_list(ssh_session, username.ptr, @intCast(username.len));
        if (list != null) return .{ .methods = std.mem.span(list) };
        if (c.libssh2_userauth_authenticated(ssh_session) != 0) return .authenticated;
        const rc = c.libssh2_session_last_errno(ssh_session);
        if (rc != c.LIBSSH2_ERROR_EAGAIN) {
            setLibssh2Error(session, what, rc);
            return .failed;
        }
        if (!awaitAuthSocket(session, deadline_ms, what)) return .failed;
    }
}

/// Sets an environment variable on the shell `channel` will start. The request asks for
/// no reply, so it costs no round trip, and a server that doesn't accept the variable
/// (OpenSSH accepts only the ones its AcceptEnv lists) ignores it.
fn trySetChannelEnv(session: *NativeSshSession, channel: *c.LIBSSH2_CHANNEL, name: []const u8, value: []const u8) void {
    while (true) {
        const rc = c.ssh2ext_channel_setenv_noreply(
            channel,
            name.ptr,
            @intCast(name.len),
            value.ptr,
            @intCast(value.len),
        );
        if (rc == 0) return;
        if (rc != c.LIBSSH2_ERROR_EAGAIN) {
            logInfo("Ignoring failed channel-setenv {s} rc={}", .{ name, rc });
            return;
        }
        if (!waitSocket(session, setup_wait_timeout_ms)) {
            logInfo("Ignoring timed out channel-setenv {s}", .{name});
            return;
        }
    }
}

fn nowMs() i64 {
    return time.milliTimestamp();
}

// How long closing a channel or session waits for the socket to take its last packets.
const teardown_wait_ms = 2_000;
// The least time the jump host's session gets to say goodbye, after the target's.
const jump_teardown_wait_ms = 250;

/// Repeats a libssh2 teardown call while it returns EAGAIN, until `deadline_ms`.
fn retryTeardown(session: *NativeSshSession, deadline_ms: i64, call: anytype, args: anytype) c_int {
    while (true) {
        const rc: c_int = @call(.auto, call, args);
        if (rc != c.LIBSSH2_ERROR_EAGAIN) return rc;
        const left_ms = deadline_ms - nowMs();
        if (left_ms <= 0) return rc;
        if (pollSocket(session, @intCast(left_ms)) == .failed) return rc;
    }
}

/// Closes and frees `channel`. libssh2 returns EAGAIN while the socket is busy and
/// frees nothing, so wait for it; if it still can't, the session free reclaims it.
fn freeChannel(session: *NativeSshSession, channel: *c.LIBSSH2_CHANNEL, deadline_ms: i64) void {
    _ = retryTeardown(session, deadline_ms, c.libssh2_channel_close, .{channel});
    const rc = retryTeardown(session, deadline_ms, c.libssh2_channel_free, .{channel});
    if (rc != 0) logInfo("SSH channel free rc={}", .{rc});
}

/// Says goodbye and frees `ssh_session`. When the socket is still too busy at
/// `deadline_ms`, shutting it down makes libssh2's sends fail, so the free completes
/// instead of leaking the session.
fn freeSession(session: *NativeSshSession, ssh_session: *c.LIBSSH2_SESSION, deadline_ms: i64) void {
    _ = retryTeardown(session, deadline_ms, c.libssh2_session_disconnect_ex, .{ ssh_session, c.SSH_DISCONNECT_BY_APPLICATION, "bye", "en" });
    if (retryTeardown(session, deadline_ms, c.libssh2_session_free, .{ssh_session}) != c.LIBSSH2_ERROR_EAGAIN) return;
    if (session.socket_fd >= 0) _ = c.shutdown(session.socket_fd, c.SHUT_RDWR);
    var attempts: usize = 0;
    while (c.libssh2_session_free(ssh_session) == c.LIBSSH2_ERROR_EAGAIN) {
        attempts += 1;
        if (attempts >= 8) {
            log.err("SSH session free kept returning EAGAIN; leaking it", .{});
            return;
        }
    }
}

fn closeSessionResources(session: *NativeSshSession) void {
    closeSessionResourcesBy(session, nowMs() + teardown_wait_ms);
}

fn closeSessionResourcesBy(session: *NativeSshSession, deadline_ms: i64) void {
    // Best-effort SFTP teardown: even if it stalls (e.g. the peer is gone), we
    // must still free the channel, session, and socket below. libssh2_session_free
    // releases any remaining SFTP state, so a stalled shutdown is not fatal here.
    if (session.upload_handle) |upload_handle| {
        _ = closeSftpHandle(session, upload_handle, "close upload handle");
        session.upload_handle = null;
    }
    if (session.download_handle) |download_handle| {
        _ = closeSftpHandle(session, download_handle, "close download handle");
        session.download_handle = null;
    }
    if (session.sftp) |sftp| {
        _ = shutdownSftp(session, sftp, "close session");
        session.sftp = null;
    }
    if (session.channel) |channel| {
        freeChannel(session, channel, deadline_ms);
        session.channel = null;
        session.output_paused = false;
    }
    if (session.session) |ssh_session| {
        freeSession(session, ssh_session, deadline_ms);
        session.session = null;
    }
    closeSocket(session.socket_fd);
    session.socket_fd = -1;
    releaseJump(session, deadline_ms);
}

/// Stops the relay and logs out of the jump host. The session's own socket must be closed,
/// which is what makes the relay stop.
fn releaseJump(session: *NativeSshSession, deadline_ms: i64) void {
    if (session.relay) |relay| {
        relay.finish(allocator);
        session.relay = null;
    }
    if (session.jump) |jump| {
        session.jump = null;
        // Freeing the session frees the channel to the target with it.
        closeSessionResourcesBy(jump, @max(deadline_ms, nowMs() + jump_teardown_wait_ms));
        destroyNativeSshSession(jump);
    }
}

fn destroyNativeSshSession(session: *NativeSshSession) void {
    closeSessionResources(session);
    if (session.username) |username| allocator.free(username);
    clearHostKeyCopy(session);
    session.last_error.deinit(allocator);
    allocator.free(session.read_buffer);
    allocator.destroy(session);
}

fn ensureSftp(session: *NativeSshSession) ?*c.LIBSSH2_SFTP {
    if (session.sftp) |sftp| return sftp;
    const ssh_session = session.session orelse {
        setError(session, "SSH session not connected", .{});
        return null;
    };
    while (true) {
        const sftp = c.libssh2_sftp_init(ssh_session);
        if (sftp != null) {
            session.sftp = sftp;
            return sftp;
        }
        const rc = c.libssh2_session_last_errno(ssh_session);
        if (rc != c.LIBSSH2_ERROR_EAGAIN) {
            setLibssh2Error(session, "SFTP init failed", rc);
            return null;
        }
        if (!waitSocket(session, setup_wait_timeout_ms)) {
            setError(session, "SFTP init timed out", .{});
            return null;
        }
    }
}

/// Result of waiting for the SFTP socket after a libssh2 EAGAIN.
const SftpProgress = enum {
    /// Socket signalled activity, or we are still inside the idle budget; retry.
    retry,
    /// No progress for longer than sftp_idle_limit_ms; the peer is stalled.
    stalled,
    /// No socket to wait on (session torn down mid-operation).
    no_socket,
};

/// Block briefly on the SFTP socket after an EAGAIN and decide whether the
/// caller should retry. `idle_since_ms` is reset whenever the socket signals
/// activity so the idle budget only measures genuinely silent periods.
fn awaitSftpProgress(session: *NativeSshSession, idle_since_ms: *i64) SftpProgress {
    switch (pollSocket(session, io_wait_timeout_ms)) {
        .ready => {
            idle_since_ms.* = nowMs();
            return .retry;
        },
        .failed => return .no_socket,
        .timeout => {},
    }
    if (nowMs() - idle_since_ms.* > sftp_idle_limit_ms) return .stalled;
    return .retry;
}

fn shutdownSftp(session: *NativeSshSession, sftp: *c.LIBSSH2_SFTP, reason: []const u8) bool {
    var idle_since_ms = nowMs();
    while (true) {
        const rc = c.libssh2_sftp_shutdown(sftp);
        if (rc == 0) return true;
        if (rc != c.LIBSSH2_ERROR_EAGAIN) {
            logInfo("SFTP shutdown ended during {s} rc={}", .{ reason, rc });
            return true;
        }
        switch (awaitSftpProgress(session, &idle_since_ms)) {
            .retry => {},
            .no_socket => {
                setError(session, "SFTP shutdown would block during {s} without an active socket", .{reason});
                return false;
            },
            .stalled => {
                const idle_ms = nowMs() - idle_since_ms;
                setError(session, "SFTP shutdown stalled during {s} (idle {d}ms)", .{ reason, idle_ms });
                log.err("SFTP shutdown stalled during {s} idle={}ms", .{ reason, idle_ms });
                return false;
            },
        }
    }
}

fn closeSftpHandle(session: *NativeSshSession, handle: *c.LIBSSH2_SFTP_HANDLE, reason: []const u8) bool {
    var idle_since_ms = nowMs();
    while (true) {
        const rc = c.libssh2_sftp_close_handle(handle);
        if (rc == 0) return true;
        if (rc != c.LIBSSH2_ERROR_EAGAIN) {
            setLibssh2Error(session, reason, @intCast(rc));
            return false;
        }
        switch (awaitSftpProgress(session, &idle_since_ms)) {
            .retry => {},
            .no_socket => {
                setError(session, "{s} would block without an active socket", .{reason});
                return false;
            },
            .stalled => {
                const idle_ms = nowMs() - idle_since_ms;
                setError(session, "{s} stalled (idle {d}ms)", .{ reason, idle_ms });
                log.err("{s} stalled idle={}ms", .{ reason, idle_ms });
                return false;
            },
        }
    }
}

fn resetSftpAfterFailure(session: *NativeSshSession, reason: []const u8) void {
    if (session.sftp == null) return;
    if (session.upload_handle != null or session.download_handle != null) {
        log.err("Skipping SFTP reset after {s}: transfer active", .{reason});
        return;
    }
    log.err("Resetting SFTP subsystem after {s}", .{reason});
    if (session.sftp) |sftp| {
        if (shutdownSftp(session, sftp, reason)) {
            session.sftp = null;
        }
    }
}

fn sftpOpenDir(session: *NativeSshSession, sftp: *c.LIBSSH2_SFTP, path_z: [:0]u8) ?*c.LIBSSH2_SFTP_HANDLE {
    return sftpOpenRetry(session, sftp, "SFTP opendir", path_z, .sftp_status, c.libssh2_sftp_opendir, .{ sftp, path_z.ptr });
}

fn connectSocket(session: *NativeSshSession, host: [:0]const u8, port: u16) !c_int {
    var hints: c.struct_addrinfo = std.mem.zeroes(c.struct_addrinfo);
    hints.ai_family = c.AF_UNSPEC;
    hints.ai_socktype = c.SOCK_STREAM;

    var service_buf: [16]u8 = undefined;
    const service = try std.mem.printSentinel(&service_buf, "{d}", .{port}, 0);

    var addr_list: ?*c.struct_addrinfo = null;
    const rc = c.getaddrinfo(host.ptr, service.ptr, &hints, &addr_list);
    if (rc != 0) return error.AddressLookupFailed;
    defer if (addr_list != null) c.freeaddrinfo(addr_list);

    var cur = addr_list;
    while (cur) |info| : (cur = info.ai_next) {
        if (session.cancelled) return error.Cancelled;
        // CLOEXEC keeps the socket out of local shells, which would hold the session open.
        const fd = c.socket(info.ai_family, info.ai_socktype | c.SOCK_CLOEXEC, info.ai_protocol);
        if (fd < 0) continue;
        if (connectWithin(session, fd, info)) {
            disableNagle(fd);
            return fd;
        }
        closeSocket(fd);
    }
    return if (session.cancelled) error.Cancelled else error.ConnectFailed;
}

/// Connects `fd` without blocking, so a cancel or `tcp_connect_timeout_ms` can end the
/// attempt, then restores the socket's blocking mode.
fn connectWithin(session: *NativeSshSession, fd: c_int, info: *c.struct_addrinfo) bool {
    const flags = c.fcntl(fd, c.F_GETFL, @as(c_int, 0));
    if (flags < 0 or c.fcntl(fd, c.F_SETFL, flags | c.O_NONBLOCK) != 0) {
        return c.connect(fd, info.ai_addr, info.ai_addrlen) == 0;
    }
    defer _ = c.fcntl(fd, c.F_SETFL, flags);
    if (c.connect(fd, info.ai_addr, info.ai_addrlen) == 0) return true;
    if (c.__errno().* != c.EINPROGRESS) return false;

    const deadline_ms = nowMs() + tcp_connect_timeout_ms;
    while (true) {
        const left_ms = deadline_ms - nowMs();
        if (left_ms <= 0) return false;
        const polled = pollCancellable(session, fd, c.POLLOUT, @intCast(left_ms)) orelse return false;
        if (polled.rc < 0) {
            if (c.__errno().* == c.EINTR) continue;
            return false;
        }
        if (polled.rc == 0) return false;
        var so_error: c_int = 0;
        var so_len: c.socklen_t = @sizeOf(c_int);
        return c.getsockopt(fd, c.SOL_SOCKET, c.SO_ERROR, &so_error, &so_len) == 0 and so_error == 0;
    }
}

/// Sends each write at once, as OpenSSH does for interactive sessions. With Nagle's
/// algorithm on, a keystroke waits while the previous one is unacknowledged, so on a
/// slow link typed text arrives in bursts. A failure only costs that latency.
fn disableNagle(fd: c_int) void {
    const on: c_int = 1;
    if (c.setsockopt(fd, c.IPPROTO_TCP, c.TCP_NODELAY, &on, @sizeOf(c_int)) != 0) {
        logInfo("TCP_NODELAY not set errno={d}", .{c.__errno().*});
    }
}

// The algorithms offered to the server, most preferred first. libssh2's defaults also
// offer broken ones (DH group1, ssh-dss, RC4, 3DES, CAST, Blowfish, MD5, RIPEMD), which
// these drop. SHA-1 kex, hmac-sha1, AES-CBC, and ssh-rsa stay last so that old routers
// and NAS boxes still connect. libssh2 adds the ext-info and strict-kex markers itself.
const kex_prefs = "curve25519-sha256,curve25519-sha256@libssh.org," ++
    "ecdh-sha2-nistp256,ecdh-sha2-nistp384,ecdh-sha2-nistp521," ++
    "diffie-hellman-group-exchange-sha256,diffie-hellman-group16-sha512," ++
    "diffie-hellman-group18-sha512,diffie-hellman-group14-sha256," ++
    "diffie-hellman-group14-sha1,diffie-hellman-group-exchange-sha1";
// Each host key algorithm with its key type, as hostkeyAlgorithmName names it.
const hostkey_methods = [_]struct { name: []const u8, kind: []const u8 }{
    .{ .name = "ecdsa-sha2-nistp256", .kind = "ECDSA" },
    .{ .name = "ecdsa-sha2-nistp384", .kind = "ECDSA" },
    .{ .name = "ecdsa-sha2-nistp521", .kind = "ECDSA" },
    .{ .name = "ssh-ed25519", .kind = "ED25519" },
    .{ .name = "rsa-sha2-512", .kind = "RSA" },
    .{ .name = "rsa-sha2-256", .kind = "RSA" },
    .{ .name = "ssh-rsa", .kind = "RSA" },
};
const hostkey_prefs_max_len = len: {
    var total: usize = 0;
    for (hostkey_methods) |method| total += method.name.len + 1;
    break :len total;
};
const cipher_prefs = "chacha20-poly1305@openssh.com,aes256-gcm@openssh.com,aes128-gcm@openssh.com," ++
    "aes256-ctr,aes192-ctr,aes128-ctr,aes256-cbc,aes192-cbc,aes128-cbc";
const mac_prefs = "hmac-sha2-256-etm@openssh.com,hmac-sha2-512-etm@openssh.com," ++
    "hmac-sha2-256,hmac-sha2-512,hmac-sha1-etm@openssh.com,hmac-sha1";

/// The host key algorithms to offer, those of `preferred_types` first, as OpenSSH does
/// for the types in known_hosts. Without that, a server with several keys could show one
/// the user never verified, which the app reports as a changed key.
fn hostkeyPrefs(preferred_types: []const u8, buf: *[hostkey_prefs_max_len]u8) [:0]const u8 {
    var used: [hostkey_methods.len]bool = @splat(false);
    var len: usize = 0;
    var types = std.mem.tokenizeScalar(u8, preferred_types, ',');
    while (true) {
        // After the preferred types, one last pass adds every algorithm not yet listed.
        const kind = types.next();
        for (hostkey_methods, 0..) |method, i| {
            if (used[i]) continue;
            if (kind) |k| if (!std.mem.eql(u8, method.kind, k)) continue;
            used[i] = true;
            if (len > 0) {
                buf[len] = ',';
                len += 1;
            }
            @memcpy(buf[len..][0..method.name.len], method.name);
            len += method.name.len;
        }
        if (kind == null) break;
    }
    buf[len] = 0;
    return buf[0..len :0];
}

/// Sets the algorithms the handshake offers. Returns false, with the error set, when
/// libssh2 rejects a list.
fn applyMethodPrefs(session: *NativeSshSession, ssh_session: *c.LIBSSH2_SESSION, preferred_hostkey_types: []const u8) bool {
    var hostkey_buf: [hostkey_prefs_max_len]u8 = undefined;
    const prefs = [_]struct { method: c_int, list: [:0]const u8 }{
        .{ .method = c.LIBSSH2_METHOD_KEX, .list = kex_prefs },
        .{ .method = c.LIBSSH2_METHOD_HOSTKEY, .list = hostkeyPrefs(preferred_hostkey_types, &hostkey_buf) },
        .{ .method = c.LIBSSH2_METHOD_CRYPT_CS, .list = cipher_prefs },
        .{ .method = c.LIBSSH2_METHOD_CRYPT_SC, .list = cipher_prefs },
        .{ .method = c.LIBSSH2_METHOD_MAC_CS, .list = mac_prefs },
        .{ .method = c.LIBSSH2_METHOD_MAC_SC, .list = mac_prefs },
    };
    for (prefs) |pref| {
        const rc = c.libssh2_session_method_pref(ssh_session, pref.method, pref.list.ptr);
        if (rc != 0) {
            setLibssh2Error(session, "SSH algorithm setup failed", rc);
            return false;
        }
    }
    return true;
}

/// The UTF-8 form of `s`, owned by the caller. Null when `s` is null, on failure, or
/// when it holds a NUL, which would cut the string short once it reaches C.
fn jniDupString(env: *c.JNIEnv, s: c.jstring) ?[]u8 {
    return jni_util.dupString(env, allocator, s);
}

/// Overwrites a buffer that held a secret, then frees it.
fn freeSecret(buf: []u8) void {
    std.crypto.secureZero(u8, buf);
    allocator.free(buf);
}

fn freeSecretZ(buf: [:0]u8) void {
    std.crypto.secureZero(u8, buf);
    allocator.free(buf);
}

fn dupSentinel(bytes: []const u8) ?[:0]u8 {
    return jni_util.dupSentinel(allocator, bytes);
}

fn jniNewStringOrNull(env: *c.JNIEnv, bytes: []const u8) c.jstring {
    return jni_util.newStringOrNull(env, allocator, bytes);
}

fn hostkeyAlgorithmName(kind: c_int) []const u8 {
    return switch (kind) {
        c.LIBSSH2_HOSTKEY_TYPE_RSA => "RSA",
        c.LIBSSH2_HOSTKEY_TYPE_DSS => "DSA",
        c.LIBSSH2_HOSTKEY_TYPE_ECDSA_256 => "ECDSA",
        c.LIBSSH2_HOSTKEY_TYPE_ECDSA_384 => "ECDSA",
        c.LIBSSH2_HOSTKEY_TYPE_ECDSA_521 => "ECDSA",
        c.LIBSSH2_HOSTKEY_TYPE_ED25519 => "ED25519",
        else => "UNKNOWN",
    };
}

/// Writes what the channel takes without waiting, and returns how many bytes that was,
/// possibly 0. libssh2 keeps a packet it couldn't finish sending, so the caller must
/// retry with the bytes from where this left off.
fn writeChannel(session: *NativeSshSession, bytes: []const u8) c.jint {
    const channel = session.channel orelse {
        setError(session, "Shell not open", .{});
        return -1;
    };
    // The written count goes back as a jint.
    const len = @min(bytes.len, std.math.maxInt(c.jint));
    var total_written: usize = 0;
    while (total_written < len) {
        const chunk = bytes[total_written..len];
        const rc = c.libssh2_channel_write_ex(channel, 0, @ptrCast(chunk.ptr), @intCast(chunk.len));
        if (rc == c.LIBSSH2_ERROR_EAGAIN or rc == 0) break;
        if (rc < 0) {
            setLibssh2Error(session, "Write failed", @intCast(rc));
            return -1;
        }
        total_written += @intCast(rc);
    }
    return @intCast(total_written);
}

/// Reads stdout and stderr into the session's read buffer. The bytes stay valid until
/// the next read. While the output is paused it only processes the socket and returns
/// nothing, until the server ends the channel.
fn readChannel(session: *NativeSshSession, max_bytes: usize) ?[]const u8 {
    const channel = session.channel orelse {
        setError(session, "Shell not open", .{});
        return null;
    };
    if (session.output_paused) {
        const pumped = c.ssh2ext_channel_pump(channel);
        if (pumped < 0) {
            setLibssh2Error(session, "Read failed", pumped);
            return null;
        }
        if (output_pause.readMode(true, pumped == 1) == .pump) {
            if (failIfKeepaliveLost(session)) return null;
            return session.read_buffer[0..0];
        }
    }
    const cap = std.math.clamp(max_bytes, 1, max_read_bytes);
    if (session.read_buffer.len < cap) {
        const grown = allocator.alloc(u8, cap) catch {
            setError(session, "Out of memory", .{});
            return null;
        };
        allocator.free(session.read_buffer);
        session.read_buffer = grown;
    }
    const buf = session.read_buffer[0..cap];
    var total_read: usize = 0;
    // Read both stdout and stderr — exec channels may send
    // diagnostics on stderr, blocking EOF if we ignore it.
    const streams = [_]c_int{ 0, 1 };
    for (streams) |stream_id| {
        while (true) {
            if (total_read >= buf.len) break;
            const rc = c.libssh2_channel_read_ex(channel, stream_id, @ptrCast(buf.ptr + total_read), @intCast(buf.len - total_read));
            if (rc == c.LIBSSH2_ERROR_EAGAIN) break;
            if (rc == 0) {
                break;
            }
            if (rc < 0) {
                setLibssh2Error(session, "Read failed", @intCast(rc));
                return null;
            }
            total_read += @intCast(rc);
        }
    }
    if (total_read == 0 and failIfKeepaliveLost(session)) return null;
    return buf[0..total_read];
}

comptime {
    _ = c.libssh2_init;
}

export fn Java_io_github_andreacovelli_abyssh_service_ssh_NativeSshBridge_nativeCreateSession(env: *c.JNIEnv, thiz: c.jobject) callconv(.c) c.jlong {
    _ = env;
    _ = thiz;
    _ = c.libssh2_init(0);
    const session = allocator.create(NativeSshSession) catch return 0;
    session.* = .{};
    return jni_util.toHandle(session);
}

export fn Java_io_github_andreacovelli_abyssh_service_ssh_NativeSshBridge_nativeDestroySession(env: *c.JNIEnv, thiz: c.jobject, handle: c.jlong) callconv(.c) void {
    _ = env;
    _ = thiz;
    const session = sessionFromHandle(handle) orelse return;
    destroyNativeSshSession(session);
}

/// Sets the eventfd that cancels this session's connection when signalled, or -1 for none.
/// Kotlin keeps it open until the session is destroyed.
export fn Java_io_github_andreacovelli_abyssh_service_ssh_NativeSshBridge_nativeSetCancelFd(env: *c.JNIEnv, thiz: c.jobject, handle: c.jlong, fd: c.jint) callconv(.c) void {
    _ = env;
    _ = thiz;
    const session = sessionFromHandle(handle) orelse return;
    session.cancel_fd = if (fd >= 0) fd else -1;
    if (session.jump) |jump| jump.cancel_fd = session.cancel_fd;
}

/// What `nativeConnect` and `nativeConnectViaJump` connect to, copied from Kotlin.
const ConnectTarget = struct {
    host: [:0]u8,
    port: u16,
    preferred_hostkey_types: []u8,

    fn deinit(self: ConnectTarget) void {
        allocator.free(self.host);
        allocator.free(self.preferred_hostkey_types);
    }
};

/// Copies the connection's arguments and keeps the username in the session. Sets the
/// session's error and returns null when it fails.
fn beginConnect(session: *NativeSshSession, env: *c.JNIEnv, host: c.jstring, port: c.jint, username: c.jstring, preferred_hostkey_types: c.jstring) ?ConnectTarget {
    session.last_error.clearRetainingCapacity();
    clearHostKeyCopy(session);
    const host_slice = jniDupString(env, host) orelse {
        setError(session, "Missing host", .{});
        return null;
    };
    defer allocator.free(host_slice);
    const username_slice = jniDupString(env, username) orelse {
        setError(session, "Missing username", .{});
        return null;
    };
    if (session.username) |old| allocator.free(old);
    session.username = username_slice;
    const preferred_types = jniDupString(env, preferred_hostkey_types) orelse allocator.dupe(u8, "") catch {
        setError(session, "Host key type alloc failed", .{});
        return null;
    };
    const host_z = dupSentinel(host_slice) orelse {
        allocator.free(preferred_types);
        setError(session, "Host alloc failed", .{});
        return null;
    };
    return .{
        .host = host_z,
        .port = @intCast(std.math.clamp(port, 0, std.math.maxInt(u16))),
        .preferred_hostkey_types = preferred_types,
    };
}

/// Runs the SSH handshake over `fd`, which the session owns from here on, and copies the
/// server's host key. Sets the session's error and returns false when it fails.
fn handshake(session: *NativeSshSession, fd: c_int, preferred_types: []const u8) bool {
    session.socket_fd = fd;
    const ssh_session = c.libssh2_session_init_ex(null, null, null, session) orelse {
        setError(session, "libssh2_session_init_ex failed", .{});
        return false;
    };
    session.session = ssh_session;
    session.keepalive = .{};
    _ = c.libssh2_session_callback_set2(ssh_session, c.LIBSSH2_CALLBACK_RECV, @ptrCast(&recvHook));
    c.libssh2_session_set_blocking(ssh_session, 0);
    if (!applyMethodPrefs(session, ssh_session, preferred_types)) return false;
    logInfo("Starting SSH handshake...", .{});
    while (true) {
        const handshake_rc = c.libssh2_session_handshake(ssh_session, fd);
        if (handshake_rc == 0) break;
        if (handshake_rc != c.LIBSSH2_ERROR_EAGAIN) {
            log.err("SSH handshake failed rc={}", .{handshake_rc});
            setLibssh2Error(session, "SSH handshake failed", handshake_rc);
            return false;
        }
        if (!waitSocket(session, setup_wait_timeout_ms)) {
            log.err("SSH handshake timed out", .{});
            setError(session, "SSH handshake timed out", .{});
            return false;
        }
    }
    logInfo("SSH handshake completed", .{});

    var hostkey_len: usize = 0;
    const hostkey_ptr = c.libssh2_session_hostkey(ssh_session, &hostkey_len, &session.hostkey_type);
    if (hostkey_ptr == null or hostkey_len == 0) {
        setError(session, "Missing server host key", .{});
        return false;
    }
    session.hostkey_copy = allocator.dupe(u8, hostkey_ptr[0..hostkey_len]) catch {
        setError(session, "Host key copy alloc failed", .{});
        return false;
    };
    return true;
}

export fn Java_io_github_andreacovelli_abyssh_service_ssh_NativeSshBridge_nativeConnect(env: *c.JNIEnv, thiz: c.jobject, handle: c.jlong, host: c.jstring, port: c.jint, username: c.jstring, preferred_hostkey_types: c.jstring) callconv(.c) c.jboolean {
    _ = thiz;
    const session = sessionFromHandle(handle) orelse return c.JNI_FALSE;
    const target = beginConnect(session, env, host, port, username, preferred_hostkey_types) orelse return c.JNI_FALSE;
    defer target.deinit();
    logInfo("nativeConnect host={s} port={}", .{ target.host, target.port });

    const fd = connectSocket(session, target.host, target.port) catch {
        logInfo("Socket connect failed host={s} port={}", .{ target.host, target.port });
        setError(session, "Socket connect failed host={s} port={}", .{ target.host, target.port });
        return c.JNI_FALSE;
    };
    logInfo("Socket connected fd={}", .{fd});
    return toJBoolean(handshake(session, fd, target.preferred_hostkey_types));
}

/// Has the jump host connect to `target`, and returns the channel that carries the
/// connection. Sets the session's error and returns null when it fails.
fn openJumpChannel(session: *NativeSshSession, jump: *NativeSshSession, target: ConnectTarget) ?*c.LIBSSH2_CHANNEL {
    const jump_session = jump.session orelse {
        setError(session, "Jump host is not connected", .{});
        return null;
    };
    // The jump host's own TCP connect runs meanwhile, so allow it as long as ours.
    const deadline_ms = nowMs() + tcp_connect_timeout_ms;
    while (true) {
        // The last two say where the connection comes from, which servers only log.
        if (c.libssh2_channel_direct_tcpip_ex(jump_session, target.host.ptr, target.port, "127.0.0.1", 0)) |channel| return channel;
        const rc = c.libssh2_session_last_errno(jump_session);
        if (rc != c.LIBSSH2_ERROR_EAGAIN) {
            setLibssh2Error(jump, "Jump host could not connect", rc);
            setError(session, "{s} host={s} port={}", .{ jump.last_error.items, target.host, target.port });
            return null;
        }
        const left_ms = deadline_ms - nowMs();
        if (left_ms <= 0 or !waitSocket(jump, @intCast(left_ms))) {
            setError(session, "Jump host timed out connecting to host={s} port={}", .{ target.host, target.port });
            return null;
        }
    }
}

/// Starts the relay over `channel` and returns the socket for the session's own handshake.
/// Sets the session's error and returns null when it fails.
fn startJumpRelay(session: *NativeSshSession, jump: *NativeSshSession, channel: *c.LIBSSH2_CHANNEL) ?c_int {
    var fds: [2]c_int = undefined;
    // CLOEXEC keeps the pair out of local shells, which would hold the session open.
    if (c.socketpair(c.AF_UNIX, c.SOCK_STREAM | c.SOCK_CLOEXEC, 0, &fds) != 0) {
        setError(session, "Jump host relay failed: socketpair errno={}", .{c.__errno().*});
        return null;
    }
    setSocketNonBlocking(jump.socket_fd);
    setSocketNonBlocking(fds[1]);
    const jump_channel: JumpChannel = .{ .fd = jump.socket_fd, .session = jump.session.?, .channel = channel };
    session.relay = JumpRelay.start(allocator, jump_channel, fds[1]) catch |err| {
        setError(session, "Jump host relay failed: {s}", .{@errorName(err)});
        closeSocket(fds[0]);
        closeSocket(fds[1]);
        return null;
    };
    return fds[0];
}

/// Like `nativeConnect`, but over a connection that the jump host makes. `jump_handle` is a
/// session logged in to the jump host; this session owns it from here on, even when this
/// fails, and closes and destroys it with itself.
export fn Java_io_github_andreacovelli_abyssh_service_ssh_NativeSshBridge_nativeConnectViaJump(env: *c.JNIEnv, thiz: c.jobject, handle: c.jlong, jump_handle: c.jlong, host: c.jstring, port: c.jint, username: c.jstring, preferred_hostkey_types: c.jstring) callconv(.c) c.jboolean {
    _ = thiz;
    if (handle == jump_handle) return c.JNI_FALSE;
    const jump = sessionFromHandle(jump_handle) orelse return c.JNI_FALSE;
    const session = sessionFromHandle(handle) orelse {
        destroyNativeSshSession(jump);
        return c.JNI_FALSE;
    };
    // A session that connected before may still hold a socket and an earlier jump host.
    closeSessionResources(session);
    session.jump = jump;

    const target = beginConnect(session, env, host, port, username, preferred_hostkey_types) orelse return c.JNI_FALSE;
    defer target.deinit();
    const channel = openJumpChannel(session, jump, target) orelse return c.JNI_FALSE;
    const fd = startJumpRelay(session, jump, channel) orelse return c.JNI_FALSE;
    return toJBoolean(handshake(session, fd, target.preferred_hostkey_types));
}

export fn Java_io_github_andreacovelli_abyssh_service_ssh_NativeSshBridge_nativeAuthenticateNone(env: *c.JNIEnv, thiz: c.jobject, handle: c.jlong) callconv(.c) c.jboolean {
    _ = env;
    _ = thiz;
    const session = sessionFromHandle(handle) orelse return c.JNI_FALSE;
    const ssh_session = session.session orelse {
        setError(session, "Not connected", .{});
        return c.JNI_FALSE;
    };
    const username_slice = session.username orelse {
        setError(session, "Missing username", .{});
        return c.JNI_FALSE;
    };
    logInfo("nativeAuthenticateNone user={s}", .{username_slice});
    if (c.libssh2_userauth_authenticated(ssh_session) != 0) {
        logInfo("None auth already authenticated after handshake", .{});
        return c.JNI_TRUE;
    }

    const deadline_ms = nowMs() + setup_wait_timeout_ms;
    switch (queryAuthMethods(session, ssh_session, username_slice, deadline_ms, "None auth")) {
        .authenticated => {
            logInfo("None auth succeeded - session authenticated", .{});
            return c.JNI_TRUE;
        },
        .failed => return c.JNI_FALSE,
        .methods => |methods| {
            log.err("None auth rejected, server requires: {s}", .{methods});
            setError(session, "None auth rejected, server requires: {s}", .{methods});
            return c.JNI_FALSE;
        },
    }
}

export fn Java_io_github_andreacovelli_abyssh_service_ssh_NativeSshBridge_nativeGetLastError(env: *c.JNIEnv, thiz: c.jobject, handle: c.jlong) callconv(.c) c.jstring {
    _ = thiz;
    const session = sessionFromHandle(handle) orelse return null;
    return jniNewStringOrNull(env, session.last_error.items);
}

export fn Java_io_github_andreacovelli_abyssh_service_ssh_NativeSshBridge_nativeLastErrorIsSftpStatus(env: *c.JNIEnv, thiz: c.jobject, handle: c.jlong) callconv(.c) c.jboolean {
    _ = env;
    _ = thiz;
    const session = sessionFromHandle(handle) orelse return c.JNI_FALSE;
    return if (session.last_error_is_sftp_status) c.JNI_TRUE else c.JNI_FALSE;
}

export fn Java_io_github_andreacovelli_abyssh_service_ssh_NativeSshBridge_nativeGetHostKey(env: *c.JNIEnv, thiz: c.jobject, handle: c.jlong) callconv(.c) c.jbyteArray {
    _ = thiz;
    const session = sessionFromHandle(handle) orelse return null;
    const hostkey = session.hostkey_copy orelse return null;
    if (hostkey.len == 0) return null;
    return jni_util.newByteArray(env, hostkey);
}

/// The user the session connected as, or null before it connects.
export fn Java_io_github_andreacovelli_abyssh_service_ssh_NativeSshBridge_nativeGetUsername(env: *c.JNIEnv, thiz: c.jobject, handle: c.jlong) callconv(.c) c.jstring {
    _ = thiz;
    const session = sessionFromHandle(handle) orelse return null;
    return jniNewStringOrNull(env, session.username orelse return null);
}

export fn Java_io_github_andreacovelli_abyssh_service_ssh_NativeSshBridge_nativeGetHostKeyAlgorithm(env: *c.JNIEnv, thiz: c.jobject, handle: c.jlong) callconv(.c) c.jstring {
    _ = thiz;
    const session = sessionFromHandle(handle) orelse return null;
    return jniNewStringOrNull(env, hostkeyAlgorithmName(session.hostkey_type));
}

export fn Java_io_github_andreacovelli_abyssh_service_ssh_NativeSshBridge_nativeAuthenticatePassword(env: *c.JNIEnv, thiz: c.jobject, handle: c.jlong, password: c.jstring) callconv(.c) c.jboolean {
    _ = thiz;
    const session = sessionFromHandle(handle) orelse return c.JNI_FALSE;
    const ssh_session = session.session orelse {
        setError(session, "Not connected", .{});
        return c.JNI_FALSE;
    };
    const username_slice = session.username orelse {
        setError(session, "Missing username", .{});
        return c.JNI_FALSE;
    };
    const password_slice = jniDupString(env, password) orelse {
        setError(session, "Missing password", .{});
        return c.JNI_FALSE;
    };
    defer freeSecret(password_slice);
    logInfo("Password auth attempt start username_len={} password_len={}", .{ username_slice.len, password_slice.len });
    const deadline_ms = nowMs() + setup_wait_timeout_ms;
    const methods = switch (queryAuthMethods(session, ssh_session, username_slice, deadline_ms, "Password auth")) {
        .authenticated => return c.JNI_TRUE,
        .failed => return c.JNI_FALSE,
        .methods => |methods| methods,
    };
    // Servers that check passwords through PAM often offer only keyboard-interactive,
    // which asks for the password as a prompt.
    if (hasAuthMethod(methods, "password")) {
        return toJBoolean(authenticatePassword(session, ssh_session, username_slice, password_slice, deadline_ms));
    }
    if (hasAuthMethod(methods, "keyboard-interactive")) {
        return toJBoolean(authenticateKeyboardInteractive(session, ssh_session, username_slice, password_slice, deadline_ms));
    }
    // NativeSshService.kt matches "Keyboard-interactive auth failed" to explain that the
    // server may not accept passwords from this address.
    setError(session, "Keyboard-interactive auth failed: the server accepts only {s}", .{methods});
    return c.JNI_FALSE;
}

fn toJBoolean(value: bool) c.jboolean {
    return if (value) c.JNI_TRUE else c.JNI_FALSE;
}

fn hasAuthMethod(methods: []const u8, name: []const u8) bool {
    var it = std.mem.tokenizeScalar(u8, methods, ',');
    while (it.next()) |method| {
        if (std.mem.eql(u8, method, name)) return true;
    }
    return false;
}

fn authenticatePassword(session: *NativeSshSession, ssh_session: *c.LIBSSH2_SESSION, username: []const u8, password: []const u8, deadline_ms: i64) bool {
    while (true) {
        const rc = c.libssh2_userauth_password_ex(ssh_session, username.ptr, @intCast(username.len), password.ptr, @intCast(password.len), null);
        if (rc == 0) {
            logInfo("Password auth succeeded", .{});
            return true;
        }
        if (rc != c.LIBSSH2_ERROR_EAGAIN) {
            log.err("Password auth failed rc={}", .{rc});
            setLibssh2Error(session, "Password auth failed", rc);
            return false;
        }
        if (!awaitAuthSocket(session, deadline_ms, "Password auth")) return false;
    }
}

const KeyboardAuthContext = struct {
    password: []const u8,
    answered: bool = false,
    // The server asked for something other than one hidden answer, such as a 2FA code.
    unanswerable: bool = false,
};

/// Answers a keyboard-interactive round with the saved password, but only a round that
/// asks one hidden question, and only once, so a server that prompts again after a
/// wrong password isn't sent it repeatedly. Every other prompt gets an empty answer.
fn keyboardInteractiveCallback(
    name: [*c]const u8,
    name_len: c_int,
    instruction: [*c]const u8,
    instruction_len: c_int,
    num_prompts: c_int,
    prompts: [*c]const c.LIBSSH2_USERAUTH_KBDINT_PROMPT,
    responses: [*c]c.LIBSSH2_USERAUTH_KBDINT_RESPONSE,
    abstract: ?*?*anyopaque,
) callconv(.c) void {
    _ = name;
    _ = name_len;
    _ = instruction;
    _ = instruction_len;
    // An informational round with no prompts needs no answer.
    if (num_prompts <= 0) return;
    const session = sessionFromAbstract(abstract) orelse return;
    const ctx = session.keyboard_auth orelse return;
    if (num_prompts != 1 or prompts[0].echo != 0 or ctx.answered) {
        ctx.unanswerable = true;
        return;
    }
    // libssh2 frees each response with its default allocator, free().
    const text: [*]u8 = @ptrCast(std.c.malloc(@max(ctx.password.len, 1)) orelse return);
    @memcpy(text[0..ctx.password.len], ctx.password);
    responses[0].text = @ptrCast(text);
    responses[0].length = @intCast(ctx.password.len);
    ctx.answered = true;
}

fn authenticateKeyboardInteractive(session: *NativeSshSession, ssh_session: *c.LIBSSH2_SESSION, username: []const u8, password: []const u8, deadline_ms: i64) bool {
    var ctx: KeyboardAuthContext = .{ .password = password };
    session.keyboard_auth = &ctx;
    defer session.keyboard_auth = null;
    while (true) {
        const rc = c.libssh2_userauth_keyboard_interactive_ex(ssh_session, username.ptr, @intCast(username.len), keyboardInteractiveCallback);
        if (rc == 0) {
            logInfo("Keyboard-interactive auth succeeded", .{});
            return true;
        }
        if (rc != c.LIBSSH2_ERROR_EAGAIN) {
            log.err("Keyboard-interactive auth failed rc={}", .{rc});
            if (ctx.unanswerable) {
                setError(session, "Keyboard-interactive auth failed: the server asked for more than a password (rc={})", .{rc});
            } else {
                setLibssh2Error(session, "Keyboard-interactive auth failed", rc);
            }
            return false;
        }
        if (!awaitAuthSocket(session, deadline_ms, "Keyboard-interactive auth")) return false;
    }
}

export fn Java_io_github_andreacovelli_abyssh_service_ssh_NativeSshBridge_nativeAuthenticatePublicKeyMemory(env: *c.JNIEnv, thiz: c.jobject, handle: c.jlong, public_key_open_ssh: c.jstring, private_key_pem: c.jstring, passphrase: c.jstring) callconv(.c) c.jboolean {
    _ = thiz;
    const session = sessionFromHandle(handle) orelse return c.JNI_FALSE;
    const ssh_session = session.session orelse {
        setError(session, "Not connected", .{});
        return c.JNI_FALSE;
    };
    const username_slice = session.username orelse {
        setError(session, "Missing username", .{});
        return c.JNI_FALSE;
    };
    const private_key_slice = jniDupString(env, private_key_pem) orelse {
        setError(session, "Missing private key", .{});
        return c.JNI_FALSE;
    };
    defer freeSecret(private_key_slice);

    const public_key_slice = jniDupString(env, public_key_open_ssh);
    defer if (public_key_slice) |pk| allocator.free(pk);
    const trimmed_public = if (public_key_slice) |pk| std.mem.trim(u8, pk, " \t\r\n") else "";
    const compact_public: ?[]u8 = blk: {
        if (trimmed_public.len == 0) break :blk null;
        var it = std.mem.tokenizeAny(u8, trimmed_public, " \t\r\n");
        const t0 = it.next() orelse break :blk null;
        const t1 = it.next() orelse break :blk null;
        break :blk std.fmt.allocPrint(allocator, "{s} {s}", .{ t0, t1 }) catch null;
    };
    defer if (compact_public) |pk| allocator.free(pk);

    const passphrase_slice = jniDupString(env, passphrase);
    defer if (passphrase_slice) |ps| freeSecret(ps);
    const passphrase_z = if (passphrase_slice) |ps| dupSentinel(ps) else null;
    defer if (passphrase_z) |pz| freeSecretZ(pz);
    const passphrase_ptr: ?[*:0]const u8 = if (passphrase_z) |pz| pz.ptr else null;

    const deadline_ms = nowMs() + setup_wait_timeout_ms;
    switch (queryAuthMethods(session, ssh_session, username_slice, deadline_ms, "Public key memory auth")) {
        .authenticated => return c.JNI_TRUE,
        .failed => return c.JNI_FALSE,
        .methods => |methods| logInfo("Public key memory auth methods user={s} methods={s}", .{ username_slice, methods }),
    }

    logInfo(
        "Public key memory auth attempt user={s} publicLen={} privateLen={} passphraseLen={}",
        .{ username_slice, if (compact_public) |pk| pk.len else @as(usize, 0), private_key_slice.len, if (passphrase_slice) |ps| ps.len else @as(usize, 0) },
    );

    while (true) {
        const rc = c.libssh2_userauth_publickey_frommemory(
            ssh_session,
            username_slice.ptr,
            username_slice.len,
            if (compact_public) |pk| pk.ptr else null,
            if (compact_public) |pk| pk.len else 0,
            private_key_slice.ptr,
            private_key_slice.len,
            passphrase_ptr,
        );
        if (rc == 0) {
            logInfo("Public key memory auth succeeded user={s}", .{username_slice});
            return c.JNI_TRUE;
        }
        if (rc != c.LIBSSH2_ERROR_EAGAIN) {
            const last_errno = c.libssh2_session_last_errno(ssh_session);
            log.err("Public key memory auth failed rc={} last_errno={}", .{ rc, last_errno });
            // userauth_list() can leave an unrelated EAGAIN message behind. Show
            // libssh2's text only when it belongs to this attempt's return code.
            if (last_errno == rc) {
                setLibssh2Error(session, "Public key memory auth failed", rc);
            } else {
                setError(session, "Public key memory auth failed (rc={})", .{rc});
            }
            return c.JNI_FALSE;
        }
        if (!awaitAuthSocket(session, deadline_ms, "Public key memory auth")) return c.JNI_FALSE;
    }
}

/// Opens a session channel, non-blocking, waiting while libssh2 asks to retry. Sets the
/// session's error and returns null when it fails.
fn openSessionChannel(session: *NativeSshSession, ssh_session: *c.LIBSSH2_SESSION) ?*c.LIBSSH2_CHANNEL {
    while (true) {
        if (c.libssh2_channel_open_ex(ssh_session, "session", 7, c.LIBSSH2_CHANNEL_WINDOW_DEFAULT, c.LIBSSH2_CHANNEL_PACKET_DEFAULT, null, 0)) |channel| {
            c.libssh2_channel_set_blocking(channel, 0);
            return channel;
        }
        const open_rc = c.libssh2_session_last_errno(ssh_session);
        if (open_rc != c.LIBSSH2_ERROR_EAGAIN) {
            setLibssh2Error(session, "Channel open failed", open_rc);
            return null;
        }
        if (!waitSocket(session, setup_wait_timeout_ms)) {
            setError(session, "Channel open timed out", .{});
            return null;
        }
    }
}

/// Makes `channel` the one the session reads and writes, closing the one it replaces.
fn installChannel(session: *NativeSshSession, channel: *c.LIBSSH2_CHANNEL) void {
    if (session.channel) |old_ch| {
        freeChannel(session, old_ch, nowMs() + teardown_wait_ms);
    }
    session.channel = channel;
    session.resize_in_flight = false;
    session.output_paused = false;
}

/// Requests a PTY of the given size for `term`, then sets what Ghostty adds to the
/// environment. Sets the session's error and returns false when the PTY is refused.
fn requestPty(session: *NativeSshSession, channel: *c.LIBSSH2_CHANNEL, term: []const u8, cols: c.jint, rows: c.jint, width_px: c.jint, height_px: c.jint) bool {
    const term_len = std.math.cast(c_uint, term.len) orelse {
        setError(session, "TERM too long", .{});
        return false;
    };
    var term_buf = allocator.allocSentinel(u8, term.len, 0) catch {
        setError(session, "TERM alloc failed", .{});
        return false;
    };
    defer allocator.free(term_buf);
    @memcpy(term_buf[0..term.len], term);

    while (true) {
        const pty_rc = c.libssh2_channel_request_pty_ex(channel, term_buf.ptr, term_len, null, 0, cols, rows, width_px, height_px);
        if (pty_rc == 0) break;
        if (pty_rc != c.LIBSSH2_ERROR_EAGAIN) {
            setLibssh2Error(session, "PTY request failed", pty_rc);
            return false;
        }
        if (!waitSocket(session, setup_wait_timeout_ms)) {
            setError(session, "PTY request timed out", .{});
            return false;
        }
    }
    // PTY negotiation already conveys TERM. The others reach only servers whose AcceptEnv
    // lists them.
    trySetChannelEnv(session, channel, "COLORTERM", "truecolor");
    trySetChannelEnv(session, channel, "TERM_PROGRAM", "ghostty");
    trySetChannelEnv(session, channel, "TERM_PROGRAM_VERSION", "1");
    return true;
}

/// Starts the "shell" or "exec" `request` on `channel`, with `message` as the command.
/// Sets the session's error, prefixed by `what`, and returns false when it fails.
fn startProcess(session: *NativeSshSession, channel: *c.LIBSSH2_CHANNEL, comptime request: []const u8, message: ?[]const u8, comptime what: []const u8) bool {
    const message_len = std.math.cast(c_uint, if (message) |m| m.len else 0) orelse {
        setError(session, what ++ " start failed: command too long", .{});
        return false;
    };
    while (true) {
        const startup_rc = c.libssh2_channel_process_startup(channel, request.ptr, request.len, if (message) |m| m.ptr else null, message_len);
        if (startup_rc == 0) return true;
        if (startup_rc != c.LIBSSH2_ERROR_EAGAIN) {
            setLibssh2Error(session, what ++ " start failed", startup_rc);
            return false;
        }
        if (!waitSocket(session, setup_wait_timeout_ms)) {
            setError(session, what ++ " start timed out", .{});
            return false;
        }
    }
}

/// Leaves the socket, the session, and `channel` non-blocking for the read loop.
fn finishChannelSetup(session: *NativeSshSession, ssh_session: *c.LIBSSH2_SESSION, channel: *c.LIBSSH2_CHANNEL) void {
    setSocketNonBlocking(session.socket_fd);
    c.libssh2_session_set_blocking(ssh_session, 0);
    c.libssh2_channel_set_blocking(channel, 0);
}

export fn Java_io_github_andreacovelli_abyssh_service_ssh_NativeSshBridge_nativeOpenShell(env: *c.JNIEnv, thiz: c.jobject, handle: c.jlong, cols: c.jint, rows: c.jint, width_px: c.jint, height_px: c.jint, term: c.jstring) callconv(.c) c.jboolean {
    _ = thiz;
    const session = sessionFromHandle(handle) orelse return c.JNI_FALSE;
    const ssh_session = session.session orelse {
        setError(session, "Not connected", .{});
        return c.JNI_FALSE;
    };
    const term_slice = jniDupString(env, term) orelse allocator.dupe(u8, "xterm-ghostty") catch return c.JNI_FALSE;
    defer allocator.free(term_slice);
    const channel = openSessionChannel(session, ssh_session) orelse return c.JNI_FALSE;
    installChannel(session, channel);
    if (!requestPty(session, channel, term_slice, cols, rows, width_px, height_px)) return c.JNI_FALSE;
    if (!startProcess(session, channel, "shell", null, "Shell")) return c.JNI_FALSE;
    finishChannelSetup(session, ssh_session, channel);
    return c.JNI_TRUE;
}

export fn Java_io_github_andreacovelli_abyssh_service_ssh_NativeSshBridge_nativeOpenExec(env: *c.JNIEnv, thiz: c.jobject, handle: c.jlong, command: c.jstring) callconv(.c) c.jboolean {
    _ = thiz;
    const session = sessionFromHandle(handle) orelse return c.JNI_FALSE;
    const ssh_session = session.session orelse {
        setError(session, "Not connected", .{});
        return c.JNI_FALSE;
    };
    const command_slice = jniDupString(env, command) orelse {
        setError(session, "Missing exec command", .{});
        return c.JNI_FALSE;
    };
    defer allocator.free(command_slice);
    // Open a fresh session channel for the exec request. We do NOT request a
    // PTY here: a non-interactive command runs without a TTY, writes its output
    // to stdout, and closes the channel when it ends, which gives a real EOF
    // signal instead of relying on a deadline. The channel replaces the session's
    // only once the command has started.
    const channel = openSessionChannel(session, ssh_session) orelse return c.JNI_FALSE;
    if (!startProcess(session, channel, "exec", command_slice, "Exec")) {
        freeChannel(session, channel, nowMs() + teardown_wait_ms);
        return c.JNI_FALSE;
    }
    installChannel(session, channel);
    finishChannelSetup(session, ssh_session, channel);
    return c.JNI_TRUE;
}

export fn Java_io_github_andreacovelli_abyssh_service_ssh_NativeSshBridge_nativeOpenExecPty(env: *c.JNIEnv, thiz: c.jobject, handle: c.jlong, command: c.jstring, cols: c.jint, rows: c.jint, width_px: c.jint, height_px: c.jint, term: c.jstring) callconv(.c) c.jboolean {
    _ = thiz;
    const session = sessionFromHandle(handle) orelse return c.JNI_FALSE;
    const ssh_session = session.session orelse {
        setError(session, "Not connected", .{});
        return c.JNI_FALSE;
    };
    const command_slice = jniDupString(env, command) orelse {
        setError(session, "Missing exec command", .{});
        return c.JNI_FALSE;
    };
    defer allocator.free(command_slice);
    const term_slice = jniDupString(env, term) orelse {
        setError(session, "Missing TERM", .{});
        return c.JNI_FALSE;
    };
    defer allocator.free(term_slice);
    const channel = openSessionChannel(session, ssh_session) orelse return c.JNI_FALSE;
    installChannel(session, channel);
    if (!requestPty(session, channel, term_slice, cols, rows, width_px, height_px)) return c.JNI_FALSE;
    if (!startProcess(session, channel, "exec", command_slice, "Exec")) return c.JNI_FALSE;
    finishChannelSetup(session, ssh_session, channel);
    return c.JNI_TRUE;
}

export fn Java_io_github_andreacovelli_abyssh_service_ssh_NativeSshBridge_nativeChannelEof(env: *c.JNIEnv, thiz: c.jobject, handle: c.jlong) callconv(.c) c.jboolean {
    _ = env;
    _ = thiz;
    const session = sessionFromHandle(handle) orelse return c.JNI_TRUE;
    const channel = session.channel orelse return c.JNI_TRUE;
    // libssh2_channel_eof returns 1 when the remote sent EOF on the channel,
    // such as when an exec command ended. Returning EOF as "true" lets the
    // Kotlin read loops stop at once instead of waiting out a deadline.
    return if (c.libssh2_channel_eof(channel) == 1) c.JNI_TRUE else c.JNI_FALSE;
}

// The most output a side command hands back; the rest is read and dropped.
const side_command_max_output = 64 * 1024;

/// Waits for the socket until `deadline_ms`; false once it passes or the connection fails.
fn waitSocketUntil(session: *NativeSshSession, deadline_ms: i64) bool {
    const left_ms = deadline_ms - nowMs();
    if (left_ms <= 0) return false;
    return waitSocket(session, @intCast(@min(left_ms, std.math.maxInt(c_int))));
}

/// Runs `command` on a channel of its own beside the shell, without a PTY, and returns
/// its stdout once it ends; null, with the last error set, when it fails or takes past
/// `timeout_ms`. The shell's channel stays as it is: its output that arrives meanwhile
/// stays queued for its next read, which the read loop's wait sees.
export fn Java_io_github_andreacovelli_abyssh_service_ssh_NativeSshBridge_nativeRunSideCommand(env: *c.JNIEnv, thiz: c.jobject, handle: c.jlong, command: c.jstring, timeout_ms: c.jint) callconv(.c) c.jbyteArray {
    _ = thiz;
    const session = sessionFromHandle(handle) orelse return null;
    const ssh_session = session.session orelse {
        setError(session, "Not connected", .{});
        return null;
    };
    // libssh2 sends nothing new while a packet is half-sent: it fails the new one, and
    // a packet of ours left half-sent would then fail the shell's writes.
    const sending = (c.libssh2_session_block_directions(ssh_session) & c.LIBSSH2_SESSION_BLOCK_OUTBOUND) != 0;
    if (sending or session.resize_in_flight) {
        setError(session, "Side command skipped: the connection is busy sending", .{});
        return null;
    }
    const command_slice = jniDupString(env, command) orelse {
        setError(session, "Missing side command", .{});
        return null;
    };
    defer allocator.free(command_slice);
    const deadline_ms = nowMs() + std.math.clamp(timeout_ms, 1, 30_000);

    var channel: ?*c.LIBSSH2_CHANNEL = null;
    while (channel == null) {
        channel = c.libssh2_channel_open_ex(ssh_session, "session", 7, c.LIBSSH2_CHANNEL_WINDOW_DEFAULT, c.LIBSSH2_CHANNEL_PACKET_DEFAULT, null, 0);
        if (channel != null) break;
        const open_rc = c.libssh2_session_last_errno(ssh_session);
        if (open_rc != c.LIBSSH2_ERROR_EAGAIN) {
            setLibssh2Error(session, "Side channel open failed", open_rc);
            return null;
        }
        if (!waitSocketUntil(session, deadline_ms)) {
            setError(session, "Side channel open timed out", .{});
            return null;
        }
    }
    defer freeChannel(session, channel.?, nowMs() + teardown_wait_ms);
    c.libssh2_channel_set_blocking(channel.?, 0);

    while (true) {
        const startup_rc = c.libssh2_channel_process_startup(channel.?, "exec", 4, command_slice.ptr, @intCast(command_slice.len));
        if (startup_rc == 0) break;
        if (startup_rc != c.LIBSSH2_ERROR_EAGAIN) {
            setLibssh2Error(session, "Side command start failed", startup_rc);
            return null;
        }
        if (!waitSocketUntil(session, deadline_ms)) {
            setError(session, "Side command start timed out", .{});
            return null;
        }
    }

    var output: std.ArrayList(u8) = .empty;
    defer output.deinit(allocator);
    var buf: [4096]u8 = undefined;
    while (true) {
        var progressed = false;
        // stderr is read too, and dropped, so a command that writes to it can't stall.
        for ([_]c_int{ 0, 1 }) |stream_id| {
            while (true) {
                const rc = c.libssh2_channel_read_ex(channel.?, stream_id, @ptrCast(&buf), buf.len);
                if (rc == c.LIBSSH2_ERROR_EAGAIN or rc == 0) break;
                if (rc < 0) {
                    setLibssh2Error(session, "Side command read failed", @intCast(rc));
                    return null;
                }
                progressed = true;
                const bytes = buf[0..@intCast(rc)];
                if (stream_id == 0 and output.items.len < side_command_max_output) {
                    const room = side_command_max_output - output.items.len;
                    output.appendSlice(allocator, bytes[0..@min(bytes.len, room)]) catch {
                        setError(session, "Out of memory", .{});
                        return null;
                    };
                }
            }
        }
        if (c.libssh2_channel_eof(channel.?) != 0) break;
        if (progressed) continue;
        if (!waitSocketUntil(session, deadline_ms)) {
            setError(session, "Side command timed out", .{});
            return null;
        }
    }
    return jni_util.newByteArray(env, output.items);
}

/// Sends the PTY size: 1 once it is sent, 0 when the send buffer stays full and the
/// caller should try again later, -1 with the last error set when it fails.
export fn Java_io_github_andreacovelli_abyssh_service_ssh_NativeSshBridge_nativeResize(env: *c.JNIEnv, thiz: c.jobject, handle: c.jlong, cols: c.jint, rows: c.jint, width_px: c.jint, height_px: c.jint) callconv(.c) c.jint {
    _ = env;
    _ = thiz;
    const session = sessionFromHandle(handle) orelse return -1;
    const channel = session.channel orelse return -1;
    // The first pass finishes a held window-change, whatever size it carries.
    const passes: usize = if (session.resize_in_flight) 2 else 1;
    for (0..passes) |_| {
        while (true) {
            const rc = c.libssh2_channel_request_pty_size_ex(channel, cols, rows, width_px, height_px);
            if (rc == 0) {
                session.resize_in_flight = false;
                break;
            }
            if (rc != c.LIBSSH2_ERROR_EAGAIN) {
                session.resize_in_flight = false;
                setLibssh2Error(session, "PTY resize failed", rc);
                return -1;
            }
            session.resize_in_flight = true;
            switch (pollSocket(session, resize_wait_timeout_ms)) {
                .ready => {},
                // A busy connection is no reason to end the session.
                .timeout => return 0,
                .failed => {
                    setError(session, "PTY resize failed: connection lost", .{});
                    return -1;
                },
            }
        }
    }
    return 1;
}

/// Reads what stdout and stderr hold now, without waiting: an empty array when there is
/// nothing yet, null with the last error set when the read fails.
export fn Java_io_github_andreacovelli_abyssh_service_ssh_NativeSshBridge_nativeRead(env: *c.JNIEnv, thiz: c.jobject, handle: c.jlong, max_bytes: c.jint) callconv(.c) c.jbyteArray {
    _ = thiz;
    const session = sessionFromHandle(handle) orelse return null;
    const bytes = readChannel(session, @intCast(@max(max_bytes, 1))) orelse return null;
    return jni_util.newByteArray(env, bytes);
}

/// Waits up to `timeout_ms` for output, or for `wake_fd` to be signalled; returns one of
/// the `wake.wait_*` values. While libssh2 waits to send, a writable socket counts as
/// ready too, so the next read or write sends what it holds.
export fn Java_io_github_andreacovelli_abyssh_service_ssh_NativeSshBridge_nativeWaitReadable(env: *c.JNIEnv, thiz: c.jobject, handle: c.jlong, wake_fd: c.jint, timeout_ms: c.jint) callconv(.c) c.jint {
    _ = env;
    _ = thiz;
    const session = sessionFromHandle(handle) orelse return wake.wait_cannot;
    const ssh_session = session.session orelse return wake.wait_cannot;
    const channel = session.channel orelse return wake.wait_cannot;
    // libssh2 queues the server's reply to each keepalive and never takes it off. Nothing
    // here waits for a global request's reply, so drop them before they pile up.
    _ = c.ssh2ext_discard_global_replies(ssh_session);
    // A read can leave packets in libssh2's queue, such as stderr pulled in while
    // reading stdout, or data beyond what fit in the buffer; the socket won't show them.
    // Not libssh2_poll_channel_read: it fails on any queued packet under 5 bytes, as a
    // global request's reply is, and a failure here would end every wait at once.
    // A paused channel leaves its output queued, so only the end of the channel ends
    // its wait at once.
    var queued: c_ulong = 0;
    _ = c.libssh2_channel_window_read_ex(channel, &queued, null);
    const eof = c.libssh2_channel_eof(channel) != 0;
    const finished = c.ssh2ext_channel_remote_finished(channel) != 0;
    if (output_pause.waitReadyAtOnce(session.output_paused, queued, eof, finished)) return wake.wait_ready;
    const sending = (c.libssh2_session_block_directions(ssh_session) & c.LIBSSH2_SESSION_BLOCK_OUTBOUND) != 0 or session.resize_in_flight;
    const events: c_short = if (sending) c.POLLIN | c.POLLOUT else c.POLLIN;
    // The read that follows reports the lost connection.
    if (keepaliveLost(session)) return wake.wait_ready;
    return wake.wait(session.socket_fd, events, wake_fd, keepaliveWaitMs(session, ssh_session, timeout_ms));
}

/// Pauses or resumes the open channel's output. While paused, reads still process the
/// socket, so keepalives and the server's EOF and close are handled, but they leave the
/// output queued; once it fills the channel's receive window, about 2 MiB, the server
/// stops sending. Resuming makes the next read return the queued output, which widens
/// the window again. Returns false when no channel is open.
export fn Java_io_github_andreacovelli_abyssh_service_ssh_NativeSshBridge_nativeSetOutputPaused(env: *c.JNIEnv, thiz: c.jobject, handle: c.jlong, paused: c.jboolean) callconv(.c) c.jboolean {
    _ = env;
    _ = thiz;
    const session = sessionFromHandle(handle) orelse return c.JNI_FALSE;
    if (session.channel == null) return c.JNI_FALSE;
    session.output_paused = paused != c.JNI_FALSE;
    return c.JNI_TRUE;
}

/// Sends a keepalive every `interval_s` seconds, 0 for none, and fails reads once
/// `max_missed` intervals pass with nothing received, counted from now. An interval of
/// 1 becomes 2, the shortest libssh2 sends at. A running probe carries on.
export fn Java_io_github_andreacovelli_abyssh_service_ssh_NativeSshBridge_nativeSetKeepalive(env: *c.JNIEnv, thiz: c.jobject, handle: c.jlong, interval_s: c.jint, max_missed: c.jint) callconv(.c) void {
    _ = env;
    _ = thiz;
    const session = sessionFromHandle(handle) orelse return;
    const ssh_session = session.session orelse return;
    session.keepalive.setHost(interval_s, max_missed, time.monotonicMillis());
    applyKeepaliveInterval(session, ssh_session);
}

/// Starts a probe, in place of any that is running: sends a keepalive every
/// `interval_s` seconds, unless the host's come sooner, and fails reads once
/// `max_missed` of those intervals pass with nothing received, counted from now. The
/// host's own count carries on beside it, so reads fail when either runs out.
export fn Java_io_github_andreacovelli_abyssh_service_ssh_NativeSshBridge_nativeStartProbe(env: *c.JNIEnv, thiz: c.jobject, handle: c.jlong, interval_s: c.jint, max_missed: c.jint) callconv(.c) void {
    _ = env;
    _ = thiz;
    const session = sessionFromHandle(handle) orelse return;
    const ssh_session = session.session orelse return;
    session.keepalive.startProbe(interval_s, max_missed, time.monotonicMillis());
    applyKeepaliveInterval(session, ssh_session);
}

/// Ends the probe and returns to the host's keepalive interval, leaving its count as it is.
export fn Java_io_github_andreacovelli_abyssh_service_ssh_NativeSshBridge_nativeEndProbe(env: *c.JNIEnv, thiz: c.jobject, handle: c.jlong) callconv(.c) void {
    _ = env;
    _ = thiz;
    const session = sessionFromHandle(handle) orelse return;
    const ssh_session = session.session orelse return;
    session.keepalive.endProbe();
    applyKeepaliveInterval(session, ssh_session);
}

// The most one write copies out of the Java array at a time.
const write_chunk_bytes = 16 * 1024;

/// Writes `data[offset..offset+length]` as far as the channel takes it now, and returns
/// how many bytes that was, possibly 0, or -1 with the last error set.
export fn Java_io_github_andreacovelli_abyssh_service_ssh_NativeSshBridge_nativeWrite(env: *c.JNIEnv, thiz: c.jobject, handle: c.jlong, data: c.jbyteArray, offset: c.jint, length: c.jint) callconv(.c) c.jint {
    _ = thiz;
    const session = sessionFromHandle(handle) orelse return -1;
    if (data == null) {
        setError(session, "Missing write data", .{});
        return -1;
    }
    const array_len = env.*.*.GetArrayLength.?(env, data);
    if (offset < 0 or length < 0 or offset > array_len or length > array_len - offset) {
        setError(session, "Write range out of bounds", .{});
        return -1;
    }
    var chunk: [write_chunk_bytes]u8 = undefined;
    var total: c.jint = 0;
    while (total < length) {
        const n: c.jint = @min(length - total, write_chunk_bytes);
        env.*.*.GetByteArrayRegion.?(env, data, offset + total, n, @ptrCast(&chunk));
        const written = writeChannel(session, chunk[0..@intCast(n)]);
        if (written < 0) return -1;
        total += written;
        if (written < n) break;
    }
    return total;
}

export fn Java_io_github_andreacovelli_abyssh_service_ssh_NativeSshBridge_nativeClose(env: *c.JNIEnv, thiz: c.jobject, handle: c.jlong) callconv(.c) void {
    _ = env;
    _ = thiz;
    const session = sessionFromHandle(handle) orelse return;
    closeSessionResources(session);
}

export fn Java_io_github_andreacovelli_abyssh_service_ssh_NativeSshBridge_nativeSftpInit(env: *c.JNIEnv, thiz: c.jobject, handle: c.jlong) callconv(.c) c.jboolean {
    _ = env;
    _ = thiz;
    const session = sessionFromHandle(handle) orelse return c.JNI_FALSE;
    return if (ensureSftp(session) != null) c.JNI_TRUE else c.JNI_FALSE;
}

export fn Java_io_github_andreacovelli_abyssh_service_ssh_NativeSshBridge_nativeSftpListDirectory(env: *c.JNIEnv, thiz: c.jobject, handle: c.jlong, path: c.jstring) callconv(.c) c.jobjectArray {
    _ = thiz;
    const session = sessionFromHandle(handle) orelse return null;
    const sftp = ensureSftp(session) orelse return null;
    const path_bytes = jniDupString(env, path) orelse return null;
    defer allocator.free(path_bytes);
    const path_z = dupSentinel(path_bytes) orelse return null;
    defer allocator.free(path_z);

    const dir = sftpOpenDir(session, sftp, path_z) orelse {
        resetSftpAfterFailure(session, "opendir failure");
        return null;
    };

    var names: std.ArrayList([]u8) = .empty;
    defer {
        for (names.items) |n| allocator.free(n);
        names.deinit(allocator);
    }

    var entry_buf: [1024]u8 = undefined;
    var attrs: c.LIBSSH2_SFTP_ATTRIBUTES = undefined;
    const started_ms = nowMs();
    var idle_since_ms = started_ms;
    var eagain_count: u32 = 0;
    var read_failed = false;
    while (true) {
        const rc = c.libssh2_sftp_readdir_ex(dir, &entry_buf, @intCast(entry_buf.len), null, 0, &attrs);
        if (rc > 0) {
            const name = entry_buf[0..@intCast(rc)];
            if (std.mem.eql(u8, name, ".") or std.mem.eql(u8, name, "..")) continue;
            // A name is one path segment. The browser joins it onto the directory to
            // open or delete it, so a name with a slash could point anywhere.
            if (std.mem.indexOfAny(u8, name, "/\x00") != null) {
                logInfo("SFTP list skipped an entry whose name holds a slash or NUL", .{});
                continue;
            }
            const kind: []const u8 = blk: {
                const has_perms = (attrs.flags & c.LIBSSH2_SFTP_ATTR_PERMISSIONS) != 0;
                if (!has_perms) break :blk "other";
                const mode: c_ulong = attrs.permissions;
                const kind_bits: c_ulong = mode & 0o170000;
                if (kind_bits == 0o040000) break :blk "dir";
                if (kind_bits == 0o100000) break :blk "file";
                if (kind_bits == 0o120000) break :blk "link";
                break :blk "other";
            };
            const size: u64 = if ((attrs.flags & c.LIBSSH2_SFTP_ATTR_SIZE) != 0) @intCast(attrs.filesize) else 0;
            const mtime: u64 = if ((attrs.flags & c.LIBSSH2_SFTP_ATTR_ACMODTIME) != 0) @intCast(attrs.mtime) else 0;
            // The name goes last: it may hold tabs and newlines, and the reader splits
            // only the first three tabs.
            const line = std.fmt.allocPrint(allocator, "{s}\t{}\t{}\t{s}", .{ kind, size, mtime, name }) catch {
                setError(session, "SFTP list allocation failed after {} entries", .{names.items.len});
                read_failed = true;
                break;
            };
            const copy = line;
            names.append(allocator, copy) catch {
                allocator.free(copy);
                setError(session, "SFTP list allocation failed after {} entries", .{names.items.len});
                read_failed = true;
                break;
            };
            idle_since_ms = nowMs();
            continue;
        }
        if (rc == 0) break;
        if (rc == c.LIBSSH2_ERROR_EAGAIN) {
            eagain_count +%= 1;
            switch (awaitSftpProgress(session, &idle_since_ms)) {
                .retry => continue,
                .no_socket, .stalled => {
                    const now = nowMs();
                    setError(
                        session,
                        "SFTP readdir timed out for {s} after {d}ms (idle {d}ms, EAGAIN={d}, entries={d})",
                        .{ path_z, now - started_ms, now - idle_since_ms, eagain_count, names.items.len },
                    );
                    log.err(
                        "SFTP readdir timeout path={s} elapsed={}ms idle={}ms eagain={} entries={}",
                        .{ path_z, now - started_ms, now - idle_since_ms, eagain_count, names.items.len },
                    );
                    read_failed = true;
                    break;
                },
            }
        }
        setSftpError(session, sftp, "SFTP readdir failed", @intCast(rc));
        read_failed = true;
        break;
    }

    if (read_failed) {
        _ = closeSftpHandle(session, dir, "SFTP closedir after readdir failure");
        resetSftpAfterFailure(session, "readdir failure");
        return null;
    }

    if (!closeSftpHandle(session, dir, "SFTP closedir after list")) {
        resetSftpAfterFailure(session, "closedir failure");
        return null;
    }

    const string_class = env.*.*.FindClass.?(env, "java/lang/String") orelse return null;
    const result = env.*.*.NewObjectArray.?(env, @intCast(names.items.len), string_class, null) orelse return null;
    for (names.items, 0..) |name, idx| {
        const j_name = jniNewStringOrNull(env, name) orelse {
            setError(session, "SFTP list failed: cannot pass entry {d} to Java", .{idx});
            return null;
        };
        env.*.*.SetObjectArrayElement.?(env, result, @intCast(idx), j_name);
        // The array holds its own reference. Without this, a large directory fills
        // the JNI local reference table and aborts the app.
        env.*.*.DeleteLocalRef.?(env, j_name);
    }
    return result;
}

export fn Java_io_github_andreacovelli_abyssh_service_ssh_NativeSshBridge_nativeSftpRealpath(env: *c.JNIEnv, thiz: c.jobject, handle: c.jlong, path: c.jstring) callconv(.c) c.jstring {
    _ = thiz;
    const session = sessionFromHandle(handle) orelse return null;
    const sftp = ensureSftp(session) orelse return null;
    const path_bytes = jniDupString(env, path) orelse return null;
    defer allocator.free(path_bytes);
    const path_z = dupSentinel(path_bytes) orelse return null;
    defer allocator.free(path_z);

    var out_buf: [2048]u8 = undefined;
    const started_ms = nowMs();
    var idle_since_ms = started_ms;
    var eagain_count: u32 = 0;
    while (true) {
        const rc = c.libssh2_sftp_realpath(sftp, path_z.ptr, &out_buf, @as(c_int, @intCast(out_buf.len)));
        if (rc > 0) return jniNewStringOrNull(env, out_buf[0..@intCast(rc)]);
        const last_rc = c.libssh2_session_last_errno(session.session.?);
        if (last_rc != c.LIBSSH2_ERROR_EAGAIN) {
            setSftpError(session, sftp, "SFTP realpath failed", last_rc);
            return null;
        }

        eagain_count +%= 1;
        switch (awaitSftpProgress(session, &idle_since_ms)) {
            .retry => {},
            .no_socket, .stalled => {
                const now = nowMs();
                setError(
                    session,
                    "SFTP realpath timed out for {s} after {d}ms (idle {d}ms, EAGAIN={d})",
                    .{ path_z, now - started_ms, now - idle_since_ms, eagain_count },
                );
                log.err(
                    "SFTP realpath timeout path={s} elapsed={}ms idle={}ms eagain={}",
                    .{ path_z, now - started_ms, now - idle_since_ms, eagain_count },
                );
                resetSftpAfterFailure(session, "realpath timeout");
                return null;
            },
        }
    }
}

export fn Java_io_github_andreacovelli_abyssh_service_ssh_NativeSshBridge_nativeSftpOpenWrite(env: *c.JNIEnv, thiz: c.jobject, handle: c.jlong, path: c.jstring, mode: c.jint) callconv(.c) c.jboolean {
    _ = thiz;
    const session = sessionFromHandle(handle) orelse return c.JNI_FALSE;
    const sftp = ensureSftp(session) orelse return c.JNI_FALSE;
    const path_bytes = jniDupString(env, path) orelse return c.JNI_FALSE;
    defer allocator.free(path_bytes);
    const path_z = dupSentinel(path_bytes) orelse return c.JNI_FALSE;
    defer allocator.free(path_z);

    closeStaleUpload(session);

    // Uploads write a fresh temporary file, so refuse to open one that already exists.
    const flags: c_ulong = c.LIBSSH2_FXF_WRITE | c.LIBSSH2_FXF_CREAT | c.LIBSSH2_FXF_EXCL;
    const permissions: c_ulong = @as(c_ulong, @intCast(mode & 0o7777));
    const file = sftpOpenFile(session, sftp, path_z, flags, @intCast(permissions)) orelse return c.JNI_FALSE;
    session.upload_handle = file;
    // The server's umask can only narrow the mode given at open; set it exactly so a
    // replaced file keeps its permissions. When that fails the file stays narrower.
    var attrs = std.mem.zeroes(c.LIBSSH2_SFTP_ATTRIBUTES);
    attrs.flags = c.LIBSSH2_SFTP_ATTR_PERMISSIONS;
    attrs.permissions = permissions;
    const rc = sftpRetry(session, "SFTP setstat", c.libssh2_sftp_fstat_ex, .{ file, &attrs, 1 });
    if (rc != 0) logInfo("SFTP setstat on upload failed rc={}", .{rc});
    return c.JNI_TRUE;
}

fn closeStaleUpload(session: *NativeSshSession) void {
    const stale = session.upload_handle orelse return;
    session.upload_handle = null;
    if (!closeSftpHandle(session, stale, "SFTP close of a stale upload")) {
        log.err("Couldn't close a stale SFTP upload", .{});
    }
}

/// Opens the existing file `path` for writing from `offset`, to continue an upload.
export fn Java_io_github_andreacovelli_abyssh_service_ssh_NativeSshBridge_nativeSftpOpenWriteAt(env: *c.JNIEnv, thiz: c.jobject, handle: c.jlong, path: c.jstring, offset: c.jlong) callconv(.c) c.jboolean {
    _ = thiz;
    const session = sessionFromHandle(handle) orelse return c.JNI_FALSE;
    if (offset < 0) {
        setError(session, "SFTP open failed: negative offset", .{});
        return c.JNI_FALSE;
    }
    const sftp = ensureSftp(session) orelse return c.JNI_FALSE;
    const path_bytes = jniDupString(env, path) orelse return c.JNI_FALSE;
    defer allocator.free(path_bytes);
    const path_z = dupSentinel(path_bytes) orelse return c.JNI_FALSE;
    defer allocator.free(path_z);

    closeStaleUpload(session);
    const file = sftpOpenFile(session, sftp, path_z, c.LIBSSH2_FXF_WRITE, 0) orelse return c.JNI_FALSE;
    c.libssh2_sftp_seek64(file, @intCast(offset));
    session.upload_handle = file;
    return c.JNI_TRUE;
}

/// Opens `path` for reading from `offset`, for later calls to nativeSftpReadChunk.
export fn Java_io_github_andreacovelli_abyssh_service_ssh_NativeSshBridge_nativeSftpOpenRead(env: *c.JNIEnv, thiz: c.jobject, handle: c.jlong, path: c.jstring, offset: c.jlong) callconv(.c) c.jboolean {
    _ = thiz;
    const session = sessionFromHandle(handle) orelse return c.JNI_FALSE;
    if (offset < 0) {
        setError(session, "SFTP open failed: negative offset", .{});
        return c.JNI_FALSE;
    }
    const sftp = ensureSftp(session) orelse return c.JNI_FALSE;
    const path_bytes = jniDupString(env, path) orelse return c.JNI_FALSE;
    defer allocator.free(path_bytes);
    const path_z = dupSentinel(path_bytes) orelse return c.JNI_FALSE;
    defer allocator.free(path_z);

    if (session.download_handle) |stale| {
        session.download_handle = null;
        if (!closeSftpHandle(session, stale, "SFTP close of a stale download")) {
            log.err("Couldn't close a stale SFTP download", .{});
        }
    }
    const file = sftpOpenFile(session, sftp, path_z, c.LIBSSH2_FXF_READ, 0) orelse return c.JNI_FALSE;
    c.libssh2_sftp_seek64(file, @intCast(offset));
    session.download_handle = file;
    return c.JNI_TRUE;
}

/// The next bytes of the open download, up to `max_bytes` and sftp_max_read_chunk. An
/// empty array means the end of the file, and null means failure. Returns early rather
/// than wait with bytes in hand, so a slow server doesn't delay the progress shown.
export fn Java_io_github_andreacovelli_abyssh_service_ssh_NativeSshBridge_nativeSftpReadChunk(env: *c.JNIEnv, thiz: c.jobject, handle: c.jlong, max_bytes: c.jint) callconv(.c) c.jbyteArray {
    _ = thiz;
    const session = sessionFromHandle(handle) orelse return null;
    const file = session.download_handle orelse {
        setError(session, "SFTP read failed: no file is open", .{});
        return null;
    };
    if (max_bytes <= 0) {
        setError(session, "SFTP read failed: invalid length", .{});
        return null;
    }
    const buffer = allocator.alloc(u8, @min(@as(usize, @intCast(max_bytes)), sftp_max_read_chunk)) catch {
        setError(session, "SFTP read failed: out of memory", .{});
        return null;
    };
    defer allocator.free(buffer);

    var filled: usize = 0;
    const started_ms = nowMs();
    var idle_since_ms = started_ms;
    while (filled < buffer.len) {
        const rc = c.libssh2_sftp_read(file, buffer[filled..].ptr, buffer.len - filled);
        if (rc == 0) break;
        if (rc > 0) {
            filled += @intCast(rc);
            idle_since_ms = nowMs();
            continue;
        }
        if (rc != c.LIBSSH2_ERROR_EAGAIN) {
            setLibssh2Error(session, "SFTP read failed", @intCast(rc));
            return null;
        }
        if (filled > 0) break;
        switch (awaitSftpProgress(session, &idle_since_ms)) {
            .retry => {},
            .no_socket, .stalled => {
                setError(session, "SFTP read timed out after {d}ms", .{nowMs() - started_ms});
                return null;
            },
        }
    }
    return jni_util.newByteArray(env, buffer[0..filled]);
}

export fn Java_io_github_andreacovelli_abyssh_service_ssh_NativeSshBridge_nativeSftpCloseRead(env: *c.JNIEnv, thiz: c.jobject, handle: c.jlong) callconv(.c) c.jboolean {
    _ = thiz;
    _ = env;
    const session = sessionFromHandle(handle) orelse return c.JNI_FALSE;
    const file = session.download_handle orelse return c.JNI_TRUE;
    session.download_handle = null;
    return if (closeSftpHandle(session, file, "SFTP close failed")) c.JNI_TRUE else c.JNI_FALSE;
}

/// Creates the directory `path`, which must not exist yet.
export fn Java_io_github_andreacovelli_abyssh_service_ssh_NativeSshBridge_nativeSftpMakeDirectory(env: *c.JNIEnv, thiz: c.jobject, handle: c.jlong, path: c.jstring) callconv(.c) c.jboolean {
    _ = thiz;
    const session = sessionFromHandle(handle) orelse return c.JNI_FALSE;
    const sftp = ensureSftp(session) orelse return c.JNI_FALSE;
    const path_bytes = jniDupString(env, path) orelse return c.JNI_FALSE;
    defer allocator.free(path_bytes);
    if (path_bytes.len > std.math.maxInt(c_uint)) {
        setError(session, "SFTP mkdir failed: path too long", .{});
        return c.JNI_FALSE;
    }
    const rc = sftpRetry(session, "SFTP mkdir", c.libssh2_sftp_mkdir_ex, .{ sftp, path_bytes.ptr, @as(c_uint, @intCast(path_bytes.len)), @as(c_long, 0o755) });
    if (rc == 0) return c.JNI_TRUE;
    if (rc != c.LIBSSH2_ERROR_EAGAIN) setSftpError(session, sftp, "SFTP mkdir failed", rc);
    return c.JNI_FALSE;
}

/// Moves `from` to `to` without the overwrite flag: unlike nativeSftpRename, it doesn't
/// ask the server to replace a file that is already there.
export fn Java_io_github_andreacovelli_abyssh_service_ssh_NativeSshBridge_nativeSftpMove(env: *c.JNIEnv, thiz: c.jobject, handle: c.jlong, from: c.jstring, to: c.jstring) callconv(.c) c.jboolean {
    _ = thiz;
    const session = sessionFromHandle(handle) orelse return c.JNI_FALSE;
    const sftp = ensureSftp(session) orelse return c.JNI_FALSE;
    const from_bytes = jniDupString(env, from) orelse return c.JNI_FALSE;
    defer allocator.free(from_bytes);
    const to_bytes = jniDupString(env, to) orelse return c.JNI_FALSE;
    defer allocator.free(to_bytes);
    if (from_bytes.len > std.math.maxInt(c_uint) or to_bytes.len > std.math.maxInt(c_uint)) {
        setError(session, "SFTP move failed: path too long", .{});
        return c.JNI_FALSE;
    }
    const rc = sftpRetry(session, "SFTP move", c.libssh2_sftp_rename_ex, .{ sftp, from_bytes.ptr, @as(c_uint, @intCast(from_bytes.len)), to_bytes.ptr, @as(c_uint, @intCast(to_bytes.len)), @as(c_long, 0) });
    if (rc == 0) return c.JNI_TRUE;
    if (rc != c.LIBSSH2_ERROR_EAGAIN) setSftpError(session, sftp, "SFTP move failed", rc);
    return c.JNI_FALSE;
}

/// The size and modification time of `path` (following links), -1 for what the server
/// leaves out. An empty array when nothing is there, and null on any other failure.
export fn Java_io_github_andreacovelli_abyssh_service_ssh_NativeSshBridge_nativeSftpFileInfo(env: *c.JNIEnv, thiz: c.jobject, handle: c.jlong, path: c.jstring) callconv(.c) c.jlongArray {
    _ = thiz;
    const session = sessionFromHandle(handle) orelse return null;
    const sftp = ensureSftp(session) orelse return null;
    const path_bytes = jniDupString(env, path) orelse return null;
    defer allocator.free(path_bytes);
    const path_z = dupSentinel(path_bytes) orelse return null;
    defer allocator.free(path_z);
    var attrs = std.mem.zeroes(c.LIBSSH2_SFTP_ATTRIBUTES);
    const rc = sftpRetry(session, "SFTP stat", c.libssh2_sftp_stat_ex, .{ sftp, path_z.ptr, @as(c_uint, @intCast(path_z.len)), c.LIBSSH2_SFTP_STAT, &attrs });
    if (rc != 0) {
        if (rc == c.LIBSSH2_ERROR_EAGAIN) return null;
        if (rc == c.LIBSSH2_ERROR_SFTP_PROTOCOL) {
            const status = c.libssh2_sftp_last_error(sftp);
            if (status == c.LIBSSH2_FX_NO_SUCH_FILE or status == c.LIBSSH2_FX_NO_SUCH_PATH) {
                return env.*.*.NewLongArray.?(env, 0);
            }
        }
        setSftpError(session, sftp, "SFTP stat failed", rc);
        return null;
    }
    // A size is whatever the server claims, so it may not fit.
    const size: c.jlong = if (attrs.flags & c.LIBSSH2_SFTP_ATTR_SIZE != 0) std.math.cast(c.jlong, attrs.filesize) orelse -1 else -1;
    const modified: c.jlong = if (attrs.flags & c.LIBSSH2_SFTP_ATTR_ACMODTIME != 0) std.math.cast(c.jlong, attrs.mtime) orelse -1 else -1;
    const info = [_]c.jlong{ size, modified };
    const out = env.*.*.NewLongArray.?(env, info.len) orelse return null;
    env.*.*.SetLongArrayRegion.?(env, out, 0, info.len, &info);
    return out;
}

/// Sets the permission bits of `path` to `mode`.
export fn Java_io_github_andreacovelli_abyssh_service_ssh_NativeSshBridge_nativeSftpSetMode(env: *c.JNIEnv, thiz: c.jobject, handle: c.jlong, path: c.jstring, mode: c.jint) callconv(.c) c.jboolean {
    _ = thiz;
    const session = sessionFromHandle(handle) orelse return c.JNI_FALSE;
    const sftp = ensureSftp(session) orelse return c.JNI_FALSE;
    const path_bytes = jniDupString(env, path) orelse return c.JNI_FALSE;
    defer allocator.free(path_bytes);
    const path_len = std.math.cast(c_uint, path_bytes.len) orelse {
        setError(session, "SFTP chmod failed: path too long", .{});
        return c.JNI_FALSE;
    };
    var attrs = std.mem.zeroes(c.LIBSSH2_SFTP_ATTRIBUTES);
    attrs.flags = c.LIBSSH2_SFTP_ATTR_PERMISSIONS;
    attrs.permissions = @as(c_ulong, @as(u32, @bitCast(mode)) & 0o7777);
    const rc = sftpRetry(session, "SFTP chmod", c.libssh2_sftp_stat_ex, .{ sftp, path_bytes.ptr, path_len, c.LIBSSH2_SFTP_SETSTAT, &attrs });
    if (rc == 0) return c.JNI_TRUE;
    if (rc != c.LIBSSH2_ERROR_EAGAIN) setSftpError(session, sftp, "SFTP chmod failed", rc);
    return c.JNI_FALSE;
}

/// The mode of `path` (following links), 0 when the server leaves it out, -1 when
/// nothing is there, and -2 on any other failure.
export fn Java_io_github_andreacovelli_abyssh_service_ssh_NativeSshBridge_nativeSftpStat(env: *c.JNIEnv, thiz: c.jobject, handle: c.jlong, path: c.jstring) callconv(.c) c.jint {
    _ = thiz;
    const session = sessionFromHandle(handle) orelse return -2;
    const sftp = ensureSftp(session) orelse return -2;
    const path_bytes = jniDupString(env, path) orelse return -2;
    defer allocator.free(path_bytes);
    const path_z = dupSentinel(path_bytes) orelse return -2;
    defer allocator.free(path_z);
    var attrs = std.mem.zeroes(c.LIBSSH2_SFTP_ATTRIBUTES);
    const rc = sftpRetry(session, "SFTP stat", c.libssh2_sftp_stat_ex, .{ sftp, path_z.ptr, @as(c_uint, @intCast(path_z.len)), c.LIBSSH2_SFTP_STAT, &attrs });
    if (rc == 0) {
        if (attrs.flags & c.LIBSSH2_SFTP_ATTR_PERMISSIONS == 0) return 0;
        return @intCast(attrs.permissions & 0o177777);
    }
    if (rc == c.LIBSSH2_ERROR_EAGAIN) return -2;
    if (rc == c.LIBSSH2_ERROR_SFTP_PROTOCOL) {
        const status = c.libssh2_sftp_last_error(sftp);
        if (status == c.LIBSSH2_FX_NO_SUCH_FILE or status == c.LIBSSH2_FX_NO_SUCH_PATH) return -1;
    }
    setSftpError(session, sftp, "SFTP stat failed", rc);
    return -2;
}

/// Moves `from` onto `to`, replacing any file there.
export fn Java_io_github_andreacovelli_abyssh_service_ssh_NativeSshBridge_nativeSftpRename(env: *c.JNIEnv, thiz: c.jobject, handle: c.jlong, from: c.jstring, to: c.jstring) callconv(.c) c.jboolean {
    _ = thiz;
    const session = sessionFromHandle(handle) orelse return c.JNI_FALSE;
    const sftp = ensureSftp(session) orelse return c.JNI_FALSE;
    const from_bytes = jniDupString(env, from) orelse return c.JNI_FALSE;
    defer allocator.free(from_bytes);
    const to_bytes = jniDupString(env, to) orelse return c.JNI_FALSE;
    defer allocator.free(to_bytes);
    if (from_bytes.len > std.math.maxInt(c_uint) or to_bytes.len > std.math.maxInt(c_uint)) {
        setError(session, "SFTP rename failed: path too long", .{});
        return c.JNI_FALSE;
    }
    const from_len: c_uint = @intCast(from_bytes.len);
    const to_len: c_uint = @intCast(to_bytes.len);

    // posix-rename@openssh.com replaces the target in one step. libssh2 returns
    // LIBSSH2_FX_OP_UNSUPPORTED itself when the server doesn't offer it.
    var rc = sftpRetry(session, "SFTP rename", c.libssh2_sftp_posix_rename_ex, .{ sftp, from_bytes.ptr, from_bytes.len, to_bytes.ptr, to_bytes.len });
    if (rc == 0) return c.JNI_TRUE;
    if (rc == c.LIBSSH2_ERROR_EAGAIN) return c.JNI_FALSE;
    if (rc != c.LIBSSH2_FX_OP_UNSUPPORTED) {
        setSftpError(session, sftp, "SFTP rename failed", rc);
        return c.JNI_FALSE;
    }

    const rename_flags: c_long = c.LIBSSH2_SFTP_RENAME_OVERWRITE | c.LIBSSH2_SFTP_RENAME_ATOMIC | c.LIBSSH2_SFTP_RENAME_NATIVE;
    rc = sftpRetry(session, "SFTP rename", c.libssh2_sftp_rename_ex, .{ sftp, from_bytes.ptr, from_len, to_bytes.ptr, to_len, rename_flags });
    if (rc == 0) return c.JNI_TRUE;
    if (rc == c.LIBSSH2_ERROR_EAGAIN) return c.JNI_FALSE;
    const status = c.libssh2_sftp_last_error(sftp);
    const target_exists = rc == c.LIBSSH2_ERROR_SFTP_PROTOCOL and
        (status == c.LIBSSH2_FX_FAILURE or status == c.LIBSSH2_FX_FILE_ALREADY_EXISTS);
    // Recorded now, because this is the failure to report unless a file is in the way.
    setSftpError(session, sftp, "SFTP rename failed", rc);
    if (!target_exists) return c.JNI_FALSE;
    // A generic failure may not mean a file is in the way. Only a file is moved aside: a
    // directory, or a target whose type can't be checked, keeps the rename's failure.
    var target = std.mem.zeroes(c.LIBSSH2_SFTP_ATTRIBUTES);
    rc = sftpRetry(session, "SFTP rename", c.libssh2_sftp_stat_ex, .{ sftp, to_bytes.ptr, to_len, c.LIBSSH2_SFTP_LSTAT, &target });
    if (rc != 0 or target.flags & c.LIBSSH2_SFTP_ATTR_PERMISSIONS == 0 or
        target.permissions & c.LIBSSH2_SFTP_S_IFMT == c.LIBSSH2_SFTP_S_IFDIR)
    {
        return c.JNI_FALSE;
    }
    // SFTP v3 servers refuse to rename over an existing file and ignore the overwrite
    // flag. Move the old file aside to a hidden name first rather than delete it, so a
    // failure or a dropped connection before the new file is in place leaves it on the
    // server.
    var nonce: u64 = undefined;
    std.c.arc4random_buf(std.mem.asBytes(&nonce), @sizeOf(u64));
    const aside = sftp_paths.asideName(allocator, to_bytes, nonce) catch {
        setError(session, "SFTP rename failed: out of memory", .{});
        return c.JNI_FALSE;
    };
    defer allocator.free(aside);
    const aside_len = std.math.cast(c_uint, aside.len) orelse {
        setError(session, "SFTP rename failed: path too long", .{});
        return c.JNI_FALSE;
    };
    rc = sftpRetry(session, "SFTP rename", c.libssh2_sftp_rename_ex, .{ sftp, to_bytes.ptr, to_len, aside.ptr, aside_len, @as(c_long, 0) });
    if (rc != 0) {
        if (rc != c.LIBSSH2_ERROR_EAGAIN) setSftpError(session, sftp, "SFTP rename failed: cannot move the old file aside", rc);
        return c.JNI_FALSE;
    }
    rc = sftpRetry(session, "SFTP rename", c.libssh2_sftp_rename_ex, .{ sftp, from_bytes.ptr, from_len, to_bytes.ptr, to_len, @as(c_long, 0) });
    if (rc != 0) {
        // Record why it failed before putting the old file back changes the SFTP status.
        if (rc != c.LIBSSH2_ERROR_EAGAIN) setSftpError(session, sftp, "SFTP rename failed", rc);
        const restored = sftpRetry(session, "SFTP rename", c.libssh2_sftp_rename_ex, .{ sftp, aside.ptr, aside_len, to_bytes.ptr, to_len, @as(c_long, 0) });
        // Say where the old file is, so it can be recovered by hand.
        if (restored != 0) session.last_error.print(allocator, "; the original file is now at {s}", .{aside}) catch {};
        return c.JNI_FALSE;
    }
    // The new file is in place; a hidden copy of the old one left behind does no harm.
    _ = sftpRetry(session, "SFTP rename", c.libssh2_sftp_unlink_ex, .{ sftp, aside.ptr, aside_len });
    return c.JNI_TRUE;
}

export fn Java_io_github_andreacovelli_abyssh_service_ssh_NativeSshBridge_nativeSftpWriteChunk(env: *c.JNIEnv, thiz: c.jobject, handle: c.jlong, data: c.jbyteArray) callconv(.c) c.jint {
    _ = thiz;
    const session = sessionFromHandle(handle) orelse return -1;
    const sftp_handle = session.upload_handle orelse return -1;

    const data_len = env.*.*.GetArrayLength.?(env, data);
    if (data_len == 0) return 0;
    const data_ptr = env.*.*.GetByteArrayElements.?(env, data, null) orelse return -1;
    defer env.*.*.ReleaseByteArrayElements.?(env, data, data_ptr, c.JNI_ABORT);
    const ptr: [*]const u8 = @ptrCast(data_ptr);
    var written: usize = 0;
    const started_ms = nowMs();
    var idle_since_ms = started_ms;
    var eagain_count: u64 = 0;
    while (written < @as(usize, @intCast(data_len))) {
        const remaining: usize = @as(usize, @intCast(data_len)) - written;
        const chunk_size: usize = @min(remaining, 32768);
        const rc = c.libssh2_sftp_write(sftp_handle, ptr + written, chunk_size);
        if (rc == c.LIBSSH2_ERROR_EAGAIN or rc == 0) {
            eagain_count +%= 1;
            switch (awaitSftpProgress(session, &idle_since_ms)) {
                .retry => {},
                .no_socket, .stalled => {
                    const now = nowMs();
                    setError(
                        session,
                        "SFTP write timed out after {d}ms (idle {d}ms, EAGAIN={d})",
                        .{ now - started_ms, now - idle_since_ms, eagain_count },
                    );
                    log.err(
                        "SFTP write timeout elapsed={}ms idle={}ms eagain={}",
                        .{ now - started_ms, now - idle_since_ms, eagain_count },
                    );
                    return -1;
                },
            }
            continue;
        }
        if (rc < 0) {
            setLibssh2Error(session, "SFTP write failed", @intCast(rc));
            return -1;
        }
        written += @intCast(rc);
        idle_since_ms = nowMs();
    }

    return @intCast(written);
}

export fn Java_io_github_andreacovelli_abyssh_service_ssh_NativeSshBridge_nativeSftpCloseWrite(env: *c.JNIEnv, thiz: c.jobject, handle: c.jlong) callconv(.c) c.jboolean {
    _ = thiz;
    _ = env;
    const session = sessionFromHandle(handle) orelse return c.JNI_FALSE;
    const sftp_handle = session.upload_handle orelse return c.JNI_FALSE;
    session.upload_handle = null;
    const rc = sftpRetry(session, "SFTP close", c.libssh2_sftp_close_handle, .{sftp_handle});
    if (rc == 0) return c.JNI_TRUE;
    if (rc != c.LIBSSH2_ERROR_EAGAIN) setLibssh2Error(session, "SFTP close failed", @intCast(rc));
    return c.JNI_FALSE;
}

export fn Java_io_github_andreacovelli_abyssh_service_ssh_NativeSshBridge_nativeSftpDeleteFile(env: *c.JNIEnv, thiz: c.jobject, handle: c.jlong, path: c.jstring) callconv(.c) c.jboolean {
    _ = thiz;
    const session = sessionFromHandle(handle) orelse return c.JNI_FALSE;
    const sftp = ensureSftp(session) orelse return c.JNI_FALSE;
    const path_bytes = jniDupString(env, path) orelse return c.JNI_FALSE;
    defer allocator.free(path_bytes);
    if (path_bytes.len > std.math.maxInt(c_uint)) {
        setError(session, "SFTP delete file failed: path too long", .{});
        return c.JNI_FALSE;
    }
    const rc = sftpRetry(session, "SFTP delete file", c.libssh2_sftp_unlink_ex, .{ sftp, path_bytes.ptr, @as(c_uint, @intCast(path_bytes.len)) });
    if (rc == 0) return c.JNI_TRUE;
    if (rc != c.LIBSSH2_ERROR_EAGAIN) setLibssh2Error(session, "SFTP delete file failed", @intCast(rc));
    return c.JNI_FALSE;
}

export fn Java_io_github_andreacovelli_abyssh_service_ssh_NativeSshBridge_nativeSftpDeleteDirectory(env: *c.JNIEnv, thiz: c.jobject, handle: c.jlong, path: c.jstring) callconv(.c) c.jboolean {
    _ = thiz;
    const session = sessionFromHandle(handle) orelse return c.JNI_FALSE;
    const sftp = ensureSftp(session) orelse return c.JNI_FALSE;
    const path_bytes = jniDupString(env, path) orelse return c.JNI_FALSE;
    defer allocator.free(path_bytes);
    if (path_bytes.len > std.math.maxInt(c_uint)) {
        setError(session, "SFTP delete directory failed: path too long", .{});
        return c.JNI_FALSE;
    }
    const rc = sftpRetry(session, "SFTP delete directory", c.libssh2_sftp_rmdir_ex, .{ sftp, path_bytes.ptr, @as(c_uint, @intCast(path_bytes.len)) });
    if (rc == 0) return c.JNI_TRUE;
    if (rc != c.LIBSSH2_ERROR_EAGAIN) setLibssh2Error(session, "SFTP delete directory failed", @intCast(rc));
    return c.JNI_FALSE;
}

/// Repeats an SFTP call while it returns EAGAIN. When the peer stops making progress it
/// records "`what` timed out" and returns EAGAIN.
fn sftpRetry(session: *NativeSshSession, what: []const u8, call: anytype, args: anytype) c_int {
    const started_ms = nowMs();
    var idle_since_ms = started_ms;
    while (true) {
        const rc: c_int = @call(.auto, call, args);
        if (rc != c.LIBSSH2_ERROR_EAGAIN) return rc;
        switch (awaitSftpProgress(session, &idle_since_ms)) {
            .retry => {},
            .no_socket, .stalled => {
                setError(session, "{s} timed out after {d}ms", .{ what, nowMs() - started_ms });
                return c.LIBSSH2_ERROR_EAGAIN;
            },
        }
    }
}

const SftpOpenErrorKind = enum { sftp_status, libssh2 };

fn sftpOpenRetry(
    session: *NativeSshSession,
    sftp: *c.LIBSSH2_SFTP,
    comptime op: []const u8,
    path_z: [:0]const u8,
    error_kind: SftpOpenErrorKind,
    call: anytype,
    args: anytype,
) ?*c.LIBSSH2_SFTP_HANDLE {
    const started_ms = nowMs();
    var idle_since_ms = started_ms;
    var eagain_count: u64 = 0;
    while (true) {
        const file_handle = @call(.auto, call, args);
        if (file_handle != null) return file_handle;
        const rc = c.libssh2_session_last_errno(session.session.?);
        if (rc != c.LIBSSH2_ERROR_EAGAIN) {
            switch (error_kind) {
                .sftp_status => setSftpError(session, sftp, op ++ " failed", rc),
                .libssh2 => setLibssh2Error(session, op ++ " failed", rc),
            }
            return null;
        }
        eagain_count +%= 1;
        switch (awaitSftpProgress(session, &idle_since_ms)) {
            .retry => {},
            .no_socket, .stalled => {
                const now = nowMs();
                setError(
                    session,
                    op ++ " timed out for {s} after {d}ms (idle {d}ms, EAGAIN={d})",
                    .{ path_z, now - started_ms, now - idle_since_ms, eagain_count },
                );
                log.err(
                    op ++ " timeout path={s} elapsed={}ms idle={}ms eagain={}",
                    .{ path_z, now - started_ms, now - idle_since_ms, eagain_count },
                );
                return null;
            },
        }
    }
}

fn sftpOpenFile(session: *NativeSshSession, sftp: *c.LIBSSH2_SFTP, path_z: [:0]u8, flags: c_ulong, mode: c_long) ?*c.LIBSSH2_SFTP_HANDLE {
    return sftpOpenRetry(session, sftp, "SFTP open", path_z, .libssh2, c.libssh2_sftp_open, .{ sftp, path_z.ptr, flags, mode });
}

// ---------------------------------------------------------------------------
// Ed25519 key generation in OpenSSH format (openssh-key-v1)
// ---------------------------------------------------------------------------

const Ed25519 = std.crypto.sign.Ed25519;
const Aes256 = std.crypto.core.aes.Aes256;
const bcrypt = std.crypto.pwhash.bcrypt;

const openssh_auth_magic = "openssh-key-v1\x00";
const openssh_kdf_rounds: u32 = 16;
const openssh_salt_len = 16;
const openssh_pem_begin = "-----BEGIN OPENSSH PRIVATE KEY-----";
const openssh_pem_end = "-----END OPENSSH PRIVATE KEY-----";
// AES-256-CTR block size
const aes_block_len = 16;

/// Append a uint32 big-endian to an ArrayList.
fn sshPutU32(list: *std.ArrayList(u8), value: u32) !void {
    const bytes: [4]u8 = @bitCast(std.mem.nativeToBig(u32, value));
    try list.appendSlice(allocator, &bytes);
}

/// Append a length-prefixed SSH string to an ArrayList.
fn sshPutString(list: *std.ArrayList(u8), data: []const u8) !void {
    try sshPutU32(list, @intCast(data.len));
    try list.appendSlice(allocator, data);
}

fn sshGetU32(data: []const u8, pos: *usize) !u32 {
    // Subtract rather than add: pos + 4 can wrap a 32-bit usize.
    if (pos.* > data.len or data.len - pos.* < 4) return error.Truncated;
    const value = std.mem.readInt(u32, data[pos.*..][0..4], .big);
    pos.* += 4;
    return value;
}

fn sshGetString(data: []const u8, pos: *usize) ![]const u8 {
    const len = try sshGetU32(data, pos);
    if (len > data.len - pos.*) return error.Truncated;
    const s = data[pos.*..][0..len];
    pos.* += len;
    return s;
}

/// Build the public key blob: string "ssh-ed25519" + string <32-byte pubkey>
fn buildPublicKeyBlob(pub_key: [32]u8) ![]u8 {
    var blob: std.ArrayList(u8) = .empty;
    errdefer blob.deinit(allocator);
    try sshPutString(&blob, "ssh-ed25519");
    try sshPutString(&blob, &pub_key);
    return blob.toOwnedSlice(allocator);
}

/// Build the unencrypted private section of the OpenSSH key.
/// Appends the plaintext private section to `section`. The caller reserves enough
/// capacity for it, so the list never reallocates and leaves a copy behind, and wipes
/// it after use.
fn buildPrivateSection(
    section: *std.ArrayList(u8),
    seed: [32]u8,
    pub_key: [32]u8,
    comment: []const u8,
    check: u32,
) !void {
    // Two identical check integers
    try sshPutU32(section, check);
    try sshPutU32(section, check);

    // keytype
    try sshPutString(section, "ssh-ed25519");
    // public key (32 bytes, length-prefixed)
    try sshPutString(section, &pub_key);
    // private key: 64 bytes = seed(32) || pubkey(32), length-prefixed
    var priv_blob: [64]u8 = undefined;
    defer std.crypto.secureZero(u8, &priv_blob);
    @memcpy(priv_blob[0..32], &seed);
    @memcpy(priv_blob[32..64], &pub_key);
    try sshPutString(section, &priv_blob);
    // comment
    try sshPutString(section, comment);

    // Padding: 1, 2, 3, ... up to block alignment
    const pad_block = aes_block_len;
    const remainder = section.items.len % pad_block;
    if (remainder != 0) {
        const pad_len = pad_block - remainder;
        var i: u8 = 1;
        while (i <= pad_len) : (i += 1) {
            try section.append(allocator, i);
        }
    }
}

/// An upper bound on the size of the private section built for `comment`.
fn privateSectionCapacity(comment: []const u8) usize {
    return 8 + (4 + "ssh-ed25519".len) + (4 + 32) + (4 + 64) + (4 + comment.len) + aes_block_len;
}

/// Wipes a list that held a secret, including spare capacity, then frees it.
fn deinitSecretList(list: *std.ArrayList(u8)) void {
    std.crypto.secureZero(u8, list.allocatedSlice());
    list.deinit(allocator);
}

/// Encode a raw blob as a PEM block with the given header/footer.
fn encodePem(
    header: []const u8,
    footer: []const u8,
    data: []const u8,
) ![]u8 {
    const b64_encoder = std.base64.standard.Encoder;
    const encoded_len = b64_encoder.calcSize(data.len);
    // Number of lines: ceil(encoded_len / 70)
    const num_lines = (encoded_len + 69) / 70;
    // Total: header + encoded chars + newlines after each line + footer
    const total = header.len + encoded_len + num_lines + footer.len;
    const buf = try allocator.alloc(u8, total);
    errdefer freeSecret(buf);

    @memcpy(buf[0..header.len], header);
    var pos: usize = header.len;

    // Base64-encode and wrap at 70 characters
    const encoded = try allocator.alloc(u8, encoded_len);
    defer freeSecret(encoded);
    _ = b64_encoder.encode(encoded, data);

    var offset: usize = 0;
    while (offset < encoded.len) {
        const chunk_end = @min(offset + 70, encoded.len);
        const chunk = encoded[offset..chunk_end];
        @memcpy(buf[pos..][0..chunk.len], chunk);
        pos += chunk.len;
        buf[pos] = '\n';
        pos += 1;
        offset = chunk_end;
    }

    @memcpy(buf[pos..][0..footer.len], footer);
    pos += footer.len;

    return buf[0..pos];
}

/// Inverse of encodePem: strip the header/footer, drop whitespace, base64-decode.
fn decodePem(pem: []const u8, begin: []const u8, end: []const u8) ![]u8 {
    const begin_idx = std.mem.indexOf(u8, pem, begin) orelse return error.NotPem;
    const body_start = begin_idx + begin.len;
    const end_idx = std.mem.indexOfPos(u8, pem, body_start, end) orelse return error.NotPem;

    // Reserve the whole body up front so the list never reallocates and leaves a copy
    // of the key behind.
    var cleaned: std.ArrayList(u8) = .empty;
    try cleaned.ensureTotalCapacityPrecise(allocator, end_idx - body_start);
    defer deinitSecretList(&cleaned);
    for (pem[body_start..end_idx]) |ch| {
        if (!std.ascii.isWhitespace(ch)) cleaned.appendAssumeCapacity(ch);
    }

    const decoder = std.base64.standard.Decoder;
    const decoded_len = try decoder.calcSizeForSlice(cleaned.items);
    const out = try allocator.alloc(u8, decoded_len);
    errdefer freeSecret(out);
    try decoder.decode(out, cleaned.items);
    return out;
}

fn formatPublicKeyLine(keytype: []const u8, pub_blob: []const u8, comment: []const u8) ![]u8 {
    const b64_encoder = std.base64.standard.Encoder;
    const b64_len = b64_encoder.calcSize(pub_blob.len);
    const line_len = keytype.len + 1 + b64_len + 1 + comment.len + 1;
    const line = try allocator.alloc(u8, line_len);
    errdefer allocator.free(line);

    var p: usize = 0;
    @memcpy(line[p..][0..keytype.len], keytype);
    p += keytype.len;
    line[p] = ' ';
    p += 1;
    _ = b64_encoder.encode(line[p..][0..b64_len], pub_blob);
    p += b64_len;
    line[p] = ' ';
    p += 1;
    @memcpy(line[p..][0..comment.len], comment);
    p += comment.len;
    line[p] = '\n';

    return line;
}

/// Generate an Ed25519 keypair and encode as OpenSSH format.
/// If passphrase is non-empty, encrypt with bcrypt + aes256-ctr.
/// A random Ed25519 key pair seeded from arc4random, Bionic's CSPRNG.
fn generateEd25519KeyPair() Ed25519.KeyPair {
    var seed: [Ed25519.KeyPair.seed_length]u8 = undefined;
    defer std.crypto.secureZero(u8, &seed);
    while (true) {
        std.c.arc4random_buf(&seed, seed.len);
        return Ed25519.KeyPair.generateDeterministic(seed) catch continue;
    }
}

/// Returns the private key PEM and public key OpenSSH string via out params.
fn generateEd25519Key(
    comment: []const u8,
    passphrase: []const u8,
    out_private_pem: *[]u8,
    out_public_openssh: *[]u8,
) !void {
    var key_pair = generateEd25519KeyPair();
    defer std.crypto.secureZero(u8, &key_pair.secret_key.bytes);
    const pub_key: [32]u8 = key_pair.public_key.bytes;
    var seed: [32]u8 = key_pair.secret_key.seed();
    defer std.crypto.secureZero(u8, &seed);

    var check_bytes: [4]u8 = undefined;
    std.c.arc4random_buf(&check_bytes, check_bytes.len);
    const check = std.mem.readInt(u32, &check_bytes, .little);

    // Build private section (plaintext)
    var private_list: std.ArrayList(u8) = .empty;
    try private_list.ensureTotalCapacityPrecise(allocator, privateSectionCapacity(comment));
    defer deinitSecretList(&private_list);
    try buildPrivateSection(&private_list, seed, pub_key, comment, check);
    const private_section = private_list.items;

    // Build public key blob
    const pub_blob = try buildPublicKeyBlob(pub_key);
    defer allocator.free(pub_blob);

    // Assemble the full openssh-key-v1 binary. Without a passphrase it holds the
    // private key, so reserve room for every field up front and wipe it afterwards.
    var key_data: std.ArrayList(u8) = .empty;
    try key_data.ensureTotalCapacityPrecise(
        allocator,
        openssh_auth_magic.len + (4 + "aes256-ctr".len) + (4 + "bcrypt".len) +
            (4 + 4 + openssh_salt_len + 4) + 4 + (4 + pub_blob.len) + (4 + private_section.len),
    );
    defer deinitSecretList(&key_data);

    // Magic
    try key_data.appendSlice(allocator, openssh_auth_magic);

    const encrypted = passphrase.len > 0;

    if (encrypted) {
        // ciphername, kdfname
        try sshPutString(&key_data, "aes256-ctr");
        try sshPutString(&key_data, "bcrypt");

        // kdfoptions: string(salt) + uint32(rounds)
        var kdf_opts: std.ArrayList(u8) = .empty;
        defer kdf_opts.deinit(allocator);
        var salt: [openssh_salt_len]u8 = undefined;
        std.c.arc4random_buf(&salt, salt.len);
        try sshPutString(&kdf_opts, &salt);
        try sshPutU32(&kdf_opts, openssh_kdf_rounds);
        try sshPutString(&key_data, kdf_opts.items);

        // number of keys
        try sshPutU32(&key_data, 1);
        // public key blob
        try sshPutString(&key_data, pub_blob);

        // Derive 48 bytes: 32 for AES key + 16 for IV
        var derived: [48]u8 = undefined;
        defer std.crypto.secureZero(u8, &derived);
        try bcrypt.opensshKdf(passphrase, &salt, &derived, openssh_kdf_rounds);
        var aes_key: [32]u8 = derived[0..32].*;
        defer std.crypto.secureZero(u8, &aes_key);
        const iv: [aes_block_len]u8 = derived[32..48].*;

        // Encrypt private section in-place with AES-256-CTR
        const encrypted_section = try allocator.alloc(u8, private_section.len);
        defer allocator.free(encrypted_section);
        var ctx = Aes256.initEnc(aes_key);
        defer std.crypto.secureZero(u8, std.mem.asBytes(&ctx));
        std.crypto.core.modes.ctr(
            @TypeOf(ctx),
            ctx,
            encrypted_section,
            private_section,
            iv,
            .big,
        );

        try sshPutString(&key_data, encrypted_section);
    } else {
        // No encryption
        try sshPutString(&key_data, "none"); // ciphername
        try sshPutString(&key_data, "none"); // kdfname
        try sshPutString(&key_data, ""); // kdfoptions (empty)
        try sshPutU32(&key_data, 1); // number of keys
        try sshPutString(&key_data, pub_blob); // public key
        try sshPutString(&key_data, private_section); // private section
    }

    out_private_pem.* = try encodePem(
        openssh_pem_begin ++ "\n",
        openssh_pem_end ++ "\n",
        key_data.items,
    );
    errdefer freeSecret(out_private_pem.*);
    out_public_openssh.* = try formatPublicKeyLine("ssh-ed25519", pub_blob, comment);
}

/// JNI entry point: generate an Ed25519 key pair in OpenSSH format.
/// Returns a String array [privateKeyPem, publicKeyOpenSsh], or null on error.
export fn Java_io_github_andreacovelli_abyssh_service_ssh_NativeSshBridge_nativeGenerateEd25519Key(
    env: *c.JNIEnv,
    thiz: c.jobject,
    j_comment: c.jstring,
    j_passphrase: c.jstring,
) callconv(.c) c.jobjectArray {
    _ = thiz;

    const comment_owned = jniDupString(env, j_comment);
    defer if (comment_owned) |s| allocator.free(s);
    const comment_slice: []const u8 = comment_owned orelse "abyssh";

    const passphrase_owned = jniDupString(env, j_passphrase);
    defer if (passphrase_owned) |s| freeSecret(s);
    const passphrase_slice: []const u8 = passphrase_owned orelse "";

    var private_pem: []u8 = undefined;
    var public_openssh: []u8 = undefined;

    generateEd25519Key(comment_slice, passphrase_slice, &private_pem, &public_openssh) catch |err| {
        log.err("Ed25519 keygen failed: {}", .{err});
        return null;
    };
    defer freeSecret(private_pem);
    defer allocator.free(public_openssh);

    // Build a String[2] to return
    const string_class = env.*.*.FindClass.?(env, "java/lang/String") orelse return null;
    const result = env.*.*.NewObjectArray.?(env, 2, string_class, null) orelse return null;

    const j_priv = jniNewStringOrNull(env, private_pem);
    const j_pub = jniNewStringOrNull(env, public_openssh);
    if (j_priv == null or j_pub == null) return null;

    env.*.*.SetObjectArrayElement.?(env, result, 0, j_priv);
    env.*.*.SetObjectArrayElement.?(env, result, 1, j_pub);

    return result;
}

/// Derive the OpenSSH public key line and algorithm from an OpenSSH-format
/// private key. The public key blob is stored in cleartext in the container,
/// so this works without the passphrase and for any key type (ed25519, rsa,
/// ecdsa, ...). Returns via out params, both owned by the caller.
fn derivePublicKeyOpenSsh(
    private_pem: []const u8,
    out_algorithm: *[]u8,
    out_public_openssh: *[]u8,
) !void {
    const bin = try decodePem(private_pem, openssh_pem_begin, openssh_pem_end);
    defer freeSecret(bin);

    if (bin.len < openssh_auth_magic.len or
        !std.mem.eql(u8, bin[0..openssh_auth_magic.len], openssh_auth_magic))
    {
        return error.BadMagic;
    }

    var pos: usize = openssh_auth_magic.len;
    _ = try sshGetString(bin, &pos); // ciphername
    _ = try sshGetString(bin, &pos); // kdfname
    _ = try sshGetString(bin, &pos); // kdfoptions
    const num_keys = try sshGetU32(bin, &pos);
    if (num_keys == 0) return error.NoKeys;

    const pub_blob = try sshGetString(bin, &pos);
    var blob_pos: usize = 0;
    const keytype = try sshGetString(pub_blob, &blob_pos);

    out_algorithm.* = try allocator.dupe(u8, keytype);
    errdefer allocator.free(out_algorithm.*);
    out_public_openssh.* = try formatPublicKeyLine(keytype, pub_blob, "imported");
}

/// JNI entry point: derive [algorithm, publicKeyOpenSsh] from an OpenSSH-format
/// private key PEM. Returns null if the key is not OpenSSH format or malformed.
export fn Java_io_github_andreacovelli_abyssh_service_ssh_NativeSshBridge_nativeDerivePublicKey(
    env: *c.JNIEnv,
    thiz: c.jobject,
    j_private_pem: c.jstring,
) callconv(.c) c.jobjectArray {
    _ = thiz;

    const pem_owned = jniDupString(env, j_private_pem) orelse return null;
    defer freeSecret(pem_owned);

    var algorithm: []u8 = undefined;
    var public_openssh: []u8 = undefined;
    derivePublicKeyOpenSsh(pem_owned, &algorithm, &public_openssh) catch |err| {
        log.err("Derive public key failed: {}", .{err});
        return null;
    };
    defer allocator.free(algorithm);
    defer allocator.free(public_openssh);

    const string_class = env.*.*.FindClass.?(env, "java/lang/String") orelse return null;
    const result = env.*.*.NewObjectArray.?(env, 2, string_class, null) orelse return null;

    const j_algo = jniNewStringOrNull(env, algorithm);
    const j_pub = jniNewStringOrNull(env, public_openssh);
    if (j_algo == null or j_pub == null) return null;

    env.*.*.SetObjectArrayElement.?(env, result, 0, j_algo);
    env.*.*.SetObjectArrayElement.?(env, result, 1, j_pub);

    return result;
}
