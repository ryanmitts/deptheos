package com.deptheos.app.model

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.system.Os
import androidx.annotation.MainThread
import androidx.core.net.toUri
import com.deptheos.app.engine.AppLog
import com.deptheos.app.engine.Blocking
import com.deptheos.app.engine.FrameFiles
import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import uniffi.deptheos_ffi.BookmarkResolution
import uniffi.deptheos_ffi.RootInfo
import uniffi.deptheos_ffi.isFrame

private val log = AppLog("files")

/**
 * A root's bookmark on Android (ADR-145, ADR-173): the folder's tree URI,
 * whose read grant is persisted, kept by the engine as the app's own
 * bytes, the URI's string in UTF-8.
 */
object TreeBookmark {
    fun of(tree: Uri): ByteArray = tree.toString().toByteArray(Charsets.UTF_8)

    /** `null` for bytes that aren't a tree URI. */
    fun uri(bytes: ByteArray): Uri? =
        String(bytes, Charsets.UTF_8).toUri().takeIf { it.scheme == "content" && DocumentsContract.isTreeUri(it) }
}

/**
 * A folder's frames as paths the engine reads: a link per frame, in the
 * app's own storage outside the Library (`app_Folders`), to a descriptor
 * the app holds open (`/proc/self/fd/…`), since a content URI never
 * reaches the engine (ADR-173). A link is listed and sized by its path but
 * read through its document (`engine/FrameFiles.kt`, ADR-174). The folder
 * is named after the picked one, under a key of its tree URI, so its path
 * is the same each launch and the engine's root stays where it was.
 */
