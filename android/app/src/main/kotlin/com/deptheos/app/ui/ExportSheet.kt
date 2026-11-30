package com.deptheos.app.ui

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.DrawableRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import com.deptheos.app.R
import com.deptheos.app.model.AppModel
import com.deptheos.app.model.E2E
import com.deptheos.app.model.ExportDestination
import com.deptheos.app.model.ExportModel
import com.deptheos.app.model.ExportSheetModel
import com.deptheos.app.model.Screen
import com.deptheos.app.settings.ChoiceRow
import com.deptheos.app.settings.SectionFooter
import com.deptheos.app.settings.SwitchRow
import com.deptheos.app.settings.shareIntent
import java.text.NumberFormat
import kotlin.math.roundToInt
import uniffi.deptheos_ffi.ExportFormat
import uniffi.deptheos_ffi.Preference
import uniffi.deptheos_ffi.Words
import uniffi.deptheos_ffi.exportFormatLabel
import uniffi.deptheos_ffi.preferenceRange

/**
 * Export a render (Stacking's, or one from the Library): the format and
 * its options, then where the file goes: Photos, Share or Files. The
 * engine writes the file once a destination is chosen; the sheet's state
 * is the model's (`ExportSheetModel`), so it outlasts the activity.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ExportSheet(model: AppModel, sheet: ExportSheetModel) {
    val words = model.words ?: return
    val context = LocalContext.current
    val close = { model.exports.close(sheet) }
    val share = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { sheet.shareReturned() }
    val document = rememberLauncherForActivityResult(CreateDocument) { sheet.documentPicked(it) }
    val send = sheet.send
    if (send is ExportSheetModel.Send.Handing) {
        // Once per file and destination: `handed` moves it on as the system's sheet shows.
        LaunchedEffect(send) {
            val mime = ExportModel.mimeType(send.options.format)
            try {
                when (send.destination) {
                    ExportDestination.SHARE -> share.launch(shareIntent(context, send.file, mime))
                    ExportDestination.FILES -> document.launch(send.file.name to mime)
                    ExportDestination.PHOTOS, ExportDestination.TEST_FOLDER -> Unit
                }
                sheet.handed(send)
            } catch (_: ActivityNotFoundException) {
                sheet.noAppTook(send)
            }
        }
    }
    val content = @Composable {
        ModalBottomSheet(onDismissRequest = close, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
            ErrorAlert(model)
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom = 16.dp)) {
                Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.export_title), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                    IconButton(onClick = close) {
                        Icon(painterResource(R.drawable.ic_close), stringResource(R.string.export_close))
                    }
                }
                Options(sheet, words)
                if (E2E.run != null) TestFolderRow(sheet)
                Destination(sheet, ExportDestination.PHOTOS, R.string.export_save_to_photos, R.drawable.ic_image)
                Destination(sheet, ExportDestination.SHARE, R.string.export_share, R.drawable.ic_share)
                Destination(sheet, ExportDestination.FILES, R.string.export_save_to_files, R.drawable.ic_folder)
            }
        }
    }
    // Over Stacking it is dark, as Stacking's own views are.
    if (model.screen == Screen.Stacking) DeptheosDarkTheme(content) else content()
}

/** Stacking's Export…: the sheet for the render shown, once nothing is stacking or opening. */
@Composable
internal fun ExportButton(model: AppModel) {
    IconButton(onClick = { model.exports.exportShown() }, enabled = model.exports.canExport, modifier = Modifier.testTag("export")) {
        Icon(painterResource(R.drawable.ic_upload), stringResource(R.string.export_button))
    }
}

