package com.deptheos.app.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.deptheos.app.R
import com.deptheos.app.model.Adding
import com.deptheos.app.model.AppModel
import com.deptheos.app.model.canTakeBurst
import com.deptheos.app.model.openCamera
import com.deptheos.app.model.Documents
import com.deptheos.app.model.FetchProgress
import com.deptheos.app.model.Picked
import com.deptheos.app.model.PickedInto
import com.deptheos.app.model.PickPlan
import com.deptheos.app.model.PlanItem
import com.deptheos.app.model.acknowledgeAddFailure
import com.deptheos.app.model.addPhotos
import com.deptheos.app.model.addPicked
import com.deptheos.app.model.cancelAdding
import com.deptheos.app.model.confirmAdding
import com.deptheos.app.model.setCopyFolders
import com.deptheos.app.model.sizeText
import com.deptheos.app.model.useFolder
import com.deptheos.app.ui.kit.KitPill

/**
 * The three ways frames come in, each the system's own picker: the Photo
 * Picker (copied into Imports), the file picker for single frames
 * (copied unless a folder Deptheos reads holds them) and the folder
 * picker (read where it is, ADR-173). Registered where they stay composed
 * while their picker is up: the workspace and the empty Library.
 */
class FramePickers(val photos: () -> Unit, val files: () -> Unit, val folder: () -> Unit)

/** The file picker's types: images, and camera RAW a provider doesn't type. */
private val FRAME_TYPES = arrayOf("image/*", "application/octet-stream")

@Composable
fun rememberFramePickers(model: AppModel, into: PickedInto): FramePickers {
    val photos = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia()) { picked ->
        model.addPhotos(picked, into)
    }
    val files = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { picked ->
        model.addPicked(picked.map { Picked(it, isFolder = false) }, into)
    }
    val folder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { picked ->
        picked?.let { model.addPicked(listOf(Picked(it, isFolder = true)), into) }
    }
    return remember(photos, files, folder) {
        FramePickers(
            photos = { photos.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
            files = { files.launch(FRAME_TYPES) },
            folder = { folder.launch(null) },
        )
    }
}

/**
 * Add's menu: Add from Photos…, Add from Files…, Add Folder…, Take Burst.
 * The Frames list's + button, or with `pill` the Stack panel's Add.
 */
@Composable
fun AddMenu(model: AppModel, pickers: FramePickers, pill: Boolean = false) {
    var open by remember { mutableStateOf(false) }
    val enabled = !model.held && !model.adding.isActive
    Box {
        if (pill) {
            KitPill(stringResource(R.string.add_menu), onClick = { open = true }, icon = R.drawable.ic_add, enabled = enabled)
        } else {
            IconButton(onClick = { open = true }, enabled = enabled) {
                Icon(painterResource(R.drawable.ic_add), stringResource(R.string.add_menu))
            }
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            AddItem(R.string.add_from_photos, R.drawable.ic_photo_library) {
                open = false
                pickers.photos()
            }
            AddItem(R.string.add_from_files, R.drawable.ic_file) {
                open = false
                pickers.files()
            }
            AddItem(R.string.add_folder, R.drawable.ic_folder) {
                open = false
                pickers.folder()
            }
            if (model.canTakeBurst) {
                AddItem(R.string.camera_take_burst, R.drawable.ic_camera, enabled = model.engine != null) {
                    open = false
                    model.openCamera()
                }
            }
        }
    }
}

@Composable
private fun AddItem(label: Int, icon: Int, enabled: Boolean = true, onClick: () -> Unit) {
    DropdownMenuItem(
        text = { Text(stringResource(label)) },
        enabled = enabled,
        leadingIcon = { Icon(painterResource(icon), contentDescription = null) },
        onClick = onClick,
    )
}

/** The three pickers and Take Burst as buttons: the empty Frames list's and the empty Library's. */
@Composable
fun AddButtons(model: AppModel, pickers: FramePickers, enabled: Boolean) {
    val on = enabled && !model.adding.isActive
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        AddButton(R.string.add_from_photos, R.drawable.ic_photo_library, on, pickers.photos)
        AddButton(R.string.add_from_files, R.drawable.ic_file, on, pickers.files)
        AddButton(R.string.add_folder, R.drawable.ic_folder, on, pickers.folder)
        if (model.canTakeBurst) AddButton(R.string.camera_take_burst, R.drawable.ic_camera, on && model.engine != null) { model.openCamera() }
    }
}

@Composable
private fun AddButton(label: Int, icon: Int, enabled: Boolean, onClick: () -> Unit) {
    OutlinedButton(onClick = onClick, enabled = enabled) {
        Icon(painterResource(icon), contentDescription = null, Modifier.size(18.dp))
        Text(stringResource(label), Modifier.padding(start = 8.dp))
    }
}

/**
 * The Add Frames page, in the sources sheet in place of the frames while
 * `AppModel.adding` asks, copies or failed: what was picked, copied in or
 * used where it is, then the copy's progress, with Cancel and Add; a
 * failure is said here until OK.
 */
