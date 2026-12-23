package com.carcast.mirror.ui.screens

import android.content.Intent
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.OpenInFull
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.FileProvider
import com.carcast.mirror.R
import com.carcast.mirror.engine.PlatformHelper
import com.carcast.mirror.engine.androidcast.CastProtocol
import com.carcast.mirror.model.AspectRatioMode
import com.carcast.mirror.model.ConnectedClient
import com.carcast.mirror.model.DeviceType
import com.carcast.mirror.model.DisplayConfig
import com.carcast.mirror.model.MirroringQrPresentation
import com.carcast.mirror.model.PaymentAccountConfig
import com.carcast.mirror.service.AndroidReceiverDiagnostics
import com.carcast.mirror.service.CarCastService
import com.carcast.mirror.ui.components.FloatingControlPill
import com.carcast.mirror.ui.components.PaymentQrCard
import com.carcast.mirror.ui.components.PersistentMirroringQrDock
import com.carcast.mirror.ui.theme.ElectricCyan
import com.carcast.mirror.ui.theme.ErrorRed
import com.carcast.mirror.ui.theme.NeonGreen
import com.carcast.mirror.ui.theme.TextPrimary
import com.carcast.mirror.ui.theme.TextSecondary
import kotlinx.coroutines.delay

@Composable
fun MirroringScreen(
    service: CarCastService,
    client: ConnectedClient?,
    config: DisplayConfig,
    onUpdateConfig: (DisplayConfig) -> Unit,
    onDisconnect: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val isTv = remember { PlatformHelper.isAndroidTv(context) }
    var showControls by remember { mutableStateOf(true) }
    var lastInteractionTime by remember { mutableStateOf(System.currentTimeMillis()) }
    var isPaymentDialogOpen by remember { mutableStateOf(false) }
    var isQrAutoHidden by remember { mutableStateOf(false) }
    var lastPhoneTouchMs by remember { mutableStateOf(0L) }
    val audioFocusRequester = remember { FocusRequester() }

    val latestConfig by rememberUpdatedState(config)
    val latestClient by rememberUpdatedState(client)

    val streamAspect by service.streamAspectRatio.collectAsState()
    val androidDiag by service.androidDiagnostics.collectAsState()

    // Auto-restore QRs after 6s of touch inactivity when auto-hide is enabled
    LaunchedEffect(isQrAutoHidden, lastPhoneTouchMs) {
        if (isQrAutoHidden) {
            delay(6000)
            isQrAutoHidden = false
        }
    }

    LaunchedEffect(config.showPaymentSidePanels) {
        if (config.showPaymentSidePanels) {
            isQrAutoHidden = false
        }
    }

    // Pass aspect ratio mode changes to service (for native OpenGL AirPlay pipeline)
    LaunchedEffect(config.aspectRatioMode) {
        service.setAspectRatioMode(config.aspectRatioMode == AspectRatioMode.FIT)
    }

    // Auto-hide floating pill after longer delay on TV remote use or 4s on touch
    LaunchedEffect(showControls, lastInteractionTime) {
        if (showControls) {
            if (isTv) {
                try {
                    audioFocusRequester.requestFocus()
                } catch (_: Exception) {}
            }
            delay(if (isTv) 6000 else 4000)
            showControls = false
        }
    }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black)
            .clipToBounds()
            .focusable()
            .onPreviewKeyEvent { keyEvent ->
                if (keyEvent.type == KeyEventType.KeyDown) {
                    when (keyEvent.key) {
                        Key.DirectionCenter, Key.Enter, Key.NumPadEnter,
                        Key.DirectionUp, Key.DirectionDown,
                        Key.DirectionLeft, Key.DirectionRight, Key.Menu -> {
                            lastInteractionTime = System.currentTimeMillis()
                            if (!showControls) {
                                showControls = true
                                return@onPreviewKeyEvent true
                            }
                        }
                        Key.Back, Key.Escape -> {
                            if (showControls && !isPaymentDialogOpen) {
                                showControls = false
                                return@onPreviewKeyEvent true
                            }
                        }
                    }
                }
                false
            },
        contentAlignment = Alignment.Center
    ) {
        val containerWidth = maxWidth.value
        val containerHeight = maxHeight.value
        val containerAspect = if (containerHeight > 0f) containerWidth / containerHeight else 1.777f

        val isAirPlay = (client?.deviceType == DeviceType.IOS_AIRPLAY)
        val isContainerLandscape = containerWidth > containerHeight
        val isStreamPortrait = (streamAspect > 0.05f && streamAspect < 0.95f)

        // Dynamic space calculation for unused side areas when phone is in portrait on widescreen Car LCD
        val videoWidth = if (isStreamPortrait && isContainerLandscape) {
            containerHeight * streamAspect
        } else {
            containerWidth
        }
        val sideMargin = if (isStreamPortrait && isContainerLandscape && config.aspectRatioMode == AspectRatioMode.FIT) {
            (containerWidth - videoWidth) / 2f
        } else 0f

        val videoHeight = if (!isStreamPortrait && !isContainerLandscape && streamAspect > 0.05f) {
            containerWidth / streamAspect
        } else {
            containerHeight
        }
        val bottomMargin = if (!isStreamPortrait && !isContainerLandscape && config.aspectRatioMode == AspectRatioMode.FIT) {
            (containerHeight - videoHeight) / 2f
        } else 0f

        val qrPresentation = PaymentAccountConfig.determineMirroringQrPresentation(
            isContainerLandscape = isContainerLandscape,
            isStreamPortrait = isStreamPortrait,
            aspectRatioMode = config.aspectRatioMode,
            sideMarginDp = sideMargin,
            bottomMarginDp = bottomMargin,
            showSidePanels = config.showPaymentSidePanels,
            isQrTemporarilyHidden = isQrAutoHidden
        )

        // Offer side panels if at least 88 dp of horizontal margin exists on each side
        val canShowSidePanels = isStreamPortrait && isContainerLandscape && config.aspectRatioMode == AspectRatioMode.FIT && sideMargin >= 88f
        val layoutSignature = "${config.aspectRatioMode}_${config.rotationDegrees}_${qrPresentation}_${streamAspect}"

        // --- 1. Video Surface View (Hardware MediaCodec Target & Touch Dispatcher) ---
        // For AirPlay (iOS): Keep SurfaceView full-screen! OpenGL VideoPipeline handles authoritative FIT_CENTER.
        // For Android Cast: MediaCodec renders directly to Surface, so Compose handles aspect ratio sizing.
        val surfaceModifier = if (isAirPlay) {
            Modifier.fillMaxSize()
        } else if (streamAspect > 0.05f) {
            when (config.aspectRatioMode) {
                AspectRatioMode.FIT -> {
                    // Fit Screen: show full uncropped content maximizing height/width without distortion
                    Modifier
                        .aspectRatio(streamAspect, matchHeightConstraintsFirst = (streamAspect < containerAspect))
                        .fillMaxSize()
                }
                AspectRatioMode.FILL -> {
                    // Fill Screen: center crop to fill widescreen without stretching or distortion
                    Modifier
                        .aspectRatio(streamAspect, matchHeightConstraintsFirst = (streamAspect > containerAspect))
                }
            }
        } else {
            Modifier.fillMaxSize()
        }

        AndroidView(
            factory = { ctx ->
                SurfaceView(ctx).apply {
                    holder.addCallback(object : SurfaceHolder.Callback {
                        override fun surfaceCreated(holder: SurfaceHolder) {
                            service.activeSurface = holder.surface
                        }

                        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                            service.activeSurface = holder.surface
                            service.onSurfaceSizeChanged(width, height)
                        }

                        override fun surfaceDestroyed(holder: SurfaceHolder) {
                            service.activeSurface = null
                        }
                    })

                    // Reverse Touch Listener: Always uses live latestConfig & current SurfaceView bounds
                    setOnTouchListener { v, event ->
                        val w = v.width.toFloat()
                        val h = v.height.toFloat()
                        val activeCfg = latestConfig
                        val activeClient = latestClient
                        if (w > 0 && h > 0) {
                            val rawXRatio = (event.x / w).coerceIn(0f, 1f)
                            val rawYRatio = (event.y / h).coerceIn(0f, 1f)
                            val (xRatio, yRatio) = CastProtocol.mapTouchCoordinates(
                                rawXRatio,
                                rawYRatio,
                                activeCfg.rotationDegrees
                            )

                            val actionStr = when (event.actionMasked) {
                                MotionEvent.ACTION_DOWN -> {
                                    showControls = true
                                    lastInteractionTime = System.currentTimeMillis()
                                    if (activeCfg.autoHideQrOnInteraction && activeCfg.showPaymentSidePanels) {
                                        isQrAutoHidden = true
                                        lastPhoneTouchMs = System.currentTimeMillis()
                                    }
                                    "down"
                                }
                                MotionEvent.ACTION_MOVE -> "move"
                                MotionEvent.ACTION_UP -> "up"
                                MotionEvent.ACTION_CANCEL -> "cancel"
                                else -> null
                            }

                            if (actionStr != null && activeCfg.isTouchControlEnabled) {
                                if (activeClient?.deviceType == DeviceType.ANDROID_CAST) {
                                    service.dispatchTouchEvent(actionStr, xRatio, yRatio)
                                }
                            }
                        }
                        true
                    }
                }
            },
            update = { surfaceView ->
                // Trigger clean layout pass when aspect ratio, rotation, or side panel visibility changes
                if (surfaceView.tag != layoutSignature) {
                    surfaceView.tag = layoutSignature
                    surfaceView.requestLayout()
                }
            },
            modifier = surfaceModifier
                .align(Alignment.Center)
                .graphicsLayer {
                    rotationZ = config.rotationDegrees.toFloat()
                }
        )

        // --- 2. Always-Accessible Payment QR Display (Left/Right Side Panels, Bottom Cards, or Persistent Dock) ---
        when (qrPresentation) {
            MirroringQrPresentation.SIDE_PANELS -> {
                // LEFT SIDE: NayaPay QR Card
                PaymentSidePanelCard(
                    title = PaymentAccountConfig.NAYAPAY.providerName,
                    holderName = PaymentAccountConfig.NAYAPAY.accountHolderName,
                    phoneNumber = PaymentAccountConfig.NAYAPAY.phoneNumber,
                    accountNo = PaymentAccountConfig.NAYAPAY.iban,
                    accentColor = Color(PaymentAccountConfig.NAYAPAY.accentColorHex),
                    qrDrawableId = R.drawable.qr_nayapay,
                    maxWidthDp = sideMargin - 4f,
                    onClick = { isPaymentDialogOpen = true },
                    modifier = Modifier.align(Alignment.CenterStart)
                )

                // RIGHT SIDE: Easypaisa QR Card
                PaymentSidePanelCard(
                    title = PaymentAccountConfig.EASYPAISA.providerName,
                    holderName = PaymentAccountConfig.EASYPAISA.accountHolderName,
                    phoneNumber = PaymentAccountConfig.EASYPAISA.phoneNumber,
                    accountNo = PaymentAccountConfig.EASYPAISA.iban,
                    accentColor = Color(PaymentAccountConfig.EASYPAISA.accentColorHex),
                    qrDrawableId = R.drawable.qr_easypaisa,
                    maxWidthDp = sideMargin - 4f,
                    onClick = { isPaymentDialogOpen = true },
                    modifier = Modifier.align(Alignment.CenterEnd)
                )

                // 1-Tap Expand Mirroring Button (switches to compact Persistent QR Dock so QRs stay accessible)
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(end = 10.dp, bottom = 10.dp)
                        .clip(RoundedCornerShape(18.dp))
                        .background(Color(0xD9161B22))
                        .border(1.dp, ElectricCyan.copy(alpha = 0.7f), RoundedCornerShape(18.dp))
                        .clickable {
                            onUpdateConfig(config.copy(showPaymentSidePanels = false))
                            lastInteractionTime = System.currentTimeMillis()
                        }
                        .padding(horizontal = 10.dp, vertical = 6.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.OpenInFull,
                        contentDescription = "Expand Mirroring",
                        tint = ElectricCyan,
                        modifier = Modifier.size(14.dp)
                    )
                    Text(
                        text = "Expand Mirroring",
                        color = TextPrimary,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }

            MirroringQrPresentation.BOTTOM_CARDS -> {
                Row(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .height(minOf(bottomMargin, 220f).dp)
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    PaymentQrCard(
                        account = PaymentAccountConfig.NAYAPAY,
                        compact = true,
                        showIban = false,
                        onClick = { isPaymentDialogOpen = true },
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                    )
                    PaymentQrCard(
                        account = PaymentAccountConfig.EASYPAISA,
                        compact = true,
                        showIban = false,
                        onClick = { isPaymentDialogOpen = true },
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                    )
                }
            }

            MirroringQrPresentation.PERSISTENT_DOCK -> {
                PersistentMirroringQrDock(
                    onOpenFullPayment = { isPaymentDialogOpen = true },
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(end = 10.dp, bottom = 10.dp)
                )
            }
        }

        // --- 3. Floating Auto-Hiding Control Pill (Top Center Edge) ---
        val extraInfo = if (client?.deviceType == DeviceType.ANDROID_CAST) {
            if (androidDiag.framesReceived > 0) {
                val audioText = if (config.isAudioMuted) " • Audio OFF" else if (androidDiag.audioActive) " • Audio ON" else ""
                "${androidDiag.streamWidth}x${androidDiag.streamHeight} • ${androidDiag.fps} FPS$audioText"
            } else {
                "Waiting for video frames..."
            }
        } else null

        FloatingControlPill(
            visible = showControls,
            aspectRatioMode = config.aspectRatioMode,
            isMuted = config.isAudioMuted,
            isTouchEnabled = config.isTouchControlEnabled,
            isTouchSupported = (client?.deviceType != DeviceType.IOS_AIRPLAY),
            clientName = client?.deviceName ?: "Connected Device",
            extraInfo = extraInfo,
            canShowSidePanels = canShowSidePanels,
            isSidePanelsEnabled = config.showPaymentSidePanels && !isQrAutoHidden,
            onToggleSidePanels = {
                isQrAutoHidden = false
                onUpdateConfig(config.copy(showPaymentSidePanels = !config.showPaymentSidePanels))
                lastInteractionTime = System.currentTimeMillis()
            },
            isPerfMonitorEnabled = config.showPerformanceMonitor,
            onTogglePerfMonitor = {
                onUpdateConfig(config.copy(showPerformanceMonitor = !config.showPerformanceMonitor))
                lastInteractionTime = System.currentTimeMillis()
            },
            onToggleAspectRatio = {
                val nextMode = if (config.aspectRatioMode == AspectRatioMode.FIT) AspectRatioMode.FILL else AspectRatioMode.FIT
                onUpdateConfig(config.copy(aspectRatioMode = nextMode))
                lastInteractionTime = System.currentTimeMillis()
            },
            onRotateScreen = {
                val nextRotation = (config.rotationDegrees + 90) % 360
                onUpdateConfig(config.copy(rotationDegrees = nextRotation))
                lastInteractionTime = System.currentTimeMillis()
            },
            onToggleMute = {
                onUpdateConfig(config.copy(isAudioMuted = !config.isAudioMuted))
                lastInteractionTime = System.currentTimeMillis()
            },
            onToggleTouch = {
                onUpdateConfig(config.copy(isTouchControlEnabled = !config.isTouchControlEnabled))
                lastInteractionTime = System.currentTimeMillis()
            },
            onDisconnect = onDisconnect,
            audioFocusRequester = audioFocusRequester,
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = 16.dp)
        )

        // Real-Time Performance Monitor Overlay (Toggleable HUD)
        if (config.showPerformanceMonitor && client?.deviceType == DeviceType.ANDROID_CAST) {
            PerformanceMonitorOverlay(
                diagnostics = androidDiag,
                onExportLogs = {
                    val file = service.exportDiagnosticLogs(context)
                    if (file != null) {
                        Toast.makeText(context, "Saved log: ${file.name}", Toast.LENGTH_SHORT).show()
                        try {
                            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
                            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                                type = "text/plain"
                                putExtra(Intent.EXTRA_STREAM, uri)
                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            }
                            context.startActivity(Intent.createChooser(shareIntent, "Export CarCast Performance Logs"))
                        } catch (_: Exception) {}
                    } else {
                        Toast.makeText(context, "Failed to export diagnostic logs", Toast.LENGTH_SHORT).show()
                    }
                },
                onClose = {
                    onUpdateConfig(config.copy(showPerformanceMonitor = false))
                },
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(start = 10.dp, bottom = 10.dp)
            )
        }

        // Error Banner if decoder experienced error
        if (androidDiag.lastError != null && showControls) {
            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 24.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(ErrorRed.copy(alpha = 0.85f))
                    .padding(horizontal = 16.dp, vertical = 8.dp)
            ) {
                Text(
                    text = "Decoder Error: ${androidDiag.lastError}",
                    color = Color.White,
                    fontSize = 12.sp
                )
            }
        }

        // Full-screen Payment Dialog if user taps on either side panel
        if (isPaymentDialogOpen) {
            PaymentDialog(onDismiss = { isPaymentDialogOpen = false })
        }
    }
}

