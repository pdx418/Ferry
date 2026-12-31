package com.lsdlite.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.selection.selectable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

@Composable
internal fun ferryReducedMotion(): Boolean =
    rememberCoroutineScope().coroutineContext[MotionDurationScale]?.scaleFactor == 0f

@Composable
internal fun ferrySlide(
    targetValue: Dp,
    animationSpec: AnimationSpec<Dp>,
    label: String,
): State<Dp> = if (ferryReducedMotion()) rememberUpdatedState(targetValue)
    else animateDpAsState(targetValue, animationSpec, label = label)

/** Only interpolate within a palette. Rekey the ink, never the control or its focus. */
@Composable
internal fun ferryInk(
    targetValue: Color,
    animationSpec: AnimationSpec<Color> = spring(),
    label: String,
): State<Color> = key(Ferry.colors.isDark) {
    if (ferryReducedMotion()) rememberUpdatedState(targetValue)
    else animateColorAsState(targetValue, animationSpec, label = label)
}

/** The indicator belongs to the group. A choice only supplies input, content feedback and the focus ring. */
@Composable
internal fun Modifier.ferryChoice(
    active: Boolean,
    shape: Shape,
    role: Role = Role.RadioButton,
    source: MutableInteractionSource = remember { MutableInteractionSource() },
    onClick: () -> Unit,
): Modifier {
    val focused by source.collectIsFocusedAsState()
    val hovered by source.collectIsHoveredAsState()
    val pressed by source.collectIsPressedAsState()
    val ring = Ferry.colors.accent
    return this
        .then(when {
            focused -> Modifier.border(2.dp, ring, shape)
            hovered -> Modifier.border(1.dp, ring.copy(alpha = .55f), shape)
            else -> Modifier
        })
        .selectable(active, source, indication = null, role = role, onClick = onClick)
        .graphicsLayer {
            // NavItem already scales on press. Keep every label at full contrast.
            val scale = if (pressed && role != Role.Tab) .97f else 1f
            scaleX = scale
            scaleY = scale
        }
}
