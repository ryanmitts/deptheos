package com.deptheos.app.settings

import android.content.ClipData
import android.content.Context
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import com.deptheos.app.BuildConfig
import com.deptheos.app.R
import com.deptheos.app.engine.Blocking
import com.deptheos.app.engine.ask
import com.deptheos.app.model.AppModel
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import uniffi.deptheos_ffi.CrashKind
import uniffi.deptheos_ffi.Request
import uniffi.deptheos_ffi.Words
import uniffi.deptheos_ffi.crashOnPurpose
import uniffi.deptheos_ffi.setVerboseLogging
import uniffi.deptheos_ffi.verboseLogging
import uniffi.deptheos_ffi.writeDiagnostics

/** Send Diagnostics…'s zip, while there is one to send. */
sealed interface Diagnostics {
    data object Idle : Diagnostics
    data object Writing : Diagnostics
    data class Sharing(val file: File) : Diagnostics
    /** Why, in the engine's words. */
    data class Failed(val why: String) : Diagnostics
}

/**
 * Settings ▸ Diagnostics: Verbose logging, and Send Diagnostics….
 *
 * Lifecycle: idle, writing, sharing (the zip) or failed (why). Changed only
 * by `send` and `done`. The zip stays in the cache's `Diagnostics` until
 * the next Send: a share target may read it after the share sheet closes.
 *
 *     idle ──Send Diagnostics…──▶ writing ──written──▶ sharing(file)
 *     writing ──failed──▶ failed(why) ──OK──▶ idle
 *     sharing ──the share sheet closed──▶ idle
 */
class DiagnosticsModel(private val context: Context, private val model: AppModel, private val words: Words) {
    private val diagnosticsState = mutableStateOf<Diagnostics>(Diagnostics.Idle)
    val diagnostics: Diagnostics get() = diagnosticsState.value

    /** Into `Deptheos Diagnostics <date>.zip`, on the engine's threads. */
    fun send(scope: CoroutineScope) {
        if (diagnostics != Diagnostics.Idle) return
        set(Diagnostics.Writing)
        scope.launch {
            val folder = File(context.cacheDir, "Diagnostics")
            val file = File(folder, context.getString(R.string.diagnostics_file, exportDate()))
            try {
                Blocking.run {
                    folder.deleteRecursively()
                    folder.mkdirs()
                }
                Request().ask { writeDiagnostics(it, file.path, words) }
                set(Diagnostics.Sharing(file))
            } catch (e: CancellationException) {
                set(Diagnostics.Idle)
                throw e
            } catch (e: Exception) {
                set(Diagnostics.Failed(model.message(e)))
            }
        }
    }

    /** The share sheet or the alert closed. */
    fun done() {
        if (diagnostics is Diagnostics.Sharing || diagnostics is Diagnostics.Failed) set(Diagnostics.Idle)
    }

    private fun set(to: Diagnostics) {
        stateLog.debug { "diagnostics: ${diagnostics::class.simpleName} → ${to::class.simpleName}" }
        diagnosticsState.value = to
    }
}

/** The system's share sheet for `file`, through the app's FileProvider. */
internal fun shareIntent(context: Context, file: File, type: String): Intent {
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
    val send = Intent(Intent.ACTION_SEND).apply {
        this.type = type
        putExtra(Intent.EXTRA_STREAM, uri)
        clipData = ClipData.newRawUri(file.name, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    return Intent.createChooser(send, null)
}

@Composable
internal fun DiagnosticsPage(model: AppModel) {
    val words = model.words ?: return
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val diagnostics = remember { DiagnosticsModel(context.applicationContext, model, words) }
    // Not kept: every launch starts without it (ADR-166).
    var verbose by remember { mutableStateOf(verboseLogging()) }
    val share = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { diagnostics.done() }
    val state = diagnostics.diagnostics
    if (state is Diagnostics.Sharing) {
        // Once per zip: the launch is keyed by its file.
        LaunchedEffect(state.file) {
            share.launch(shareIntent(context, state.file, "application/zip"))
        }
    }
    SettingsColumn {
        SwitchRow(stringResource(R.string.diagnostics_verbose), null, verbose) {
            verbose = it
            setVerboseLogging(it)
        }
        ListItem(
            headlineContent = {
                Text(
                    stringResource(R.string.diagnostics_send),
                    color = if (state == Diagnostics.Idle) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            },
            trailingContent = if (state == Diagnostics.Writing) {
                { CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp) }
            } else {
                null
            },
            modifier = Modifier.clickable(enabled = state == Diagnostics.Idle) { diagnostics.send(scope) },
        )
        if (BuildConfig.DEBUG) CrashOnPurpose()
        SectionFooter(stringResource(R.string.diagnostics_footer))
    }
    if (state is Diagnostics.Failed) {
        AlertDialog(
            onDismissRequest = { diagnostics.done() },
            confirmButton = { TextButton(onClick = { diagnostics.done() }) { Text(stringResource(R.string.ok)) } },
            title = { Text(stringResource(R.string.diagnostics_failed)) },
            text = { Text(state.why) },
        )
    }
}

/**
 * Crash on Purpose, debug builds only: each way the engine can crash, to
 * test the log and the next launch (`docs/crash-testing.md`). For
 * developers, so its words stay in code.
 */
@Composable
private fun CrashOnPurpose() {
    val kinds = listOf(
        CrashKind.PANIC to "Rust Panic",
        CrashKind.THREAD_PANIC to "Rust Panic on an Engine Thread",
        CrashKind.ABORT to "Abort",
        CrashKind.FAULT to "Bad Access",
    )
    var open by remember { mutableStateOf(false) }
    Box {
        ListItem(
            headlineContent = { Text("Crash on Purpose", color = MaterialTheme.colorScheme.error) },
            modifier = Modifier.clickable { open = true },
        )
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            kinds.forEach { (kind, name) ->
                DropdownMenuItem(
                    text = { Text(name) },
                    onClick = {
                        open = false
                        stateLog.warning { "crashing on purpose: $name" }
                        crashOnPurpose(kind)
                    },
                )
            }
        }
    }
}
