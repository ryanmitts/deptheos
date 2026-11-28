package com.deptheos.app.engine

import kotlinx.coroutines.CancellationException
import uniffi.deptheos_ffi.Request

/**
 * `call` under this request, canceled with the coroutine awaiting it. A
 * coroutine's cancel drops the bridge's future but doesn't stop the
 * engine's work on its own (ADR-143); this cancels the request too.
 */
suspend fun <T> Request.ask(call: suspend (Request) -> T): T =
    try {
        call(this)
    } catch (e: CancellationException) {
        cancel()
        throw e
    }