class Mirror private constructor(
    val folder: File,
    private val held: List<ParcelFileDescriptor>,
    private val links: List<File>,
    /** The build's order: of two mirrors of one folder, the later one's links are the folder's. */
    val made: Long,
) {
    val frames: Int get() = held.size

    /**
     * Its own links go first, so none outlives its descriptor (whose
     * number the process reuses); a later mirror's links in the folder
     * stay.
     */
    fun close() {
        for (link in links) FrameFiles.remove(link, made)
        for ((link, descriptor) in links.zip(held)) {
            try {
                if (Os.readlink(link.path) == target(descriptor)) Files.deleteIfExists(link.toPath())
            } catch (e: Exception) {
                // Gone already, or replaced by a later mirror's build.
            }
        }
        for (descriptor in held) {
            try {
                descriptor.close()
            } catch (e: IOException) {
                log.debug { "a frame's descriptor didn't close: ${e.message}" }
            }
        }
    }

    /** Why a folder couldn't be read where it is. */
    enum class Why {
        /** Its grant is gone: forgotten in Settings, or taken back by the system. */
        NO_PERMISSION,

        /** Its card or drive isn't mounted. */
        NOT_MOUNTED,

        /** Its provider listed nothing, or its first frame couldn't be read. */
        UNREADABLE,

        /** It didn't answer in time. */
        TIMED_OUT,
    }

    sealed interface Outcome {
        data class Built(val mirror: Mirror) : Outcome
        data class Failed(val why: Why) : Outcome
    }

    companion object {
        /** Where every mirror is: outside `filesDir`, so the engine keeps it as a root with its bookmark. */
        fun base(context: Context): File = context.getDir("Folders", Context.MODE_PRIVATE)

        /** Where `tree`'s mirror is, for its folder's `name`. */
        fun folder(context: Context, tree: Uri, name: String): File = File(File(base(context), key(tree)), safe(name))

        /**
         * Build `tree`'s mirror: list its folder, open each frame's
         * descriptor and link to it, then check that the first frame reads
         * as the engine will read it, through `FrameFiles`. Blocking.
         */
        fun build(context: Context, tree: Uri): Outcome {
            if (!Documents.granted(context, tree)) return Outcome.Failed(Why.NO_PERMISSION)
            val volume = Documents.volume(tree)
            if (volume != null && volume != "primary" && volume != "home" && !FileSource.mounted(context, volume)) {
                return Outcome.Failed(Why.NOT_MOUNTED)
            }
            val opened = mutableListOf<ParcelFileDescriptor>()
            val links = mutableListOf<File>()
            val made = builds.incrementAndGet()
            try {
                val name = Documents.describe(context, Documents.treeDocument(tree))?.first ?: return Outcome.Failed(Why.UNREADABLE)
                val folder = folder(context, tree, name)
                // A rename leaves the old name's folder beside it.
                folder.parentFile?.listFiles()?.filter { it.name != folder.name }?.forEach { clear(it, keep = false) }
                folder.mkdirs()
                clear(folder)
                val frames = Documents.children(context, tree).filter { !it.isFolder && isFrame(it.name) }
                var first: File? = null
                for (frame in frames) {
                    val descriptor = context.contentResolver.openFileDescriptor(frame.uri, "r") ?: continue
                    opened += descriptor
                    val link = File(folder, safe(frame.name))
                    Os.symlink(target(descriptor), link.path)
                    links += link
                    FrameFiles.add(link, frame.uri, made)
                    if (first == null) first = link
                }
                first?.let { link ->
                    // As the engine will: a provider whose frames can't be read is copied from.
                    FrameFiles.input(link.path).use { it.read(ByteArray(1)) }
                }
                log.info { "a folder is read where it is: ${frames.size} frames" }
                return Outcome.Built(Mirror(folder, opened, links, made))
            } catch (e: Exception) {
                log.info { "a folder can't be read where it is: ${e.javaClass.simpleName} ${e.message?.let { private(it) }}" }
                // The links go before their descriptors, whose numbers the process reuses.
                for (link in links) {
                    FrameFiles.remove(link, made)
                    runCatching { Files.deleteIfExists(link.toPath()) }
                }
                opened.forEach { runCatching { it.close() } }
                return Outcome.Failed(if (e is SecurityException) Why.NO_PERMISSION else Why.UNREADABLE)
            }
        }

        private val builds = AtomicLong(0)

        private fun target(descriptor: ParcelFileDescriptor) = "/proc/self/fd/${descriptor.fd}"

        /** Every mirror left by another launch: its links point at descriptors no longer this process's. */
        fun clearAll(context: Context) {
            clear(base(context))
        }

        /** Empty `folder` (and with `keep` false remove it), never following a link. */
        private fun clear(folder: File, keep: Boolean = true) {
            val root = folder.toPath()
            if (!Files.exists(root, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return
            try {
                Files.walkFileTree(
                    root,
                    object : SimpleFileVisitor<Path>() {
                        override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                            Files.deleteIfExists(file)
                            return FileVisitResult.CONTINUE
                        }

                        override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                            if (keep && dir == root) return FileVisitResult.CONTINUE
                            Files.deleteIfExists(dir)
                            return FileVisitResult.CONTINUE
                        }
                    },
                )
            } catch (e: IOException) {
                log.error { "a folder's links couldn't be cleared: ${e.message}" }
            }
        }

        private fun key(tree: Uri): String =
            MessageDigest.getInstance("SHA-256").digest(tree.toString().toByteArray()).take(8)
                .joinToString("") { "%02x".format(it) }

        /** A frame's link's name in its mirror. */
        fun linkName(name: String): String = safe(name)

        private fun safe(name: String): String =
            name.replace('/', '_').takeUnless { it.isBlank() || it == "." || it == ".." } ?: "Folder"
    }
}

/**
 * The roots' access on Android (ADR-145, ADR-173): each kept folder's
 * mirror, built when something reads under it, through a `Lease`
 * (`AppModel.access`), and kept so going back to a stack is free. Past
 * `OPEN_LIMIT` the least recently used no lease holds are closed. Keyed
 * by tree URI, so a folder picked and a root resolved share one mirror.
 * On the main thread; mirrors are built on `Blocking`, one at a time per
 * folder, leases sharing a build under way. Of two mirrors of a folder
 * the later one's links are there, and a mirror closing removes only its
 * own.
 *
 * A root's access:
 *
 * Lifecycle: closed (absent), open (its mirror, last used when) or
 * unreachable (why). Held in `scopes`, changed only by `lease` (its builds
 * through `settle`), `open`, `forget` and `evict`, through `setAccess`.
 *
 *     closed ──leased or picked, its mirror built──▶ open ──evicted (over the limit, unheld), forgotten──▶ closed
 *     closed ──leased, not built in time or at all──▶ unreachable ──leased──▶ open, or unreachable
 *     open ──picked again──▶ open (built again: the folder's frames now)
 */
