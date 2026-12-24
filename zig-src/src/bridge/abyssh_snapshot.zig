const std = @import("std");
const time = @import("time.zig");
const scroll_momentum = @import("scroll_momentum.zig");
const key_encode_options = @import("key_encode_options.zig");
const ghostty = @import("ghostty-vt");
const image_record = @import("kitty_image_record.zig");
const kitty_image_cache = @import("kitty_image_cache.zig");
const kitty_notifications = @import("kitty_notifications.zig");
const zignal_png = @import("zignal_png.zig");
const image_downscale = @import("image_downscale.zig");
const hardware_image = @import("hardware_image.zig");

const c = @import("c");
const android_log = @import("android_log.zig");
const jni_string = @import("jni_string.zig");
const jni_util = @import("jni_util.zig");

const allocator = std.heap.c_allocator;
const log = android_log.scoped("AbyssKittyNative");
// Header layout (LE i32 fields):
//   0  cols
//   1  rows
//   2  cursor_x
//   3  cursor_y
//   4  cursor_visible
//   5  default_bg_r
//   6  default_bg_g
//   7  default_bg_b
//   8  default_fg_r
//   9  default_fg_g
//  10  default_fg_b
//  11  extras_offset (byte offset to grapheme extras section, 0 if none)
//  12  viewport_scroll_y (screen.y of the content at viewport row 0; stable
//      content coordinate that changes as the viewport scrolls, so the host
//      can remap a content-tracking selection anchor across scrolls)
//  13  app_handles_selection_drag (1 when the running app has enabled a
//      drag-reporting mouse mode — DECSET 1002/1003 — so the host forwards
//      long-press drag gestures to the app instead of starting a client-side
//      grid selection. This is what lets tmux/zellij perform their own
//      pane-scoped selection.)
//  14  cursor_style (the visual shape the app requested via DECSCUSR:
//      0 = block, 1 = bar, 2 = underline, 3 = block_hollow)
//  15  app_tracks_mouse (1 when the app has enabled any mouse mode, so taps
//      go to it as clicks instead of opening links)
//  16  cursor_blink (0 = steady and 1 = blinking, as the app asked through
//      DECSCUSR or DECSET 12; 2 = the app asked for neither, so the host's
//      setting decides)
//  17  row_count (how many rows follow; rows when the snapshot is full)
//
// After the header come row_count LE i32 row indices, in increasing order,
// then row_count * cols cells of SNAPSHOT_CELL_SIZE_BYTES each, one row after
// another. A snapshot carries only the rows that changed since the previous
// one; the host keeps the other rows from its previous snapshot.
//
// Cell layout (bytes):
//   0..3   codepoint (LE i32)
//   4..6   fg r, g, b
//   7..9   bg r, g, b
//  10      flags (bold, italic, inverse, blink, faint, grapheme, spacer)
//  11      decoration: bits 0-2 underline style (0 none, 1 single, 2 double,
//          3 curly, 4 dotted, 5 dashed), bit 3 strikethrough, bit 4
//          overline, bit 5 set when bytes 12..14 hold an underline color
//  12..14  underline r, g, b (SGR 58); 0 when the cell has none
const SNAPSHOT_HEADER_I32_COUNT = 18;
const SNAPSHOT_CELL_SIZE_BYTES = 15;
const DECORATION_STRIKETHROUGH: u8 = 1 << 3;
const DECORATION_OVERLINE: u8 = 1 << 4;
const DECORATION_UNDERLINE_COLOR: u8 = 1 << 5;
// Flag bit set on a cell whose codepoint has additional grapheme codepoints
// in the extras section.
const CELL_FLAG_HAS_GRAPHEME: u8 = 1 << 6;
// Flag bit set on spacer cells that belong to a wide glyph cluster.
// These are serialized with codepoint=32 but should not force a shaping
// run break between neighboring glyph cells.
const CELL_FLAG_SPACER: u8 = 1 << 7;
const IMAGE_HEADER_BYTES = 60;
// Placements sent per frame. A unicode placeholder image is one placement per
// row, so a screen of tall equations (such as render-latex.nvim in tmux) needs
// far more than one per image.
const MAX_KITTY_IMAGES = 256;
const MAX_OSC52_CLIPBOARD_BYTES = 1024 * 1024;
const MAX_OSC7_PWD_BYTES = 4096;
// Kitty Unicode graphics placeholder (U+10EEEE). These cells only mark where an
// image is composited; we blank them so the raw glyph never shows through a gap
// the image doesn't fully cover.
const KITTY_PLACEHOLDER_CP: u32 = 0x10EEEE;
const DeviceAttributes = blk: {
    const device_attributes_opt = @FieldType(ghostty.TerminalStream.Handler.Effects, "device_attributes");
    const device_attributes_fn = @typeInfo(device_attributes_opt).optional.child;
    break :blk @typeInfo(@typeInfo(device_attributes_fn).pointer.child).@"fn".return_type.?;
};

const ImageFreeMode = enum(c_int) {
    none = 0,
    malloc_buf = 1,
    zignal = 2,
};

const PlacementInfo = struct {
    // Cell-grid position; Kotlin derives the pixel origin as cell*cellSize +
    // cell_*_offset. dest_w/dest_h are libghostty's *scaled* image size that
    // cell_*_offset centers — use them straight (rendered.dest_width for virtual,
    // grid*cell for direct); recomputing as grid_cols*cell shifts it ~1px.
    cell_col: i32,
    cell_row: i32,
    cell_x_offset: u32,
    cell_y_offset: u32,
    dest_w: u32,
    dest_h: u32,
    src_x: u32,
    src_y: u32,
    src_w: u32,
    src_h: u32,
    img_w: u32,
    img_h: u32,
    // Image.generation: changes whenever the displayed pixels do, so Kotlin keys
    // its bitmaps on it.
    generation: u64,
    // The index of this generation's new hardware buffer in the array Kotlin passed,
    // or -1 when Kotlin already holds the generation or an earlier placement in the
    // same snapshot carries it.
    buffer_index: i32,
};

const PreparedImageData = struct {
    data_ptr: [*c]const u8,
    data_len: usize,
    img_w: u32,
    img_h: u32,
    free_mode: ImageFreeMode,
};

const MouseEncodingSize = struct {
    screen_width: u32 = 1,
    screen_height: u32 = 1,
    cell_width: u32 = 1,
    cell_height: u32 = 1,
    padding_top: u32 = 0,
    padding_bottom: u32 = 0,
    padding_left: u32 = 0,
    padding_right: u32 = 0,
};

fn appHandlesSelectionDrag(event: anytype) bool {
    return switch (event) {
        .button, .any => true,
        else => false,
    };
}

const SnapshotColors = struct {
    background: ghostty.color.RGB,
    foreground: ghostty.color.RGB,
    palette: ghostty.color.Palette,
};

/// One pending desktop notification (OSC 9/777); the strings are bridge-owned copies.
const AbysshNotification = struct { title: []u8, body: []u8 };

/// The latest OSC 9;4 progress report: state code (0 remove, 1 set, 2 error,
/// 3 indeterminate, 4 pause) and 0-100, or -1 when the state has no percent.
const AbysshProgress = struct { state: u8, progress: i16 };

/// How many undrained notifications a terminal keeps; the oldest drops when full.
const MAX_NOTIFICATIONS = 8;

const AbysshTerminal = struct {
    terminal: ghostty.Terminal,
    render_state: ghostty.RenderState = .empty,
    stream_handler: AbysshStreamHandler = undefined,
    stream: AbysshTerminalStream,
    image_cache: kitty_image_cache.ImageCache,
    image_changes: image_record.Changes = .{},
    cols: u16,
    rows: u16,
    cell_width: u32,
    cell_height: u32,
    mouse_size: MouseEncodingSize = .{},
    mouse_size_set: bool = false,
    last_mouse_cell: ?ghostty.point.Coordinate = null,
    color_scheme: ghostty.device_status.ColorScheme = .dark,
    color_scheme_set: bool = false,
    title: ?[]u8 = null,
    title_len: usize = 0,
    title_dirty: bool = false,
    pwd: ?[]u8 = null,
    pwd_len: usize = 0,
    pwd_dirty: bool = false,
    clipboard: ?[]u8 = null,
    clipboard_len: usize = 0,
    clipboard_dirty: bool = false,
    bell_count: u32 = 0,
    notifications: [MAX_NOTIFICATIONS]?AbysshNotification = @splat(null),
    notification_head: usize = 0,
    notification_count: usize = 0,
    progress: AbysshProgress = .{ .state = 0, .progress = -1 },
    progress_dirty: bool = false,
    kitty: kitty_notifications.KittyNotifications,
    // When the app's current synchronized output hold (mode 2026) began, in
    // monotonic milliseconds. The render state keeps the last finished frame
    // until the hold ends or runs past sync_hold_timeout_ms.
    sync_hold_since_ms: ?u64 = null,
    // Scrolled rows not yet sent as a wheel event, negative for up. See
    // rows_per_wheel_event.
    wheel_rows: i32 = 0,
    // When the last scroll that wasn't a fling step arrived, in monotonic
    // milliseconds. A fling reaches the program only shortly after it; see
    // scroll_momentum.zig.
    last_direct_scroll_ms: ?u64 = null,
    snapshot_buffer: std.ArrayList(u8) = .empty,
    snapshot_extras_scratch: std.ArrayList(u32) = .empty,
    // The colors the last text snapshot resolved its cells with. Cells hold
    // resolved RGB values, so a change here means every row must be sent.
    snapshot_colors: ?SnapshotColors = null,
    image_snapshot_buffer: std.ArrayList(u8) = .empty,
    pty_write_buffer: std.ArrayList(u8) = .empty,
    pty_write_len: usize = 0,
};

const AbysshStreamHandler = struct {
    owner: *AbysshTerminal,
    inner: ghostty.TerminalStream.Handler,

    pub fn deinit(self: *AbysshStreamHandler) void {
        self.inner.deinit();
    }

    pub fn vt(
        self: *AbysshStreamHandler,
        comptime action: AbysshTerminalStream.Action.Tag,
        value: AbysshTerminalStream.Action.Value(action),
    ) void {
        if (action == .clipboard_contents) {
            self.clipboardContents(value.kind, value.data);
        }
        if (action == .report_pwd) {
            self.reportPwd(value.url);
        }
        self.owner.image_cache.vt(&self.owner.terminal, &self.inner, action, value);
    }

    fn clipboardContents(self: *AbysshStreamHandler, _: u8, data: []const u8) void {
        if (std.mem.eql(u8, data, "?")) return;
        storeClipboardData(self.owner, data);
    }

    fn reportPwd(self: *AbysshStreamHandler, url: []const u8) void {
        var decoded: [MAX_OSC7_PWD_BYTES]u8 = undefined;
        const pwd = decodeOsc7FilePath(url, &decoded) orelse return;
        // Abyssh terminals are remote, so their reported path is useful even when the URL host is not local.
        self.owner.terminal.setPwd(pwd) catch return;
    }
};

const AbysshTerminalStream = ghostty.Stream(*AbysshStreamHandler);

