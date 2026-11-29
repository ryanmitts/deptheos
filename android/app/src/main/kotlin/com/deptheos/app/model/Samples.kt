package com.deptheos.app.model

import androidx.annotation.StringRes
import com.deptheos.app.R
import uniffi.deptheos_ffi.BundledSample
import uniffi.deptheos_ffi.bundledSamples

/**
 * A focus bracket bundled with the app, for Try a Sample Stack. The
 * catalog, the copy and the order are the engine's (`BundledSample`,
 * ADR-151); this adds its menu's words.
 */
enum class SampleStack(val bridged: BundledSample, @StringRes val title: Int, @StringRes val detail: Int) {
    HORNET(BundledSample.HORNET, R.string.sample_hornet, R.string.sample_hornet_detail),
    CIRCUIT_BOARD(BundledSample.CIRCUIT_BOARD, R.string.sample_circuit_board, R.string.sample_circuit_board_detail),
    ;

    companion object {
        /** In the engine's order. */
        val offered: List<SampleStack>
            get() = bundledSamples().map { b -> entries.first { it.bridged == b } }
    }
}

/**
 * Try a Sample Stack's copy into Imports.
 *
 * Lifecycle: idle, or copying a sample through the engine's `copy_sample`.
 * Changed only by `AppModel.setSampleCopy`, from `AppModel.trySample`.
 *
 *     idle ──Try a Sample Stack ▸ a sample──▶ copying(sample)
 *     copying(sample) ──copied (or a whole copy found) and listed──▶ idle, the sample open as a new stack
 *     copying(sample) ──it couldn't be copied──▶ idle, the alert saying why
 */
sealed interface SampleCopy {
    data object Idle : SampleCopy
    data class Copying(val sample: SampleStack) : SampleCopy
}
