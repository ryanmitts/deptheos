package com.deptheos.app.ui

import android.text.format.DateFormat
import android.text.format.DateUtils
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.FloatingActionButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Snackbar
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.contentColorFor
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLocale
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import com.deptheos.app.R
import com.deptheos.app.model.AppModel
import com.deptheos.app.model.DeleteUndo
import com.deptheos.app.model.HistoryModel
import com.deptheos.app.model.LibraryDaySection
import com.deptheos.app.model.LibrarySelecting
import com.deptheos.app.model.LibraryShown
import com.deptheos.app.model.LibraryStack
import com.deptheos.app.model.PickedInto
import com.deptheos.app.model.SampleCopy
import com.deptheos.app.model.SampleStack
import com.deptheos.app.model.Screen
import com.deptheos.app.model.canTakeBurst
import com.deptheos.app.model.deleteStacks
import com.deptheos.app.model.dismissUndo
import com.deptheos.app.model.newStack
import com.deptheos.app.model.openCamera
import com.deptheos.app.model.openNewBatch
import com.deptheos.app.model.trySample
import com.deptheos.app.model.undoDelete
import java.util.Date
import uniffi.deptheos_ffi.LibraryFilter
import uniffi.deptheos_ffi.UnstackedInfo

/** The middle dot that joins the parts of a line (docs/terms-and-usage.md). */
internal const val SEPARATOR = " · "

/** Tiles at least this wide, two columns at the least. */
private val TILE_MIN = 150.dp
private val GUTTER = 12.dp
/** At least this wide, the Library shows a leading NavigationRail. */
private val LIBRARY_WIDE = 840.dp
/** Unfolded foldables and medium widths constrain the filter row to this width. */
private val FILTER_MAX = 440.dp

