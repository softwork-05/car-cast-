package com.carcast.mirror.model

/**
 * Authoritative configuration and visibility state logic for CarCast Mirror's
 * NayaPay & Easypaisa payment QR cards.
 *
 * Pure Kotlin (framework-free) so JVM unit tests verify production behavior directly.
 */
data class PaymentAccountInfo(
    val id: String,
    val providerName: String,
    val accountHolderName: String,
    val phoneNumber: String,
    val secondaryHandle: String,
    val iban: String,
    val accentColorHex: Long
)

enum class MirroringQrPresentation {
    /** Left & Right full QR cards beside portrait video on widescreen LCDs */
    SIDE_PANELS,
    /** Side-by-side QR cards below landscape video on portrait screens */
    BOTTOM_CARDS,
    /** Persistent, always-accessible compact QR dock during full-screen mirroring */
    PERSISTENT_DOCK
}

object PaymentAccountConfig {
    const val ACCOUNT_HOLDER_NAME = "MUHAMMAD MUSTAJAB HAIDER"
    const val PAYMENT_PHONE_NUMBER = "03349299961"

    val NAYAPAY = PaymentAccountInfo(
        id = "nayapay",
        providerName = "NayaPay",
        accountHolderName = ACCOUNT_HOLDER_NAME,
        phoneNumber = PAYMENT_PHONE_NUMBER,
        secondaryHandle = "mustajab.512@nayapay",
        iban = "PK18NAYA1234503349299961",
        accentColorHex = 0xFFFF5722
    )

    val EASYPAISA = PaymentAccountInfo(
        id = "easypaisa",
        providerName = "easypaisa",
        accountHolderName = ACCOUNT_HOLDER_NAME,
        phoneNumber = PAYMENT_PHONE_NUMBER,
        secondaryHandle = "Easypaisa Account",
        iban = "PK22TMFB0000000052413891",
        accentColorHex = 0xFF00C853
    )

    val ALL_ACCOUNTS = listOf(NAYAPAY, EASYPAISA)

    /**
     * QR codes, account holder name, and phone number MUST always remain visible on the Receiver's
     * main screen regardless of whether a phone is idle, connecting, mirroring, or disconnected.
     */
    fun isQrVisibleOnReceiverHome(@Suppress("UNUSED_PARAMETER") connectionStatus: ConnectionStatus): Boolean = true

    /**
     * Determines how payment QR cards are presented during active screen mirroring so the QR section
     * remains visible/accessible in every state and orientation without distorting mirrored video.
     */
    fun determineMirroringQrPresentation(
        isContainerLandscape: Boolean,
        isStreamPortrait: Boolean,
        aspectRatioMode: AspectRatioMode,
        sideMarginDp: Float,
        bottomMarginDp: Float,
        showSidePanels: Boolean,
        isQrTemporarilyHidden: Boolean
    ): MirroringQrPresentation {
        if (!showSidePanels || isQrTemporarilyHidden) {
            return MirroringQrPresentation.PERSISTENT_DOCK
        }
        if (isStreamPortrait && isContainerLandscape && aspectRatioMode == AspectRatioMode.FIT && sideMarginDp >= 88f) {
            return MirroringQrPresentation.SIDE_PANELS
        }
        if (!isStreamPortrait && !isContainerLandscape && aspectRatioMode == AspectRatioMode.FIT && bottomMarginDp >= 135f) {
            return MirroringQrPresentation.BOTTOM_CARDS
        }
        return MirroringQrPresentation.PERSISTENT_DOCK
    }
}
