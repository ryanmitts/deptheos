package com.deptheos.app.model

import android.content.Intent
import android.net.Uri
import com.deptheos.app.R
import com.deptheos.app.engine.AppLog
import com.deptheos.app.engine.Blocking
import com.deptheos.app.engine.ask
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import uniffi.deptheos_ffi.Engine
import uniffi.deptheos_ffi.FolderMove
import uniffi.deptheos_ffi.ListInfo
import uniffi.deptheos_ffi.Request
import uniffi.deptheos_ffi.RootInfo
import uniffi.deptheos_ffi.listFollow

// Reaching frames picked through the Storage Access Framework (ADR-145,
// ADR-173): their roots' mirrors, the roots found again, and relinks.

private val log = AppLog("files")

/**
 * Hold open the mirrors of the roots `files` are under until the lease
 * closes. A root whose folder is now elsewhere (renamed) is found there
 * (`lease`).
 */
internal suspend fun AppModel.access(files: List<String>, under: Request = Request()): Lease {
    val engine = engine ?: return Lease.NONE
    if (files.isEmpty()) return Lease.NONE
    val found = try {
        under.ask { engine.rootsOf(it, files) }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log.error { "the frames' folders couldn't be told: ${e.message}" }
        return Lease.NONE
    }
    return lease(found.filterNotNull().distinctBy { it.root })
}

/**
 * Hold open the mirrors of `roots`. Where they opened goes to the engine,
 * which follows a folder renamed; the app follows (`relinked`).
 */
internal suspend fun AppModel.lease(roots: List<RootInfo>): Lease {
    if (engine == null || roots.isEmpty()) return Lease.NONE
    val (lease, resolutions) = frames.access.lease(roots)
    if (resolutions.isEmpty()) return lease
    try {
        val moved = write { it.findAgain(resolutions) }
        moved?.let { relinked(it) }
    } catch (e: CancellationException) {
        lease.close()
        throw e
    }
    return lease
}

/**
 * At launch, once the Library is read: every root's mirror is built, so
 * a folder renamed is followed.
 */
internal suspend fun AppModel.findRootsAgain() {
    val roots = ask { engine, request -> engine.bookmarkedRoots(request) } ?: return
    // How many, never which: a path names the user's folders.
    log.info { "folders read where they are: ${roots.size}" }
    lease(roots).close()
}

/**
 * Keep `tree`, just picked, readable now and after a restart (ADR-145):
 * its grant persisted, its mirror built, its bookmark kept with its root.
 * The mirror's folder, or why it can't be read where it is.
 */
internal suspend fun AppModel.keep(tree: Uri): Kept {
    // Held already when another stack reads the same folder.
    val had = Blocking.run { Documents.granted(context, tree) }
    val persisted = Blocking.run {
        try {
            context.contentResolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            true
        } catch (e: SecurityException) {
            log.error { "a picked folder's grant couldn't be kept: ${e.message}" }
            false
        }
    }
    if (!persisted) return Kept.Failed(Mirror.Why.NO_PERMISSION, taken = false)
    val folder = when (val opened = frames.access.open(tree)) {
        is Mirror.Outcome.Failed -> return Kept.Failed(opened.why, taken = !had)
        is Mirror.Outcome.Built -> opened.mirror.folder.path
    }
    val moved = write { it.keepFolder(folder, TreeBookmark.of(tree)) } ?: return Kept.Failed(Mirror.Why.UNREADABLE, taken = !had)
    relinked(moved)
    return Kept.There(folder)
}

/** What `keep` came to. */
sealed interface Kept {
    data class There(val folder: String) : Kept

    /** `taken`: the grant is this keep's own, so given back when the folder is copied instead. */
    data class Failed(val why: Mirror.Why, val taken: Boolean) : Kept
}

/**
 * At launch, before anything can be added: every grant no folder the
 * Library keeps is, holds or is inside is given back. Not in an
 * end-to-end run, whose Library isn't the phone's.
 */
