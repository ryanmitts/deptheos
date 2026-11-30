package com.deptheos.app.model

import android.content.Context
import android.net.Uri
import android.webkit.MimeTypeMap
import androidx.compose.runtime.snapshotFlow
import androidx.core.content.edit
import com.deptheos.app.R
import com.deptheos.app.engine.AppLog
import com.deptheos.app.engine.Blocking
import com.deptheos.app.engine.ask
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import uniffi.deptheos_ffi.AddPlan
import uniffi.deptheos_ffi.FrameOrder
import uniffi.deptheos_ffi.ListInfo
import uniffi.deptheos_ffi.Listed
import uniffi.deptheos_ffi.Request
import uniffi.deptheos_ffi.WorkingInfo
import uniffi.deptheos_ffi.addPlan
import uniffi.deptheos_ffi.isFrame
import uniffi.deptheos_ffi.listExpand
import uniffi.deptheos_ffi.listRemove
import uniffi.deptheos_ffi.newStackId
import uniffi.deptheos_ffi.splitOffer
import uniffi.deptheos_ffi.splitOfferApplies

private val log = AppLog("files")

/** A folder or file picked through the Storage Access Framework. */
data class Picked(val uri: Uri, val isFolder: Boolean)

/** One frame of a pick: its document, name and size. */
data class PickedImage(val uri: Uri, val name: String, val bytes: Long)

/** A pick as the plan sees it. */
data class PlanItem(
    val picked: Picked,
    val name: String,
    val source: FileSource,
    /** The folder's frames, or the image itself. */
    val images: List<PickedImage>,
    val bytes: Long,
    /** For a single image directly in a folder Deptheos holds a grant to: that folder, through which it is used where it is. */
    val coveredBy: Uri? = null,
)

/**
 * What was picked and what adding it does (ADR-145, ADR-173). An image
 * picked by itself is copied in unless a folder Deptheos reads holds it;
 * a folder on the device or a drive is used where it is, or copied as
 * `copyFolders` says; one from another provider is always copied.
 */
data class PickPlan(val items: List<PlanItem>, val copyFolders: Boolean, val free: Long?) {
    /** Single images no folder Deptheos reads holds: copied. */
    val loose: List<PlanItem> get() = items.filter { !it.picked.isFolder && it.coveredBy == null }

    /** Single images in a folder Deptheos reads: added where they are. */
    val covered: List<PlanItem> get() = items.filter { !it.picked.isFolder && it.coveredBy != null }

    val folders: List<PlanItem> get() = items.filter { it.picked.isFolder }

    /** The folders Copy into Deptheos decides for: those that can be read where they are. */
    val choosable: List<PlanItem> get() = folders.filter { it.source.readsInPlace }

    val copied: List<PlanItem> get() = loose + folders.filter { copyFolders || !it.source.readsInPlace }

    val inPlace: List<PlanItem> get() = if (copyFolders) emptyList() else choosable

    val copyBytes: Long get() = copied.sumOf { it.bytes }

    /** Where the picked folders are, when on a drive. */
    val place: Place? get() = choosable.firstNotNullOfOrNull { it.source.place }

    /**
     * The one folder the images to copy are all in, if so: picked itself
     * (`AppModel.useFolder`), they are used in place.
     */
    val looseFolder: Uri?
        get() {
            val parents = loose.map { Documents.parent(it.picked.uri) }.distinct()
            return parents.singleOrNull()
        }

    /** Something to choose or be told first: a folder off the device, many single images from one folder, or a large copy. */
    val asks: Boolean
        get() {
            if (folders.any { it.source != FileSource.Device }) return true
            if (looseFolder != null && loose.size >= MANY_LOOSE) return true
            return loose.filter { it.source != FileSource.Device }.sumOf { it.bytes } > LARGE_COPY
        }

    /** How many files the copy takes, as far as known: its progress's start. */
    val fetchCount: Int get() = copied.sumOf { it.images.size }

    /** The copy needs more space than the device has. */
    val short: Boolean get() = free?.let { copyBytes > it } ?: false