@Composable
private fun PaymentSidePanelCard(
    title: String,
    holderName: String,
    phoneNumber: String,
    accountNo: String,
    accentColor: Color,
    qrDrawableId: Int,
    maxWidthDp: Float,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .fillMaxHeight()
            .widthIn(max = maxWidthDp.dp)
            .padding(horizontal = 3.dp, vertical = 6.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(Color(0xE60D121D))
            .border(
                1.5.dp,
                Brush.verticalGradient(
                    listOf(
                        accentColor.copy(alpha = 0.85f),
                        accentColor.copy(alpha = 0.35f),
                        Color(0xFF1E293B)
                    )
                ),
                RoundedCornerShape(14.dp)
            )
            .clickable { onClick() }
            .padding(6.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(
            modifier = Modifier
                .fillMaxHeight()
                .verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            // Header Badge
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .background(accentColor.copy(alpha = 0.15f))
                    .border(1.dp, accentColor.copy(alpha = 0.6f), RoundedCornerShape(10.dp))
                    .padding(horizontal = 10.dp, vertical = 4.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall.copy(
                        color = accentColor,
                        fontWeight = FontWeight.ExtraBold,
                        letterSpacing = 0.5.sp,
                        fontSize = 12.sp
                    )
                )
            }

            Spacer(modifier = Modifier.height(6.dp))

            // White square container holding exact original QR code
            Box(
                modifier = Modifier
                    .weight(1f, fill = false)
                    .aspectRatio(1f)
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color.White)
                    .padding(4.dp),
                contentAlignment = Alignment.Center
            ) {
                Image(
                    painter = painterResource(id = qrDrawableId),
                    contentDescription = "$title Payment QR",
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize()
                )
            }

            Spacer(modifier = Modifier.height(6.dp))

            // Account details footer
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(
                    text = holderName,
                    style = MaterialTheme.typography.bodySmall.copy(
                        color = TextPrimary,
                        fontWeight = FontWeight.Bold,
                        fontSize = 9.5.sp,
                        textAlign = TextAlign.Center
                    ),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = phoneNumber,
                    style = MaterialTheme.typography.bodySmall.copy(
                        color = Color.White,
                        fontWeight = FontWeight.ExtraBold,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        textAlign = TextAlign.Center
                    ),
                    maxLines = 1,
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .background(accentColor.copy(alpha = 0.22f))
                        .border(1.dp, accentColor.copy(alpha = 0.65f), RoundedCornerShape(6.dp))
                        .padding(horizontal = 6.dp, vertical = 1.dp)
                )
                Text(
                    text = accountNo,
                    style = MaterialTheme.typography.bodySmall.copy(
                        color = accentColor,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 8.5.sp,
                        textAlign = TextAlign.Center
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = "Tap to enlarge",
                    style = MaterialTheme.typography.labelSmall.copy(
                        color = TextSecondary,
                        fontSize = 8.sp,
                        textAlign = TextAlign.Center
                    )
                )
            }
        }
    }
}