@Composable
fun AddFramesPage(model: AppModel) {
    val adding = model.adding
    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (adding is Adding.Failed) {
                Box(Modifier.weight(1f))
            } else {
                TextButton(onClick = { model.cancelAdding() }) { Text(stringResource(R.string.cancel)) }
                Box(Modifier.weight(1f))
            }
            Text(stringResource(R.string.add_frames_title), style = MaterialTheme.typography.titleMedium)
            Box(Modifier.weight(1f))
            when (adding) {
                is Adding.Asking -> Button(onClick = { model.confirmAdding() }, enabled = !adding.plan.short) {
                    Text(stringResource(R.string.add_add))
                }
                is Adding.Failed -> TextButton(onClick = { model.acknowledgeAddFailure() }) { Text(stringResource(R.string.ok)) }
                else -> Box(Modifier.size(64.dp, 40.dp))
            }
        }
        HorizontalDivider()
        when (adding) {
            is Adding.Asking -> Asking(model, adding.plan)
            is Adding.Fetching -> Fetching(adding.progress)
            is Adding.Failed -> Failed(adding.text)
            Adding.None, Adding.Planning, is Adding.Reading ->
                Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        }
    }
}

@Composable
private fun Asking(model: AppModel, plan: PickPlan) {
    // The page's own alert after Use Them Where They Are…; the plan stays as it was.
    var folderProblem by remember { mutableStateOf<String?>(null) }
    val theirFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { picked ->
        picked?.let { tree -> model.launch { folderProblem = model.useFolder(tree) } }
    }
    val clear = ListItemDefaults.colors(containerColor = Color.Transparent)
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
        if (plan.folders.isNotEmpty()) {
            for (folder in plan.folders) {
                ListItem(
                    supportingContent = { Text(folderLine(model, folder)) },
                    leadingContent = { Icon(painterResource(R.drawable.ic_folder), contentDescription = null) },
                    colors = clear,
                ) {
                    Text(folder.name)
                }
            }
            if (plan.choosable.isNotEmpty()) {
                ListItem(
                    trailingContent = { Switch(checked = plan.copyFolders, onCheckedChange = null) },
                    modifier = Modifier.clickable(role = Role.Switch) { model.setCopyFolders(!plan.copyFolders) },
                    colors = clear,
                ) {
                    Text(stringResource(R.string.add_copy_into))
                }
            }
            Footer(folderFooter(model, plan))
        }
        if (plan.loose.isNotEmpty()) {
            val count = plan.loose.size
            val bytes = plan.loose.sumOf { it.bytes }
            Text(
                if (bytes > 0) {
                    pluralStringResource(R.plurals.add_loose_line_size, count, count, model.sizeText(bytes))
                } else {
                    pluralStringResource(R.plurals.add_loose_line, count, count)
                },
                Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            )
            val folder = plan.looseFolder
            if (folder != null) {
                OutlinedButton(onClick = { theirFolder.launch(folder) }, Modifier.padding(horizontal = 16.dp)) {
                    Text(stringResource(R.string.add_use_where_they_are))
                }
                Footer(stringResource(R.string.add_loose_footer_folder, Documents.folderName(folder)))
            } else {
                Footer(stringResource(R.string.add_loose_footer))
            }
        }
        if (plan.covered.isNotEmpty()) {
            Text(
                pluralStringResource(R.plurals.add_covered, plan.covered.size, plan.covered.size),
                Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            )
        }
        if (plan.short) {
            Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(painterResource(R.drawable.ic_warning), contentDescription = null, tint = MaterialTheme.colorScheme.error)
                Text(
                    stringResource(R.string.add_short, model.sizeText(plan.copyBytes), model.sizeText(plan.free ?: 0)),
                    Modifier.padding(start = 12.dp),
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
    folderProblem?.let { problem ->
        AlertDialog(
            onDismissRequest = { folderProblem = null },
            text = { Text(problem) },
            confirmButton = { TextButton(onClick = { folderProblem = null }) { Text(stringResource(R.string.ok)) } },
        )
    }
}

@Composable
private fun Footer(text: String) {
    Text(
        text,
        Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/** "214 frames · 14.2 GB · on SanDisk SD card". */
@Composable
private fun folderLine(model: AppModel, folder: PlanItem): String {
    val parts = mutableListOf(pluralStringResource(R.plurals.frames_count, folder.images.size, folder.images.size))
    if (folder.bytes > 0) parts += model.sizeText(folder.bytes)
    folder.source.place?.let { place ->
        parts += place.name?.let { stringResource(R.string.add_on_place, it) } ?: stringResource(R.string.add_on_drive)
    }
    return parts.joinToString(" · ")
}

@Composable
private fun folderFooter(model: AppModel, plan: PickPlan): String {
    // Copied: switched on, or from a provider that can't be read in place.
    if (plan.inPlace.isEmpty()) {
        val bytes = plan.folders.sumOf { it.bytes }
        return if (bytes > 0) stringResource(R.string.add_footer_copied_size, model.sizeText(bytes)) else stringResource(R.string.add_footer_copied)
    }
    val place = plan.place ?: return stringResource(R.string.add_footer_in_place)
    return place.name?.let { stringResource(R.string.add_footer_in_place_named, it) } ?: stringResource(R.string.add_footer_in_place_drive)
}

@Composable
private fun Fetching(progress: FetchProgress) {
    Column(Modifier.fillMaxWidth().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        LinearProgressIndicator(progress = { progress.fraction }, modifier = Modifier.fillMaxWidth())
        Text(
            stringResource(R.string.add_copying, progress.current, progress.total),
            Modifier.padding(top = 12.dp),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** Until OK. */
@Composable
private fun Failed(text: String) {
    Column(Modifier.fillMaxWidth().padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Icon(painterResource(R.drawable.ic_warning), contentDescription = null, Modifier.size(40.dp))
        Text(
            stringResource(R.string.add_failed_title),
            Modifier.padding(top = 12.dp),
            style = MaterialTheme.typography.titleMedium,
        )
        Text(text, Modifier.padding(top = 8.dp), textAlign = TextAlign.Center, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