    /** Each single image directly in one of `trees`, covered by it. */
    fun cover(trees: List<Uri>): PickPlan = copy(
        items = items.map { item ->
            if (item.picked.isFolder) item else item.copy(coveredBy = Documents.coveringTree(item.picked.uri, trees))
        },
    )

    companion object {
        /** Above this, copying single images from off the device is said first. */
        const val LARGE_COPY: Long = 1L shl 30

        /** From this many single images in one folder, their copy is said first, offering to use them in place. */
        const val MANY_LOOSE = 10
    }
}

/** How far a copy has come. */
data class FetchProgress(val done: Int, val total: Int) {
    /** The file being copied, counted from 1. */
    val current: Int get() = minOf(done + 1, total)
    val fraction: Float get() = if (total > 0) done.toFloat() / total else 0f
}

/** Cancel for a copy: checked between files and within each. */
class FetchCancel {
    private val canceled = AtomicBoolean(false)
    val isCanceled: Boolean get() = canceled.get()

    fun cancel() = canceled.set(true)
}

/** A read of frames into the list, numbered so an overtaken one drops. */
data class ReadRequest(
    val ticket: Ticket,
    /** The stack on screen when it began: it lands only there. */
    val stack: String,
    val paths: List<String>,
)

/**
 * Frames on their way into the list. The Add Frames page is up in the
 * sources sheet only for a choice, a copy, or a failure (`showsSheet`);
 * planning and reading are said in the Frames list (`inList`).
 *
 * Lifecycle: none, planning, asking (the plan), fetching (its progress
 * and cancel), reading (its request) or failed (why, with what came
 * through); the app `waits` while planning, asking, fetching or failed.
 * Changed only by `AppModel.setAdding`, from the functions here.
 *
 *     none ──picked──▶ planning ──something to choose──▶ asking ──Add──▶ fetching ──done──▶ reading
 *                         │                                 ├──Cancel──▶ none
 *                         │                                 └──their folder picked (Use Them Where They Are…)──▶
 *                         │                                      asking, or with nothing left to choose fetching
 *                         ├──something to copy──▶ fetching ──Cancel──▶ none
 *                         └──all usable where it is──▶ reading
 *     none ──picked in the Photo Picker, shared──▶ fetching (copied into Imports) ──done──▶ reading
 *     reading ──more added──▶ reading (both paths, a new request)
 *     reading ──read, or another stack on screen, Remove All Frames──▶ none
 *     planning, asking, fetching ──it can't go on, or part of it failed──▶ failed
 *     failed ──OK──▶ reading (what did come through), or none
 */
sealed interface Adding {
    data object None : Adding
    /** Listing and sizing what was picked. */
    data object Planning : Adding
    /** The page shows the plan, waiting for Add. */
    data class Asking(val plan: PickPlan) : Adding
    data class Fetching(val progress: FetchProgress, val cancel: FetchCancel) : Adding
    data class Reading(val request: ReadRequest) : Adding
    /** Said on the page until OK; `then` is what came through, read into the list after. */
    data class Failed(val text: String, val then: List<String>) : Adding

    /** Nothing else is picked meanwhile. */
    val isActive: Boolean get() = this != None

    /** The rest of the app waits: another stack on screen would take what is picked. */
    val waits: Boolean
        get() = when (this) {
            None, is Reading -> false
            Planning, is Asking, is Fetching, is Failed -> true
        }

    val showsSheet: Boolean
        get() = when (this) {
            None, Planning, is Reading -> false
            is Asking, is Fetching, is Failed -> true
        }

    /** The Frames list's last row while frames are on their way, no page up. */
    val inList: Boolean get() = this == Planning || this is Reading

    fun isReading(request: ReadRequest): Boolean = (this as? Reading)?.request?.ticket == request.ticket

    val name: String
        get() = when (this) {
            None -> "none"
            Planning -> "planning"
            is Asking -> "asking"
            is Fetching -> "fetching"
            is Reading -> "reading #${request.ticket.number}, ${request.paths.size} paths"
            is Failed -> "failed, ${then.size} paths to read"
        }
}