/**
 * The Library: every stack as a tile by its newest render's day, a
 * batch's stacks in a card, the stacks never stacked above them, and
 * Recently Deleted's row last (ADR-140). Tap opens a stack at its working
 * version; a long press shows its menu, whose Select starts selecting.
 * Wide windows show a leading NavigationRail for filters, Recently
 * Deleted and Settings.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LibraryScreen(model: AppModel) {
    val library = model.library
    val selecting = library.selecting
    val search = library.search
    val shown = library.shown
    BackHandler(selecting is LibrarySelecting.On) { library.setSelecting(LibrarySelecting.Off) }
    BackHandler(selecting is LibrarySelecting.Off && search != null) { library.setSearch(null) }
    // Another stack going on screen keeps the one it replaces: read them again on the way back.
    LaunchedEffect(Unit) { model.history.refreshUnstacked() }
    val density = LocalDensity.current
    val windowWidth = with(density) { LocalWindowInfo.current.containerSize.width.toDp() }
    val wide = windowWidth >= LIBRARY_WIDE
    val verticalFold = rememberVerticalFold()
    val scroll = TopAppBarDefaults.enterAlwaysScrollBehavior()
    Row(Modifier.fillMaxSize()) {
        if (wide) {
            LibraryRail(model)
        }
        Scaffold(
            modifier = Modifier.weight(1f).nestedScroll(scroll.nestedScrollConnection),
            contentWindowInsets = if (wide) ScreenInsets.only(WindowInsetsSides.Vertical + WindowInsetsSides.End) else ScreenInsets,
            topBar = {
                when {
                    selecting is LibrarySelecting.On -> SelectionBar(model, selecting, wide)
                    search != null -> SearchBar(model, search, wide)
                    else -> TopAppBar(
                        title = {
                            Column {
                                Text(
                                    stringResource(R.string.library),
                                    style = MaterialTheme.typography.titleLarge,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                if (!library.isEmpty && shown != null) {
                                    Text(
                                        shown.tiles.countLine,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        },
                        actions = { LibraryActions(model, showSettings = !wide) },
                        windowInsets = if (wide) TopBarInsets.only(WindowInsetsSides.Top + WindowInsetsSides.End) else TopBarInsets,
                        scrollBehavior = scroll,
                    )
                }
            },
            floatingActionButton = {
                if (!wide && selecting is LibrarySelecting.Off && !library.isEmpty) {
                    // A FAB has no disabled state: grayed as a disabled button while busy (`AppModel.newStack`).
                    val enabled = model.engine != null && !model.busy
                    val off = MaterialTheme.colorScheme.onSurface
                    ExtendedFloatingActionButton(
                        onClick = { if (enabled) model.newStack() },
                        icon = { Icon(painterResource(R.drawable.ic_add), contentDescription = null) },
                        text = { Text(stringResource(R.string.library_new_stack)) },
                        expanded = scroll.state.collapsedFraction < 0.5f,
                        modifier = if (enabled) Modifier else Modifier.semantics { disabled() },
                        containerColor = if (enabled) FloatingActionButtonDefaults.containerColor else off.copy(alpha = 0.12f),
                        contentColor = if (enabled) contentColorFor(FloatingActionButtonDefaults.containerColor) else off.copy(alpha = 0.38f),
                    )
                }
            },
            snackbarHost = { DeletedNotice(model) },
            // A batch's progress shows in Stacking's viewer: the bar keeps it in view and goes there.
            bottomBar = { LibraryBatchBar(model) },
        ) { padding ->
            Box(Modifier.fillMaxSize().padding(padding)) {
                if (shown != null) LibraryGrid(model, shown, wide = wide, verticalFold = verticalFold)
                if (model.sampleCopy is SampleCopy.Copying) CopyingSample()
            }
        }
    }
}

/** Leading rail on wide tablets: New Stack, the filters, Recently Deleted and Settings. */
@Composable
private fun LibraryRail(model: AppModel) {
    val library = model.library
    val enabled = model.engine != null && !model.busy
    val off = MaterialTheme.colorScheme.onSurface
    NavigationRail(
        modifier = Modifier.fillMaxHeight().windowInsetsPadding(ScreenInsets.only(WindowInsetsSides.Start + WindowInsetsSides.Vertical)),
        header = {
            if (!library.isEmpty) {
                FloatingActionButton(
                    onClick = { if (enabled) model.newStack() },
                    modifier = if (enabled) Modifier.padding(top = 8.dp) else Modifier.padding(top = 8.dp).semantics { disabled() },
                    containerColor = if (enabled) FloatingActionButtonDefaults.containerColor else off.copy(alpha = 0.12f),
                    contentColor = if (enabled) contentColorFor(FloatingActionButtonDefaults.containerColor) else off.copy(alpha = 0.38f),
                ) {
                    Icon(painterResource(R.drawable.ic_add), stringResource(R.string.library_new_stack))
                }
            }
        },
    ) {
        NavigationRailItem(
            selected = library.filter == LibraryFilter.ALL,
            onClick = { library.setFilter(LibraryFilter.ALL) },
            icon = { Icon(painterResource(R.drawable.ic_photo_library), null) },
            label = { Text(stringResource(R.string.library_filter_all), maxLines = 1, overflow = TextOverflow.Ellipsis) },
        )
        NavigationRailItem(
            selected = library.filter == LibraryFilter.STARRED,
            onClick = { library.setFilter(LibraryFilter.STARRED) },
            icon = { Icon(painterResource(R.drawable.ic_star), null) },
            label = { Text(stringResource(R.string.library_filter_starred), maxLines = 1, overflow = TextOverflow.Ellipsis) },
        )
        NavigationRailItem(
            selected = library.filter == LibraryFilter.FAILED,
            onClick = { library.setFilter(LibraryFilter.FAILED) },
            icon = { Icon(painterResource(R.drawable.ic_error_outline), null) },
            label = { Text(stringResource(R.string.library_filter_failed), maxLines = 1, overflow = TextOverflow.Ellipsis) },
        )
        Spacer(Modifier.weight(1f))
        NavigationRailItem(
            selected = false,
            onClick = { model.setScreen(Screen.RecentlyDeleted) },
            icon = { Icon(painterResource(R.drawable.ic_delete), null) },
            label = { Text(stringResource(R.string.recently_deleted), maxLines = 1, overflow = TextOverflow.Ellipsis) },
        )
        NavigationRailItem(
            selected = false,
            onClick = { model.setScreen(Screen.Settings) },
            icon = { Icon(painterResource(R.drawable.ic_settings), null) },
            label = { Text(stringResource(R.string.library_settings), maxLines = 1, overflow = TextOverflow.Ellipsis) },
        )
    }
}

