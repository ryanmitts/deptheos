package com.deptheos.app.model

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import androidx.annotation.MainThread
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.deptheos.app.R
import com.deptheos.app.engine.AppLog
import com.deptheos.app.engine.Blocking
import com.deptheos.app.engine.ask
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import uniffi.deptheos_ffi.BatchInput
import uniffi.deptheos_ffi.BatchPlan
import uniffi.deptheos_ffi.BatchSources
import uniffi.deptheos_ffi.BatchSourcesNow
import uniffi.deptheos_ffi.EngineException
import uniffi.deptheos_ffi.Request
import uniffi.deptheos_ffi.Split
import uniffi.deptheos_ffi.foldersInside
import uniffi.deptheos_ffi.isFrame
import uniffi.deptheos_ffi.planBatch

private val log = AppLog("files")

/**
 * One New Batch sheet, from New Batch… until it closes: the folders (the
 * engine's `BatchSources`, as on the desktop and iOS), Use the List, How
 * to Split, and the engine's plan for them. Held by `Presented.Batch`, so
 * it outlasts the activity.
 *
 * A folder picked is read where it is when it can be (ADR-173), else
 * copied into Imports first, as Add Folder… does; a parent picked with
 * Add Subfolders of… is copied whole, its folders at every depth, since
 * a folder's grant reaches only its own frames where they are.
 */
@MainThread
class BatchSheetModel internal constructor(private val model: AppModel, folder: String? = null) {
    /**
     * What the run would make, for the folders and choices as they are.
     *
     * Lifecycle: none, planning (its job, with the last plan), planned or
     * failed (why). Changed only by `replan` and the job it starts.
     *
     *     none ──folders or choices──▶ planning(nil) ──planned──▶ planned(plan)
     *     planned(plan) ──a change──▶ planning(plan) ──planned──▶ planned(new)
     *     planning ──the engine failed──▶ failed(why) ──a change──▶ planning(nil)
     *     any ──nothing left to plan──▶ none
     *
     * Replanning keeps the last plan on screen and cancels the one under
     * way; a failure says why. Start is off for both.
     */
    sealed interface Planning {
        data object None : Planning
        data class Working(val last: BatchPlan?, val job: Job) : Planning
        data class Planned(val plan: BatchPlan) : Planning
        data class Failed(val why: String) : Planning

        /** The one made, or the last while another is. */
        val shown: BatchPlan?
            get() = when (this) {
                None, is Failed -> null
                is Working -> last
                is Planned -> plan
            }

        val name: String
            get() = when (this) {
                None -> "none"
                is Working -> "planning"
                is Planned -> "planned"
                is Failed -> "failed"
            }
    }

    /**
     * A folder picked, on its way into the batch.
     *
     * Lifecycle: idle, reading (its cancel: listing what was picked, or
     * keeping its access) or copying (its progress and cancel).
     * Changed only by `bring` and the job it starts.
     *
     *     idle ──a folder picked──▶ reading ──read where it is──▶ idle, the folder added
     *     reading ──copied in──▶ copying ──copied──▶ idle, the folder added
     *     reading, copying ──it can't be used, Cancel, the sheet closed──▶ idle
     */
    sealed interface Bringing {
        data object Idle : Bringing
        data class Reading(val cancel: FetchCancel) : Bringing
        data class Copying(val progress: FetchProgress, val cancel: FetchCancel) : Bringing

        val name: String
            get() = when (this) {
                Idle -> "idle"
                is Reading -> "reading"
                is Copying -> "copying"
            }
    }

    private val sources = BatchSources()

    /** The folders as the engine last answered. */
    var now: BatchSourcesNow by mutableStateOf(sources.now())
        private set
    private val useListState = mutableStateOf(false)
    val useList: Boolean get() = useListState.value
    private val splitState = mutableStateOf(Split.PER_FOLDER)
    val split: Split get() = splitState.value
    private val planningState = mutableStateOf<Planning>(Planning.None)
    val planning: Planning get() = planningState.value
    private val bringingState = mutableStateOf<Bringing>(Bringing.Idle)
    val bringing: Bringing get() = bringingState.value

    /** The parents' listing under way, which a newer one replaces. */
    private var listing: Job? = null

    init {
        // On `folder`, its access already kept, with Auto sort chosen.
        if (folder != null) {
            splitState.value = Split.AUTO_SORT
            step { it.addFolders(listOf(folder)) }
        }
    }

