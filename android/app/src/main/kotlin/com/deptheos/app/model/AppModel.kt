package com.deptheos.app.model

import android.content.Context
import android.graphics.Bitmap
import androidx.annotation.MainThread
import androidx.annotation.StringRes
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.deptheos.app.R
import com.deptheos.app.engine.AndroidFrameDecoder
import com.deptheos.app.engine.AppLog
import com.deptheos.app.engine.Blocking
import com.deptheos.app.engine.ask
import com.deptheos.app.engine.toBitmap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.deptheos_ffi.AlignMode
import uniffi.deptheos_ffi.Algorithm
import uniffi.deptheos_ffi.Engine
import uniffi.deptheos_ffi.EngineException
import uniffi.deptheos_ffi.FailureInfo
import uniffi.deptheos_ffi.LibraryFailure
import uniffi.deptheos_ffi.LibraryFilter
import uniffi.deptheos_ffi.LibraryHistory
import uniffi.deptheos_ffi.LibraryRender
import uniffi.deptheos_ffi.LibraryTiles
import uniffi.deptheos_ffi.ListInfo
import uniffi.deptheos_ffi.ListRow
import uniffi.deptheos_ffi.PictureOf
import uniffi.deptheos_ffi.RawBackend
import uniffi.deptheos_ffi.RenderInfo
import uniffi.deptheos_ffi.RenderMade
import uniffi.deptheos_ffi.Request
import uniffi.deptheos_ffi.Source
import uniffi.deptheos_ffi.StackResult
import uniffi.deptheos_ffi.StackSettings
import uniffi.deptheos_ffi.UnstackedInfo
import uniffi.deptheos_ffi.WorkingInfo
import uniffi.deptheos_ffi.Words
import uniffi.deptheos_ffi.algorithmRanges
import uniffi.deptheos_ffi.defaultPreferences
import uniffi.deptheos_ffi.libraryTiles
import uniffi.deptheos_ffi.listAdd
import uniffi.deptheos_ffi.listRows
import uniffi.deptheos_ffi.newStackId
import uniffi.deptheos_ffi.sampleFolder
import uniffi.deptheos_ffi.stackProblem

private val log = AppLog("app")
/** Each lifecycle transition, one line. */
private val stateLog = AppLog("state")

/**
 * The engine's start.
 *
 * Lifecycle: idle, starting, ready (the engine and its words) or failed
 * (why). Changed only by `AppModel.start`: idle → starting → ready or
 * failed, once a process.
 */
sealed interface EngineState {
    data object Idle : EngineState
    data object Starting : EngineState
    data class Ready(val engine: Engine, val words: Words) : EngineState
    /** Why, in the engine's or the system's words. */
    data class Failed(val why: String) : EngineState
}

/**
 * Which screen is up.
 *
 * Lifecycle: the Library or Stacking. Changed only by `AppModel.setScreen`.
 *
 *     library ──a stack opened, a sample tried──▶ stacking
 *     stacking ──Back──▶ library
 */
sealed interface Screen {
    data object Library : Screen
    data object Stacking : Screen
}

/** What Stacking's photo shows, once its picture has landed. */
sealed interface Photo {
    data object None : Photo
    /** A frame of the working version, before its stack has a render. */
    data class Frame(val path: String, val bitmap: Bitmap) : Photo
    /** A render of the stack, or the result just made. */
    data class Result(val render: String, val result: StackResult, val bitmap: Bitmap) : Photo
}

/**
 * The photo's load in flight, latest wins (ADR-143).
 *
 * Lifecycle: idle, or loading a frame or a render (its job). Changed only
 * by `AppModel.setPhotoLoad`: a new load replaces the one running, and a
 * load applies its picture only while it is still the one here.
 *
 *     idle ──a frame or render asked for──▶ loading(of)
 *     loading(of) ──another asked for──▶ loading(other), of's job canceled
 *     loading(of) ──landed or failed──▶ idle
 */
sealed interface PhotoLoad {
    data object Idle : PhotoLoad
    class Loading(val of: PhotoOf, val job: Job) : PhotoLoad
}

sealed interface PhotoOf {
    data class Frame(val path: String) : PhotoOf
    data class Render(val id: String) : PhotoOf
}

