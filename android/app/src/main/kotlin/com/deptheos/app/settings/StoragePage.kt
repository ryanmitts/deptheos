package com.deptheos.app.settings

import android.content.Context
import android.text.format.Formatter
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.deptheos.app.R
import com.deptheos.app.engine.AppLog
import com.deptheos.app.engine.Blocking
import com.deptheos.app.model.AppModel
import com.deptheos.app.model.deleteLibrary
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import uniffi.deptheos_ffi.Words

private val log = AppLog("files")

/** What the Library and the copies take, once measured. */
sealed interface Usage {
    data object Counting : Usage
    /** In bytes; the renders' only once every render is measured. */
    data class Counted(val copied: Long, val renders: Long?, val deleted: Long?) : Usage
}

/** The Imports folders no stack or render uses. */
sealed interface Unused {
    data object Counting : Unused
    data class Counted(val folders: List<File>, val bytes: Long) : Unused
    data object Deleting : Unused
}

/** Whether Delete Library… can run now, and if not why; derived, never stored. */
sealed interface LibraryDeletable {
    /** The engine hasn't started: what the Library holds isn't known. */
    data object Unread : LibraryDeletable
    data object Empty : LibraryDeletable
    /** A stack or an open holds the app. */
    data object Busy : LibraryDeletable
    data class Ready(val stacks: Int, val renders: Int) : LibraryDeletable
}

/** Delete Library…'s question, in the engine's words. */
data class Question(val title: String, val message: String, val button: String)

sealed interface DeleteLibrary {
    data object Idle : DeleteLibrary
    data class Asking(val question: Question) : DeleteLibrary
    data object Deleting : DeleteLibrary
    data class Failed(val title: String, val why: String) : DeleteLibrary
}

/**
 * Settings ▸ Storage: what the copies and the Library take, the unused
 * copies with Delete, and Delete Library…, recounted whenever the history
 * changes.
 *
 * Lifecycle: three, each changed only by its own `set…`.
 * - `usage`: counting ──measured──▶ counted(copied, renders, deleted) ──the history changed──▶ counting
 * - `unused`: counting ──counted──▶ counted(folders, bytes) ──Delete──▶ deleting ──▶ counting
 * - `deleting`, Delete Library…:
 *
 *       idle ──Delete Library…──▶ asking(question)
 *       asking ──Cancel──▶ idle
 *       asking ──Delete Library──▶ deleting ──all gone──▶ idle
 *       deleting ──part stayed──▶ failed(title, why) ──OK──▶ idle
 */
class StorageModel(private val context: Context, private val model: AppModel, private val words: Words) {
    private val usageState = mutableStateOf<Usage>(Usage.Counting)
    val usage: Usage get() = usageState.value
    private val unusedState = mutableStateOf<Unused>(Unused.Counting)
    val unused: Unused get() = unusedState.value
    private val deletingState = mutableStateOf<DeleteLibrary>(DeleteLibrary.Idle)
    val deleting: DeleteLibrary get() = deletingState.value

    fun size(bytes: Long): String = Formatter.formatShortFileSize(context, bytes)

    /** Measure everything again; canceled with the caller when the history changes once more. */
    suspend fun count() {
        setUsage(Usage.Counting)
        if (unused !is Unused.Deleting) setUnused(Unused.Counting)
        val copied = Blocking.run(urgent = false) { folderSize(model.files.imports) + folderSize(model.files.captures) }
        val sizes = model.ask { engine, request -> engine.renderSizes(request) }
        val renders = sizes?.let { measured ->
            model.history.renders.map { measured[it.id] ?: return@let null }.sumOf { it.toLong() }
        }
        val deleted = model.ask { engine, request -> engine.deleted(request) }?.sumOf { it.size.toLong() }
        setUsage(Usage.Counted(copied, renders, deleted))
        if (unused !is Unused.Deleting) {
            val found = unusedImports()
            setUnused(Unused.Counted(found.first, found.second))
        }
    }

