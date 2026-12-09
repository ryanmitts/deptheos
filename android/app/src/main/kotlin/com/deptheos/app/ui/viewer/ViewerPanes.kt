package com.deptheos.app.ui.viewer

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.deptheos.app.R
import com.deptheos.app.model.Aligned
import com.deptheos.app.model.AppModel
import com.deptheos.app.model.CompareSource
import com.deptheos.app.model.Latest
import com.deptheos.app.model.compareTarget
import com.deptheos.app.model.comparing
import com.deptheos.app.model.depthMapLabel
import com.deptheos.app.model.frameLabel
import com.deptheos.app.model.label
import com.deptheos.app.model.layout
import com.deptheos.app.model.resultLabel
import com.deptheos.app.model.shownLitFile
import com.deptheos.app.model.standIn
import com.deptheos.app.ui.MinTouch
import com.deptheos.app.ui.TouchTarget
import uniffi.deptheos_ffi.CompareLayout
import uniffi.deptheos_ffi.Overlay
import uniffi.deptheos_ffi.ViewCompare
import uniffi.deptheos_ffi.ViewLight
import uniffi.deptheos_ffi.ViewState

/**
 * The photo as the engine's view says (ADR-149), as iOS's
 * `Views/ViewerView.swift`: the result alone, a frame alone (with
 * Contribution once lined up), the result laid out with what it is
 * compared with, or the depth map, whole or lit; the result under its
 * crop where the view's pane is the result. While a stack runs, the
 * live map shows in place of all but a frame alone; while a stack opens,
 * its thumbnail stands in. Panes share `AppModel.viewerZoom`; every
 * picture is a `PanePicture` its load holds.
 *
 * `clear` is what the bars cover; `labels` whether the panes' labels
 * show (the controls are up).
 */
@Composable
fun Viewer(model: AppModel, clear: PaddingValues, labels: Boolean) {
    val viewer = model.viewer
    val state = viewer.state
    val result = model.photo.shown
    val stacking = model.running.stack
    val live = stacking?.takeIf { !it.isSaving }?.liveMap
    val standIn = model.standIn
    val toggle = { model.toggleControls() }
    Box(Modifier.fillMaxSize()) {
        when {
            live != null && (state !is ViewState.Frame || result == null) -> AtFit(live, clear)
            standIn != null -> AtFit(standIn, clear)
            else -> when (state) {
                is ViewState.Frame -> {
                    val lined = viewer.aligned.latest.shown?.takeIf { state.overlay == Overlay.CONTRIBUTION }
                    val own = viewer.frame.latest.shown
                    val picture = lined?.picture ?: own?.picture ?: result?.picture
                    if (picture != null) {
                        TiledPicture(
                            picture,
                            model.viewerZoom,
                            Modifier.fillMaxSize(),
                            clear,
                            fitsNewPicture = false,
                            onTap = toggle,
                            layout = model.standInLayout(picture),
                        )
                    }
                    val file = lined?.source?.framePath ?: own?.path
                    if (labels && file != null && stacking == null) {
                        TopLabel(clear) {
                            // Over a result, the frame alone goes back to it.
                            if (result != null) {
                                ClosingLabel(model.frameLabel(file), stringResource(R.string.viewer_back_to_result), close = { viewer.showResultAlone() })
                            } else {
                                PhotoLabel(model.frameLabel(file))
                            }
                        }
                    }
                    if (picture == null) Waiting(model)
                }
                ViewState.Result ->
                    if (result != null) {
                        TiledPicture(
                            result.picture,
                            model.viewerZoom,
                            Modifier.fillMaxSize(),
                            clear,
                            onTap = toggle,
                            layout = model.layout(result.picture),
                        )
                    } else {
                        Waiting(model)
                    }
                is ViewState.Compare -> {
                    // A straightened result alone until it is made unstraightened.
                    val compared = viewer.comparedResult
                    if (compared != null && model.comparing) {
                        Compare(model, compared, state.compare, clear, labels)
                    } else if (result != null) {
                        TiledPicture(
                            result.picture,
                            model.viewerZoom,
                            Modifier.fillMaxSize(),
                            clear,
                            onTap = toggle,
                            layout = model.standInLayout(result.picture),
                        )
                    } else {
                        Waiting(model)
                    }
                }
                is ViewState.Map -> {
                    val lit = viewer.lit.latest.shown?.takeIf { state.light is ViewLight.Lit }
                    val picture = lit?.picture ?: viewer.map.latest.shown?.picture ?: result?.picture
                    if (picture != null) {
                        val standIn = model.standInLayout(picture)
                        TiledPicture(
                            picture,
                            model.viewerZoom,
                            Modifier.fillMaxSize(),
                            clear,
                            fitsNewPicture = false,
                            onTap = toggle,
                            // A tap lights the frame the result took that point from, with the
                            // controls up; not on a straightened result, which lies otherwise.
                            onImageTap = { at -> labels && standIn == null && viewer.tapMap(at.x, at.y) },
                            layout = standIn,
                        )
                    } else {
                        Waiting(model)
                    }
                    if (labels && stacking == null) {
                        TopLabel(clear) {
                            ClosingLabel(
                                model.depthMapLabel(model.shownLitFile),
                                stringResource(R.string.viewer_close_depth_map),
                                close = { viewer.toggleDepthMap() },
                                wholeMap = if (state.light is ViewLight.Whole) null else ({ viewer.unlight() }),
                            )
                        }
                    }
                }
            }
        }
    }
}