/**
 * A stack being put on screen from the Library or a sample.
 *
 * Lifecycle: none, or opening a stack. Changed only by
 * `AppModel.setOpening`; while opening, another open is refused.
 */
sealed interface Opening {
    data object None : Opening
    data class Stack(val stack: String) : Opening
}

/** An alert: an optional title over the engine's or the app's sentence. */
data class Alert(val title: String?, val text: String)

/**
 * The model: the working version on screen, every render in the Library
 * and what runs. One per process, on the main thread; every engine call
 * is the bridge's suspend function, canceled with its coroutine (ADR-173).
 */
@MainThread
class AppModel(private val context: Context) {
    private val scope = MainScope()
    val files = AppFiles(context)

    private val engineStateState = mutableStateOf<EngineState>(EngineState.Idle)
    val engineState: EngineState get() = engineStateState.value
    private val screenState = mutableStateOf<Screen>(Screen.Library)
    val screen: Screen get() = screenState.value
    private val runningState = mutableStateOf<Running>(Running.Idle)
    val running: Running get() = runningState.value
    private val sampleCopyState = mutableStateOf<SampleCopy>(SampleCopy.Idle)
    val sampleCopy: SampleCopy get() = sampleCopyState.value
    private val openingState = mutableStateOf<Opening>(Opening.None)
    val opening: Opening get() = openingState.value
    private val photoState = mutableStateOf<Photo>(Photo.None)
    val photo: Photo get() = photoState.value
    private val photoLoadState = mutableStateOf<PhotoLoad>(PhotoLoad.Idle)
    val photoLoad: PhotoLoad get() = photoLoadState.value

    /** The stack on screen: its frames, base render and settings. */
    private val workingState = mutableStateOf<WorkingInfo>(emptyWorking())
    val working: WorkingInfo get() = workingState.value
    val rows: List<ListRow> by derivedStateOf { listRows(working.list) }

    var renders: List<RenderInfo> by mutableStateOf(emptyList())
        private set
    var failures: List<FailureInfo> by mutableStateOf(emptyList())
        private set
    var unstacked: List<UnstackedInfo> by mutableStateOf(emptyList())
        private set

    /** Each render's Library thumbnail, by id, once loaded. */
    val thumbnails = mutableStateMapOf<String, Bitmap>()

    var alert: Alert? by mutableStateOf(null)
    /** What the last stack left out, until the next. */
    var notice: String? by mutableStateOf(null)

    /** Longest side of a picture for the screen: the display's own. */
    private val displaySide: UInt =
        context.resources.displayMetrics.let { maxOf(it.widthPixels, it.heightPixels) }.toUInt()

    val engine: Engine? get() = (engineState as? EngineState.Ready)?.engine
    val words: Words? get() = (engineState as? EngineState.Ready)?.words

    val busy: Boolean
        get() = running !is Running.Idle || sampleCopy !is SampleCopy.Idle || opening !is Opening.None

    /** The settings Stack uses: the working version's, else the defaults. */
    val settings: StackSettings get() = working.settings ?: defaultSettings()

    // ------------------------------------------------------------ launch

    /** Start the engine and read the Library, once a process. */
    fun start() {
        if (engineState != EngineState.Idle) return
        setEngineState(EngineState.Starting)
        scope.launch {
            try {
                AppLog.install(context)
                // The language of the engine's sentences: English (ADR-161).
                val engine = Engine.start(AndroidFrameDecoder(), files.library.path, files.app.path, "en")
                setEngineState(EngineState.Ready(engine, engine.words()))
                // Lasting: a launch the app leaves at once still reads its list.
                val saved = Request.lasting().ask { engine.readWorking(it) }
                setWorking(saved)
                refreshHistory()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.error { "the engine didn't start: ${e.message}" }
                setEngineState(EngineState.Failed(message(e)))
            }
        }
    }

