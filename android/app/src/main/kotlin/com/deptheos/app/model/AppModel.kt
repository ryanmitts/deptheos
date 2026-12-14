package com.deptheos.app.model

import android.content.Context
import androidx.annotation.MainThread
import androidx.annotation.StringRes
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ProcessLifecycleOwner
import com.deptheos.app.R
import com.deptheos.app.camera.CameraPreferences
import com.deptheos.app.engine.AndroidFrameDecoder
import com.deptheos.app.engine.FrameFiles
import com.deptheos.app.engine.AppLog
import com.deptheos.app.engine.Blocking
import com.deptheos.app.engine.ask
import com.deptheos.app.settings.AppPreferences
import com.deptheos.app.ui.viewer.ViewerZoom
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.coroutines.withContext
import uniffi.deptheos_ffi.AlignMode
import uniffi.deptheos_ffi.Algorithm
import uniffi.deptheos_ffi.Engine
import uniffi.deptheos_ffi.EngineException
import uniffi.deptheos_ffi.FrameOrder
import uniffi.deptheos_ffi.ListInfo
import uniffi.deptheos_ffi.ListRow
import uniffi.deptheos_ffi.RawBackend
import uniffi.deptheos_ffi.Request
import uniffi.deptheos_ffi.Source
import uniffi.deptheos_ffi.StackResult
import uniffi.deptheos_ffi.StackSettings
import uniffi.deptheos_ffi.WorkingInfo
import uniffi.deptheos_ffi.Words
import uniffi.deptheos_ffi.algorithmRanges
import uniffi.deptheos_ffi.listRows
import uniffi.deptheos_ffi.newStackId

internal val appLog = AppLog("app")
/** Each lifecycle transition, one line. */
internal val stateLog = AppLog("state")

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
 * The error alert: `title` says what happened ("The stack didn't finish"),
 * `text` why and what to do. Shown once, by the topmost presentation
 * (`ErrorAlertHosts`).
 */
data class ErrorMessage(val title: String?, val text: String)

/**
 * The model: the working version on screen, the Library and what runs.
 * One per process, on the main thread; every engine call is the bridge's
 * suspend function, canceled with its coroutine (ADR-173). It owns the
 * app-wide lifecycles, each changed only by its `set…` method here, and
 * the models of its areas: `history` (the Library's records),
 * `library` (the Library's filter, search and selection) and `viewer`
 * (the engine's view of the photo and what it loads). Opening a
 * stack, the photo, the Library's writes, Recently Deleted, samples and
 * Stack are in the files named after them (`AppModelOpening.kt` and its
 * kin).
 */
@MainThread
class AppModel(internal val context: Context) {
    /** An exception no coroutine caught is logged and shown, never the end of the process. */
    internal val scope: CoroutineScope = MainScope() + CoroutineExceptionHandler { _, e ->
        appLog.error { "uncaught: ${e.javaClass.simpleName}: ${e.message}" }
        report(e)
    }
    val files = AppFiles(context)
    /** Read at launch, before the engine starts. */
    val preferences = AppPreferences(files.preferences)
    /** The camera's choices, read when it first opens (`AppModelCamera.kt`). */
    internal val cameraPreferences = CameraPreferences(context)

    val history = HistoryModel(this)
    val library = LibraryModel(this)
    /** Export… and its sheet (`AppModelExport.kt`). */
    val exports = ExportModel(this)
    /** What the viewer shows: the engine's view and the loads beside the photo (`ViewerModel.kt`). */
    val viewer = ViewerModel(this)
    /** The Frames list's thumbnails and reach, and the folders' access (`FramesModel.kt`). */
    val frames = FramesModel(this)
    /** Adjust's session and what it shows (`AdjustModel.kt`, `AppModelAdjust.kt`). */
    val adjust = AdjustModel(this)
    /** Retouch, and each render's paint outside it (`PaintModel.kt`). */
    val paint = PaintModel(this)

    private val engineStateState = mutableStateOf<EngineState>(EngineState.Idle)
    val engineState: EngineState get() = engineStateState.value
    private val screenState = mutableStateOf<Screen>(Screen.Library)
    val screen: Screen get() = screenState.value
    private val presentedState = mutableStateOf<Presented>(Presented.None)
    val presented: Presented get() = presentedState.value
    private val panelState = mutableStateOf<Panel>(Panel.Open)
    /** What is over the workspace's photo. */
    val panel: Panel get() = panelState.value
    private val viewingStackState = mutableStateOf(true)
    /** Whether the Stack tool is open while viewing (`false` = Viewing Stage). */
    val viewingStack: Boolean get() = viewingStackState.value
    private val sidebarState = mutableStateOf<Sidebar>(Sidebar.None)
    /** The frames and renders beside the photo, in a window with room for them. */
    val sidebar: Sidebar get() = sidebarState.value

