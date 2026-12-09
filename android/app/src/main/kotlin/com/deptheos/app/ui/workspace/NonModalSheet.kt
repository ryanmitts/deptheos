package com.deptheos.app.ui.workspace

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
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
import kotlinx.coroutines.launch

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

/**
 * An honest non-modal two-detent bottom sheet anchored at the workspace's
 * bottom edge. Unlike `ModalBottomSheet`, it has no scrim and sits inside
 * the workspace `Box` so touches above it pan and zoom the live photo
 * unobstructed. Dragging the handle snaps cleanly between `halfHeight` and
 * `fullHeight`, or dismisses when `dismissible` and dragged below half.
 */
@Composable
internal fun NonModalSheet(
    detent: SheetDetent,
    onDetentChange: (SheetDetent) -> Unit,
    halfHeight: Dp,
    fullHeight: Dp,
    modifier: Modifier = Modifier,
    dismissible: Boolean = true,
    onDismiss: () -> Unit = {},
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainerLow,
    content: @Composable ColumnScope.() -> Unit,
) {
    val density = LocalDensity.current
    val reduced = rememberReducedMotion()
    val scope = rememberCoroutineScope()
    val halfPx = with(density) { halfHeight.toPx() }.coerceAtLeast(1f)
    val fullPx = with(density) { fullHeight.toPx() }.coerceAtLeast(halfPx)
    val targetPx = if (detent == SheetDetent.FULL) fullPx else halfPx
    val heightPx = remember { Animatable(targetPx) }
    var dragging by remember { mutableStateOf(false) }

    LaunchedEffect(targetPx, dragging) {
        if (!dragging) {
            if (reduced) {
                heightPx.snapTo(targetPx)
            } else {
                heightPx.animateTo(
                    targetPx,
                    spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMediumLow),
                )
            }
        }
    }

    val halfNow by rememberUpdatedState(halfPx)
    val fullNow by rememberUpdatedState(fullPx)
    val detentNow by rememberUpdatedState(detent)
    val dismissibleNow by rememberUpdatedState(dismissible)
    val onDetentNow by rememberUpdatedState(onDetentChange)
    val onDismissNow by rememberUpdatedState(onDismiss)

    val shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)
    val currentDp = with(density) { heightPx.value.coerceAtLeast(0f).toDp() }
    val handleLabel = stringResource(
        if (detent == SheetDetent.FULL) R.string.workspace_collapse_sheet else R.string.workspace_expand_sheet,
    )

    Column(
        modifier
            .fillMaxWidth()
            .height(currentDp)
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
                .pointerInput(Unit) {
                    var totalDy = 0f
                    detectVerticalDragGestures(
                        onDragStart = {
                            dragging = true
                            totalDy = 0f
                        },
                        onDragCancel = {
                            dragging = false
                            val settle = if (detentNow == SheetDetent.FULL) fullNow else halfNow
                            scope.launch {
                                heightPx.animateTo(
                                    settle,
                                    spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMediumLow),
                                )
                            }
                        },
                        onDragEnd = {
                            dragging = false
                            val now = heightPx.value
                            val mid = (halfNow + fullNow) / 2f
                            val dismissAt = halfNow * 0.62f
                            val quickDown = totalDy > with(density) { 48.dp.toPx() }
                            val quickUp = totalDy < -with(density) { 48.dp.toPx() }
                            when {
                                detentNow == SheetDetent.HALF && dismissibleNow && (now < dismissAt || (quickDown && now < halfNow * 0.85f)) -> {
                                    onDismissNow()
                                }
                                now > mid || (detentNow == SheetDetent.HALF && quickUp) -> {
                                    onDetentNow(SheetDetent.FULL)
                                    scope.launch {
                                        heightPx.animateTo(
                                            fullNow,
                                            spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMediumLow),
                                        )
                                    }
                                }
                                else -> {
                                    onDetentNow(SheetDetent.HALF)
                                    scope.launch {
                                        heightPx.animateTo(
                                            halfNow,
                                            spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMediumLow),
                                        )
                                    }
                                }
                            }
                        },
                    ) { change, dy ->
                        change.consume()
                        totalDy += dy
                        val minPx = if (dismissibleNow) 0f else halfNow * 0.85f
                        val next = (heightPx.value - dy).coerceIn(minPx, fullNow)
                        scope.launch { heightPx.snapTo(next) }
                    }
                }
                .clickable(onClickLabel = handleLabel, role = Role.Button) {
                    onDetentNow(if (detentNow == SheetDetent.FULL) SheetDetent.HALF else SheetDetent.FULL)
                },
            contentAlignment = Alignment.Center,
        ) {
            Box(Modifier.size(36.dp, 4.dp).background(Color.White.copy(alpha = 0.30f), CircleShape))
        }
        content()
    }
}
