package com.deptheos.app.settings

import android.app.ActivityManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.res.Resources
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.deptheos.app.R
import com.deptheos.app.engine.Blocking
import com.deptheos.app.engine.ask
import com.deptheos.app.model.AppModel
import com.deptheos.app.model.SampleCopy
import com.deptheos.app.model.named
import com.deptheos.app.model.SampleStack
import java.io.File
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.deptheos_ffi.BenchMachine
import uniffi.deptheos_ffi.BenchObserver
import uniffi.deptheos_ffi.BenchSummary
import uniffi.deptheos_ffi.BenchUpdate
import uniffi.deptheos_ffi.EngineException
import uniffi.deptheos_ffi.Request
import uniffi.deptheos_ffi.listRows
import uniffi.deptheos_ffi.sampleFolder

/** What the benchmark times: the stack on screen, a Library stack's newest render, or a sample. */
sealed interface BenchSource {
    data object CurrentStack : BenchSource
    data class Library(val stack: String, val render: String, val name: String, val frames: Int) : BenchSource
    data class Sample(val sample: SampleStack) : BenchSource
}

enum class BenchMode(val repeats: UInt, val coolSecs: ULong, val label: Int) {
    QUICK(3u, 5u, R.string.bench_quick),
    THOROUGH(5u, 30u, R.string.bench_thorough),
}

/** A run of the benchmark, and what it left. */
sealed interface Bench {
    data object Idle : Bench
    /** `status`, the engine's progress in the app's words. */
    data class Running(val request: Request, val status: String) : Bench
    /** The summary, and its JSON as a file to share once written. */
    data class Done(val summary: BenchSummary, val json: File?) : Bench
    data class Failed(val why: String) : Bench
}

/**
 * Settings ▸ Benchmark: times Pyramid + ECC on the stack on screen, a
 * Library stack or a bundled sample (`Engine.runBenchmark`), and shows the
 * median, throughput and range, with the Markdown summary to copy and the
 * JSON record to share (`web/measured/benchmarks/`).
 *
 * Lifecycle: idle, running (its request, the status), done (the summary)
 * or failed (why). Changed only by `run`, the engine's progress and
 * `cancel`; leaving the page cancels the run with its scope.
 *
 *     idle, done or failed ──Run Benchmark──▶ running(request, status)
 *     running ──progress──▶ running(request, status')
 *     running ──finished──▶ done(summary) | failed(why)
 *     running ──Cancel──▶ idle
 */
class BenchmarkModel(private val context: Context, private val model: AppModel) {
    private val benchState = mutableStateOf<Bench>(Bench.Idle)
    val bench: Bench get() = benchState.value

    private val current: List<String> get() = model.rows.filter { it.included }.map { it.file }
    val currentFrames: Int get() = current.size

    val currentName: String?
        get() = model.history.renders.lastOrNull { it.stack == model.working.stack }?.stackName
            ?: model.history.unstacked.firstOrNull { it.stack == model.working.stack }?.name

    /** The stack on screen, then each Library stack's newest render, then the samples. */
    val sources: List<BenchSource>
        get() = buildList {
            val onScreen = current.size >= 2
            if (onScreen) add(BenchSource.CurrentStack)
            val seen = mutableSetOf<String>()
            if (onScreen) seen += model.working.stack
            for (render in model.history.renders.sortedByDescending { it.createdMs }) {
                if (!seen.add(render.stack)) continue
                val frames = render.included.count { it }
                if (frames >= 2) {
                    add(BenchSource.Library(render.stack, render.id, model.named(render.stackName), frames))
                }
            }
            SampleStack.offered.forEach { add(BenchSource.Sample(it)) }
        }

