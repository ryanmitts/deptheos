package com.deptheos.app.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.deptheos.app.R
import com.deptheos.app.model.AppModel
import com.deptheos.app.model.EngineState
import com.deptheos.app.model.Presented
import com.deptheos.app.model.SLIDE_MS
import com.deptheos.app.model.Screen
import com.deptheos.app.model.renameStack
import com.deptheos.app.settings.SettingsScreen
import com.deptheos.app.ui.camera.CameraScreen
import com.deptheos.app.ui.workspace.Workspace

/** The window: the engine's start, then the screen up, what is presented over it, and the error alert. */
@Composable
fun AppRoot(model: AppModel) {
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        when (val state = model.engineState) {
            EngineState.Idle, EngineState.Starting -> Starting()
            is EngineState.Failed -> EngineFailed(state.why)
            is EngineState.Ready -> AnimatedContent(
                targetState = model.screen,
                // The workspace fades in over the Library, never slides (ADR-163).
                transitionSpec = { fadeIn(tween(SLIDE_MS.toInt())) togetherWith fadeOut(tween(SLIDE_MS.toInt())) },
                label = "screen",
            ) { screen ->
                when (screen) {
                    Screen.Library -> LibraryScreen(model)
                    Screen.RecentlyDeleted -> RecentlyDeletedScreen(model)
                    Screen.Settings -> SettingsScreen(model)
                    Screen.Stacking -> Workspace(model)
                }
            }
        }
    }
    when (val presented = model.presented) {
        Presented.None -> Unit
        is Presented.RenameStack -> RenameStackDialog(model, presented)
        is Presented.Export -> ExportSheet(model, presented.sheet)
        is Presented.Batch -> BatchSheet(model, presented.sheet)
        is Presented.Camera -> CameraScreen(model, presented.camera)
        // In the workspace (`ui/workspace/Workspace.kt`).
        is Presented.RenameRender, is Presented.RenderInfo, is Presented.ConfirmRevert -> Unit
    }
    ErrorAlert(model)
}

/** Rename Stack: the name it has, all selected; a blank one goes back to its folder's. */
@Composable
private fun RenameStackDialog(model: AppModel, asked: Presented.RenameStack) {
    var name by rememberSaveable(asked.stack, stateSaver = TextFieldValue.Saver) {
        mutableStateOf(TextFieldValue(asked.initial, TextRange(0, asked.initial.length)))
    }
    val focus = remember { FocusRequester() }
    val rename = {
        model.dismiss(asked)
        model.renameStack(asked.stack, name.text)
    }
    AlertDialog(
        onDismissRequest = { model.dismiss(asked) },
        title = { Text(stringResource(R.string.rename_stack_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.rename_stack_text))
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    modifier = Modifier.fillMaxWidth().focusRequester(focus),
                    placeholder = { Text(stringResource(R.string.rename_stack_name)) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { rename() }),
                )
            }
        },
        confirmButton = { TextButton(onClick = rename) { Text(stringResource(R.string.rename_stack_rename)) } },
        dismissButton = { TextButton(onClick = { model.dismiss(asked) }) { Text(stringResource(R.string.cancel)) } },
    )
    LaunchedEffect(Unit) { focus.requestFocus() }
}

@Composable
private fun Starting() {
    Column(
        Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        CircularProgressIndicator()
        Text(stringResource(R.string.starting), Modifier.padding(top = 16.dp))
    }
}

@Composable
private fun EngineFailed(why: String) {
    Column(
        Modifier.fillMaxSize().padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(stringResource(R.string.engine_failed), style = MaterialTheme.typography.titleLarge)
        Text(why, Modifier.padding(top = 12.dp), textAlign = TextAlign.Center)
    }
}
