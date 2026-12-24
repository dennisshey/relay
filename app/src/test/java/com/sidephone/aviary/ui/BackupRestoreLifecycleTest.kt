package com.sidephone.aviary.ui

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupRestoreLifecycleTest {

    @Test
    fun restartsSignalAndInstagramWhenDbRestoreFails() = runBlocking {
        val events = mutableListOf<String>()
        val result = runCatching {
            performBackupRestore(
                hasSignal = true,
                hasInstagram = true,
                hasImessage = false,
                hasAnyAccounts = true,
                hasContactNames = false,
                conversationsCount = 3,
                messagesCount = 10,
                stopSignal = { events += "stop:signal" },
                stopInstagram = { events += "stop:instagram" },
                restoreDb = { events += "restoreDb"; error("db boom") },
                restoreAccounts = { events += "restoreAccounts" },
                reloadContactNames = { events += "reloadContacts" },
                startSignal = { events += "start:signal" },
                startInstagram = { events += "start:instagram" },
                isImessageInitialized = { false },
                startImessage = { events += "start:imessage" },
            )
        }

        assertTrue(result.isFailure)
        assertEquals(
            listOf("stop:signal", "stop:instagram", "restoreDb", "start:signal", "start:instagram"),
            events,
        )
    }

    @Test
    fun restartsSignalAndInstagramWhenAccountRestoreFails() = runBlocking {
        val events = mutableListOf<String>()
        val result = runCatching {
            performBackupRestore(
                hasSignal = true,
                hasInstagram = true,
                hasImessage = false,
                hasAnyAccounts = true,
                hasContactNames = true,
                conversationsCount = 1,
                messagesCount = 2,
                stopSignal = { events += "stop:signal" },
                stopInstagram = { events += "stop:instagram" },
                restoreDb = { events += "restoreDb" },
                restoreAccounts = { events += "restoreAccounts"; error("accounts boom") },
                reloadContactNames = { events += "reloadContacts" },
                startSignal = { events += "start:signal" },
                startInstagram = { events += "start:instagram" },
                isImessageInitialized = { false },
                startImessage = { events += "start:imessage" },
            )
        }

        assertTrue(result.isFailure)
        assertEquals(
            listOf(
                "stop:signal",
                "stop:instagram",
                "restoreDb",
                "restoreAccounts",
                "start:signal",
                "start:instagram",
            ),
            events,
        )
    }

    @Test
    fun restartsOnlyTransportsThatWereStoppedAndStartsEachOnceOnSuccess() = runBlocking {
        val events = mutableListOf<String>()
        val failed = runCatching {
            performBackupRestore(
                hasSignal = true,
                hasInstagram = false,
                hasImessage = false,
                hasAnyAccounts = true,
                hasContactNames = false,
                conversationsCount = 1,
                messagesCount = 1,
                stopSignal = { events += "stop:signal" },
                stopInstagram = { events += "stop:instagram" },
                restoreDb = { error("disk full") },
                restoreAccounts = {},
                reloadContactNames = {},
                startSignal = { events += "start:signal" },
                startInstagram = { events += "start:instagram" },
                isImessageInitialized = { false },
                startImessage = {},
            )
        }
        assertTrue(failed.isFailure)
        assertEquals(listOf("stop:signal", "start:signal"), events)

        val okEvents = mutableListOf<String>()
        val ok = performBackupRestore(
            hasSignal = true,
            hasInstagram = true,
            hasImessage = true,
            hasAnyAccounts = true,
            hasContactNames = true,
            conversationsCount = 4,
            messagesCount = 9,
            stopSignal = { okEvents += "stop:signal" },
            stopInstagram = { okEvents += "stop:instagram" },
            restoreDb = { okEvents += "restoreDb" },
            restoreAccounts = { okEvents += "restoreAccounts" },
            reloadContactNames = { okEvents += "reloadContacts" },
            startSignal = { okEvents += "start:signal" },
            startInstagram = { okEvents += "start:instagram" },
            isImessageInitialized = { true },
            startImessage = { okEvents += "start:imessage" },
        )
        assertEquals(RestoreResult(4, 9, needsRestartForImessage = true), ok)
        assertEquals(
            listOf(
                "stop:signal",
                "stop:instagram",
                "restoreDb",
                "restoreAccounts",
                "reloadContacts",
                "start:signal",
                "start:instagram",
            ),
            okEvents,
        )
    }
}
