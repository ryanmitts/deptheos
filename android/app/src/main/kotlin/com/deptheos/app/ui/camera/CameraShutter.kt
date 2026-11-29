package com.deptheos.app.ui.camera

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/** What the shutter shows on its face: a bracket's delay, a sweep's frames as saved, or a bracket's progress around its ring. */
sealed interface ShutterFace {
    data object Idle : ShutterFace
    /** With the seconds left. */
    data class Counting(val left: Int) : ShutterFace
    data class Sweep(val frames: Int) : ShutterFace
    data class Bracket(val taken: Int, val planned: Int) : ShutterFace
    /** The burst's last frames are landing. */
    data object Saving : ShutterFace

    val active: Boolean get() = this is Sweep || this is Bracket
}

/** The camera's shutter, as iOS's: a white ring, its face white at rest and red while a burst runs. */
@Composable
fun CameraShutter(face: ShutterFace, reduceMotion: Boolean, modifier: Modifier = Modifier) {
    val pulse = rememberInfiniteTransition(label = "sweep pulse")
    val grown by pulse.animateFloat(0f, 1f, infiniteRepeatable(tween(700), RepeatMode.Restart), label = "ring")
    Box(modifier.size(CameraLayout.SHUTTER), contentAlignment = Alignment.Center) {
        Canvas(Modifier.size(CameraLayout.SHUTTER)) {
            val side = size.minDimension
            val ring = 5.dp.toPx()
            val radius = side / 2 - ring / 2
            if (face is ShutterFace.Sweep && !reduceMotion) {
                // Pulses while the sweep runs; with reduced motion the red face and its count say so.
                drawCircle(Color.Red.copy(alpha = 0.8f * (1 - grown)), radius * (1 + 0.3f * grown), style = Stroke(4.dp.toPx()))
            }
            drawCircle(Color.White, radius, style = Stroke(ring))
            if (face is ShutterFace.Bracket && face.planned > 0) {
                drawArc(
                    Color.Red, -90f, 360f * face.taken / face.planned, false,
                    topLeft = Offset(ring / 2, ring / 2), size = Size(side - ring, side - ring),
                    style = Stroke(ring, cap = StrokeCap.Round),
                )
            }
            val inner = when {
                face is ShutterFace.Bracket -> 48.dp.toPx()
                face.active -> 54.dp.toPx()
                else -> 64.dp.toPx()
            }
            val corner = if (face is ShutterFace.Bracket) 14.dp.toPx() else inner / 2
            drawRoundRect(
                if (face.active) Color.Red else Color.White,
                topLeft = Offset((side - inner) / 2, (side - inner) / 2),
                size = Size(inner, inner),
                cornerRadius = CornerRadius(corner, corner),
            )
        }
        when (face) {
            is ShutterFace.Counting -> Text(
                "${face.left}", color = Color.Black, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold,
            )
            is ShutterFace.Sweep -> Text("${face.frames}", color = Color.White, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
            is ShutterFace.Bracket -> Text("${face.taken}", color = Color.White, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
            ShutterFace.Saving -> CircularProgressIndicator(Modifier.size(28.dp), color = Color.Black, strokeWidth = 3.dp)
            ShutterFace.Idle -> Unit
        }
    }
}