internal suspend fun AppModel.releaseUnusedGrants(engine: Engine) {
    if (E2E.run != null) return
    val roots = try {
        Request().ask { engine.bookmarkedRoots(it) }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log.error { "the folders kept couldn't be told: ${e.message}" }
        return
    }
    val kept = roots.mapNotNull { root -> root.bookmark?.let(TreeBookmark::uri) }
    val unused = Blocking.run { Documents.grantedTrees(context) }.filter { tree -> kept.none { Documents.related(it, tree) } }
    if (unused.isEmpty()) return
    log.info { "grants no folder uses given back: ${unused.size}" }
    for (tree in unused) releaseGrant(tree)
}

/** Alert text when a picked folder can't be kept readable. */
internal fun AppModel.accessNotKept(name: String): String = string(R.string.add_access_not_kept, name)

/** A grant Deptheos took and no longer needs: Forget Folder, or a folder copied after its own keep took it. */
internal suspend fun AppModel.releaseGrant(tree: Uri) {
    Blocking.run {
        try {
            context.contentResolver.releasePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (e: SecurityException) {
            log.debug { "a folder's grant was gone already" }
        }
    }
}

/**
 * Locate…: the folder `old` is now `tree`. Its mirror is built first, and
 * nothing moves when none can be. The engine matches the frames under
 * `old` there and points the folder at it, saying what it found; the app
 * follows (`relinked`). Whether it was pointed there.
 */
suspend fun AppModel.relocate(old: String, tree: Uri): Boolean {
    if (engine == null) return false
    val name = Blocking.run { Documents.describe(context, Documents.treeDocument(tree))?.first } ?: ""
    val kept = Blocking.run {
        try {
            context.contentResolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            true
        } catch (e: SecurityException) {
            false
        }
    }
    val folder = (frames.access.open(tree) as? Mirror.Outcome.Built)?.mirror?.folder?.path
    if (!kept || folder == null) {
        error = ErrorMessage(null, accessNotKept(name))
        return false
    }
    val engine = engine ?: return false
    // A Library write is never canceled (ADR-143).
    val located = try {
        withContext(NonCancellable) { engine.locate(old, folder, TreeBookmark.of(tree)) }
    } catch (e: Exception) {
        error = ErrorMessage(null, string(R.string.locate_failed, message(e)))
        return false
    }
    log.info { "located ${located.found} of ${located.of} frames" }
    relinked(located.moved)
    val (found, of) = located.found.toInt() to located.of.toInt()
    when {
        of == 0 || found == of -> Unit
        found == 0 -> error = ErrorMessage(null, context.resources.getQuantityString(R.plurals.locate_none, of, of, name))
        else -> error = ErrorMessage(null, context.resources.getQuantityString(R.plurals.locate_some, of, found, of, name))
    }
    return true
}

/**
 * The one place the app follows a relink (ADR-145), whatever made it:
 * `relocate`, `lease` or `keep`. The engine has already repointed the
 * Library's roots; the list and every render's paint follow `moved`, the
 * history is read again, and the render shown is reopened
 * (`reopenShown`), since what is open holds its frames' old paths.
 */
internal suspend fun AppModel.relinked(moved: List<FolderMove>) {
    if (moved.isEmpty()) return
    log.info { "following ${moved.size} folders moved" }
    val followed = listFollow(working.list, moved)
    if (followed != working.list) {
        setList(followed)
        sortAgain()
    }
    paint.relink(moved)
    history.refresh()
    reopenShown()
}

/**
 * Reopen the render shown after its frames' folders moved: its open
 * result keeps the old paths, so Retouch couldn't paint. Its own request
 * (`Opening.Target.Result`), the picture shown kept until it lands;
 * Retouch follows it (`PaintModel.photoChanged`). Nothing while anything
 * else opens or runs: what lands then is read after the move.
 */
private suspend fun AppModel.reopenShown() {
    val engine = engine ?: return
    val shown = photo.shown ?: return
    if (busy) return
    val frames = (shown.result.frames() + shown.result.leftOut().map { it.path }).distinct()
    if (engine.pathsNow(frames) == frames) return
    log.info { "reopening the render shown: its frames moved" }
    val request = beginOpening(Opening.Target.Result(shown.render))
    try {
        showPhoto(shown.render)
    } finally {
        endOpening(request)
    }
}

/** The working version's list changed: kept for the next launch, and looked at again. */
internal fun AppModel.setList(list: ListInfo) {
    if (list == working.list) return
    setWorking(working.copy(list = list))
    keepWorking()
}