    /** The list's stacks need two frames at the least. */
    val listUsable: Boolean get() = model.rows.count { it.included } >= 2

    val listCount: Int get() = model.rows.count { it.included }

    val canStart: Boolean
        get() {
            val planned = planning as? Planning.Planned ?: return false
            return planned.plan.jobs.isNotEmpty() && bringing == Bringing.Idle && model.engine != null && !model.busy
        }

    // ------------------------------------------------------------ choices

    fun remove(folder: String) = step { it.remove(folder) }

    fun setDeep(deep: Boolean) = step { it.setDeep(deep) }

    fun setUseList(on: Boolean) {
        if (on == useList) return
        useListState.value = on
        replan()
    }

    fun setSplit(to: Split) {
        if (to == split) return
        splitState.value = to
        replan()
    }

    /** Add Folder…: `tree`, read where it is or copied in, stacked on its own. */
    fun addFolder(tree: Uri) = bring(tree, asParent = false)

    /** Add Subfolders of…: `tree` copied in, each folder inside it stacked. */
    fun addParent(tree: Uri) = bring(tree, asParent = true)

    /** Cancel beside a copy: nothing of it is added. */
    fun cancelBringing() {
        when (val now = bringing) {
            Bringing.Idle -> Unit
            is Bringing.Reading -> now.cancel.cancel()
            is Bringing.Copying -> now.cancel.cancel()
        }
    }

    /** Start: the sheet closes and the run begins with the plan shown. */
    fun start() {
        val plan = (planning as? Planning.Planned)?.plan ?: return
        if (!canStart) return
        close()
        model.setPanel(Panel.Closed)
        model.startBatch(plan)
    }

    /** The sheet closed: what it planned, listed or copied stops. */
    fun close() {
        model.dismiss(Presented.Batch(this))
        (planning as? Planning.Working)?.job?.cancel()
        listing?.cancel()
        listing = null
        cancelBringing()
    }

    // ------------------------------------------------------------ the engine's folders and plan

    private fun step(change: (BatchSources) -> BatchSourcesNow) {
        val was = now
        now = change(sources)
        if (was.parents != now.parents || was.deep != now.deep) relist()
        if (was.entries != now.entries) replan()
    }

