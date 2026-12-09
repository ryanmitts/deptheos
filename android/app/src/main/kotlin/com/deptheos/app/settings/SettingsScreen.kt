package com.deptheos.app.settings

import androidx.activity.compose.PredictiveBackHandler
import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.deptheos.app.R
import com.deptheos.app.engine.AppLog
import com.deptheos.app.model.AppModel
import com.deptheos.app.model.showLibrary
import com.deptheos.app.ui.ScreenInsets
import com.deptheos.app.ui.TopBarInsets
import kotlin.coroutines.cancellation.CancellationException

/** Each lifecycle transition, one line. */
internal val stateLog = AppLog("state")

/** A page of Settings, pushed from the first. */
enum class SettingsPage(@StringRes val title: Int) {
    HOME(R.string.settings),
    EXPORT(R.string.settings_export),
    ALIGNMENT(R.string.settings_alignment),
    STORAGE(R.string.settings_storage),
    FOLDERS(R.string.settings_folders),
    BENCHMARK(R.string.settings_benchmark),
    DIAGNOSTICS(R.string.settings_diagnostics),
    ABOUT(R.string.settings_about),
    LICENSE(R.string.about_license),
    NOTICES(R.string.about_notices),
}

/**
 * Where Settings is.
 *
 * Lifecycle: the pages open, the first page at the bottom. Changed only by
 * `push` and `pop`; popping the first page leaves Settings for the Library.
 *
 *     [home] ──a row──▶ [home, page] ──a row (About's)──▶ [home, about, license]
 *     [… , page] ──Back──▶ [ …]
 *     [home] ──Back──▶ the Library
 */
class SettingsNavigation(private val leave: () -> Unit) {
    private val pagesState = mutableStateOf(listOf(SettingsPage.HOME))
    val page: SettingsPage get() = pagesState.value.last()

    fun push(page: SettingsPage) {
        val from = this.page
        stateLog.debug { "settings: $from → $page" }
        pagesState.value = pagesState.value + page
    }

    fun pop() {
        val pages = pagesState.value
        if (pages.size == 1) {
            leave()
            return
        }
        stateLog.debug { "settings: ${pages.last()} → ${pages[pages.size - 2]}" }
        pagesState.value = pages.dropLast(1)
    }
}

/**
 * Settings, from the Library's gear: the app's options as pages, a first
 * page of rows each opening one, in iOS's order. Export and Alignment are
 * the preferences the apps share, named and ranged by the engine
 * (ADR-150); Faster stacking, a switch on the first page; then Storage,
 * the Benchmark, Diagnostics and About. A
 * stack's own settings are never here.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(model: AppModel) {
    val navigation = remember { SettingsNavigation { model.showLibrary() } }
    var backProgress by remember { mutableFloatStateOf(0f) }
    PredictiveBackHandler { progress ->
        try {
            progress.collect { backProgress = it.progress }
            backProgress = 0f
            navigation.pop()
        } catch (e: CancellationException) {
            backProgress = 0f
            throw e
        }
    }
    val scroll = TopAppBarDefaults.pinnedScrollBehavior()
    Scaffold(
        modifier = Modifier
            .nestedScroll(scroll.nestedScrollConnection)
            .graphicsLayer { translationX = backProgress * size.width * 0.14f },
        // Clear of the keyboard too, so Export's file name stays in view as it is typed.
        contentWindowInsets = ScreenInsets,
        topBar = {
            TopAppBar(
                windowInsets = TopBarInsets,
                title = { Text(stringResource(navigation.page.title)) },
                navigationIcon = {
                    IconButton(onClick = { navigation.pop() }) {
                        Icon(painterResource(R.drawable.ic_arrow_back), contentDescription = stringResource(R.string.settings_back))
                    }
                },
                scrollBehavior = scroll,
            )
        },
    ) { padding ->
        AnimatedContent(
            targetState = navigation.page,
            transitionSpec = { fadeIn() togetherWith fadeOut() },
            modifier = Modifier.fillMaxSize().padding(padding),
            label = "settings page",
        ) { page ->
            when (page) {
                SettingsPage.HOME -> Home(model, navigation)
                SettingsPage.EXPORT -> ExportPage(model)
                SettingsPage.ALIGNMENT -> AlignmentPage(model)
                SettingsPage.STORAGE -> StoragePage(model, navigation)
                SettingsPage.FOLDERS -> FoldersPage(model)
                SettingsPage.BENCHMARK -> BenchmarkPage(model)
                SettingsPage.DIAGNOSTICS -> DiagnosticsPage(model)
                SettingsPage.ABOUT -> AboutPage(model, navigation)
                SettingsPage.LICENSE -> BundledText(LICENSE_FILE)
                SettingsPage.NOTICES -> BundledText(NOTICES_FILE)
            }
        }
    }
}

@Composable
private fun Home(model: AppModel, navigation: SettingsNavigation) {
    val groups = listOf(
        listOf(SettingsPage.EXPORT, SettingsPage.ALIGNMENT),
        listOf(SettingsPage.STORAGE),
        listOf(SettingsPage.BENCHMARK, SettingsPage.DIAGNOSTICS, SettingsPage.ABOUT),
    )
    SettingsColumn {
        groups.forEachIndexed { index, group ->
            if (index > 0) HorizontalDivider(Modifier.padding(vertical = 8.dp))
            group.forEach { page ->
                ListItem(
                    headlineContent = { Text(stringResource(page.title)) },
                    modifier = Modifier.clickable { navigation.push(page) },
                )
            }
            // Under the preferences, as on iOS.
            if (index == 0) {
                HorizontalDivider(Modifier.padding(vertical = 8.dp))
                FasterStacking(model)
            }
        }
    }
}

// ------------------------------------------------------------ the parts of a page

/** A page's scrolling column. */
@Composable
internal fun SettingsColumn(content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = 24.dp),
        content = content,
    )
}

