package io.github.andreacovelli.abyssh.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import io.github.andreacovelli.abyssh.ui.theme.AbyssColors
import io.github.andreacovelli.abyssh.ui.theme.AbyssTypography
import kotlin.math.roundToInt
import kotlinx.coroutines.launch

/**
 * Slides [content] left to reveal [revealLabel] over [revealColor] and calls [onSwipe]
 * when released past [threshold].
 */
@Composable
fun SwipeRevealRow(
    swipeKey: Any,
    revealLabel: String,
    revealColor: Color,
    onSwipe: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    revealShape: Shape = RectangleShape,
    maxSwipe: Dp = 120.dp,
    threshold: Dp = 72.dp,
    resetOnTrigger: Boolean = false,
    minHeight: Dp = Dp.Unspecified,
    foregroundModifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit,
) {
    val colors = AbyssColors.current
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val maxSwipePx = with(density) { maxSwipe.toPx() }
    val thresholdPx = with(density) { threshold.toPx() }
    val offsetX = remember(swipeKey) { Animatable(0f) }

    LaunchedEffect(enabled) {
        if (!enabled) offsetX.snapTo(0f)
    }

    Box(modifier = modifier.fillMaxWidth()) {
        if (enabled) {
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .clip(revealShape)
                    .background(revealColor)
                    .padding(end = 14.dp),
                contentAlignment = Alignment.CenterEnd,
            ) {
                AbyssText(
                    revealLabel,
                    style = AbyssTypography.current.label,
                    color = colors.background,
                )
            }
        }
        Box(
            modifier = Modifier
                .offset { IntOffset(offsetX.value.roundToInt(), 0) }
                .fillMaxWidth()
                .let { if (minHeight != Dp.Unspecified) it.heightIn(min = minHeight) else it }
                .then(foregroundModifier)
                .pointerInput(swipeKey, enabled) {
                    if (!enabled) return@pointerInput
                    detectHorizontalDragGestures(
                        onHorizontalDrag = { change, dragAmount ->
                            change.consume()
                            val next = (offsetX.value + dragAmount).coerceIn(-maxSwipePx, 0f)
                            scope.launch { offsetX.snapTo(next) }
                        },
                        onDragEnd = {
                            val triggered = offsetX.value <= -thresholdPx
                            if (triggered) onSwipe()
                            if (!triggered || resetOnTrigger) {
                                scope.launch { offsetX.animateTo(0f, animationSpec = tween(140)) }
                            }
                        },
                        onDragCancel = {
                            scope.launch { offsetX.animateTo(0f, animationSpec = tween(140)) }
                        },
                    )
                },
            propagateMinConstraints = true,
            content = content,
        )
    }
}
