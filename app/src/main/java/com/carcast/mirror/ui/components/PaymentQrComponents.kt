package com.carcast.mirror.ui.components

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.material.icons.filled.OpenInFull
import androidx.compose.material.icons.filled.Phone
import androidx.compose.material.icons.filled.QrCode
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.carcast.mirror.R
import com.carcast.mirror.model.PaymentAccountConfig
import com.carcast.mirror.model.PaymentAccountInfo
import com.carcast.mirror.ui.theme.ElectricCyan
import com.carcast.mirror.ui.theme.TextPrimary
import com.carcast.mirror.ui.theme.TextSecondary

fun drawableForPaymentAccount(accountId: String): Int {
    return if (accountId == PaymentAccountConfig.NAYAPAY.id) {
        R.drawable.qr_nayapay
    } else {
        R.drawable.qr_easypaisa
    }
}

/**
 * Reusable, responsive Payment QR card for both NayaPay & Easypaisa.
 * Preserves exact unmodified QR drawables and clearly renders the account holder name
 * and phone number (03349299961) in both portrait and landscape orientations.
 */
@Composable
fun PaymentQrCard(
    account: PaymentAccountInfo,
    compact: Boolean = false,
    showIban: Boolean = true,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val accentColor = Color(account.accentColorHex)
    val qrDrawableId = drawableForPaymentAccount(account.id)

    Box(
        modifier = modifier
            .clip(RoundedCornerShape(if (compact) 14.dp else 18.dp))
            .background(Color(0xE60D121D))
            .border(
                width = 1.5.dp,
                brush = Brush.verticalGradient(
                    listOf(
                        accentColor.copy(alpha = 0.85f),
                        accentColor.copy(alpha = 0.35f),
                        Color(0xFF1E293B)
                    )
                ),
                shape = RoundedCornerShape(if (compact) 14.dp else 18.dp)
            )
            .tvFocusRing(
                shape = RoundedCornerShape(if (compact) 14.dp else 18.dp),
                focusColor = Color.White
            )
            .clickable { onClick() }
            .padding(if (compact) 8.dp else 12.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(
            modifier = Modifier.fillMaxSize(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            // Provider Badge
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .background(accentColor.copy(alpha = 0.16f))
                    .border(1.dp, accentColor.copy(alpha = 0.6f), RoundedCornerShape(10.dp))
                    .padding(horizontal = if (compact) 8.dp else 12.dp, vertical = if (compact) 2.dp else 4.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = account.providerName,
                    style = MaterialTheme.typography.titleSmall.copy(
                        color = accentColor,
                        fontWeight = FontWeight.ExtraBold,
                        letterSpacing = 0.4.sp,
                        fontSize = if (compact) 11.sp else 14.sp
                    ),
                    maxLines = 1
                )
            }

            Spacer(modifier = Modifier.height(if (compact) 4.dp else 6.dp))

            // Original Unmodified QR Image inside square white quiet-zone card
            Box(
                modifier = Modifier
                    .weight(1f, fill = false)
                    .aspectRatio(1f)
                    .widthIn(max = if (compact) 140.dp else 240.dp)
                    .shadow(
                        elevation = if (compact) 4.dp else 10.dp,
                        shape = RoundedCornerShape(if (compact) 10.dp else 14.dp),
                        ambientColor = accentColor,
                        spotColor = accentColor
                    )
                    .clip(RoundedCornerShape(if (compact) 10.dp else 14.dp))
                    .background(Color.White)
                    .padding(if (compact) 4.dp else 7.dp),
                contentAlignment = Alignment.Center
            ) {
                Image(
                    painter = painterResource(id = qrDrawableId),
                    contentDescription = "${account.providerName} QR Code - ${account.phoneNumber}",
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize()
                )
            }

            Spacer(modifier = Modifier.height(if (compact) 4.dp else 6.dp))

            // Account Holder Name + Phone Number + Optional Handle/IBAN
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(if (compact) 2.dp else 3.dp)
            ) {
                Text(
                    text = account.accountHolderName,
                    style = MaterialTheme.typography.bodySmall.copy(
                        color = TextPrimary,
                        fontWeight = FontWeight.Bold,
                        fontSize = if (compact) 9.5.sp else 11.5.sp,
                        textAlign = TextAlign.Center,
                        lineHeight = if (compact) 12.sp else 14.sp
                    ),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )

                // Prominent Phone Number Pill (always clearly readable on both cards)
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(accentColor.copy(alpha = 0.14f))
                        .border(1.dp, accentColor.copy(alpha = 0.55f), RoundedCornerShape(8.dp))
                        .padding(horizontal = if (compact) 6.dp else 10.dp, vertical = if (compact) 2.dp else 3.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Phone,
                        contentDescription = null,
                        tint = accentColor,
                        modifier = Modifier.size(if (compact) 10.dp else 12.dp)
                    )
                    Text(
                        text = account.phoneNumber,
                        color = TextPrimary,
                        fontSize = if (compact) 11.sp else 13.sp,
                        fontWeight = FontWeight.ExtraBold,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 1
                    )
                }

                if (showIban) {
                    Text(
                        text = account.iban,
                        style = MaterialTheme.typography.labelSmall.copy(
                            color = TextSecondary,
                            fontSize = if (compact) 8.sp else 9.5.sp,
                            textAlign = TextAlign.Center
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

/**
 * Always-visible dual-QR section rendered directly on the Receiver HomeScreen
 * across every connection status (IDLE, CONNECTING, DISCONNECTED, ERROR).
 */
@Composable
fun AlwaysVisiblePaymentQrSection(
    compact: Boolean = false,
    onOpenFullPayment: () -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(Color(0xFF0E1420))
            .border(1.dp, Color(0xFFFF9100).copy(alpha = 0.45f), RoundedCornerShape(16.dp))
            .padding(if (compact) 8.dp else 10.dp),
        verticalArrangement = Arrangement.spacedBy(if (compact) 6.dp else 8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.weight(1f)
            ) {
                Icon(
                    imageVector = Icons.Default.QrCode,
                    contentDescription = null,
                    tint = Color(0xFFFF9100),
                    modifier = Modifier.size(if (compact) 15.dp else 18.dp)
                )
                Text(
                    text = "Scan to Pay • NayaPay & Easypaisa",
                    color = TextPrimary,
                    fontSize = if (compact) 11.sp else 12.5.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(ElectricCyan.copy(alpha = 0.14f))
                    .tvFocusRing(shape = RoundedCornerShape(8.dp), focusColor = Color.White)
                    .clickable { onOpenFullPayment() }
                    .padding(horizontal = 8.dp, vertical = 3.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.OpenInFull,
                    contentDescription = "Enlarge QR Codes",
                    tint = ElectricCyan,
                    modifier = Modifier.size(11.dp)
                )
                Text(
                    text = "Enlarge",
                    color = ElectricCyan,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold
                )
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f, fill = false),
            horizontalArrangement = Arrangement.spacedBy(if (compact) 8.dp else 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            PaymentQrCard(
                account = PaymentAccountConfig.NAYAPAY,
                compact = true,
                showIban = !compact,
                onClick = onOpenFullPayment,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
            )
            PaymentQrCard(
                account = PaymentAccountConfig.EASYPAISA,
                compact = true,
                showIban = !compact,
                onClick = onOpenFullPayment,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
            )
        }
    }
}

/**
 * Compact persistent payment dock shown during active full-screen mirroring whenever
 * wide pillarbox side-panels or bottom-cards don't fit (or were manually minimized).
 * Ensures phone number (03349299961) and 1-tap access to BOTH QRs are never lost.
 */
@Composable
fun PersistentMirroringQrDock(
    onOpenFullPayment: () -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = modifier
            .clip(RoundedCornerShape(18.dp))
            .background(Color(0xDE0D121D))
            .border(1.dp, Color(0xFFFF9100).copy(alpha = 0.7f), RoundedCornerShape(18.dp))
            .tvFocusRing(shape = RoundedCornerShape(18.dp), focusColor = Color.White)
            .clickable { onOpenFullPayment() }
            .padding(horizontal = 10.dp, vertical = 5.dp)
    ) {
        Box(
            modifier = Modifier
                .size(22.dp)
                .clip(RoundedCornerShape(4.dp))
                .background(Color.White)
                .padding(2.dp)
        ) {
            Image(
                painter = painterResource(id = R.drawable.qr_nayapay),
                contentDescription = "NayaPay QR",
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize()
            )
        }
        Box(
            modifier = Modifier
                .size(22.dp)
                .clip(RoundedCornerShape(4.dp))
                .background(Color.White)
                .padding(2.dp)
        ) {
            Image(
                painter = painterResource(id = R.drawable.qr_easypaisa),
                contentDescription = "Easypaisa QR",
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize()
            )
        }
        Column {
            Text(
                text = "NayaPay & Easypaisa • ${PaymentAccountConfig.PAYMENT_PHONE_NUMBER}",
                color = TextPrimary,
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1
            )
            Text(
                text = "${PaymentAccountConfig.ACCOUNT_HOLDER_NAME} • Tap for full QRs",
                color = Color(0xFFFFB74D),
                fontSize = 8.5.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}
