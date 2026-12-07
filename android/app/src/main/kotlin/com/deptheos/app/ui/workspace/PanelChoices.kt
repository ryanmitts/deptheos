package com.deptheos.app.ui.workspace

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import com.deptheos.app.ui.retouch.RetouchSetting
import uniffi.deptheos_ffi.Group
import uniffi.deptheos_ffi.Slider

/**
 * What each tab's panel shows, held by the workspace rather than the
 * panel, so folding the tray or turning the phone (which moves the panel
 * between the tray and the side column) keeps it.
 */
@Stable
internal class PanelChoices {
    /** Stack's More Settings shown. */
    var stackMore by mutableStateOf(false)
    /** Retouch's chip: the source or one of the brush's settings. */
    var retouchSetting by mutableStateOf(RetouchSetting.SOURCE)
    /** Adjust's group of sliders. */
    var adjustGroup by mutableStateOf(Group.TONE)
    /** The slider on Adjust's ruler, each group's; the group's first while none. */
    val adjustSliders = mutableStateMapOf<Group, Slider>()

    companion object {
        val Saver = listSaver<PanelChoices, String>(
            save = { choices ->
                listOf(choices.stackMore.toString(), choices.retouchSetting.name, choices.adjustGroup.name) +
                    choices.adjustSliders.flatMap { (group, slider) -> listOf(group.name, slider.name) }
            },
            restore = { saved ->
                PanelChoices().apply {
                    stackMore = saved[0].toBoolean()
                    retouchSetting = RetouchSetting.valueOf(saved[1])
                    adjustGroup = Group.valueOf(saved[2])
                    saved.drop(3).chunked(2).forEach { (group, slider) -> adjustSliders[Group.valueOf(group)] = Slider.valueOf(slider) }
                }
            },
        )
    }
}

@Composable
internal fun rememberPanelChoices(): PanelChoices = rememberSaveable(saver = PanelChoices.Saver) { PanelChoices() }
