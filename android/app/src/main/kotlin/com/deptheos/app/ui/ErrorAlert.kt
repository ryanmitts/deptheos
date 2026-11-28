package com.deptheos.app.ui

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.res.stringResource
import com.deptheos.app.R
import com.deptheos.app.model.AppModel

/**
 * The error alert, placed on the window's root and in each sheet and
 * dialog over it. Only the topmost of them shows `AppModel.error`
 * (`ErrorAlertHosts`), so it is seen over what raised it, once.
 */
@Composable
fun ErrorAlert(model: AppModel) {
    val host = remember { Any() }
    DisposableEffect(host) {
        model.errorHosts.appeared(host)
        onDispose { model.errorHosts.disappeared(host) }
    }
    val error = model.error ?: return
    if (model.errorHosts.top !== host) return
    AlertDialog(
        onDismissRequest = { model.error = null },
        confirmButton = { TextButton(onClick = { model.error = null }) { Text(stringResource(R.string.ok)) } },
        title = error.title?.let { { Text(it) } },
        text = { Text(error.text) },
    )
}