@MainThread
class FolderAccess(private val context: Context, private val scope: CoroutineScope) {
    sealed interface Access {
        data class Open(val mirror: Mirror, val used: Long) : Access
        data class Unreachable(val why: Mirror.Why) : Access

        val name: String
            get() = when (this) {
                is Open -> "open"
                is Unreachable -> "unreachable (${why.name.lowercase()})"
            }
    }

    private val scopes = mutableMapOf<String, Access>()
    private val building = mutableMapOf<String, Mutex>()
    /** A lease's build under way, by folder, which another lease awaits rather than building again. */
    private val pending = mutableMapOf<String, Deferred<Mirror.Outcome>>()
    /** Counts leases, to order mirrors by last need. */
    private var clock = 0L
    /** Folders held open, by how many leases hold each. */
    private val held = mutableMapOf<String, Int>()

    fun access(tree: Uri): Access? = scopes[tree.toString()]

    /** The mirror's folder, while open. */
    fun mirrorOf(tree: Uri): File? = (scopes[tree.toString()] as? Access.Open)?.mirror?.folder

    /**
     * Open the mirrors of `roots` and hold them until the lease closes.
     * Returns it with where each mirror opened now is, for
     * `Engine.findAgain`. Each built within `RESOLVE_MS`.
     */
    suspend fun lease(roots: List<RootInfo>): Pair<Lease, List<BookmarkResolution>> {
        clock += 1
        val trees = roots.mapNotNull { root -> root.bookmark?.let(TreeBookmark::uri)?.let { root to it } }
            .distinctBy { it.second.toString() }
        val keys = trees.map { it.second.toString() }
        for (key in keys) held[key] = (held[key] ?: 0) + 1
        val wanted = trees.filter { (_, tree) ->
            val open = scopes[tree.toString()] as? Access.Open
            if (open != null) scopes[tree.toString()] = open.copy(used = clock)
            open == null
        }
        val outcomes = try {
            wanted.map { (_, tree) -> pendingBuild(tree) }.awaitAll()
        } catch (e: CancellationException) {
            // No lease is returned to close: its holds go now.
            release(keys)
            throw e
        }
        // Where each mirror this lease waited for opened, unless a later one opened since.
        val resolutions = wanted.zip(outcomes).mapNotNull { (pair, outcome) ->
            val (root, tree) = pair
            val built = (outcome as? Mirror.Outcome.Built)?.mirror ?: return@mapNotNull null
            val open = (scopes[tree.toString()] as? Access.Open)?.mirror
            if (open === built) BookmarkResolution(root.root, built.folder.path, null) else null
        }
        evict()
        val open = keys.filter { scopes[it] is Access.Open }.toSet()
        return Lease(keys, open, this) to resolutions
    }

    /**
     * A folder just picked, or picked again: its mirror built now, the
     * folder's frames as they are. The outcome, the mirror then open.
     */
    suspend fun open(tree: Uri): Mirror.Outcome {
        clock += 1
        val key = tree.toString()
        (scopes[key] as? Access.Open)?.let { open ->
            scopes.remove(key)
            Blocking.run { open.mirror.close() }
        }
        val outcome = build(tree)
        when (outcome) {
            is Mirror.Outcome.Built -> setAccess(key, Access.Open(outcome.mirror, clock))
            is Mirror.Outcome.Failed -> setAccess(key, Access.Unreachable(outcome.why))
        }
        evict()
        return outcome
    }

    /** Forget a Folder: its mirror closes; its frames are missing until it is picked again. */
    suspend fun forget(tree: Uri) {
        val key = tree.toString()
        val was = scopes.remove(key) ?: return
        stateLog.debug { "folder access: ${was.name} → closed" }
        if (was is Access.Open) Blocking.run { was.mirror.close() }
    }

