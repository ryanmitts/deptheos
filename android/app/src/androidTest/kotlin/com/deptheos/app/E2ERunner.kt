package com.deptheos.app

import android.os.Bundle
import androidx.test.runner.AndroidJUnitRunner
import com.deptheos.app.model.E2E
import java.io.File

/**
 * The app's test runner: with `-e e2e DIR` (`script/e2e-android.sh`), it
 * hands the end-to-end run in DIR to the app (`model/E2E.kt`) before the
 * app starts, as iOS's test sets the app's launch environment. DIR, in
 * the app's cache, holds `case.json` (`e2e-check case NAME --android`),
 * `frames/<set>` and `exports`. Without it, the tests run as AndroidJUnitRunner runs them.
 */
class E2ERunner : AndroidJUnitRunner() {
    override fun onCreate(arguments: Bundle) {
        arguments.getString("e2e")?.let { dir ->
            val root = File(dir)
            val frames = File(root, "frames").listFiles { f -> f.isDirectory }?.singleOrNull()
                ?: error("$dir/frames holds no one folder of frames")
            E2E.handedOver = E2E.Run(frames, File(root, "case.json").readText(), File(root, "exports"))
        }
        super.onCreate(arguments)
    }
}
