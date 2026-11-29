package com.deptheos.app.ui

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.deptheos.app.R
import com.deptheos.app.model.AppModel
import com.deptheos.app.model.LibrarySelecting
import com.deptheos.app.model.LibraryStack
import com.deptheos.app.model.Presented
import com.deptheos.app.model.deleteRenders
import com.deptheos.app.model.deleteStacks
import com.deptheos.app.model.named
import com.deptheos.app.model.openStack
import com.deptheos.app.model.retry
import com.deptheos.app.model.togglePicked
import uniffi.deptheos_ffi.FailureInfo
import uniffi.deptheos_ffi.RenderInfo
import uniffi.deptheos_ffi.UnstackedInfo

private val TILE_SHAPE = RoundedCornerShape(10.dp)

/** A stack's tile, by what it holds: its renders, or a failed batch stack. */
@Composable
fun LibraryTile(model: AppModel, tile: LibraryStack) {
    when (val content = tile.content) {
        is LibraryStack.Content.Renders -> StackTile(model, tile, content.cover)
        is LibraryStack.Content.Failure -> FailureTile(model, content.failure)
    }
}

/**
 * A stack: its cover's thumbnail (the newest starred render, else the
 * newest), name and caption. Tap opens it at its working version; hold for
 * its menu. Star and Rename act on the cover; each render's own actions
 * are in Stacking.
 */
@Composable
private fun StackTile(model: AppModel, tile: LibraryStack, cover: RenderInfo) {
    val words = model.words ?: return
    val name = model.named(cover.stackName)
    // The render is named only when the stack has more than one.
    val numbered = tile.total != 1
    val renders = pluralStringResource(R.plurals.renders_count, tile.total, tile.total)
    Tile(
        model, tile.stack,
        spoken = stringResource(R.string.tile_spoken, name, renders),
        // The cover, in the engine's words: "Render 4, Pyramid, starred".
        value = words.renderSpoken(cover.number, cover.name, cover.settings.algorithm, cover.picked),
        name = name,
        caption = caption(model, tile, cover),
        menu = { close ->
            MenuItem(R.string.tile_open, R.drawable.ic_open_in_new, enabled = !model.libraryHeld) {
                close()
                model.openStack(tile.stack)
            }
            val star = when {
                cover.picked && numbered -> stringResource(R.string.tile_unstar_number, cover.number.toInt())
                cover.picked -> stringResource(R.string.tile_unstar)
                numbered -> stringResource(R.string.tile_star_number, cover.number.toInt())
                else -> stringResource(R.string.tile_star)
            }
            MenuItem(star, if (cover.picked) R.drawable.ic_star_border else R.drawable.ic_star) {
                close()
                model.togglePicked(cover)
            }
            MenuItem(
                if (numbered) stringResource(R.string.tile_export_number, cover.number.toInt()) else stringResource(R.string.tile_export),
                R.drawable.ic_upload,
            ) {
                close()
                model.exports.exportRender(cover.id)
            }
            MenuItem(R.string.tile_rename_stack, R.drawable.ic_edit) {
                close()
                model.present(Presented.RenameStack(tile.stack, name))
            }
            SelectItem(model, tile.stack, close)
            HorizontalDivider()
            // The cleanup once the result wanted is starred.
            val unstarred = model.history.unstarred(tile.stack)
            MenuItem(
                if (unstarred.isEmpty()) {
                    stringResource(R.string.tile_keep_only_starred)
                } else {
                    pluralStringResource(R.plurals.tile_delete_unstarred, unstarred.size, unstarred.size)
                },
                R.drawable.ic_star, enabled = !model.libraryHeld && unstarred.isNotEmpty(), destructive = true,
            ) {
                close()
                model.deleteRenders(unstarred)
            }
            MenuItem(R.string.tile_delete_stack, R.drawable.ic_delete, enabled = !model.libraryHeld, destructive = true) {
                close()
                model.deleteStacks(listOf(tile.stack))
            }
        },
        onOpen = { model.openStack(tile.stack) },
    ) {
        // Read while in view (`HistoryModel.thumbnailAppeared`).
        DisposableEffect(cover.id) {
            model.history.thumbnailAppeared(cover.id)
            onDispose { model.history.thumbnailDisappeared(cover.id) }
        }
        model.history.thumbnails[cover.id]?.let {
            Image(
                it.asImageBitmap(), contentDescription = null,
                modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop,
            )
        }
        tile.badge?.let { CountBadge(it, Modifier.align(Alignment.TopEnd)) }
        if (model.exports.open.isLoading(cover.id)) ExportOpening(Modifier.align(Alignment.Center))
    }
}

