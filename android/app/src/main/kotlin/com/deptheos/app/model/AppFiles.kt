package com.deptheos.app.model

import android.content.Context
import android.os.storage.StorageManager
import com.deptheos.app.engine.Blocking
import java.io.File

/**
 * Where the app keeps its files, all in its own storage: the Library, the
 * frames copied in (Imports) and the bundled samples unpacked from the
 * APK (ADR-173).
 */
class AppFiles(private val context: Context) {
    /** The Library (ADR-140); the engine takes `library.lock` in it. */
    val library: File get() = File(context.filesDir, "Library")

    /** The app's own folder, which the engine keeps its state under. */
    val app: File get() = context.filesDir

    /** Frames copied into Deptheos: a sample's, and later a picker's. */
    val imports: File get() = File(context.filesDir, "Imports").apply { mkdirs() }

    /** Bytes the app may write where it keeps its files, the system's cache it can clear counted in. */
    suspend fun free(): Long = Blocking.run {
        val storage = context.getSystemService(StorageManager::class.java)
        storage.getAllocatableBytes(storage.getUuidForPath(context.filesDir))
    }

    /**
     * The APK's `folder` of assets as files the engine can read, unpacked
     * once: whole into a temporary folder, then renamed, so a launch cut
     * short never leaves half a sample to be reused.
     */
    suspend fun unpacked(folder: String): File = Blocking.run {
        val root = File(context.cacheDir, "bundled").apply { mkdirs() }
        val to = File(root, folder)
        if (to.isDirectory) return@run to
        val part = File(root, "$folder.part").apply { deleteRecursively(); mkdirs() }
        for (name in context.assets.list(folder).orEmpty()) {
            context.assets.open("$folder/$name").use { from ->
                File(part, name).outputStream().use { from.copyTo(it) }
            }
        }
        check(part.renameTo(to)) { "the sample couldn't be unpacked" }
        to
    }
}