/** Search, Settings (when not in the rail), and the menu with New Batch…, Try a Sample Stack and Select. */
@Composable
private fun LibraryActions(model: AppModel, showSettings: Boolean = true) {
    val library = model.library
    if (!library.isEmpty) {
        IconButton(onClick = { library.setSearch("") }) {
            Icon(painterResource(R.drawable.ic_search), stringResource(R.string.library_search))
        }
    }
    if (showSettings) {
        IconButton(onClick = { model.setScreen(Screen.Settings) }) {
            Icon(painterResource(R.drawable.ic_settings), stringResource(R.string.library_settings))
        }
    }
    var menu by remember { mutableStateOf(MoreMenu.CLOSED) }
    Box {
        IconButton(onClick = { menu = MoreMenu.ACTIONS }) {
            Icon(painterResource(R.drawable.ic_more), stringResource(R.string.library_more))
        }
        DropdownMenu(expanded = menu == MoreMenu.ACTIONS, onDismissRequest = { menu = MoreMenu.CLOSED }) {
            if (model.canTakeBurst) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.camera_take_burst)) },
                    enabled = model.engine != null && !model.held,
                    onClick = {
                        menu = MoreMenu.CLOSED
                        model.openCamera()
                    },
                )
            }
            DropdownMenuItem(
                text = { Text(stringResource(R.string.library_new_batch)) },
                enabled = model.engine != null && !model.libraryHeld,
                onClick = {
                    menu = MoreMenu.CLOSED
                    model.openNewBatch()
                },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.try_sample_stack)) },
                enabled = model.engine != null && !model.libraryHeld,
                onClick = { menu = MoreMenu.SAMPLES },
            )
            if (!library.isEmpty) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.library_select)) },
                    onClick = {
                        menu = MoreMenu.CLOSED
                        library.setSelecting(LibrarySelecting.On(emptySet()))
                    },
                )
            }
        }
        DropdownMenu(expanded = menu == MoreMenu.SAMPLES, onDismissRequest = { menu = MoreMenu.CLOSED }) {
            SampleItems(model) { menu = MoreMenu.CLOSED }
        }
    }
}

/** The Library's More menu: closed, its actions, or the sample stacks Try a Sample Stack lists in their place. */
private enum class MoreMenu { CLOSED, ACTIONS, SAMPLES }

