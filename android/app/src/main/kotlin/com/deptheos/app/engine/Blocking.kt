package com.deptheos.app.engine

import android.os.Process
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext

/**
 * The app's own blocking work (copying assets and files, a folder's
 * listing, decoding a thumbnail): two lanes of threads, never the main
 * thread and never the engine's (ADR-173). The engine's calls are the
 * bridge's suspend functions and need none of this.
 */
object Blocking {
    /** What the user waits for. */
    private val interactive = lane("blocking", 2, Process.THREAD_PRIORITY_DEFAULT)

    /** Thumbnails and copies, behind what the user waits for. */
    private val background = lane("blocking-background", 2, Process.THREAD_PRIORITY_BACKGROUND)

    /** `work` on a lane; a canceled caller stops waiting, not the work. */
    suspend fun <T> run(urgent: Boolean = true, work: () -> T): T =
        withContext(if (urgent) interactive else background) { work() }

    /**
     * An engine call whose result is large (a picture's tiles), awaited on
     * a lane so the bridge copies it out there, not on the main thread.
     */
    suspend fun <T> await(urgent: Boolean = true, call: suspend () -> T): T =
        withContext(if (urgent) interactive else background) { call() }

    /** A scope on the background lane, for a library that runs its own coroutines (DataStore). */
    fun backgroundScope(): CoroutineScope = CoroutineScope(SupervisorJob() + background)

    private fun lane(name: String, threads: Int, priority: Int): CoroutineDispatcher {
        val count = AtomicInteger()
        val factory = ThreadFactory { runnable ->
            val body = Runnable {
                Process.setThreadPriority(priority)
                runnable.run()
            }
            // The engine's stack size (ADR-143), for a decoder's deep calls.
            Thread(null, body, "$name-${count.getAndIncrement()}", STACK_SIZE).apply { isDaemon = true }
        }
        return Executors.newFixedThreadPool(threads, factory).asCoroutineDispatcher()
    }

    private const val STACK_SIZE = 8L shl 20
}
