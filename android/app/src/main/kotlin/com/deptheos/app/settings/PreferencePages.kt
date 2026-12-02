package com.deptheos.app.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import com.deptheos.app.R
import com.deptheos.app.model.AppModel
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt
import uniffi.deptheos_ffi.ExportFormat
import uniffi.deptheos_ffi.Preference
import uniffi.deptheos_ffi.SettingRange
import uniffi.deptheos_ffi.TiffCompression
import uniffi.deptheos_ffi.Words
import uniffi.deptheos_ffi.defaultPreferences
import uniffi.deptheos_ffi.preferenceRange

/** "2026-11-28", in the device's time zone: the {date} of a file name. */
fun exportDate(date: Date = Date()): String = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(date)

/** How exports are written and named, as the desktop's Export pane; the Export sheet starts from them. */
@Composable
internal fun ExportPage(model: AppModel) {
    val words = model.words ?: return
    val preferences = model.preferences
    val export = preferences.export
    SettingsColumn {
        SectionHeader(stringResource(R.string.export_defaults))
        SwitchRow(
            stringResource(R.string.export_sixteen_bit),
            stringResource(R.string.export_sixteen_bit_help),
            export.sixteenBit,
        ) { preferences.setExport(export.copy(sixteenBit = it)) }
        ChoiceRow(
            words.preferenceLabel(Preference.TIFF_COMPRESSION),
            words.preferenceHelp(Preference.TIFF_COMPRESSION),
            TiffCompression.entries,
            export.tiffCompression,
            label = { words.tiffCompressionLabel(it) },
        ) { preferences.setExport(export.copy(tiffCompression = it)) }
        PreferenceSlider(
            words, Preference.JPEG_QUALITY, export.jpegQuality.toFloat(),
        ) { preferences.setExport(export.copy(jpegQuality = it.roundToInt().coerceIn(0, 255).toUByte())) }

        val fileName = words.preferenceLabel(Preference.FILE_NAME)
        OutlinedTextField(
            value = export.fileNamePattern,
            onValueChange = { preferences.setExport(export.copy(fileNamePattern = it)) },
            label = { Text(fileName) },
            placeholder = { Text(defaultPreferences().export.fileNamePattern, fontFamily = FontFamily.Monospace) },
            singleLine = true,
            textStyle = MaterialTheme.typography.bodyLarge.copy(fontFamily = FontFamily.Monospace),
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false),
            modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 20.dp),
        )
        SectionFooter(words.preferenceHelp(Preference.FILE_NAME))
        // "For example: bee-4.jpg", live as the pattern is typed.
        SectionFooter(words.exportFileNameExample(export, ExportFormat.JPEG, exportDate()))

        ResetButton(export == defaultPreferences().export) { preferences.setExport(defaultPreferences().export) }
    }
}

/** Grid search's reach and exposure compensation, for every stack aligning with it. */
@Composable
internal fun AlignmentPage(model: AppModel) {
    val words = model.words ?: return
    val preferences = model.preferences
    val alignment = preferences.alignment
    SettingsColumn {
        SectionHeader(words.gridLimitsLabel())
        PreferenceSlider(words, Preference.GRID_HORIZONTAL, alignment.gridHorizontalPct) {
            preferences.setAlignment(alignment.copy(gridHorizontalPct = it))
        }
        PreferenceSlider(words, Preference.GRID_VERTICAL, alignment.gridVerticalPct) {
            preferences.setAlignment(alignment.copy(gridVerticalPct = it))
        }
        PreferenceSlider(words, Preference.GRID_ROTATION, alignment.gridRotationDeg) {
            preferences.setAlignment(alignment.copy(gridRotationDeg = it))
        }
        PreferenceSlider(words, Preference.GRID_MAGNIFICATION, alignment.gridMagnificationPct) {
            preferences.setAlignment(alignment.copy(gridMagnificationPct = it))
        }
        SectionFooter(words.gridLimitsHelp())
        SwitchRow(
            words.preferenceLabel(Preference.EXPOSURE_COMPENSATION),
            words.preferenceHelp(Preference.EXPOSURE_COMPENSATION),
            alignment.exposureCompensation,
        ) { preferences.setAlignment(alignment.copy(exposureCompensation = it)) }

        ResetButton(alignment == defaultPreferences().alignment) { preferences.setAlignment(defaultPreferences().alignment) }
    }
}

/** Two frames decoding at once where they fit, for every stack (ADR-116). */
@Composable
internal fun FasterStacking(model: AppModel) {
    val words = model.words ?: return
    val preferences = model.preferences
    SwitchRow(
        words.preferenceLabel(Preference.FASTER_STACKING),
        words.preferenceHelp(Preference.FASTER_STACKING),
        preferences.stacking.fasterStacking,
    ) { preferences.setStacking(preferences.stacking.copy(fasterStacking = it)) }
}

/** Its name and value over a slider in the engine's range and step, the engine's help under it. */
@Composable
private fun PreferenceSlider(words: Words, preference: Preference, value: Float, onChange: (Float) -> Unit) {
    val range = preferenceRange(preference) ?: return
    val label = words.preferenceLabel(preference)
    val shown = shown(value, range)
    Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
            Text(shown, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Slider(
            value = value.coerceIn(range.min, range.max),
            onValueChange = { onChange(stepped(it, range)) },
            valueRange = range.min..range.max,
            modifier = Modifier.semantics {
                contentDescription = label
                stateDescription = shown
            },
        )
        Text(
            words.preferenceHelp(preference),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** On the range's step from its lowest. A continuous slider: some ranges have hundreds of steps. */
private fun stepped(value: Float, range: SettingRange): Float {
    if (range.step <= 0f) return value
    val steps = ((value - range.min) / range.step).roundToInt()
    return (range.min + steps * range.step).coerceIn(range.min, range.max)
}

/** As the step shows it, in the user's locale: "95", "2.5". */
private fun shown(value: Float, range: SettingRange): String {
    val digits = if (range.step >= 1f) 0 else if (range.step >= 0.1f) 1 else 2
    return String.format(Locale.getDefault(), "%.${digits}f", value)
}