    /**
     * `call` under `request`, canceled with the coroutine awaiting it: its
     * value, or `null` with no engine or on failure, which is shown.
     */
    suspend fun <T> ask(request: Request = Request(), call: suspend (Engine, Request) -> T): T? {
        val engine = engine ?: return null
        return try {
            request.ask { call(engine, it) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            report(e)
            null
        }
    }

    /** Show `error`, unless it was a cancel. */
    fun report(error: Throwable) {
        if (error is EngineException.Canceled || error is CancellationException) return
        alert = Alert(null, message(error))
    }

    fun message(error: Throwable): String = when (error) {
        is EngineException.Failed -> error.reason
        is EngineException.Canceled -> string(R.string.canceled)
        else -> error.message ?: string(R.string.unexpected_problem)
    }

    private fun string(@StringRes id: Int, vararg args: Any): String = context.getString(id, *args)

    // ------------------------------------------------------------ the Library

    /** The Library's tiles, as the engine works them out (ADR-144). */
    val tiles: LibraryTiles? by derivedStateOf {
        val words = words ?: return@derivedStateOf null
        val history = LibraryHistory(
            renders = renders.map {
                LibraryRender(it.id, it.stack, it.stackName, it.name, it.picked, it.createdMs, it.batch)
            },
            failures = failures.map { LibraryFailure(it.id, it.stack, it.label, it.createdMs, it.batch) },
            unstacked = unstacked,
        )
        libraryTiles(history, LibraryFilter.ALL, "", string(R.string.untitled_stack), null, words)
    }

    /** Read every render and failure again, and the stacks never stacked. */
    suspend fun refreshHistory() {
        ask { engine, request ->
            Triple(engine.listRenders(request), engine.listFailures(request), engine.listUnstacked(request))
        }?.let { (r, f, u) ->
            renders = r
            failures = f
            unstacked = u
        }
    }

    /** `id`'s thumbnail, loaded once; canceled with the caller (a tile leaving). */
    suspend fun loadThumbnail(id: String) {
        if (thumbnails.containsKey(id)) return
        val image = ask { engine, request -> engine.renderThumbnail(request, id) } ?: return
        val bitmap = Blocking.run(urgent = false) { image.toBitmap() } ?: return
        thumbnails[id] = bitmap
    }

    /** Back to the Library; a stack running goes on. */
    fun showLibrary() {
        setScreen(Screen.Library)
        scope.launch { refreshHistory() }
    }

    /** Open `stack` in Stacking, on its base render, else its first frame. */
    fun openStack(stack: String) {
        if (busy && running is Running.Idle) return
        if (stack == working.stack) {
            setScreen(Screen.Stacking)
            if (photo == Photo.None && photoLoad == PhotoLoad.Idle) landOnBase()
            return
        }
        // A stack running keeps the stack on screen.
        if (running !is Running.Idle) return
        scope.launch { switchStack(stack, fallback = null) }
    }

    /**
     * Put `stack` on screen: the engine keeps the working version left and
     * hands back `stack`'s (or `fallback`, a new stack's).
     */
    private suspend fun switchStack(stack: String, fallback: WorkingInfo?) {
        setOpening(Opening.Stack(stack))
        try {
            val outgoing = working
            val incoming = ask { engine, _ -> engine.switchStack(outgoing, stack, fallback) } ?: fallback ?: return
            setPhotoLoad(PhotoLoad.Idle)
            setPhoto(Photo.None)
            setWorking(incoming)
            setScreen(Screen.Stacking)
            landOnBase()
            unstacked = ask { engine, request -> engine.listUnstacked(request) } ?: unstacked
        } finally {
            setOpening(Opening.None)
        }
    }

    private fun landOnBase() {
        val base = working.base
        val first = rows.firstOrNull { it.included }?.file ?: rows.firstOrNull()?.file
        when {
            base != null -> load(PhotoOf.Render(base))
            first != null -> load(PhotoOf.Frame(first))
            else -> setPhoto(Photo.None)
        }
    }

    // ------------------------------------------------------------ the photo

    /** Load `of` for the photo, replacing the load running. */
    private fun load(of: PhotoOf) {
        (photoLoad as? PhotoLoad.Loading)?.job?.cancel()
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val current = { (photoLoad as? PhotoLoad.Loading)?.of === of }
            val landed: Photo? = when (of) {
                is PhotoOf.Frame -> {
                    val pictured = ask { engine, request ->
                        engine.framePicture(request, of.path, settings.rawDecoder, displaySide)
                    }
                    pictured?.picture?.destroy()
                    val bitmap = pictured?.base?.let { Blocking.run { it.toBitmap() } }
                    bitmap?.let { Photo.Frame(of.path, it) }
                }
                is PhotoOf.Render -> {
                    val result = ask { engine, request -> engine.loadRender(request, of.id) }
                    val bitmap = if (result != null && current()) picture(result) else null
                    if (bitmap == null) result?.destroy()
                    bitmap?.let { Photo.Result(of.id, result!!, it) }
                }
            }
            if (!current()) {
                (landed as? Photo.Result)?.result?.destroy()
                return@launch
            }
            if (landed != null) setPhoto(landed)
            setPhotoLoad(PhotoLoad.Idle)
        }
        setPhotoLoad(PhotoLoad.Loading(of, job))
        job.start()
    }

