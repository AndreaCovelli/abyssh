package io.github.andreacovelli.abyssh.ui.screens.terminal

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.AnimationState
import androidx.compose.animation.core.AnimationVector
import androidx.compose.animation.core.DecayAnimationSpec
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.animateDecay
import androidx.compose.animation.rememberSplineBasedDecay
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.isCtrlPressed
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.input.pointer.util.addPointerInputChange
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import io.github.andreacovelli.abyssh.R
import io.github.andreacovelli.abyssh.service.terminal.TerminalSnapshot
import io.github.andreacovelli.abyssh.ui.terminal.TerminalGestureConfig
import io.github.andreacovelli.abyssh.ui.terminal.rememberTerminalGestureConfig
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.pow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

private const val MAX_ZOOM = 6f

/** How far zoom mode magnifies when it starts, and when a double tap zooms in. */
private const val FOCUS_ZOOM = 2f

/** How far Ctrl with plus or minus steps the scale. */
private const val KEY_ZOOM_STEP = 0.5f

/** Leeway for a scale that is already on a step, so Ctrl+plus doesn't skip the next one. */
private const val KEY_ZOOM_SLACK = 0.01f

/** How much Ctrl with one mouse wheel notch magnifies or shrinks. */
private const val WHEEL_ZOOM_PER_NOTCH = 1.2f

/** How far one mouse wheel notch pans, as Compose's scrollable lists scroll. */
private val WHEEL_PAN_PER_NOTCH = 64.dp

/**
 * Zoom mode: magnifies the drawn terminal without changing its font size, so the grid
 * and the remote terminal's size stay as they are. [scale] and [offset] place the
 * canvas, scaled from its top left corner, and always keep it covering its frame.
 */
@Stable
internal class TerminalZoomState {
    var active by mutableStateOf(false)
        private set
    var scale by mutableFloatStateOf(1f)
        private set
    var offset by mutableStateOf(Offset.Zero)
        private set

    /** Counts scale changes, so the indicator shows again on each; 0 keeps it hidden. */
    var changes by mutableIntStateOf(0)
        private set

    // Set by [toggle] until the frame knows its size and zooms in on the cursor.
    private var pendingFocus = false

    // The frame's size, from [fit], for the keys, which don't come with one.
    private var frame = Size.Zero

    fun toggle() {
        if (active) {
            exit()
        } else {
            active = true
            pendingFocus = true
        }
    }

    fun exit() {
        active = false
        pendingFocus = false
        scale = 1f
        offset = Offset.Zero
    }

    /** Zooms in on [focus] once, the first time the frame has a size after [toggle]. */
    fun focusOnEntry(focus: Offset, size: Size) {
        if (!pendingFocus || size.isEmpty()) return
        pendingFocus = false
        zoomOn(focus, size)
    }

    /**
     * A pinch or drag: scales by [zoom] around [centroid], then moves by [pan]. Returns
     * whether the canvas moved or changed scale.
     */
    fun transform(centroid: Offset, pan: Offset, zoom: Float, size: Size): Boolean {
        val before = scale to offset
        scaleAround(centroid, scale * zoom, pan, size)
        return (scale to offset) != before
    }

    /**
     * Ctrl with plus or minus: moves the scale [steps] steps of [KEY_ZOOM_STEP] around the
     * middle of the frame. A scale a pinch left between steps goes to the nearest step
     * that way.
     */
    fun stepScale(steps: Int) {
        val current = scale / KEY_ZOOM_STEP
        val step = if (steps > 0) floor(current + KEY_ZOOM_SLACK) else ceil(current - KEY_ZOOM_SLACK)
        scaleAround(frame.center, (step + steps) * KEY_ZOOM_STEP, Offset.Zero, frame)
    }

    /** Ctrl+0: shows the whole terminal again, staying in zoom mode. */
    fun resetScale() = place(1f, Offset.Zero, frame)

    /** A double tap: zooms in on [focus], or back out to the whole terminal. */
    fun toggleFocus(focus: Offset, size: Size) {
        if (scale > 1f) place(1f, Offset.Zero, size) else zoomOn(focus, size)
    }

    /** Keeps the canvas covering a frame that changed size. */
    fun fit(size: Size) {
        frame = size
        place(scale, offset, size)
    }

    /** Magnifies [focus], given in unzoomed canvas pixels, and centers it. */
    private fun zoomOn(focus: Offset, size: Size) {
        place(FOCUS_ZOOM, size.center - focus * FOCUS_ZOOM, size)
    }

    /** Scales to [newScale] keeping [centroid] in place, then moves by [pan]. */
    private fun scaleAround(centroid: Offset, newScale: Float, pan: Offset, size: Size) {
        val clamped = newScale.coerceIn(1f, MAX_ZOOM)
        place(clamped, centroid - (centroid - offset) * (clamped / scale) + pan, size)
    }

    private fun place(newScale: Float, newOffset: Offset, size: Size) {
        if (newScale != scale) changes++
        scale = newScale
        offset = Offset(
            newOffset.x.coerceIn(size.width * (1f - newScale), 0f),
            newOffset.y.coerceIn(size.height * (1f - newScale), 0f),
        )
    }
}

private val Size.center: Offset get() = Offset(width / 2f, height / 2f)

/** The middle of the cursor's cell in unzoomed canvas pixels, or the middle of the canvas. */
internal fun TerminalSnapshot.cursorFocus(size: Size): Offset {
    val onScreen = cursorVisible && cursorX in 0 until cols && cursorY in 0 until rows
    if (!onScreen) return size.center
    return Offset((cursorX + 0.5f) / cols * size.width, (cursorY + 0.5f) / rows * size.height)
}

