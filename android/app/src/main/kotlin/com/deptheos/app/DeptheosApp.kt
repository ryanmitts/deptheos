package com.deptheos.app

import android.app.Application
import com.deptheos.app.engine.MemoryPressure
import com.deptheos.app.model.AppModel
import com.deptheos.app.model.ContinuedWork

/**
 * The process: it owns the one `AppModel`, which outlives every activity,
 * the service that keeps it alive while long work runs (`ContinuedWork`)
 * and its answer to memory pressure (`MemoryPressure`).
 */
class DeptheosApp : Application() {
    lateinit var model: AppModel
        private set
    lateinit var continued: ContinuedWork
        private set

    override fun onCreate() {
        super.onCreate()
        model = AppModel(this)
        continued = ContinuedWork(this, model)
        registerComponentCallbacks(MemoryPressure(model))
        model.start()
        continued.start()
    }
}
