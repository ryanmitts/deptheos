package com.deptheos.app.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.deptheos.app.R
import com.deptheos.app.model.AppModel
import com.deptheos.app.model.SampleCopy
import com.deptheos.app.model.SampleStack
import uniffi.deptheos_ffi.LibraryRun
import uniffi.deptheos_ffi.LibraryTile
import uniffi.deptheos_ffi.LibraryTileKind

/** One tile of the Library: a stack, by its cover render or its frames. */
private sealed interface Tile {
    val stack: String

    data class Rendered(val tile: LibraryTile, val cover: String?) : Tile {
        override val stack get() = tile.stack
    }

    data class Unstacked(override val stack: String, val name: String?, val frames: Int) : Tile
}

/** The home screen: a tile per stack, newest first (ADR-140). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LibraryScreen(model: AppModel) {
    val scroll = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    val tiles = model.tiles
    val all: List<Tile> = buildList {
        model.unstacked.forEach { add(Tile.Unstacked(it.stack, it.name, it.frames.toInt())) }
        tiles?.days?.forEach { day ->
            day.runs.forEach { run ->
                val inRun = when (run) {
                    is LibraryRun.Loose -> run.tiles
                    is LibraryRun.Batch -> run.tiles
                }
                inRun.forEach { tile ->
                    val cover = (tile.kind as? LibraryTileKind.Renders)?.cover
                    add(Tile.Rendered(tile, cover))
                }
            }
        }
    }
    Scaffold(
        modifier = Modifier.nestedScroll(scroll.nestedScrollConnection),
        topBar = {
            LargeTopAppBar(
                title = { Text(stringResource(R.string.library)) },
                actions = { if (all.isNotEmpty()) LibraryMenu(model) },
                scrollBehavior = scroll,
            )
        },
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding)) {
            if (all.isEmpty()) {
                EmptyLibrary(model)
            } else {
                LazyVerticalGrid(
                    columns = GridCells.Adaptive(minSize = 160.dp),
                    contentPadding = PaddingValues(12.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    items(all, key = { it.stack }) { tile -> LibraryTileView(model, tile) }
                }
            }
            if (model.sampleCopy is SampleCopy.Copying) CopyingSample()
        }
    }
}

@Composable
private fun LibraryMenu(model: AppModel) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { open = true }) {
            Icon(painterResource(R.drawable.ic_more), contentDescription = stringResource(R.string.try_sample_stack))
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            SampleItems(model) { open = false }
        }
    }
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

/** The empty Library: what the app is for, and the ways in. */
@Composable
private fun EmptyLibrary(model: AppModel) {
    Column(
        Modifier.fillMaxSize().padding(32.dp),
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
        var open by remember { mutableStateOf(false) }
        Box {
            Button(onClick = { open = true }, enabled = !model.busy) {
                Text(stringResource(R.string.try_sample_stack))
            }
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                SampleItems(model) { open = false }
            }
        }
    }
}

@Composable
private fun LibraryTileView(model: AppModel, tile: Tile) {
    val untitled = stringResource(R.string.untitled_stack)
    val name = when (tile) {
        is Tile.Rendered -> model.renders.firstOrNull { it.stack == tile.stack }?.stackName
        is Tile.Unstacked -> tile.name
    } ?: untitled
    val description = stringResource(R.string.tile_description, name)
    Column(
        Modifier
            .clip(RoundedCornerShape(12.dp))
            .clickable { model.openStack(tile.stack) }
            .semantics { contentDescription = description },
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .aspectRatio(1f)
                .clip(RoundedCornerShape(12.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant),
        ) {
            val cover = (tile as? Tile.Rendered)?.cover
            if (cover != null) {
                // Loaded while the tile is on screen; scrolled away, the load stops.
                LaunchedEffect(cover) { model.loadThumbnail(cover) }
                model.thumbnails[cover]?.let {
                    Image(
                        it.asImageBitmap(), contentDescription = null,
                        modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop,
                    )
                }
            } else if (tile is Tile.Unstacked) {
                Text(
                    pluralStringResource(R.plurals.frames_count, tile.frames, tile.frames),
                    Modifier.align(Alignment.Center),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            (tile as? Tile.Rendered)?.tile?.badge?.let { badge ->
                Surface(
                    Modifier.align(Alignment.TopEnd).padding(6.dp),
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.85f),
                ) {
                    Text(badge, Modifier.padding(horizontal = 6.dp, vertical = 2.dp), style = MaterialTheme.typography.labelSmall)
                }
            }
        }
        Text(
            name,
            Modifier.padding(top = 6.dp, start = 2.dp, end = 2.dp),
            style = MaterialTheme.typography.bodyMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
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
