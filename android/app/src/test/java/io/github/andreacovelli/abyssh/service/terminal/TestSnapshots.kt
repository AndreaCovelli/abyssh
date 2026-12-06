package io.github.andreacovelli.abyssh.service.terminal

/** Builds a [TerminalSnapshot] from raw arrays, defaulting styling, cursor, and empty grid arrays. */
internal fun testSnapshot(
    cols: Int,
    rows: Int = 1,
    cursorX: Int = 0,
    cursorY: Int = 0,
    cursorVisible: Boolean = false,
    defaultBgArgb: Int = 0,
    defaultFgArgb: Int = 0,
    codepoints: IntArray = IntArray(cols * rows),
    fgArgb: IntArray = IntArray(cols * rows) { defaultFgArgb },
    bgArgb: IntArray = IntArray(cols * rows) { defaultBgArgb },
    flags: ByteArray = ByteArray(cols * rows),
    graphemeExtras: Map<Int, IntArray> = emptyMap(),
    cursorStyle: Int = TerminalSnapshot.CURSOR_STYLE_BLOCK,
    viewportScrollY: Int = 0,
    appHandlesSelectionDrag: Boolean = false,
    appTracksMouse: Boolean = false,
    decorations: ByteArray = ByteArray(cols * rows),
    underlineArgb: IntArray = IntArray(cols * rows),
): TerminalSnapshot = TerminalSnapshot.fromCells(
    cols = cols,
    rows = rows,
    cursorX = cursorX,
    cursorY = cursorY,
    cursorVisible = cursorVisible,
    defaultBgArgb = defaultBgArgb,
    defaultFgArgb = defaultFgArgb,
    codepoints = codepoints,
    fgArgb = fgArgb,
    bgArgb = bgArgb,
    flags = flags,
    graphemeExtras = graphemeExtras,
    cursorStyle = cursorStyle,
    viewportScrollY = viewportScrollY,
    appHandlesSelectionDrag = appHandlesSelectionDrag,
    appTracksMouse = appTracksMouse,
    decorations = decorations,
    underlineArgb = underlineArgb,
)

/**
 * Builds a [TerminalSnapshot] from [lines], inferring [cols] from the widest row unless
 * given explicitly and filling empty cells with [fillCodepoint].
 */
internal fun textSnapshot(
    vararg lines: String,
    cols: Int = lines.maxOfOrNull { it.length } ?: 0,
    fillCodepoint: Int = ' '.code,
    cursorX: Int = 0,
    cursorY: Int = 0,
    cursorVisible: Boolean = false,
    defaultBgArgb: Int = 0,
    defaultFgArgb: Int = 0,
    fgArgb: IntArray = IntArray(cols * lines.size) { defaultFgArgb },
    bgArgb: IntArray = IntArray(cols * lines.size) { defaultBgArgb },
    flags: ByteArray = ByteArray(cols * lines.size),
    decorations: ByteArray = ByteArray(cols * lines.size),
    underlineArgb: IntArray = IntArray(cols * lines.size),
    viewportScrollY: Int = 0,
): TerminalSnapshot {
    val rows = lines.size
    val codepoints = IntArray(cols * rows) { fillCodepoint }
    lines.forEachIndexed { row, line ->
        line.forEachIndexed { col, ch ->
            if (col < cols) codepoints[row * cols + col] = ch.code
        }
    }
    return testSnapshot(
        cols = cols,
        rows = rows,
        cursorX = cursorX,
        cursorY = cursorY,
        cursorVisible = cursorVisible,
        defaultBgArgb = defaultBgArgb,
        defaultFgArgb = defaultFgArgb,
        codepoints = codepoints,
        fgArgb = fgArgb,
        bgArgb = bgArgb,
        flags = flags,
        viewportScrollY = viewportScrollY,
        decorations = decorations,
        underlineArgb = underlineArgb,
    )
}
