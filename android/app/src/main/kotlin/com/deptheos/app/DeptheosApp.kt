package com.deptheos.app

import android.app.Application
import com.deptheos.app.model.AppModel

/** The process: it owns the one `AppModel`, which outlives every activity. */
class DeptheosApp : Application() {
    lateinit var model: AppModel
        private set

    override fun onCreate() {
        super.onCreate()
        model = AppModel(this)
        model.start()
    }

    /** Memory is short: the Library keeps only the thumbnails in view. */
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= TRIM_MEMORY_BACKGROUND) model.history.shedThumbnails()
    }
}
