package com.deptheos.app.model

import androidx.annotation.MainThread
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * An engine answer kept with the key it was asked for, so a composable
 * reading it several times a frame asks once (ADR-143). A read with a new
 * key asks; until the answer lands the last one stands in where
 * `standsIn` allows, so nothing flickers. An answer lands only while its
 * key is still the one asked.
 *
 * Lifecycle: waiting (what stands in), asking (the key, its job, what
 * stands in) or answered (the key, the value). Changed only by `answer`
 * and the landing of the job it starts.
 *
 *     waiting(s), answered(j, v) ──k read──▶ asking(k, standing in: s or v)
 *     asking(j, t, s) ──k read──▶ asking(k, standing in: s), t canceled
 *     asking(k, _, _) ──k's answer lands──▶ answered(k, v)
 *     asking(k, _, s) ──no answer (failed)──▶ waiting(s), asked again at the next read
 */
@MainThread
class EngineMemo<K : Any, V : Any>(
    /** In the log. */
    private val name: String,
    private val scope: CoroutineScope,
    /** Whether the answer for the first key may stand in for the second. */
    private val standsIn: (K, K) -> Boolean = { _, _ -> true },
) {
    private sealed interface State<K, V> {
        class Waiting<K, V>(val standing: V?) : State<K, V>
        class Asking<K, V>(val key: K, val job: Job, val standing: V?) : State<K, V>
        class Answered<K, V>(val key: K, val value: V) : State<K, V>

        val name: String
            get() = when (this) {
                is Waiting -> "waiting"
                is Asking -> "asking"
                is Answered -> "answered"
            }
    }

    private var state: State<K, V> = State.Waiting(null)

    /** Counts the landings, so what read the answer reads it again. */
    private var landings by mutableIntStateOf(0)

    /** The answer for `key`: meanwhile the one standing in, `null` before any. `ask` is `null` with no answer. */
    fun answer(key: K, ask: suspend (K) -> V?): V? {
        landings
        val standing: V? = when (val now = state) {
            is State.Answered -> {
                if (now.key == key) return now.value
                now.value.takeIf { standsIn(now.key, key) }
            }
            is State.Asking -> {
                if (now.key == key) return now.standing
                now.job.cancel()
                now.standing
            }
            is State.Waiting -> now.standing
        }
        // Canceled, it lands nothing: a newer key is asked already.
        val job = scope.launch { land(key, ask(key)) }
        set(State.Asking(key, job, standing))
        return standing
    }

    private fun land(key: K, value: V?) {
        val asking = state as? State.Asking
        if (asking == null || asking.key != key) {
            stateLog.debug { "$name answer dropped: overtaken" }
            return
        }
        if (value == null) {
            set(State.Waiting(asking.standing))
            return
        }
        set(State.Answered(key, value))
        landings++
    }

    private fun set(to: State<K, V>) {
        stateLog.debug { "$name: ${state.name} → ${to.name}" }
        state = to
    }
}