/** Where what a picker picks goes. */
enum class PickedInto {
    /** The stack on screen. */
    STACK_ON_SCREEN,

    /** As New Stack then the picker (the empty Library). */
    NEW_STACK,
}

// ------------------------------------------------------------ into the list

/**
 * Add the readable images and folders at `paths` as a read of its own
 * (`Adding.Reading`). One asked for during another takes over that one's
 * paths, so nothing picked is lost; Remove All Frames drops it. The
 * engine's add plan decides (ADR-144): with another stack on screen,
 * nothing is added, and that is said, as is each folder that couldn't be
 * read.
 */
internal suspend fun AppModel.addPaths(paths: List<String>) {
    val words = words ?: return
    val all = ((adding as? Adding.Reading)?.request?.takeIf { it.stack == working.stack }?.paths.orEmpty()) + paths
    if (all.isEmpty()) return
    val request = ReadRequest(frames.reads.next(), working.stack, all)
    setAdding(Adding.Reading(request))
    // Their roots' mirrors, held while they are read.
    val lease = access(all)
    val listed: Listed = try {
        Request().ask { listExpand(it, all, words) }
    } catch (e: CancellationException) {
        lease.close()
        throw e
    } catch (e: Exception) {
        lease.close()
        // Still this read's: the list takes frames again.
        if (adding.isReading(request)) setAdding(Adding.None)
        report(e)
        return
    }
    lease.close()
    if (!adding.isReading(request)) return
    setAdding(Adding.None)
    // Planned against the list as it is now, keeping changes made meanwhile (ADR-144).
    val plan = addPlan(listed.files, request.stack, working.stack, running !is Running.Idle, working.list, words)
    val said = when (plan) {
        is AddPlan.Refused -> listed.unreadable + plan.message
        is AddPlan.Nothing -> listed.unreadable + plan.message
        is AddPlan.Add -> listed.unreadable
    }
    if (said.isNotEmpty()) error = ErrorMessage(null, said.joinToString("\n"))
    if (plan !is AddPlan.Add) return
    val before = rows.map { it.file }.toSet()
    val existingName = stackName
    setChangedList(plan.list)
    val added = rows.filter { it.file !in before }
    val first = added.firstOrNull() ?: return
    frames.addedToExisting = if (plan.offer) {
        val name = named(existingName ?: stackName)
        AddedToExisting(words.addedFramesText(added.size.toUInt(), name), added.flatMap { it.files })
    } else {
        null
    }
    lookForStacks(all)
    // The render shown stays behind the frame.
    viewer.select(first.file)
}

