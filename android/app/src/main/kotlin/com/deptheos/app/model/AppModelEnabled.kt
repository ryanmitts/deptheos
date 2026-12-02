package com.deptheos.app.model

import uniffi.deptheos_ffi.AppNow
import uniffi.deptheos_ffi.Enabled
import uniffi.deptheos_ffi.LibraryRead
import uniffi.deptheos_ffi.OpeningKind
import uniffi.deptheos_ffi.RenderShown
import uniffi.deptheos_ffi.RunState
import uniffi.deptheos_ffi.WorkMode
import uniffi.deptheos_ffi.enabledNow

// What the commands can do now, in the engine's rules
// (`deptheos_app::enabled`), as iOS's `Model/AppModel+Enabled.swift`.

/** What the model holds that decides what is enabled. */
val AppModel.now: AppNow
    get() = AppNow(
        shown = when (photo) {
            is Latest.Loaded -> RenderShown.LANDED
            is Latest.Loading -> if (photo.shown != null) RenderShown.HELD else RenderShown.NOTHING
            Latest.None, is Latest.Failed -> RenderShown.NOTHING
        },
        run = when (val now = running) {
            Running.Idle -> RunState.IDLE
            is Running.Live, is Running.Stacking -> RunState.STACKING
            is Running.Batch -> if (now.stack != null) RunState.STACKING else RunState.BATCH_BETWEEN
        },
        opening = when (val now = opening) {
            Opening.None -> OpeningKind.NONE
            is Opening.Of -> if (now.target is Opening.Target.Result) OpeningKind.RENDER else OpeningKind.STACK
        },
        mode = when (mode) {
            RenderMode.Viewing -> WorkMode.VIEWING
            is RenderMode.Retouching -> WorkMode.RETOUCHING
            is RenderMode.Adjusting -> WorkMode.ADJUSTING
        },
        adding = adding.waits || sampleCopy !is SampleCopy.Idle,
        covered = presented !is Presented.None,
        library = if (history.read == HistoryModel.Read.UNREAD) LibraryRead.Unread else LibraryRead.Read(
            stacks = (history.renders.map { it.stack } + history.failures.map { it.stack } + history.unstacked.map { it.stack })
                .toSet().size.toUInt(),
            renders = history.renders.size.toUInt(),
            unreadable = history.unreadable.items,
        ),
    )

/** What can be done now. */
val AppModel.enabled: Enabled get() = enabledNow(now)
