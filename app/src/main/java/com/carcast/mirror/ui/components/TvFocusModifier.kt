package com.carcast.mirror.ui.components

import androidx.compose.foundation.border
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.carcast.mirror.ui.theme.ElectricCyan

/**
 * Draws a crisp high-contrast focus ring around clickable elements when navigated
 * via Android TV remote D-Pad or keyboard arrows.
 */
@Composable
fun Modifier.tvFocusRing(
    shape: Shape = CircleShape,
    focusColor: Color = ElectricCyan,
    width: Dp = 2.5.dp
): Modifier {
    var isFocused by remember { mutableStateOf(false) }
    return this
        .onFocusChanged { isFocused = it.hasFocus }
        .then(
            if (isFocused) {
                Modifier.border(width = width, color = focusColor, shape = shape)
            } else {
                Modifier
            }
        )
}