/** `picture`'s layout where it is the result, straightened, in another picture's place; `null`, the whole, else. */
private fun AppModel.standInLayout(picture: PanePicture): PaneLayout? =
    if (picture.angle != 0.0 && picture === photo.shown?.picture) layout(picture) else null

/** Nothing to show yet: No Frames for a stack without any, else the wait. */
@Composable
private fun Waiting(model: AppModel) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        if (model.rows.isEmpty() && model.photo.shown == null && model.photo !is Latest.Loading) {
            Text(stringResource(R.string.no_frames), color = Color.White)
        } else {
            CircularProgressIndicator()
        }
    }
}

/** A plain bitmap at fit between the bars: the live map, or a thumbnail standing in. */
@Composable
private fun AtFit(bitmap: Bitmap, clear: PaddingValues) {
    Image(
        bitmap.asImageBitmap(),
        contentDescription = null,
        modifier = Modifier.fillMaxSize().padding(clear),
        contentScale = ContentScale.Fit,
    )
}

/**
 * The result laid out with what it is compared with: split by a divider
 * to drag, side by side, above and below, or flicked in place. Panes zoom
 * and pan together. Swapped, the result is leading or on top.
 */
@Composable
private fun Compare(model: AppModel, result: PanePicture, compare: ViewCompare, clear: PaddingValues, labels: Boolean) {
    val shown = model.viewer.aligned.latest.shown
    val swapped = compare.swapped && shown != null
    val other = shown?.picture
    val otherLabel = compareText(model, shown)
    val resultLabel = model.resultLabel
    val toggle = { model.toggleControls() }
    val zoom = model.viewerZoom
    val direction = LocalLayoutDirection.current
    val start = clear.calculateStartPadding(direction)
    val end = clear.calculateEndPadding(direction)
    val top = clear.calculateTopPadding()
    val bottom = clear.calculateBottomPadding()
    when (val layout = compare.layout) {
        CompareLayout.Split -> BoxWithConstraints(Modifier.fillMaxSize()) {
            val width = constraints.maxWidth.toFloat()
            val lead = if (swapped) result else other
            val trail = if (swapped) other else result
            if (lead == null || trail == null) {
                // One made for the compare isn't new to the zoom.
                val fits = result === model.photo.shown?.picture
                TiledPicture(result, zoom, Modifier.fillMaxSize(), clear, fitsNewPicture = fits, onTap = toggle)
            } else {
                val split = model.viewer.split
                // The trailing side under the leading, which takes the gestures, clipped at the divider.
                TiledPicture(trail, zoom, Modifier.fillMaxSize(), clear, fitsNewPicture = false)
                TiledPicture(
                    lead,
                    zoom,
                    Modifier.fillMaxSize().drawWithContent {
                        clipRect(right = size.width * model.viewer.split) { this@drawWithContent.drawContent() }
                    },
                    clear,
                    fitsNewPicture = false,
                    onTap = toggle,
                )
                SplitDivider(
                    x = maxWidth * split,
                    top = top + 8.dp,
                    bottom = bottom + 8.dp,
                    fraction = split,
                    onDrag = { dx -> model.viewer.split = (model.viewer.split + dx / width).coerceIn(0.02f, 0.98f) },
                    onSet = { model.viewer.split = it.coerceIn(0.02f, 0.98f) },
                )
            }
            if (labels) {
                Row(
                    Modifier.align(Alignment.BottomStart).fillMaxWidth()
                        .padding(start = start + 12.dp, end = end + 12.dp, bottom = bottom + 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    PhotoLabel(if (swapped) resultLabel else otherLabel)
                    Spacer(Modifier.width(24.dp))
                    PhotoLabel(if (swapped) otherLabel else resultLabel)
                }
            }
        }
        CompareLayout.SideBySide -> Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
            val insetsLead = PaddingValues(start = start, top = top, bottom = bottom)
            val insetsTrail = PaddingValues(end = end, top = top, bottom = bottom)
            Pane(model, if (swapped) result else other, if (swapped) resultLabel else otherLabel, insetsLead, labels, Modifier.weight(1f))
            Pane(model, if (swapped) other else result, if (swapped) otherLabel else resultLabel, insetsTrail, labels, Modifier.weight(1f))
        }
        CompareLayout.TopAndBottom -> Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            val insetsTop = PaddingValues(start = start, end = end, top = top)
            val insetsBottom = PaddingValues(start = start, end = end, bottom = bottom)
            Pane(model, if (swapped) result else other, if (swapped) resultLabel else otherLabel, insetsTop, labels, Modifier.weight(1f))
            Pane(model, if (swapped) other else result, if (swapped) otherLabel else resultLabel, insetsBottom, labels, Modifier.weight(1f))
        }
        is CompareLayout.Flicker -> Box(Modifier.fillMaxSize()) {
            val flipped = layout.source && other != null
            TiledPicture(if (flipped) other!! else result, zoom, Modifier.fillMaxSize(), clear, fitsNewPicture = false, onTap = toggle)
            if (labels) {
                Box(Modifier.align(Alignment.BottomStart).padding(start = start + 12.dp, bottom = bottom + 8.dp)) {
                    PhotoLabel(if (flipped) otherLabel else resultLabel)
                }
            }
        }
    }
}

