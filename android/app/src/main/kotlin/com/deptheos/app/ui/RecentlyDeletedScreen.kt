package com.deptheos.app.ui

import android.graphics.Bitmap
import android.text.format.Formatter
import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.deptheos.app.R
import com.deptheos.app.engine.Blocking
import com.deptheos.app.engine.ask
import com.deptheos.app.engine.toBitmap
import com.deptheos.app.model.AppModel
import com.deptheos.app.model.DeletedList
import com.deptheos.app.model.Screen
import com.deptheos.app.model.askEmptyDeleted
import com.deptheos.app.model.emptyDeleted
import com.deptheos.app.model.named
import com.deptheos.app.model.restoreFromList
import kotlinx.coroutines.CancellationException
import uniffi.deptheos_ffi.DeletedInfo
import uniffi.deptheos_ffi.Request

/**
 * Recently Deleted (ADR-140), from the Library: what each delete took,
 * newest first, kept 30 days, with thumbnail, name, days left and size.
 * Restore puts one back whole; a long press or Select picks several;
 * Empty Recently Deleted… asks, then deletes everything for good. The
 * rows are `HistoryModel.deleted`, read again each time the list opens.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RecentlyDeletedScreen(model: AppModel) {
    val library = model.library
    val state = library.deletedList
    val items = model.history.deleted
    val context = LocalContext.current
    val size = Formatter.formatShortFileSize(context, model.history.deletedBytes.toLong())
    val words = model.words ?: return
    val leave = {
        if (library.deletedList is DeletedList.Selecting) library.setDeletedList(DeletedList.Browsing)
        model.setScreen(Screen.Library)
    }
    var backProgress by remember { mutableFloatStateOf(0f) }
    PredictiveBackHandler { progress ->
        try {
            progress.collect { backProgress = it.progress }
            backProgress = 0f
            if (state is DeletedList.Selecting) library.setDeletedList(DeletedList.Browsing) else leave()
        } catch (e: CancellationException) {
            backProgress = 0f
            throw e
        }
    }
    // Days left move on, and the engine removes what passed 30 days as it opens.
    LaunchedEffect(Unit) { model.history.refreshDeleted() }
    // The selected leave with their rows; none left ends selecting.
    LaunchedEffect(items.map { it.id }) {
        val now = library.deletedList as? DeletedList.Selecting ?: return@LaunchedEffect
        val ids = items.map { it.id }.toSet()
        library.setDeletedList(if (ids.isEmpty()) DeletedList.Browsing else DeletedList.Selecting(now.ids intersect ids))
    }
    Scaffold(
        modifier = Modifier.graphicsLayer { translationX = backProgress * this.size.width * 0.14f },
        contentWindowInsets = ScreenInsets,
        topBar = {
            TopAppBar(
                windowInsets = TopBarInsets,
                title = { Text(stringResource(R.string.recently_deleted)) },
                navigationIcon = {
                    IconButton(onClick = leave) {
                        Icon(painterResource(R.drawable.ic_arrow_back), stringResource(R.string.back_to_library))
                    }
                },
                actions = {
                    if (items.isNotEmpty()) {
                        if (state is DeletedList.Selecting) {
                            TextButton(onClick = { library.setDeletedList(DeletedList.Browsing) }) {
                                Text(stringResource(R.string.deleted_done))
                            }
                        } else {
                            TextButton(
                                onClick = { library.setDeletedList(DeletedList.Selecting(emptySet())) },
                                enabled = state.idle && !model.libraryHeld,
                            ) {
                                Text(stringResource(R.string.deleted_select))
                            }
                        }
                    }
                },
            )
        },
        bottomBar = {
            if (state is DeletedList.Selecting) {
                Surface(tonalElevation = 3.dp) {
                    Box(Modifier.fillMaxWidth().navigationBarsPadding().padding(16.dp), contentAlignment = Alignment.Center) {
                        Button(
                            onClick = { model.restoreFromList(state.ids) },
                            enabled = state.ids.isNotEmpty() && !model.libraryHeld,
                        ) {
                            Icon(painterResource(R.drawable.ic_restore), contentDescription = null)
                            Text(
                                pluralStringResource(R.plurals.deleted_restore_items, state.ids.size, state.ids.size),
                                Modifier.padding(start = 8.dp),
                            )
                        }
                    }
                }
            }
        },
    ) { padding ->
        // The engine's words: "4 items · 1.2 GB", or that nothing was deleted lately.
        val summary = words.deletedSummary(items.size.toUInt(), size)
        if (items.isEmpty()) {
            Column(
                Modifier.fillMaxSize().padding(padding).padding(32.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Icon(painterResource(R.drawable.ic_delete), contentDescription = null, Modifier.size(48.dp))
                Text(
                    stringResource(R.string.recently_deleted),
                    Modifier.padding(top = 12.dp),
                    style = MaterialTheme.typography.titleLarge,
                )
                Text(summary, Modifier.padding(top = 8.dp), textAlign = TextAlign.Center, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            return@Scaffold
        }
        LazyColumn(Modifier.fillMaxSize().padding(padding)) {
            item(key = "summary") {
                Text(
                    summary,
                    Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            items(items, key = { it.id }) { item -> DeletedRow(model, item, state) }
            item(key = "footer") {
                Text(
                    // The engine's words, with how long it keeps what is deleted.
                    words.deletedFooter(),
                    Modifier.padding(16.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            item(key = "empty") {
                Row(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedButton(
                        onClick = { model.askEmptyDeleted(size) },
                        enabled = state.idle && state !is DeletedList.Selecting && !model.libraryHeld,
                    ) {
                        Text(stringResource(R.string.deleted_empty), color = MaterialTheme.colorScheme.error)
                    }
                    if (state == DeletedList.Emptying) CircularProgressIndicator(Modifier.padding(start = 16.dp).size(24.dp))
                }
            }
        }
    }
    when (state) {
        is DeletedList.Asking -> AlertDialog(
            onDismissRequest = { library.setDeletedList(DeletedList.Browsing) },
            title = { Text(state.question.title) },
            text = { Text(state.question.message) },
            confirmButton = {
                TextButton(onClick = { model.emptyDeleted() }) {
                    Text(state.question.button, color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { library.setDeletedList(DeletedList.Browsing) }) { Text(stringResource(R.string.cancel)) }
            },
        )
        is DeletedList.Failed -> AlertDialog(
            onDismissRequest = { library.setDeletedList(DeletedList.Browsing) },
            title = state.message.title?.let { { Text(it) } },
            text = { Text(state.message.text) },
            confirmButton = {
                TextButton(onClick = { library.setDeletedList(DeletedList.Browsing) }) { Text(stringResource(R.string.ok)) }
            },
        )
        else -> Unit
    }
}

/** Its thumbnail, "Bee #2", "29 days left · 120 MB", and Restore. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun DeletedRow(model: AppModel, item: DeletedInfo, state: DeletedList) {
    val words = model.words ?: return
    val library = model.library
    val context = LocalContext.current
    val selecting = state as? DeletedList.Selecting
    val restoring = (state as? DeletedList.Restoring)?.ids?.contains(item.id) == true
    val enabled = state.idle && !model.libraryHeld
    val restoreLabel = stringResource(R.string.deleted_restore)
    // Its newest render's, read while in view; scrolled away the read is canceled.
    var thumbnail by remember(item.id) { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(item.id) {
        if (item.renders.isEmpty()) return@LaunchedEffect
        val engine = model.engine ?: return@LaunchedEffect
        thumbnail = try {
            val image = Request().ask { engine.deletedThumbnail(it, item.id) }
            Blocking.run(urgent = false) { image.toBitmap() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            // Shown without one: an engine error or a bitmap that couldn't be made.
            null
        }
    }
    Row(
        Modifier
            .fillMaxWidth()
            .combinedClickable(
                enabled = enabled,
                onClick = { if (selecting != null) toggle(model, selecting, item.id) },
                onLongClick = { if (selecting == null) library.setDeletedList(DeletedList.Selecting(setOf(item.id))) },
            )
            .semantics(mergeDescendants = true) {
                if (selecting == null) customActions = listOf(CustomAccessibilityAction(restoreLabel) { model.restoreFromList(listOf(item.id)); true })
            }
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (selecting != null) {
            // The row toggles it, so TalkBack has one target.
            Checkbox(checked = item.id in selecting.ids, onCheckedChange = null)
        }
        Box(
            Modifier
                .size(width = 72.dp, height = 54.dp)
                .clip(RoundedCornerShape(6.dp))
                .background(MaterialTheme.colorScheme.surfaceContainerHighest),
            contentAlignment = Alignment.Center,
        ) {
            val shown = thumbnail
            if (shown != null) {
                Image(shown.asImageBitmap(), contentDescription = null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            } else {
                Icon(
                    painterResource(if (item.renders.isEmpty()) R.drawable.ic_error_outline else R.drawable.ic_photo_library),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
            // The engine's words: "Bee #2", "3 renders of Bee".
            Text(words.deletedTitle(item), style = MaterialTheme.typography.bodyLarge, maxLines = 2)
            // The engine's "29 days left", then the size.
            Text(
                listOf(words.deletedDaysLeft(item), Formatter.formatShortFileSize(context, item.size.toLong())).joinToString(SEPARATOR),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        when {
            restoring -> CircularProgressIndicator(Modifier.size(24.dp))
            selecting == null -> TextButton(onClick = { model.restoreFromList(listOf(item.id)) }, enabled = enabled) {
                Text(restoreLabel)
            }
        }
    }
}

private fun toggle(model: AppModel, selecting: DeletedList.Selecting, id: String) {
    val ids = if (id in selecting.ids) selecting.ids - id else selecting.ids + id
    model.library.setDeletedList(DeletedList.Selecting(ids))
}
