package com.deptheos.app.model

import androidx.annotation.MainThread
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import android.text.format.Formatter
import com.deptheos.app.R
import uniffi.deptheos_ffi.Batch
import uniffi.deptheos_ffi.FailureInfo
import uniffi.deptheos_ffi.LibraryDay
import uniffi.deptheos_ffi.LibraryFailure
import uniffi.deptheos_ffi.LibraryFilter
import uniffi.deptheos_ffi.LibraryHistory
import uniffi.deptheos_ffi.LibraryRender
import uniffi.deptheos_ffi.LibraryRun
import uniffi.deptheos_ffi.LibraryTile
import uniffi.deptheos_ffi.LibraryTileKind
import uniffi.deptheos_ffi.LibraryTiles
import uniffi.deptheos_ffi.RenderInfo
import uniffi.deptheos_ffi.UnstackedInfo
import uniffi.deptheos_ffi.libraryTiles

/**
 * Selecting stacks in the Library, to delete several at once. The
 * selected leave as they leave the Library.
 *
 * Lifecycle: off, or on with the stacks selected. Changed only by
 * `LibraryModel.setSelecting`.
 *
 *     off ──Select (a tile's menu, the bar's menu)──▶ on(stacks)
 *     on ──tiles tapped──▶ on(others)
 *     on ──Back, ×, Delete, the Library left──▶ off
 */
sealed interface LibrarySelecting {
    data object Off : LibrarySelecting
    data class On(val stacks: Set<String>) : LibrarySelecting

    val selected: Set<String> get() = (this as? On)?.stacks.orEmpty()
}

/**
 * The Library as the user has it: its filter, search, selection and
 * folded batches, and Recently Deleted's list, kept across activities;
 * and the tiles they show, worked out by the engine (`libraryTiles`,
 * ADR-144) and matched with their renders and failures.
 */
@MainThread
class LibraryModel(private val app: AppModel) {
    private val filterState = mutableStateOf<LibraryFilter>(LibraryFilter.ALL)
    val filter: LibraryFilter get() = filterState.value

    /** The search typed; `null` with the search closed. */
    private val searchState = mutableStateOf<String?>(null)
    val search: String? get() = searchState.value

    private val selectingState = mutableStateOf<LibrarySelecting>(LibrarySelecting.Off)
    val selecting: LibrarySelecting get() = selectingState.value

    /** Batch cards folded, by batch. */
    var folded: Set<String> by mutableStateOf(emptySet())
        private set

    private val deletedListState = mutableStateOf<DeletedList>(DeletedList.Browsing)
    val deletedList: DeletedList get() = deletedListState.value

    fun setFilter(to: LibraryFilter) {
        if (to == filter) return
        stateLog.debug { "library filter: $filter → $to" }
        filterState.value = to
    }

    fun setSearch(to: String?) {
        if ((to == null) != (search == null)) stateLog.debug { "library search: ${if (to == null) "closed" else "open"}" }
        searchState.value = to
    }

    fun setSelecting(to: LibrarySelecting) {
        if (to == selecting) return
        if ((to is LibrarySelecting.On) != (selecting is LibrarySelecting.On)) {
            stateLog.debug { "library selecting: ${if (to is LibrarySelecting.On) "on" else "off"}" }
        }
        selectingState.value = to
    }

    /** Select `stack`, or let it go; the last let go ends the selection. */
    fun toggleSelected(stack: String) {
        val now = selecting.selected
        setSelecting(LibrarySelecting.On(if (stack in now) now - stack else now + stack))
    }

    fun toggleFolded(batch: String) {
        folded = if (batch in folded) folded - batch else folded + batch
    }

    fun setDeletedList(to: DeletedList) {
        if (to.name != deletedList.name) stateLog.debug { "recently deleted: ${deletedList.name} → ${to.name}" }
        deletedListState.value = to
    }

    /** What the filter and search let through, worked out again only when what it reads changes. */
    val shown: LibraryShown? by derivedStateOf { libraryShown() }

    /** Nothing in the Library at all. */
    val isEmpty: Boolean
        get() = app.history.renders.isEmpty() && app.history.failures.isEmpty() && unstacked.isEmpty()

    /** Stacks with frames and no render, the one on screen among them (the engine lists the others). */
    val unstacked: List<UnstackedInfo>
        get() {
            val working = app.working
            val others = app.history.unstacked.filter { it.stack != working.stack }
            val stacked = app.history.renders.any { it.stack == working.stack }
            if (working.list.files.isEmpty() || stacked) return others
            return others + UnstackedInfo(working.stack, app.stackName, app.rows.size.toUInt())
        }