/** A section's title, in the theme's primary color. */
@Composable
internal fun SectionHeader(text: String) {
    Text(
        text,
        Modifier.padding(start = 16.dp, end = 16.dp, top = 20.dp, bottom = 4.dp),
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
    )
}

/** The note under a section. */
@Composable
internal fun SectionFooter(text: String) {
    Text(
        text,
        Modifier.padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 8.dp),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/** A row with a switch, the whole row toggling it. */
@Composable
internal fun SwitchRow(
    title: String,
    help: String?,
    checked: Boolean,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
    onChange: (Boolean) -> Unit,
) {
    ListItem(
        headlineContent = { Text(title) },
        supportingContent = help?.let { { Text(it) } },
        trailingContent = { Switch(checked = checked, onCheckedChange = null, enabled = enabled) },
        modifier = modifier.toggleable(checked, enabled = enabled, role = Role.Switch) { onChange(it) },
    )
}

/** A row with its value at the end. */
@Composable
internal fun ValueRow(title: String, value: String) {
    ListItem(
        headlineContent = { Text(title) },
        trailingContent = { Text(value, style = MaterialTheme.typography.bodyMedium) },
    )
}

/** Reset to Defaults for the page's preferences, once one differs. */
@Composable
internal fun ResetButton(isDefault: Boolean, reset: () -> Unit) {
    TextButton(
        onClick = reset,
        enabled = !isDefault,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp),
        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 12.dp),
    ) {
        Text(stringResource(R.string.settings_reset))
    }
}

/** A choice: its value under its name (and `help`), picked in a dialog of radio buttons. */
@Composable
internal fun <T> ChoiceRow(
    title: String,
    help: String?,
    options: List<T>,
    selected: T,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
    label: (T) -> String,
    onPick: (T) -> Unit,
) {
    var choosing by remember { mutableStateOf(false) }
    ListItem(
        headlineContent = { Text(title) },
        supportingContent = {
            Column {
                Text(label(selected), color = if (enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                help?.let { Text(it) }
            }
        },
        modifier = modifier.clickable(enabled = enabled, role = Role.DropdownList) { choosing = true },
    )
    if (choosing) {
        AlertDialog(
            onDismissRequest = { choosing = false },
            title = { Text(title) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    options.forEach { option ->
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .selectable(option == selected, role = Role.RadioButton) {
                                    choosing = false
                                    onPick(option)
                                }
                                .padding(vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(selected = option == selected, onClick = null)
                            Text(label(option), Modifier.padding(start = 16.dp))
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { choosing = false }) { Text(stringResource(R.string.settings_cancel)) }
            },
        )
    }
}
