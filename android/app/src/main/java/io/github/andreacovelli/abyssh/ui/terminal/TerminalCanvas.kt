package io.github.andreacovelli.abyssh.ui.terminal

import android.view.accessibility.AccessibilityManager
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.sp
import io.github.andreacovelli.abyssh.service.terminal.TerminalCellArea
import io.github.andreacovelli.abyssh.service.terminal.TerminalSnapshot
import kotlin.math.floor
import kotlin.math.max
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.isActive

// Columns, rows, cell width and height, and canvas width and height.
private const val RESIZE_VALUES = 6

/**
 * Draws a terminal snapshot and turns touch, mouse, and pinch input into selections,
 * clicks, scrolling, and font size changes. Fonts and cell metrics live in
 * [TerminalFonts], drawing in [TerminalRenderer], and input in [TerminalCanvasGestures].
 *
 * [snapshot] is read in the draw phase and in effects, not during composition, so a
 * snapshot held in Compose state redraws the canvas without recomposing it.
 */
@Composable
fun TerminalCanvas(
    snapshot: () -> TerminalSnapshot,
    modifier: Modifier = Modifier,
    fontSizeSp: Float = 14f,
    fitSnapshotToWidth: Boolean = false,
    enableGestures: Boolean = true,
    cursorColor: Color = Color.White.copy(alpha = 0.28f),
    cursorTextColor: Color? = null,
    selectionBackgroundColor: Color = Color(0x663B82F6),
    selectionForegroundColor: Color? = null,
    // Hoisted: the host owns selection state so it can render drag handles
    // and mutate either endpoint independently.
    selection: TerminalSelection? = null,
    onSelectionChange: (TerminalSelection?) -> Unit = {},
    // Reads the selected text from the terminal; without one it comes from the snapshot.
    selectionText: SelectionTextReader? = null,
    onResize: (cols: Int, rows: Int, cellWidth: Int, cellHeight: Int, widthPx: Int, heightPx: Int) -> Unit =
        { _, _, _, _, _, _ -> },
    // What onResize sizes, such as the active tab's engine: a new one is sized even when
    // the grid is the same as the last one's.
    resizeTarget: Any? = null,
    onTap: () -> Unit = {},
    onPrimaryClick: (mods: Int, x: Float, y: Float) -> Unit = { _, _, _ -> },
    // A tap where a link may be: when the app doesn't take mouse input, or with Shift.
    // textUrl is the URL written at the cell; noLink runs the usual tap when there's none.
    onLinkTap: (col: Int, row: Int, textUrl: String?, noLink: () -> Unit) -> Unit =
        { _, _, _, noLink -> noLink() },
    // Two-finger tap. Sent as a right click to apps that take mouse input.
    onSecondaryClick: (mods: Int, x: Float, y: Float) -> Unit = { _, _, _ -> },
    // Right or middle button of a physical mouse: press, motion and release.
    // Every mouse callback gets the Ghostty modifier bits held: the sticky modifiers and
    // the keys held on a hardware keyboard.
    onMouseButton: (button: Int, action: Int, mods: Int, x: Float, y: Float) -> Unit = { _, _, _, _, _ -> },
    onAppSelectionDrag: (action: Int, mods: Int, x: Float, y: Float) -> Unit = { _, _, _, _ -> },
    // The accessory bar's sticky modifiers, which go with mouse events like held keys.
    // Shift held (here or on a hardware keyboard) makes a long-press select text even
    // when the remote app takes mouse input, like Shift+drag in desktop terminals.
    stickyModifiers: ModifierState = ModifierState(),
    onShiftSelectionStart: () -> Unit = {},
    // A selection started as a rectangle, with Alt held, so a sticky Alt can be spent.
    onRectangleSelectionStart: () -> Unit = {},
    // Characters that end a word for a double-tap, besides blank cells.
    wordSeparators: String = DEFAULT_WORD_SEPARATORS,
    // Lets the primary font join characters into its ligatures where they fit the cells.
    ligatures: Boolean = false,
    // Whether the cursor blinks for an app that doesn't choose with DECSCUSR.
    cursorBlinkDefault: Boolean = false,
    // Rows to scroll at a point. Momentum steps come from a fling after the finger lifts.
    onScroll: (delta: Int, x: Float, y: Float, momentum: Boolean) -> Unit = { _, _, _, _ -> },
    minFontSizeSp: Float = 1f,
    maxFontSizeSp: Float = Float.MAX_VALUE,
    onFontSizeChange: (sizeSp: Float) -> Unit = {},
    onSelectionChanged: (TerminalSelectionState?) -> Unit = {},
    // Scrollback search hits, painted behind the text; the current one stands out.
    searchMatches: List<SearchMatch> = emptyList(),
    currentSearchMatch: SearchMatch? = null,
    searchMatchColor: Color = Color(0x66FACC15),
    currentSearchMatchColor: Color = Color(0xCCF97316),
) {
    val fonts = rememberTerminalFonts()
    val paints = rememberTerminalTextPaints(fonts, fontSizeSp, ligatures)
    val cell = remember(paints) { paints.cellMetrics() }
    val renderer = remember(fonts) { TerminalRenderer(fonts) }
    var canvasSize by remember { mutableStateOf(IntSize.Zero) }
    val screenReaderOn = rememberScreenReaderOn()
    val currentSnapshot by rememberUpdatedState(snapshot)
    val snapshotSource = remember { { currentSnapshot() } }
    val blink = rememberTerminalBlinkPhase(snapshotSource, cursorBlinkDefault)

    val callbacks = TerminalCanvasCallbacks(
        onSelectionChange = onSelectionChange,
        onTap = onTap,
        onPrimaryClick = onPrimaryClick,
        onLinkTap = onLinkTap,
        onSecondaryClick = onSecondaryClick,
        onMouseButton = onMouseButton,
        onAppSelectionDrag = onAppSelectionDrag,
        onShiftSelectionStart = onShiftSelectionStart,
        onRectangleSelectionStart = onRectangleSelectionStart,
        onFontSizeChange = onFontSizeChange,
    )
    val env = rememberUpdatedState(
        TerminalGestureEnv(
            snapshotSource = snapshotSource,
            fitSnapshotToWidth = fitSnapshotToWidth,
            selection = selection,
            cell = cell,
            canvasSize = canvasSize,
            fontSizeSp = fontSizeSp,
            fontSizeRange = minFontSizeSp..maxFontSizeSp,
            stickyModifiers = stickyModifiers,
            wordSeparators = wordSeparators,
            haptics = LocalHapticFeedback.current,
            callbacks = callbacks,
        ),
    )
    val scrollDeltas = rememberScrollDeltas(onScroll)
    val gestureConfig = rememberTerminalGestureConfig()
    val gestures = remember(gestureConfig) {
        TerminalCanvasGestures(env, gestureConfig) { scrollDeltas.trySend(it) }
    }

    TerminalSelectionEffects(
        snapshotSource,
        selection,
        cell,
        canvasSize,
        selectionText,
        gestures,
        onSelectionChange,
        onSelectionChanged,
    )
    TerminalResizeEffect(canvasSize, cell, resizeTarget, onResize)

    val searchSpans = remember { SearchSpanCache() }
    val colors = TerminalCanvasColors(
        selectionBackground = selectionBackgroundColor.toArgb(),
        selectionForeground = selectionForegroundColor?.toArgb(),
        searchMatch = searchMatchColor.toArgb(),
        currentSearchMatch = currentSearchMatchColor.toArgb(),
        cursor = cursorColor.toArgb(),
        cursorText = cursorTextColor?.toArgb(),
    )
    Canvas(
        modifier = modifier
            .fillMaxSize()
            .onSizeChanged { canvasSize = it }
            // Screen readers read the visible screen. Reading the snapshot here makes the
            // text follow it as output arrives. Only while one is on, since content capture
            // services read semantics too.
            .then(
                if (screenReaderOn) {
                    Modifier.semantics { text = AnnotatedString(visibleScreenText(snapshotSource())) }
                } else {
                    Modifier
                },
            )
            .then(if (enableGestures) gestures.modifier else Modifier),
    ) {
        val shown = snapshotSource()
        drawRect(color = Color(shown.defaultBgArgb))
        val placement = SnapshotPlacement.of(fitSnapshotToWidth, shown, cell, size.width, size.height)
        val frame = TerminalFrame(
            snapshot = shown,
            cell = cell,
            colors = colors,
            selection = selection?.normalized(shown.cellCount),
            selectionColumns = selection?.columns(shown.cols),
            selectionArea = selection?.area,
            searchSpans = searchSpans.get(searchMatches, currentSearchMatch, shown),
            blinkTextHidden = blink.off,
            cursorHidden = blink.off && shown.cursorBlinks(cursorBlinkDefault),
        )
        drawIntoCanvas { renderer.draw(it.nativeCanvas, frame, paints, placement) }
    }
}