    /** `result`'s picture at the screen's size. */
    private suspend fun picture(result: StackResult): Bitmap? {
        val pictured = ask { _, request -> result.picture(request, PictureOf.Display, displaySide) }
        // The tiled viewer's pyramid isn't used at fit.
        pictured?.picture?.destroy()
        return pictured?.base?.let { Blocking.run { it.toBitmap() } }
    }

    // ------------------------------------------------------------ samples

    /** Copy `sample` in once and open it as a new stack, ready to stack. */
    fun trySample(sample: SampleStack) {
        if (engine == null || busy) return
        setSampleCopy(SampleCopy.Copying(sample))
        scope.launch {
            val started = System.nanoTime()
            val bundled = try {
                files.unpacked(sampleFolder(sample.bridged))
            } catch (e: Exception) {
                log.error { "the sample ${sample.name} couldn't be unpacked: ${e.message}" }
                setSampleCopy(SampleCopy.Idle)
                alert = Alert(null, string(R.string.sample_not_copied))
                return@launch
            }
            val free = files.free().coerceAtLeast(0).toULong()
            val copied = ask { engine, request ->
                engine.copySample(request, sample.bridged, bundled.path, files.imports.path, free)
            }
            if (copied == null) {
                setSampleCopy(SampleCopy.Idle)
                return@launch
            }
            val took = (System.nanoTime() - started) / 1e9
            log.info {
                "sample ${sample.name} ${if (copied.reused) "found in Imports" else "copied into Imports"} in ${"%.2f".format(took)} s"
            }
            // The unpacked assets were only the copy's source.
            scope.launch { Blocking.run(urgent = false) { bundled.deleteRecursively() } }
            val empty = ListInfo(emptyList(), emptyList(), working.list.source)
            val listed = ask { _, request -> listAdd(request, empty, listOf(copied.folder)) }
            // Nothing else could start meanwhile (`busy`); the copy is ours.
            setSampleCopy(SampleCopy.Idle)
            listed ?: return@launch
            val fresh = WorkingInfo(newStackId(), null, listed, working.settings)
            switchStack(fresh.stack, fallback = fresh)
        }
    }

    // ------------------------------------------------------------ Stack

    /** Stack the working version's included frames and keep the render. */
    fun stack() {
        val engine = engine ?: return
        val words = words ?: return
        if (busy) return
        val considered = rows
        val stacked = considered.filter { it.included }.map { it.file }
        // Both files of a pair, so the render's list brings the pair back.
        val listed = considered.flatMap { it.files }
        val settings = settings
        val stack = working.stack
        val base = working.base
        val request = Request.lasting()
        val news = StackNews()
        setRunning(Running.Stacking(StackingState(request, StackingState.Stage.Stacking(StackingState.starting(stacked.size)))))
        notice = null
        scope.launch {
            val problem = try {
                stackProblem(request, considered.size.toUInt(), stacked, 0u, settings.rawDecoder, words)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                message(e)
            }
            if (problem != null) {
                setRunning(Running.Idle)
                alert = Alert(string(R.string.stack_cant_start), problem)
                return@launch
            }
            val listening = scope.launch {
                for (n in news.news) {
                    val now = (running as? Running.Stacking)?.stack ?: continue
                    if (now.request !== request || now.isSaving) continue
                    setStack(
                        now.copy(
                            stage = n.progress?.let { StackingState.Stage.Stacking(it) } ?: now.stage,
                            liveMap = n.liveMap ?: now.liveMap,
                        ),
                    )
                }
            }
            val alignment = defaultPreferences().alignment
            val made = try {
                request.ask { engine.stack(stacked, settings, alignment, LIVE_SIDE, it, news) }
            } catch (e: EngineException.Canceled) {
                stateLog.debug { "stack: canceled" }
                null
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                alert = Alert(string(R.string.stack_didnt_finish), message(e))
                null
            } finally {
                news.finish()
                listening.join()
            }
            if (made == null) {
                setRunning(Running.Idle)
                return@launch
            }
            (running as? Running.Stacking)?.stack?.let { setStack(it.copy(stage = StackingState.Stage.Saving(made))) }
            // A Library write is never canceled (ADR-143).
            val render = withContext(NonCancellable) {
                try {
                    engine.saveRender(listed, made, stack, RenderMade.Stacked(base))
                } catch (e: Exception) {
                    alert = Alert(string(R.string.stack_didnt_finish), message(e))
                    null
                }
            }
            if (render == null) {
                setRunning(Running.Idle)
                return@launch
            }
            renders = renders + render
            failures = failures.filter { it.stack != render.stack }
            if (render.stack == working.stack) {
                setWorking(working.copy(base = render.id))
                keepWorking()
                (photoLoad as? PhotoLoad.Loading)?.job?.cancel()
                setPhotoLoad(PhotoLoad.Idle)
                picture(made)?.let { setPhoto(Photo.Result(render.id, made, it)) }
            }
            stateLog.debug { "stack: ended, kept" }
            setRunning(Running.Idle)
            notice = made.notice()
        }
    }

