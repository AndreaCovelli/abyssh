package io.github.andreacovelli.abyssh.service.terminal

import android.hardware.HardwareBuffer
import io.github.andreacovelli.abyssh.service.NativeLibrary
import java.nio.ByteBuffer

// One external fun per JNI export in zig-src/src/bridge.
@Suppress("TooManyFunctions")
class GhosttyBridge {
    init {
        NativeLibrary.ensureLoaded()
    }

    fun nativeStatus(): String = NativeLibrary.status()

    fun isLoaded(): Boolean = NativeLibrary.isLoaded()

    external fun nativeCreate(cols: Int, rows: Int, maxScrollbackBytes: Int): Long
    external fun nativeDestroy(handle: Long)

    // Moves the Kitty images of terminal [from] into the new terminal [to]; see TerminalEmulator.open.
    external fun nativeCarryImages(from: Long, to: Long)

    // Moves the notifications and progress of terminal [from] that nothing read yet into the new terminal [to].
    external fun nativeCarryNotifications(from: Long, to: Long)

    // Big-endian triples of image key, transmission and revision. Null means nothing changed.
    external fun nativeImageIndex(handle: Long, force: Boolean): ByteArray?
    external fun nativeExportImage(handle: Long, key: Long): ByteArray?
    external fun nativeImportImage(handle: Long, key: Long, data: ByteArray): Boolean

    // The longest side of the largest display, which caps the size of stored Kitty images.
    external fun nativeSetDisplaySide(side: Int)
    external fun nativeClearImages(handle: Long)

    // Clears the images stored up to a stamp taken earlier, and keeps the later ones.
    external fun nativeImageStamp(handle: Long): Long
    external fun nativeClearOlderImages(handle: Long, stamp: Long)

    /** True when the stream contained a Kitty delete or full terminal reset. */
    external fun nativeWriteRemote(handle: Long, data: ByteArray): Boolean
    external fun nativeResize(handle: Long, cols: Int, rows: Int, cellW: Int, cellH: Int)

    /**
     * Scrolls by [delta] rows at ([x], [y]): the scrollback, wheel events, or arrow keys,
     * depending on the program. A [momentum] step reaches a program only capped, and
     * only shortly after the finger's last scroll. Returns a [ScrollResult].
     */
    external fun nativeScroll(handle: Long, delta: Int, x: Float, y: Float, momentum: Boolean): Int
    external fun nativeScrollToActive(handle: Long): Boolean
    external fun nativeSnapshot(handle: Long, full: Boolean): ByteBuffer
    external fun nativePollTitle(handle: Long): String?
    external fun nativePollPwd(handle: Long): String?
    external fun nativePollClipboard(handle: Long): ByteArray?
    external fun nativeDrainBellCount(handle: Long): Int

    // Big-endian: count, then per notification the flags byte (bit 0 close request, bit 1
    // activation report, bit 2 close report request, bit 3 no focus on a tap), the
    // length-prefixed UTF-8 id, title, and body, and the expiry in milliseconds, 0 for
    // never and -1 when unset. Null means none.
    external fun nativeDrainNotifications(handle: Long): ByteArray?

    // Drops the notifications and progress nothing read yet, and those still unfinished.
    external fun nativeResetNotifications(handle: Long)

    // The OSC 9;4 progress since the last call, as [state, percent] pairs, oldest first: the last report that doesn't
    // depend on an earlier one, then the last that does. States: 0 remove, 1 set, 2 error, 3 indeterminate, 4 pause;
    // percent is -1 when the state has none. Null means no report.
    external fun nativePollProgress(handle: Long): IntArray?

    // Reads the notifications, progress, and kitty queries in [data] without drawing it.
    external fun nativeScanNotifications(handle: Long, data: ByteArray)

    // Replies to kitty notification queries, and close reports of the notifications dropped before the app read them,
    // which nativeDrainPtyWrites leaves out. Null means none.
    external fun nativeDrainKittyReplies(handle: Long): ByteArray?

