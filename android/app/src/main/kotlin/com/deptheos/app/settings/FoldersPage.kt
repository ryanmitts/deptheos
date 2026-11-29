package com.deptheos.app.settings

import android.net.Uri
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.deptheos.app.R
import com.deptheos.app.engine.Blocking
import com.deptheos.app.model.AppModel
import com.deptheos.app.model.Documents
import com.deptheos.app.model.FolderAccess
import com.deptheos.app.model.Mirror
import com.deptheos.app.model.Place
import com.deptheos.app.model.TreeBookmark
import com.deptheos.app.model.lease
import com.deptheos.app.model.releaseGrant
import com.deptheos.app.model.sizeText
import com.deptheos.app.ui.WarningColor
import java.io.File
import kotlinx.coroutines.launch
import uniffi.deptheos_ffi.Reach
import uniffi.deptheos_ffi.isFrame

/**
 * A folder outside Deptheos read in place (ADR-145): a Library root with
 * its grant, or a grant no stack uses yet, with what it is on, whether it
 * can be read, how many stacks use it, and its frames' size when it can
 * be listed.
 */
data class KeptFolder(
    /** The grant, while Deptheos holds one. */
    val tree: Uri?,
    val name: String,
    val place: Place?,
    val reach: Reach,
    val stacks: Int,
    val bytes: Long?,
)

/**
 * Settings ▸ Storage ▸ Folders.
 *
 * Lifecycle: reading (with the last list) or listed. Changed only by
 * `read`, after a Forget too.
 *
 *     reading(last) ──read──▶ listed(folders)
 *     listed ──Forget, done──▶ reading(last) ──read──▶ listed
 */
sealed interface Folders {
    data class Reading(val last: List<KeptFolder>) : Folders
    data class Listed(val folders: List<KeptFolder>) : Folders

    val shown: List<KeptFolder>
        get() = when (this) {
            is Reading -> last
            is Listed -> folders
        }
}

class FoldersModel(private val model: AppModel) {
    private val state = mutableStateOf<Folders>(Folders.Reading(emptyList()))
    val folders: Folders get() = state.value

    /** The engine's folders, read with their mirrors open so reach can be told, then the grants no stack uses. */
    suspend fun read() {
        set(Folders.Reading(folders.shown))
        val roots = model.ask { engine, request -> engine.readFolderRoots(request) }
        val lease = roots?.let { model.lease(it) }
        val read = try {
            model.ask { engine, request -> engine.readFolders(request) }
        } finally {
            lease?.close()
        }
        val engineTrees = read.orEmpty().mapNotNull { it.root.bookmark?.let(TreeBookmark::uri) }
        val context = model.context
        val access = model.frames.access
        val listed = Blocking.run(urgent = false) {
            val granted = Documents.grantedTrees(context)
            val kept = read.orEmpty().map { folder ->
                val tree = folder.root.bookmark?.let(TreeBookmark::uri)?.takeIf { it in granted }
                KeptFolder(
                    tree = tree,
                    name = File(folder.root.folder).name,
                    place = Place.of(context, folder.root.bookmark),
                    reach = folder.reach,
                    stacks = folder.stacks.toInt(),
                    bytes = tree?.let { bytes(it) },
                )
            }
            val unused = granted.filter { it !in engineTrees }.map { tree ->
                KeptFolder(
                    tree = tree,
                    name = Documents.describe(context, Documents.treeDocument(tree))?.first ?: Documents.folderName(tree),
                    place = Place.of(context, TreeBookmark.of(tree)),
                    reach = Reach.THERE,
                    stacks = 0,
                    bytes = bytes(tree),
                )
            }
            (kept + unused).sortedBy { it.name.lowercase() }
        }
        // A card not mounted is not connected, not missing.
        set(
            Folders.Listed(
                listed.map { folder ->
                    val why = (folder.tree?.let { access.access(it) } as? FolderAccess.Access.Unreachable)?.why
                    if (why == Mirror.Why.NOT_MOUNTED) folder.copy(reach = Reach.NOT_CONNECTED) else folder
                },
            ),
        )
    }

    /**
     * Forget Folder: Deptheos's grant is given back and the folder's mirror
     * closes; the stacks using its frames show them missing until it is
     * added again. The root stays in the Library (ADR-145).
     */
    suspend fun forget(folder: KeptFolder) {
        val tree = folder.tree ?: return
        model.releaseGrant(tree)
        model.frames.access.forget(tree)
        model.frames.checkFiles()
        read()
    }

    /** The folder's frames' bytes, as its provider says; `null` when it can't be listed. Blocking. */
    private fun bytes(tree: Uri): Long? = try {
        Documents.children(model.context, tree).filter { !it.isFolder && isFrame(it.name) }.sumOf { it.bytes }
    } catch (e: Exception) {
        null
    }