fn decodeOsc7FilePath(url: []const u8, decoded: *[MAX_OSC7_PWD_BYTES]u8) ?[]const u8 {
    const prefix = "file://";
    if (!std.mem.startsWith(u8, url, prefix) or url.len > MAX_OSC7_PWD_BYTES) return null;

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

fn abysshFromHandle(handle: c.jlong) ?*AbysshTerminal {
    return jni_util.fromHandle(AbysshTerminal, handle);
}

fn clampI32(value: c.jint, minimum: i32, fallback: i32) i32 {
    if (value < minimum) return fallback;
    return @intCast(value);
}

// The largest grid the terminal accepts, so a resize can't wrap the u16 or ask for
// gigabytes.
const max_grid_cols: i32 = 2048;
const max_grid_rows: i32 = 1024;

/// A grid dimension from Kotlin: `fallback` when below 1, at most `maximum`.
fn gridDimension(value: c.jint, maximum: i32, fallback: u16) u16 {
    if (value < 1) return fallback;
    return @intCast(@min(value, maximum));
}

fn rgbFromBytes(bytes: [*c]const u8) ghostty.color.RGB {
    return .{ .r = bytes[0], .g = bytes[1], .b = bytes[2] };
}

fn terminalFromHandler(handler: *ghostty.TerminalStream.Handler) *AbysshTerminal {
    return @fieldParentPtr("terminal", handler.terminal);
}

/// Sets the list's length to `size_needed`. Capacity grows geometrically, so a buffer
/// that is appended to a little at a time, like the PTY write buffer, doesn't
/// reallocate and copy on every append.
fn ensureListSize(list: *std.ArrayList(u8), size_needed: usize) ?[*]u8 {
    list.ensureTotalCapacity(allocator, size_needed) catch return null;
    list.items.len = size_needed;
    return list.items.ptr;
}

// A rebuilt buffer this much larger than it needs to be, and above the floor, is freed.
const shrink_floor_bytes = 1024 * 1024;
const shrink_factor = 4;

/// Like ensureListSize, for a buffer about to be rebuilt from scratch. When it is far
/// larger than this build needs, as after a huge grid or image, it is freed first, so
/// the terminal doesn't hold that peak for the rest of its life.
fn resetListSize(list: *std.ArrayList(u8), size_needed: usize) ?[*]u8 {
    if (list.capacity > shrink_floor_bytes and list.capacity / shrink_factor > size_needed) {
        list.clearAndFree(allocator);
    }
    return ensureListSize(list, size_needed);
}

fn updateString(storage: *?[]u8, storage_len: *usize, dirty: *bool, value: ?[:0]const u8) bool {
    const slice: []const u8 = if (value) |v| v else "";

    if (storage.* != null and storage_len.* == slice.len) {
        if (slice.len == 0) return false;
        if (std.mem.eql(u8, storage.*.?[0..slice.len], slice)) return false;
    }

    const new_buf = allocator.alloc(u8, slice.len + 1) catch return false;
    if (slice.len > 0) @memcpy(new_buf[0..slice.len], slice);
    new_buf[slice.len] = 0;

    if (storage.*) |old| allocator.free(old);
    storage.* = new_buf;
    storage_len.* = slice.len;
    dirty.* = true;
    return true;
}

fn updateBytes(storage: *?[]u8, storage_len: *usize, dirty: *bool, bytes: []const u8) bool {
    if (storage.* != null and storage_len.* == bytes.len) {
        if (bytes.len == 0) return false;
    }

    const new_buf = allocator.alloc(u8, bytes.len) catch return false;
    if (bytes.len > 0) @memcpy(new_buf, bytes);

    if (storage.*) |old| allocator.free(old);
    storage.* = new_buf;
    storage_len.* = bytes.len;
    dirty.* = true;
    return true;
}

fn decodeBase64Clipboard(data: []const u8) ?[]u8 {
    const decoders = [_]std.base64.Base64Decoder{
        std.base64.standard.Decoder,
        std.base64.standard_no_pad.Decoder,
    };
    for (decoders) |decoder| {
        const decoded_len = decoder.calcSizeForSlice(data) catch continue;
        if (decoded_len > MAX_OSC52_CLIPBOARD_BYTES) return null;
        const decoded = allocator.alloc(u8, decoded_len) catch return null;
        decoder.decode(decoded, data) catch {
            allocator.free(decoded);
            continue;
        };
        return decoded;
    }
    return null;
}

fn storeClipboardData(terminal: *AbysshTerminal, encoded: []const u8) void {
    const decoded = decodeBase64Clipboard(encoded) orelse return;
    defer allocator.free(decoded);
    _ = updateBytes(&terminal.clipboard, &terminal.clipboard_len, &terminal.clipboard_dirty, decoded);
}

fn updateMetadata(terminal: *AbysshTerminal) void {
    _ = updateString(&terminal.title, &terminal.title_len, &terminal.title_dirty, terminal.terminal.getTitle());
    _ = updateString(&terminal.pwd, &terminal.pwd_len, &terminal.pwd_dirty, terminal.terminal.getPwd());
}

fn abysshWritePty(handler: *ghostty.TerminalStream.Handler, data: []const u8) void {
    const terminal = terminalFromHandler(handler);
    appendPtyWrite(terminal, data);
}

fn abysshBell(handler: *ghostty.TerminalStream.Handler) void {
    const terminal = terminalFromHandler(handler);
    if (terminal.bell_count < std.math.maxInt(u32)) terminal.bell_count += 1;
}

fn abysshDesktopNotification(
    handler: *ghostty.TerminalStream.Handler,
    notification: AbysshTerminalStream.Action.ShowDesktopNotification,
) void {
    // Ghostty lends the strings only for the call, so copy both right away.
    pushNotification(terminalFromHandler(handler), notification.title, notification.body);
}

fn pushNotification(terminal: *AbysshTerminal, title: []const u8, body: []const u8) void {
    const title_copy = allocator.dupe(u8, title) catch return;
    const body_copy = allocator.dupe(u8, body) catch {
        allocator.free(title_copy);
        return;
    };
    if (terminal.notification_count == MAX_NOTIFICATIONS) {
        const oldest = &terminal.notifications[terminal.notification_head];
        freeNotification(oldest.*.?);
        oldest.* = null;
        terminal.notification_head = (terminal.notification_head + 1) % MAX_NOTIFICATIONS;
        terminal.notification_count -= 1;
    }
    terminal.notifications[(terminal.notification_head + terminal.notification_count) % MAX_NOTIFICATIONS] =
        .{ .title = title_copy, .body = body_copy };
    terminal.notification_count += 1;
}

fn freeNotification(notification: AbysshNotification) void {
    allocator.free(notification.title);
    allocator.free(notification.body);
}

fn abysshProgressReport(
    handler: *ghostty.TerminalStream.Handler,
    report: ghostty.osc.Command.ProgressReport,
) void {
    const terminal = terminalFromHandler(handler);
    // Only the latest report matters: percent ticks coalesce into one slot.
    terminal.progress = .{
        .state = switch (report.state) {
            .remove => 0,
            .set => 1,
            .@"error" => 2,
            .indeterminate => 3,
            .pause => 4,
        },
        .progress = if (report.progress) |value| @intCast(value) else -1,
    };
    terminal.progress_dirty = true;
}

fn abysshTitleChanged(handler: *ghostty.TerminalStream.Handler) void {
    updateMetadata(terminalFromHandler(handler));
}

fn abysshColorScheme(handler: *ghostty.TerminalStream.Handler) ?ghostty.device_status.ColorScheme {
    const terminal = terminalFromHandler(handler);
    if (!terminal.color_scheme_set) return null;
    return terminal.color_scheme;
}

fn abysshDeviceAttributes(_: *ghostty.TerminalStream.Handler) DeviceAttributes {
    // Use Ghostty's parsed DA handling so replies still work when escape
    // sequences are split across SSH read chunks.
    return .{};
}

fn abysshSize(handler: *ghostty.TerminalStream.Handler) ?ghostty.size_report.Size {
    const terminal = terminalFromHandler(handler);
    return .{
        .rows = terminal.rows,
        .columns = terminal.cols,
        .cell_width = if (terminal.cell_width > 0) terminal.cell_width else 1,
        .cell_height = if (terminal.cell_height > 0) terminal.cell_height else 1,
    };
}

fn abysshXtversion(_: *ghostty.TerminalStream.Handler) []const u8 {
    return "ghostty 1";
}

fn appendPtyWrite(terminal: *AbysshTerminal, bytes: []const u8) void {
    if (bytes.len == 0) return;
    if (std.math.maxInt(usize) - terminal.pty_write_len < bytes.len) return;
    const size_needed = terminal.pty_write_len + bytes.len;
    _ = ensureListSize(&terminal.pty_write_buffer, size_needed) orelse return;
    @memcpy(terminal.pty_write_buffer.items[terminal.pty_write_len .. terminal.pty_write_len + bytes.len], bytes);
    terminal.pty_write_len += bytes.len;
}

fn abysshDecodePng(alloc: std.mem.Allocator, data: []const u8) ghostty.sys.DecodeError!ghostty.sys.Image {
    kitty_image_cache.capturePng(data);
    var w: u32 = 0;
    var h: u32 = 0;
    const pixels = zignal_png.decodePng(data.ptr, data.len, max_kitty_image_pixels, max_image_side.load(.monotonic), &w, &h) orelse return error.InvalidData;
    defer zignal_png.freePixels(pixels, w, h);

    const pixel_len = @as(usize, w) * @as(usize, h) * 4;
    const out = try alloc.alloc(u8, pixel_len);
    @memcpy(out, pixels[0..pixel_len]);
    return .{ .width = w, .height = h, .data = out };
}

/// The most bytes of decoded Kitty images one terminal stores.
const kitty_image_storage_limit = 64 * 1024 * 1024;

/// The most pixels a decoded PNG keeps. Ghostty refuses an image larger than the
/// storage limit, so a larger PNG is scaled down to fit. Android also refuses to draw
/// a bitmap over 100 MB, so raising the limit instead would need scaling there.
const max_kitty_image_pixels = kitty_image_storage_limit / 4;

/// The largest width or height a decoded PNG keeps: the longest side of the largest
/// display, which Kotlin sets through `nativeSetDisplaySide`. Ghostty's decode hook
/// is global, so this is too.
var max_image_side = std.atomic.Value(u32).init(image_downscale.ghostty_max_side);

/// How long a synchronized output hold may keep the screen frozen, as in Ghostty.
const sync_hold_timeout_ms: u64 = 1000;

fn update_render_state(terminal: ?*AbysshTerminal) void {
    const t = terminal orelse return;
    if (syncHoldRemainingMs(t) == null) refreshRenderState(t);
    updateMetadata(t);
}

fn refreshRenderState(terminal: *AbysshTerminal) void {
    terminal.render_state.update(allocator, &terminal.terminal) catch return;
}

/// The milliseconds left in the app's synchronized output hold, or null when
/// there is none or it ran out. A resize or reset clears the mode without
/// reporting the end of the hold, so the mode is checked too.
fn syncHoldRemainingMs(terminal: *AbysshTerminal) ?u64 {
    const since = terminal.sync_hold_since_ms orelse return null;
    const elapsed = time.monotonicMillis() -| since;
    if (!terminal.terminal.modes.get(.synchronized_output) or elapsed >= sync_hold_timeout_ms) {
        terminal.sync_hold_since_ms = null;
        return null;
    }
    return sync_hold_timeout_ms - elapsed;
}

// When a hold begins, nothing after the sequence that began it has been parsed,
// so the terminal holds the app's last finished frame: capture it now, and keep
// it on screen while the app draws the next one.
fn abysshRenderHold(handler: *ghostty.TerminalStream.Handler, held: bool) void {
    const terminal = terminalFromHandler(handler);
    if (held) {
        refreshRenderState(terminal);
        terminal.sync_hold_since_ms = time.monotonicMillis();
    } else {
        terminal.sync_hold_since_ms = null;
    }
}

// Scrollback is a byte budget, as in Ghostty's scrollback-limit, not a line count.
// Ghostty raises a budget below two pages to two pages. The settings offer up to
// 50 MB; this bounds what crosses JNI.
const max_scrollback_limit_bytes: i32 = 100_000_000;

fn abyssh_create_terminal(cols: c.jint, rows: c.jint, max_scrollback_bytes: c.jint) c.jlong {
    const terminal = createTerminal(cols, rows, max_scrollback_bytes) catch return 0;
    return jni_util.toHandle(terminal);
}

// Returns an error union so the errdefers free what was built when a step fails;
// they don't run in a function that returns a plain handle.
fn createTerminal(cols: c.jint, rows: c.jint, max_scrollback_bytes: c.jint) !*AbysshTerminal {
    ghostty.sys.decode_png = abysshDecodePng;

    const terminal = try allocator.create(AbysshTerminal);
    errdefer allocator.destroy(terminal);

    const init_cols: u16 = gridDimension(cols, max_grid_cols, 80);
    const init_rows: u16 = gridDimension(rows, max_grid_rows, 24);
    // TinyIo is Ghostty's small blocking std.Io for embedders; the terminal
    // only needs it for secure random IDs and kitty image storage locking.
    var inner = try ghostty.Terminal.init(ghostty.TinyIo.init.io(), allocator, .{
        .cols = init_cols,
        .rows = init_rows,
        .default_modes = .{ .grapheme_cluster = true },
        .max_scrollback_bytes = @intCast(std.math.clamp(max_scrollback_bytes, 0, max_scrollback_limit_bytes)),
        .kitty_image_storage_limit = kitty_image_storage_limit,
        .kitty_image_loading_limits = .{
            .file = false,
            // Ghostty also accepts /tmp and /dev/shm. Ghostty 1.3 used $TMPDIR,
            // which an Android app process doesn't set, so it was /tmp too.
            .temporary_file = .{ .enabled = .{ .directory = "/tmp" } },
            .shared_memory = false,
        },
    });
    errdefer inner.deinit(allocator);

    terminal.* = .{
        .terminal = inner,
        .stream_handler = undefined,
        .stream = undefined,
        .image_cache = .init(allocator),
        .kitty = kitty_notifications.KittyNotifications.init(allocator),
        .cols = init_cols,
        .rows = init_rows,
        .cell_width = 1,
        .cell_height = 1,
    };

    var handler = terminal.terminal.vtHandler();
    // Effects start as .readonly (all null); set only the ones the app handles.
    handler.effects.write_pty = abysshWritePty;
    handler.effects.bell = abysshBell;
    handler.effects.desktop_notification = abysshDesktopNotification;
    handler.effects.progress_report = abysshProgressReport;
    handler.effects.color_scheme = abysshColorScheme;
    handler.effects.device_attributes = abysshDeviceAttributes;
    handler.effects.size = abysshSize;
    handler.effects.title_changed = abysshTitleChanged;
    handler.effects.xtversion = abysshXtversion;
    handler.effects.render_hold = abysshRenderHold;
    terminal.stream_handler = .{
        .owner = terminal,
        .inner = handler,
    };
    terminal.stream = AbysshTerminalStream.init(.{ .handler = &terminal.stream_handler, .allocator = allocator });

    update_render_state(terminal);
    return terminal;
}

fn abyssh_destroy_terminal(handle: c.jlong) void {
    const terminal = abysshFromHandle(handle) orelse return;
    terminal.snapshot_buffer.deinit(allocator);
    terminal.snapshot_extras_scratch.deinit(allocator);
    terminal.image_snapshot_buffer.deinit(allocator);
    terminal.pty_write_buffer.deinit(allocator);
    if (terminal.title) |buf| allocator.free(buf);
    if (terminal.pwd) |buf| allocator.free(buf);
    if (terminal.clipboard) |buf| allocator.free(buf);
    terminal.kitty.deinit();
    for (terminal.notifications) |maybe| if (maybe) |notification| freeNotification(notification);
    terminal.render_state.deinit(allocator);
    terminal.stream.deinit();
    terminal.image_cache.deinit();
    terminal.terminal.deinit(allocator);
    allocator.destroy(terminal);
}

fn jniNewDirectByteBuffer(env: *c.JNIEnv, ptr: ?*anyopaque, len: c.jlong) c.jobject {
    return env.*.*.NewDirectByteBuffer.?(env, ptr, len);
}

fn jniNewString(env: *c.JNIEnv, bytes: []const u8) c.jstring {
    return jni_util.newString(env, allocator, bytes);
}

export fn Java_io_github_andreacovelli_abyssh_service_terminal_GhosttyBridge_nativeCreate(env: *c.JNIEnv, thiz: c.jobject, cols: c.jint, rows: c.jint, max_scrollback_bytes: c.jint) callconv(.c) c.jlong {
    _ = env;
    _ = thiz;
    return abyssh_create_terminal(cols, rows, max_scrollback_bytes);
}

export fn Java_io_github_andreacovelli_abyssh_service_terminal_GhosttyBridge_nativeSetDisplaySide(env: *c.JNIEnv, thiz: c.jobject, side: c.jint) callconv(.c) void {
    _ = env;
    _ = thiz;
    max_image_side.store(image_downscale.sideLimit(side), .monotonic);
}

export fn Java_io_github_andreacovelli_abyssh_service_terminal_GhosttyBridge_nativeDestroy(env: *c.JNIEnv, thiz: c.jobject, handle: c.jlong) callconv(.c) void {
    _ = env;
    _ = thiz;
    abyssh_destroy_terminal(handle);
}

export fn Java_io_github_andreacovelli_abyssh_service_terminal_GhosttyBridge_nativeCarryImages(env: *c.JNIEnv, thiz: c.jobject, from: c.jlong, to: c.jlong) callconv(.c) void {
    _ = env;
    _ = thiz;
    const source = abysshFromHandle(from) orelse return;
    const target = abysshFromHandle(to) orelse return;
    if (source == target) return;
    kitty_image_cache.carryOver(&source.terminal, &source.image_cache, &target.terminal, &target.image_cache);
}

export fn Java_io_github_andreacovelli_abyssh_service_terminal_GhosttyBridge_nativeImageIndex(env: *c.JNIEnv, thiz: c.jobject, handle: c.jlong, force: c.jboolean) callconv(.c) c.jbyteArray {
    _ = thiz;
    const t = abysshFromHandle(handle) orelse return null;
    if (!t.image_changes.changed(&t.terminal, &t.image_cache) and force == c.JNI_FALSE) return null;
    var buf: [kitty_image_cache.max_entries * 24]u8 = undefined;
    var writer = std.Io.Writer.fixed(&buf);
    image_record.index(&t.terminal, &t.image_cache, &writer) catch return null;
    return jni_util.newByteArray(env, writer.buffered());
}

export fn Java_io_github_andreacovelli_abyssh_service_terminal_GhosttyBridge_nativeExportImage(env: *c.JNIEnv, thiz: c.jobject, handle: c.jlong, key: c.jlong) callconv(.c) c.jbyteArray {
    _ = thiz;
    const t = abysshFromHandle(handle) orelse return null;
    var bytes: std.Io.Writer.Allocating = .init(allocator);
    defer bytes.deinit();
    image_record.encode(&t.terminal, &t.image_cache, @bitCast(key), &bytes.writer) catch return null;
    return jni_util.newByteArray(env, bytes.written());
}

export fn Java_io_github_andreacovelli_abyssh_service_terminal_GhosttyBridge_nativeImportImage(env: *c.JNIEnv, thiz: c.jobject, handle: c.jlong, key: c.jlong, data: c.jbyteArray) callconv(.c) c.jboolean {
    _ = thiz;
    const t = abysshFromHandle(handle) orelse return c.JNI_FALSE;
    if (data == null) return c.JNI_FALSE;
    const len = env.*.*.GetArrayLength.?(env, data);
    if (len <= 0 or len > image_record.max_bytes) return c.JNI_FALSE;
    const bytes = env.*.*.GetByteArrayElements.?(env, data, null) orelse return c.JNI_FALSE;
    defer env.*.*.ReleaseByteArrayElements.?(env, data, bytes, c.JNI_ABORT);
    image_record.decode(&t.terminal, &t.image_cache, @bitCast(key), @as([*]const u8, @ptrCast(bytes))[0..@intCast(len)]) catch return c.JNI_FALSE;
    return c.JNI_TRUE;
}

export fn Java_io_github_andreacovelli_abyssh_service_terminal_GhosttyBridge_nativeClearImages(env: *c.JNIEnv, thiz: c.jobject, handle: c.jlong) callconv(.c) void {
    _ = env;
    _ = thiz;
    const t = abysshFromHandle(handle) orelse return;
    t.image_cache.clearImages(&t.terminal);
}

export fn Java_io_github_andreacovelli_abyssh_service_terminal_GhosttyBridge_nativeImageStamp(env: *c.JNIEnv, thiz: c.jobject, handle: c.jlong) callconv(.c) c.jlong {
    _ = env;
    _ = thiz;
    const t = abysshFromHandle(handle) orelse return 0;
    return @bitCast(kitty_image_cache.ImageCache.imageStamp(&t.terminal));
}

export fn Java_io_github_andreacovelli_abyssh_service_terminal_GhosttyBridge_nativeClearOlderImages(env: *c.JNIEnv, thiz: c.jobject, handle: c.jlong, stamp: c.jlong) callconv(.c) void {
    _ = env;
    _ = thiz;
    const t = abysshFromHandle(handle) orelse return;
    t.image_cache.clearOlderImages(&t.terminal, @bitCast(stamp));
}

export fn Java_io_github_andreacovelli_abyssh_service_terminal_GhosttyBridge_nativeWriteRemote(env: *c.JNIEnv, thiz: c.jobject, handle: c.jlong, data: c.jbyteArray) callconv(.c) c.jboolean {
    _ = thiz;
    const t = abysshFromHandle(handle) orelse return c.JNI_FALSE;
    if (data == null) return c.JNI_FALSE;
    const len = env.*.*.GetArrayLength.?(env, data);
    if (len <= 0) return c.JNI_FALSE;
    var is_copy: c.jboolean = c.JNI_FALSE;
    const bytes = env.*.*.GetByteArrayElements.?(env, data, &is_copy);
    if (bytes == null) return c.JNI_FALSE;
    t.image_cache.invalidated = false;
    abyssh_write_remote(handle, @ptrCast(bytes), @intCast(len));
    env.*.*.ReleaseByteArrayElements.?(env, data, bytes, c.JNI_ABORT);
    return if (t.image_cache.invalidated) c.JNI_TRUE else c.JNI_FALSE;
}

export fn Java_io_github_andreacovelli_abyssh_service_terminal_GhosttyBridge_nativeResize(env: *c.JNIEnv, thiz: c.jobject, handle: c.jlong, cols: c.jint, rows: c.jint, cell_width: c.jint, cell_height: c.jint) callconv(.c) void {
    _ = env;
    _ = thiz;
    abyssh_resize(handle, cols, rows, cell_width, cell_height);
}

export fn Java_io_github_andreacovelli_abyssh_service_terminal_GhosttyBridge_nativeScroll(env: *c.JNIEnv, thiz: c.jobject, handle: c.jlong, delta: c.jint, x: c.jfloat, y: c.jfloat, momentum: c.jboolean) callconv(.c) c.jboolean {
    _ = env;
    _ = thiz;
    return if (abyssh_scroll(handle, delta, x, y, momentum != c.JNI_FALSE)) c.JNI_TRUE else c.JNI_FALSE;
}

export fn Java_io_github_andreacovelli_abyssh_service_terminal_GhosttyBridge_nativeScrollToActive(env: *c.JNIEnv, thiz: c.jobject, handle: c.jlong) callconv(.c) c.jboolean {
    _ = env;
    _ = thiz;
    return if (abyssh_scroll_to_active(handle)) c.JNI_TRUE else c.JNI_FALSE;
}

export fn Java_io_github_andreacovelli_abyssh_service_terminal_GhosttyBridge_nativeSnapshot(env: *c.JNIEnv, thiz: c.jobject, handle: c.jlong, full: c.jboolean) callconv(.c) c.jobject {
    _ = thiz;
    var size: usize = 0;
    const buffer = abyssh_build_text_snapshot(handle, full != 0, &size);
    if (buffer == null or size == 0) return jniNewDirectByteBuffer(env, null, 0);
    return jniNewDirectByteBuffer(env, @ptrCast(buffer), @intCast(size));
}

export fn Java_io_github_andreacovelli_abyssh_service_terminal_GhosttyBridge_nativeSnapshotImages(env: *c.JNIEnv, thiz: c.jobject, handle: c.jlong, cached: c.jlongArray, buffers: c.jobjectArray) callconv(.c) c.jobject {
    _ = thiz;
    // The image generations whose bitmaps Kotlin already holds; their pixels aren't resent.
    var cached_buf: [MAX_KITTY_IMAGES]c.jlong = undefined;
    var cached_len: usize = 0;
    if (cached != null) {
        const len = env.*.*.GetArrayLength.?(env, cached);
        cached_len = @intCast(std.math.clamp(len, 0, MAX_KITTY_IMAGES));
        if (cached_len > 0) env.*.*.GetLongArrayRegion.?(env, cached, 0, @intCast(cached_len), &cached_buf);
    }
    if (buffers == null) return jniNewDirectByteBuffer(env, null, 0);
    var size: usize = 0;
    const buffer = buildImageSnapshot(env, handle, @as([*]const u64, @ptrCast(&cached_buf))[0..cached_len], buffers, &size);
    if (buffer == null or size == 0) return jniNewDirectByteBuffer(env, null, 0);
    return jniNewDirectByteBuffer(env, @ptrCast(buffer), @intCast(size));
}

export fn Java_io_github_andreacovelli_abyssh_service_terminal_GhosttyBridge_nativeIsImageLoading(env: *c.JNIEnv, thiz: c.jobject, handle: c.jlong) callconv(.c) c.jboolean {
    _ = env;
    _ = thiz;
    const terminal = abysshFromHandle(handle) orelse return c.JNI_FALSE;
    return if (terminal.terminal.screens.active.kitty_images.loading != null) c.JNI_TRUE else c.JNI_FALSE;
}

// The milliseconds until the app's synchronized output hold times out, or -1
// when there is no hold. Snapshots show the frame from before the hold.
export fn Java_io_github_andreacovelli_abyssh_service_terminal_GhosttyBridge_nativeSyncHoldRemainingMs(env: *c.JNIEnv, thiz: c.jobject, handle: c.jlong) callconv(.c) c.jlong {
    _ = env;
    _ = thiz;
    const terminal = abysshFromHandle(handle) orelse return -1;
    const remaining = syncHoldRemainingMs(terminal) orelse return -1;
    return @intCast(remaining);
}

// Advances running Kitty animations to the frame due now. Returns the milliseconds
// until the next frame is due, or -1 when nothing is playing. Call it before taking
// an image snapshot, so the snapshot shows the new frame.
export fn Java_io_github_andreacovelli_abyssh_service_terminal_GhosttyBridge_nativeAnimationTick(env: *c.JNIEnv, thiz: c.jobject, handle: c.jlong) callconv(.c) c.jlong {
    _ = env;
    _ = thiz;
    const terminal = abysshFromHandle(handle) orelse return -1;
    const storage = &terminal.terminal.screens.active.kitty_images;
    if (storage.images.count() == 0) return -1;
    const delay = storage.animationTick(ghostty.TinyIo.init.io(), time.monotonicMillis()) orelse return -1;
    return @intCast(@min(delay, std.math.maxInt(i32)));
}

export fn Java_io_github_andreacovelli_abyssh_service_terminal_GhosttyBridge_nativePollTitle(env: *c.JNIEnv, thiz: c.jobject, handle: c.jlong) callconv(.c) c.jstring {
    _ = thiz;
    const value = abyssh_poll_title_ptr(handle) orelse return null;
    return jniNewString(env, std.mem.span(value));
}

export fn Java_io_github_andreacovelli_abyssh_service_terminal_GhosttyBridge_nativePollPwd(env: *c.JNIEnv, thiz: c.jobject, handle: c.jlong) callconv(.c) c.jstring {
    _ = thiz;
    const value = abyssh_poll_pwd_ptr(handle) orelse return null;
    return jniNewString(env, std.mem.span(value));
}

export fn Java_io_github_andreacovelli_abyssh_service_terminal_GhosttyBridge_nativePollClipboard(env: *c.JNIEnv, thiz: c.jobject, handle: c.jlong) callconv(.c) c.jbyteArray {
    _ = thiz;
    const bytes = abyssh_poll_clipboard(handle) orelse return null;
    return jni_util.newByteArray(env, bytes);
}

export fn Java_io_github_andreacovelli_abyssh_service_terminal_GhosttyBridge_nativeDrainBellCount(env: *c.JNIEnv, thiz: c.jobject, handle: c.jlong) callconv(.c) c.jint {
    _ = env;
    _ = thiz;
    return abyssh_drain_bell_count(handle);
}

export fn Java_io_github_andreacovelli_abyssh_service_terminal_GhosttyBridge_nativeDrainNotifications(env: *c.JNIEnv, thiz: c.jobject, handle: c.jlong) callconv(.c) c.jbyteArray {
    _ = thiz;
    const bytes = abyssh_drain_notifications(handle) orelse return null;
    defer allocator.free(bytes);
    return jni_util.newByteArray(env, bytes);
}

export fn Java_io_github_andreacovelli_abyssh_service_terminal_GhosttyBridge_nativePollProgress(env: *c.JNIEnv, thiz: c.jobject, handle: c.jlong) callconv(.c) c.jintArray {
    _ = thiz;
    const terminal = abysshFromHandle(handle) orelse return null;
    if (!terminal.progress_dirty) return null;
    terminal.progress_dirty = false;
    const state_progress = [_]c.jint{ @intCast(terminal.progress.state), terminal.progress.progress };
    return jni_util.newIntArray(env, &state_progress);
}

export fn Java_io_github_andreacovelli_abyssh_service_terminal_GhosttyBridge_nativeDrainKittyNotifications(env: *c.JNIEnv, thiz: c.jobject, handle: c.jlong) callconv(.c) c.jbyteArray {
    _ = thiz;
    const terminal = abysshFromHandle(handle) orelse return null;
    const bytes = terminal.kitty.drain() orelse return null;
    defer allocator.free(bytes);
    return jni_util.newByteArray(env, bytes);
}

// Tells the program that owns the terminal that a kitty notification was
// activated (ESC]99;i=<id>;) or closed (ESC]99;i=<id>:p=close;). Returns the
// report bytes for the caller to send into the pty. Ids came from the
// terminal and go back into it, but they are still treated as untrusted: the
// kitty Identifier charset, capped length, empty means i=0.
export fn Java_io_github_andreacovelli_abyssh_service_terminal_GhosttyBridge_nativeSendKittyReport(env: *c.JNIEnv, thiz: c.jobject, handle: c.jlong, id_jstring: c.jstring, activation: c.jboolean) callconv(.c) c.jbyteArray {
    _ = thiz;
    _ = abysshFromHandle(handle) orelse return null;
    if (id_jstring == null) return null;
    const raw_id = jni_string.dupUtf8(env, allocator, id_jstring) orelse return null;
    defer allocator.free(raw_id);
    if (raw_id.len > 512) return null;
    for (raw_id) |ch| {
        const ok = (ch >= 'a' and ch <= 'z') or (ch >= 'A' and ch <= 'Z') or
            (ch >= '0' and ch <= '9') or ch == '_' or ch == '-' or ch == '+' or ch == '.';
        if (!ok) return null;
    }
    const id: []const u8 = if (raw_id.len == 0) "0" else raw_id;
    const formatted = if (activation == c.JNI_TRUE)
        std.fmt.allocPrint(allocator, "\x1b]99;i={s};\x1b\\", .{id}) catch return null
    else
        std.fmt.allocPrint(allocator, "\x1b]99;i={s}:p=close;\x1b\\", .{id}) catch return null;
    defer allocator.free(formatted);
    return jni_util.newByteArray(env, formatted);
}

export fn Java_io_github_andreacovelli_abyssh_service_terminal_GhosttyBridge_nativeSetColorScheme(env: *c.JNIEnv, thiz: c.jobject, handle: c.jlong, scheme: c.jint) callconv(.c) void {
    _ = env;
    _ = thiz;
    abyssh_set_color_scheme(handle, scheme);
}

export fn Java_io_github_andreacovelli_abyssh_service_terminal_GhosttyBridge_nativeSetMouseEncodingSize(env: *c.JNIEnv, thiz: c.jobject, handle: c.jlong, screen_width: c.jint, screen_height: c.jint, cell_width: c.jint, cell_height: c.jint, padding_top: c.jint, padding_bottom: c.jint, padding_left: c.jint, padding_right: c.jint) callconv(.c) void {
    _ = env;
    _ = thiz;
    abyssh_set_mouse_encoding_size(handle, screen_width, screen_height, cell_width, cell_height, padding_top, padding_bottom, padding_left, padding_right);
}

/// Ghostty modifiers from the bits Kotlin packs, or null when they don't fit.
fn keyMods(bits: c.jint) ?ghostty.input.KeyMods {
    const backing = std.math.cast(ghostty.input.KeyMods.Backing, bits) orelse return null;
    return @bitCast(backing);
}

export fn Java_io_github_andreacovelli_abyssh_service_terminal_GhosttyBridge_nativeEncodeKey(env: *c.JNIEnv, thiz: c.jobject, handle: c.jlong, key: c.jint, codepoint: c.jint, mods: c.jint, action: c.jint, utf8_jstring: c.jstring, consumed_mods: c.jint) callconv(.c) c.jbyteArray {
    _ = thiz;
    const terminal = abysshFromHandle(handle) orelse return jni_util.emptyByteArray(env);
    const action_value: ghostty.input.KeyAction = std.enums.fromInt(ghostty.input.KeyAction, action) orelse return jni_util.emptyByteArray(env);
    const key_value: ghostty.input.Key = std.enums.fromInt(ghostty.input.Key, key) orelse return jni_util.emptyByteArray(env);

    // Convert Java string to Zig slice for Ghostty's utf8 field.
    // For printable characters this allows the legacy encoding path to emit
    // raw text when the remote terminal doesn't support Kitty keyboard protocol.
    // Must outlive the encodeKey call because Ghostty references it.
    const utf8_owned = jni_string.dupUtf8(env, allocator, utf8_jstring);
    defer if (utf8_owned) |owned| allocator.free(owned);
    const utf8_slice: []const u8 = if (utf8_owned) |owned| (if (owned.len <= 256) owned else "") else "";

    var buf: [128]u8 = undefined;
    var writer: std.Io.Writer = .fixed(&buf);
    const event: ghostty.input.KeyEvent = .{
        .action = action_value,
        .key = key_value,
        .mods = keyMods(mods) orelse return jni_util.emptyByteArray(env),
        // The modifiers that went into the text, such as Shift for ":". Kitty mode sends
        // the text as is when nothing else is held, rather than as Shift+":".
        .consumed_mods = keyMods(consumed_mods) orelse return jni_util.emptyByteArray(env),
        .unshifted_codepoint = if (codepoint > 0 and codepoint <= std.math.maxInt(u21)) @intCast(codepoint) else 0,
        .utf8 = utf8_slice,
    };
    const options = key_encode_options.forEvent(ghostty.input.KeyEncodeOptions.fromTerminal(&terminal.terminal), event);
    ghostty.input.encodeKey(&writer, event, options) catch return jni_util.emptyByteArray(env);
    return jni_util.newByteArray(env, writer.buffered());
}

export fn Java_io_github_andreacovelli_abyssh_service_terminal_GhosttyBridge_nativeEncodePaste(env: *c.JNIEnv, thiz: c.jobject, handle: c.jlong, data_jstring: c.jstring) callconv(.c) c.jbyteArray {
    _ = thiz;
    const terminal = abysshFromHandle(handle) orelse return jni_util.emptyByteArray(env);
    if (data_jstring == null) return jni_util.emptyByteArray(env);

    // encodePaste may need to mutate the data in place (stripping unsafe
    // bytes and, for non-bracketed pastes, converting newlines to \r), so
    // it gets its own copy of the string.
    const data_copy = jni_string.dupUtf8(env, allocator, data_jstring) orelse return jni_util.emptyByteArray(env);
    defer allocator.free(data_copy);
    if (data_copy.len == 0) return jni_util.emptyByteArray(env);

    const segments = ghostty.input.encodePaste(data_copy, ghostty.input.PasteOptions.fromTerminal(&terminal.terminal));
    const total = segments[0].len + segments[1].len + segments[2].len;
    if (total == 0) return jni_util.emptyByteArray(env);

    const out = allocator.alloc(u8, total) catch return jni_util.emptyByteArray(env);
    defer allocator.free(out);
    var offset: usize = 0;
    for (segments) |segment| {
        @memcpy(out[offset..][0..segment.len], segment);
        offset += segment.len;
    }

    return jni_util.newByteArray(env, out);
}

export fn Java_io_github_andreacovelli_abyssh_service_terminal_GhosttyBridge_nativeEncodeMouse(env: *c.JNIEnv, thiz: c.jobject, handle: c.jlong, action: c.jint, button: c.jint, mods: c.jint, x: c.jfloat, y: c.jfloat, any_button_pressed: c.jboolean, track_last_cell: c.jboolean) callconv(.c) c.jbyteArray {
    _ = thiz;
    const terminal = abysshFromHandle(handle) orelse return jni_util.emptyByteArray(env);
    if (!terminal.mouse_size_set) return jni_util.emptyByteArray(env);
    var buf: [64]u8 = undefined;
    var writer: std.Io.Writer = .fixed(&buf);
    var last_cell = terminal.last_mouse_cell;
    const action_value = std.enums.fromInt(ghostty.input.MouseAction, action) orelse return jni_util.emptyByteArray(env);
    const button_value: ?ghostty.input.MouseButton = if (button <= 0)
        null
    else
        std.enums.fromInt(ghostty.input.MouseButton, button) orelse return jni_util.emptyByteArray(env);
    const event: ghostty.input.MouseEncodeEvent = .{
        .action = action_value,
        .button = button_value,
        .mods = @bitCast(@as(ghostty.input.KeyMods.Backing, @intCast(mods))),
        .pos = .{ .x = x, .y = y },
    };
    const opts = ghosttyMouseEncodeOptions(terminal, any_button_pressed == c.JNI_TRUE, track_last_cell == c.JNI_TRUE, &last_cell);
    ghostty.input.encodeMouse(&writer, event, opts) catch return jni_util.emptyByteArray(env);
    if (track_last_cell == c.JNI_TRUE) terminal.last_mouse_cell = last_cell;
    return jni_util.newByteArray(env, writer.buffered());
}

export fn Java_io_github_andreacovelli_abyssh_service_terminal_GhosttyBridge_nativeEncodeFocus(env: *c.JNIEnv, thiz: c.jobject, handle: c.jlong, focused: c.jboolean) callconv(.c) c.jbyteArray {
    _ = thiz;
    const terminal = abysshFromHandle(handle) orelse return jni_util.emptyByteArray(env);
    if (!terminal.terminal.modes.get(.focus_event)) return jni_util.emptyByteArray(env);
    var buf: [ghostty.input.max_focus_encode_size]u8 = undefined;
    var writer: std.Io.Writer = .fixed(&buf);
    ghostty.input.encodeFocus(&writer, if (focused == c.JNI_TRUE) .gained else .lost) catch return jni_util.emptyByteArray(env);
    return jni_util.newByteArray(env, writer.buffered());
}

export fn Java_io_github_andreacovelli_abyssh_service_terminal_GhosttyBridge_nativeDrainPtyWrites(env: *c.JNIEnv, thiz: c.jobject, handle: c.jlong) callconv(.c) c.jbyteArray {
    _ = thiz;
    const terminal = abysshFromHandle(handle) orelse return jni_util.emptyByteArray(env);
    if (terminal.pty_write_len == 0) return jni_util.emptyByteArray(env);
    const out = jni_util.newByteArray(env, terminal.pty_write_buffer.items[0..terminal.pty_write_len]);
    terminal.pty_write_len = 0;
    return out;
}

export fn Java_io_github_andreacovelli_abyssh_service_terminal_GhosttyBridge_nativeSetDefaultColors(env: *c.JNIEnv, thiz: c.jobject, handle: c.jlong, fg_rgb: c.jintArray, bg_rgb: c.jintArray, cursor_rgb: c.jintArray, palette_rgb: c.jbyteArray) callconv(.c) void {
    _ = thiz;
    var fg_vals: [3]u8 = .{ 0, 0, 0 };
    var bg_vals: [3]u8 = .{ 0, 0, 0 };
    var cursor_vals: [3]u8 = .{ 0, 0, 0 };
    var palette_vals: [256 * 3]u8 = @splat(0);
    var has_fg = false;
    var has_bg = false;
    var has_cursor = false;
    var has_palette = false;

    if (fg_rgb != null and env.*.*.GetArrayLength.?(env, fg_rgb) >= 3) {
        var is_copy: c.jboolean = c.JNI_FALSE;
        const values = env.*.*.GetIntArrayElements.?(env, fg_rgb, &is_copy);
        if (values != null) {
            fg_vals = .{ @intCast(@max(0, @min(255, values[0]))), @intCast(@max(0, @min(255, values[1]))), @intCast(@max(0, @min(255, values[2]))) };
            has_fg = true;
            env.*.*.ReleaseIntArrayElements.?(env, fg_rgb, values, c.JNI_ABORT);
        }
    }
    if (bg_rgb != null and env.*.*.GetArrayLength.?(env, bg_rgb) >= 3) {
        var is_copy: c.jboolean = c.JNI_FALSE;
        const values = env.*.*.GetIntArrayElements.?(env, bg_rgb, &is_copy);
        if (values != null) {
            bg_vals = .{ @intCast(@max(0, @min(255, values[0]))), @intCast(@max(0, @min(255, values[1]))), @intCast(@max(0, @min(255, values[2]))) };
            has_bg = true;
            env.*.*.ReleaseIntArrayElements.?(env, bg_rgb, values, c.JNI_ABORT);
        }
    }
    if (cursor_rgb != null and env.*.*.GetArrayLength.?(env, cursor_rgb) >= 3) {
        var is_copy: c.jboolean = c.JNI_FALSE;
        const values = env.*.*.GetIntArrayElements.?(env, cursor_rgb, &is_copy);
        if (values != null) {
            cursor_vals = .{ @intCast(@max(0, @min(255, values[0]))), @intCast(@max(0, @min(255, values[1]))), @intCast(@max(0, @min(255, values[2]))) };
            has_cursor = true;
            env.*.*.ReleaseIntArrayElements.?(env, cursor_rgb, values, c.JNI_ABORT);
        }
    }
    if (palette_rgb != null and env.*.*.GetArrayLength.?(env, palette_rgb) >= 256 * 3) {
        var is_copy: c.jboolean = c.JNI_FALSE;
        const bytes = env.*.*.GetByteArrayElements.?(env, palette_rgb, &is_copy);
        if (bytes != null) {
            @memcpy(palette_vals[0 .. 256 * 3], @as([*]u8, @ptrCast(bytes))[0 .. 256 * 3]);
            has_palette = true;
            env.*.*.ReleaseByteArrayElements.?(env, palette_rgb, bytes, c.JNI_ABORT);
        }
    }

    abyssh_apply_default_colors(handle, has_fg, &fg_vals[0], has_bg, &bg_vals[0], has_cursor, &cursor_vals[0], has_palette, &palette_vals[0]);
}

fn writeIntLe(comptime T: type, buffer: []u8, offset: usize, value: T) void {
    std.mem.writeInt(T, buffer[offset..][0..@sizeOf(T)], value, .little);
}

fn resolvedStyle(render_cell: ghostty.RenderState.Cell) ghostty.Style {
    return if (render_cell.raw.style_id != 0) render_cell.style else .{};
}

fn resolvedCodepoint(render_cell: ghostty.RenderState.Cell) u32 {
    if (render_cell.raw.wide == .spacer_tail or render_cell.raw.wide == .spacer_head) return 32;

    // page.Cell.codepoint() is always the base codepoint for this cell.
    // For .codepoint_grapheme cells, render_cell.grapheme stores only the
    // appended codepoints, so taking grapheme[0] would drop the base
    // character (e.g. keycaps would lose the digit and ZWJ chains could
    // degrade to U+200D as the visible codepoint).
    const cp = render_cell.raw.codepoint();
    if (cp == KITTY_PLACEHOLDER_CP) return 32;
    return if (cp == 0) 32 else cp;
}

fn cellHasExtras(render_cell: ghostty.RenderState.Cell) bool {
    if (render_cell.raw.wide == .spacer_tail or render_cell.raw.wide == .spacer_head) return false;
    // Placeholder cells carry row/column diacritics as grapheme extras; drop
    // them so the combining marks aren't painted (see KITTY_PLACEHOLDER_CP).
    if (render_cell.raw.codepoint() == KITTY_PLACEHOLDER_CP) return false;
    return render_cell.raw.content_tag == .codepoint_grapheme and render_cell.grapheme.len > 0;
}

/// Builds a text snapshot with the rows that changed since the last one, or
/// with every row when `full_requested` is set, the size or colors changed,
/// or libghostty asks for a full redraw. Consumes the render state's dirty
/// flags, so the caller must pass `full_requested` whenever it lost the
/// previous snapshot.
fn abyssh_build_text_snapshot(handle: c.jlong, full_requested: bool, out_size: [*c]usize) ?[*]u8 {
    const terminal = abysshFromHandle(handle) orelse return null;
    if (out_size == null) return null;

    update_render_state(terminal);

    const cols: usize = terminal.render_state.cols;
    const rows: usize = terminal.render_state.rows;

    const colors: SnapshotColors = .{
        .background = terminal.render_state.colors.background,
        .foreground = terminal.render_state.colors.foreground,
        .palette = terminal.render_state.colors.palette,
    };
    const colors_changed = if (terminal.snapshot_colors) |previous| !std.meta.eql(previous, colors) else true;
    const full = full_requested or colors_changed or terminal.render_state.dirty == .full;

    const row_slice = terminal.render_state.row_data.slice();
    const row_cells = row_slice.items(.cells);
    const row_dirty = row_slice.items(.dirty);
    var row_count: usize = 0;
    for (row_dirty[0..rows]) |dirty| {
        if (full or dirty) row_count += 1;
    }

    const header_size = SNAPSHOT_HEADER_I32_COUNT * @sizeOf(i32);
    const index_size = row_count * @sizeOf(i32);
    const grid_size = row_count * cols * SNAPSHOT_CELL_SIZE_BYTES;
    const cells_offset = header_size + index_size;
    const base_total_size = cells_offset + grid_size;

    var buffer = resetListSize(&terminal.snapshot_buffer, base_total_size) orelse return null;

    writeIntLe(i32, buffer[0..base_total_size], 0, @intCast(cols));
    writeIntLe(i32, buffer[0..base_total_size], 4, @intCast(rows));
    writeIntLe(i32, buffer[0..base_total_size], 8, if (terminal.render_state.cursor.viewport) |cursor| cursor.x else -1);
    writeIntLe(i32, buffer[0..base_total_size], 12, if (terminal.render_state.cursor.viewport) |cursor| cursor.y else -1);
    writeIntLe(i32, buffer[0..base_total_size], 16, if (terminal.render_state.cursor.visible and terminal.render_state.cursor.viewport != null) 1 else 0);
    writeIntLe(i32, buffer[0..base_total_size], 20, terminal.render_state.colors.background.r);
    writeIntLe(i32, buffer[0..base_total_size], 24, terminal.render_state.colors.background.g);
    writeIntLe(i32, buffer[0..base_total_size], 28, terminal.render_state.colors.background.b);
    writeIntLe(i32, buffer[0..base_total_size], 32, terminal.render_state.colors.foreground.r);
    writeIntLe(i32, buffer[0..base_total_size], 36, terminal.render_state.colors.foreground.g);
    writeIntLe(i32, buffer[0..base_total_size], 40, terminal.render_state.colors.foreground.b);
    // extras_offset gets patched after we know whether extras exist.
    writeIntLe(i32, buffer[0..base_total_size], 44, 0);
    // viewport_scroll_y: stable screen.y of the content currently at
    // viewport row 0. The host subtracts this across snapshots to remap a
    // selection anchor that must track content, not screen position.
    const viewport_scroll_y: i32 = blk: {
        const pages = &terminal.terminal.screens.active.pages;
        const vp_top = pages.pointFromPin(.screen, pages.getTopLeft(.viewport)) orelse break :blk 0;
        break :blk @intCast(vp_top.screen.y);
    };
    writeIntLe(i32, buffer[0..base_total_size], 48, viewport_scroll_y);
    // app_handles_selection_drag: 1 only for drag-reporting mouse modes
    // (DECSET 1002/1003). Click-only mouse modes still allow the host to keep
    // its own long-press selection behavior.
    const app_handles_selection_drag: i32 = if (appHandlesSelectionDrag(terminal.terminal.flags.mouse_event)) 1 else 0;
    writeIntLe(i32, buffer[0..base_total_size], 52, app_handles_selection_drag);
    const cursor_style: i32 = switch (terminal.render_state.cursor.visual_style) {
        .block => 0,
        .bar => 1,
        .underline => 2,
        .block_hollow => 3,
    };
    writeIntLe(i32, buffer[0..base_total_size], 56, cursor_style);
    const app_tracks_mouse: i32 = if (terminal.terminal.flags.mouse_event != .none) 1 else 0;
    writeIntLe(i32, buffer[0..base_total_size], 60, app_tracks_mouse);
    // Ghostty's default blink is off, so the mode is on only when the app asked
    // for a blinking cursor.
    const cursor_blink: i32 = if (terminal.terminal.modes.get(.cursor_blinking))
        1
    else if (terminal.terminal.cursor.is_default)
        2
    else
        0;
    writeIntLe(i32, buffer[0..base_total_size], 64, cursor_blink);
    writeIntLe(i32, buffer[0..base_total_size], 68, @intCast(row_count));

    // The dirty flags are consumed from here on: a failure below returns
    // null, and the host then asks for a full snapshot.
    terminal.snapshot_colors = colors;
    terminal.render_state.dirty = .false;

    terminal.snapshot_extras_scratch.clearRetainingCapacity();
    var extras_records: usize = 0;

    var slot: usize = 0;
    for (row_cells[0..rows], row_dirty[0..rows], 0..) |cells, *dirty, y| {
        if (!full and !dirty.*) continue;
        dirty.* = false;
        writeIntLe(i32, buffer[0..base_total_size], header_size + slot * @sizeOf(i32), @intCast(y));
        const row_base = cells_offset + slot * cols * SNAPSHOT_CELL_SIZE_BYTES;
        slot += 1;

        const cell_slice = cells.slice();
        const render_cells = cell_slice.items(.raw);
        const graphemes = cell_slice.items(.grapheme);
        const styles = cell_slice.items(.style);
        var x: usize = 0;
        while (x < cols) : (x += 1) {
            const base = row_base + x * SNAPSHOT_CELL_SIZE_BYTES;
            const this_index = y * cols + x;

            const render_cell: ghostty.RenderState.Cell = .{
                .raw = render_cells[x],
                .grapheme = graphemes[x],
                .style = styles[x],
            };
            const style = resolvedStyle(render_cell);
            const fg = style.fg(.{
                .default = terminal.render_state.colors.foreground,
                .palette = &terminal.render_state.colors.palette,
            });
            const bg = style.bg(&render_cell.raw, &terminal.render_state.colors.palette) orelse terminal.render_state.colors.background;

            var flags: u8 = 0;
            if (style.flags.bold) flags |= 1 << 0;
            if (style.flags.italic) flags |= 1 << 1;
            if (style.flags.inverse) flags |= 1 << 3;
            if (style.flags.blink) flags |= 1 << 4;
            if (style.flags.faint) flags |= 1 << 5;
            if (render_cell.raw.wide == .spacer_tail or render_cell.raw.wide == .spacer_head) {
                flags |= CELL_FLAG_SPACER;
            }

            if (cellHasExtras(render_cell)) {
                flags |= CELL_FLAG_HAS_GRAPHEME;
                std.debug.assert(this_index <= std.math.maxInt(u32));
                std.debug.assert(render_cell.grapheme.len <= std.math.maxInt(u32));
                terminal.snapshot_extras_scratch.append(allocator, @intCast(this_index)) catch return null;
                terminal.snapshot_extras_scratch.append(allocator, @intCast(render_cell.grapheme.len)) catch return null;
                for (render_cell.grapheme) |cp| {
                    terminal.snapshot_extras_scratch.append(allocator, @intCast(cp)) catch return null;
                }
                extras_records += 1;
            }

            const serialized_cp = resolvedCodepoint(render_cell);
            writeIntLe(i32, buffer[0..base_total_size], base, @intCast(serialized_cp));
            buffer[base + 4] = fg.r;
            buffer[base + 5] = fg.g;
            buffer[base + 6] = fg.b;
            buffer[base + 7] = bg.r;
            buffer[base + 8] = bg.g;
            buffer[base + 9] = bg.b;
            buffer[base + 10] = flags;

            var decoration: u8 = @backingInt(style.flags.underline);
            if (style.flags.strikethrough) decoration |= DECORATION_STRIKETHROUGH;
            if (style.flags.overline) decoration |= DECORATION_OVERLINE;
            const underline_color = style.underlineColor(&terminal.render_state.colors.palette);
            if (underline_color != null) decoration |= DECORATION_UNDERLINE_COLOR;
            const ul: ghostty.color.RGB = underline_color orelse .{ .r = 0, .g = 0, .b = 0 };
            buffer[base + 11] = decoration;
            buffer[base + 12] = ul.r;
            buffer[base + 13] = ul.g;
            buffer[base + 14] = ul.b;
        }
    }
    std.debug.assert(slot == row_count);

    if (extras_records == 0) {
        out_size.* = base_total_size;
        return buffer;
    }

    // Extras section layout:
    //   u32 record_count
    //   For each record:
    //     u32 cell_index
    //     u32 count
    //     u32[count] codepoints
    const extras_offset: usize = base_total_size;
    const extras_size: usize = @sizeOf(u32) + terminal.snapshot_extras_scratch.items.len * @sizeOf(u32);
    const total_size = base_total_size + extras_size;

    buffer = ensureListSize(&terminal.snapshot_buffer, total_size) orelse return null;
    writeIntLe(i32, buffer[0..total_size], 44, @intCast(extras_offset));

    var write_ptr: usize = extras_offset;
    writeIntLe(u32, buffer[0..total_size], write_ptr, @intCast(extras_records));
    write_ptr += @sizeOf(u32);

    for (terminal.snapshot_extras_scratch.items) |word| {
        writeIntLe(u32, buffer[0..total_size], write_ptr, word);
        write_ptr += @sizeOf(u32);
    }

    std.debug.assert(write_ptr == total_size);

    out_size.* = total_size;
    return buffer;
}

fn allocRgba(pixel_count: usize) ?[]u8 {
    return allocator.alloc(u8, pixel_count * 4) catch null;
}

fn prepareImageData(image_id: u32, image: ghostty.kitty.graphics.Image) ?PreparedImageData {
    // renderData is the displayed frame of an animation, or the image itself.
    const pixels = image.renderData().bytes() orelse return null;
    var data_ptr: [*c]const u8 = if (pixels.len == 0) null else pixels.ptr;
    var data_len: usize = pixels.len;
    var img_w = image.width;
    var img_h = image.height;
    var free_mode: ImageFreeMode = .none;
    var expected_len: usize = @as(usize, img_w) * @as(usize, img_h) * 4;
    const pixel_count = @as(usize, img_w) * @as(usize, img_h);

    switch (image.format) {
        .rgb => {
            const rgb_len = @as(usize, img_w) * @as(usize, img_h) * 3;
            if (data_ptr == null or data_len < rgb_len) {
                log.warn("kitty placement skipped image_id={} reason=short_rgb data_len={} need={}", .{ image_id, data_len, rgb_len });
                return null;
            }
            const rgba = allocRgba(pixel_count) orelse return null;
            var i: usize = 0;
            var j: usize = 0;
            while (i < rgb_len) : ({
                i += 3;
                j += 4;
            }) {
                rgba[j + 0] = data_ptr[i + 0];
                rgba[j + 1] = data_ptr[i + 1];
                rgba[j + 2] = data_ptr[i + 2];
                rgba[j + 3] = 0xff;
            }
            data_ptr = rgba.ptr;
            data_len = expected_len;
            free_mode = .malloc_buf;
        },
        .gray => {
            const gray_len = @as(usize, img_w) * @as(usize, img_h);
            if (data_ptr == null or data_len < gray_len) {
                log.warn("kitty placement skipped image_id={} reason=short_gray data_len={} need={}", .{ image_id, data_len, gray_len });
                return null;
            }
            const rgba = allocRgba(pixel_count) orelse return null;
            var i: usize = 0;
            var j: usize = 0;
            while (i < gray_len) : ({
                i += 1;
                j += 4;
            }) {
                const g = data_ptr[i];
                rgba[j + 0] = g;
                rgba[j + 1] = g;
                rgba[j + 2] = g;
                rgba[j + 3] = 0xff;
            }
            data_ptr = rgba.ptr;
            data_len = expected_len;
            free_mode = .malloc_buf;
        },
        .gray_alpha => {
            const ga_len = @as(usize, img_w) * @as(usize, img_h) * 2;
            if (data_ptr == null or data_len < ga_len) {
                log.warn("kitty placement skipped image_id={} reason=short_gray_alpha data_len={} need={}", .{ image_id, data_len, ga_len });
                return null;
            }
            const rgba = allocRgba(pixel_count) orelse return null;
            var i: usize = 0;
            var j: usize = 0;
            while (i < ga_len) : ({
                i += 2;
                j += 4;
            }) {
                const g = data_ptr[i];
                rgba[j + 0] = g;
                rgba[j + 1] = g;
                rgba[j + 2] = g;
                rgba[j + 3] = data_ptr[i + 1];
            }
            data_ptr = rgba.ptr;
            data_len = expected_len;
            free_mode = .malloc_buf;
        },
        .png => {
            if (data_ptr == null or data_len == 0) {
                log.warn("kitty placement skipped image_id={} reason=empty_png", .{image_id});
                return null;
            }
            var png_w: u32 = 0;
            var png_h: u32 = 0;
            const rgba = zignal_png.decodePng(data_ptr, data_len, max_kitty_image_pixels, max_image_side.load(.monotonic), &png_w, &png_h) orelse return null;
            if (png_w == 0 or png_h == 0) {
                zignal_png.freePixels(rgba, png_w, png_h);
                log.warn("kitty placement skipped image_id={} reason=png_decode_zero", .{image_id});
                return null;
            }
            img_w = png_w;
            img_h = png_h;
            expected_len = @as(usize, img_w) * @as(usize, img_h) * 4;
            data_ptr = rgba;
            data_len = expected_len;
            free_mode = .zignal;
        },
        .rgba => {
            if (data_ptr == null or data_len < expected_len) {
                log.warn("kitty placement skipped image_id={} reason=short_rgba data_len={} need={}", .{ image_id, data_len, expected_len });
                return null;
            }
        },
    }

    if (data_ptr == null or data_len < expected_len) {
        log.warn("kitty placement skipped image_id={} reason=short_final data_len={} need={}", .{ image_id, data_len, expected_len });
        return null;
    }

    return .{
        .data_ptr = data_ptr,
        .data_len = expected_len,
        .img_w = img_w,
        .img_h = img_h,
        .free_mode = free_mode,
    };
}

fn containsGeneration(generations: []const u64, generation: u64) bool {
    return std.mem.indexOfScalar(u64, generations, generation) != null;
}

/// Builds the image snapshot: one record per placement. Each image generation that
/// isn't in `cached` and that no earlier record carries gets a new hardware buffer,
/// stored in `buffers`, and its record holds the buffer's index. A unicode placeholder
/// image yields a placement per row, and a snapshot is taken on every frame, so without
/// this each image would be copied once per row per frame.
fn buildImageSnapshot(env: *c.JNIEnv, handle: c.jlong, cached: []const u64, buffers: c.jobjectArray, out_size: *usize) ?[*]u8 {
    const terminal = abysshFromHandle(handle) orelse return null;
    const buffer_slots: usize = @intCast(@max(env.*.*.GetArrayLength.?(env, buffers), 0));
    var sent: [MAX_KITTY_IMAGES]u64 = undefined;
    var sent_count: usize = 0;

    // RenderState resolves every kitty placement to viewport cells: fixed,
    // relative (P=/Q=), and unicode placeholder runs, one per row.
    update_render_state(terminal);
    const storage = &terminal.terminal.screens.active.kitty_images;
    var placements: [MAX_KITTY_IMAGES]PlacementInfo = undefined;
    var count: usize = 0;
    var it = terminal.render_state.imagePlacementIterator();
    while (count < MAX_KITTY_IMAGES) {
        const placement = it.next() orelse break;
        switch (placement.protocol) {
            .kitty => {},
        }
        const image = storage.imageById(placement.image_id) orelse continue;
        const generation = image.generation;
        var img_w = image.width;
        var img_h = image.height;
        const known = containsGeneration(cached, generation) or containsGeneration(sent[0..sent_count], generation);
        const buffer_index: i32 = if (known) blk: {
            // Pixels still loading (an animation frame in flight) aren't drawable yet.
            if (image.renderData().bytes() == null) continue;
            break :blk -1;
        } else blk: {
            if (sent_count >= buffer_slots) continue;
            const data = prepareImageData(placement.image_id, image) orelse continue;
            defer freePreparedImageData(data);
            const hardware_buffer = hardware_image.newHardwareBuffer(env, data.data_ptr[0..data.data_len], data.img_w, data.img_h);
            if (hardware_buffer == null) continue;
            env.*.*.SetObjectArrayElement.?(env, buffers, @intCast(sent_count), hardware_buffer);
            env.*.*.DeleteLocalRef.?(env, hardware_buffer);
            img_w = data.img_w;
            img_h = data.img_h;
            sent[sent_count] = generation;
            sent_count += 1;
            break :blk @intCast(sent_count - 1);
        };
        placements[count] = .{
            .cell_col = placement.x,
            .cell_row = placement.y,
            .cell_x_offset = placement.offset_x,
            .cell_y_offset = placement.offset_y,
            .dest_w = placement.width,
            .dest_h = placement.height,
            .src_x = placement.source_x,
            .src_y = placement.source_y,
            .src_w = placement.source_width,
            .src_h = placement.source_height,
            .img_w = img_w,
            .img_h = img_h,
            .generation = generation,
            .buffer_index = buffer_index,
        };
        count += 1;
    }

    if (count == 0) {
        out_size.* = 0;
        return null;
    }

    const total: usize = 4 + count * IMAGE_HEADER_BYTES;
    const buf = resetListSize(&terminal.image_snapshot_buffer, total) orelse return null;
    writeIntLe(i32, buf[0..total], 0, @intCast(count));
    var offset: usize = 4;
    for (placements[0..count]) |p| {
        writeIntLe(i32, buf[0..total], offset + 0, p.cell_col);
        writeIntLe(i32, buf[0..total], offset + 4, p.cell_row);
        writeIntLe(u32, buf[0..total], offset + 8, p.cell_x_offset);
        writeIntLe(u32, buf[0..total], offset + 12, p.cell_y_offset);
        writeIntLe(u32, buf[0..total], offset + 16, p.dest_w);
        writeIntLe(u32, buf[0..total], offset + 20, p.dest_h);
        writeIntLe(u32, buf[0..total], offset + 24, p.src_x);
        writeIntLe(u32, buf[0..total], offset + 28, p.src_y);
        writeIntLe(u32, buf[0..total], offset + 32, p.src_w);
        writeIntLe(u32, buf[0..total], offset + 36, p.src_h);
        writeIntLe(u32, buf[0..total], offset + 40, p.img_w);
        writeIntLe(u32, buf[0..total], offset + 44, p.img_h);
        writeIntLe(u64, buf[0..total], offset + 48, p.generation);
        writeIntLe(i32, buf[0..total], offset + 56, p.buffer_index);
        offset += IMAGE_HEADER_BYTES;
    }

    out_size.* = total;
    return buf;
}

fn freePreparedImageData(data: PreparedImageData) void {
    switch (data.free_mode) {
        .malloc_buf => allocator.free(@constCast(data.data_ptr[0..data.data_len])),
        .zignal => zignal_png.freePixels(@ptrCast(@constCast(data.data_ptr)), data.img_w, data.img_h),
        .none => {},
    }
}

fn ghosttyMouseEncodeOptions(terminal: *AbysshTerminal, any_button_pressed: bool, track_last_cell: bool, last_cell: *?ghostty.point.Coordinate) ghostty.input.MouseEncodeOptions {
    var opts = ghostty.input.MouseEncodeOptions{
        .event = terminal.terminal.flags.mouse_event,
        .format = terminal.terminal.flags.mouse_format,
        .size = .{
            .screen = .{
                .width = terminal.mouse_size.screen_width,
                .height = terminal.mouse_size.screen_height,
            },
            .cell = .{
                .width = @max(terminal.mouse_size.cell_width, 1),
                .height = @max(terminal.mouse_size.cell_height, 1),
            },
            .padding = .{
                .top = terminal.mouse_size.padding_top,
                .bottom = terminal.mouse_size.padding_bottom,
                .left = terminal.mouse_size.padding_left,
                .right = terminal.mouse_size.padding_right,
            },
        },
        .any_button_pressed = any_button_pressed,
    };
    if (track_last_cell) opts.last_cell = last_cell;
    return opts;
}

fn abyssh_poll_title_ptr(handle: c.jlong) ?[*:0]const u8 {
    const terminal = abysshFromHandle(handle) orelse return null;
    if (!terminal.title_dirty) return null;
    terminal.title_dirty = false;
    return if (terminal.title) |title| @ptrCast(title) else "";
}

fn abyssh_poll_pwd_ptr(handle: c.jlong) ?[*:0]const u8 {
    const terminal = abysshFromHandle(handle) orelse return null;
    if (!terminal.pwd_dirty) return null;
    terminal.pwd_dirty = false;
    return if (terminal.pwd) |pwd| @ptrCast(pwd) else "";
}

fn abyssh_poll_clipboard(handle: c.jlong) ?[]const u8 {
    const terminal = abysshFromHandle(handle) orelse return null;
    if (!terminal.clipboard_dirty) return null;
    terminal.clipboard_dirty = false;
    return if (terminal.clipboard) |clipboard| clipboard[0..terminal.clipboard_len] else &.{};
}

fn abyssh_drain_bell_count(handle: c.jlong) c.jint {
    const terminal = abysshFromHandle(handle) orelse return 0;
    const count = terminal.bell_count;
    terminal.bell_count = 0;
    return @intCast(count);
}

fn appendU32Be(list: *std.ArrayList(u8), value: u32) !void {
    try list.appendSlice(allocator, &.{
        @intCast(value >> 24 & 0xff),
        @intCast(value >> 16 & 0xff),
        @intCast(value >> 8 & 0xff),
        @intCast(value & 0xff),
    });
}

/// Drains the pending notifications as count plus big-endian length-prefixed
/// UTF-8 title and body pairs, or null when none are pending. A failed append
/// keeps the notifications it did not encode queued.
fn abyssh_drain_notifications(handle: c.jlong) ?[]u8 {
    const terminal = abysshFromHandle(handle) orelse return null;
    if (terminal.notification_count == 0) return null;
    var out: std.ArrayList(u8) = .empty;
    appendU32Be(&out, @intCast(terminal.notification_count)) catch {
        out.deinit(allocator);
        return null;
    };
    while (terminal.notification_count > 0) {
        const notification = terminal.notifications[terminal.notification_head].?;
        appendU32Be(&out, @intCast(notification.title.len)) catch break;
        out.appendSlice(allocator, notification.title) catch break;
        appendU32Be(&out, @intCast(notification.body.len)) catch break;
        out.appendSlice(allocator, notification.body) catch break;
        freeNotification(notification);
        terminal.notifications[terminal.notification_head] = null;
        terminal.notification_head = (terminal.notification_head + 1) % MAX_NOTIFICATIONS;
        terminal.notification_count -= 1;
    }
    return out.toOwnedSlice(allocator) catch {
        out.deinit(allocator);
        return null;
    };
}

fn abyssh_apply_default_colors(handle: c.jlong, has_fg: bool, fg: [*c]const u8, has_bg: bool, bg: [*c]const u8, has_cursor: bool, cursor: [*c]const u8, has_palette: bool, palette: [*c]const u8) void {
    const terminal = abysshFromHandle(handle) orelse return;

    terminal.terminal.colors.foreground = if (has_fg) ghostty.color.DynamicRGB.init(rgbFromBytes(fg)) else .unset;
    terminal.terminal.colors.background = if (has_bg) ghostty.color.DynamicRGB.init(rgbFromBytes(bg)) else .unset;
    terminal.terminal.colors.cursor = if (has_cursor) ghostty.color.DynamicRGB.init(rgbFromBytes(cursor)) else .unset;
    if (has_palette) {
        var colors: ghostty.color.Palette = undefined;
        for (0..256) |i| {
            const off = i * 3;
            colors[i] = .{ .r = palette[off], .g = palette[off + 1], .b = palette[off + 2] };
        }
        const palette_new = ghostty.color.DynamicPalette.init(allocator, colors) catch return;
        terminal.terminal.colors.palette.deinit(allocator);
        terminal.terminal.colors.palette = palette_new;
    } else {
        terminal.terminal.colors.palette.deinit(allocator);
        terminal.terminal.colors.palette = .default;
    }

    update_render_state(terminal);
}

fn abyssh_set_color_scheme(handle: c.jlong, scheme: c.jint) void {
    const terminal = abysshFromHandle(handle) orelse return;
    terminal.color_scheme = if (scheme == 0) .light else .dark;
    terminal.color_scheme_set = true;
}

fn abyssh_set_mouse_encoding_size(handle: c.jlong, screen_width: c.jint, screen_height: c.jint, cell_width: c.jint, cell_height: c.jint, padding_top: c.jint, padding_bottom: c.jint, padding_left: c.jint, padding_right: c.jint) void {
    const terminal = abysshFromHandle(handle) orelse return;
    terminal.mouse_size = .{
        .screen_width = @intCast(clampI32(screen_width, 1, 1)),
        .screen_height = @intCast(clampI32(screen_height, 1, 1)),
        .cell_width = @intCast(clampI32(cell_width, 1, 1)),
        .cell_height = @intCast(clampI32(cell_height, 1, 1)),
        .padding_top = @intCast(clampI32(padding_top, 0, 0)),
        .padding_bottom = @intCast(clampI32(padding_bottom, 0, 0)),
        .padding_left = @intCast(clampI32(padding_left, 0, 0)),
        .padding_right = @intCast(clampI32(padding_right, 0, 0)),
    };
    terminal.mouse_size_set = true;
}

fn abyssh_write_remote(handle: c.jlong, data_ptr: [*c]const u8, data_len: usize) void {
    const terminal = abysshFromHandle(handle) orelse return;
    if (data_ptr == null or data_len == 0) return;
    const data = data_ptr[0..data_len];
    terminal.kitty.feed(data);
    if (terminal.kitty.takeResponses()) |response| {
        defer allocator.free(response);
        appendPtyWrite(terminal, response);
    }
    terminal.stream.nextSlice(data);
    update_render_state(terminal);
}

fn abyssh_resize(handle: c.jlong, cols: c.jint, rows: c.jint, cell_width: c.jint, cell_height: c.jint) void {
    const terminal = abysshFromHandle(handle) orelse return;
    const new_cols: u16 = gridDimension(cols, max_grid_cols, terminal.cols);
    const new_rows: u16 = gridDimension(rows, max_grid_rows, terminal.rows);
    const new_cell_width: u32 = @intCast(clampI32(cell_width, 1, 1));
    const new_cell_height: u32 = @intCast(clampI32(cell_height, 1, 1));
    // resize also sets width_px/height_px and turns off synchronized output.
    terminal.terminal.resize(allocator, .{
        .cols = new_cols,
        .rows = new_rows,
        .cell_size_px = .{ .width = new_cell_width, .height = new_cell_height },
    }) catch return;
    terminal.cols = new_cols;
    terminal.rows = new_rows;
    terminal.cell_width = new_cell_width;
    terminal.cell_height = new_cell_height;

    // Emit a DEC 2048 in-band size report on resize. TUIs like Textual disable
    // their SIGWINCH fallback once mode 2048 is on and rely on this report.
    // Report form: ESC [ 48 ; rows ; cols ; height_px ; width_px t
    if (terminal.terminal.modes.get(.in_band_size_reports)) {
        var report_buf: [64]u8 = undefined;
        if (std.fmt.bufPrint(&report_buf, "\x1b[48;{d};{d};{d};{d}t", .{
            new_rows,
            new_cols,
            @as(u32, new_rows) * terminal.cell_height,
            @as(u32, new_cols) * terminal.cell_width,
        })) |report| {
            appendPtyWrite(terminal, report);
        } else |_| {}
    }

    update_render_state(terminal);
}

const max_wheel_events_per_scroll: usize = 16;
// Programs scroll several lines per wheel event (3 in Vim and Neovim), so
// one event per row would move the content three times as far as the finger,
// and a mouse wheel notch, which scrolls 3 rows, would send three events. It
// also queues three times the events. One event per this many rows keeps them
// in step.
const rows_per_wheel_event: i32 = 3;

/// The wheel events [delta] rows add up to, keeping the rows left over in
/// terminal.wheel_rows. Changing direction drops the rows left from the other way.
fn takeWheelEvents(terminal: *AbysshTerminal, delta: i32) i32 {
    const max_rows: i32 = @intCast(max_wheel_events_per_scroll * rows_per_wheel_event);
    if ((delta < 0) != (terminal.wheel_rows < 0)) terminal.wheel_rows = 0;
    terminal.wheel_rows += std.math.clamp(delta, -max_rows, max_rows);
    const events = @divTrunc(terminal.wheel_rows, rows_per_wheel_event);
    terminal.wheel_rows -= events * rows_per_wheel_event;
    return events;
}

/// Scrolls by [delta] rows, the way the terminal's program expects. Programs
/// that take the mouse get wheel events at ([x], [y]). Full-screen programs
/// without the mouse, such as less and man, get up and down arrow keys, as
/// xterm and Ghostty send in alternate scroll mode (1007). Anything else
/// scrolls the scrollback. A [momentum] step, from a fling after the finger
/// lifts, reaches a program capped, as scroll_momentum.zig describes, so a flick
/// never floods it with keys. Returns whether anything changed.
fn abyssh_scroll(handle: c.jlong, delta: c.jint, x: c.jfloat, y: c.jfloat, momentum: bool) bool {
    const terminal = abysshFromHandle(handle) orelse return false;
    if (delta == 0) return false;
    const now = time.monotonicMillis();
    if (!momentum) terminal.last_direct_scroll_ms = now;

    // Check if we're in alternate screen mode (used by vim, tmux, less, etc.)
    const alt_screen = terminal.terminal.modes.get(.alt_screen);
    const alt_screen_legacy = terminal.terminal.modes.get(.alt_screen_legacy);
    const alt_screen_1049 = terminal.terminal.modes.get(.alt_screen_save_cursor_clear_enter);
    const in_alt_screen = alt_screen or alt_screen_legacy or alt_screen_1049;

    // Check if mouse reporting is enabled (any mode other than none)
    const mouse_reporting_enabled = terminal.terminal.flags.mouse_event != .none;

    if (in_alt_screen or mouse_reporting_enabled) {
        const rows = if (momentum) scroll_momentum.rowsForProgram(delta, elapsedSince(terminal.last_direct_scroll_ms, now)) else delta;
        if (rows == 0) return false;
        const sent = if (mouse_reporting_enabled)
            sendWheelEvents(terminal, rows, x, y)
        else if (terminal.terminal.modes.get(.mouse_alternate_scroll))
            sendCursorKeys(terminal, rows)
        else
            false;
        if (!sent) return false;
    } else {
        terminal.terminal.scrollViewport(.{ .delta = @intCast(delta) });
    }

    update_render_state(terminal);
    return true;
}

/// The milliseconds from [since] to [now], or null when [since] is.
fn elapsedSince(since: ?u64, now: u64) ?u64 {
    const start = since orelse return null;
    return now -| start;
}

/// Wheel events for [delta] rows at ([x], [y]). Returns whether any were queued.
fn sendWheelEvents(terminal: *AbysshTerminal, delta: i32, x: f32, y: f32) bool {
    // Negative delta = scroll up (older content) → button 4.
    // Positive delta = scroll down (newer content) → button 5.
    const events = takeWheelEvents(terminal, delta);
    if (events == 0) return false;
    const button: u8 = if (events < 0) 4 else 5;
    // A fast swipe can cover many rows in one frame; cap the burst so
    // programs that parse input in chunks are not flooded.
    const scroll_count: usize = @min(@abs(events), max_wheel_events_per_scroll);

    // Use the gesture position so mouse-aware programs like tmux route the
    // wheel event to the pane under the user's finger.
    const max_x: f32 = @as(f32, @floatFromInt(@max(terminal.terminal.width_px, 1) - 1));
    const max_y: f32 = @as(f32, @floatFromInt(@max(terminal.terminal.height_px, 1) - 1));
    const scroll_x: f32 = @min(@max(x, 0), max_x);
    const scroll_y: f32 = @min(@max(y, 0), max_y);

    var buf: [max_wheel_events_per_scroll * 32]u8 = undefined;
    var len: usize = 0;
    var last_cell: ?ghostty.point.Coordinate = null;
    const opts = ghosttyMouseEncodeOptions(terminal, false, true, &last_cell);

    // Wheel buttons have no release: xterm and Ghostty send presses only.
    // Each event is encoded on its own and appended only when complete, so
    // a full buffer can never leave half a sequence in the output.
    var i: usize = 0;
    while (i < scroll_count) : (i += 1) {
        var event_buf: [32]u8 = undefined;
        var event_writer: std.Io.Writer = .fixed(&event_buf);
        const press_event: ghostty.input.MouseEncodeEvent = .{
            .action = .press,
            .button = @fromBackingInt(@intCast(button)),
            .mods = .{},
            .pos = .{ .x = scroll_x, .y = scroll_y },
        };
        ghostty.input.encodeMouse(&event_writer, press_event, opts) catch continue;
        const encoded = event_writer.buffered();
        if (encoded.len == 0 or len + encoded.len > buf.len) break;
        @memcpy(buf[len..][0..encoded.len], encoded);
        len += encoded.len;
    }

    if (len == 0) return false;
    appendPtyWrite(terminal, buf[0..len]);
    return true;
}

/// The most arrow keys one scroll sends, as many rows as the wheel events cap.
const max_cursor_keys_per_scroll: usize = max_wheel_events_per_scroll * rows_per_wheel_event;

/// One up or down arrow key per row of [delta], in the cursor key mode
/// (DECCKM) the program set, so less and man move with the finger.
fn sendCursorKeys(terminal: *AbysshTerminal, delta: i32) bool {
    const application = terminal.terminal.modes.get(.cursor_keys);
    const key: *const [3]u8 = if (delta < 0)
        (if (application) "\x1bOA" else "\x1b[A")
    else
        (if (application) "\x1bOB" else "\x1b[B");
    const count: usize = @min(@abs(delta), max_cursor_keys_per_scroll);
    var buf: [max_cursor_keys_per_scroll * 3]u8 = undefined;
    for (0..count) |i| @memcpy(buf[i * 3 ..][0..3], key);
    appendPtyWrite(terminal, buf[0 .. count * 3]);
    return true;
}

/// Scrolls the viewport to the active area, and returns whether it moved. Every key
/// calls this, and the view is nearly always there already, so the caller skips the
/// snapshot that would only delay the key and the echo after it.
fn abyssh_scroll_to_active(handle: c.jlong) bool {
    const terminal = abysshFromHandle(handle) orelse return false;
    if (terminal.terminal.screens.active.pages.viewport == .active) return false;
    terminal.terminal.scrollViewport(.{ .bottom = {} });
    update_render_state(terminal);
    return true;
}

fn viewportCellToPin(terminal: *AbysshTerminal, vp_x: u32, vp_y: u32) ?ghostty.Pin {
    const pages = &terminal.terminal.screens.active.pages;
    const vp_top_point = pages.pointFromPin(.screen, pages.getTopLeft(.viewport)) orelse return null;
    return pages.pin(.{ .screen = .{
        .x = @as(u16, @intCast(vp_x)),
        .y = vp_top_point.screen.y + vp_y,
    } });
}

/// Resolve an absolute screen-space cell index (screen.y * cols + screen.x)
/// to a pin, without adding the viewport top offset. Used for content-tracking
/// selections that span off-screen scrollback.
fn screenCellToPin(terminal: *AbysshTerminal, screen_cell: i64) ?ghostty.Pin {
    if (screen_cell < 0) return null;
    const cols: i64 = @intCast(terminal.render_state.cols);
    if (cols <= 0) return null;
    const screen_x: u32 = @intCast(@rem(screen_cell, cols));
    const screen_y: u32 = @intCast(@divTrunc(screen_cell, cols));
    const pages = &terminal.terminal.screens.active.pages;
    return pages.pin(.{ .screen = .{
        .x = @as(u16, @intCast(screen_x)),
        .y = @intCast(screen_y),
    } });
}

/// The text between two pins, or with `rectangle` of the block they are opposite
/// corners of.
fn selectionTextFromPins(
    terminal: *AbysshTerminal,
    start_pin: ghostty.Pin,
    end_pin: ghostty.Pin,
    rectangle: bool,
    alloc: std.mem.Allocator,
) ![:0]const u8 {
    const sel = ghostty.Selection.init(start_pin, end_pin, rectangle);
    defer sel.deinit(terminal.terminal.screens.active);
    return terminal.terminal.screens.active.selectionString(alloc, .{
        .sel = sel,
        .trim = true,
    });
}

export fn Java_io_github_andreacovelli_abyssh_service_terminal_GhosttyBridge_nativeFormatSelectionRange(
    env: *c.JNIEnv,
    thiz: c.jobject,
    handle: c.jlong,
    start_cell: c.jint,
    end_cell: c.jint,
    rectangle: c.jboolean,
) callconv(.c) c.jstring {
    _ = thiz;
    const terminal = abysshFromHandle(handle) orelse return null;
    const cols: c.jint = @intCast(terminal.render_state.cols);
    if (cols <= 0) return null;

    const start_x: u32 = @intCast(@max(0, @rem(start_cell, cols)));
    const start_y: u32 = @intCast(@max(0, @divTrunc(start_cell, cols)));
    const end_x: u32 = @intCast(@max(0, @rem(end_cell, cols)));
    const end_y: u32 = @intCast(@max(0, @divTrunc(end_cell, cols)));

    const start_pin = viewportCellToPin(terminal, start_x, start_y) orelse return null;
    const end_pin = viewportCellToPin(terminal, end_x, end_y) orelse return null;

    const text = selectionTextFromPins(terminal, start_pin, end_pin, rectangle != 0, allocator) catch return null;
    defer allocator.free(text);
    return jniNewString(env, text);
}

/// Like nativeFormatSelectionRange but takes absolute screen-space cell
/// indices (screen.y * cols + screen.x) instead of viewport-space ones.
/// Used for content-tracking selections that span off-screen scrollback —
/// the host converts viewport-space to screen-space via viewportScrollY so
/// the full selected range (including scrolled-away content) is extracted.
export fn Java_io_github_andreacovelli_abyssh_service_terminal_GhosttyBridge_nativeFormatSelectionScreenRange(
    env: *c.JNIEnv,
    thiz: c.jobject,
    handle: c.jlong,
    start_screen_cell: c.jint,
    end_screen_cell: c.jint,
    rectangle: c.jboolean,
) callconv(.c) c.jstring {
    _ = thiz;
    const terminal = abysshFromHandle(handle) orelse return null;
    if (terminal.render_state.cols <= 0) return null;

    const start_pin = screenCellToPin(terminal, start_screen_cell) orelse return null;
    const end_pin = screenCellToPin(terminal, end_screen_cell) orelse return null;

    const text = selectionTextFromPins(terminal, start_pin, end_pin, rectangle != 0, allocator) catch return null;
    defer allocator.free(text);
    return jniNewString(env, text);
}

// Cap on matches returned to the host, so a one-letter query over a long
// scrollback stays cheap to copy and draw.
const MAX_SEARCH_MATCHES: usize = 2000;

/// Finds `query` in the active screen, scrollback included. Matching ignores
/// ASCII case. Returns 1 when there were more than MAX_SEARCH_MATCHES matches
/// and 0 otherwise, then the matches newest first, four ints each: start screen
/// row, start column, end screen row, end column (end inclusive). Screen rows
/// count from the oldest scrollback row, like viewport_scroll_y. Returns an
/// empty array when the search fails.
export fn Java_io_github_andreacovelli_abyssh_service_terminal_GhosttyBridge_nativeSearch(
    env: *c.JNIEnv,
    thiz: c.jobject,
    handle: c.jlong,
    query_jstring: c.jstring,
) callconv(.c) c.jintArray {
    _ = thiz;
    const terminal = abysshFromHandle(handle) orelse return jni_util.newIntArray(env, &.{});
    if (query_jstring == null) return jni_util.newIntArray(env, &.{});
    const query = jni_string.dupUtf8(env, allocator, query_jstring) orelse return jni_util.newIntArray(env, &.{});
    defer allocator.free(query);
    if (query.len == 0) return jni_util.newIntArray(env, &.{});

    const screen = terminal.terminal.screens.active;
    var search = ghostty.search.Screen.init(allocator, screen, query) catch return jni_util.newIntArray(env, &.{});
    defer search.deinit();
    search.searchAll() catch return jni_util.newIntArray(env, &.{});
    const found = search.matches(allocator) catch return jni_util.newIntArray(env, &.{});
    defer allocator.free(found);

    const count = @min(found.len, MAX_SEARCH_MATCHES);
    const out = allocator.alloc(c.jint, 1 + count * 4) catch return jni_util.newIntArray(env, &.{});
    defer allocator.free(out);
    out[0] = @intFromBool(found.len > MAX_SEARCH_MATCHES);
    var n: usize = 0;
    for (found[0..count]) |hl| {
        const start = screen.pages.pointFromPin(.screen, hl.startPin()) orelse continue;
        const end = screen.pages.pointFromPin(.screen, hl.endPin()) orelse continue;
        const at = 1 + n * 4;
        out[at + 0] = @intCast(start.screen.y);
        out[at + 1] = @intCast(start.screen.x);
        out[at + 2] = @intCast(end.screen.y);
        out[at + 3] = @intCast(end.screen.x);
        n += 1;
    }
    return jni_util.newIntArray(env, out[0 .. 1 + n * 4]);
}

/// Scrolls the viewport so screen row `screen_y` is visible, centering it
/// when it was off screen. Unlike nativeScroll this never sends wheel events
/// to the app.
export fn Java_io_github_andreacovelli_abyssh_service_terminal_GhosttyBridge_nativeScrollToScreenRow(
    env: *c.JNIEnv,
    thiz: c.jobject,
    handle: c.jlong,
    screen_y: c.jint,
) callconv(.c) void {
    _ = env;
    _ = thiz;
    const terminal = abysshFromHandle(handle) orelse return;
    const pages = &terminal.terminal.screens.active.pages;
    const top = pages.pointFromPin(.screen, pages.getTopLeft(.viewport)) orelse return;
    const top_y: isize = @intCast(top.screen.y);
    const rows: isize = @intCast(pages.rows);
    const target: isize = @intCast(screen_y);
    if (target >= top_y and target < top_y + rows) return;
    terminal.terminal.scrollViewport(.{ .delta = target - @divTrunc(rows, 2) - top_y });
    update_render_state(terminal);
}

/// How many rows the viewport sits above the bottom of the screen: 0 while it follows
/// the output.
export fn Java_io_github_andreacovelli_abyssh_service_terminal_GhosttyBridge_nativeViewportRowsAboveBottom(
    env: *c.JNIEnv,
    thiz: c.jobject,
    handle: c.jlong,
) callconv(.c) c.jint {
    _ = env;
    _ = thiz;
    const terminal = abysshFromHandle(handle) orelse return 0;
    const pages = &terminal.terminal.screens.active.pages;
    if (pages.viewport == .active) return 0;
    const top = pages.pointFromPin(.screen, pages.getTopLeft(.viewport)) orelse return 0;
    const active = pages.pointFromPin(.screen, pages.getTopLeft(.active)) orelse return 0;
    if (active.screen.y <= top.screen.y) return 0;
    return @intCast(@min(active.screen.y - top.screen.y, std.math.maxInt(c.jint)));
}

/// Whether the alternate screen is up, as full-screen programs such as vim and less use:
/// it has no scrollback of its own.
export fn Java_io_github_andreacovelli_abyssh_service_terminal_GhosttyBridge_nativeIsAlternateScreen(
    env: *c.JNIEnv,
    thiz: c.jobject,
    handle: c.jlong,
) callconv(.c) c.jboolean {
    _ = env;
    _ = thiz;
    const terminal = abysshFromHandle(handle) orelse return c.JNI_FALSE;
    return if (terminal.terminal.screens.active_key == .alternate) c.JNI_TRUE else c.JNI_FALSE;
}

/// The text of the last `rows` rows of the primary screen's history, the rows above its
/// screen, oldest first, each ended by a newline and without the spaces around it. Fewer
/// rows when the history is shorter; null without a terminal.
export fn Java_io_github_andreacovelli_abyssh_service_terminal_GhosttyBridge_nativeHistoryTail(
    env: *c.JNIEnv,
    thiz: c.jobject,
    handle: c.jlong,
    rows: c.jint,
) callconv(.c) c.jstring {
    _ = thiz;
    const terminal = abysshFromHandle(handle) orelse return null;
    const screen = terminal.terminal.screens.get(.primary) orelse return null;
    const cols = screen.pages.cols;
    if (cols == 0) return null;
    var count: usize = 0;
    var row = screen.pages.getTopLeft(.active);
    while (count < @max(0, rows)) : (count += 1) row = row.up(1) orelse break;
    var out: std.ArrayList(u8) = .empty;
    defer out.deinit(allocator);
    for (0..count) |index| {
        if (index > 0) row = row.down(1) orelse break;
        var start = row;
        start.x = 0;
        var end = row;
        end.x = cols - 1;
        const sel = ghostty.Selection.init(start, end, false);
        defer sel.deinit(screen);
        const text = screen.selectionString(allocator, .{ .sel = sel, .trim = true }) catch return null;
        defer allocator.free(text);
        out.appendSlice(allocator, text) catch return null;
        out.append(allocator, '\n') catch return null;
    }
    return jniNewString(env, out.items);
}

/// Scrolls the viewport to `rows` rows above the bottom of the screen, or to the top of
/// the history when it holds fewer.
export fn Java_io_github_andreacovelli_abyssh_service_terminal_GhosttyBridge_nativeScrollToRowsAboveBottom(
    env: *c.JNIEnv,
    thiz: c.jobject,
    handle: c.jlong,
    rows: c.jint,
) callconv(.c) void {
    _ = env;
    _ = thiz;
    const terminal = abysshFromHandle(handle) orelse return;
    terminal.terminal.scrollViewport(.{ .bottom = {} });
    if (rows > 0) terminal.terminal.scrollViewport(.{ .delta = -@as(isize, rows) });
    update_render_state(terminal);
}

/// Scrolls the viewport `delta` shell prompts up (negative) or down (positive), using
/// the OSC 133 marks the shell wrote. Returns whether the viewport moved; it stays put
/// when the shell sends no marks or no prompt lies in that direction.
export fn Java_io_github_andreacovelli_abyssh_service_terminal_GhosttyBridge_nativeScrollToPrompt(
    env: *c.JNIEnv,
    thiz: c.jobject,
    handle: c.jlong,
    delta: c.jint,
) callconv(.c) c.jboolean {
    _ = env;
    _ = thiz;
    const terminal = abysshFromHandle(handle) orelse return c.JNI_FALSE;
    if (delta == 0) return c.JNI_FALSE;
    const pages = &terminal.terminal.screens.active.pages;
    const before = pages.pointFromPin(.screen, pages.getTopLeft(.viewport)) orelse return c.JNI_FALSE;
    terminal.terminal.scrollViewport(.{ .delta_prompt = delta });
    const after = pages.pointFromPin(.screen, pages.getTopLeft(.viewport)) orelse return c.JNI_FALSE;
    if (after.screen.y == before.screen.y) return c.JNI_FALSE;
    update_render_state(terminal);
    return c.JNI_TRUE;
}

/// The OSC 8 hyperlink URI of a viewport cell, or null when it has none.
export fn Java_io_github_andreacovelli_abyssh_service_terminal_GhosttyBridge_nativeHyperlinkAt(
    env: *c.JNIEnv,
    thiz: c.jobject,
    handle: c.jlong,
    cell_x: c.jint,
    cell_y: c.jint,
) callconv(.c) c.jstring {
    _ = thiz;
    const terminal = abysshFromHandle(handle) orelse return null;
    const pin = viewportCellToPin(terminal, @intCast(@max(0, cell_x)), @intCast(@max(0, cell_y))) orelse return null;
    const page = pin.node.page();
    const cell = pin.rowAndCell().cell;
    const link_id = page.lookupHyperlink(cell) orelse return null;
    const uri = page.hyperlink_set.get(page.memory, link_id).uri.slice(page.memory);
    return jniNewString(env, uri);
}