/**
 * Keeps a one-finger pan in zoom mode moving after the finger lifts, slowing as the
 * terminal's own scrolling does, until it reaches an edge or a touch stops it.
 */
private class ZoomPanFling(
    private val zoom: TerminalZoomState,
    private val config: TerminalGestureConfig,
    private val decay: DecayAnimationSpec<Offset>,
) {
    private var job: Job? = null

    /** Whether the touch going on, or the last one, stopped a fling; it isn't a tap then. */
    var stoppedFling = false
        private set

    fun stop() {
        job?.cancel()
    }

    suspend fun PointerInputScope.track(size: () -> Size) = coroutineScope {
        val flingScope = this
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            stoppedFling = job?.isActive == true
            job?.cancel()
            val velocity = VelocityTracker()
            velocity.addPointerInputChange(down)
            var multiTouch = false
            var cancelled = false
            do {
                // Before the pan and tap detectors, which consume lifts too: here only a touch
                // the system cancelled is a consumed lift.
                val event = awaitPointerEvent(PointerEventPass.Initial)
                if (event.changes.count { it.pressed } > 1) multiTouch = true
                event.changes.firstOrNull { it.id == down.id }?.let { change ->
                    velocity.addPointerInputChange(change)
                    cancelled = !change.pressed && change.isConsumed
                }
            } while (event.changes.any { it.pressed })
            if (!multiTouch && !cancelled) job = flingScope.fling(velocity.calculateVelocity(), size)
        }
    }

    private fun CoroutineScope.fling(velocity: Velocity, size: () -> Size): Job? {
        val max = config.maxFlingVelocityPx
        val initial = Offset(velocity.x.coerceIn(-max, max), velocity.y.coerceIn(-max, max))
        if (zoom.scale <= 1f || initial.getDistance() < config.minFlingVelocityPx) return null
        return launch {
            var last = Offset.Zero
            AnimationState(
                Offset.VectorConverter,
                Offset.Zero,
                AnimationVector(initial.x, initial.y),
            ).animateDecay(decay) {
                val moved = zoom.transform(Offset.Zero, value - last, 1f, size())
                last = value
                if (!moved) cancelAnimation()
            }
        }
    }
}

/**
 * Mouse wheel and touchpad scrolling in zoom mode: with Ctrl, it zooms around the
 * pointer; without, it pans, sideways with Shift on a wheel that only turns one way.
 */
private suspend fun PointerInputScope.trackWheel(zoom: TerminalZoomState, fling: ZoomPanFling, size: () -> Size) {
    val panPerNotch = WHEEL_PAN_PER_NOTCH.toPx()
    awaitPointerEventScope {
        while (true) {
            val event = awaitPointerEvent()
            val change = event.changes.firstOrNull()
            if (event.type != PointerEventType.Scroll || change == null) continue
            fling.stop()
            val delta = change.scrollDelta
            val mods = event.keyboardModifiers
            if (mods.isCtrlPressed) {
                // The wheel turned away from the user, a negative delta, zooms in.
                zoom.transform(change.position, Offset.Zero, WHEEL_ZOOM_PER_NOTCH.pow(-delta.y), size())
            } else {
                val sideways = mods.isShiftPressed && delta.x == 0f
                val pan = if (sideways) Offset(delta.y, 0f) else delta
                zoom.transform(Offset.Zero, -pan * panPerNotch, 1f, size())
            }
            change.consume()
        }
    }
}

/**
 * Draws [content] at [zoom]'s scale and offset. While zoom mode is on, a pinch zooms,
 * a drag pans and flings on when lifted, a double tap zooms in or out, a tap calls
 * [onTap], the mouse wheel pans or, with Ctrl, zooms, and back leaves zoom mode; the
 * terminal underneath gets none of this input.
 */
@Composable
internal fun TerminalZoomFrame(
    zoom: TerminalZoomState,
    snapshot: () -> TerminalSnapshot,
    onTap: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    var size by remember { mutableStateOf(Size.Zero) }
    val currentOnTap by rememberUpdatedState(onTap)
    val config = rememberTerminalGestureConfig()
    val decay = rememberSplineBasedDecay<Offset>()
    val fling = remember(zoom, config, decay) { ZoomPanFling(zoom, config, decay) }
    BackHandler(enabled = zoom.active, onBack = zoom::exit)
    LaunchedEffect(zoom.active, size) {
        if (!zoom.active) return@LaunchedEffect
        zoom.fit(size)
        zoom.focusOnEntry(snapshot().cursorFocus(size), size)
    }
    Box(modifier = modifier.fillMaxSize().clipToBounds().onSizeChanged { size = it.toSize() }) {
        Box(
            modifier = Modifier.fillMaxSize().graphicsLayer {
                transformOrigin = TransformOrigin(0f, 0f)
                scaleX = zoom.scale
                scaleY = zoom.scale
                translationX = zoom.offset.x
                translationY = zoom.offset.y
            },
        ) {
            content()
        }
        if (zoom.active) {
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .pointerInput(fling) { with(fling) { track { size } } }
                    .pointerInput(fling) { trackWheel(zoom, fling) { size } }
                    .pointerInput(zoom) {
                        detectTransformGestures { centroid, pan, gestureZoom, _ ->
                            zoom.transform(centroid, pan, gestureZoom, size)
                        }
                    }
                    .pointerInput(zoom) {
                        detectTapGestures(
                            onTap = { if (!fling.stoppedFling) currentOnTap() },
                            onDoubleTap = { zoom.toggleFocus(it, size) },
                        )
                    },
            )
        }
        TerminalZoomIndicator(
            text = stringResource(R.string.terminal_zoom_scale, zoom.scale),
            changes = zoom.changes,
            modifier = Modifier.align(Alignment.Center),
        )
    }
}
