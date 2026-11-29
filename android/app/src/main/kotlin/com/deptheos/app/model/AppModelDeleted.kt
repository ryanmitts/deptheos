package com.deptheos.app.model

import android.view.accessibility.AccessibilityManager
import kotlinx.coroutines.delay
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import uniffi.deptheos_ffi.DeleteLibraryQuestion
import uniffi.deptheos_ffi.DeletedInfo

// Recently Deleted (ADR-140): a delete asks nothing and moves what it takes
// there, the notice offering Undo; Restore and Empty are the list's.

/**
 * The notice after a delete, with its Undo, at the foot of the Library.
 *
 * Lifecycle: none, offered (the records a delete made) or restoring them.
 * Changed only by `AppModel.setDeleteUndo` (ADR-140).
 *
 *     none ──a delete──▶ offered(o)
 *     offered(o) ──a few seconds, a tap, another delete, Empty──▶ none, or offered(newer)
 *     offered(o) ──Undo──▶ restoring(o) ──restored, or failed (said)──▶ none
 *
 * A timer or restore that finds another offer than its own changes nothing.
 */
sealed interface DeleteUndo {
    data object None : DeleteUndo
    data class Offered(override val offer: DeletedOffer) : DeleteUndo
    data class Restoring(override val offer: DeletedOffer) : DeleteUndo

    val name: String
        get() = when (this) {
            None -> "none"
            is Offered -> "offered ${offer.token}"
            is Restoring -> "restoring ${offer.token}"
        }

    /** Offered or being restored. */
    val offer: DeletedOffer? get() = null
}

/** One delete's notice: the engine's sentence and its records. */
data class DeletedOffer(
    /** Counts the offers, so a timer or a restore knows its own. */
    val token: Int,
    /** "Bee #2 moved to Recently Deleted.", the engine's words. */
    val text: String,
    val ids: List<String>,
)

/**
 * Recently Deleted's list.
 *
 * Lifecycle: browsing, selecting (the ids), restoring (the ids), asking
 * (Empty's question), emptying or failed (why). Changed only by
 * `LibraryModel.setDeletedList`, from the list's buttons and the writes
 * they start.
 *
 *     browsing ──Select, a row held──▶ selecting(ids) ──Done, Back──▶ browsing
 *     browsing, selecting ──Restore──▶ restoring(ids) ──restored──▶ browsing
 *     browsing ──Empty Recently Deleted…──▶ asking(question) ──Cancel──▶ browsing
 *     asking ──Empty──▶ emptying ──emptied──▶ browsing
 *     restoring, emptying ──part stayed──▶ failed(message) ──OK──▶ browsing
 *
 * Restore and Empty are Library writes, never canceled: leaving the list
 * doesn't stop them.
 */
sealed interface DeletedList {
    data object Browsing : DeletedList
    data class Selecting(val ids: Set<String>) : DeletedList
    data class Restoring(val ids: Set<String>) : DeletedList
    data class Asking(val question: DeleteLibraryQuestion) : DeletedList
    data object Emptying : DeletedList
    data class Failed(val message: ErrorMessage) : DeletedList

    val name: String
        get() = when (this) {
            Browsing -> "browsing"
            is Selecting -> "selecting ${ids.size}"
            is Restoring -> "restoring ${ids.size}"
            is Asking -> "asking"
            Emptying -> "emptying"
            is Failed -> "failed"
        }

    /** Restore and Empty may start. */
    val idle: Boolean get() = this == Browsing || this is Selecting
}

/** Long enough to read and reach Undo; longer where accessibility asks. */
private fun AppModel.undoShownMs(): Long {
    val accessibility = context.getSystemService(AccessibilityManager::class.java)
    val flags = AccessibilityManager.FLAG_CONTENT_TEXT or AccessibilityManager.FLAG_CONTENT_CONTROLS
    return accessibility.getRecommendedTimeoutMillis(UNDO_SHOWN_MS, flags).toLong()
}

private const val UNDO_SHOWN_MS = 8000