    fun run(scope: CoroutineScope, source: BenchSource, mode: BenchMode) {
        val engine = model.engine ?: return
        if (bench is Bench.Running) return
        val request = Request()
        set(Bench.Running(request, context.getString(R.string.bench_preparing)))
        val observer = object : BenchObserver {
            // On an engine thread: the status is set on the main thread, while this run is current.
            override fun progress(update: BenchUpdate) {
                val status = when (update) {
                    BenchUpdate.Warmup -> context.getString(R.string.bench_warmup)
                    is BenchUpdate.Cooldown -> context.getString(
                        R.string.bench_cooldown, update.round.toInt(), update.totalRounds.toInt(), update.secondsLeft.toInt(),
                    )
                    is BenchUpdate.Running -> context.getString(
                        R.string.bench_running, update.round.toInt(), update.totalRounds.toInt(), update.frame.toInt(), update.frames.toInt(),
                    )
                }
                scope.launch { status(request, status) }
            }
        }
        scope.launch {
            var unpacked: File? = null
            try {
                val (name, paths) = when (source) {
                    BenchSource.CurrentStack -> (currentName ?: context.getString(R.string.bench_current_stack)) to current
                    is BenchSource.Library -> {
                        val working = request.ask { engine.workingOfRender(it, source.render) }
                        source.name to listRows(working.list).filter { it.included }.map { it.file }
                    }
                    is BenchSource.Sample -> {
                        val folder = try {
                            model.files.unpacked(sampleFolder(source.sample.bridged))
                        } catch (e: java.io.IOException) {
                            set(Bench.Failed(context.getString(R.string.bench_no_sample)))
                            return@launch
                        }
                        unpacked = folder
                        context.getString(source.sample.title) to Blocking.run { frames(folder) }
                    }
                }
                if (current(request) == null) return@launch
                if (paths.size < 2) {
                    set(Bench.Failed(context.getString(R.string.bench_too_few)))
                    return@launch
                }
                status(request, context.getString(R.string.bench_warmup))
                val summary = request.ask {
                    engine.runBenchmark(name, paths, mode.repeats, mode.coolSecs, machine(), it, observer)
                }
                if (current(request) == null) return@launch
                set(Bench.Done(summary, null))
                val json = Blocking.run(urgent = false) { writeJson(summary) }
                (bench as? Bench.Done)?.takeIf { it.summary === summary }?.let { set(it.copy(json = json)) }
            } catch (e: EngineException.Canceled) {
                if (current(request) != null) set(Bench.Idle)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (current(request) != null) set(Bench.Failed(model.message(e)))
            } finally {
                // The unpacked sample was only the run's, unless Try a Sample Stack is copying from it.
                unpacked?.let { folder ->
                    if (model.sampleCopy is SampleCopy.Idle) {
                        withContext(NonCancellable) { Blocking.run(urgent = false) { folder.deleteRecursively() } }
                    }
                }
            }
        }
    }

    fun cancel() {
        (bench as? Bench.Running)?.request?.cancel()
        if (bench is Bench.Running) set(Bench.Idle)
    }

    /** The run of `request`, while it is the one here. */
    private fun current(request: Request): Bench.Running? = (bench as? Bench.Running)?.takeIf { it.request === request }

    private fun status(request: Request, status: String) {
        current(request)?.let { benchState.value = it.copy(status = status) }
    }

    private fun set(to: Bench) {
        if (bench::class != to::class) stateLog.debug { "benchmark: ${bench::class.simpleName} → ${to::class.simpleName}" }
        benchState.value = to
    }

    /** A sample's frames, in name order. */
    private fun frames(folder: File): List<String> {
        val kinds = setOf("jpg", "jpeg", "png", "tif", "tiff", "dng")
        return folder.listFiles().orEmpty()
            .filter { it.isFile && !it.name.startsWith(".") && it.extension.lowercase() in kinds }
            .sortedBy { it.name.lowercase() }
            .map { it.path }
    }

    private fun writeJson(summary: BenchSummary): File? {
        fun slug(s: String) = s.lowercase().map { if (it.isLetterOrDigit()) it else '-' }.joinToString("").trim('-')
        val folder = File(context.cacheDir, "Benchmark").apply {
            deleteRecursively()
            mkdirs()
        }
        val file = File(folder, "${slug(summary.label)}-${slug(summary.stackName)}-${summary.format.lowercase()}.json")
        return try {
            file.writeText(summary.json)
            file
        } catch (e: java.io.IOException) {
            null
        }
    }

    private fun machine(): BenchMachine {
        val memory = ActivityManager.MemoryInfo().also {
            context.getSystemService(ActivityManager::class.java).getMemoryInfo(it)
        }
        val battery = context.getSystemService(BatteryManager::class.java)
        val power = context.getSystemService(PowerManager::class.java)
        return BenchMachine(
            label = Build.MODEL,
            os = "Android ${Build.VERSION.RELEASE}",
            cpu = Build.SOC_MODEL.takeIf { it != Build.UNKNOWN } ?: Build.HARDWARE,
            threads = Runtime.getRuntime().availableProcessors().toUInt(),
            memoryGb = Math.round(memory.totalMem / (1 shl 30).toDouble() * 10) / 10.0,
            power = if (battery.isCharging) "AC Power" else "Battery Power",
            powerMode = if (power.isPowerSaveMode) "low power" else "automatic",
        )
    }
}