    /** List the parents' folders at the depth asked; the engine ignores a listing at another depth or of a parent gone. */
    private fun relist() {
        listing?.cancel()
        val (parents, deep) = now.parents to now.deep
        if (parents.isEmpty()) {
            listing = null
            return
        }
        listing = model.launch {
            val lease = model.access(parents)
            try {
                for (parent in parents) {
                    val found = try {
                        Request().ask { foldersInside(it, parent, deep) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        model.report(e)
                        return@launch
                    }
                    step { it.listed(parent, deep, found) }
                }
            } finally {
                lease.close()
            }
        }
    }

    /** The list was sorted: a plan that has it is made again. */
    internal fun listSorted() {
        if (useList) replan()
    }

    private fun replan() {
        val words = model.words ?: return
        val folders = now.entries.map { it.folder }
        val inputs = folders.map<String, BatchInput> { BatchInput.Folder(it) }.toMutableList()
        val list = model.working.list
        val withList = useList && listUsable
        // The engine names the list's stacks with this.
        if (withList) inputs.add(0, BatchInput.List(list, model.string(R.string.batch_the_list)))
        (planning as? Planning.Working)?.job?.cancel()
        if (inputs.isEmpty()) return setPlanning(Planning.None)
        val (split, decoder) = split to model.settings.rawDecoder
        val job = model.scope.launch(start = CoroutineStart.LAZY) {
            val me = coroutineContext.job
            // The folders' mirrors (and the list's), held while they are read.
            val lease = model.access(folders + if (withList) list.files else emptyList())
            try {
                val made = Request().ask { planBatch(it, inputs, split, list.source, decoder, words) }
                if ((planning as? Planning.Working)?.job === me) setPlanning(Planning.Planned(made))
            } catch (e: EngineException.Canceled) {
                // A newer plan took its place.
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Said in the summary, not left on its spinner.
                if ((planning as? Planning.Working)?.job === me) setPlanning(Planning.Failed(model.message(e)))
            } finally {
                lease.close()
            }
        }
        setPlanning(Planning.Working(planning.shown, job))
        job.start()
    }

    private fun setPlanning(to: Planning) {
        if (to.name != planning.name) stateLog.debug { "batch plan: ${planning.name} → ${to.name}" }
        planningState.value = to
    }

    private fun setBringing(to: Bringing) {
        if (to.name != bringing.name) stateLog.debug { "batch folder: ${bringing.name} → ${to.name}" }
        bringingState.value = to
    }

    // ------------------------------------------------------------ folders picked

    private fun bring(tree: Uri, asParent: Boolean) {
        if (bringing != Bringing.Idle) return
        val cancel = FetchCancel()
        setBringing(Bringing.Reading(cancel))
        model.launch {
            try {
                val path = if (asParent) bringParent(tree, cancel) else bringFolder(tree, cancel)
                if (path != null && !cancel.isCanceled) {
                    if (asParent) step { it.addParent(path) } else step { it.addFolders(listOf(path)) }
                }
            } finally {
                setBringing(Bringing.Idle)
            }
        }
    }

    /** `tree`'s path to stack: its mirror where it can be read in place, else a copy. */
    private suspend fun bringFolder(tree: Uri, cancel: FetchCancel): String? {
        val context = model.context
        val listed = try {
            Blocking.run { listFolder(context, tree) }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            log.info { "a batch's folder couldn't be listed: ${e.javaClass.simpleName}" }
            return say(model.string(R.string.add_unreadable))
        }
        val (name, images) = listed
        if (images.isEmpty()) return say(model.string(R.string.batch_folder_empty, name))
        val source = Blocking.run { FileSource.of(context, tree) }
        val copies = Blocking.run {
            context.getSharedPreferences(CHOICES, Context.MODE_PRIVATE).getBoolean(source.preferenceKey, source.copiesByDefault)
        }
        var taken: Uri? = null
        if (source.readsInPlace && !copies) {
            when (val kept = model.keep(tree)) {
                is Kept.There -> return kept.folder
                is Kept.Failed -> if (kept.why == Mirror.Why.UNREADABLE) {
                    // Its provider's descriptors can't be read again: copied instead.
                    log.info { "a batch's folder is copied: it can't be read where it is" }
                    if (kept.taken) taken = tree
                } else {
                    return say(model.accessNotKept(name))
                }
            }
        }
        val path = if (cancel.isCanceled) null else copyIn(name, listOf("" to images), cancel)
        // Needed only for the copy; one another stack uses stays.
        taken?.let { model.releaseGrant(it) }
        return path
    }

    /** A copy of `tree` with each folder inside it that holds frames, at every depth. */
    private suspend fun bringParent(tree: Uri, cancel: FetchCancel): String? {
        val context = model.context
        val walked = try {
            Blocking.run { walkParent(context, tree, cancel) }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            log.info { "a batch's parent couldn't be listed: ${e.javaClass.simpleName}" }
            return say(model.string(R.string.add_unreadable))
        }
        if (cancel.isCanceled) return null
        val (name, folders) = walked
        if (folders.isEmpty()) return say(model.string(R.string.batch_no_subfolders, name))
        log.info { "a batch's parent is copied: ${folders.size} folders" }
        return copyIn(name, folders, cancel)
    }

    /**
     * Copy `folders` (each a path inside the copy and its frames) into a
     * new import named `name`, whole or not at all. Its folder's path, or
     * none when stopped or nothing came through.
     */
    private suspend fun copyIn(
        name: String,
        folders: List<Pair<String, List<PickedImage>>>,
        cancel: FetchCancel,
    ): String? {
        val bytes = folders.sumOf { (_, images) -> images.sumOf { it.bytes } }
        val free = try {
            model.files.free()
        } catch (e: IOException) {
            return say(model.message(e))
        }
        if (bytes > free) return say(model.string(R.string.add_not_enough_space, model.sizeText(bytes), model.sizeText(free)))
        val into = try {
            Blocking.run { model.files.newImport(name) }
        } catch (e: IOException) {
            return say(model.message(e))
        }
        val total = folders.sumOf { it.second.size }
        setBringing(Bringing.Copying(FetchProgress(0, total), cancel))
        var done = 0
        var failed = 0
        copying@ for ((inside, images) in folders) {
            val folder = if (inside.isEmpty()) into.part else File(into.part, inside)
            for (image in images) {
                if (cancel.isCanceled) break@copying
                val copied = Blocking.run(urgent = false) {
                    folder.mkdirs()
                    copyDocument(model.context, image.uri, unused(folder, image.name), cancel)
                }
                when (copied) {
                    Copied.DONE -> Unit
                    Copied.FAILED -> failed += 1
                    Copied.CANCELED -> break@copying
                }
                done += 1
                (bringing as? Bringing.Copying)?.takeIf { it.cancel === cancel }?.let {
                    setBringing(it.copy(progress = it.progress.copy(done = done)))
                }
            }
        }
        log.info { "a batch's folder: ${done - failed} of $total files copied" }
        val committed = Blocking.run {
            when {
                cancel.isCanceled || done == failed -> false.also { into.discard() }
                into.commit() -> true
                else -> false.also { into.discard() }
            }
        }
        if (cancel.isCanceled) return null
        if (!committed) return say(model.context.resources.getQuantityString(R.plurals.add_copy_failed, total, total))
        if (failed > 0) say(model.context.resources.getQuantityString(R.plurals.add_copy_failed, failed, failed))
        return into.folder.path
    }

    /** Said in the sheet's alert; nothing is added. */
    private fun say(text: String): String? {
        model.error = ErrorMessage(null, text)
        return null
    }

    private companion object {
        /** Folders inside a parent deeper than this aren't looked into. */
        const val DEPTH = 8

        /** `name` in `folder`, numbered when taken. Blocking. */
        fun unused(folder: File, name: String): File {
            val safe = name.replace('/', '_')
            val dot = safe.lastIndexOf('.')
            val (stem, ext) = if (dot > 0) safe.substring(0, dot) to safe.substring(dot) else safe to ""
            var file = File(folder, safe)
            var n = 2
            while (file.exists()) {
                file = File(folder, "$stem $n$ext")
                n += 1
            }
            return file
        }

        /** The folder's name and the frames directly in it. Blocking. */
        fun listFolder(context: Context, tree: Uri): Pair<String, List<PickedImage>> {
            val name = Documents.describe(context, Documents.treeDocument(tree))?.first ?: throw IOException("the folder has no name")
            val images = Documents.children(context, tree)
                .filter { !it.isFolder && isFrame(it.name) }
                .map { PickedImage(it.uri, it.name, it.bytes) }
            return name to images
        }

        /** The parent's name and each folder inside it holding frames, by its path inside it. Blocking. */
        fun walkParent(context: Context, tree: Uri, cancel: FetchCancel): Pair<String, List<Pair<String, List<PickedImage>>>> {
            val name = Documents.describe(context, Documents.treeDocument(tree))?.first ?: throw IOException("the folder has no name")
            val found = mutableListOf<Pair<String, List<PickedImage>>>()
            fun walk(document: String, inside: String, depth: Int) {
                if (cancel.isCanceled || depth > DEPTH) return
                val children = children(context, tree, document)
                if (inside.isNotEmpty()) {
                    val images = children.filter { !it.second.isFolder && isFrame(it.second.name) }
                        .map { PickedImage(it.second.uri, it.second.name, it.second.bytes) }
                    if (images.isNotEmpty()) found += inside to images
                }
                for ((id, child) in children) {
                    if (!child.isFolder || child.name.startsWith(".")) continue
                    val folder = child.name.replace('/', '_')
                    walk(id, if (inside.isEmpty()) folder else "$inside/$folder", depth + 1)
                }
            }
            walk(DocumentsContract.getTreeDocumentId(tree), "", 0)
            return name to found
        }

        /** The children of document `id` inside `tree`, each with its id. Blocking; throws when the provider can't list it. */
        fun children(context: Context, tree: Uri, id: String): List<Pair<String, Document>> {
            val listing = DocumentsContract.buildChildDocumentsUriUsingTree(tree, id)
            val columns = arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_SIZE,
            )
            val cursor = context.contentResolver.query(listing, columns, null, null, null)
                ?: throw IOException("the provider listed nothing")
            return cursor.use {
                buildList {
                    while (it.moveToNext()) {
                        val child = it.getString(0) ?: continue
                        val name = it.getString(1) ?: continue
                        val size = if (it.isNull(3)) 0L else it.getLong(3)
                        add(child to Document(DocumentsContract.buildDocumentUriUsingTree(tree, child), name, it.getString(2), size))
                    }
                }
            }
        }
    }
}
