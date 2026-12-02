package com.deptheos.app

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.deptheos.app.engine.AndroidFrameDecoder
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import uniffi.deptheos_ffi.Algorithm
import uniffi.deptheos_ffi.AlignMode
import uniffi.deptheos_ffi.BundledSample
import uniffi.deptheos_ffi.DisplayImage
import uniffi.deptheos_ffi.Engine
import uniffi.deptheos_ffi.FrameOrder
import uniffi.deptheos_ffi.PictureOf
import uniffi.deptheos_ffi.RawBackend
import uniffi.deptheos_ffi.Request
import uniffi.deptheos_ffi.StackObserver
import uniffi.deptheos_ffi.StackPhase
import uniffi.deptheos_ffi.StackProgress
import uniffi.deptheos_ffi.StackSettings
import uniffi.deptheos_ffi.defaultPreferences
import uniffi.deptheos_ffi.sampleFolder

/** The engine on the phone through the Kotlin bindings, as the app drives it. */
@RunWith(AndroidJUnit4::class)
class EngineTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    /** The sample's frames from the APK's assets, as files the engine can read. */
    private fun unpacked(folder: String): File {
        val to = File(context.cacheDir, "bundled/$folder").apply { mkdirs() }
        for (name in context.assets.list(folder).orEmpty()) {
            val file = File(to, name)
            if (!file.exists()) {
                context.assets.open("$folder/$name").use { from ->
                    file.outputStream().use { from.copyTo(it) }
                }
            }
        }
        return to
    }

    @Test
    fun theEngineStartsAndStacksTheSample() = runBlocking {
        // A Library of its own: the app's engine holds the phone's (ADR-140).
        val files = File(context.cacheDir, "EngineTest").apply {
            deleteRecursively()
            mkdirs()
        }
        val engine = Engine.start(
            AndroidFrameDecoder(), File(files, "Library").path, files.path, "en",
        )
        val bundled = unpacked(sampleFolder(BundledSample.HORNET))
        val copied = engine.copySample(
            Request.lasting(), BundledSample.HORNET, bundled.path,
            File(files, "Imports").path, files.usableSpace.toULong(),
        )
        val frames = File(copied.folder).listFiles()!!.map { it.path }.sorted()
        assertEquals(66, frames.size)

        val phases = mutableListOf<StackPhase>()
        val observer = object : StackObserver {
            override fun progress(progress: StackProgress) {
                synchronized(phases) { phases += progress.phase }
            }
            override fun liveMap(image: DisplayImage) {}
        }
        val settings = StackSettings(
            algorithm = Algorithm.Pyramid(smoothness = 4f),
            align = true,
            alignMethod = AlignMode.ECC,
            crop = true,
            rawDecoder = RawBackend.LIB_RAW,
        )
        val started = System.nanoTime()
        val result = engine.stack(
            frames, FrameOrder.NAME, settings, defaultPreferences().alignment, defaultPreferences().stacking, 1024u,
            Request.lasting(), observer,
        )
        val seconds = (System.nanoTime() - started) / 1e9
        Log.i("EngineTest", "stacked ${frames.size} frames: ${result.width()}×${result.height()} in $seconds s")

        assertTrue(result.width() > 1000u && result.height() > 1000u)
        assertTrue(StackPhase.COMPLETED in phases)
        val shown = result.picture(Request.lasting(), PictureOf.Display, 1024u)!!.base!!
        assertEquals(shown.width.toInt() * shown.height.toInt() * 4, shown.pixels.size)
        assertTrue("an opaque picture", shown.pixels.indices.step(4).all { shown.pixels[it + 3] == (-1).toByte() })
    }
}
