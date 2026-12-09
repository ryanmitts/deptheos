package com.deptheos.app.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.deptheos.app.R
import com.deptheos.app.model.AppModel
import com.deptheos.app.model.FrameState
import com.deptheos.app.model.Place
import com.deptheos.app.model.baseRender
import com.deptheos.app.model.canChoose
import com.deptheos.app.model.choose
import com.deptheos.app.model.clearList
import com.deptheos.app.model.frameOrder
import com.deptheos.app.model.hasPairs
import com.deptheos.app.model.moveAddedToNewStack
import com.deptheos.app.model.newStack
import com.deptheos.app.model.orderWarning
import com.deptheos.app.model.relocate
import com.deptheos.app.model.remove
import com.deptheos.app.model.setAllIncluded
import com.deptheos.app.model.setPairSource
import com.deptheos.app.model.showFrame
import com.deptheos.app.model.shownFrame
import com.deptheos.app.model.sortFrames
import com.deptheos.app.model.takeSplitOffer
import com.deptheos.app.model.toggleIncluded
import java.io.File
import uniffi.deptheos_ffi.FrameChoice
import uniffi.deptheos_ffi.FrameOrder
import uniffi.deptheos_ffi.ListRow
import uniffi.deptheos_ffi.OrderWarningInfo
import uniffi.deptheos_ffi.Source

/**
 * The working version's frames, in stacking order, under a head with how
 * many are included, where they are read from, Add and the list's other
 * commands (left to the Frames page's bar where `commands` is false). A
 * tap shows a frame in the photo; its eye includes or excludes it; a long
 * press offers the frame's other commands. It opens scrolled to the frame
 * shown.
 */
@Composable
fun FramesList(model: AppModel, pickers: FramePickers, commands: Boolean = true) {
    val rows = model.rows
    val locate = rememberLocate(model)
    val list = rememberLazyListState()
    val added = model.frames.addedToExisting != null || model.frames.splitting.offer != null
    val missing = model.frames.missing
    val missingShown = missing.isNotEmpty() && model.frames.offlinePlace == null
    val warning = model.orderWarning
    val pairs = model.hasPairs
    LaunchedEffect(Unit) {
        val at = rows.indexOfFirst { it.file == model.shownFrame }
        val banners = listOf(added, missingShown, warning != null, pairs).count { it }
        if (at > 0) list.scrollToItem((banners + at - 2).coerceAtLeast(0))
    }
    Column(Modifier.fillMaxWidth()) {
        FramesHead(model, pickers, commands)
        if (rows.isEmpty() && !model.adding.inList) return@Column EmptyFrames(model, pickers, scrollable = true)
        LazyColumn(Modifier.fillMaxWidth(), state = list) {
            if (added) item(key = "added") { AddedBanner(model) }
            if (missingShown) item(key = "missing") { MissingBanner(model, missing.size, locate) }
            if (warning != null) item(key = "order") { OrderBanner(model, warning) }
            if (pairs) item(key = "pairs") { PairsSwitch(model) }
            itemsIndexed(rows, key = { _, row -> row.file }) { index, row -> FrameRow(model, index + 1, row) }
            if (model.adding.inList) item(key = "reading") { ReadingRow() }
        }
    }
}

/** Locate…: the folder picker for where the first missing frame's folder is now. */
@Composable
internal fun rememberLocate(model: AppModel): () -> Unit {
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { picked ->
        val old = model.frames.firstMissingFolder
        if (picked != null && old != null) model.launch { model.relocate(old, picked) }
    }
    return { launcher.launch(null) }
}

/** "12 of 14 included", where the frames are, and with `commands` Add and the list's other commands. */
@Composable
private fun FramesHead(model: AppModel, pickers: FramePickers, commands: Boolean) {
    val rows = model.rows
    Row(
        Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 4.dp).heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (rows.isNotEmpty()) {
            Text(
                pluralStringResource(R.plurals.frames_head_included, rows.size, rows.count { it.included }, rows.size),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
        }
        Box(Modifier.weight(1f).padding(horizontal = 8.dp)) { StorageBadge(model) }
        if (commands) {
            AddMenu(model, pickers)
            FramesMoreMenu(model)
        }
    }
}

/**
 * Where the frames are read from on a card or drive ("On SanDisk SD
 * card"), or "Drive Not Connected" while it isn't. Nothing for frames on
 * the device or in Deptheos (ADR-145).
 */
