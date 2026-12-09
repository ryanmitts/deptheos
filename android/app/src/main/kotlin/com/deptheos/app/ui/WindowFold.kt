package com.deptheos.app.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.window.layout.FoldingFeature
import androidx.window.layout.WindowInfoTracker

/**
 * Whether the window currently spans a vertical fold or hinge, from
 * `WindowInfoTracker`. Grids use this to pick an even column count so
 * tiles sit beside the crease rather than across it.
 */
@Composable
internal fun rememberVerticalFold(): Boolean {
    val activity = LocalContext.current.findActivity()
    var hasVerticalFold by remember { mutableStateOf(false) }
    LaunchedEffect(activity) {
        if (activity == null) return@LaunchedEffect
        WindowInfoTracker.getOrCreate(activity)
            .windowLayoutInfo(activity)
            .collect { info ->
                hasVerticalFold = info.displayFeatures
                    .filterIsInstance<FoldingFeature>()
                    .any { it.orientation == FoldingFeature.Orientation.VERTICAL }
            }
    }
    return hasVerticalFold
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
