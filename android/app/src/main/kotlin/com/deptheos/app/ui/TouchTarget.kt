package com.deptheos.app.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** The least a control's touch area is, each way. */
internal val MinTouch = 48.dp

/**
 * `content` laid out and drawn at its own size, under a box of at least
 * 48 dp each way centered on it that takes the touches (`hit`: the click
 * or gesture and the semantics). Nothing beside it moves. `content`
 * draws, and shows a press through `Modifier.indication` on the
 * interaction source `hit`'s click uses; its own semantics are cleared by
 * the caller where `hit` says them.
 */
@Composable
internal fun TouchTarget(hit: Modifier, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Layout(contents = listOf({ Box { content() } }, { Box(hit) }), modifier = modifier) { (drawn, target), constraints ->
        val shown = drawn.first().measure(constraints)
        val min = MinTouch.roundToPx()
        val w = maxOf(shown.width, min)
        val h = maxOf(shown.height, min)
        val touch = target.first().measure(Constraints.fixed(w, h))
        layout(shown.width, shown.height) {
            shown.place(0, 0)
            // Over what is drawn, so it takes the touches first.
            touch.place((shown.width - w) / 2, (shown.height - h) / 2)
        }
    }
}

/**
 * Laid out `drawn` tall but measured and touched 48 dp tall, centered, for
 * a control that draws centered in its height (a slider): its touch area
 * grows without moving what is beside it.
 */
internal fun Modifier.touchHeight(drawn: Dp): Modifier = layout { measurable, constraints ->
    val height = drawn.roundToPx()
    val touch = maxOf(height, MinTouch.roundToPx())
    val placeable = measurable.measure(constraints.copy(minHeight = touch, maxHeight = touch))
    layout(placeable.width, height) { placeable.place(0, (height - touch) / 2) }
}