@Composable
internal fun StorageBadge(model: AppModel) {
    val away = model.frames.offlinePlace?.takeIf { model.frames.unavailable.isNotEmpty() }
    val place = away ?: model.frames.framesPlace ?: return
    val label = if (away != null) notConnected(away) else onPlace(place)
    // A label, not a button: it does nothing when tapped.
    Surface(
        shape = MaterialTheme.shapes.small,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        color = Color.Transparent,
    ) {
        Row(
            Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                painterResource(if (away != null) R.drawable.ic_warning else R.drawable.ic_sd_card),
                contentDescription = null,
                Modifier.size(18.dp),
                tint = if (away != null) WarningColor else MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(label, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun onPlace(place: Place): String =
    place.name?.let { stringResource(R.string.place_on, it) } ?: stringResource(R.string.place_on_drive)

@Composable
private fun notConnected(place: Place): String =
    place.name?.let { stringResource(R.string.place_not_connected, it) } ?: stringResource(R.string.place_not_connected_drive)

/** Include All, Exclude All, Keep Every Nth…, the sort order, Remove All Frames, New Stack. */
@Composable
internal fun FramesMoreMenu(model: AppModel) {
    var open by remember { mutableStateOf(false) }
    var confirmClear by remember { mutableStateOf(false) }
    var askNth by remember { mutableStateOf(false) }
    val fixed = model.held
    val empty = model.rows.isEmpty()
    Box {
        IconButton(onClick = { open = true }) {
            Icon(painterResource(R.drawable.ic_more), stringResource(R.string.frames_more))
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.frames_include_all)) },
                leadingIcon = { Icon(painterResource(R.drawable.ic_visibility), contentDescription = null) },
                enabled = !fixed && !empty,
                onClick = {
                    open = false
                    model.setAllIncluded(true)
                },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.frames_exclude_all)) },
                leadingIcon = { Icon(painterResource(R.drawable.ic_visibility_off), contentDescription = null) },
                enabled = !fixed && !empty,
                onClick = {
                    open = false
                    model.setAllIncluded(false)
                },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.frames_keep_every_nth)) },
                enabled = !fixed && model.rows.count { it.included } >= 2,
                onClick = {
                    open = false
                    askNth = true
                },
            )
            HorizontalDivider()
            for ((order, label) in sortOrders) {
                DropdownMenuItem(
                    text = { Text(stringResource(label)) },
                    leadingIcon = {
                        if (model.frameOrder == order) {
                            Icon(painterResource(R.drawable.ic_check), stringResource(R.string.frames_sort_chosen))
                        }
                    },
                    enabled = !fixed,
                    onClick = {
                        open = false
                        model.sortFrames(order)
                    },
                )
            }
            HorizontalDivider()
            // A stack with a render gets its frames back with Revert, so only one never stacked asks.
            DropdownMenuItem(
                text = { Text(stringResource(R.string.frames_remove_all)) },
                leadingIcon = { Icon(painterResource(R.drawable.ic_close), contentDescription = null) },
                enabled = !fixed && !empty,
                onClick = {
                    open = false
                    if (model.baseRender == null) confirmClear = true else model.clearList()
                },
            )
            HorizontalDivider()
            DropdownMenuItem(
                text = { Text(stringResource(R.string.frames_new_stack)) },
                leadingIcon = { Icon(painterResource(R.drawable.ic_add), contentDescription = null) },
                enabled = !model.busy,
                onClick = {
                    open = false
                    model.newStack()
                },
            )
        }
    }
    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text(stringResource(R.string.frames_remove_all_title)) },
            text = { Text(stringResource(R.string.frames_remove_all_text)) },
            confirmButton = {
                TextButton(onClick = {
                    confirmClear = false
                    model.clearList()
                }) { Text(stringResource(R.string.frames_remove_all_button), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirmClear = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }
    if (askNth) KeepEveryNthDialog(model) { askNth = false }
}

private val sortOrders = listOf(
    FrameOrder.NAME to R.string.frames_sort_name,
    FrameOrder.CAPTURE_TIME to R.string.frames_sort_capture_time,
)

/** Asks for N, 2 or more, then keeps every Nth included frame of the list. */
@Composable
private fun KeepEveryNthDialog(model: AppModel, close: () -> Unit) {
    var typed by rememberSaveable(stateSaver = TextFieldValue.Saver) { mutableStateOf(TextFieldValue("2", TextRange(0, 1))) }
    val focus = remember { FocusRequester() }
    val n = typed.text.toUIntOrNull()?.takeIf { it >= 2u }
    val keep = {
        if (n != null) {
            close()
            model.choose(FrameChoice.EveryNth(n), emptyList())
        }
    }
    AlertDialog(
        onDismissRequest = close,
        title = { Text(stringResource(R.string.frames_keep_every_nth_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.frames_keep_every_nth_text))
                OutlinedTextField(
                    value = typed,
                    onValueChange = { typed = it },
                    modifier = Modifier.fillMaxWidth().focusRequester(focus),
                    label = { Text(stringResource(R.string.frames_keep_every_nth_n)) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { keep() }),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = keep, enabled = n != null) { Text(stringResource(R.string.frames_keep_every_nth_ok)) }
        },
        dismissButton = { TextButton(onClick = close) { Text(stringResource(R.string.cancel)) } },
    )
    LaunchedEffect(Unit) { focus.requestFocus() }
}

/** No frames yet: the ways in. */
@Composable
internal fun EmptyFrames(model: AppModel, pickers: FramePickers, scrollable: Boolean = false) {
    // Scrolled when shown standalone (landscape, large text); inside a LazyColumn, the list scrolls.
    Column(
        Modifier
            .fillMaxWidth()
            .then(if (scrollable) Modifier.verticalScroll(rememberScrollState()) else Modifier)
            .padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(stringResource(R.string.no_frames), style = MaterialTheme.typography.titleMedium)
        Text(
            stringResource(R.string.frames_empty_text),
            Modifier.padding(top = 8.dp, bottom = 20.dp).widthIn(max = 360.dp),
            textAlign = TextAlign.Center,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        AddButtons(model, pickers, enabled = !model.held)
    }
}

/** Frame number, thumbnail, file name and its state, and the eye that includes or excludes it; excluded frames dim. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun FrameRow(model: AppModel, number: Int, row: ListRow, onPick: () -> Unit = {}) {
    val state = model.frames.unavailable[row.file]
    val name = File(row.file).name
    val viewed = model.shownFrame == row.file
    var menu by remember { mutableStateOf(false) }
    val excluded = stringResource(R.string.sheet_excluded)
    val label = stringResource(R.string.frame_label, number, name)
    Box {
        Row(
            Modifier
                .fillMaxWidth()
                .background(if (viewed) MaterialTheme.colorScheme.primary.copy(alpha = 0.15f) else Color.Transparent)
                .combinedClickable(
                    onClick = {
                        onPick()
                        model.showFrame(row.file)
                    },
                    onLongClick = { if (!model.held) menu = true },
                )
                .padding(start = 8.dp, end = 4.dp, top = 6.dp, bottom = 6.dp)
                .semantics(mergeDescendants = false) {
                    contentDescription = label
                    if (!row.included) stateDescription = excluded
                },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                number.toString(),
                Modifier.widthIn(min = 28.dp),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.End,
            )
            FrameThumbnail(model, row.file, Modifier.padding(horizontal = 10.dp).alpha(if (row.included) 1f else 0.4f))
            Column(Modifier.weight(1f)) {
                Text(
                    name,
                    maxLines = 1,
                    overflow = TextOverflow.MiddleEllipsis,
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (row.included) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                )
                when (state) {
                    null -> Unit
                    FrameState.Missing -> StateLine(stringResource(R.string.frame_missing))
                    is FrameState.NotConnected -> StateLine(stringResource(R.string.frame_not_connected))
                }
            }
            IconButton(onClick = { model.toggleIncluded(row) }, enabled = !model.held) {
                Icon(
                    painterResource(if (row.included) R.drawable.ic_visibility else R.drawable.ic_visibility_off),
                    stringResource(if (row.included) R.string.frames_exclude else R.string.frames_include),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        FrameMenu(model, row, menu) { menu = false }
    }
}

/** A frame's commands: include or exclude it, only it, those before or after it, or remove it. */
@Composable
internal fun FrameMenu(model: AppModel, row: ListRow, open: Boolean, close: () -> Unit) {
    DropdownMenu(expanded = open, onDismissRequest = close) {
        DropdownMenuItem(
            text = { Text(stringResource(if (row.included) R.string.frames_exclude else R.string.frames_include)) },
            onClick = {
                close()
                model.toggleIncluded(row)
            },
        )
        for ((choice, label) in rowChoices) {
            DropdownMenuItem(
                text = { Text(stringResource(label)) },
                enabled = open && model.canChoose(choice, row.files),
                onClick = {
                    close()
                    model.choose(choice, row.files)
                },
            )
        }
        DropdownMenuItem(
            text = { Text(stringResource(R.string.frames_remove), color = MaterialTheme.colorScheme.error) },
            onClick = {
                close()
                model.remove(row.files)
            },
        )
    }
}

private val rowChoices = listOf(
    FrameChoice.Only to R.string.frames_include_only_this,
    FrameChoice.Before to R.string.frames_exclude_before_this,
    FrameChoice.After to R.string.frames_exclude_after_this,
)

@Composable
private fun StateLine(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = WarningColor)
}

/** The frame's thumbnail, or a placeholder until it loads. */
@Composable
internal fun FrameThumbnail(model: AppModel, file: String, modifier: Modifier, side: Dp = 36.dp) {
    // Read while its row is drawn.
    DisposableEffect(file) {
        model.frames.thumbnailAppeared(file)
        onDispose { model.frames.thumbnailDisappeared(file) }
    }
    val bitmap = model.frames.thumbnail(file)
    val shape = RoundedCornerShape(6.dp)
    if (bitmap != null) {
        Image(
            bitmap.asImageBitmap(),
            contentDescription = null,
            modifier = modifier.size(side).clip(shape),
            contentScale = ContentScale.Crop,
        )
    } else {
        Surface(modifier.size(side), shape = shape, color = MaterialTheme.colorScheme.surfaceVariant) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    painterResource(R.drawable.ic_image),
                    contentDescription = null,
                    Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/** Use RAW | Use JPEG, for the shots that have both. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PairsSwitch(model: AppModel) {
    val sources = listOf(Source.RAW to R.string.frames_use_raw, Source.STANDARD to R.string.frames_use_jpeg)
    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        sources.forEachIndexed { index, (source, label) ->
            SegmentedButton(
                selected = model.working.list.source == source,
                onClick = { model.setPairSource(source) },
                shape = SegmentedButtonDefaults.itemShape(index, sources.size),
                enabled = !model.held,
            ) {
                Text(stringResource(label))
            }
        }
    }
}

/** The last row while frames are read in. */
@Composable
internal fun ReadingRow() {
    Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
        CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
        Text(stringResource(R.string.frames_reading), Modifier.padding(start = 12.dp))
    }
}

/** Frames not where the list says, or whose folder Deptheos may no longer read, with Locate…. */
@Composable
internal fun MissingBanner(model: AppModel, count: Int, locate: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(painterResource(R.drawable.ic_warning), contentDescription = null, tint = WarningColor)
            Text(pluralStringResource(R.plurals.frames_missing, count, count), Modifier.padding(start = 8.dp))
        }
        model.frames.firstMissingFolder?.let { folder ->
            Text(
                pluralStringResource(R.plurals.frames_missing_folder, count, count, File(folder).name),
                Modifier.padding(top = 4.dp),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        OutlinedButton(onClick = locate, Modifier.padding(top = 8.dp), enabled = !model.held) {
            Text(stringResource(R.string.frames_locate))
        }
    }
}

/** What the engine's frame order check found, with Sort by Capture Time while the list is by name. */
@Composable
internal fun OrderBanner(model: AppModel, warning: OrderWarningInfo) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(painterResource(R.drawable.ic_warning), contentDescription = null, tint = WarningColor)
            // The engine's words.
            Text(warning.text, Modifier.padding(start = 8.dp), style = MaterialTheme.typography.bodyMedium)
        }
        if (warning.offersCaptureTime) {
            OutlinedButton(
                onClick = { model.sortFrames(FrameOrder.CAPTURE_TIME) },
                Modifier.padding(top = 8.dp),
                enabled = !model.held,
            ) {
                Text(stringResource(R.string.frames_sort_capture_time))
            }
        }
    }
}

/**
 * Frames just added: New Stack Instead when the stack had some, in case
 * they're another subject, and Split into N Stacks when they're a folder
 * of several.
 */
@Composable
internal fun AddedBanner(model: AppModel) {
    val added = model.frames.addedToExisting
    val offer = model.frames.splitting.offer
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
            // The engine's words.
            Column(Modifier.weight(1f)) {
                if (added != null) Text(added.text, style = MaterialTheme.typography.bodyMedium)
                if (offer != null) Text(offer.text, style = MaterialTheme.typography.bodyMedium)
            }
            IconButton(onClick = { model.frames.dropAdded() }) {
                Icon(painterResource(R.drawable.ic_close), stringResource(R.string.frames_dismiss))
            }
        }
        // Side by side where they fit.
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (added != null) {
                OutlinedButton(onClick = { model.moveAddedToNewStack() }, enabled = !model.held) {
                    Text(stringResource(R.string.frames_new_stack_instead))
                }
            }
            if (offer != null) {
                OutlinedButton(onClick = { model.takeSplitOffer() }, enabled = !model.busy) { Text(offer.button) }
            }
        }
    }
}
