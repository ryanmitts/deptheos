package com.deptheos.app.engine

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.Closeable
import java.io.EOFException
import java.io.File
import java.io.FileDescriptor
import java.io.FileNotFoundException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.util.concurrent.ConcurrentHashMap
import uniffi.deptheos_ffi.FrameOpener
import uniffi.deptheos_ffi.FrameOpening
import uniffi.deptheos_ffi.installFrameOpener

private val log = AppLog("files")

/**
 * Opening a frame to read, for the engine and the app's own decoder alike
 * (ADR-174). A link in a folder's mirror (`model/Bookmarks.kt`) opens
 * through its document, a descriptor of its own each time: shared storage
 * refuses the link opened again by path. Any other frame opens by its path.
 * Thread-safe: the engine calls it from its threads.
 */
object FrameFiles {
    /** A link's document, and the mirror build that made the link. */
    private class Document(val uri: Uri, val build: Long)

    /** By link path, as the mirror made it and as the engine resolves it. */
    private val documents = ConcurrentHashMap<String, Document>()

    @Volatile
    private var resolver: ContentResolver? = null

    /** Every frame the engine reads opens here from now on. Before the engine starts. */
    fun install(context: Context) {
        resolver = context.applicationContext.contentResolver
        installFrameOpener(Opener)
    }

    /** `link`, of mirror build `build`, reads `uri`. Blocking: resolves the link's folder. */
    fun add(link: File, uri: Uri, build: Long) {
        val document = Document(uri, build)
        for (key in keys(link)) documents[key] = document
    }

    /** `link` no longer reads its document, unless a later build's took it. */
    fun remove(link: File, build: Long) {
        for (key in keys(link)) documents.computeIfPresent(key) { _, it -> it.takeUnless { it.build == build } }
    }

    /** The frame at `path` opened to read. Throws `FileNotFoundException` when it can't be. */
    fun open(path: String): ParcelFileDescriptor {
        val uri = document(path) ?: return ParcelFileDescriptor.open(File(path), ParcelFileDescriptor.MODE_READ_ONLY)
        val resolver = resolver ?: throw FileNotFoundException("no resolver")
        return resolver.openFileDescriptor(uri, "r") ?: throw FileNotFoundException("no descriptor")
    }

    /** The frame at `path` for reads at any offset. */
    fun input(path: String): FrameInput = FrameInput(open(path))

    private fun document(path: String): Uri? {
        documents[path]?.let { return it.uri }
        // The engine names a root by its resolved path (ADR-145).
        if (!path.contains("/app_Folders/")) return null
        return documents[resolved(File(path))]?.uri
    }

    private fun keys(link: File): Set<String> = setOf(link.path, resolved(link))

    /** `link` in its folder's resolved path: the link itself is never followed. */
    private fun resolved(link: File): String = File(link.parentFile?.canonicalPath ?: "", link.name).path

    /** The engine's opener: a mirror's link through its document, every other path left to it. */
    private object Opener : FrameOpener {
        // Nothing may throw out of here: the bridge's method returns no error.
        override fun openToRead(path: String): FrameOpening {
            return try {
                if (document(path) == null) return FrameOpening.NotMine
                FrameOpening.Opened(open(path).detachFd())
            } catch (e: FileNotFoundException) {
                FrameOpening.Missing
            } catch (e: Exception) {
                log.info { "a frame couldn't be opened: ${e.javaClass.simpleName}" }
                FrameOpening.Failed(e.javaClass.simpleName)
            }
        }
    }
}

/**
 * A frame read at any offset through its own descriptor, as
 * `RandomAccessFile` reads a path: big-endian numbers, `filePointer`
 * moved by each read.
 */
class FrameInput(private val descriptor: ParcelFileDescriptor) : Closeable {
    private val channel = ParcelFileDescriptor.AutoCloseInputStream(descriptor).channel

    var filePointer = 0L
        private set

    fun length(): Long = channel.size()

    fun seek(at: Long) {
        filePointer = at
    }

    /** Up to `into`'s size; -1 at the end. */
    fun read(into: ByteArray): Int {
        val got = channel.read(ByteBuffer.wrap(into), filePointer)
        if (got > 0) filePointer += got
        return got
    }

    fun readFully(into: ByteArray) {
        val buffer = ByteBuffer.wrap(into)
        while (buffer.hasRemaining()) {
            val got = channel.read(buffer, filePointer)
            if (got < 0) throw EOFException()
            filePointer += got
        }
    }

    fun readUnsignedByte(): Int = number(1).get().toInt() and 0xFF

    fun readUnsignedShort(): Int = number(2).short.toInt() and 0xFFFF

    fun readInt(): Int = number(4).int

    fun readLong(): Long = number(8).long

    /** The bytes from `at` on, sharing this input's descriptor; closing it closes this input. */
    fun stream(at: Long): InputStream = Channels.newInputStream(channel.position(at))

    /** The descriptor at its start, for a platform decoder that reads from its offset; still this input's. */
    fun descriptorAtStart(): FileDescriptor {
        channel.position(0)
        return descriptor.fileDescriptor
    }

    override fun close() = channel.close()

    private fun number(size: Int): ByteBuffer = ByteBuffer.wrap(ByteArray(size).also(::readFully))
}
