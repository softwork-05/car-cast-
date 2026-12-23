package com.carcast.mirror

import com.carcast.mirror.engine.update.GitHubUpdateManager
import com.carcast.mirror.model.AspectRatioMode
import com.carcast.mirror.model.ConnectionStatus
import com.carcast.mirror.model.DisplayConfig
import com.carcast.mirror.model.MirroringQrPresentation
import com.carcast.mirror.model.PaymentAccountConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PaymentAndUpdateReliabilityTest {

    @Test
    fun bothQrCardsIncludeRequiredPhoneNumberAndAccountHolderName() {
        assertEquals("03349299961", PaymentAccountConfig.PAYMENT_PHONE_NUMBER)
        assertEquals("MUHAMMAD MUSTAJAB HAIDER", PaymentAccountConfig.ACCOUNT_HOLDER_NAME)

        assertEquals(2, PaymentAccountConfig.ALL_ACCOUNTS.size)
        PaymentAccountConfig.ALL_ACCOUNTS.forEach { account ->
            assertEquals("Phone number must be shown on ${account.providerName}", "03349299961", account.phoneNumber)
            assertEquals(
                "Account holder name must be shown on ${account.providerName}",
                "MUHAMMAD MUSTAJAB HAIDER",
                account.accountHolderName
            )
            assertTrue("IBAN must not be blank for ${account.providerName}", account.iban.isNotBlank())
        }
    }

    @Test
    fun qrCodesRemainVisibleInEveryReceiverConnectionState() {
        ConnectionStatus.values().forEach { status ->
            assertTrue(
                "QR codes must remain visible when status=$status",
                PaymentAccountConfig.isQrVisibleOnReceiverHome(status)
            )
        }
    }

    @Test
    fun displayConfigDefaultsToAlwaysShowingQrPanelsWithoutAutoHiding() {
        val cfg = DisplayConfig()
        assertTrue(cfg.showPaymentSidePanels)
        assertFalse(cfg.autoHideQrOnInteraction)
    }

    @Test
    fun mirroringQrPresentationStaysAccessibleInPortraitAndLandscape() {
        // Landscape Car LCD + portrait phone -> SIDE_PANELS
        assertEquals(
            MirroringQrPresentation.SIDE_PANELS,
            PaymentAccountConfig.determineMirroringQrPresentation(
                isContainerLandscape = true,
                isStreamPortrait = true,
                aspectRatioMode = AspectRatioMode.FIT,
                sideMarginDp = 180f,
                bottomMarginDp = 0f,
                showSidePanels = true,
                isQrTemporarilyHidden = false
            )
        )

        // Portrait screen + landscape stream -> BOTTOM_CARDS
        assertEquals(
            MirroringQrPresentation.BOTTOM_CARDS,
            PaymentAccountConfig.determineMirroringQrPresentation(
                isContainerLandscape = false,
                isStreamPortrait = false,
                aspectRatioMode = AspectRatioMode.FIT,
                sideMarginDp = 0f,
                bottomMarginDp = 220f,
                showSidePanels = true,
                isQrTemporarilyHidden = false
            )
        )

        // Even when minimized / manually hidden / FILL mode -> PERSISTENT_DOCK (never completely gone)
        assertEquals(
            MirroringQrPresentation.PERSISTENT_DOCK,
            PaymentAccountConfig.determineMirroringQrPresentation(
                isContainerLandscape = true,
                isStreamPortrait = true,
                aspectRatioMode = AspectRatioMode.FILL,
                sideMarginDp = 0f,
                bottomMarginDp = 0f,
                showSidePanels = false,
                isQrTemporarilyHidden = false
            )
        )
        assertEquals(
            MirroringQrPresentation.PERSISTENT_DOCK,
            PaymentAccountConfig.determineMirroringQrPresentation(
                isContainerLandscape = true,
                isStreamPortrait = true,
                aspectRatioMode = AspectRatioMode.FIT,
                sideMarginDp = 180f,
                bottomMarginDp = 0f,
                showSidePanels = true,
                isQrTemporarilyHidden = true
            )
        )
    }

    @Test
    fun updateNotificationDeduplicationPreventsRepeatedAlertsForSameVersion() {
        assertTrue(GitHubUpdateManager.shouldNotifyForVersion(latestVersionCode = 18L, lastNotifiedVersionCode = 0L, installedVersionCode = 17L))
        assertTrue(GitHubUpdateManager.shouldNotifyForVersion(latestVersionCode = 19L, lastNotifiedVersionCode = 18L, installedVersionCode = 17L))
        assertFalse(GitHubUpdateManager.shouldNotifyForVersion(latestVersionCode = 18L, lastNotifiedVersionCode = 18L, installedVersionCode = 17L))
        assertFalse(GitHubUpdateManager.shouldNotifyForVersion(latestVersionCode = 17L, lastNotifiedVersionCode = 0L, installedVersionCode = 17L))
        assertFalse(GitHubUpdateManager.shouldNotifyForVersion(latestVersionCode = 16L, lastNotifiedVersionCode = 0L, installedVersionCode = 17L))
        assertFalse(GitHubUpdateManager.shouldNotifyForVersion(latestVersionCode = 0L, lastNotifiedVersionCode = 0L, installedVersionCode = 17L))
    }
}