/** Until it times out or another takes its place. */
internal fun AppModel.offerUndo(records: List<DeletedInfo>) {
    val words = words ?: return
    if (records.isEmpty()) return
    val token = (deleteUndo.offer?.token ?: 0) + 1
    val offer = DeletedOffer(token, words.deletedNotice(records, named(null)), records.map { it.id })
    setDeleteUndo(DeleteUndo.Offered(offer))
    val shown = undoShownMs()
    launch {
        delay(shown)
        if (deleteUndo == DeleteUndo.Offered(offer)) setDeleteUndo(DeleteUndo.None)
    }
}

/** A tap on the notice, or a swipe. */
fun AppModel.dismissUndo() {
    if (deleteUndo is DeleteUndo.Offered) setDeleteUndo(DeleteUndo.None)
}

fun AppModel.undoDelete() {
    val offered = deleteUndo as? DeleteUndo.Offered ?: return
    setDeleteUndo(DeleteUndo.Restoring(offered.offer))
    launch {
        val failure = restoreDeleted(offered.offer.ids)
        if (deleteUndo == DeleteUndo.Restoring(offered.offer)) setDeleteUndo(DeleteUndo.None)
        failure?.let { error = it }
    }
}

/**
 * Put records back (Undo, Restore) and read the history again. A Library
 * write: never canceled. What went wrong, led by the engine's "couldn't
 * restore", if not all came back.
 */
internal suspend fun AppModel.restoreDeleted(ids: List<String>): ErrorMessage? {
    val engine = engine ?: return null
    val words = words ?: return null
    if (ids.isEmpty()) return null
    // Restored from the list, the notice's Undo would find them gone.
    (deleteUndo as? DeleteUndo.Offered)?.let { if (it.offer.ids.any { id -> id in ids }) setDeleteUndo(DeleteUndo.None) }
    appLog.info { "restoring ${ids.size} records of Recently Deleted" }
    val failure = withContext(NonCancellable) {
        try {
            engine.restoreDeleted(ids)
            null
        } catch (e: Exception) {
            ErrorMessage(words.restoreFailed(), message(e))
        }
    }
    history.refresh()
    return failure
}

// ------------------------------------------------------------ the list

/** Restore `ids` from the list, then browse, or say what stayed. */
fun AppModel.restoreFromList(ids: Collection<String>) {
    if (!library.deletedList.idle || ids.isEmpty()) return
    library.setDeletedList(DeletedList.Restoring(ids.toSet()))
    launch {
        val failure = restoreDeleted(ids.toList())
        if (library.deletedList !is DeletedList.Restoring) return@launch
        library.setDeletedList(failure?.let { DeletedList.Failed(it) } ?: DeletedList.Browsing)
    }
}

/** Empty Recently Deleted…: the engine's question, with the row count and their size. */
fun AppModel.askEmptyDeleted(size: String) {
    val words = words ?: return
    if (library.deletedList != DeletedList.Browsing || history.deleted.isEmpty()) return
    library.setDeletedList(DeletedList.Asking(words.emptyDeletedQuestion(history.deleted.size.toUInt(), size)))
}

/** Empty, for good, in the tap that answers its question. */
fun AppModel.emptyDeleted() {
    val engine = engine ?: return
    val words = words ?: return
    if (library.deletedList !is DeletedList.Asking) return
    library.setDeletedList(DeletedList.Emptying)
    appLog.info { "emptying Recently Deleted: ${history.deleted.size} records" }
    setDeleteUndo(DeleteUndo.None)
    launch {
        val failure = withContext(NonCancellable) {
            try {
                engine.emptyDeleted()
                null
            } catch (e: Exception) {
                ErrorMessage(words.emptyDeletedFailed(), message(e))
            }
        }
        history.refreshDeleted()
        if (library.deletedList != DeletedList.Emptying) return@launch
        library.setDeletedList(failure?.let { DeletedList.Failed(it) } ?: DeletedList.Browsing)
    }
}
