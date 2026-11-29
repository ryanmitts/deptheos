package com.deptheos.app.model

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.annotation.MainThread
import androidx.compose.runtime.snapshotFlow
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.deptheos.app.ContinuedWorkService
import com.deptheos.app.R
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.launch
import uniffi.deptheos_ffi.StackPhase

/**
 * Work the person started that outlasts the screen: a stack, a batch or an
 * export, as the ongoing notification shows it.
 */
data class LongWork(
    val kind: Kind,
    val title: String,
    /** The progress line under the title. */
    val line: String?,
    /** 0 to 100; `null` while it can't tell. */
    val percent: Int?,
    /** Whether Cancel can stop it now: not a render being saved. */
    val cancelable: Boolean,
) {
    sealed interface Kind {
        data object Stack : Kind
        data object Batch : Kind
        data class Export(val sheet: ExportSheetModel) : Kind
        /** A run this file has no line for: it is kept alive, with no Cancel. */
        data object Other : Kind
    }
}

/**
 * What runs that the process must outlive the screen for, read from the
 * model's state: `running`, else an export being written or copied. A new
 * `Running` is covered (as `Kind.Other`) until it has a line here.
 */
val AppModel.longWork: LongWork?
    get() {
        val run = running
        if (run is Running.Stacking) return stackWork(run.stack)
        if (run is Running.Batch) return batchWork(run)
        if (run !is Running.Idle) return LongWork(LongWork.Kind.Other, string(R.string.continued_working), null, null, false)
        val sheet = (presented as? Presented.Export)?.sheet ?: return null
        val title = string(R.string.continued_exporting)
        return when (val send = sheet.send) {
            is ExportSheetModel.Send.Writing -> LongWork(LongWork.Kind.Export(sheet), title, null, null, true)
            is ExportSheetModel.Send.Copying -> LongWork(LongWork.Kind.Export(sheet), title, send.file.name, null, true)
            else -> null
        }
    }

/** The batch's name over the engine's "Batch 2 of 14 · …", the whole run's bar; Cancel unless a render is being saved. */
private fun AppModel.batchWork(run: Running.Batch): LongWork {
    val saving = run.stack?.stage is StackingState.Stage.Saving
    val percent = run.fraction?.let { (it.coerceIn(0.0, 1.0) * 100).toInt() }
    return LongWork(LongWork.Kind.Batch, run.run.title, run.run.progress, percent, !saving)
}

/** "Aligning and stacking 12 of 66", as Stacking's progress row says it. */
private fun AppModel.stackWork(stack: StackingState): LongWork {
    val title = string(R.string.continued_stacking, named(stackName))
    val stage = stack.stage
    if (stage is StackingState.Stage.Saving) {
        return LongWork(LongWork.Kind.Stack, title, string(R.string.progress_saving), null, false)
    }
    val progress = (stage as StackingState.Stage.Stacking).progress
    val step = string(
        when (progress.phase) {
            StackPhase.STARTED -> R.string.progress_started
            StackPhase.ALIGNING -> R.string.progress_aligning
            StackPhase.FINALIZING -> R.string.progress_finalizing
            StackPhase.REVERSED -> R.string.progress_reversed
            StackPhase.BLENDING -> R.string.progress_blending
            StackPhase.COMPLETED -> R.string.progress_completed
        },
    )
    val (current, total) = progress.current.toInt() to progress.total.toInt()
    val line = if (current > 0 && total > 0) string(R.string.progress_count, step, current, total) else step
    val percent = (stack.fraction.coerceIn(0.0, 1.0) * 100).toInt()
    return LongWork(LongWork.Kind.Stack, title, line, percent, true)
}