@Composable
internal fun BenchmarkPage(model: AppModel) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    val benchmark = remember { BenchmarkModel(context.applicationContext, model) }
    val sources = benchmark.sources
    var picked by remember { mutableStateOf(sources.firstOrNull()) }
    var mode by remember { mutableStateOf(BenchMode.QUICK) }
    var copied by remember { mutableStateOf(false) }
    val bench = benchmark.bench
    val running = bench is Bench.Running

    // The screen stays on while it runs; leaving the page cancels the run.
    val view = LocalView.current
    DisposableEffect(running) {
        view.keepScreenOn = running
        onDispose { view.keepScreenOn = false }
    }
    DisposableEffect(Unit) { onDispose { benchmark.cancel() } }

    SettingsColumn {
        SectionHeader(stringResource(R.string.bench_configuration))
        val source = picked
        if (source != null) {
            ChoiceRow(
                stringResource(R.string.bench_stack), null, sources, source, enabled = !running,
                label = { sourceTitle(resources, benchmark, it) },
            ) { picked = it }
        }
        ChoiceRow(
            stringResource(R.string.bench_mode), null, BenchMode.entries, mode, enabled = !running,
            label = { resources.getString(it.label) },
        ) { mode = it }
        SectionFooter(stringResource(R.string.bench_footer))

        when (bench) {
            is Bench.Running -> {
                ListItem(
                    leadingContent = { CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp) },
                    headlineContent = { Text(bench.status, color = MaterialTheme.colorScheme.onSurfaceVariant) },
                )
                ListItem(
                    headlineContent = { Text(stringResource(R.string.cancel), color = MaterialTheme.colorScheme.error) },
                    modifier = Modifier.clickable { benchmark.cancel() },
                )
            }
            else -> {
                val enabled = model.engine != null && source != null
                ListItem(
                    headlineContent = {
                        Text(
                            stringResource(R.string.bench_run),
                            color = if (enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    },
                    modifier = Modifier.clickable(enabled = enabled) {
                        copied = false
                        source?.let { benchmark.run(scope, it, mode) }
                    },
                )
            }
        }

        if (bench is Bench.Failed) {
            Text(
                bench.why,
                Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                color = MaterialTheme.colorScheme.error,
            )
        }

        if (bench is Bench.Done) {
            val report = bench.summary
            SectionHeader(stringResource(R.string.bench_results))
            ResultRow(stringResource(R.string.bench_median), String.format(Locale.US, "%.2f s", report.seconds), bold = true)
            ResultRow(stringResource(R.string.bench_throughput), String.format(Locale.US, "%.0f MP/s", report.mpxPerS))
            ResultRow(stringResource(R.string.bench_per_frame), String.format(Locale.US, "%.1f ms", report.msPerFrame))
            ResultRow(stringResource(R.string.bench_range), String.format(Locale.US, "%.2f–%.2f s", report.fastest, report.slowest))
            ResultRow(stringResource(R.string.bench_stack), "${report.frames} × ${report.width}×${report.height} ${report.format}")
            ListItem(
                headlineContent = {
                    Text(stringResource(if (copied) R.string.bench_copied else R.string.bench_copy), color = MaterialTheme.colorScheme.primary)
                },
                modifier = Modifier.clickable {
                    context.getSystemService(ClipboardManager::class.java)
                        .setPrimaryClip(ClipData.newPlainText(resources.getString(R.string.settings_benchmark), report.markdown))
                    copied = true
                },
            )
            bench.json?.let { json ->
                ListItem(
                    headlineContent = { Text(stringResource(R.string.bench_share), color = MaterialTheme.colorScheme.primary) },
                    modifier = Modifier.clickable { context.startActivity(shareIntent(context, json, "application/json")) },
                )
            }
        }
    }
}

@Composable
private fun ResultRow(title: String, value: String, bold: Boolean = false) {
    ListItem(
        headlineContent = { Text(title) },
        trailingContent = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(value, fontWeight = if (bold) FontWeight.SemiBold else null)
            }
        },
    )
}

/** Its row in the Stack choice: a name and frames, or a sample. */
private fun sourceTitle(resources: Resources, benchmark: BenchmarkModel, source: BenchSource): String = when (source) {
    BenchSource.CurrentStack -> {
        val name = benchmark.currentName ?: resources.getString(R.string.bench_current_stack)
        val frames = benchmark.currentFrames
        resources.getQuantityString(R.plurals.bench_stack_frames, frames, name, frames)
    }
    is BenchSource.Library -> resources.getQuantityString(R.plurals.bench_stack_frames, source.frames, source.name, source.frames)
    is BenchSource.Sample -> resources.getString(
        when (source.sample) {
            SampleStack.HORNET -> R.string.bench_sample_hornet
            SampleStack.CIRCUIT_BOARD -> R.string.bench_sample_circuit_board
        },
    )
}
