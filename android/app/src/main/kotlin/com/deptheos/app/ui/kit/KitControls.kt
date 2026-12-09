package com.deptheos.app.ui.kit

import android.os.SystemClock
import androidx.annotation.DrawableRes
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInParent
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.deptheos.app.R
import com.deptheos.app.ui.Edited
import com.deptheos.app.ui.HudBackground
import com.deptheos.app.ui.HudBorder
import com.deptheos.app.ui.HudText

private val strong @Composable get() = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold)
private val valueStyle @Composable get() = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum")

/**
 * A round icon button. With `prominent`, it takes the screen's one primary
 * action fill. With `checked`, it is a toggle: on, it takes the neutral
 * `selected` fill, or the primary color with `accent`. With `floating`, it
 * uses `HudBackground` and `HudBorder` so it reads cleanly directly over a
 * bright photo.
 */
@Composable
internal fun KitIconButton(
    @DrawableRes icon: Int,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    checked: Boolean? = null,
    accent: Boolean = false,
    prominent: Boolean = false,
    floating: Boolean = false,
    enabled: Boolean = true,
) {
    val on = checked == true
    val colors = MaterialTheme.colorScheme
    val fill = when {
        prominent -> colors.primary
        on && accent -> colors.primary
        on && floating -> colors.secondaryContainer
        on -> Kit.selected
        floating -> HudBackground
        else -> Kit.fill
    }
    val tint = when {
        prominent -> colors.onPrimary
        on && accent -> colors.onPrimary
        on && floating -> colors.onSecondaryContainer
        else -> HudText
    }
    val border = when {
        prominent -> null
        on && !accent -> Kit.selectedBorder
        floating && !on -> HudBorder
        else -> null
    }
    val action = if (checked == null) {
        Modifier.clickable(enabled = enabled, role = Role.Button, onClick = onClick)
    } else {
        Modifier.toggleable(value = on, enabled = enabled, role = Role.Checkbox) { onClick() }
    }
    Box(
        modifier
            .size(Kit.control)
            .alpha(if (enabled) 1f else Kit.DISABLED)
            .clip(CircleShape)
            .background(fill)
            .then(if (border != null) Modifier.border(1.dp, border, CircleShape) else Modifier)
            .then(action),
        contentAlignment = Alignment.Center,
    ) {
        Icon(painterResource(icon), label, Modifier.size(22.dp), tint = tint)
    }
}

/** A capsule with words; `prominent` is the screen's one primary action. */
@Composable
internal fun KitPill(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    @DrawableRes icon: Int? = null,
    @DrawableRes trailingIcon: Int? = null,
    prominent: Boolean = false,
    floating: Boolean = false,
    enabled: Boolean = true,
) {
    val colors = MaterialTheme.colorScheme
    val tint = if (prominent) colors.onPrimary else HudText
    val fill = when {
        prominent -> colors.primary
        floating -> HudBackground
        else -> Kit.fill
    }
    Row(
        modifier
            .height(Kit.control)
            .alpha(if (enabled) 1f else Kit.DISABLED)
            .clip(CircleShape)
            .background(fill)
            .then(if (floating && !prominent) Modifier.border(1.dp, HudBorder, CircleShape) else Modifier)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (icon != null) Icon(painterResource(icon), null, Modifier.size(18.dp), tint = tint)
        Text(text, style = strong, color = tint, maxLines = 1)
        if (trailingIcon != null) Icon(painterResource(trailingIcon), null, Modifier.size(18.dp), tint = tint)
    }
}

/**
 * A small choice in a row of them: a name, its value, and a dot in
 * `Edited` once what it stands for was changed. Drawn 34 dp tall, it
 * takes touches 48 dp tall.
 */
@Composable
internal fun KitChip(
    title: String,
    modifier: Modifier = Modifier,
    value: String? = null,
    on: Boolean = false,
    edited: Boolean = false,
    @DrawableRes icon: Int? = null,
    enabled: Boolean = true,
    role: Role = Role.Tab,
    onClick: () -> Unit,
) {
    val source = remember { MutableInteractionSource() }
    val editedWord = stringResource(R.string.kit_edited)
    Box(
        modifier
            .heightIn(min = Kit.control)
            .alpha(if (enabled) 1f else Kit.DISABLED)
            .selectable(selected = on, enabled = enabled, role = role, interactionSource = source, indication = null, onClick = onClick)
            .semantics { if (edited) stateDescription = editedWord },
        contentAlignment = Alignment.Center,
    ) {
        Row(
            Modifier
                .height(Kit.chip)
                .clip(CircleShape)
                .background(if (on) Kit.selected else Kit.fill)
                .then(if (on) Modifier.border(1.dp, Kit.selectedBorder, CircleShape) else Modifier)
                .indication(source, ripple())
                .padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            if (icon != null) Icon(painterResource(icon), null, Modifier.size(16.dp), tint = HudText)
            Text(title, style = strong, color = HudText, maxLines = 1)
            if (value != null) {
                Text(value, style = valueStyle, color = HudText.copy(alpha = if (on) 0.85f else 0.6f), maxLines = 1)
            }
            if (edited) Box(Modifier.size(5.dp).background(if (on) HudText else Edited, CircleShape))
        }
    }
}