    /** The workspace's window is a phone held sideways, where the Frames page is a column beside the photo. */
    var windowShort by mutableStateOf(false)
        private set
    /** The tab asked for while the tool open leaves (`selectTab`). */
    internal var tabSwitch: Job? = null
    private val modeState = mutableStateOf<RenderMode>(RenderMode.Viewing)
    val mode: RenderMode get() = modeState.value
    private val runningState = mutableStateOf<Running>(Running.Idle)
    val running: Running get() = runningState.value
    private val sampleCopyState = mutableStateOf<SampleCopy>(SampleCopy.Idle)
    val sampleCopy: SampleCopy get() = sampleCopyState.value
    private val openingState = mutableStateOf<Opening>(Opening.None)
    val opening: Opening get() = openingState.value
    private val photoState = mutableStateOf<Latest<PhotoAsk, Photo>>(Latest.None)
    /** Stacking's photo, as its loads land (`AppModelPhoto.kt`). */
    val photo: Latest<PhotoAsk, Photo> get() = photoState.value
    private val addingState = mutableStateOf<Adding>(Adding.None)
    /** Frames on their way into the list (`AppModelAdding.kt`). */
    val adding: Adding get() = addingState.value
    private val deleteUndoState = mutableStateOf<DeleteUndo>(DeleteUndo.None)
    /** The notice after a delete, with its Undo. */
    val deleteUndo: DeleteUndo get() = deleteUndoState.value

    /** The stack on screen: its frames, base render and settings. */
    private val workingState = mutableStateOf(emptyWorking())
    val working: WorkingInfo get() = workingState.value
    val rows: List<ListRow> by derivedStateOf { listRows(working.list) }
    /** Every method's values, kept while another is chosen (`MethodValues.kt`). */
    val methodValues = MethodValues()
    /** Stack Settings' and the renders' engine answers (`AppModelSettings.kt`). */
    internal val memos = StackingMemos(scope)

    /** Numbers each open, so what an older one finds is dropped (`Opening`). */
    internal var generation = 0

    /** Every photo load, one at a time, the newest only. */
    internal val photoLoads = LatestLoad("photo", scope, cancelsOvertaken = true)

    /** The viewer's zoom, kept across a configuration change. */
    val viewerZoom = ViewerZoom()

    /** The error alert, until dismissed. */
    var error: ErrorMessage? by mutableStateOf(null)
    /** Which presentation shows `error`. */
    val errorHosts = ErrorAlertHosts()
    /** What the last stack left out, until the next. */
    var notice: String? by mutableStateOf(null)

    /** Longest side of a picture for the screen: the display's own. */
    internal val displaySide: UInt =
        context.resources.displayMetrics.let { maxOf(it.widthPixels, it.heightPixels) }.toUInt()

    val engine: Engine? get() = (engineState as? EngineState.Ready)?.engine
    val words: Words? get() = (engineState as? EngineState.Ready)?.words

    /** What grays the Library's commands out: a stack, frames being picked or copied, or a sample's copy. */
    val libraryHeld: Boolean
        get() = running !is Running.Idle || adding.waits || sampleCopy !is SampleCopy.Idle

    /**
     * What holds the stack on screen. Not a render of this stack loading
     * (`Opening.Target.Result`): another tile can be tapped.
     */
    val held: Boolean
        get() {
            if (libraryHeld) return true
            val opening = opening as? Opening.Of ?: return false
            return opening.target !is Opening.Target.Result
        }

