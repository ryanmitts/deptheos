package com.deptheos.app.ui.workspace

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.AnchoredDraggableDefaults
import androidx.compose.foundation.gestures.AnchoredDraggableState
import androidx.compose.foundation.gestures.DraggableAnchors
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.anchoredDraggable
import androidx.compose.foundation.gestures.animateTo
import androidx.compose.foundation.gestures.snapTo
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.deptheos.app.R
import com.deptheos.app.ui.HudBorder
import com.deptheos.app.ui.kit.rememberReducedMotion
import kotlinx.coroutines.flow.drop

/**
 * A non-modal bottom sheet's resting height over the live photo.
 *
 * Lifecycle: `HALF` (half or compact height with the live photo interactive
 * above) or `FULL` (expanded to fill the workspace). Changed by dragging
 * or tapping the grabber, or by the sheet's content asking to expand or
 * settle back to half height.
 *
 *     half ◀──drag or tap handle──▶ full
 *     half ──swipe down (when dismissible)──▶ dismissed
 */
internal enum class SheetDetent { HALF, FULL }

/** Where the grabber leaves the sheet: dismissed, or at a detent. */
private enum class Stop { GONE, HALF, FULL }

private val SheetDetent.stop get() = if (this == SheetDetent.FULL) Stop.FULL else Stop.HALF

private val sheetSpring = spring<Float>(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMediumLow)

/**
 * A non-modal two-detent bottom sheet at the workspace's bottom edge,
 * sliding in and out with `visible`. It has no scrim, so touches above it
 * pan and zoom the photo, and it resizes its content rather than sliding
 * over it. The grabber drags and flings it between `halfHeight` and
 * `fullHeight`, or, from half and when `dismissible`, down to dismiss.
 */
@Composable
internal fun NonModalSheet(
    visible: Boolean,
    detent: SheetDetent,
    onDetentChange: (SheetDetent) -> Unit,
    halfHeight: Dp,
    fullHeight: Dp,
    dismissible: Boolean,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainerLow,
    content: @Composable ColumnScope.() -> Unit,
) {
    val reduced = rememberReducedMotion()
    AnimatedVisibility(
        visible = visible,
        modifier = modifier,
        enter = if (reduced) EnterTransition.None else slideInVertically { it } + fadeIn(),
        exit = if (reduced) ExitTransition.None else slideOutVertically { it } + fadeOut(),
    ) {
        val density = LocalDensity.current
        val halfPx = with(density) { halfHeight.toPx() }.coerceAtLeast(1f)
        val fullPx = with(density) { fullHeight.toPx() }.coerceAtLeast(halfPx)
        // Dismissing is offered from half only, so one drag from full stops at half.
        fun anchors(settled: Stop) = DraggableAnchors {
            if (dismissible && settled != Stop.FULL) Stop.GONE at 0f
            Stop.HALF at halfPx
            Stop.FULL at fullPx
        }
        val state = remember { AnchoredDraggableState(detent.stop, anchors(detent.stop)) }
        // What a change of height leaves to animate, added to the offset.
        val shift = remember { Animatable(0f) }
        val goneOffered = dismissible && state.settledValue != Stop.FULL
        LaunchedEffect(halfPx, fullPx, goneOffered) {
            val shown = state.offset + shift.value
            val target = if (state.targetValue == Stop.GONE && !goneOffered) Stop.HALF else state.targetValue
            state.updateAnchors(anchors(state.settledValue), target)
            shift.snapTo(if (reduced || shown.isNaN()) 0f else shown - state.offset)
            shift.animateTo(0f, sheetSpring)
        }
        LaunchedEffect(detent) {
            if (reduced) state.snapTo(detent.stop) else state.animateTo(detent.stop, sheetSpring)
        }
        val onDetentNow by rememberUpdatedState(onDetentChange)
        val onDismissNow by rememberUpdatedState(onDismiss)
        LaunchedEffect(state) {
            // Not the first value: `detent` may have moved on since.
            snapshotFlow { state.settledValue }.drop(1).collect {
                when (it) {
                    Stop.GONE -> onDismissNow()
                    Stop.HALF -> onDetentNow(SheetDetent.HALF)
                    Stop.FULL -> onDetentNow(SheetDetent.FULL)
                }
            }
        }
        val halfNow by rememberUpdatedState(halfPx)
        val fling = AnchoredDraggableDefaults.flingBehavior(
            state,
            // From half down, dismissed past 38% of the way; between half and full, past the middle.
            positionalThreshold = remember { { distance -> if (distance == halfNow) distance * 0.38f else distance / 2f } },
            animationSpec = if (reduced) snap() else sheetSpring,
        )

        val shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)
        val heightPx = state.offset.takeUnless { it.isNaN() } ?: halfPx
        val handleLabel = stringResource(
            if (detent == SheetDetent.FULL) R.string.workspace_collapse_sheet else R.string.workspace_expand_sheet,
        )
        Column(
            Modifier
                .fillMaxWidth()
                .height(with(density) { (heightPx + shift.value).coerceAtLeast(0f).toDp() })
                .clip(shape)
                // Full, it covers the photo, so it is opaque.
                .background(if (detent == SheetDetent.FULL) containerColor.copy(alpha = 1f) else containerColor)
                .border(1.dp, HudBorder, shape)
                // Absorb touches inside the sheet so taps never leak to the photo behind it.
                .pointerInput(Unit) { awaitPointerEventScope { while (true) awaitPointerEvent() } }
                .windowInsetsPadding(ChromeInsets.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal)),
        ) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(28.dp)
                    .anchoredDraggable(
                        state = state,
                        orientation = Orientation.Vertical,
                        reverseDirection = true,
                        flingBehavior = fling,
                    )
                    .clickable(onClickLabel = handleLabel, role = Role.Button) {
                        onDetentNow(if (detent == SheetDetent.FULL) SheetDetent.HALF else SheetDetent.FULL)
                    },
                contentAlignment = Alignment.Center,
            ) {
                Box(Modifier.size(36.dp, 4.dp).background(Color.White.copy(alpha = 0.30f), CircleShape))
            }
            content()
        }
    }
}
