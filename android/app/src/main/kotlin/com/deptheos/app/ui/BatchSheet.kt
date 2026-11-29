package com.deptheos.app.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.deptheos.app.R
import com.deptheos.app.model.AppModel
import com.deptheos.app.model.BatchSheetModel
import com.deptheos.app.settings.SectionFooter
import com.deptheos.app.settings.SectionHeader
import com.deptheos.app.settings.SwitchRow
import java.io.File
import uniffi.deptheos_ffi.Split

/**
 * New Batch: folders from Add Folder… and Add Subfolders of… (optionally
 * deeper) and the list; one stack per folder or each auto sorted. The
 * engine's summary of what it will make, then Start. Every stack uses
 * the working version's settings. Its state is the model's
 * (`BatchSheetModel`), so it outlasts the activity.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BatchSheet(model: AppModel, sheet: BatchSheetModel) {
    val folder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { picked ->
        picked?.let { sheet.addFolder(it) }
    }
    val parent = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { picked ->
        picked?.let { sheet.addParent(it) }
    }
    ModalBottomSheet(onDismissRequest = { sheet.close() }, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        ErrorAlert(model)
        Row(Modifier.fillMaxWidth().padding(start = 4.dp, end = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { sheet.close() }) {
                Icon(painterResource(R.drawable.ic_close), stringResource(R.string.batch_cancel))
            }
            Text(stringResource(R.string.batch_title), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
            Button(onClick = { sheet.start() }, enabled = sheet.canStart) {
                Text(stringResource(R.string.batch_start))
            }
        }
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom = 16.dp)) {
            Folders(sheet, pickFolder = { folder.launch(null) }, pickParent = { parent.launch(null) })
            HowToSplit(sheet)
            Summary(model, sheet)
        }
    }
}

@Composable
private fun Folders(sheet: BatchSheetModel, pickFolder: () -> Unit, pickParent: () -> Unit) {
    val now = sheet.now
    val bringing = sheet.bringing
    SectionHeader(stringResource(R.string.batch_folders))
    for (entry in now.entries) {
        ListItem(
            headlineContent = { Text(File(entry.folder).name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
            supportingContent = entry.parent?.let { { Text(stringResource(R.string.batch_in_parent, File(it).name)) } },
            leadingContent = { Icon(painterResource(R.drawable.ic_folder), contentDescription = null) },
            trailingContent = {
                IconButton(onClick = { sheet.remove(entry.folder) }) {
                    Icon(painterResource(R.drawable.ic_close), stringResource(R.string.batch_remove))
                }
            },
        )
    }
    when (bringing) {
        BatchSheetModel.Bringing.Idle -> {
            ActionRow(R.string.batch_add_folder, R.drawable.ic_folder, pickFolder)
            ActionRow(R.string.batch_add_subfolders, R.drawable.ic_layers, pickParent)
        }
        is BatchSheetModel.Bringing.Reading -> ListItem(
            headlineContent = { Text(stringResource(R.string.batch_reading_folder)) },
            leadingContent = { CircularProgressIndicator(Modifier.size(24.dp)) },
            trailingContent = { TextButton(onClick = { sheet.cancelBringing() }) { Text(stringResource(R.string.cancel)) } },
        )
        is BatchSheetModel.Bringing.Copying -> ListItem(
            headlineContent = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(stringResource(R.string.add_copying, bringing.progress.current, bringing.progress.total))
                    LinearProgressIndicator(progress = { bringing.progress.fraction }, modifier = Modifier.fillMaxWidth())
                }
            },
            trailingContent = { TextButton(onClick = { sheet.cancelBringing() }) { Text(stringResource(R.string.cancel)) } },
        )
    }
    if (now.parents.isNotEmpty()) {
        SwitchRow(stringResource(R.string.batch_deeper), null, now.deep) { sheet.setDeep(it) }
    }
    SwitchRow(
        stringResource(R.string.batch_use_list, sheet.listCount),
        null,
        sheet.useList && sheet.listUsable,
        enabled = sheet.listUsable,
    ) { sheet.setUseList(it) }
    SectionFooter(stringResource(R.string.batch_folders_footer))
    SectionFooter(stringResource(R.string.batch_copied_footer))
}

@Composable
private fun ActionRow(label: Int, icon: Int, onClick: () -> Unit) {
    ListItem(
        headlineContent = { Text(stringResource(label), color = MaterialTheme.colorScheme.primary) },
        leadingContent = { Icon(painterResource(icon), contentDescription = null, tint = MaterialTheme.colorScheme.primary) },
        modifier = Modifier.clickable(role = Role.Button, onClick = onClick),
    )
}

@Composable
private fun HowToSplit(sheet: BatchSheetModel) {
    SectionHeader(stringResource(R.string.batch_split))
    for ((split, label) in listOf(Split.PER_FOLDER to R.string.batch_per_folder, Split.AUTO_SORT to R.string.batch_auto_sort)) {
        val selected = sheet.split == split
        ListItem(
            headlineContent = { Text(stringResource(label)) },
            leadingContent = { RadioButton(selected = selected, onClick = null) },
            modifier = Modifier.selectable(selected, role = Role.RadioButton) { sheet.setSplit(split) },
        )
    }
    SectionFooter(stringResource(R.string.batch_split_footer))
}

/** The engine's summary of what the run makes, and the settings every stack uses. */
@Composable
private fun Summary(model: AppModel, sheet: BatchSheetModel) {
    val planning = sheet.planning
    val summary = when {
        sheet.now.entries.isEmpty() && !(sheet.useList && sheet.listUsable) -> stringResource(R.string.batch_add_prompt)
        planning is BatchSheetModel.Planning.Failed -> planning.why
        // The plan's summary is the engine's own sentence.
        else -> planning.shown?.summary ?: stringResource(R.string.batch_planning)
    }
    ListItem(
        headlineContent = { Text(summary) },
        supportingContent = { Text(settingsLine(model)) },
        trailingContent = if (planning is BatchSheetModel.Planning.Working) {
            { CircularProgressIndicator(Modifier.size(24.dp)) }
        } else {
            null
        },
        modifier = Modifier.padding(top = 12.dp),
    )
    SectionFooter(stringResource(R.string.batch_summary_footer))
}

/** "Pyramid · S4 · aligned · cropped": the method and its values as the engine words them, then alignment. */
@Composable
private fun settingsLine(model: AppModel): String {
    val words = model.words ?: return ""
    val settings = model.settings
    val parts = mutableListOf(words.algorithmSummary(settings.algorithm))
    parts += stringResource(if (settings.align) R.string.batch_aligned else R.string.batch_not_aligned)
    if (settings.align) parts += stringResource(if (settings.crop) R.string.batch_cropped else R.string.batch_uncropped)
    return parts.joinToString(SEPARATOR)
}