/** Whether a screen reader such as TalkBack is on, following changes. */
@Composable
private fun rememberScreenReaderOn(): Boolean {
    val context = LocalContext.current
    val manager = remember(context) { context.getSystemService(AccessibilityManager::class.java) }
    var on by remember(manager) { mutableStateOf(manager?.isTouchExplorationEnabled == true) }
    DisposableEffect(manager) {
        val listener = AccessibilityManager.TouchExplorationStateChangeListener { on = it }
        manager?.addTouchExplorationStateChangeListener(listener)
        on = manager?.isTouchExplorationEnabled == true
        onDispose { manager?.removeTouchExplorationStateChangeListener(listener) }
    }
    return on
}

/** The text on screen, without the blank rows below the last line of output. */
internal fun visibleScreenText(snapshot: TerminalSnapshot): String =
    extractSelectionText(snapshot, 0 until snapshot.cellCount)?.trimEnd('\n').orEmpty()

/**
 * Scroll requests, merged so the app gets at most one per frame. The merged step counts
 * as momentum only when every request in it does, so a finger's rows are never dropped.
 */
@Composable
private fun rememberScrollDeltas(
    onScroll: (delta: Int, x: Float, y: Float, momentum: Boolean) -> Unit,
): Channel<TerminalScrollDelta> {
    val currentOnScroll by rememberUpdatedState(onScroll)
    val channel = remember { Channel<TerminalScrollDelta>(capacity = Channel.UNLIMITED) }
    LaunchedEffect(channel) {
        while (isActive) {
            var latest = channel.receive()
            var accumulated = latest.delta
            var momentum = latest.momentum
            generateSequence { channel.tryReceive().getOrNull() }.forEach { next ->
                accumulated += next.delta
                momentum = momentum && next.momentum
                latest = next
            }
            if (accumulated != 0) currentOnScroll(accumulated, latest.x, latest.y, momentum)
            withFrameNanos { }
        }
    }
    return channel
}