/** The format, what it offers (quality, bits, the DNG note, the color space), and the size written. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Options(sheet: ExportSheetModel, words: Words) {
    val format = sheet.format
    val resolved = sheet.resolved
    Text(
        stringResource(R.string.export_format),
        Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 8.dp),
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
    )
    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        sheet.formats.forEachIndexed { index, each ->
            SegmentedButton(
                selected = each == format,
                onClick = { sheet.pickFormat(each) },
                shape = SegmentedButtonDefaults.itemShape(index, sheet.formats.size),
                // The engine's name for the format.
                label = { Text(exportFormatLabel(each), maxLines = 1) },
            )
        }
    }
    when (format) {
        ExportFormat.JPEG -> Quality(sheet, words)
        ExportFormat.PNG, ExportFormat.TIFF -> SwitchRow(
            stringResource(R.string.export_sixteen_bit), null, resolved.sixteenBit, enabled = !resolved.depthFixed,
            modifier = Modifier.testTag("export-16"),
        ) { sheet.pickSixteenBit(it) }
        ExportFormat.DNG -> SectionFooter(stringResource(R.string.export_dng_note))
    }
    // Once its saved angle is read (`adjusted`).
    if (sheet.adjusted != null) sheet.target.result.exportAngleNote(format)?.let { SectionFooter(it) }
    if (resolved.offersSpaces) {
        ChoiceRow(
            stringResource(R.string.export_color),
            words.exportSpaceProphotoNote(),
            resolved.spaces,
            resolved.space,
            modifier = Modifier.testTag("export-space"),
            // The engine's name for the space.
            label = { words.exportSpaceLabel(it) },
        ) { sheet.pickSpace(it) }
    }
    // A DNG keeps the whole picture, its crop a tag.
    val result = sheet.target.result
    val (width, height) = if (format == ExportFormat.DNG) {
        result.width() to result.height()
    } else {
        result.outputSize().let { it.width to it.height }
    }
    val number = NumberFormat.getIntegerInstance().apply { isGroupingUsed = false }
    SectionFooter(stringResource(R.string.export_size, number.format(width.toLong()), number.format(height.toLong())))
}

/** "Quality 90" over its slider, in the engine's range. */
@Composable
private fun Quality(sheet: ExportSheetModel, words: Words) {
    val range = preferenceRange(Preference.JPEG_QUALITY)
    val low = range?.min ?: 1f
    val high = range?.max ?: 100f
    val label = words.preferenceLabel(Preference.JPEG_QUALITY)
    Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
        Text(stringResource(R.string.export_quality, sheet.quality), style = MaterialTheme.typography.bodyLarge)
        Slider(
            value = sheet.quality.toFloat().coerceIn(low, high),
            onValueChange = { sheet.pickQuality(it.roundToInt()) },
            valueRange = low..high,
            modifier = Modifier.semantics {
                contentDescription = label
                stateDescription = sheet.quality.toString()
            },
        )
    }
}

/** A destination's row; its icon turns to a spinner while writing or sending for it, and the others wait. */
@Composable
private fun Destination(sheet: ExportSheetModel, destination: ExportDestination, title: Int, @DrawableRes icon: Int) {
    val busy = sheet.send.destination
    val enabled = busy == null && sheet.send != ExportSheetModel.Send.Closed
    val color = if (enabled || busy == destination) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
    ListItem(
        headlineContent = { Text(stringResource(title), color = color) },
        leadingContent = {
            if (busy == destination) {
                CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
            } else {
                Icon(painterResource(icon), contentDescription = null, tint = color)
            }
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.clickable(enabled = enabled, role = Role.Button) { sheet.send(destination) },
    )
}

/** Save to Test Folder, in an end-to-end run (`E2E.kt`): not translated, as debug builds alone show it. */
@Composable
private fun TestFolderRow(sheet: ExportSheetModel) {
    val enabled = sheet.send.destination == null && sheet.send != ExportSheetModel.Send.Closed
    ListItem(
        headlineContent = { Text("Save to Test Folder") },
        leadingContent = { Icon(painterResource(R.drawable.ic_folder), contentDescription = null) },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.testTag("export-test-folder").clickable(enabled = enabled, role = Role.Button) {
            sheet.send(ExportDestination.TEST_FOLDER)
        },
    )
}

/** The system's picker of a new document, named and typed: the place picked, or `null`. */
private object CreateDocument : ActivityResultContract<Pair<String, String>, Uri?>() {
    override fun createIntent(context: Context, input: Pair<String, String>): Intent =
        Intent(Intent.ACTION_CREATE_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType(input.second)
            .putExtra(Intent.EXTRA_TITLE, input.first)

    override fun parseResult(resultCode: Int, intent: Intent?): Uri? =
        if (resultCode == Activity.RESULT_OK) intent?.data else null
}
