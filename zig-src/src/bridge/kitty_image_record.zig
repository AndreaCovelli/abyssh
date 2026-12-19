//! A disk record describes one complete static image on one screen. Only
//! virtual placements can be used after tmux has redrawn a different grid.
//! No terminal text, pointer, generation or command stream goes to disk.
const std = @import("std");
const ghostty = @import("ghostty-vt");
const kitty = @import("kitty_image_cache.zig");
const Terminal = ghostty.Terminal;
const Image = ghostty.kitty.graphics.Image;
const Key = ghostty.ScreenSet.Key;
const max_side = @import("image_downscale.zig").ghostty_max_side;
const screens = [_]Key{ .primary, .alternate };

pub const max_bytes = 32 * 1024 * 1024;
const max_placements = 4096;
const version = 1;

// All fields are big-endian. The payload follows the array of placements.
const Header = extern struct {
    version: u32,
    screen: u32,
    id: u32,
    number: u32,
    width: u32,
    height: u32,
    format: u32,
    placements: u32,
};

const Placement = extern struct {
    id: u32,
    x_offset: u32,
    y_offset: u32,
    source_x: u32,
    source_y: u32,
    source_width: u32,
    source_height: u32,
    columns: u32,
    rows: u32,
    z: i32,
};

pub const Changes = struct {
    generations: [2]u64 = .{ 0, 0 },

    pub fn changed(self: *Changes, terminal: *Terminal, cache: *kitty.ImageCache) bool {
        var dirty = cache.disk_dirty;
        cache.disk_dirty = false;
        for (screens, 0..) |key, i| {
            const generation = if (terminal.screens.get(key)) |s| s.kitty_images.generation else 0;
            dirty = dirty or generation != self.generations[i];
            self.generations[i] = generation;
        }
        return dirty;
    }
};

fn recordKey(screen: Key, id: u32) u64 {
    return (if (screen == .alternate) @as(u64, 1) << 32 else 0) | id;
}

// Include a placement change in the revision even when the pixels are unchanged.
fn placements(screen: *ghostty.Screen, image: Image, writer: ?*std.Io.Writer) !struct { revision: u64, count: u32 } {
    var hash = std.hash.Wyhash.init(image.transmission);
    if (image.metadata.placement_count == 0) return .{ .revision = hash.final(), .count = 0 };
    var count: u32 = 0;
    var it = screen.kitty_images.placements.iterator();
    while (it.next()) |kv| {
        if (kv.key_ptr.image_id != image.id) continue;
        const p = kv.value_ptr;
        if (p.location != .virtual) continue;
        const pid = kv.key_ptr.placement_id;
        const item: Placement = .{
            .id = if (pid.tag == .external) pid.id else 0,
            .x_offset = p.x_offset,
            .y_offset = p.y_offset,
            .source_x = p.source_x,
            .source_y = p.source_y,
            .source_width = p.source_width,
            .source_height = p.source_height,
            .columns = p.columns,
            .rows = p.rows,
            .z = p.z,
        };
        hash.update(std.mem.asBytes(&item));
        if (writer) |w| try w.writeStruct(item, .big);
        count += 1;
        if (count == max_placements) break;
    }
    return .{ .revision = hash.final(), .count = count };
}

const Candidate = struct {
    key: Key,
    image: *const Image,

    fn older(_: void, a: Candidate, b: Candidate) bool {
        return a.image.transmission < b.image.transmission;
    }
};

// A small index of (screen + image ID, transmission, revision) lets Kotlin write only
// changed records. Keep recent images first in line for the disk budget.
pub fn index(terminal: *Terminal, cache: *kitty.ImageCache, writer: *std.Io.Writer) !void {
    var candidates: [kitty.max_entries]Candidate = undefined;
    var count: usize = 0;
    for (screens) |key| {
        const screen = terminal.screens.get(key) orelse continue;
        var it = screen.kitty_images.images.valueIterator();
        while (it.next()) |image| {
            if (image.metadata.implicit_id or image.animation != null or image.data != .complete) continue;
            if (image.format != .rgb and image.format != .rgba) continue;
            const candidate: Candidate = .{ .key = key, .image = image };
            if (count < candidates.len) {
                candidates[count] = candidate;
                count += 1;
            } else {
                const oldest = std.sort.argMin(Candidate, candidates[0..count], {}, Candidate.older).?;
                if (Candidate.older({}, candidates[oldest], candidate)) candidates[oldest] = candidate;
            }
        }
    }
    // A PNG evicted by Ghostty can still be placed again by ID or number.
    for (screens) |key| {
        const screen = terminal.screens.get(key) orelse continue;
        var it = cache.screenEntries(terminal, key);
        while (count < candidates.len) {
            const kv = it.next() orelse break;
            if (screen.kitty_images.images.contains(kv.key_ptr.image_id)) continue;
            candidates[count] = .{ .key = key, .image = &kv.value_ptr.image };
            count += 1;
        }
    }
    std.mem.sort(Candidate, candidates[0..count], {}, Candidate.older);
    for (candidates[0..count]) |candidate| {
        const image = candidate.image.*;
        const state = try placements(terminal.screens.get(candidate.key).?, image, null);
        try writer.writeInt(u64, recordKey(candidate.key, image.id), .big);
        try writer.writeInt(u64, image.transmission, .big);
        try writer.writeInt(u64, state.revision, .big);
    }
}