/** One pane of Side by Side or Top and Bottom, its label in its lower corner above what covers it. */
@Composable
private fun Pane(
    model: AppModel,
    picture: PanePicture?,
    label: String,
    insets: PaddingValues,
    labels: Boolean,
    modifier: Modifier,
) {
    Box(modifier.fillMaxSize().clipToBounds()) {
        if (picture != null) {
            TiledPicture(picture, model.viewerZoom, Modifier.fillMaxSize(), insets, fitsNewPicture = false, onTap = { model.toggleControls() })
        } else {
            CircularProgressIndicator(Modifier.align(Alignment.Center))
        }
        if (labels) {
            val direction = LocalLayoutDirection.current
            Box(
                Modifier.align(Alignment.BottomStart).padding(
                    start = insets.calculateStartPadding(direction) + 12.dp,
                    bottom = insets.calculateBottomPadding() + 8.dp,
                ),
            ) { PhotoLabel(label) }
        }
    }
}

/**
 * "Frame 23" (its number alone, so two fit by the divider), "#3", noting
 * when it couldn't be lined up: what is on screen, possibly a frame
 * passed during a drag.
 */
private fun compareText(model: AppModel, shown: Aligned?): String {
    val source: CompareSource = shown?.source ?: model.compareTarget ?: return ""
    val text = model.label(source, short = true)
    return if (shown?.aligned == false) model.string(R.string.viewer_not_aligned, text) else text
}