/**
 * The foreground service that keeps the process alive while long work
 * runs (`ContinuedWorkService`), its notification showing the work's
 * progress and Cancel, as iOS's `Model/ContinuedWork.swift` (ADR-173). It
 * follows `AppModel.longWork` and owns none of the work: the model starts
 * and stops it, and Cancel and the system's timeout stop it through the
 * model.
 *
 * Lifecycle: `state` is off, starting (the service asked for), held (the
 * service in the foreground), ending (the work ended before the service
 * started) or lapsed (the system refused or took back its time; the work
 * goes on without until it ends, or a timed-out batch resumes in front). Changed only by this class's methods,
 * on the main thread, as `longWork` changes and the service calls back.
 *
 *     off ──work starts──▶ starting ──the service started──▶ held ──work ends──▶ off
 *     starting ──work ends──▶ ending ──the service started──▶ off, the service stopped
 *     ending ──work starts──▶ starting
 *     starting, held ──the system refused or ended the service──▶ lapsed ──work ends──▶ off
 *     held ──the system's time ran out──▶ lapsed, the work stopped with why
 *     lapsed ──a timed-out batch resumes in front──▶ starting
 */
@MainThread
class ContinuedWork(private val context: Context, private val model: AppModel) {
    sealed interface State {
        data object Off : State
        data class Starting(val work: LongWork) : State
        data class Held(val service: ContinuedWorkService, val work: LongWork) : State
        data object Ending : State
        data class Lapsed(val why: Lapse) : State

        val logName: String
            get() = when (this) {
                Off -> "off"
                is Starting -> "starting"
                is Held -> "held"
                Ending -> "ending"
                is Lapsed -> "lapsed (${why.name.lowercase()})"
            }
    }

    enum class Lapse { REFUSED, ENDED, TIMED_OUT }

    var state: State = State.Off
        private set

    /** Shows the system's question for notifications; set by the window while it is up. */
    var askNotifications: (() -> Unit)? = null

    /** Asked once a launch, at the first long work; the system stops asking after a second refusal. */
    private var askedNotifications = false

    /** The work now, as last read. */
    private var work: LongWork? = null

    /** Follow the model's long work from now. */
    fun start() {
        NotificationManagerCompat.from(context).createNotificationChannel(
            NotificationChannelCompat.Builder(CHANNEL, NotificationManagerCompat.IMPORTANCE_LOW)
                .setName(context.getString(R.string.continued_channel))
                .setDescription(context.getString(R.string.continued_channel_description))
                .setShowBadge(false)
                .build(),
        )
        model.launch {
            snapshotFlow { model.longWork }.conflate().collect { now ->
                changed(now)
                // The system drops a notification's updates that come faster.
                if (now != null) delay(UPDATE_MS)
            }
        }
    }

    private fun changed(now: LongWork?) {
        val was = work
        work = now
        when (val at = state) {
            State.Off, State.Ending -> if (now != null) begin(now)
            is State.Starting -> if (now == null) setState(State.Ending) else setState(State.Starting(now))
            is State.Held -> if (now == null) {
                setState(State.Off)
                at.service.end()
            } else if (now != was) {
                setState(State.Held(at.service, now))
                post(now)
            }
            is State.Lapsed -> if (now == null) setState(State.Off)
        }
    }

    private fun begin(now: LongWork) {
        if (!askedNotifications && !notificationsAllowed()) {
            askedNotifications = true
            askNotifications?.invoke()
        }
        setState(State.Starting(now))
        try {
            ContextCompat.startForegroundService(context, Intent(context, ContinuedWorkService::class.java))
        } catch (e: IllegalStateException) {
            // Started from the background, which the system refuses.
            stateLog.info { "continued work: refused: ${e.message}" }
            setState(State.Lapsed(Lapse.REFUSED))
        }
    }

    /** The service is in the foreground; `false` if it should stop at once. */
    internal fun started(service: ContinuedWorkService): Boolean = when (val at = state) {
        is State.Starting -> {
            setState(State.Held(service, at.work))
            true
        }
        is State.Held -> at.service === service
        State.Ending -> {
            setState(State.Off)
            false
        }
        State.Off, is State.Lapsed -> false
    }

