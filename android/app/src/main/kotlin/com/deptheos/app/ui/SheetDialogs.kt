package com.deptheos.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import com.deptheos.app.R
import com.deptheos.app.model.AppModel
import com.deptheos.app.model.Presented
import com.deptheos.app.model.renameRender
import com.deptheos.app.model.revert

/**
 * What Stacking's sheet presents over itself: Rename Render and Revert's
 * question. Closing the sheet closes them (`sheetChanged`).
 */
@Composable
fun SheetPresentations(model: AppModel) {
    when (val presented = model.presented) {
        is Presented.RenameRender -> RenameRenderDialog(model, presented)
        is Presented.ConfirmRevert -> ConfirmRevertDialog(model, presented)
        Presented.None, is Presented.RenameStack, is Presented.RenderInfo, is Presented.Export, is Presented.Batch, is Presented.Camera -> Unit
    }
}

/** Rename Render: the name it has, all selected; a blank one clears it. */
@Composable
private fun RenameRenderDialog(model: AppModel, asked: Presented.RenameRender) {
    var name by rememberSaveable(asked.render, stateSaver = TextFieldValue.Saver) {
        mutableStateOf(TextFieldValue(asked.initial, TextRange(0, asked.initial.length)))
    }
    val focus = remember { FocusRequester() }
    val rename = {
        model.dismiss(asked)
        model.renameRender(asked.render, name.text)
    }
    AlertDialog(
        onDismissRequest = { model.dismiss(asked) },
        title = { Text(stringResource(R.string.rename_render_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.rename_render_text))
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    modifier = Modifier.fillMaxWidth().focusRequester(focus),
                    placeholder = { Text(stringResource(R.string.rename_render_name)) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { rename() }),
                )
            }
        },
        confirmButton = { TextButton(onClick = rename) { Text(stringResource(R.string.rename_render_rename)) } },
        dismissButton = { TextButton(onClick = { model.dismiss(asked) }) { Text(stringResource(R.string.cancel)) } },
    )
    LaunchedEffect(Unit) { focus.requestFocus() }
}

/** Revert's question in the engine's words, while it would lose changes not stacked: Cancel, or Revert. */
@Composable
private fun ConfirmRevertDialog(model: AppModel, asked: Presented.ConfirmRevert) {
    val alert = asked.revert.alert ?: return
    AlertDialog(
        onDismissRequest = { model.dismiss(asked) },
        title = { Text(alert.title) },
        text = { Text(alert.body) },
        confirmButton = {
            TextButton(onClick = {
                model.dismiss(asked)
                model.revert(asked.revert.render)
            }) {
                Text(stringResource(R.string.revert), color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = { TextButton(onClick = { model.dismiss(asked) }) { Text(stringResource(R.string.cancel)) } },
    )
}