/**
 * Reports the selection's on-screen state, and keeps the selection on the same text
 * while the viewport scrolls under it.
 */
@Composable
private fun TerminalSelectionEffects(
    snapshot: () -> TerminalSnapshot,
    selection: TerminalSelection?,
    cell: TerminalCellMetrics,
    canvasSize: IntSize,
    selectionText: SelectionTextReader?,
    gestures: TerminalCanvasGestures,
    onSelectionChange: (TerminalSelection?) -> Unit,
    onSelectionChanged: (TerminalSelectionState?) -> Unit,
) {
    val currentOnSelectionChanged by rememberUpdatedState(onSelectionChanged)
    val currentOnSelectionChange by rememberUpdatedState(onSelectionChange)
    val currentSelection by rememberUpdatedState(selection)
    val currentSelectionText by rememberUpdatedState(selectionText)
    if (selection != null) {
        LaunchedEffect(selection, cell, canvasSize) {
            // The text is read on the session thread, which may be busy, so skip to the
            // newest snapshot rather than queue one read per frame.
            snapshotFlow { snapshot() }.conflate().collect { shown ->
                currentOnSelectionChanged(
                    buildSelectionState(
                        snapshot = shown,
                        selection = selection,
                        cellWidth = cell.width,
                        cellHeight = cell.height,
                        canvasWidthPx = canvasSize.width,
                        canvasHeightPx = canvasSize.height,
                        text = readSelectionText(shown, selection, currentSelectionText),
                    ),
                )
            }
        }
    } else {
        LaunchedEffect(Unit) { currentOnSelectionChanged(null) }
    }

    // Keeps the selection on the same text while the viewport scrolls under it. In a split
    // window that is the scroll of the pane the selection is in.
    val hasSelection = selection != null
    val selectionArea = selection?.area
    LaunchedEffect(hasSelection, selectionArea) {
        if (!hasSelection) return@LaunchedEffect
        var baseline = snapshot().scrollYOf(selectionArea) ?: return@LaunchedEffect
        snapshotFlow { snapshot().let { it.scrollYOf(selectionArea) to it.cols } }.collect { (scrollY, cols) ->
            if (scrollY == null || scrollY == baseline) return@collect
            val deltaCells = (baseline - scrollY) * max(cols, 1)
            baseline = scrollY
            val sel = currentSelection ?: return@collect
            currentOnSelectionChange(sel.shiftedBy(deltaCells, focusToo = !gestures.autoScrollingSelection))
        }
    }
}