    internal fun release(keys: List<String>) {
        for (key in keys) {
            val count = held[key] ?: continue
            if (count > 1) held[key] = count - 1 else held.remove(key)
        }
        evict()
    }

    private fun setAccess(key: String, to: Access) {
        stateLog.debug { "folder access: ${scopes[key]?.name ?: "closed"} → ${to.name}" }
        scopes[key] = to
    }

    /** Close the least recently needed past the limit, none a lease holds. */
    private fun evict() {
        val open = scopes.filter { it.value is Access.Open }
        val over = open.size - OPEN_LIMIT
        if (over <= 0) return
        val closing = open.filter { it.key !in held }
            .entries.sortedBy { (it.value as Access.Open).used }.take(over)
        for ((key, access) in closing) {
            scopes.remove(key)
            stateLog.debug { "folder access: open → closed" }
            val mirror = (access as Access.Open).mirror
            scope.launch { Blocking.run(urgent = false) { mirror.close() } }
        }
    }

    /**
     * `tree`'s build for a lease: the one under way, or a new one. It
     * settles in the access itself, so a lease canceled while it waits
     * leaves no mirror open that nothing closes.
     */
    private fun pendingBuild(tree: Uri): Deferred<Mirror.Outcome> {
        val key = tree.toString()
        pending[key]?.let { return it }
        val made = scope.async { build(tree).also { settle(key, it) } }
        pending[key] = made
        made.invokeOnCompletion { if (pending[key] === made) pending.remove(key) }
        return made
    }

    /** A lease's build done: opened, unless a later build opened meanwhile. */
    private fun settle(key: String, outcome: Mirror.Outcome) {
        when (outcome) {
            is Mirror.Outcome.Built -> {
                val other = (scopes[key] as? Access.Open)?.mirror
                if (other != null && other.made > outcome.mirror.made) {
                    scope.launch { Blocking.run(urgent = false) { outcome.mirror.close() } }
                } else {
                    setAccess(key, Access.Open(outcome.mirror, clock))
                    // Built after the one open, so its links are the folder's now.
                    if (other != null) scope.launch { Blocking.run(urgent = false) { other.close() } }
                }
            }
            is Mirror.Outcome.Failed -> if (scopes[key] !is Access.Open) setAccess(key, Access.Unreachable(outcome.why))
        }
    }

    /**
     * `tree`'s mirror built on `Blocking`, given up after `RESOLVE_MS` so a
     * provider that stopped answering holds up nothing; one built too late
     * is closed by its own build, before the next of that folder starts.
     */
    private suspend fun build(tree: Uri): Mirror.Outcome {
        val lock = building.getOrPut(tree.toString()) { Mutex() }
        val abandoned = AtomicBoolean(false)
        val made = scope.async {
            lock.withLock {
                val outcome = Blocking.run { Mirror.build(context, tree) }
                if (abandoned.get() && outcome is Mirror.Outcome.Built) Blocking.run { outcome.mirror.close() }
                outcome
            }
        }
        return withTimeoutOrNull(RESOLVE_MS) { made.await() } ?: run {
            abandoned.set(true)
            log.info { "a folder wasn't read in time" }
            Mirror.Outcome.Failed(Mirror.Why.TIMED_OUT)
        }
    }

    companion object {
        /** A stack needs one; each holds a descriptor per frame. */
        const val OPEN_LIMIT = 16

        /** After this, a folder not built is given up. */
        const val RESOLVE_MS = 5_000L
    }
}

/**
 * Some folders' mirrors held open from `AppModel.access` until closed
 * (ADR-145); readers hold one while they read. Closed, the mirrors stay
 * open until the access needs room (`FolderAccess.evict`). Main thread.
 */
class Lease internal constructor(
    private val keys: List<String>,
    private val open: Set<String>,
    private val store: FolderAccess?,
) : AutoCloseable {
    private var closed = false

    /** Whether `tree`'s mirror opened for this lease. */
    fun opened(tree: Uri): Boolean = tree.toString() in open

    override fun close() {
        if (closed) return
        closed = true
        store?.release(keys)
    }

    companion object {
        /** For the app's own frames, or before the engine. */
        val NONE = Lease(emptyList(), emptySet(), null)
    }
}
