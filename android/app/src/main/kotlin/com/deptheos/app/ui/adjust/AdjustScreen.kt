package com.deptheos.app.ui.adjust

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Snackbar
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.deptheos.app.R
import com.deptheos.app.model.AppModel
import com.deptheos.app.model.E2E
import com.deptheos.app.model.adjustTitle
import com.deptheos.app.model.canAdjust
import com.deptheos.app.model.copyAdjustments
import com.deptheos.app.model.pasteAdjustments
import com.deptheos.app.model.startAdjusting
import com.deptheos.app.model.stopAdjusting
import com.deptheos.app.ui.DeptheosDarkTheme
import com.deptheos.app.ui.HudBackground
import com.deptheos.app.ui.HudBorder
import com.deptheos.app.ui.HudText
import com.deptheos.app.ui.ViewerBackground
import kotlinx.coroutines.delay
import uniffi.deptheos_ffi.Group
import uniffi.deptheos_ffi.Slider
import uniffi.deptheos_ffi.Tool
import uniffi.deptheos_ffi.ViewEvent

/**
 * Adjust over Stacking (ADR-171), as iOS's `Views/AdjustSessionView.swift`:
 * the photo with a drag's preview over it, the bar (Undo, Redo, More and
 * Done), and the deck. In a window taller than wide the deck is a bottom
 * group bar with an overlay slider drawer that fades out while dragging; in a
 * wider one a column beside the photo, 340 dp wide from 1,000 dp of window and
 * 300 below. Back leaves Crop or the eyedropper first, else is Done.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AdjustScreen(model: AppModel) {
    BackHandler {
        when {
            model.adjust.eyedropping -> model.adjust.eyedropping = false
            model.viewer.adjustView?.tool == Tool.CROP -> model.viewer.on(ViewEvent.Tool(Tool.SLIDERS))
            else -> model.stopAdjusting()
        }
    }
    val adjust = model.adjust
    var group by rememberSaveable { mutableStateOf(Group.TONE) }
    var drawerOpen by rememberSaveable { mutableStateOf(true) }
    var draggingSlider by remember { mutableStateOf<Slider?>(null) }
    val panelGroups = adjust.open?.panel?.groups?.map { it.group }
    LaunchedEffect(panelGroups) {
        val groups = panelGroups ?: return@LaunchedEffect
        if (group !in groups) groups.firstOrNull()?.let { group = it }
    }
    // The end-to-end test's sliders, once Adjust is ready (`E2E.kt`).
    if (E2E.adjusts) {
        val phase = adjust.status?.phase
        val panel = adjust.open?.panel != null
        LaunchedEffect(phase, panel) { E2E.adjust(adjust) }
    }
    // Adjust is dark, as Stacking is.
    DeptheosDarkTheme {
        BoxWithConstraints(Modifier.fillMaxSize().background(ViewerBackground)) {
            val column = maxWidth > maxHeight
            val deckWidth = if (maxWidth >= 1000.dp) 340.dp else 300.dp
            // Without the keyboard's: typing a value moves nothing.
            val deckInsets = WindowInsets.systemBars.union(WindowInsets.displayCutout)
            val adjustView = model.viewer.adjustView
            val holdingBefore = adjustView?.before == true
            val dockAlpha by animateFloatAsState(
                targetValue = if (draggingSlider == null) 1f else 0f,
                animationSpec = tween(durationMillis = 150),
                label = "adjustDockAlpha",
            )
            Column(Modifier.fillMaxSize()) {
                AdjustBar(model, column)
                Row(Modifier.weight(1f).fillMaxWidth()) {
                    Box(Modifier.weight(1f).fillMaxHeight()) {
                        AdjustPhoto(model, Modifier.fillMaxSize())
                        if (!column && adjust.histogramShown && adjustView?.tool != Tool.CROP && !holdingBefore) {
                            adjust.open?.histogram?.let {
                                AdjustHistogram(model, it, Modifier.align(Alignment.TopEnd).padding(12.dp).size(132.dp, 48.dp))
                            }
                        }
                        if (holdingBefore) {
                            Surface(
                                shape = CircleShape,
                                color = HudBackground,
                                contentColor = HudText,
                                border = BorderStroke(1.dp, HudBorder),
                                modifier = Modifier.align(Alignment.TopCenter).padding(top = 12.dp),
                            ) {
                                Text(
                                    stringResource(R.string.adjust_before),
                                    Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                    style = MaterialTheme.typography.labelMedium,
                                )
                            }
                        }
                        Notices(model, Modifier.align(Alignment.TopCenter).padding(12.dp))
                        if (!column) {
                            androidx.compose.animation.AnimatedVisibility(
                                visible = drawerOpen,
                                enter = slideInVertically { it } + fadeIn(tween(180)),
                                exit = slideOutVertically { it } + fadeOut(tween(180)),
                                modifier = Modifier.align(Alignment.BottomCenter).padding(horizontal = 8.dp, vertical = 8.dp),
                            ) {
                                AdjustCompactDrawer(
                                    model = model,
                                    group = group,
                                    draggingSlider = draggingSlider,
                                    onDragging = { draggingSlider = it },
                                    onCollapse = { drawerOpen = false },
                                )
                            }
                        }
                    }
                    if (column) {
                        Surface(
                            Modifier.width(deckWidth).fillMaxHeight()
                                .windowInsetsPadding(deckInsets.only(WindowInsetsSides.End + WindowInsetsSides.Bottom)),
                            color = MaterialTheme.colorScheme.surfaceContainer,
                        ) {
                            AdjustDeck(model)
                        }
                    }
                }
                if (!column) {
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .windowInsetsPadding(deckInsets.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal))
                            .graphicsLayer { alpha = dockAlpha },
                        contentAlignment = Alignment.Center,
                    ) {
                        AdjustCompactDock(
                            model = model,
                            group = group,
                            drawerOpen = drawerOpen,
                            enabled = draggingSlider == null,
                            onPickGroup = { picked ->
                                if (adjustView?.tool == Tool.SLIDERS && group == picked) {
                                    drawerOpen = !drawerOpen
                                } else {
                                    group = picked
                                    drawerOpen = true
                                }
                            },
                            onToggleCrop = {
                                if (adjustView?.tool == Tool.CROP) {
                                    drawerOpen = !drawerOpen
                                } else {
                                    drawerOpen = true
                                }
                            },
                        )
                    }
                }
            }
        }
    }
}

/** The title, Undo and Redo, the More menu and Done. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AdjustBar(model: AppModel, column: Boolean) {
    val adjust = model.adjust
    val status = adjust.status
    var menu by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    TopAppBar(
        title = { Text(model.adjustTitle, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        actions = {
            IconButton(onClick = { adjust.undo() }, enabled = (status?.undo ?: 0u) > 0u) {
                Icon(painterResource(R.drawable.ic_undo), stringResource(R.string.adjust_undo))
            }
            IconButton(onClick = { adjust.redo() }, enabled = (status?.redo ?: 0u) > 0u) {
                Icon(painterResource(R.drawable.ic_redo), stringResource(R.string.adjust_redo))
            }
            Box {
                IconButton(onClick = { menu = true }) {
                    Icon(painterResource(R.drawable.ic_more), stringResource(R.string.adjust_more))
                }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.adjust_zoom_to_fit)) },
                        onClick = {
                            menu = false
                            model.viewerZoom.fitAnimated(scope)
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.export_button)) },
                        leadingIcon = { Icon(painterResource(R.drawable.ic_upload), null) },
                        enabled = model.exports.canExport,
                        onClick = {
                            menu = false
                            model.exports.exportShown()
                        },
                    )
                    HorizontalDivider()
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.adjust_copy)) },
                        onClick = {
                            menu = false
                            model.copyAdjustments()
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.adjust_paste)) },
                        enabled = adjust.copied != null,
                        onClick = {
                            menu = false
                            model.pasteAdjustments()
                        },
                    )
                    if (!column) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.adjust_show_histogram)) },
                            trailingIcon = { Checkbox(checked = adjust.histogramShown, onCheckedChange = null) },
                            onClick = {
                                menu = false
                                adjust.histogramShown = !adjust.histogramShown
                            },
                        )
                    }
                    HorizontalDivider()
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.adjust_reset_all)) },
                        enabled = adjust.value?.isNeutral() == false,
                        onClick = {
                            menu = false
                            adjust.resetAll()
                        },
                    )
                }
            }
            FilledTonalButton(onClick = { model.stopAdjusting() }, Modifier.padding(horizontal = 8.dp).testTag("adjust-done")) {
                Text(stringResource(R.string.adjust_done))
            }
        },
        colors = TopAppBarDefaults.topAppBarColors(containerColor = ViewerBackground),
    )
}

/** The session's notice (the eyedropper's refusal) for a few seconds, else the eyedropper's hint while it is on. */
@Composable
private fun Notices(model: AppModel, modifier: Modifier) {
    val adjust = model.adjust
    val notice = adjust.notice
    LaunchedEffect(notice) {
        if (notice == null) return@LaunchedEffect
        delay(NOTICE_MS)
        if (adjust.notice == notice) adjust.notice = null
    }
    val text = notice ?: if (adjust.eyedropping) stringResource(R.string.adjust_eyedropper_tap) else null
    if (text != null) Snackbar(modifier) { Text(text) }
}

private const val NOTICE_MS = 4000L

/** Stacking's bar: Adjust on the render shown. */
@Composable
internal fun AdjustButton(model: AppModel) {
    IconButton(onClick = { model.startAdjusting() }, enabled = model.canAdjust, modifier = Modifier.testTag("adjust")) {
        Icon(painterResource(R.drawable.ic_adjust), stringResource(R.string.adjust_button))
    }
}