    private fun libraryShown(): LibraryShown? {
        val words = app.words ?: return null
        val history = app.history
        val renders = history.renders
        val failures = history.failures
        val size = if (renders.isEmpty()) {
            null
        } else {
            history.sizeBytes(renders.map { it.id })?.let { Formatter.formatShortFileSize(app.context, it.toLong()) }
        }
        val library = LibraryHistory(
            renders = renders.map {
                LibraryRender(it.id, it.stack, it.stackName, it.name, it.picked, it.createdMs, it.batch)
            },
            failures = failures.map { LibraryFailure(it.id, it.stack, it.label, it.createdMs, it.batch) },
            unstacked = unstacked,
        )
        val tiles = libraryTiles(library, filter, search.orEmpty(), app.string(R.string.untitled_stack), size, words)
        val byId = renders.associateBy { it.id }
        val failuresById = failures.associateBy { it.id }
        return LibraryShown(
            unstacked = tiles.unstacked,
            days = tiles.days.map { LibraryDaySection.of(it, byId, failuresById) },
            failed = tiles.failed,
            tiles = tiles,
        )
    }
}

/** The engine's tiles, each with its renders or failure. */
data class LibraryShown(
    val unstacked: List<UnstackedInfo>,
    val days: List<LibraryDaySection>,
    /** Every failed stack shown, in order. */
    val failed: List<String>,
    /** For the counts and the count line. */
    val tiles: LibraryTiles,
) {
    /** Every stack shown, in order. */
    val stacks: List<String>
        get() = unstacked.map { it.stack } + days.flatMap { day -> day.groups.flatMap { it.entries.map { e -> e.stack } } }
}

/** A Library tile: a stack with the renders the filter and search let through, or a render-less stack's failed run. */
data class LibraryStack(
    val stack: String,
    val content: Content,
    /** All the stack's renders. */
    val total: Int,
    /** "4", or "2 of 4" when the filter or search lets two through. */
    val badge: String?,
) {
    sealed interface Content {
        /** Newest first, and the cover: the newest starred, else the newest. */
        data class Renders(val renders: List<RenderInfo>, val cover: RenderInfo) : Content
        data class Failure(val failure: FailureInfo) : Content
    }

    companion object {
        /** `null` when its render or failure has gone meanwhile. */
        fun of(tile: LibraryTile, renders: Map<String, RenderInfo>, failures: Map<String, FailureInfo>): LibraryStack? =
            when (val kind = tile.kind) {
                is LibraryTileKind.Renders -> renders[kind.cover]?.let { cover ->
                    LibraryStack(
                        tile.stack, Content.Renders(kind.shown.mapNotNull { renders[it] }, cover),
                        kind.total.toInt(), tile.badge,
                    )
                }
                is LibraryTileKind.Failed -> failures[kind.failure]?.let {
                    LibraryStack(tile.stack, Content.Failure(it), 0, tile.badge)
                }
            }
    }
}

/** A day's tiles, newest first: loose stacks side by side, a batch in a card. */
data class LibraryDaySection(
    /** When it starts, in seconds since 1970. */
    val day: Long,
    val stackCount: Int,
    val groups: List<Group>,
) {
    sealed interface Group {
        val key: String
        val entries: List<LibraryStack>

        data class Loose(override val key: String, override val entries: List<LibraryStack>) : Group

        data class BatchRun(
            val batch: Batch,
            override val entries: List<LibraryStack>,
            /** When the oldest shown was made, in milliseconds since 1970. */
            val startedMs: Long,
            val failed: Int,
        ) : Group {
            override val key get() = batch.id
        }
    }

    companion object {
        fun of(day: LibraryDay, renders: Map<String, RenderInfo>, failures: Map<String, FailureInfo>): LibraryDaySection {
            val entries = { tiles: List<LibraryTile> -> tiles.mapNotNull { LibraryStack.of(it, renders, failures) } }
            return LibraryDaySection(
                day.day, day.stacks.toInt(),
                day.runs.map { run ->
                    when (run) {
                        is LibraryRun.Loose -> Group.Loose("loose-${run.tiles.firstOrNull()?.stack}", entries(run.tiles))
                        is LibraryRun.Batch -> Group.BatchRun(run.batch, entries(run.tiles), run.startedMs, run.failed.toInt())
                    }
                },
            )
        }
    }
}
