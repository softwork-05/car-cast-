package com.carcast.mirror.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.RotateRight
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.AspectRatio
import androidx.compose.material.icons.filled.FitScreen
import androidx.compose.material.icons.filled.OpenInFull
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material.icons.filled.QrCode
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.TouchApp
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.carcast.mirror.model.AspectRatioMode
import com.carcast.mirror.ui.theme.CardBorderActive
import com.carcast.mirror.ui.theme.ElectricCyan
import com.carcast.mirror.ui.theme.ErrorRed
import com.carcast.mirror.ui.theme.NeonGreen
import com.carcast.mirror.ui.theme.TextPrimary
import com.carcast.mirror.ui.theme.TextSecondary

@Composable
fun FloatingControlPill(
    visible: Boolean,
    aspectRatioMode: AspectRatioMode,
    isMuted: Boolean,
    isTouchEnabled: Boolean,
    isTouchSupported: Boolean = true,
    clientName: String,
    extraInfo: String? = null,
    onToggleAspectRatio: () -> Unit,
    onRotateScreen: () -> Unit,
    onToggleMute: () -> Unit,
    onToggleTouch: () -> Unit,
    canShowSidePanels: Boolean = false,
    isSidePanelsEnabled: Boolean = false,
    onToggleSidePanels: (() -> Unit)? = null,
    isPerfMonitorEnabled: Boolean = false,
    onTogglePerfMonitor: (() -> Unit)? = null,
    onDisconnect: () -> Unit,
    audioFocusRequester: FocusRequester? = null,
    modifier: Modifier = Modifier
) {
    val configuration = LocalConfiguration.current
    val isWideScreen = configuration.screenWidthDp >= 600
    val isAudioEnabled = !isMuted
    val bgMusicSafeAmber = Color(0xFFFFB74D)

    AnimatedVisibility(
        visible = visible,
        enter = fadeIn() + slideInVertically { -it },
        exit = fadeOut() + slideOutVertically { -it },
        modifier = modifier
    ) {
        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(30.dp))
                .background(Color(0xE6161B22))
                .border(1.dp, CardBorderActive, RoundedCornerShape(30.dp))
                .padding(horizontal = if (isWideScreen) 14.dp else 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(if (isWideScreen) 10.dp else 6.dp)
        ) {
            // Active Device Badge
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color(0xFF21262D))
                    .padding(horizontal = 10.dp, vertical = 4.dp)
            ) {
                Text(
                    text = clientName,
                    fontSize = 12.sp,
                    color = ElectricCyan
                )
            }

            if (isWideScreen && !extraInfo.isNullOrBlank()) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color(0xFF21262D))
                        .padding(horizontal = 8.dp, vertical = 4.dp)
                ) {
                    Text(
                        text = extraInfo,
                        fontSize = 11.sp,
                        color = NeonGreen
                    )
                }
            }

            // Mirroring Audio ON/OFF Pill (Prominent 1-tap toggle preserving Background Music when OFF)
            val audioShape = if (isWideScreen) RoundedCornerShape(20.dp) else CircleShape
            val audioTint = if (isAudioEnabled) NeonGreen else bgMusicSafeAmber
            val audioFocusMod = if (audioFocusRequester != null) {
                Modifier.focusRequester(audioFocusRequester)
            } else {
                Modifier
            }

            if (isWideScreen) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    modifier = audioFocusMod
                        .clip(audioShape)
                        .background(audioTint.copy(alpha = 0.14f))
                        .border(1.dp, audioTint.copy(alpha = 0.7f), audioShape)
                        .tvFocusRing(shape = audioShape, focusColor = Color.White)
                        .clickable { onToggleMute() }
                        .padding(horizontal = 10.dp, vertical = 6.dp)
                ) {
                    Icon(
                        imageVector = if (isAudioEnabled) Icons.AutoMirrored.Filled.VolumeUp else Icons.AutoMirrored.Filled.VolumeOff,
                        contentDescription = if (isAudioEnabled) "Mirroring Audio ON" else "Mirroring Audio OFF",
                        tint = audioTint,
                        modifier = Modifier.size(16.dp)
                    )
                    Text(
                        text = if (isAudioEnabled) "Audio: ON" else "Audio: OFF",
                        color = audioTint,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
            } else {
                PillIconButton(
                    icon = if (isAudioEnabled) Icons.AutoMirrored.Filled.VolumeUp else Icons.AutoMirrored.Filled.VolumeOff,
                    tooltip = if (isAudioEnabled) "Mirroring Audio ON" else "Mirroring Audio OFF",
                    tint = audioTint,
                    borderColor = audioTint.copy(alpha = 0.7f),
                    modifier = audioFocusMod,
                    onClick = onToggleMute
                )
            }

            // Reverse Touch Control Toggle (Only active if touch is supported by the client protocol)
            if (isTouchSupported) {
                PillIconButton(
                    icon = Icons.Default.TouchApp,
                    tooltip = if (isTouchEnabled) "Touch: ON" else "Touch: OFF",
                    tint = if (isTouchEnabled) NeonGreen else TextSecondary,
                    onClick = onToggleTouch
                )
            } else if (isWideScreen) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color(0xFF21262D))
                        .padding(horizontal = 6.dp, vertical = 4.dp)
                ) {
                    Text(
                        text = "Display Only",
                        fontSize = 10.sp,
                        color = TextSecondary
                    )
                }
            }

            // Aspect Ratio Toggle
            PillIconButton(
                icon = if (aspectRatioMode == AspectRatioMode.FIT) Icons.Default.FitScreen else Icons.Default.AspectRatio,
                tooltip = if (aspectRatioMode == AspectRatioMode.FIT) "Fit" else "Fill",
                onClick = onToggleAspectRatio
            )

            // Side Payment QR Panels / Expand Mirroring Toggle (Only visible when side space is available)
            if (canShowSidePanels && onToggleSidePanels != null) {
                PillIconButton(
                    icon = if (isSidePanelsEnabled) Icons.Default.OpenInFull else Icons.Default.QrCode,
                    tooltip = if (isSidePanelsEnabled) "Expand Mirroring (Hide QRs)" else "Show Payment QRs",
                    tint = if (isSidePanelsEnabled) Color(0xFFFF9100) else TextSecondary,
                    onClick = onToggleSidePanels
                )
            }

            // Real-Time Performance Monitor HUD Toggle
            if (onTogglePerfMonitor != null) {
                PillIconButton(
                    icon = Icons.Default.Speed,
                    tooltip = if (isPerfMonitorEnabled) "Perf HUD: ON" else "Perf HUD: OFF",
                    tint = if (isPerfMonitorEnabled) ElectricCyan else TextSecondary,
                    onClick = onTogglePerfMonitor
                )
            }

            // Rotate Screen (0 -> 90 -> 180 -> 270)
            PillIconButton(
                icon = Icons.AutoMirrored.Filled.RotateRight,
                tooltip = "Rotate",
                onClick = onRotateScreen
            )

            Spacer(modifier = Modifier.width(2.dp))

            // Disconnect Button
            Box(
                modifier = Modifier
                    .size(32.dp)
                    .clip(CircleShape)
                    .background(ErrorRed.copy(alpha = 0.2f))
                    .tvFocusRing(shape = CircleShape, focusColor = Color.White)
                    .clickable { onDisconnect() },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Default.PowerSettingsNew,
                    contentDescription = "Disconnect",
                    tint = ErrorRed,
                    modifier = Modifier.size(18.dp)
                )
            }
        }
    }
}

@Composable
private fun PillIconButton(
    icon: ImageVector,
    tooltip: String,
    tint: Color = TextPrimary,
    borderColor: Color? = null,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Box(
        modifier = modifier
            .size(32.dp)
            .clip(CircleShape)
            .background(Color(0xFF21262D))
            .then(
                if (borderColor != null) Modifier.border(1.dp, borderColor, CircleShape)
                else Modifier
            )
            .tvFocusRing(shape = CircleShape, focusColor = Color.White)
            .clickable { onClick() },
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = icon,
            contentDescription = tooltip,
            tint = tint,
            modifier = Modifier.size(18.dp)
        )
    }
}