/**
 * Reports to [onResize] the grid a [TerminalCanvas] with the same size and font would
 * have, for when the terminal's size is needed before it has a screen to draw.
 */
@Composable
fun TerminalGridProbe(
    fontSizeSp: Float,
    ligatures: Boolean,
    onResize: (cols: Int, rows: Int, cellWidth: Int, cellHeight: Int, widthPx: Int, heightPx: Int) -> Unit,
    modifier: Modifier = Modifier,
    resizeTarget: Any? = null,
) {
    val paints = rememberTerminalTextPaints(rememberTerminalFonts(), fontSizeSp, ligatures)
    val cell = remember(paints) { paints.cellMetrics() }
    var size by remember { mutableStateOf(IntSize.Zero) }
    TerminalResizeEffect(size, cell, resizeTarget, onResize)
    Box(modifier.fillMaxSize().onSizeChanged { size = it })
}

@Composable
private fun rememberTerminalTextPaints(
    fonts: TerminalFonts,
    fontSizeSp: Float,
    ligatures: Boolean,
): TerminalTextPaints {
    val fontSizePx = with(LocalDensity.current) { fontSizeSp.sp.toPx() }
    return remember(fonts, fontSizePx, ligatures) { TerminalTextPaints(fonts, fontSizePx, ligatures) }
}

/** Tells the terminal its grid size whenever the canvas, the cell size, or [target] changes it. */
@Composable
private fun TerminalResizeEffect(
    canvasSize: IntSize,
    cell: TerminalCellMetrics,
    target: Any?,
    onResize: (cols: Int, rows: Int, cellWidth: Int, cellHeight: Int, widthPx: Int, heightPx: Int) -> Unit,
) {
    // The pixel sizes count too: mouse reports and images use them even when the grid stays.
    val lastResized = remember(target) { IntArray(RESIZE_VALUES) }
    SideEffect {
        if (canvasSize.width <= 0 || canvasSize.height <= 0) return@SideEffect
        val cols = max(1, floor(canvasSize.width / cell.width).toInt())
        val rows = max(1, floor(canvasSize.height / cell.height).toInt())
        val next = intArrayOf(cols, rows, cell.widthPx, cell.heightPx, canvasSize.width, canvasSize.height)
        if (!next.contentEquals(lastResized)) {
            next.copyInto(lastResized)
            onResize(cols, rows, cell.widthPx, cell.heightPx, canvasSize.width, canvasSize.height)
        }
    }
}

/**
 * The visible parts of the search matches, by viewport row, flagged when current. Kept
 * until the matches or the viewport change, since the canvas asks on every frame.
 */
private class SearchSpanCache {
    private var matches: List<SearchMatch>? = null
    private var current: SearchMatch? = null
    private var viewportScrollY: Int = 0
    private var rows: Int = -1
    private var cols: Int = -1
    private var activeArea: TerminalCellArea? = null
    private var spans: Map<Int, List<Pair<SearchSpan, Boolean>>> = emptyMap()

    fun get(
        matches: List<SearchMatch>,
        current: SearchMatch?,
        snapshot: TerminalSnapshot,
    ): Map<Int, List<Pair<SearchSpan, Boolean>>> {
        if (!sameMatches(matches, current) || !sameViewport(snapshot)) {
            this.matches = matches
            this.current = current
            viewportScrollY = snapshot.viewportScrollY
            rows = snapshot.rows
            cols = snapshot.cols
            activeArea = snapshot.activeArea
            spans = matches
                .flatMap { match ->
                    match.viewportSpans(viewportScrollY, rows, cols, activeArea).map { span ->
                        span to
                            (match == current)
                    }
                }
                .groupBy { it.first.row }
        }
        return spans
    }

    private fun sameMatches(matches: List<SearchMatch>, current: SearchMatch?): Boolean =
        matches === this.matches && current == this.current

    private fun sameViewport(snapshot: TerminalSnapshot): Boolean = snapshot.viewportScrollY == viewportScrollY &&
        snapshot.rows == rows &&
        snapshot.cols == cols &&
        snapshot.activeArea == activeArea
}

private fun TerminalSelection.shiftedBy(deltaCells: Int, focusToo: Boolean): TerminalSelection =
    copy(anchorIndex = anchorIndex + deltaCells, focusIndex = if (focusToo) focusIndex + deltaCells else focusIndex)