    /**
     * The Imports and Captures folders the Library uses nothing of, with their size: in
     * use is the engine's `foldersInUse` and the working version's frames.
     * None when the engine can't say: a wrong delete makes frames
     * unreadable. Copies under ten minutes old are left: one may be on its
     * way into the list.
     */
    private suspend fun unusedImports(): Pair<List<File>, Long> {
        val inUse = model.ask { engine, request -> engine.foldersInUse(request) }
        if (inUse == null) {
            log.info { "unused copies: not counted, the Library's use of them isn't known" }
            return emptyList<File>() to 0L
        }
        val onScreen = model.rows.flatMap { it.files }.mapNotNull { File(it).parent }
        val roots = listOf(model.files.imports, model.files.captures)
        return Blocking.run(urgent = false) {
            val used = (inUse + onScreen).map { File(it).canonicalPath }.toSet()
            val recent = System.currentTimeMillis() - 10 * 60 * 1000
            val folders = roots.flatMap { it.listFiles().orEmpty().asList() }.filter { folder ->
                if (!folder.isDirectory || folder.name.startsWith(".")) return@filter false
                val path = folder.canonicalPath
                val made = try {
                    Files.readAttributes(folder.toPath(), BasicFileAttributes::class.java).creationTime().toMillis()
                } catch (e: java.io.IOException) {
                    System.currentTimeMillis()
                }
                val isUsed = used.any { it == path || it.startsWith("$path/") || path.startsWith("$it/") }
                made < recent && !isUsed
            }
            folders to folders.sumOf { folderSize(it) }
        }
    }

    /** Counted again first; through the background lane, since a large copy takes a while. */
    fun deleteUnused(scope: CoroutineScope) {
        if (unused !is Unused.Counted || model.busy) return
        setUnused(Unused.Deleting)
        scope.launch {
            val folders = unusedImports().first
            val deleted = if (model.busy) 0 else Blocking.run(urgent = false) { folders.count { it.deleteRecursively() } }
            log.info { "deleted $deleted unused import folders" }
            setUnused(Unused.Counting)
            count()
        }
    }

    val deletable: LibraryDeletable
        get() = when {
            model.engine == null -> LibraryDeletable.Unread
            model.history.renders.isEmpty() && model.history.failures.isEmpty() && model.history.unstacked.isEmpty() -> LibraryDeletable.Empty
            model.busy -> LibraryDeletable.Busy
            else -> {
                val stacks = (model.history.renders.map { it.stack } + model.history.failures.map { it.stack } + model.history.unstacked.map { it.stack })
                LibraryDeletable.Ready(stacks.toSet().size, model.history.renders.size)
            }
        }

    /** With what the Library holds and frees: its renders once all are measured, and Recently Deleted, which goes too. */
    fun ask() {
        val ready = deletable as? LibraryDeletable.Ready ?: return
        if (deleting != DeleteLibrary.Idle) return
        val counted = usage as? Usage.Counted
        val frees = counted?.renders?.let { size(it + (counted.deleted ?: 0)) }
        val asked = words.deleteLibraryQuestion(ready.stacks.toUInt(), ready.renders.toUInt(), frees)
        setDeleting(DeleteLibrary.Asking(Question(asked.title, asked.message, asked.button)))
    }

    fun cancel() {
        if (deleting is DeleteLibrary.Asking || deleting is DeleteLibrary.Failed) setDeleting(DeleteLibrary.Idle)
    }

    /** The delete itself is never canceled (`AppModel.deleteLibrary`). */
    fun delete(scope: CoroutineScope) {
        if (deleting !is DeleteLibrary.Asking || deletable !is LibraryDeletable.Ready) return
        setDeleting(DeleteLibrary.Deleting)
        scope.launch {
            val failure = model.deleteLibrary()
            setDeleting(failure?.let { DeleteLibrary.Failed(words.libraryDeleteFailed(), it) } ?: DeleteLibrary.Idle)
        }
    }

    private fun setUsage(to: Usage) {
        if (usage::class != to::class) stateLog.debug { "storage usage: ${usage::class.simpleName} → ${to::class.simpleName}" }
        usageState.value = to
    }

    private fun setUnused(to: Unused) {
        if (unused::class != to::class) stateLog.debug { "unused copies: ${unused::class.simpleName} → ${to::class.simpleName}" }
        unusedState.value = to
    }

    private fun setDeleting(to: DeleteLibrary) {
        stateLog.debug { "delete library: ${deleting::class.simpleName} → ${to::class.simpleName}" }
        deletingState.value = to
    }

    companion object {
        /** Bytes of every file under `folder`. */
        fun folderSize(folder: File): Long = folder.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }
}