    /** Work that would replace the stack or picture on screen is under way. */
    val busy: Boolean get() = held || opening is Opening.Of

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
                preferences.load()
                // An earlier launch's links point at descriptors not this process's.
                Blocking.run { Mirror.clearAll(context) }
                launch { Blocking.run { files.sweepParts() } }
                // A folder read in place is read through its documents (ADR-174).
                FrameFiles.install(context)
                // The language of the engine's sentences: English (ADR-161).
                val engine = Engine.start(AndroidFrameDecoder(), files.library.path, files.app.path, "en")
                // Before the engine is ready, so no add takes a grant meanwhile.
                releaseUnusedGrants(engine)
                // Lasting: a launch the app leaves at once still reads its list.
                val saved = Request.lasting().ask { engine.readWorking(it) }
                // Ready once nothing left can fail the start; what follows reports its own errors.
                setEngineState(EngineState.Ready(engine, engine.words()))
                adjust.start(engine)
                ProcessLifecycleOwner.get().lifecycle.addObserver(
                    LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_STOP) leftForeground(engine) },
                )
                setWorking(saved)
                history.refresh()
                findRootsAgain()
                viewer.foldersOpened()
                launch { receiveShares() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                appLog.error { "the engine didn't start: ${e.message}" }
                setEngineState(EngineState.Failed(message(e)))
            }
        }
    }

    /**
     * To the background, where the process may be ended: the paint saved,
     * then every Library write sent is awaited on disk, never canceled.
     */
    private fun leftForeground(engine: Engine) {
        launch {
            withContext(NonCancellable) {
                paint.saveLeaving()
                val written = try {
                    engine.written(WRITTEN_TIMEOUT_MS)
                } catch (e: Exception) {
                    appLog.error { "leaving: the Library's writes couldn't be awaited: ${e.message}" }
                    true
                }
                if (!written) appLog.error { "leaving: the Library's writes didn't finish in time" }
            }
        }
    }

    /** `work` on the main thread, in the model's scope. */
    internal fun launch(work: suspend CoroutineScope.() -> Unit): Job = scope.launch(block = work)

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

    /**
     * A Library write, never canceled (ADR-143): its value, or `null` with
     * no engine or on failure, which is shown.
     */
    suspend fun <T> write(call: suspend (Engine) -> T): T? {
        val engine = engine ?: return null
        return withContext(NonCancellable) {
            try {
                call(engine)
            } catch (e: Exception) {
                report(e)
                null
            }
        }
    }

    /** Show `error`, unless it was a cancel. */
    fun report(error: Throwable) {
        if (error is EngineException.Canceled || error is CancellationException) return
        this.error = ErrorMessage(null, message(error))
    }

    fun message(error: Throwable): String = when (error) {
        is EngineException.Failed -> error.reason
        is EngineException.Canceled -> string(R.string.canceled)
        else -> error.message ?: string(R.string.unexpected_problem)
    }

    internal fun string(@StringRes id: Int, vararg args: Any): String = context.getString(id, *args)

    /** Keep the working version for the next launch (the store thread). */
    internal fun keepWorking() {
        try {
            engine?.keepWorking(working)
        } catch (e: Exception) {
            appLog.error { "could not save the list: ${e.message}" }
        }
    }

    // ------------------------------------------------------------ over the photo

    /** The grabber, or the active tool tapped again: closes the tool back to the Viewing Stage. */
    fun toggleTray() {
        when (panel) {
            Panel.Open -> if (workTab != null) selectTab(null)
            is Panel.Sources -> closeSources()
            Panel.PhotoOnly -> setPanel(Panel.Open)
        }
    }

    /**
     * A tap on the photo hides or shows its controls: never under Sources,
     * nor while painting, splitting, cropping or with TalkBack on.
     */
    fun toggleControls() {
        when (panel) {
            Panel.Open -> if (tapHidesControls) setPanel(Panel.PhotoOnly)
            is Panel.Sources -> Unit
            Panel.PhotoOnly -> showControls()
        }
    }

    /** The controls over the photo show again, if a tap hid them. */
    fun showControls() {
        if (panel == Panel.PhotoOnly) setPanel(Panel.Open)
    }

    /** Retouch or Adjust couldn't open: ensure controls are visible so Retry shows. */
    internal fun openTray() {
        if (panel == Panel.PhotoOnly) setPanel(Panel.Open)
    }

    /** Opens Sources on `tab`, closing any active tool first so a sheet never sits over a tool tray. */
    fun openSources(tab: SourcesTab, byAdding: Boolean = false) {
        if (mode != RenderMode.Viewing) leaveMode()
        setViewingStack(false)
        setPanel(Panel.Sources(tab, byAdding))
    }

    /** Closes Sources back to the Viewing Stage, unless the Add Frames page asks. */
    fun closeSources() {
        if (panel !is Panel.Sources) return
        if (!adding.showsPage) setPanel(Panel.Open)
    }

    /** Something to look at was picked: the native bottom sheet stays open at half height for live browsing; landscape closes its column. */
    fun revealViewer() {
        if (panel is Panel.Sources && windowShort) closeSources()
    }

    // ------------------------------------------------------------ transitions

    private fun setEngineState(state: EngineState) {
        stateLog.debug { "engine: ${state::class.simpleName}" }
        engineStateState.value = state
    }

    /** The one place `screen` changes. The Library closes the sources. */
    fun setScreen(to: Screen) {
        if (screen != to) stateLog.debug { "screen: $screen → $to" }
        screenState.value = to
        if (to != Screen.Stacking) setPanel(Panel.Open)
    }

    /** The one place `presented` changes. */
    fun present(to: Presented) {
        if (to == presented) return
        stateLog.debug { "presented: ${presented.logName} → ${to.logName}" }
        presentedState.value = to
    }

    /** `shown` closed, if it is still the one up. */
    fun dismiss(shown: Presented) {
        if (presented == shown) present(Presented.None)
    }

    /** The one place `panel` changes. With room, the sources open beside the photo, the tray open. */
    fun setPanel(to: Panel) {
        val now = if (sidebar != Sidebar.None && to is Panel.Sources) {
            setSidebar(Sidebar.Shown(to.tab))
            Panel.Open
        } else {
            to
        }
        if (now == panel) return
        stateLog.debug { "panel: $panel → $now" }
        panelState.value = now
        sourcesChanged()
    }

    /** The one place `viewingStack` changes. */
    fun setViewingStack(to: Boolean) {
        if (to == viewingStack) return
        stateLog.debug { "viewing stack: $viewingStack → $to" }
        viewingStackState.value = to
    }

    /** The one place `sidebar` changes; it takes no tab in a window without room. */
    fun setSidebar(to: Sidebar) {
        if (to == sidebar || (sidebar == Sidebar.None) != (to == Sidebar.None)) return
        stateLog.debug { "sidebar: ${sidebar.logName} → ${to.logName}" }
        sidebarState.value = to
        sourcesChanged()
    }

    /**
     * The workspace's window has room for the sources beside the photo
     * (`roomy`), or not, and is `short` or not: widening shows them there, on the Frames page's
     * tab if it was up, and the tray goes back to its panel.
     */
    fun windowChanged(roomy: Boolean, short: Boolean) {
        windowShort = short
        if (roomy == (sidebar != Sidebar.None)) return
        val to = if (roomy) Sidebar.Shown((panel as? Panel.Sources)?.tab ?: SourcesTab.FRAMES) else Sidebar.None
        stateLog.debug { "sidebar: ${sidebar.logName} → ${to.logName} (window)" }
        sidebarState.value = to
        if (panel is Panel.Sources) setPanel(Panel.Open)
        sourcesChanged()
    }

    /** All Frames or Renders with room: the side bar shows `tab`, or hides if it already shows it. */
    fun toggleSidebar(tab: SourcesTab) {
        setSidebar(if (sidebar == Sidebar.Shown(tab)) Sidebar.Hidden else Sidebar.Shown(tab))
    }

    /** The one place `mode` changes; a change inside a mode isn't logged here. */
    internal fun setMode(to: RenderMode) {
        if (to == mode) return
        val changed = to.logName != mode.logName
        if (changed) stateLog.debug { "mode: ${mode.logName} → ${to.logName}" }
        modeState.value = to
        // The side bar shows only while viewing.
        if (changed) sourcesChanged()
    }

    /** Retouch's data, changed in place by `PaintModel`, which logs its own states; nothing while not retouching. */
    internal fun whileRetouching(change: (RetouchOpen) -> RetouchOpen) {
        val now = mode as? RenderMode.Retouching ?: return
        modeState.value = RenderMode.Retouching(change(now.open))
    }

    internal fun setRunning(to: Running) {
        val changed = running.name != to.name
        if (changed) stateLog.debug { "running: ${running.name} → ${to.name}" }
        runningState.value = to
        if (to !is Running.Idle) frames.dropAdded()
        if (changed) viewer.runningChanged()
    }

    /** A burst's live stack begins; only with none running. */
    internal fun setLive(live: LiveStack) {
        if (running is Running.Idle) setRunning(Running.Live(live))
    }

    /** `live` has ended, made or not, if it is still the one running. */
    internal fun setLiveEnded(live: LiveStack) {
        if ((running as? Running.Live)?.live === live) setRunning(Running.Idle)
    }

    /** The stack running's progress, map or stage, alone or a batch's. */
    internal fun setStack(stack: StackingState) {
        when (val now = running) {
            Running.Idle, is Running.Live -> Unit
            is Running.Stacking -> runningState.value = Running.Stacking(stack)
            is Running.Batch -> if (now.stack != null) runningState.value = now.copy(stack = stack)
        }
    }

    internal fun setSampleCopy(to: SampleCopy) {
        stateLog.debug { "sample: $sampleCopy → $to" }
        sampleCopyState.value = to
    }

    internal fun setOpening(to: Opening) {
        stateLog.debug { "opening: ${opening.logName} → ${to.logName}" }
        openingState.value = to
    }

    /**
     * The one place `adding` changes. The Add Frames page is in the Frames
     * page, which opens on the frames for it and closes after if it opened for it.
     */
    internal fun setAdding(to: Adding) {
        val was = adding
        if (was.name != to.name) stateLog.debug { "adding: ${was.name} → ${to.name}" }
        addingState.value = to
        val onFrames = panel is Panel.Sources || sidebar is Sidebar.Shown
        if (to.showsPage && screen == Screen.Stacking && !onFrames) {
            openSources(SourcesTab.FRAMES, byAdding = true)
        } else if (was.showsPage && !to.showsPage && (panel as? Panel.Sources)?.byAdding == true) {
            setViewingStack(landingStack)
            setPanel(Panel.Open)
        }
    }

    internal fun setDeleteUndo(to: DeleteUndo) {
        if (to == deleteUndo) return
        stateLog.debug { "delete undo: ${deleteUndo.name} → ${to.name}" }
        deleteUndoState.value = to
    }

    /** The photo, letting go of each result and picture it no longer holds (ADR-164); the viewer follows. */
    internal fun setPhoto(to: Latest<PhotoAsk, Photo>) {
        adjustPhotoChanging(to)
        val was = photo
        if (was.logName != to.logName) stateLog.debug { "photo: ${was.logName} → ${to.logName}" }
        photoState.value = to
        for (left in was.held) {
            if (to.held.none { it === left }) letGo(left)
        }
        viewer.photoChanged(was.shown, to.shown)
        paint.photoChanged(to.shown)
    }

    /** `result` is the one Stack is saving, which it lets go of itself. */
    internal fun isSaving(result: StackResult): Boolean =
        (running.stack?.stage as? StackingState.Stage.Saving)?.made === result

    /** `result` is the open Export sheet's, which lets go of it as it closes. */
    internal fun isExporting(result: StackResult): Boolean =
        (presented as? Presented.Export)?.sheet?.target?.result === result

    /** Its settings filled where it has none, the other methods' values kept (`MethodValues`). */
    internal fun setWorking(to: WorkingInfo) {
        val was = workingState.value
        workingState.value = methodValues.filled(to, settings)
        if (to.stack != was.stack) frames.setSorting(Sorting.Idle)
        if (to.stack != was.stack) frames.dropAdded() else followSplitOffer()
        if (to.list != was.list) frames.checkFiles()
        viewer.refresh()
    }

    internal fun emptyWorking() =
        WorkingInfo(newStackId(), null, ListInfo(emptyList(), emptyList(), Source.RAW, FrameOrder.NAME), null)

    /** A new, empty stack with the settings as they are. */
    internal fun newWorking(): WorkingInfo {
        val list = ListInfo(emptyList(), emptyList(), working.list.source, FrameOrder.NAME)
        return WorkingInfo(newStackId(), null, list, working.settings)
    }

    companion object {
        /** Longest side of the live map. */
        const val LIVE_SIDE: UInt = 1024u
        /** How long going to the background waits for the Library's writes. */
        private const val WRITTEN_TIMEOUT_MS: UInt = 20_000u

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

/**
 * The presentations that can show `AppModel.error`, in the order they
 * appeared: the window's root, then each sheet and dialog over it. Only
 * the topmost shows it, so an error raised inside a sheet is seen over the
 * sheet, and shown once.
 */
class ErrorAlertHosts {
    private var hosts by mutableStateOf(listOf<Any>())

    val top: Any? get() = hosts.lastOrNull()

    fun appeared(host: Any) {
        hosts = hosts.filter { it !== host } + host
    }

    fun disappeared(host: Any) {
        hosts = hosts.filter { it !== host }
    }
}