/** One of `KitTabs`' choices; one that is off says why through `onBlocked`, one `edited` has the dot. */
internal data class KitTab<T>(
    val id: T,
    val title: String,
    @DrawableRes val icon: Int? = null,
    val enabled: Boolean = true,
    val edited: Boolean = false,
)

/**
 * One of a few, the choice sliding between them. With `collapsible`, the
 * chosen tab shows a chevron, and a tap on it (`onReselect`) folds or
 * opens its panel. With `equal`, give it a width to share.
 */
@Composable
internal fun <T> KitTabs(
    tabs: List<KitTab<T>>,
    selection: T?,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
    equal: Boolean = true,
    iconsOnly: Boolean = false,
    collapsible: Boolean = false,
    collapsed: Boolean = false,
    onReselect: () -> Unit = {},
    onBlocked: (T) -> Unit = {},
) {
    val reduced = rememberReducedMotion()
    val density = LocalDensity.current
    // Each tab's left edge and width, as placed.
    val bounds = remember { mutableStateMapOf<Int, Pair<Dp, Dp>>() }
    val chosen = tabs.indexOfFirst { it.id == selection }
    val target = bounds[chosen]
    val spec = tween<Dp>(if (reduced) 0 else 220)
    val left by animateDpAsState(target?.first ?: 0.dp, spec, label = "kitTabLeft")
    val width by animateDpAsState(target?.second ?: 0.dp, spec, label = "kitTabWidth")
    val colors = MaterialTheme.colorScheme
    val folded = stringResource(R.string.kit_folded)
    val editedWord = stringResource(R.string.kit_edited)
    // Each tab takes touches the bar's whole height; the choice is drawn inset.
    Box(modifier.height(Kit.control).clip(CircleShape).background(Kit.fill).padding(horizontal = 4.dp)) {
        if (target != null) {
            Box(
                Modifier
                    .offset { IntOffset(left.roundToPx(), 0) }
                    .width(width)
                    .fillMaxHeight()
                    .padding(vertical = 4.dp)
                    .background(colors.secondaryContainer, CircleShape),
            )
        }
        Row(Modifier.fillMaxHeight().selectableGroup(), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
            tabs.forEachIndexed { index, tab ->
                val on = index == chosen
                val tint = if (on) colors.onSecondaryContainer else HudText
                Row(
                    Modifier
                        .then(if (equal) Modifier.weight(1f) else Modifier)
                        .fillMaxHeight()
                        .onPlaced { with(density) { bounds[index] = it.boundsInParent().left.toDp() to it.size.width.toDp() } }
                        .clip(CircleShape)
                        .alpha(if (tab.enabled) 1f else Kit.DISABLED)
                        .selectable(selected = on, role = Role.Tab) {
                            when {
                                !tab.enabled -> onBlocked(tab.id)
                                on -> onReselect()
                                else -> onSelect(tab.id)
                            }
                        }
                        .semantics {
                            if (iconsOnly) contentDescription = tab.title
                            val states = listOfNotNull(folded.takeIf { on && collapsible && collapsed }, editedWord.takeIf { tab.edited })
                            if (states.isNotEmpty()) stateDescription = states.joinToString(", ")
                        }
                        .padding(horizontal = when {
                            equal -> 4.dp
                            iconsOnly -> 10.dp
                            else -> 12.dp
                        }),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally),
                ) {
                    if (tab.icon != null) Icon(painterResource(tab.icon), null, Modifier.size(if (iconsOnly) 20.dp else 16.dp), tint = tint)
                    if (!iconsOnly) Text(tab.title, style = strong, color = tint, maxLines = 1)
                    if (tab.edited) Box(Modifier.size(5.dp).background(if (on) tint else Edited, CircleShape))
                    if (on && collapsible) {
                        Icon(
                            painterResource(if (collapsed) R.drawable.ic_expand_less else R.drawable.ic_expand_more),
                            null,
                            Modifier.size(16.dp),
                            tint = tint.copy(alpha = 0.8f),
                        )
                    }
                }
            }
        }
    }
}

