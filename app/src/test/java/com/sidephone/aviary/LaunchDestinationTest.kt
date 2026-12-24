package com.sidephone.aviary

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LaunchDestinationTest {

    @Test
    fun notificationOrShortcutOpensThread() {
        val dest = resolveLaunchDestination(
            action = "android.intent.action.VIEW",
            conversationId = 42L,
            dataScheme = null,
            schemeSpecificPart = null,
        )
        assertEquals(LaunchDestination.OpenThread(42L), dest)
    }

    @Test
    fun conversationExtraTakesPrecedenceOverSmsUri() {
        val dest = resolveLaunchDestination(
            action = "android.intent.action.SENDTO",
            conversationId = 7L,
            dataScheme = "smsto",
            schemeSpecificPart = "+15551234567",
        )
        assertEquals(LaunchDestination.OpenThread(7L), dest)
    }

    @Test
    fun sendToSmsAndSmstoStripQueryAndSlashes() {
        assertEquals(
            LaunchDestination.SendTo("+15551234567"),
            resolveLaunchDestination(
                action = "android.intent.action.SENDTO",
                conversationId = -1L,
                dataScheme = "smsto",
                schemeSpecificPart = "+15551234567?body=hello",
            ),
        )
        assertEquals(
            LaunchDestination.SendTo("5551234567"),
            resolveLaunchDestination(
                action = "android.intent.action.SEND",
                conversationId = -1L,
                dataScheme = "sms",
                schemeSpecificPart = "//5551234567",
            ),
        )
        assertEquals(
            LaunchDestination.SendTo("+15559990000"),
            resolveLaunchDestination(
                action = "android.intent.action.VIEW",
                conversationId = 0L,
                dataScheme = "mmsto",
                schemeSpecificPart = "+15559990000",
            ),
        )
    }

    @Test
    fun ignoresLauncherNonSmsAndBlankTargets() {
        assertNull(
            resolveLaunchDestination(
                action = "android.intent.action.MAIN",
                conversationId = -1L,
                dataScheme = null,
                schemeSpecificPart = null,
            ),
        )
        assertNull(
            resolveLaunchDestination(
                action = "android.intent.action.VIEW",
                conversationId = -1L,
                dataScheme = "https",
                schemeSpecificPart = "//example.com",
            ),
        )
        assertNull(
            resolveLaunchDestination(
                action = "android.intent.action.SENDTO",
                conversationId = -1L,
                dataScheme = "sms",
                schemeSpecificPart = "?body=only",
            ),
        )
    }
}
