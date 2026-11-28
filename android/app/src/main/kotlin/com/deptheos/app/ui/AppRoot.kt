package com.deptheos.app.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.deptheos.app.R
import com.deptheos.app.model.AppModel
import com.deptheos.app.model.EngineState
import com.deptheos.app.model.Screen

/** The window: the engine's start, then the Library or Stacking, and the alert over either. */
@Composable
fun AppRoot(model: AppModel) {
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        when (val state = model.engineState) {
            EngineState.Idle, EngineState.Starting -> Starting()
            is EngineState.Failed -> EngineFailed(state.why)
            is EngineState.Ready -> AnimatedContent(
                targetState = model.screen,
                transitionSpec = { fadeIn() togetherWith fadeOut() },
                label = "screen",
            ) { screen ->
                when (screen) {
                    Screen.Library -> LibraryScreen(model)
                    Screen.Stacking -> StackingScreen(model)
                }
            }
        }
    }
    model.alert?.let { alert ->
        AlertDialog(
            onDismissRequest = { model.alert = null },
            confirmButton = { TextButton(onClick = { model.alert = null }) { Text(stringResource(R.string.ok)) } },
            title = alert.title?.let { { Text(it) } },
            text = { Text(alert.text) },
        )
    }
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