@Composable
internal fun StoragePage(model: AppModel, navigation: SettingsNavigation) {
    val words = model.words ?: return
    val context = LocalContext.current
    val storage = remember { StorageModel(context.applicationContext, model, words) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(model.history.renders, model.history.failures, model.history.unstacked) { storage.count() }
    val usage = storage.usage as? Usage.Counted
    // Still counting: a mark, not a word.
    val counting = "…"
    SettingsColumn {
        SectionHeader(stringResource(R.string.storage_frames))
        ValueRow(stringResource(R.string.storage_copied), usage?.let { storage.size(it.copied) } ?: counting)
        FoldersRow(model, navigation)
        SectionFooter(stringResource(R.string.storage_copied_footer))

        SectionHeader(stringResource(R.string.storage_library))
        ValueRow(stringResource(R.string.storage_renders), usage?.renders?.let { storage.size(it) } ?: counting)
        ValueRow(stringResource(R.string.storage_recently_deleted), usage?.deleted?.let { storage.size(it) } ?: counting)
        DeleteLibraryRow(storage, scope)
        SectionFooter(
            stringResource(
                when (storage.deletable) {
                    LibraryDeletable.Unread -> R.string.storage_library_unread
                    LibraryDeletable.Empty -> R.string.storage_library_empty
                    LibraryDeletable.Busy -> R.string.storage_library_busy
                    is LibraryDeletable.Ready -> R.string.storage_library_ready
                },
            ),
        )

        SectionHeader(stringResource(R.string.storage_unused))
        val unused = storage.unused
        ValueRow(
            stringResource(R.string.storage_unused),
            when (unused) {
                Unused.Counting, Unused.Deleting -> counting
                is Unused.Counted -> if (unused.folders.isEmpty()) {
                    stringResource(R.string.storage_none)
                } else {
                    pluralStringResource(R.plurals.storage_unused_value, unused.folders.size, unused.folders.size, storage.size(unused.bytes))
                }
            },
        )
        DeleteUnusedRow(storage, scope)
        SectionFooter(stringResource(R.string.storage_unused_footer))
    }
}

@Composable
private fun DeleteLibraryRow(storage: StorageModel, scope: CoroutineScope) {
    val deleting = storage.deleting
    val enabled = deleting == DeleteLibrary.Idle && storage.deletable is LibraryDeletable.Ready
    ListItem(
        headlineContent = {
            Text(
                stringResource(R.string.storage_delete_library),
                color = if (enabled) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
        trailingContent = if (deleting == DeleteLibrary.Deleting) {
            { CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp) }
        } else {
            null
        },
        modifier = Modifier.clickable(enabled = enabled) { storage.ask() },
    )
    when (deleting) {
        is DeleteLibrary.Asking -> AlertDialog(
            onDismissRequest = { storage.cancel() },
            title = { Text(deleting.question.title) },
            text = { Text(deleting.question.message) },
            confirmButton = {
                TextButton(onClick = { storage.delete(scope) }) {
                    Text(deleting.question.button, color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton(onClick = { storage.cancel() }) { Text(stringResource(R.string.settings_cancel)) } },
        )
        is DeleteLibrary.Failed -> AlertDialog(
            onDismissRequest = { storage.cancel() },
            title = { Text(deleting.title) },
            text = { Text(deleting.why) },
            confirmButton = { TextButton(onClick = { storage.cancel() }) { Text(stringResource(R.string.ok)) } },
        )
        DeleteLibrary.Idle, DeleteLibrary.Deleting -> Unit
    }
}

@Composable
private fun DeleteUnusedRow(storage: StorageModel, scope: CoroutineScope) {
    val confirming = remember { mutableStateOf(false) }
    val unused = storage.unused
    val enabled = unused is Unused.Counted && unused.folders.isNotEmpty()
    ListItem(
        headlineContent = {
            Text(
                stringResource(R.string.storage_delete_unused),
                color = if (enabled) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
        modifier = Modifier.clickable(enabled = enabled) { confirming.value = true },
    )
    if (confirming.value) {
        AlertDialog(
            onDismissRequest = { confirming.value = false },
            title = { Text(stringResource(R.string.storage_delete_unused_title)) },
            text = { Text(stringResource(R.string.storage_delete_unused_message)) },
            confirmButton = {
                TextButton(onClick = {
                    confirming.value = false
                    storage.deleteUnused(scope)
                }) { Text(stringResource(R.string.storage_delete), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { confirming.value = false }) { Text(stringResource(R.string.settings_cancel)) }
            },
        )
    }
}