/** Split's divider: white with a dark edge, so it shows on a light photo too, its handle in the middle. */
@Composable
private fun SplitDivider(x: Dp, top: Dp, bottom: Dp, fraction: Float, onDrag: (Float) -> Unit, onSet: (Float) -> Unit) {
    val label = stringResource(R.string.viewer_divider)
    val percent = java.text.NumberFormat.getPercentInstance().format(fraction.toDouble())
    // The gesture outlives a rotation: it reads the drag of the width now.
    val dragNow by rememberUpdatedState(onDrag)
    Box(
        Modifier
            .offset(x = x - MinTouch / 2)
            .padding(top = top, bottom = bottom)
            .width(MinTouch)
            .fillMaxHeight()
            .pointerInput(Unit) { detectHorizontalDragGestures { change, dx -> change.consume(); dragNow(dx) } }
            .semantics {
                contentDescription = label
                stateDescription = percent
                progressBarRangeInfo = ProgressBarRangeInfo(fraction, 0f..1f)
                setProgress { onSet(it); true }
            },
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.width(4.dp).fillMaxHeight().background(Color.Black.copy(alpha = 0.45f)))
        Box(Modifier.width(2.dp).fillMaxHeight().background(Color.White))
        Box(
            Modifier.size(28.dp).background(Color.White, CircleShape).border(1.dp, Color.Black.copy(alpha = 0.45f), CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(painterResource(R.drawable.ic_swap_horiz), null, Modifier.size(16.dp), tint = Color.Black)
        }
    }
}

/** At the top of the photo, under the bar. */
@Composable
private fun TopLabel(clear: PaddingValues, content: @Composable () -> Unit) {
    val direction = LocalLayoutDirection.current
    Box(
        Modifier.padding(
            start = clear.calculateStartPadding(direction) + 16.dp,
            top = clear.calculateTopPadding() + 8.dp,
        ),
    ) { content() }
}

/** A label over the photo. */
@Composable
fun PhotoLabel(text: String) {
    if (text.isEmpty()) return
    Surface(
        shape = CircleShape,
        color = Color.Black.copy(alpha = 0.55f),
        contentColor = Color.White,
        border = androidx.compose.foundation.BorderStroke(1.dp, Color.White.copy(alpha = 0.15f)),
    ) {
        Text(
            text,
            Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * A label with ✕ over the photo: over the depth map "Depth Map ✕" or
 * "Depth Map · Frame 18 ✕", over a frame alone "Frame 23 · name ✕". A tap
 * leaves it (`closeLabel`); with `wholeMap`, TalkBack can put the map's
 * light out from it, since it can't aim a tap on the map.
 */
@Composable
internal fun ClosingLabel(text: String, closeLabel: String, close: () -> Unit, wholeMap: (() -> Unit)? = null) {
    val whole = stringResource(R.string.viewer_show_whole_map)
    val press = remember { MutableInteractionSource() }
    TouchTarget(
        Modifier
            .clickable(press, indication = null, role = Role.Button, onClick = close)
            .semantics {
                contentDescription = closeLabel
                stateDescription = text
                if (wholeMap != null) customActions = listOf(CustomAccessibilityAction(whole) { wholeMap(); true })
            },
    ) {
        Surface(
            shape = CircleShape,
            color = Color.Black.copy(alpha = 0.55f),
            contentColor = Color.White,
            modifier = Modifier.clearAndSetSemantics {},
        ) {
            Row(
                Modifier.indication(press, LocalIndication.current).padding(horizontal = 10.dp).height(32.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(text, style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold), maxLines = 1)
                Icon(painterResource(R.drawable.ic_close), null, Modifier.padding(start = 6.dp).size(14.dp))
            }
        }
    }
}
