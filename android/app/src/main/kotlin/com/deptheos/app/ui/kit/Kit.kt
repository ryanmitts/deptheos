package com.deptheos.app.ui.kit

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.deptheos.app.ui.HudBackground
import com.deptheos.app.ui.HudBorder
import com.deptheos.app.ui.camera.reducedMotion

/**
 * The controls over the photo, the same on both phones: one size, one
 * fill and one hierarchy. `colorScheme.primary` is for a screen's one
 * primary action; a chosen chip or toggle takes the neutral `selected`.
 */
internal object Kit {
    val gap = 8.dp
    val pad = 12.dp
    /** A control's height, and a round one's side: a finger's room. */
    val control = 48.dp
    /** A chip as drawn, inside a `control`-tall touch area. */
    val chip = 34.dp
    val panelRadius = 22.dp
    val panelMaxWidth = 560.dp
    /** Room left at a scrolling row's end for its fade. */
    val fadeWidth = 18.dp

    /** A control at rest. */
    val fill = Color.White.copy(alpha = 0.10f)
    /** A chosen chip or a toggle that is on. */
    val selected = Color.White.copy(alpha = 0.22f)
    val selectedBorder = Color.White.copy(alpha = 0.30f)
    /** A control that is off. */
    const val DISABLED = 0.38f
}

/** A floating panel's fill and edge: solid, never a blur. */
internal fun Modifier.kitPanel(): Modifier {
    val shape = RoundedCornerShape(Kit.panelRadius)
    return clip(shape).background(HudBackground).border(1.dp, HudBorder, shape)
}

/** A panel over the photo, no wider than 560 dp. */
@Composable
internal fun KitPanel(modifier: Modifier = Modifier, content: @Composable BoxScope.() -> Unit) {
    Box(modifier.widthIn(max = Kit.panelMaxWidth).fillMaxWidth().kitPanel(), content = content)
}

/** A horizontally scrolling row's trailing edge faded, while there is more to scroll to. */
internal fun Modifier.kitScrollFade(more: Boolean = true): Modifier =
    if (!more) {
        this
    } else {
        graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
            .drawWithContent {
                drawContent()
                val width = Kit.fadeWidth.toPx()
                drawRect(
                    Brush.horizontalGradient(listOf(Color.Black, Color.Transparent), startX = size.width - width, endX = size.width),
                    blendMode = BlendMode.DstIn,
                )
            }
    }

/** System animations off, which the kit takes as reduced motion. */
@Composable
internal fun rememberReducedMotion(): Boolean {
    val context = LocalContext.current
    return remember(context) { reducedMotion(context) }
}
