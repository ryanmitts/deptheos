package com.deptheos.app.model

import android.content.Context
import android.os.storage.StorageManager
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import androidx.datastore.preferences.preferencesDataStoreFile
import com.deptheos.app.engine.AppLog
import com.deptheos.app.engine.Blocking
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val log = AppLog("files")

/**
 * Where the app keeps its files, all in its own storage: the Library, the
 * frames copied in (Imports), the camera's bursts (Captures) and the
 * bundled samples unpacked from the APK (ADR-173).
 */
class AppFiles(private val context: Context) {
    /** The app's own folder, which the engine keeps its state under. */
    val app: File = context.filesDir

    /** The Library (ADR-140); the engine takes `library.lock` in it. */
    val library: File get() = File(app, "Library")

    /** Frames copied into Deptheos: a sample's, the Photo Picker's, a share's and a folder's copy. */
    val imports: File get() = File(app, "Imports").apply { mkdirs() }

    /** Copies on their way into Imports, under the name each will take; only ever unfinished. */
    private val importing: File get() = File(app, "Importing").apply { mkdirs() }

    /** The camera's bursts, a folder each (ADR-162): the frames' only copy, so a transfer to a new phone takes them. */
    val captures: File get() = File(app, "Captures").apply { mkdirs() }

    /** The app's preferences (`AppPreferences`). */
    val preferences: File
        get() = if (app == context.filesDir) context.preferencesDataStoreFile("preferences") else File(app, "preferences.preferences_pb")

    /**
     * A new copy in Imports, made whole before it is used: written into
     * `part` in Importing, then renamed to `folder` (`Import.commit`), so a
     * copy stopped or cut short never leaves half a folder to be listed.
     * `named` for a folder's copy, which names its stack as the original
     * would; else "Import" and the time. Blocking.
     */
    fun newImport(named: String? = null): Import {
        val name = named ?: SimpleDateFormat("'Import' yyyy-MM-dd HH.mm.ss", Locale.US).format(Date())
        val (root, staging) = imports to importing
        var n = 1
        while (true) {
            val candidate = if (n == 1) name else "$name $n"
            val folder = File(root, candidate)
            val part = File(staging, candidate)
            if (!folder.exists() && !part.exists()) {
                if (part.mkdirs()) return Import(folder, part)
                throw IOException("a folder couldn't be made in Imports")
            }
            n += 1
        }
    }

    /** A copy on its way into Imports: `part` until committed as `folder`. */
    data class Import(val folder: File, val part: File) {
        /**
         * `name` in the copy, numbered when taken (two cameras' DSC_0001.JPG).
         * Another app gives the name, so only its last component is used;
         * `null` when none is left or it would land outside the copy. In
         * the copy's folder `inside` ("" for its top), likewise kept in it.
         */
        fun unusedName(name: String, inside: String = ""): File? {
            val leaf = name.substringAfterLast('/').takeUnless { it.isBlank() || it == "." || it == ".." } ?: return null
            val folder = if (inside.isEmpty()) part else File(part, inside)
            if (!folder.canonicalFile.startsWith(part.canonicalFile)) return null
            val dot = leaf.lastIndexOf('.')
            val (stem, ext) = if (dot > 0) leaf.substring(0, dot) to leaf.substring(dot) else leaf to ""
            var file = File(folder, leaf)
            var n = 2
            while (file.exists()) {
                file = File(folder, "$stem $n$ext")
                n += 1
            }
            return file.takeIf { it.canonicalFile.parentFile == folder.canonicalFile }
        }

        /**
         * The copy is whole: renamed into place, its listing synced before
         * and Imports' after, so a power loss never leaves a folder named
         * whole without its files. `false` when it couldn't be renamed.
         */
        fun commit(): Boolean {
            sync(part)
            if (!part.renameTo(folder)) return false
            folder.parentFile?.let(::sync)
            return true
        }

        /** Stopped or empty: what was copied goes. */
        fun discard() {
            part.deleteRecursively()
        }

        /** Committed if `keep` and it can be, else discarded; whether it was committed. Blocking. */
        fun commitOrDiscard(keep: Boolean): Boolean {
            if (keep && commit()) return true
            discard()
            return false
        }

        val isEmpty: Boolean get() = part.listFiles().isNullOrEmpty()
    }

    /**
     * Copies an earlier launch left unfinished. Only Importing: a folder in
     * Imports is whole whatever its name. Blocking; nothing copies at launch.
     */
    fun sweepParts() {
        importing.listFiles()?.forEach { it.deleteRecursively() }
    }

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

    private companion object {
        /** A folder's entries written to the disk. Best effort: a failure is logged. */
        fun sync(folder: File) {
            try {
                val fd = Os.open(folder.path, OsConstants.O_RDONLY, 0)
                try {
                    Os.fsync(fd)
                } finally {
                    Os.close(fd)
                }
            } catch (e: ErrnoException) {
                log.debug { "a folder couldn't be synced: ${e.errno}" }
            }
        }
    }
}