/**
 * "Pyramid · 24 of 30 frames" for an only render; "#4 · Pyramid" or "#4 ★
 * · Pyramid" of several: the star goes on the cover's number.
 */
@Composable
private fun caption(model: AppModel, tile: LibraryStack, cover: RenderInfo): String {
    val words = model.words ?: return ""
    // The engine's name for the method.
    val method = words.algorithmSummary(cover.settings.algorithm)
    if (tile.total > 1 || cover.picked) {
        return listOf(words.renderName(cover.number, null, cover.picked), method).joinToString(SEPARATOR)
    }
    val stacked = cover.included.count { it }
    val total = cover.frames.size
    val frames = if (stacked == total) {
        pluralStringResource(R.plurals.frames_count, total, total)
    } else {
        pluralStringResource(R.plurals.frames_included, total, stacked, total)
    }
    return listOf(method, frames).joinToString(SEPARATOR)
}

/** A failed batch stack. Tap loads its frames and settings to try again. */
@Composable
private fun FailureTile(model: AppModel, failure: FailureInfo) {
    Tile(
        model, failure.stack,
        spoken = failure.label,
        name = failure.label,
        caption = stringResource(R.string.tile_tap_to_retry),
        openLabel = stringResource(R.string.tile_retry_action),
        menu = { close ->
            MenuItem(R.string.tile_open_to_retry, R.drawable.ic_restore, enabled = !model.libraryHeld) {
                close()
                model.retry(failure)
            }
            SelectItem(model, failure.stack, close)
            HorizontalDivider()
            MenuItem(R.string.tile_delete_failed_stack, R.drawable.ic_delete, enabled = !model.libraryHeld, destructive = true) {
                close()
                model.deleteStacks(listOf(failure.stack))
            }
        },
        onOpen = { model.retry(failure) },
    ) {
        Column(
            Modifier.align(Alignment.Center).padding(8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(stringResource(R.string.tile_failed), color = MaterialTheme.colorScheme.error)
            // The engine's words.
            Text(
                failure.error,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
            )
        }
    }
}

/** Frames kept and no render yet: its name and frame count. */
@Composable
fun UnstackedTile(model: AppModel, stack: UnstackedInfo) {
    val name = model.named(stack.name)
    val frames = stack.frames.toInt()
    Tile(
        model, stack.stack,
        spoken = stringResource(R.string.tile_unstacked_spoken, name),
        name = name,
        caption = pluralStringResource(R.plurals.frames_count, frames, frames),
        menu = { close ->
            MenuItem(R.string.tile_open, R.drawable.ic_open_in_new, enabled = !model.libraryHeld) {
                close()
                model.openStack(stack.stack)
            }
            SelectItem(model, stack.stack, close)
            HorizontalDivider()
            MenuItem(R.string.tile_delete_stack, R.drawable.ic_delete, enabled = !model.libraryHeld, destructive = true) {
                close()
                model.deleteStacks(listOf(stack.stack))
            }
        },
        onOpen = { model.openStack(stack.stack) },
    ) {
        Column(
            Modifier.align(Alignment.Center).padding(8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Icon(painterResource(R.drawable.ic_layers), contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(stringResource(R.string.not_stacked_label), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/**
 * A tile's frame: the picture area at 4:3, outlined while its stack is on
 * screen, then its name and caption. Tap opens it, or while selecting
 * selects it; a long press shows its menu.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Tile(
    model: AppModel,
    stack: String,
    spoken: String,
    name: String,
    value: String? = null,
    openLabel: String? = null,
    caption: String,
    menu: @Composable (close: () -> Unit) -> Unit,
    onOpen: () -> Unit,
    picture: @Composable BoxScope.() -> Unit,
) {
    val selecting = model.library.selecting
    val selected = stack in selecting.selected
    val onScreen = model.working.stack == stack
    // The stack running can be gone back to; others wait.
    val enabled = selecting is LibrarySelecting.On || !model.libraryHeld || onScreen
    var menuOpen by remember { mutableStateOf(false) }
    Box {
        Column(
            Modifier
                .clip(TILE_SHAPE)
                .combinedClickable(
                    enabled = enabled,
                    role = Role.Button,
                    onClickLabel = openLabel,
                    onLongClick = { if (selecting is LibrarySelecting.Off) menuOpen = true },
                    onClick = {
                        if (selecting is LibrarySelecting.On) model.library.toggleSelected(stack) else onOpen()
                    },
                )
                .alpha(if (enabled) 1f else 0.5f)
                .semantics(mergeDescendants = true) {
                    contentDescription = spoken
                    value?.let { stateDescription = it }
                    if (selecting is LibrarySelecting.On || onScreen) this.selected = selected || (selecting is LibrarySelecting.Off && onScreen)
                },
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .aspectRatio(4f / 3f)
                    .clip(TILE_SHAPE)
                    .background(MaterialTheme.colorScheme.surfaceContainerHighest)
                    .then(
                        if (onScreen && selecting is LibrarySelecting.Off) {
                            Modifier.border(2.dp, MaterialTheme.colorScheme.primary, TILE_SHAPE)
                        } else {
                            Modifier
                        },
                    ),
            ) {
                picture()
                if (selecting is LibrarySelecting.On) SelectionMark(selected, Modifier.align(Alignment.TopStart))
            }
            Text(
                name,
                Modifier.padding(top = 4.dp),
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                caption,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
            menu { menuOpen = false }
        }
    }
}

/** Over a tile while its render loads for Export. */
@Composable
private fun ExportOpening(modifier: Modifier) {
    val label = stringResource(R.string.tile_opening_to_export)
    Surface(modifier, shape = RoundedCornerShape(50), color = MaterialTheme.colorScheme.surface.copy(alpha = 0.85f)) {
        CircularProgressIndicator(
            Modifier.padding(10.dp).size(24.dp).semantics { contentDescription = label },
            strokeWidth = 2.dp,
        )
    }
}

@Composable
private fun SelectionMark(selected: Boolean, modifier: Modifier) {
    Surface(modifier.padding(6.dp), shape = RoundedCornerShape(50), color = MaterialTheme.colorScheme.surface.copy(alpha = 0.85f)) {
        Icon(
            painterResource(if (selected) R.drawable.ic_check_circle else R.drawable.ic_radio_button_unchecked),
            contentDescription = null,
            tint = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(24.dp),
        )
    }
}

/** "4", or "2 of 4" when a filter or search lets two through (the engine's words). */
@Composable
private fun CountBadge(text: String, modifier: Modifier) {
    Surface(
        modifier.padding(6.dp),
        shape = RoundedCornerShape(8.dp),
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.85f),
    ) {
        Row(Modifier.padding(horizontal = 6.dp, vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(painterResource(R.drawable.ic_photo_library), contentDescription = null, modifier = Modifier.size(12.dp))
            Text(text, Modifier.padding(start = 3.dp), style = MaterialTheme.typography.labelSmall)
        }
    }
}

@Composable
private fun SelectItem(model: AppModel, stack: String, close: () -> Unit) {
    MenuItem(R.string.library_select, R.drawable.ic_check_circle) {
        close()
        model.library.setSelecting(LibrarySelecting.On(setOf(stack)))
    }
}

@Composable
private fun MenuItem(@StringRes label: Int, @DrawableRes icon: Int, enabled: Boolean = true, destructive: Boolean = false, onClick: () -> Unit) =
    MenuItem(stringResource(label), icon, enabled, destructive, onClick)

@Composable
private fun MenuItem(label: String, @DrawableRes icon: Int, enabled: Boolean = true, destructive: Boolean = false, onClick: () -> Unit) {
    val color = if (destructive) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
    DropdownMenuItem(
        text = { Text(label, color = if (enabled) color else color.copy(alpha = 0.38f)) },
        leadingIcon = { Icon(painterResource(icon), contentDescription = null, tint = if (enabled) color else color.copy(alpha = 0.38f)) },
        enabled = enabled,
        onClick = onClick,
    )
}