    /** Stop the stack running; what it made before it stops is kept. */
    fun cancelStack() {
        (running as? Running.Stacking)?.stack?.request?.cancel()
    }

    /** Keep the working version for the next launch (the store thread). */
    private fun keepWorking() {
        try {
            engine?.keepWorking(working)
        } catch (e: Exception) {
            log.error { "could not save the list: ${e.message}" }
        }
    }

    // ------------------------------------------------------------ transitions

    private fun setEngineState(state: EngineState) {
        stateLog.debug { "engine: ${state::class.simpleName}" }
        engineStateState.value = state
    }

    private fun setScreen(to: Screen) {
        if (screen == to) return
        stateLog.debug { "screen: $screen → $to" }
        screenState.value = to
    }

    private fun setRunning(to: Running) {
        if (running.name != to.name) stateLog.debug { "running: ${running.name} → ${to.name}" }
        runningState.value = to
    }

    /** The stack running's progress, map or stage. */
    private fun setStack(stack: StackingState) {
        if (running is Running.Stacking) runningState.value = Running.Stacking(stack)
    }

    private fun setSampleCopy(to: SampleCopy) {
        stateLog.debug { "sample: $sampleCopy → $to" }
        sampleCopyState.value = to
    }

    private fun setOpening(to: Opening) {
        stateLog.debug { "opening: $opening → $to" }
        openingState.value = to
    }

    private fun setPhotoLoad(to: PhotoLoad) {
        val name = { l: PhotoLoad -> if (l is PhotoLoad.Loading) "loading ${l.of::class.simpleName}" else "idle" }
        if (name(photoLoad) != name(to)) stateLog.debug { "photo load: ${name(photoLoad)} → ${name(to)}" }
        photoLoadState.value = to
    }

    /** The photo, letting go of the result it replaces (ADR-164). */
    private fun setPhoto(to: Photo) {
        val was = photo
        photoState.value = to
        val left = (was as? Photo.Result)?.result
        val held = (running as? Running.Stacking)?.stack?.stage as? StackingState.Stage.Saving
        if (left != null && left !== (to as? Photo.Result)?.result && left !== held?.made) left.destroy()
    }

    private fun setWorking(to: WorkingInfo) {
        workingState.value = to
    }

    private fun emptyWorking() = WorkingInfo(newStackId(), null, ListInfo(emptyList(), emptyList(), Source.RAW), null)

    companion object {
        /** Longest side of the live map. */
        const val LIVE_SIDE: UInt = 1024u

        /** The engine's defaults, Pyramid chosen; LibRaw for camera RAW (ADR-131). */
        fun defaultSettings(): StackSettings {
            val ranges = algorithmRanges()
            return StackSettings(
                algorithm = Algorithm.Pyramid(ranges.smoothness.defaultValue),
                align = true,
                alignMethod = AlignMode.ECC,
                crop = true,
                rawDecoder = RawBackend.LIB_RAW,
            )
        }
    }
}