/** Vertical icon-only tool rail for landscape phones, on the trailing edge. */
@Composable
internal fun <T> KitVerticalTabs(
    tabs: List<KitTab<T>>,
    selection: T?,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
    onReselect: () -> Unit = {},
    onBlocked: (T) -> Unit = {},
) {
    val reduced = rememberReducedMotion()
    val density = LocalDensity.current
    val bounds = remember { mutableStateMapOf<Int, Pair<Dp, Dp>>() }
    val chosen = tabs.indexOfFirst { it.id == selection }
    val target = bounds[chosen]
    val spec = tween<Dp>(if (reduced) 0 else 220)
    val top by animateDpAsState(target?.first ?: 0.dp, spec, label = "kitVTabTop")
    val height by animateDpAsState(target?.second ?: 0.dp, spec, label = "kitVTabHeight")
    val colors = MaterialTheme.colorScheme
    Box(modifier.width(Kit.control).clip(CircleShape).background(Kit.fill).padding(vertical = 4.dp)) {
        if (target != null) {
            Box(
                Modifier
                    .offset { IntOffset(0, top.roundToPx()) }
                    .fillMaxWidth()
                    .height(height)
                    .padding(horizontal = 4.dp)
                    .background(colors.secondaryContainer, CircleShape),
            )
        }
        Column(Modifier.fillMaxWidth().selectableGroup(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            tabs.forEachIndexed { index, tab ->
                val on = index == chosen
                val tint = if (on) colors.onSecondaryContainer else HudText
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(40.dp)
                        .onPlaced { with(density) { bounds[index] = it.boundsInParent().top.toDp() to it.size.height.toDp() } }
                        .clip(CircleShape)
                        .alpha(if (tab.enabled) 1f else Kit.DISABLED)
                        .selectable(selected = on, role = Role.Tab) {
                            when {
                                !tab.enabled -> onBlocked(tab.id)
                                on -> onReselect()
                                else -> onSelect(tab.id)
                            }
                        }
                        .semantics { contentDescription = tab.title },
                    contentAlignment = Alignment.Center,
                ) {
                    if (tab.icon != null) Icon(painterResource(tab.icon), null, Modifier.size(20.dp), tint = tint)
                }
            }
        }
    }
}

/**
 * On while pressed: Before, or Retouch's source. TalkBack's click
 * toggles it. With `tapToggles`, a short tap toggles it too, and a hold
 * shows it only while held.
 */
@Composable
internal fun KitHold(
    label: String,
    on: Boolean,
    onChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    @DrawableRes icon: Int? = null,
    @DrawableRes onIcon: Int? = icon,
    tapToggles: Boolean = false,
    floating: Boolean = false,
    enabled: Boolean = true,
) {
    val current by rememberUpdatedState(on)
    val change by rememberUpdatedState(onChange)
    val interactionSource = remember { MutableInteractionSource() }
    var pressed by remember { mutableStateOf(false) }
    val scale by animateFloatAsState(if (pressed) 0.94f else 1f, tween(90), label = "kitHoldScale")
    val colors = MaterialTheme.colorScheme
    val active = on || pressed
    val fill = when {
        on -> colors.primary
        pressed -> Kit.selected
        floating -> HudBackground
        else -> Kit.fill
    }
    val tint = if (on) colors.onPrimary else HudText
    val border = when {
        on -> null
        pressed -> Kit.selectedBorder
        floating -> HudBorder
        else -> null
    }
    Box(
        modifier
            .graphicsLayer { scaleX = scale; scaleY = scale }
            .defaultMinSize(minWidth = Kit.control, minHeight = Kit.control)
            .height(Kit.control)
            .alpha(if (enabled) 1f else Kit.DISABLED)
            .clip(CircleShape)
            .background(fill)
            .then(if (border != null) Modifier.border(1.dp, border, CircleShape) else Modifier)
            .indication(interactionSource, ripple())
            .pointerInput(enabled, tapToggles) {
                if (!enabled) return@pointerInput
                detectTapGestures(onPress = { offset ->
                    val was = current
                    val since = SystemClock.uptimeMillis()
                    val press = PressInteraction.Press(offset)
                    pressed = true
                    interactionSource.tryEmit(press)
                    change(true)
                    // Let go however the press ends; one cut off, a restart of the gesture too, is no tap.
                    var tapped = false
                    var released = false
                    try {
                        released = tryAwaitRelease()
                        tapped = released && SystemClock.uptimeMillis() - since < HOLD_MS
                    } finally {
                        pressed = false
                        interactionSource.tryEmit(if (released) PressInteraction.Release(press) else PressInteraction.Cancel(press))
                        change(
                            when {
                                !tapToggles -> false
                                tapped -> !was
                                else -> was
                            },
                        )
                    }
                })
            }
            .semantics {
                role = Role.Button
                contentDescription = label
                selected = active
                if (enabled) {
                    onClick {
                        change(!current)
                        true
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        val shown = if (on) onIcon else icon
        if (shown != null) {
            Icon(painterResource(shown), null, Modifier.size(22.dp), tint = tint)
        } else {
            Row(Modifier.padding(horizontal = 16.dp)) {
                Text(label, style = strong, color = tint, maxLines = 1, softWrap = false)
            }
        }
    }
}

/** Shorter is a tap, which toggles where taps do. */
private const val HOLD_MS = 300L