    private fun set(to: Folders) {
        val name = { f: Folders -> if (f is Folders.Listed) "listed ${f.folders.size}" else "reading" }
        stateLog.debug { "folders: ${name(folders)} → ${name(to)}" }
        state.value = to
    }
}

/** Settings ▸ Storage: the row that opens Folders, with how many Deptheos holds a grant to. */
@Composable
internal fun FoldersRow(model: AppModel, navigation: SettingsNavigation) {
    var count by remember { mutableStateOf<Int?>(null) }
    LaunchedEffect(Unit) { count = Blocking.run(urgent = false) { Documents.grantedTrees(model.context).size } }
    ListItem(
        modifier = Modifier.clickable { navigation.push(SettingsPage.FOLDERS) },
        trailingContent = { Text(count?.toString() ?: "…", style = MaterialTheme.typography.bodyMedium) },
    ) {
        Text(stringResource(R.string.settings_folders))
    }
}

@Composable
internal fun FoldersPage(model: AppModel) {
    val folders = remember { FoldersModel(model) }
    val scope = rememberCoroutineScope()
    var forgetting by remember { mutableStateOf<KeptFolder?>(null) }
    LaunchedEffect(Unit) { folders.read() }
    val shown = folders.folders.shown
    if (shown.isEmpty()) {
        Box(Modifier.fillMaxSize().padding(32.dp), contentAlignment = Alignment.Center) {
            if (folders.folders is Folders.Listed) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(stringResource(R.string.folders_empty_title), style = MaterialTheme.typography.titleMedium)
                    Text(
                        stringResource(R.string.folders_empty_text),
                        Modifier.padding(top = 8.dp),
                        textAlign = TextAlign.Center,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                CircularProgressIndicator()
            }
        }
        return
    }
    SettingsColumn {
        for (folder in shown) FolderRow(model, folder) { forgetting = folder }
        SectionFooter(stringResource(R.string.folders_footer))
    }
    forgetting?.let { folder ->
        AlertDialog(
            onDismissRequest = { forgetting = null },
            title = { Text(stringResource(R.string.folders_forget_title, folder.name)) },
            text = { Text(stringResource(R.string.folders_forget_text)) },
            confirmButton = {
                TextButton(onClick = {
                    forgetting = null
                    scope.launch { folders.forget(folder) }
                }) { Text(stringResource(R.string.folders_forget_button), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { forgetting = null }) { Text(stringResource(R.string.settings_cancel)) } },
        )
    }
}

/** A folder: its name; where it is or that it can't be read, how many stacks use it, and its size. */
@Composable
private fun FolderRow(model: AppModel, folder: KeptFolder, forget: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    val away = folder.reach != Reach.THERE
    ListItem(
        supportingContent = { Text(line(model, folder), color = if (away) WarningColor else Color.Unspecified) },
        leadingContent = {
            Icon(
                painterResource(if (folder.place != null) R.drawable.ic_sd_card else R.drawable.ic_folder),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
        trailingContent = if (folder.tree != null) {
            {
                Box {
                    IconButton(onClick = { menu = true }, enabled = !model.busy && !model.adding.isActive) {
                        Icon(painterResource(R.drawable.ic_more), stringResource(R.string.folders_actions))
                    }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.folders_forget), color = MaterialTheme.colorScheme.error) },
                            onClick = {
                                menu = false
                                forget()
                            },
                        )
                    }
                }
            }
        } else {
            null
        },
    ) {
        Text(folder.name)
    }
}

/** "On SanDisk SD card · 3 stacks · 4.2 GB", "Drive Not Connected · 3 stacks", or "Missing · 3 stacks". */
@Composable
private fun line(model: AppModel, folder: KeptFolder): String {
    val parts = mutableListOf<String>()
    when (folder.reach) {
        Reach.NOT_CONNECTED -> parts += folder.place?.name?.let { stringResource(R.string.place_not_connected, it) }
            ?: stringResource(R.string.place_not_connected_drive)
        Reach.MISSING -> parts += stringResource(R.string.folders_missing)
        Reach.THERE -> folder.place?.let { place ->
            parts += place.name?.let { stringResource(R.string.place_on, it) } ?: stringResource(R.string.place_on_drive)
        }
    }
    parts += if (folder.stacks > 0) {
        pluralStringResource(R.plurals.folders_stacks, folder.stacks, folder.stacks)
    } else {
        stringResource(R.string.folders_no_stacks)
    }
    if (folder.reach == Reach.THERE) folder.bytes?.let { parts += model.sizeText(it) }
    return parts.joinToString(" · ")
}
