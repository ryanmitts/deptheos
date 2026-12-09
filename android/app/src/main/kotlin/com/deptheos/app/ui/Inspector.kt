package com.deptheos.app.ui

import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.deptheos.app.R
import com.deptheos.app.model.AppModel
import com.deptheos.app.model.Presented
import com.deptheos.app.model.renderSetup
import com.deptheos.app.model.showing
import java.text.DateFormat
import java.util.Date
import kotlin.coroutines.cancellation.CancellationException
import uniffi.deptheos_ffi.RenderInfo
import uniffi.deptheos_ffi.SetupRowInfo

/**
 * Render Info, a render's record, read-only, in the Frames page in
 * place of the renders, with Back to them (ADR-142, ADR-163): its
 * thumbnail, when it was stacked, its star and the change line, then the
 * engine's sections (method and sliders, alignment, RAW decoder, frames,
 * what was left out). A row the working version has otherwise carries
 * the edited dot and its value under it. Nothing here changes anything:
 * Revert is with the working version's controls.
 */
@Composable
fun RenderInfoPage(model: AppModel, render: RenderInfo) {
    val words = model.words ?: return
    val back = { model.dismiss(Presented.RenderInfo(render.id)) }
    var backProgress by remember { mutableFloatStateOf(0f) }
    PredictiveBackHandler { progress ->
        try {
            progress.collect { backProgress = it.progress }
            backProgress = 0f
            back()
        } catch (e: CancellationException) {
            backProgress = 0f
            throw e
        }
    }
    DisposableEffect(render.id) {
        model.history.thumbnailAppeared(render.id)
        onDispose { model.history.thumbnailDisappeared(render.id) }
    }
    Column(Modifier.fillMaxSize().graphicsLayer { translationX = backProgress * size.width * 0.2f }) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = back) {
                Icon(painterResource(R.drawable.ic_arrow_back), stringResource(R.string.render_info_back))
            }
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.render_info), style = MaterialTheme.typography.titleLarge)
                // "#3 · sharper", the engine's.
                Text(
                    words.renderName(render.number, render.name, false),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        val sections = model.renderSetup(render.id).orEmpty()
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(bottom = 32.dp)) {
            item { Head(model, render) }
            for (section in sections) {
                item(key = "title ${section.part}") {
                    // The engine's words.
                    Text(
                        section.title,
                        Modifier.padding(start = 16.dp, end = 16.dp, top = 20.dp, bottom = 4.dp),
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                items(section.rows) { row -> SetupRow(row) }
            }
        }
    }
}

/** The thumbnail, "Stacked Nov 14, 2026, 10:42 AM" with its star, and the change line. */
@Composable
private fun Head(model: AppModel, render: RenderInfo) {
    val words = model.words ?: return
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        model.history.thumbnails[render.id]?.let {
            Image(
                it.asImageBitmap(),
                null,
                Modifier.fillMaxWidth().heightIn(max = 180.dp).clip(RoundedCornerShape(8.dp)),
                contentScale = ContentScale.Fit,
            )
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            // The engine's words, with the date in the system's style.
            val stacked = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(render.createdMs))
            Text(words.stackedAtLine(stacked), style = MaterialTheme.typography.bodyMedium)
            if (render.picked) {
                Icon(painterResource(R.drawable.ic_star), stringResource(R.string.render_starred), Modifier.size(16.dp), tint = StarColor)
            }
        }
        model.showing(render.id)?.changeLine?.let {
            // The engine's words.
            Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** "Smoothness  4", with the edited dot and "Working version: 6" under it where it differs; read as one. */
@Composable
private fun SetupRow(row: SetupRowInfo) {
    val spoken = listOfNotNull(row.label, row.value, row.working).filter { it.isNotEmpty() }.joinToString(", ")
    Column(
        Modifier
            .fillMaxWidth()
            .clearAndSetSemantics { contentDescription = spoken }
            .padding(horizontal = 16.dp, vertical = 6.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(row.label, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
            if (row.differs) EditedDot(Modifier.padding(start = 6.dp), spoken = false)
            Text(
                row.value,
                Modifier.weight(1f).padding(start = 8.dp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.End,
            )
        }
        row.working?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
