package com.deptheos.app.model

import com.deptheos.app.engine.AppLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import uniffi.deptheos_ffi.EngineException

private val loadLog = AppLog("view")

/**
 * A request's number, in the order asked: a held one is replaced only by
 * a newer one, and a result lands only while the state holds its ticket.
 */
@JvmInline
value class Ticket(val number: Int) : Comparable<Ticket> {
    override fun compareTo(other: Ticket) = number.compareTo(other.number)
}

/** Numbers requests, the newest current, as the web's `latest()`. */
class Tickets {
    private var last = 0

    fun next(): Ticket = Ticket(++last)

    fun isCurrent(ticket: Ticket) = ticket.number == last

    /** What `read` answers, or `null` if nothing, or if a newer read was asked meanwhile. */
    suspend fun <T : Any> newest(read: suspend () -> T?): T? {
        val ticket = next()
        val answer = read() ?: return null
        return answer.takeIf { isCurrent(ticket) }
    }
}

interface LoadRequest {
    val ticket: Ticket
}

/** What a load makes, numbered by its request. */
interface LoadMade {
    val request: Ticket

    /** For the log: no file names. */
    val loadName: String get() = "loaded"
}

/**
 * Something shown that loads through a `LatestLoad`, one at a time and
 * only the newest. A load overtaken while it ran is held in place of the
 * one shown if it may stand in (`holds`) and is newer; one that `answers`
 * the request ends the loading.
 *
 * Lifecycle: none, loading (the request, with what it shows meanwhile),
 * loaded or failed (the request). Driven by a `LatestLoad`, landing each
 * load as `landing` says; its owner changes and logs it. Used for
 * `AppModel.photo`.
 *
 *     none, loaded, failed ──r asked──▶ loading(r, showing: what was shown, if it may stand in)
 *     loading(r, showing: a) ──an overtaken load lands, newer than a, that may stand in for r──▶ loading(r, showing: it)
 *     loading(r, _) ──s asked──▶ loading(s, showing: the same, if it may stand in)
 *     loading(r, _) ──r lands, or a load that answers r──▶ loaded
 *     loading(r, _) ──r lands with nothing──▶ failed(r)
 */
sealed interface Latest<out A : LoadRequest, out M : LoadMade> {
    data object None : Latest<Nothing, Nothing>
    data class Loading<A : LoadRequest, M : LoadMade>(override val asked: A, val showing: M?) : Latest<A, M>
    data class Loaded<M : LoadMade>(val value: M) : Latest<Nothing, M>
    data class Failed<A : LoadRequest>(val request: A) : Latest<A, Nothing>

    /** What is loaded, or while another loads, what is held. */
    val shown: M?
        get() = when (this) {
            is Loaded -> value
            is Loading -> showing
            None, is Failed -> null
        }

    val asked: A? get() = null

    /** Each value held, for letting go of what is no longer. */
    val held: List<M> get() = listOfNotNull(shown)

    /** For the log: no file names. */
    val logName: String
        get() = when (this) {
            None -> "none"
            is Loading -> if (showing == null) "loading" else "loading, the one before held"
            is Loaded -> value.loadName
            is Failed -> "failed"
        }
}

fun <A : LoadRequest> Latest<A, *>.waits(request: A): Boolean = asked?.ticket == request.ticket

/** Loading `request`, holding what is shown meanwhile where `keeps` says it may stand in. */
fun <A : LoadRequest, M : LoadMade> Latest<A, M>.asking(request: A, keeps: (M) -> Boolean = { true }): Latest<A, M> =
    Latest.Loading(request, shown?.takeIf(keeps))

/** Left before it landed: what it holds, loaded, else nothing. */
fun <A : LoadRequest, M : LoadMade> Latest<A, M>.abandoned(): Latest<A, M> = when (this) {
    is Latest.Loading -> showing?.let { Latest.Loaded(it) } ?: Latest.None
    else -> this
}

/** How a load lands. */
sealed interface Landing<out A : LoadRequest, out M : LoadMade> {
    data class Landed<A : LoadRequest, M : LoadMade>(val to: Latest<A, M>) : Landing<A, M>
    /** Overtaken, held while the newer one loads. */
    data class Held<A : LoadRequest, M : LoadMade>(val to: Latest<A, M>) : Landing<A, M>
    /** Overtaken or no longer awaited: changes nothing. */
    data object Dropped : Landing<Nothing, Nothing>
}

/**
 * Load `request` landing with `value` (`null`: nothing made): lands if
 * awaited, or if `value` `answers` the request awaited; overtaken, it is
 * held if `holds` lets it stand in and it is newer than the one held;
 * else dropped.
 */
