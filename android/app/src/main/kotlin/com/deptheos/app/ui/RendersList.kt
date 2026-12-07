package com.deptheos.app.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.deptheos.app.R
import com.deptheos.app.model.AppModel
import com.deptheos.app.model.Presented
import com.deptheos.app.model.askRevert
import com.deptheos.app.model.compareWithRender
import com.deptheos.app.model.deleteRenders
import com.deptheos.app.model.editedBaseLine
import com.deptheos.app.model.othersOf
import com.deptheos.app.model.renderLoading
import com.deptheos.app.model.showRenderInfo
import com.deptheos.app.model.showStackRender
import com.deptheos.app.model.showing
import com.deptheos.app.model.shownRender
import com.deptheos.app.model.stackRenders
import com.deptheos.app.model.togglePicked
import uniffi.deptheos_ffi.RenderInfo
import uniffi.deptheos_ffi.Words

/**
 * The stack's renders, newest first: thumbnail, "#4 ★ · sharper", "Depth
 * · R8 S5 B3", and for an edited base Edited and the engine's count ("2
 * changes"). A tap shows that render, nothing else, the sheet dropping
 * low; the one shown has the ring, and one on its way shows progress. A
 * long press or the row's button opens its menu (`RenderMenu`, the View
 * panel's strip's too). The notice after a delete, with Undo, is at the
 * head, since the sheet's foot is off screen at its low height (ADR-140,
 * ADR-142).
 */
