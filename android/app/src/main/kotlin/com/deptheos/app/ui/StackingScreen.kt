package com.deptheos.app.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconToggleButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.deptheos.app.R
import com.deptheos.app.model.AppModel
import com.deptheos.app.model.Panel
import com.deptheos.app.model.RenderMode
import com.deptheos.app.model.StackingState
import com.deptheos.app.model.canStack
import com.deptheos.app.model.cancelStack
import com.deptheos.app.model.named
import com.deptheos.app.model.showLibrary
import com.deptheos.app.model.stack
import com.deptheos.app.model.stackName
import com.deptheos.app.model.viewerSubtitle
import com.deptheos.app.ui.adjust.AdjustButton
import com.deptheos.app.ui.adjust.AdjustScreen
import com.deptheos.app.ui.retouch.RetouchButton
import com.deptheos.app.ui.retouch.RetouchScreen
import com.deptheos.app.ui.viewer.Viewer
import com.deptheos.app.ui.viewer.ViewerDeck
import uniffi.deptheos_ffi.StackPhase

/**
 * Stacking: the photo full bleed on dark (`Viewer`), the stack's name
 * over it with Frames and Stack Settings, and under it the deck
 * (`ViewerDeck`) with Stack, or the run's progress and Cancel, a batch's
 * over its stack's (ADR-163).
 * A tap on the photo hides the controls; the sheet over it is
 * `StackingSheet`.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun StackingScreen(model: AppModel) {
    // Adjust and Retouch are modes over Stacking, in its place (`ui/adjust/AdjustScreen.kt`, `ui/retouch/RetouchScreen.kt`).
    if (model.mode is RenderMode.Adjusting) return AdjustScreen(model)
    (model.mode as? RenderMode.Retouching)?.let { return RetouchScreen(model, it.open) }
    BackHandler { model.showLibrary() }
    val stacking = model.running.stack
    val controls = model.panel != Panel.PhotoOnly
    // Stacking is dark in its own views, not the window's.
    MaterialTheme(colorScheme = darkColorScheme(primary = MaterialTheme.colorScheme.primary)) {
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            // What the bars cover: the photo fits between them, and zoomed in drags clear of them.
            // Measured while they show, so hiding them doesn't refit the photo.
            var topBar by remember { mutableIntStateOf(0) }
            var bottomBar by remember { mutableIntStateOf(0) }
            val sides = WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal).asPaddingValues()
            val direction = LocalLayoutDirection.current
            val clear = with(LocalDensity.current) {
                PaddingValues(
                    start = sides.calculateStartPadding(direction),
                    top = topBar.toDp(),
                    end = sides.calculateEndPadding(direction),
                    bottom = bottomBar.toDp(),
                )
            }
            Box(
                Modifier
                    .fillMaxSize()
                    .clickable(remember { MutableInteractionSource() }, indication = null) { model.toggleControls() },
            ) {
                Viewer(model, clear, labels = controls)
            }
            AnimatedVisibility(controls, enter = fadeIn(), exit = fadeOut()) {
                TopAppBar(
                    title = {
                        Column {
                            Text(model.named(model.stackName), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            model.viewerSubtitle?.let {
                                Text(it, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    },
                    navigationIcon = {
                        IconButton(onClick = { model.showLibrary() }) {
                            Icon(painterResource(R.drawable.ic_arrow_back), stringResource(R.string.back_to_library))
                        }
                    },
                    actions = {
                        SheetButtons(model)
                        AdjustButton(model)
                        RetouchButton(model)
                        ExportButton(model)
                    },
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Black.copy(alpha = 0.4f)),
                    modifier = Modifier.onSizeChanged { if (controls) topBar = it.height },
                )
            }
            AnimatedVisibility(
                controls,
                Modifier.align(Alignment.BottomCenter),
                enter = fadeIn(),
                exit = fadeOut(),
            ) {
                Surface(
                    Modifier.fillMaxWidth().onSizeChanged { if (controls) bottomBar = it.height },
                    color = Color.Black.copy(alpha = 0.6f),
                ) {
                    Box(Modifier.navigationBarsPadding().padding(horizontal = 16.dp, vertical = 12.dp)) {
                        ViewerDeck(model) {
                            val batch = model.running.batch
                            when {
                                batch != null -> BatchProgressRow(model, batch, stacking)
                                stacking != null -> StackProgressRow(model, stacking)
                                else -> StackButton(model)
                            }
                        }
                    }
                }
            }
            if (controls && stacking == null) {
                val above = with(LocalDensity.current) { bottomBar.toDp() } + 12.dp
                StackNotice(model, Modifier.align(Alignment.BottomCenter).padding(bottom = above))
            }
        }
        SystemBars(shown = controls)
        StackingSheet(model)
    }
}

/** The status and navigation bars, hidden with the controls; a swipe from an edge shows them a while. */
@Composable
private fun SystemBars(shown: Boolean) {
    val view = LocalView.current
    DisposableEffect(view, shown) {
        val window = view.context.activity()?.window
        val bars = window?.let { WindowCompat.getInsetsController(it, view) }
        if (bars != null) {
            bars.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            if (shown) bars.show(WindowInsetsCompat.Type.systemBars()) else bars.hide(WindowInsetsCompat.Type.systemBars())
        }
        onDispose { bars?.show(WindowInsetsCompat.Type.systemBars()) }
    }
}