fun <A : LoadRequest, M : LoadMade> Latest<A, M>.landing(
    request: A,
    value: M?,
    answers: (M, A) -> Boolean,
    holds: (M, A, A) -> Boolean,
): Landing<A, M> {
    if (this !is Latest.Loading) return Landing.Dropped
    if (asked.ticket == request.ticket) {
        return Landing.Landed(value?.let { Latest.Loaded(it) } ?: Latest.Failed(asked))
    }
    value ?: return Landing.Dropped
    if (answers(value, asked)) return Landing.Landed(Latest.Loaded(value))
    val newer = showing?.let { value.request > it.request } ?: true
    if (!holds(value, request, asked) || !newer) return Landing.Dropped
    return Landing.Held(Latest.Loading(asked, value))
}

/**
 * Runs one load at a time, and of those asked meanwhile only the newest,
 * so loads land in order. A load into a `Latest` checks, as it starts and
 * lands, that the state still awaits its `Ticket`, and lands as `landing`
 * says. Every viewer load goes through one, on the main thread.
 *
 * With `cancelsOvertaken`, a load running when a newer one is asked is
 * canceled if its state no longer awaits it, for loads too slow to wait
 * out (a render's picture).
 */
class LatestLoad(
    /** In the log. */
    val name: String,
    private val scope: CoroutineScope,
    private val cancelsOvertaken: Boolean = false,
) {
    /** `replaced`: told when a newer one takes its place before it starts. */
    private class Queued(val wanted: () -> Boolean, val replaced: () -> Unit, val load: suspend () -> Unit)

    private val tickets = Tickets()
    private var runner: Job? = null
    private var next: Queued? = null
    private var current: Queued? = null
    private var currentJob: Job? = null

    fun ticket(): Ticket = tickets.next()

    private fun run(queued: Queued) {
        val waiting = next
        next = queued
        waiting?.replaced?.invoke()
        if (runner != null) {
            if (cancelsOvertaken && current?.wanted?.invoke() == false) currentJob?.cancel()
            return
        }
        // Started once held, so the finally below can't run before it is.
        val started = scope.launch(start = CoroutineStart.LAZY) {
            try {
                while (true) {
                    val load = next ?: break
                    next = null
                    current = load
                    val job = launch {
                        try {
                            load.load()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Throwable) {
                            loadLog.error { "$name: a load failed: $e" }
                        }
                    }
                    currentJob = job
                    job.join()
                }
            } finally {
                current = null
                currentJob = null
                runner = null
            }
        }
        runner = started
        started.start()
    }

    /**
     * Load `request` into the `Latest` that `latest` reads and `set`
     * changes: skipped if no longer awaited as it starts; else `make`,
     * landing as `landing` says with `answers` and `holds`. `landed` is
     * told once it lands as awaited (`null` on failure); `release` is
     * handed what `make` made and nothing kept; `ended` is called last,
     * however the load went. A throw from `make` or as it lands is a
     * failed load, logged, and the loads after it still run.
     */
    fun <A : LoadRequest, M : LoadMade> load(
        request: A,
        latest: () -> Latest<A, M>,
        set: (Latest<A, M>) -> Unit,
        answers: (M, A) -> Boolean = { _, _ -> false },
        holds: (M, A, A) -> Boolean = { _, _, _ -> false },
        release: (M) -> Unit = {},
        landed: (M?) -> Unit = {},
        ended: () -> Unit = {},
        make: suspend () -> M?,
    ) {
        val number = request.ticket.number
        run(
            Queued(
                wanted = { latest().waits(request) },
                replaced = {
                    loadLog.debug { "$name $number skipped: overtaken" }
                    ended()
                },
            ) {
                try {
                    if (!latest().waits(request)) {
                        loadLog.debug { "$name $number skipped: overtaken" }
                        return@Queued
                    }
                    val value: M? = try {
                        make()
                    } catch (e: CancellationException) {
                        loadLog.debug { "$name $number stopped: overtaken" }
                        throw e
                    } catch (e: EngineException.Canceled) {
                        loadLog.debug { "$name $number canceled" }
                        if (latest().waits(request)) set(latest().abandoned())
                        return@Queued
                    } catch (e: Throwable) {
                        loadLog.error { "$name $number failed: $e" }
                        null
                    }
                    try {
                        when (val landing = latest().landing(request, value, answers, holds)) {
                            is Landing.Landed -> {
                                set(landing.to)
                                if (landing.to is Latest.Failed) loadLog.debug { "$name $number couldn't be made" }
                                landed(value)
                            }
                            is Landing.Held -> {
                                set(landing.to)
                                loadLog.debug { "$name $number overtaken: held while the newer one loads" }
                            }
                            Landing.Dropped -> {
                                value?.let(release)
                                loadLog.debug { "$name $number dropped: overtaken" }
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        // A failed load: what was made goes unless it is shown.
                        loadLog.error { "$name $number failed as it landed: $e" }
                        if (latest().waits(request)) set(Latest.Failed(request))
                        if (value != null && value !in latest().held) release(value)
                    }
                } finally {
                    ended()
                }
            },
        )
    }
}