@Composable
fun RendersList(model: AppModel) {
    val words = model.words ?: return
    // Newest first.
    val renders = model.stackRenders.asReversed()
    // Asked once for the list: the base's row says it whatever is shown.
    val edits = model.editedBaseLine
    Box(Modifier.fillMaxSize()) {
        if (renders.isEmpty()) {
            Column(
                Modifier.fillMaxWidth().padding(32.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(stringResource(R.string.sheet_no_renders), style = MaterialTheme.typography.titleMedium)
                Text(
                    stringResource(R.string.renders_empty_text),
                    textAlign = TextAlign.Center,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            LazyColumn(Modifier.fillMaxSize().padding(top = 8.dp)) {
                items(renders, key = { it.id }) { render ->
                    RenderRow(model, words, render, edits.takeIf { render.id == model.working.base })
                }
            }
        }
        DeletedNotice(model, Modifier.align(Alignment.TopCenter), edge = Alignment.Top)
    }
}

/** A render's row; `edits` is the edited base's count, `null` for any other. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun RenderRow(model: AppModel, words: Words, render: RenderInfo, edits: String?) {
    val shown = model.shownRender == render.id
    var menu by remember { mutableStateOf(false) }
    val edited = stringResource(R.string.edited)
    // The engine's words: "Render 4, Pyramid, starred".
    val spoken = words.renderSpoken(render.number, render.name, render.settings.algorithm, render.picked)
    Row(
        Modifier
            .fillMaxWidth()
            .combinedClickable(
                enabled = !model.held,
                onClick = {
                    // The photo shows above the sheet.
                    model.revealViewer()
                    model.showStackRender(render.id)
                },
                onLongClick = { menu = true },
            )
            .semantics {
                contentDescription = spoken
                selected = shown
                if (edits != null) stateDescription = edited
            }
            .padding(start = 16.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RenderThumbnail(model, render, selected = shown, loading = model.renderLoading == render.id, edited = edits != null)
        Column(Modifier.weight(1f).padding(start = 12.dp)) {
            RenderTitle(words, render)
            // The engine's words.
            Lines(listOfNotNull(words.algorithmSummary(render.settings.algorithm), edits?.takeIf { it.isNotEmpty() }))
        }
        Box {
            IconButton(onClick = { menu = true }, enabled = !model.held) {
                Icon(painterResource(R.drawable.ic_more), stringResource(R.string.render_options))
            }
            RenderMenu(model, render, menu) { menu = false }
        }
    }
}

@Composable
private fun Lines(lines: List<String>) {
    for (line in lines) {
        Text(
            line,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * Its menu: Render Info, Compare with Result (through the viewer's
 * view), Revert to #n, then Rename and the star, then what deletes, at
 * once into Recently Deleted with Undo.
 */
@Composable
internal fun RenderMenu(model: AppModel, render: RenderInfo, open: Boolean, close: () -> Unit) {
    DropdownMenu(expanded = open, onDismissRequest = close) {
        MenuItem(R.string.render_info, R.drawable.ic_info) {
            close()
            model.showRenderInfo(render.id)
        }
        if (model.photo.shown != null && model.shownRender != render.id) {
            MenuItem(R.string.render_compare_with_result, R.drawable.ic_view_split, enabled = !model.busy) {
                close()
                model.compareWithRender(render.id)
            }
        }
        // As the change line's Revert would, were this render shown.
        val revert = model.showing(render.id)?.revert
        DropdownMenuItem(
            text = { Text(stringResource(R.string.revert_to_number, render.number.toInt())) },
            leadingIcon = { Icon(painterResource(R.drawable.ic_restore), null) },
            enabled = revert != null && !model.busy,
            onClick = {
                close()
                revert?.let { model.askRevert(it) }
            },
        )
        HorizontalDivider()
        MenuItem(R.string.rename_render, R.drawable.ic_edit) {
            close()
            model.present(Presented.RenameRender(render.id, render.name ?: ""))
        }
        MenuItem(
            if (render.picked) R.string.render_unstar else R.string.render_star,
            if (render.picked) R.drawable.ic_star_border else R.drawable.ic_star,
        ) {
            close()
            model.togglePicked(render)
        }
        HorizontalDivider()
        MenuItem(R.string.delete_render, R.drawable.ic_delete, enabled = !model.busy) {
            close()
            model.deleteRenders(listOf(render.id))
        }
        // The cleanup once this is the render wanted; starred ones stay.
        val others = model.othersOf(render)
        DropdownMenuItem(
            text = {
                Text(
                    if (others.isEmpty()) {
                        stringResource(R.string.delete_other_renders_none)
                    } else {
                        pluralStringResource(R.plurals.delete_other_renders, others.size, others.size)
                    },
                )
            },
            leadingIcon = { Icon(painterResource(R.drawable.ic_delete), null) },
            enabled = others.isNotEmpty() && !model.busy,
            onClick = {
                close()
                model.deleteRenders(others)
            },
        )
    }
}

@Composable
private fun MenuItem(label: Int, icon: Int, enabled: Boolean = true, onClick: () -> Unit) {
    DropdownMenuItem(
        text = { Text(stringResource(label)) },
        leadingIcon = { Icon(painterResource(icon), null) },
        enabled = enabled,
        onClick = onClick,
    )
}

/** The engine's "#4 ★ · sharper", its star drawn. */
@Composable
internal fun RenderTitle(words: Words, render: RenderInfo, starred: Boolean = true) {
    val parts = words.renderName(render.number, render.name, starred && render.picked).split("★", limit = 2).map { it.trim() }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(parts[0], style = MaterialTheme.typography.titleSmall, maxLines = 1)
        if (parts.size > 1) {
            Icon(painterResource(R.drawable.ic_star), null, Modifier.size(14.dp), tint = StarColor)
            if (parts[1].isNotEmpty()) {
                Text(parts[1], style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

internal val StarColor = Color(0xFFFFD60A)

/** Its thumbnail, read while in view: ringed when shown, Edited on the edited base, progress while on its way. */
@Composable
private fun RenderThumbnail(model: AppModel, render: RenderInfo, selected: Boolean, loading: Boolean, edited: Boolean) {
    DisposableEffect(render.id) {
        model.history.thumbnailAppeared(render.id)
        onDispose { model.history.thumbnailDisappeared(render.id) }
    }
    val shape = RoundedCornerShape(6.dp)
    Box(
        Modifier
            .size(96.dp, 54.dp)
            .border(2.dp, if (selected) MaterialTheme.colorScheme.primary else Color.Transparent, shape)
            .padding(2.dp)
            .clip(shape)
            .background(Color.White.copy(alpha = 0.08f)),
    ) {
        model.history.thumbnails[render.id]?.let {
            Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        }
        if (edited) {
            Row(
                Modifier
                    .align(Alignment.BottomStart)
                    .padding(3.dp)
                    .background(Color.Black.copy(alpha = 0.6f), RoundedCornerShape(50))
                    .padding(horizontal = 5.dp, vertical = 1.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                EditedDot(spoken = false)
                Text(stringResource(R.string.edited), style = MaterialTheme.typography.labelSmall, color = Color.White)
            }
        }
        if (loading) CircularProgressIndicator(Modifier.align(Alignment.Center).size(20.dp), strokeWidth = 2.dp)
    }
}