@Composable
private fun PerformanceMonitorOverlay(
    diagnostics: AndroidReceiverDiagnostics,
    onExportLogs: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .widthIn(min = 240.dp, max = 330.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(Color(0xD90D1117))
            .border(1.dp, ElectricCyan.copy(alpha = 0.5f), RoundedCornerShape(12.dp))
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "PERF MONITOR",
                color = ElectricCyan,
                fontSize = 10.sp,
                fontWeight = FontWeight.ExtraBold,
                fontFamily = FontFamily.Monospace
            )
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .background(ElectricCyan.copy(alpha = 0.16f))
                        .clickable { onExportLogs() }
                        .padding(horizontal = 6.dp, vertical = 2.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Download,
                        contentDescription = "Export Logs",
                        tint = ElectricCyan,
                        modifier = Modifier.size(11.dp)
                    )
                    Text(
                        text = "Export Logs",
                        color = ElectricCyan,
                        fontSize = 9.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
                Icon(
                    imageVector = Icons.Default.Close,
                    contentDescription = "Hide Perf Monitor",
                    tint = TextSecondary,
                    modifier = Modifier
                        .size(14.dp)
                        .clickable { onClose() }
                )
            }
        }

        val fpsColor = when {
            diagnostics.fps >= 26 -> NeonGreen
            diagnostics.fps >= 18 -> Color(0xFFFFB74D)
            else -> ErrorRed
        }
        Text(
            text = "Res: ${diagnostics.streamWidth}x${diagnostics.streamHeight} • ${"%.2f".format(diagnostics.videoBitrateMbps)} Mbps",
            color = TextPrimary,
            fontSize = 10.sp,
            fontFamily = FontFamily.Monospace
        )
        Text(
            text = "FPS Cap:${diagnostics.captureFps} Enc:${diagnostics.encodedFps} Disp:${diagnostics.fps}",
            color = fpsColor,
            fontSize = 10.sp,
            fontWeight = FontWeight.Bold,
            fontFamily = FontFamily.Monospace
        )
        Text(
            text = "Lat Enc:${"%.1f".format(diagnostics.encodeTimeMs)}ms RTT:${"%.1f".format(diagnostics.networkRttMs)}ms Dec:${"%.1f".format(diagnostics.decodeTimeMs)}ms",
            color = TextPrimary,
            fontSize = 10.sp,
            fontFamily = FontFamily.Monospace
        )
        Text(
            text = "E2E:~${"%.0f".format(diagnostics.estimatedE2eLatencyMs)}ms | Q S:${diagnostics.senderQueueSize}/8 R:${diagnostics.receiverQueueSize}/10 | Drop:${diagnostics.droppedFrames}",
            color = TextSecondary,
            fontSize = 9.sp,
            fontFamily = FontFamily.Monospace
        )
        if (diagnostics.encoderName.isNotBlank() || diagnostics.decoderName.isNotBlank()) {
            Text(
                text = "Codec: ${diagnostics.encoderName.ifBlank { "?" }} -> ${diagnostics.decoderName.ifBlank { "?" }}",
                color = TextSecondary,
                fontSize = 8.sp,
                fontFamily = FontFamily.Monospace,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}