    external fun nativeSetColorScheme(handle: Long, scheme: Int)
    external fun nativeSetDefaultColors(
        handle: Long,
        fgRgb: IntArray?,
        bgRgb: IntArray?,
        cursorRgb: IntArray?,
        paletteRgb: ByteArray?,
    )
    external fun nativeEncodeKey(
        handle: Long,
        key: Int,
        cp: Int,
        mods: Int,
        action: Int,
        utf8: String?,
        consumedMods: Int,
    ): ByteArray?
    external fun nativeEncodePaste(handle: Long, data: String): ByteArray?
    external fun nativeSetMouseEncodingSize(
        handle: Long,
        screenWidth: Int,
        screenHeight: Int,
        cellWidth: Int,
        cellHeight: Int,
        paddingTop: Int,
        paddingBottom: Int,
        paddingLeft: Int,
        paddingRight: Int,
    )
    external fun nativeEncodeMouse(
        handle: Long,
        action: Int,
        button: Int,
        mods: Int,
        x: Float,
        y: Float,
        anyButtonPressed: Boolean,
        trackLastCell: Boolean,
    ): ByteArray?
    external fun nativeEncodeFocus(handle: Long, focused: Boolean): ByteArray?
    external fun nativeDrainPtyWrites(handle: Long): ByteArray

    // Each image generation not in [cached], whose bitmaps the caller holds, gets a new
    // hardware buffer in [buffers], and its record holds the buffer's index.
    external fun nativeSnapshotImages(handle: Long, cached: LongArray, buffers: Array<HardwareBuffer?>): ByteBuffer
    external fun nativeIsImageLoading(handle: Long): Boolean

    // Advances Kitty animations; the milliseconds until the next frame, or -1 when none plays.
    external fun nativeAnimationTick(handle: Long): Long

    // Milliseconds until the app's synchronized output hold times out, or -1 when there is none.
    external fun nativeSyncHoldRemainingMs(handle: Long): Long

    // With rectangle, the two cells are opposite corners of a block selection.
    external fun nativeFormatSelectionRange(handle: Long, startCell: Int, endCell: Int, rectangle: Boolean): String?
    external fun nativeFormatSelectionScreenRange(
        handle: Long,
        startScreenCell: Int,
        endScreenCell: Int,
        rectangle: Boolean,
    ): String?

    // Matches of the query in the whole screen: 1 when the native cap cut the list short
    // and 0 otherwise, then newest first start row, start col, end row, end col
    // (inclusive) per match, rows counted from the oldest scrollback row. Empty when the
    // search fails.
    external fun nativeSearch(handle: Long, query: String): IntArray
    external fun nativeScrollToScreenRow(handle: Long, screenRow: Int)

    // Rows the viewport sits above the bottom of the screen, 0 while it follows the output.
    external fun nativeViewportRowsAboveBottom(handle: Long): Int

    // Whether the alternate screen, which has no scrollback, is up.
    external fun nativeIsAlternateScreen(handle: Long): Boolean

    // Scrolls to [rows] rows above the bottom, or to the top when the history is shorter.
    external fun nativeScrollToRowsAboveBottom(handle: Long, rows: Int)

    // The last rows of the primary screen's history, oldest first, each trimmed and ended by a newline.
    external fun nativeHistoryTail(handle: Long, rows: Int): String?

    // Scrolls delta OSC 133 prompts up (negative) or down; false when the view stayed put.
    external fun nativeScrollToPrompt(handle: Long, delta: Int): Boolean
    external fun nativeHyperlinkAt(handle: Long, cellX: Int, cellY: Int): String?
}

/** What [GhosttyBridge.nativeScroll] did; ScrollResult in abyssh_snapshot.zig has the same values. */
internal object ScrollResult {
    /** Nothing: the view is at that end of the scrollback, or the program takes no scrolling, or no more of a fling. */
    const val REFUSED = 0

    /** The rows wait until they add up to a wheel event. */
    const val PENDING = 1

    /** The view moved, or the program was sent wheel events or arrow keys. */
    const val SCROLLED = 2

    /** The view moved as far as the scrollback goes that way. */
    const val REACHED_END = 3
}