    /** The notification for the service's start: the work now, else the generic one. */
    internal fun notification() = ContinuedWorkService.notification(
        context,
        (state as? State.Starting)?.work ?: work ?: LongWork(LongWork.Kind.Other, context.getString(R.string.continued_working), null, null, false),
    )

    /** The system wouldn't put the service in the foreground. */
    internal fun refused(why: Exception) {
        stateLog.info { "continued work: the service was refused: ${why.message}" }
        if (state is State.Starting || state is State.Held) setState(State.Lapsed(Lapse.REFUSED))
    }

    /** The service ended without this class ending it. */
    internal fun gone(service: ContinuedWorkService) {
        val at = state as? State.Held ?: return
        if (at.service === service) setState(State.Lapsed(Lapse.ENDED))
    }

    /** The notification's Cancel: the work stops as Cancel in the app stops it. */
    internal fun cancel() {
        val now = (state as? State.Held)?.work ?: return
        if (!now.cancelable) return
        stateLog.debug { "continued work: Cancel from the notification" }
        when (val kind = now.kind) {
            LongWork.Kind.Stack, LongWork.Kind.Batch -> model.cancelStack()
            is LongWork.Kind.Export -> model.exports.close(kind.sheet)
            LongWork.Kind.Other -> Unit
        }
    }

    /**
     * The system took back its time (Android 15's limit for the service's
     * type): the work stops and says why, and the service stops at once,
     * as the system asks.
     */
    internal fun timedOut(service: ContinuedWorkService) {
        val at = state as? State.Held
        if (at == null || at.service !== service) return service.end()
        setState(State.Lapsed(Lapse.TIMED_OUT))
        service.end()
        val now = at.work
        when (val kind = now.kind) {
            LongWork.Kind.Stack -> if (now.cancelable) {
                model.cancelStack()
                model.error = ErrorMessage(null, model.string(R.string.continued_stack_expired))
            }
            // As iOS: the batch pauses, and goes on once the app is in front again.
            LongWork.Kind.Batch -> {
                model.pauseBatch()
                resumeInFront()
            }
            is LongWork.Kind.Export -> {
                model.exports.close(kind.sheet)
                model.error = ErrorMessage(null, model.string(R.string.continued_export_expired))
            }
            // A run with no line here goes on without the service.
            LongWork.Kind.Other -> Unit
        }
    }

    /** A paused batch resumed, and the service started again, the next time the app comes to the front. */
    private fun resumeInFront() {
        val lifecycle = ProcessLifecycleOwner.get().lifecycle
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                lifecycle.removeObserver(this)
                stateLog.debug { "continued work: in front again, the batch resumed" }
                model.resumeBatch()
                // The batch never ends between stacks, so its service starts again here.
                val now = work
                if (state is State.Lapsed && now != null) begin(now)
            }
        })
    }

    /** The answer to the system's question: granted, the notification shows from now. */
    fun notificationsAnswered(granted: Boolean) {
        stateLog.debug { "continued work: notifications ${if (granted) "allowed" else "refused"}" }
        val held = state as? State.Held ?: return
        if (granted) post(held.work)
    }

    private fun post(work: LongWork) {
        if (!notificationsAllowed()) return
        // Allowed just above; refused meanwhile, it throws.
        try {
            NotificationManagerCompat.from(context).notify(ContinuedWorkService.NOTIFICATION, ContinuedWorkService.notification(context, work))
        } catch (e: SecurityException) {
            stateLog.info { "continued work: notification refused: ${e.message}" }
        }
    }

    private fun notificationsAllowed(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    private fun setState(to: State) {
        if (to.logName != state.logName) stateLog.debug { "continued work: ${state.logName} → ${to.logName}" }
        state = to
    }

    companion object {
        const val CHANNEL = "continued"
        private const val UPDATE_MS = 500L
    }
}