/** While selecting: how many, and Delete. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SelectionBar(model: AppModel, selecting: LibrarySelecting.On, wide: Boolean) {
    val count = selecting.stacks.size
    TopAppBar(
        windowInsets = if (wide) TopBarInsets.only(WindowInsetsSides.Top + WindowInsetsSides.End) else TopBarInsets,
        title = { Text(pluralStringResource(R.plurals.library_selected, count, count)) },
        navigationIcon = {
            IconButton(onClick = { model.library.setSelecting(LibrarySelecting.Off) }) {
                Icon(painterResource(R.drawable.ic_close), stringResource(R.string.library_close))
            }
        },
        actions = {
            IconButton(
                onClick = { model.deleteStacks(selecting.stacks.toList()) },
                enabled = count > 0 && !model.libraryHeld,
            ) {
                Icon(painterResource(R.drawable.ic_delete), stringResource(R.string.library_delete_selected))
            }
        },
    )
}

/** The search field in the bar's place; Back or × closes it. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SearchBar(model: AppModel, query: String, wide: Boolean) {
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    TopAppBar(
        windowInsets = if (wide) TopBarInsets.only(WindowInsetsSides.Top + WindowInsetsSides.End) else TopBarInsets,
        title = {
            TextField(
                value = query,
                onValueChange = { model.library.setSearch(it) },
                modifier = Modifier.fillMaxWidth().focusRequester(focus),
                placeholder = { Text(stringResource(R.string.library_search_hint)) },
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { keyboard?.hide() }),
                colors = TextFieldDefaults.colors(
                    focusedContainerColor = Color.Transparent,
                    unfocusedContainerColor = Color.Transparent,
                    focusedIndicatorColor = Color.Transparent,
                    unfocusedIndicatorColor = Color.Transparent,
                ),
            )
        },
        navigationIcon = {
            IconButton(onClick = { model.library.setSearch(null) }) {
                Icon(painterResource(R.drawable.ic_arrow_back), stringResource(R.string.library_close))
            }
        },
        actions = {
            if (query.isNotEmpty()) {
                IconButton(onClick = { model.library.setSearch("") }) {
                    Icon(painterResource(R.drawable.ic_close), stringResource(R.string.library_close))
                }
            }
        },
    )
    LaunchedEffect(Unit) { focus.requestFocus() }
}

/** Each sample by name, with its frames and how it was shot. */
@Composable
private fun SampleItems(model: AppModel, picked: () -> Unit) {
    SampleStack.offered.forEach { sample ->
        DropdownMenuItem(
            text = {
                Column {
                    Text(stringResource(sample.title))
                    Text(
                        stringResource(sample.detail),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            enabled = !model.busy,
            onClick = {
                picked()
                model.trySample(sample)
            },
        )
    }
}

/** The filter, the stacks never stacked, each day's tiles and batches, then Recently Deleted. */
@Composable
private fun LibraryGrid(model: AppModel, shown: LibraryShown, wide: Boolean, verticalFold: Boolean) {
    val library = model.library
    val filter = library.filter
    val query = library.search?.trim().orEmpty()
    val unstacked = if (filter == LibraryFilter.ALL) shown.unstacked else emptyList()
    BoxWithConstraints(Modifier.fillMaxSize()) {
        // Columns as wide as fit, at least two; an even count across a vertical fold so tiles never straddle the crease.
        val rawColumns = maxOf(2, ((maxWidth - 32.dp + GUTTER) / (TILE_MIN + GUTTER)).toInt())
        val columns = if (verticalFold && rawColumns % 2 != 0) maxOf(2, rawColumns - 1) else rawColumns
        val horizontalPad = if (maxWidth >= 600.dp) 20.dp else 16.dp
        LazyVerticalGrid(
            columns = GridCells.Fixed(columns),
            contentPadding = PaddingValues(start = horizontalPad, end = horizontalPad, top = 4.dp, bottom = 96.dp),
            horizontalArrangement = Arrangement.spacedBy(GUTTER),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            if (!wide && !library.isEmpty) {
                fullSpan("filter") { FilterRow(model) }
            }
            if (filter == LibraryFilter.FAILED && shown.days.isNotEmpty()) {
                fullSpan("delete failed") {
                    val failed = shown.failed
                    OutlinedButton(
                        onClick = { model.deleteStacks(failed) },
                        enabled = !model.libraryHeld,
                    ) {
                        Text(
                            if (query.isNotEmpty()) {
                                pluralStringResource(R.plurals.delete_failed_stacks, failed.size, failed.size)
                            } else {
                                stringResource(R.string.delete_all_failed_stacks)
                            },
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }
            var firstHeading = true
            if (unstacked.isNotEmpty()) {
                unstackedSection(model, unstacked, first = firstHeading)
                firstHeading = false
            }
            for (day in shown.days) {
                daySection(model, day, columns, first = firstHeading)
                firstHeading = false
            }
            // Not under an empty filter's or search's state, and the wide rail already links to Recently Deleted.
            if (!wide && (shown.days.isNotEmpty() || unstacked.isNotEmpty())) {
                fullSpan("recently deleted") { DeletedRow(model) }
            }
        }
        if (unstacked.isEmpty()) EmptyStates(model, shown, query)
    }
}

private fun LazyGridScope.fullSpan(key: String, content: @Composable () -> Unit) {
    item(key = key, span = { GridItemSpan(maxLineSpan) }, contentType = key) { content() }
}

/** All Stacks, Starred and Failed. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FilterRow(model: AppModel) {
    val library = model.library
    val filters = listOf(
        LibraryFilter.ALL to R.string.library_filter_all,
        LibraryFilter.STARRED to R.string.library_filter_starred,
        LibraryFilter.FAILED to R.string.library_filter_failed,
    )
    SingleChoiceSegmentedButtonRow(Modifier.widthIn(max = FILTER_MAX).fillMaxWidth()) {
        filters.forEachIndexed { index, (filter, label) ->
            SegmentedButton(
                selected = library.filter == filter,
                onClick = { library.setFilter(filter) },
                shape = SegmentedButtonDefaults.itemShape(index, filters.size),
            ) {
                Text(stringResource(label), maxLines = 1)
            }
        }
    }
}

/** Stacks with frames and no render, above the days: tap to bring their frames and settings back. */
private fun LazyGridScope.unstackedSection(model: AppModel, stacks: List<UnstackedInfo>, first: Boolean) {
    fullSpan("unstacked") {
        SectionHeading(
            stringResource(R.string.library_not_stacked_yet),
            pluralStringResource(R.plurals.stacks_count, stacks.size, stacks.size),
            MaterialTheme.typography.titleMedium,
            first = first,
        )
    }
    items(stacks, key = { "u-${it.stack}" }) { UnstackedTile(model, it) }
}

private fun LazyGridScope.daySection(model: AppModel, day: LibraryDaySection, columns: Int, first: Boolean) {
    fullSpan("day-${day.day}") {
        SectionHeading(
            dayTitle(day.day),
            pluralStringResource(R.plurals.stacks_count, day.stackCount, day.stackCount),
            MaterialTheme.typography.titleLarge,
            first = first,
        )
    }
    for (group in day.groups) {
        when (group) {
            is LibraryDaySection.Group.Loose ->
                items(group.entries, key = { "s-${it.stack}" }) { LibraryTile(model, it) }
            is LibraryDaySection.Group.BatchRun ->
                fullSpan("batch-${group.batch.id}") { BatchCard(model, group, columns) }
        }
    }
}

@Composable
private fun SectionHeading(title: String, count: String, style: TextStyle, first: Boolean = false) {
    Row(
        Modifier.padding(top = if (first) 0.dp else 8.dp).semantics(mergeDescendants = true) {},
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.Bottom,
    ) {
        Text(title, style = style)
        Text(
            count,
            Modifier.padding(bottom = 2.dp),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** "Today", "Yesterday", or the date in the user's locale. */
@Composable
private fun dayTitle(daySeconds: Long): String {
    val ms = daySeconds * 1000
    return when {
        DateUtils.isToday(ms) -> stringResource(R.string.library_today)
        DateUtils.isToday(ms + DateUtils.DAY_IN_MILLIS) -> stringResource(R.string.library_yesterday)
        else -> DateFormat.format(DateFormat.getBestDateTimePattern(LocalLocale.current.platformLocale, "EEEEMMMMd"), ms).toString()
    }
}

/** A batch's stacks in a card: its name and line, its menu, and its tiles, folded on a tap. */
@Composable
private fun BatchCard(model: AppModel, run: LibraryDaySection.Group.BatchRun, columns: Int) {
    val library = model.library
    val words = model.words ?: return
    val open = run.batch.id !in library.folded
    val failed = run.entries.filter { it.content is LibraryStack.Content.Failure }.map { it.stack }
    val context = LocalContext.current
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier.padding(top = 4.dp),
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                val state = stringResource(if (open) R.string.batch_expanded else R.string.batch_collapsed)
                Row(
                    Modifier
                        .weight(1f)
                        .clickable { library.toggleFolded(run.batch.id) }
                        .semantics(mergeDescendants = true) { stateDescription = state },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        painterResource(if (open) R.drawable.ic_expand_more else R.drawable.ic_chevron_right),
                        contentDescription = null,
                    )
                    Column(Modifier.padding(start = 6.dp)) {
                        // The engine's name for the batch.
                        Text(words.batchLabel(run.batch), style = MaterialTheme.typography.titleSmall)
                        val error = MaterialTheme.colorScheme.error
                        val line = listOf(
                            stringResource(R.string.library_batch),
                            pluralStringResource(R.plurals.stacks_count, run.entries.size, run.entries.size),
                            DateFormat.getTimeFormat(context).format(Date(run.startedMs)),
                        ).joinToString(SEPARATOR)
                        val failedText = pluralStringResource(R.plurals.batch_failed, run.failed, run.failed)
                        Text(
                            buildAnnotatedString {
                                append(line)
                                if (run.failed > 0) {
                                    append(SEPARATOR)
                                    withStyle(SpanStyle(color = error)) { append(failedText) }
                                }
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                var menu by remember { mutableStateOf(false) }
                Box {
                    IconButton(onClick = { menu = true }) {
                        Icon(painterResource(R.drawable.ic_more), stringResource(R.string.batch_options))
                    }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        DropdownMenuItem(
                            text = {
                                Text(
                                    if (failed.isEmpty()) {
                                        stringResource(R.string.delete_failed_stacks_none)
                                    } else {
                                        pluralStringResource(R.plurals.delete_failed_stacks, failed.size, failed.size)
                                    },
                                )
                            },
                            enabled = !model.libraryHeld && failed.isNotEmpty(),
                            onClick = {
                                menu = false
                                model.deleteStacks(failed)
                            },
                        )
                        DropdownMenuItem(
                            text = { Text(pluralStringResource(R.plurals.delete_batch, run.entries.size, run.entries.size)) },
                            enabled = !model.libraryHeld,
                            onClick = {
                                menu = false
                                model.deleteStacks(run.entries.map { it.stack })
                            },
                        )
                    }
                }
            }
            if (open) {
                for (row in run.entries.chunked(columns)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(GUTTER)) {
                        for (entry in row) Box(Modifier.weight(1f)) { LibraryTile(model, entry) }
                        repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
                    }
                }
            }
        }
    }
}

/** The Library's last row, with Recently Deleted's count. */
@Composable
private fun DeletedRow(model: AppModel) {
    Surface(
        onClick = { model.setScreen(Screen.RecentlyDeleted) },
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier.padding(top = 8.dp),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(painterResource(R.drawable.ic_delete), contentDescription = null)
            Text(stringResource(R.string.recently_deleted), Modifier.weight(1f).padding(start = 16.dp))
            Text(
                "%d".format(model.history.deleted.size),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Icon(
                painterResource(R.drawable.ic_chevron_right),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** What shows where the grid has nothing: the empty Library, a filter's, or a search's. */
@Composable
private fun EmptyStates(model: AppModel, shown: LibraryShown, query: String) {
    when {
        model.history.read == HistoryModel.Read.UNREAD -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            CircularProgressIndicator()
        }
        model.library.isEmpty -> EmptyLibrary(model)
        shown.days.isNotEmpty() -> Unit
        query.isNotEmpty() -> Unavailable(
            stringResource(R.string.library_no_results, query),
            stringResource(R.string.library_no_results_text),
        )
        model.library.filter == LibraryFilter.STARRED -> Unavailable(stringResource(R.string.library_no_starred), null)
        model.library.filter == LibraryFilter.FAILED -> Unavailable(stringResource(R.string.library_no_failed), null)
    }
}

@Composable
private fun Unavailable(title: String, text: String?) {
    Column(
        Modifier.fillMaxSize().padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(title, style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
        text?.let {
            Text(
                it,
                Modifier.padding(top = 8.dp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
    }
}

/** The empty Library: what the app is for, and the ways in. */
@Composable
private fun EmptyLibrary(model: AppModel) = BoxWithConstraints(Modifier.fillMaxSize()) {
    // Centered when it fits, scrolled when it doesn't (landscape, large text).
    Column(
        Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).heightIn(min = maxHeight).padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(stringResource(R.string.add_focus_bracket), style = MaterialTheme.typography.headlineSmall)
        Text(
            stringResource(R.string.add_focus_bracket_text),
            Modifier.padding(top = 12.dp, bottom = 24.dp).widthIn(max = 420.dp),
            textAlign = TextAlign.Center,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        val enabled = model.engine != null && !model.libraryHeld
        Button(onClick = { model.newStack() }, enabled = enabled) {
            Text(stringResource(R.string.library_new_stack))
        }
        // Into a new stack, as New Stack then the picker.
        Box(Modifier.padding(top = 8.dp)) {
            AddButtons(model, rememberFramePickers(model, PickedInto.NEW_STACK), enabled)
        }
        var open by remember { mutableStateOf(false) }
        Box(Modifier.padding(top = 8.dp)) {
            OutlinedButton(onClick = { open = true }, enabled = enabled) {
                Text(stringResource(R.string.try_sample_stack))
            }
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                SampleItems(model) { open = false }
            }
        }
        // What was deleted can still come back.
        if (model.history.deleted.isNotEmpty()) {
            TextButton(onClick = { model.setScreen(Screen.RecentlyDeleted) }, Modifier.padding(top = 8.dp)) {
                Text(stringResource(R.string.recently_deleted))
            }
        }
    }
}

/** After a delete: the engine's "Bee #2 moved to Recently Deleted." with Undo, here and in Renders; it slides in from `edge`. */
@Composable
internal fun DeletedNotice(model: AppModel, modifier: Modifier = Modifier, edge: Alignment.Vertical = Alignment.Bottom) {
    val offer = model.deleteUndo.offer
    val from = if (edge == Alignment.Top) -1 else 1
    AnimatedVisibility(
        visible = offer != null,
        modifier = modifier,
        enter = slideInVertically { it * from } + fadeIn(),
        exit = slideOutVertically { it * from } + fadeOut(),
    ) {
        // Kept through its exit.
        var last by remember { mutableStateOf(offer) }
        if (offer != null) last = offer
        val shown = last ?: return@AnimatedVisibility
        Snackbar(
            modifier = Modifier
                .padding(12.dp)
                .clickable { model.dismissUndo() }
                .semantics { liveRegion = LiveRegionMode.Polite },
            action = {
                if (model.deleteUndo is DeleteUndo.Restoring) {
                    CircularProgressIndicator(Modifier.padding(8.dp).size(20.dp), strokeWidth = 2.dp)
                } else {
                    TextButton(onClick = { model.undoDelete() }, enabled = !model.busy) {
                        Text(stringResource(R.string.undo))
                    }
                }
            },
        ) {
            Text(shown.text, maxLines = 3)
        }
    }
}

@Composable
private fun CopyingSample() {
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.scrim.copy(alpha = 0.32f)) {
        Column(verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
            Surface(shape = RoundedCornerShape(16.dp), tonalElevation = 6.dp) {
                Column(Modifier.padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    CircularProgressIndicator()
                    Text(stringResource(R.string.copying_sample), Modifier.padding(top = 16.dp))
                }
            }
        }
    }
}