private tailrec fun Context.activity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.activity()
    else -> null
}

/** Frames and Stack Settings in the bar, each opening its sheet and closing it again. */
@Composable
private fun SheetButtons(model: AppModel) {
    IconToggleButton(
        checked = model.panel.side == Panel.Side.SOURCES,
        onCheckedChange = { model.togglePanel(Panel.Side.SOURCES) },
    ) {
        Icon(painterResource(R.drawable.ic_photo_library), stringResource(R.string.sheet_frames))
    }
    IconToggleButton(
        checked = model.panel.side == Panel.Side.SETTINGS,
        onCheckedChange = { model.togglePanel(Panel.Side.SETTINGS) },
    ) {
        Icon(painterResource(R.drawable.ic_tune), stringResource(R.string.sheet_stack_settings))
    }
}

/** Stack the working version's included frames. */
@Composable
internal fun StackButton(model: AppModel) {
    val included = model.rows.count { it.included }
    Button(onClick = { model.stack() }, enabled = included > 0 && model.canStack, modifier = Modifier.testTag("stack")) {
        Text(stringResource(R.string.stack))
    }
}

/** "Aligning and stacking 12 of 66", its bar, and Cancel. */
@Composable
internal fun StackProgressRow(model: AppModel, stacking: StackingState) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 16.dp)) {
            Text(progressLabel(stacking), color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
            LinearProgressIndicator(
                progress = { stacking.fraction.toFloat() },
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
            )
        }
        FilledTonalButton(onClick = { model.cancelStack() }, enabled = !stacking.isSaving) {
            Text(stringResource(R.string.cancel))
        }
    }
}

@Composable
internal fun progressLabel(stacking: StackingState): String {
    val stage = stacking.stage
    if (stage is StackingState.Stage.Saving) return stringResource(R.string.progress_saving)
    val progress = (stage as StackingState.Stage.Stacking).progress
    val step = stringResource(
        when (progress.phase) {
            StackPhase.STARTED -> R.string.progress_started
            StackPhase.ALIGNING -> R.string.progress_aligning
            StackPhase.FINALIZING -> R.string.progress_finalizing
            StackPhase.REVERSED -> R.string.progress_reversed
            StackPhase.BLENDING -> R.string.progress_blending
            StackPhase.COMPLETED -> R.string.progress_completed
        },
    )
    val (current, total) = progress.current.toInt() to progress.total.toInt()
    return if (current > 0 && total > 0) stringResource(R.string.progress_count, step, current, total) else step
}