pub fn encode(terminal: *Terminal, cache: *kitty.ImageCache, key: u64, writer: *std.Io.Writer) !void {
    if (key >> 32 >= screens.len) return error.InvalidKey;
    const screen_key = screens[@intCast(key >> 32)];
    const screen = terminal.screens.get(screen_key) orelse return error.Missing;
    const id: u32 = @truncate(key);
    const image = screen.kitty_images.imageById(id) orelse blk: {
        var it = cache.screenEntries(terminal, screen_key);
        while (it.next()) |kv| {
            if (kv.key_ptr.image_id == id) break :blk kv.value_ptr.image;
        }
        return error.Missing;
    };
    if (image.animation != null or image.metadata.implicit_id) return error.Unsupported;
    const png = cache.pngFor(terminal, screen_key, id);
    const data = png orelse image.data.bytes() orelse return error.Missing;
    const state = try placements(screen, image, null);
    const header: Header = .{
        .version = version,
        .screen = @intCast(key >> 32),
        .id = id,
        .number = image.number,
        .width = image.width,
        .height = image.height,
        .format = if (png != null) 100 else switch (image.format) {
            .rgb => 24,
            .rgba => 32,
            else => return error.Unsupported,
        },
        .placements = state.count,
    };
    if (@sizeOf(Header) + state.count * @sizeOf(Placement) + data.len > max_bytes) return error.TooLarge;
    try writer.writeStruct(header, .big);
    _ = try placements(screen, image, writer);
    try writer.writeAll(data);
}

pub fn decode(terminal: *Terminal, cache: *kitty.ImageCache, key: u64, bytes: []const u8) !void {
    if (bytes.len > max_bytes) return error.InvalidRecord;
    var reader = std.Io.Reader.fixed(bytes);
    const h = try reader.takeStruct(Header, .big);
    if (h.version != version or h.screen >= screens.len or h.id == 0 or h.placements > max_placements) return error.InvalidRecord;
    const screen_key = screens[h.screen];
    if (recordKey(screen_key, h.id) != key or h.width == 0 or h.height == 0 or h.width > max_side or h.height > max_side) return error.InvalidRecord;
    const items = try reader.take(h.placements * @sizeOf(Placement));
    const data = reader.buffered();
    if (data.len == 0) return error.InvalidRecord;
    const alloc = cache.alloc;
    var image: Image = .{ .id = h.id, .number = h.number, .width = h.width, .height = h.height };
    const screen = kitty.carryScreen(terminal, screen_key) orelse return error.OutOfMemory;
    const storage = &screen.kitty_images;
    if (storage.images.contains(h.id)) return error.Duplicate;
    switch (h.format) {
        100 => {
            const decode_png = ghostty.sys.decode_png orelse return error.Unsupported;
            const decoded = try decode_png(alloc, data);
            // The display-side limit can change between runs.
            image.width = decoded.width;
            image.height = decoded.height;
            image.format = .rgba;
            image.data = .{ .complete = decoded.data };
        },
        24, 32 => {
            if (data.len != h.width * h.height * (h.format / 8)) return error.InvalidRecord;
            image.format = if (h.format == 24) .rgb else .rgba;
            image.data = .{ .complete = try alloc.dupe(u8, data) };
        },
        else => return error.InvalidRecord,
    }
    storage.addImage(terminal.io(), alloc, screen, image) catch |err| {
        image.deinit(alloc);
        return err;
    };
    if (h.format == 100) cache.keepPng(terminal, screen_key, storage.imageById(h.id).?, data);
    var list = std.Io.Reader.fixed(items);
    while (list.bufferedLen() > 0) {
        const p = try list.takeStruct(Placement, .big);
        try storage.addPlacement(terminal.io(), alloc, screen, h.id, p.id, .{
            .location = .virtual,
            .x_offset = p.x_offset,
            .y_offset = p.y_offset,
            .source_x = p.source_x,
            .source_y = p.source_y,
            .source_width = p.source_width,
            .source_height = p.source_height,
            .columns = p.columns,
            .rows = p.rows,
            .z = p.z,
        });
    }
}