/** Offer to split `paths`, just added, if they are a folder of several stacks. */
private fun AppModel.lookForStacks(paths: List<String>) {
    val words = words ?: return
    val (source, decoder) = working.list.source to settings.rawDecoder
    val job = scope.launch(start = CoroutineStart.LAZY) {
        val me = coroutineContext.job
        // The folder's mirror, held while it is read.
        val lease = access(paths)
        val found = try {
            Request().ask { splitOffer(it, paths, source, decoder, words) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        } finally {
            lease.close()
        }
        if ((frames.splitting as? Splitting.Looking)?.job !== me) return@launch
        frames.setSplitting(found?.let { Splitting.Offered(it) } ?: Splitting.None)
        followSplitOffer()
    }
    frames.setSplitting(Splitting.Looking(job))
    job.start()
}

/** The offer ends once it no longer applies. */
internal fun AppModel.followSplitOffer() {
    val offer = frames.splitting.offer ?: return
    if (!splitOfferApplies(offer, working.list, settings.rawDecoder)) frames.setSplitting(Splitting.None)
}

/** Split into N Stacks: New Batch on the folder, Auto sort chosen. The frames stay in this stack. */
fun AppModel.takeSplitOffer() {
    if (busy) return
    val offer = frames.splitting.offer ?: return
    frames.dropAdded()
    setPanel(Panel.Closed)
    present(Presented.Batch(BatchSheetModel(this, offer.folder)))
}

/** New Stack Instead: the frames just added move to a new stack. */
fun AppModel.moveAddedToNewStack() {
    if (held) return
    val added = frames.addedToExisting ?: return
    frames.dropAdded()
    if (added.files.isEmpty()) return
    launch {
        val order = frameOrder
        setChangedList(listRemove(working.list, added.files))
        val list = ListInfo(added.files, emptyList(), working.list.source, FrameOrder.NAME)
        val fresh = WorkingInfo(newStackId(), null, list, working.settings)
        val switched = switchStack(fresh.stack, Opening.Target.NewStack(fresh.stack), fresh) { showFirstFrame() }
        if (switched && working.stack == fresh.stack) sortBack(order)
    }
}

/** New Stack, awaited: the empty Library's pickers fill it. */
internal suspend fun AppModel.startNewStack() {
    val stacked = history.renders.any { it.stack == working.stack }
    if (working.list.files.isNotEmpty() || stacked) {
        val fresh = newWorking()
        switchStack(fresh.stack, Opening.Target.NewStack(fresh.stack), fresh)
    }
    slideIn(landingPanel)
}

private fun AppModel.startAdding(into: PickedInto, add: suspend () -> Unit) {
    if (busy || adding.isActive || engine == null) return
    launch {
        if (into == PickedInto.NEW_STACK) startNewStack()
        add()
    }
}

// ------------------------------------------------------------ picked through the Storage Access Framework

/** Add from Files… and Add Folder…: what was picked, planned, then asked about or fetched. */
fun AppModel.addPicked(picked: List<Picked>, into: PickedInto = PickedInto.STACK_ON_SCREEN) {
    if (picked.isEmpty()) return
    startAdding(into) { planPicked(picked) }
}

private suspend fun AppModel.planPicked(picked: List<Picked>) {
    setAdding(Adding.Planning)
    val plan = try {
        Blocking.run { plan(context, picked) }.copy(free = files.free())
    } catch (e: Exception) {
        if (e is CancellationException) throw e
        log.info { "what was picked couldn't be listed: ${e.javaClass.simpleName}" }
        return failAdding(string(R.string.add_unreadable))
    }
    if (plan.items.isEmpty()) return failAdding(string(R.string.add_none_readable))
    val trees = Blocking.run { Documents.grantedTrees(context) }
    val covered = plan.cover(trees)
    if (covered.covered.isNotEmpty()) {
        log.info { "added: ${covered.covered.size} of ${plan.loose.size} single images are in folders read already" }
    }
    if (covered.asks) setAdding(Adding.Asking(covered)) else fetch(covered)
}

/** Copy into Deptheos, in the page. */
fun AppModel.setCopyFolders(copy: Boolean) {
    val asking = adding as? Adding.Asking ?: return
    setAdding(Adding.Asking(asking.plan.copy(copyFolders = copy)))
}

/** Add, in the page: the choice is kept for the next folder from the same kind of place. */
fun AppModel.confirmAdding() {
    val plan = (adding as? Adding.Asking)?.plan ?: return
    context.getSharedPreferences(CHOICES, Context.MODE_PRIVATE).edit {
        for (folder in plan.choosable) putBoolean(folder.source.preferenceKey, plan.copyFolders)
    }
    launch { fetch(plan) }
}

/**
 * Use Them Where They Are…: `tree`, their folder picked, is kept and the
 * single images directly in it are added in place; with nothing left to
 * choose, at once. What to say when it can't be used; the page stays.
 */
suspend fun AppModel.useFolder(tree: Uri): String? {
    val asking = adding as? Adding.Asking ?: return null
    val before = asking.plan.loose.size
    val name = Blocking.run { Documents.describe(context, Documents.treeDocument(tree))?.first } ?: ""
    // Only to see which images it holds: kept for good once they are added.
    val plan = asking.plan.cover(listOf(tree))
    if (plan.loose.size >= before) return string(R.string.add_folder_not_theirs)
    val kept = Blocking.run {
        try {
            context.contentResolver.takePersistableUriPermission(tree, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
            true
        } catch (e: SecurityException) {
            false
        }
    }
    if (!kept) return accessNotKept(name)
    // Canceled meanwhile.
    val now = adding as? Adding.Asking ?: return null
    val next = now.plan.cover(Blocking.run { Documents.grantedTrees(context) })
    log.info { "added: their folder picked, ${before - next.loose.size} of $before single images used where they are" }
    if (next.asks) setAdding(Adding.Asking(next)) else launch { fetch(next) }
    return null
}

/** OK under a failure: what came through is read into the list. */
fun AppModel.acknowledgeAddFailure() {
    val failed = adding as? Adding.Failed ?: return
    setAdding(Adding.None)
    if (held || failed.then.isEmpty()) return
    launch { addPaths(failed.then) }
}

/** Cancel: nothing is added; the copy deletes what it made once it stops. */
fun AppModel.cancelAdding() {
    when (val now = adding) {
        is Adding.Asking -> setAdding(Adding.None)
        is Adding.Fetching -> now.cancel.cancel()
        Adding.None, Adding.Planning, is Adding.Reading, is Adding.Failed -> Unit
    }
}

private fun AppModel.failAdding(text: String, then: List<String> = emptyList()) {
    log.info { "adding failed: ${then.size} paths came through" }
    setAdding(Adding.Failed(text, then))
}

/** A copy's progress, for the copy still under way. */
private fun AppModel.fetched(done: Int, cancel: FetchCancel) {
    val fetching = adding as? Adding.Fetching ?: return
    if (fetching.cancel !== cancel) return
    setAdding(fetching.copy(progress = fetching.progress.copy(done = maxOf(fetching.progress.done, done))))
}

/** One file to copy into an import. */
private data class CopyJob(val from: Uri, val name: String, val into: AppFiles.Import)

/** Where Add keeps the Copy into Deptheos choice for each kind of place. */
internal const val CHOICES = "adding"

/** List and size what was picked. Blocking. */
private fun plan(context: Context, picked: List<Picked>): PickPlan {
    val items = picked.mapNotNull { pick ->
        val source = FileSource.of(context, pick.uri)
        if (pick.isFolder) {
            val name = Documents.describe(context, Documents.treeDocument(pick.uri))?.first ?: return@mapNotNull null
            val images = Documents.children(context, pick.uri)
                .filter { !it.isFolder && isFrame(it.name) }
                .map { PickedImage(it.uri, it.name, it.bytes) }
            if (images.isEmpty()) return@mapNotNull null
            PlanItem(pick, name, source, images, images.sumOf { it.bytes })
        } else {
            val (name, bytes) = Documents.describe(context, pick.uri) ?: return@mapNotNull null
            val frame = frameName(name, Documents.mime(context, pick.uri)) ?: return@mapNotNull null
            PlanItem(pick, frame, source, listOf(PickedImage(pick.uri, frame, bytes)), bytes)
        }
    }
    val choices = context.getSharedPreferences(CHOICES, Context.MODE_PRIVATE)
    val copies = items.filter { it.picked.isFolder && it.source.readsInPlace }
        .any { choices.getBoolean(it.source.preferenceKey, it.source.copiesByDefault) }
    return PickPlan(items, copies, null)
}

/** `name` if the engine reads it, else with its type's extension when that makes one; else nothing. */
private fun frameName(name: String, mime: String?): String? {
    if (isFrame(name)) return name
    val ext = mime?.let { MimeTypeMap.getSingleton().getExtensionFromMimeType(it) } ?: return null
    return "$name.$ext".takeIf { isFrame(it) }
}

/**
 * Copy what is copied, keep what stays in place, then add it all. From
 * the page it is fetching at once, so Cancel stops it and Add can't start
 * it again.
 */
private suspend fun AppModel.fetch(plan: PickPlan) {
    val cancel = FetchCancel()
    if (adding is Adding.Asking) setAdding(Adding.Fetching(FetchProgress(0, plan.fetchCount), cancel))
    if (plan.short) {
        return failAdding(string(R.string.add_not_enough_space, sizeText(plan.copyBytes), sizeText(plan.free ?: 0)))
    }
    val made = mutableListOf<AppFiles.Import>()
    val jobs = mutableListOf<CopyJob>()
    val paths = mutableListOf<String>()
    var loose: AppFiles.Import? = null
    suspend fun copyLoose(images: List<PickedImage>) {
        val into = loose ?: Blocking.run { files.newImport() }.also {
            loose = it
            made += it
        }
        jobs += images.map { CopyJob(it.uri, it.name, into) }
    }
    suspend fun copyFolder(item: PlanItem) {
        val into = Blocking.run { files.newImport(item.name) }
        made += into
        jobs += item.images.map { CopyJob(it.uri, it.name, into) }
    }
    var notKept: String? = null
    val taken = mutableListOf<Uri>()
    try {
        if (plan.loose.isNotEmpty()) copyLoose(plan.loose.flatMap { it.images })
        for (item in plan.copied.filter { it.picked.isFolder }) copyFolder(item)
        for (item in plan.inPlace) {
            when (val kept = keep(item.picked.uri)) {
                is Kept.There -> paths += kept.folder
                is Kept.Failed -> if (kept.why == Mirror.Why.UNREADABLE) {
                    // Its provider's descriptors can't be read again: copied instead.
                    log.info { "a folder is copied: it can't be read where it is" }
                    if (kept.taken) taken += item.picked.uri
                    copyFolder(item)
                } else {
                    notKept = notKept ?: item.name
                }
            }
        }
        // Their folder's grant is held already: its mirror, as it is now.
        for ((tree, items) in plan.covered.groupBy { it.coveredBy!! }) {
            when (val kept = keep(tree)) {
                is Kept.There -> paths += items.flatMap { it.images }.map { File(kept.folder, Mirror.linkName(it.name)).path }
                is Kept.Failed -> copyLoose(items.flatMap { it.images })
            }
        }
    } catch (e: IOException) {
        Blocking.run { made.forEach { it.discard() } }
        for (tree in taken) releaseGrant(tree)
        return failAdding(message(e))
    }
    if (cancel.isCanceled) {
        Blocking.run { made.forEach { it.discard() } }
        for (tree in taken) releaseGrant(tree)
        return setAdding(Adding.None)
    }
    var failed = 0
    if (jobs.isNotEmpty()) {
        setAdding(Adding.Fetching(FetchProgress(0, jobs.size), cancel))
        for ((index, job) in jobs.withIndex()) {
            if (cancel.isCanceled) break
            val copied = Blocking.run(urgent = false) {
                job.into.unusedName(job.name)?.let { copyDocument(context, job.from, it, cancel) } ?: Copied.FAILED
            }
            when (copied) {
                Copied.DONE -> Unit
                Copied.FAILED -> failed += 1
                Copied.CANCELED -> break
            }
            fetched(index + 1, cancel)
        }
        log.info { "added: ${jobs.size - failed} of ${jobs.size} files copied" }
    }
    // Whole, or not at all; a copy that took nothing is not a folder to add.
    val committed = Blocking.run {
        if (cancel.isCanceled) {
            made.forEach { it.discard() }
            emptyList()
        } else {
            made.mapNotNull { import ->
                when {
                    import.isEmpty -> null.also { import.discard() }
                    import.commit() -> import.folder.path
                    else -> null.also { import.discard() }
                }
            }
        }
    }
    // A grant this add took for a folder it copied instead; one another stack uses stays.
    for (tree in taken) releaseGrant(tree)
    if (cancel.isCanceled) return setAdding(Adding.None)
    paths += committed
    // One thing is said: a folder left out, before files of the rest.
    val left = notKept
    val problem = when {
        left != null -> accessNotKept(left)
        failed > 0 -> context.resources.getQuantityString(R.plurals.add_copy_failed, failed, failed)
        else -> null
    }
    if (problem != null) return failAdding(problem, paths)
    setAdding(Adding.None)
    if (!held) addPaths(paths)
}

internal enum class Copied { DONE, FAILED, CANCELED }

/** Copy `from` to `to`, a megabyte at a time, stopping when canceled. Blocking. */
internal fun copyDocument(context: Context, from: Uri, to: File, cancel: FetchCancel): Copied = try {
    val input = context.contentResolver.openInputStream(from) ?: throw IOException("the provider gave nothing")
    input.use { source ->
        FileOutputStream(to).use { target ->
            val buffer = ByteArray(1 shl 20)
            while (true) {
                if (cancel.isCanceled) return@use Copied.CANCELED
                val read = source.read(buffer)
                if (read < 0) break
                target.write(buffer, 0, read)
            }
            // On the disk before its import is committed (`AppFiles.Import.commit`).
            target.fd.sync()
            Copied.DONE
        }
    }
} catch (e: Exception) {
    // The system's words aren't written for users: logged, not said.
    log.info { "a frame couldn't be copied: ${e.javaClass.simpleName} ${e.message?.let { private(it) }}" }
    to.delete()
    Copied.FAILED
}

/** "14.2 GB", in the user's locale. */
internal fun AppModel.sizeText(bytes: Long): String = android.text.format.Formatter.formatShortFileSize(context, bytes)

// ------------------------------------------------------------ the Photo Picker and shares

/** Add from Photos…: the photos picked are copied into a folder of their own in Imports, then read into the list. */
fun AppModel.addPhotos(photos: List<Uri>, into: PickedInto = PickedInto.STACK_ON_SCREEN) {
    if (photos.isEmpty()) return
    startAdding(into) { copyPhotos(photos, R.plurals.add_photos_some_unread, R.string.add_photos_none_read) }
}

/**
 * Images shared to Deptheos or opened with it: copied in as a new stack,
 * as a pick from the Photo Picker into the empty Library. Each waits in
 * order until the app is free (`receiveShares`).
 */
fun AppModel.receiveShared(images: List<Uri>) {
    if (images.isEmpty()) return
    log.info { "shared to Deptheos: ${images.size} files" }
    frames.shares.trySend(images)
}

/**
 * The shares, one at a time, each once the app is free: the engine
 * ready, nothing stacking, opening, copying or being added. From launch,
 * for the process.
 */
internal suspend fun AppModel.receiveShares() {
    for (images in frames.shares) {
        snapshotFlow { engine != null && !busy && !adding.isActive }.first { it }
        try {
            startNewStack()
            copyPhotos(images, R.plurals.add_shared_some_unread, R.string.add_shared_none_read)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            log.error { "a share couldn't be added: ${e.javaClass.simpleName}" }
        }
    }
}

private suspend fun AppModel.copyPhotos(images: List<Uri>, someUnread: Int, noneRead: Int) {
    val cancel = FetchCancel()
    setAdding(Adding.Fetching(FetchProgress(0, images.size), cancel))
    val into = try {
        Blocking.run { files.newImport() }
    } catch (e: IOException) {
        return failAdding(message(e))
    }
    var copied = 0
    for ((index, image) in images.withIndex()) {
        if (cancel.isCanceled) break
        // One photo that can't be read doesn't stop the others.
        val result = Blocking.run(urgent = false) {
            val name = Documents.describe(context, image)?.first ?: "Photo"
            val frame = frameName(name, Documents.mime(context, image))
            val to = frame?.let { into.unusedName(it) }
            if (to == null) Copied.FAILED else copyDocument(context, image, to, cancel)
        }
        if (result == Copied.CANCELED) break
        if (result == Copied.DONE) copied += 1
        fetched(index + 1, cancel)
    }
    log.info { "added from the Photo Picker or a share: $copied of ${images.size} copied" }
    if (cancel.isCanceled || copied == 0) {
        Blocking.run { into.discard() }
        return if (cancel.isCanceled) setAdding(Adding.None) else failAdding(string(noneRead))
    }
    if (!Blocking.run { into.commit() }) {
        Blocking.run { into.discard() }
        return failAdding(string(noneRead))
    }
    val path = into.folder.path
    if (copied < images.size) {
        val unread = images.size - copied
        return failAdding(context.resources.getQuantityString(someUnread, unread, unread), listOf(path))
    }
    setAdding(Adding.None)
    if (!held) addPaths(listOf(path))
}
