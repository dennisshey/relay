package com.sidephone.aviary.data

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.sql.DriverManager

/**
 * Verifies v13 -> v14 adds Room's exact index on messages(outgoing, status) idempotently,
 * and that MediaStore.enforceBudget resolves protectedPaths lazily only when over budget.
 */
class OutboxIndexMigrationTest {

    @Test
    fun migrationCreatesOutgoingStatusIndexIdempotently() {
        assertEquals(13, MIGRATION_13_14.startVersion)
        assertEquals(14, MIGRATION_13_14.endVersion)

        Class.forName("org.sqlite.JDBC")
        DriverManager.getConnection("jdbc:sqlite::memory:").use { conn ->
            conn.createStatement().use { it.execute(V13_MESSAGES) }
            conn.createStatement().use { it.execute(CREATE_MESSAGES_OUTGOING_STATUS_INDEX_SQL) }
            // Idempotent re-run must succeed.
            conn.createStatement().use { it.execute(CREATE_MESSAGES_OUTGOING_STATUS_INDEX_SQL) }

            val indexes = mutableListOf<String>()
            conn.createStatement().use { st ->
                st.executeQuery("PRAGMA index_list(`messages`)").use { rs ->
                    while (rs.next()) indexes += rs.getString("name")
                }
            }
            assertTrue("Missing index_messages_outgoing_status in $indexes", "index_messages_outgoing_status" in indexes)

            val cols = mutableListOf<String>()
            conn.createStatement().use { st ->
                st.executeQuery("PRAGMA index_info(`index_messages_outgoing_status`)").use { rs ->
                    while (rs.next()) cols += rs.getString("name")
                }
            }
            assertEquals(listOf("outgoing", "status"), cols)

            val plan = buildString {
                conn.createStatement().use { st ->
                    st.executeQuery(
                        "EXPLAIN QUERY PLAN SELECT id FROM messages WHERE outgoing = 1 AND status = 'FAILED' ORDER BY id ASC"
                    ).use { rs ->
                        while (rs.next()) appendLine(rs.getString("detail"))
                    }
                }
            }
            assertTrue("Expected query plan to use index_messages_outgoing_status, got: $plan",
                plan.contains("index_messages_outgoing_status"))
        }
    }

    @Test
    fun mediaStoreEnforceBudgetLoadsProtectedPathsLazilyOnlyWhenOverBudget() = runBlocking {
        val dir = Files.createTempDirectory("mediastore-budget-test").toFile()
        try {
            val store = MediaStore(dir)
            val oldTime = System.currentTimeMillis() - 2 * 60 * 60 * 1000L
            val f1 = java.io.File(dir, "a.bin").apply { writeBytes(ByteArray(100)); setLastModified(oldTime) }
            val f2 = java.io.File(dir, "b.bin").apply { writeBytes(ByteArray(100)); setLastModified(oldTime + 1_000L) }

            var loads = 0
            // Under budget (200 <= 250): loader must NOT be called.
            store.enforceBudget(maxBytes = 250L) {
                loads++
                emptySet()
            }
            assertEquals(0, loads)
            assertTrue(f1.exists() && f2.exists())

            // Over budget (200 > 150): loader called once; f1 is protected so f2 is evicted instead.
            store.enforceBudget(maxBytes = 150L) {
                loads++
                setOf(f1.absolutePath)
            }
            assertEquals(1, loads)
            assertTrue("Protected file must be kept", f1.exists())
            assertFalse("Unprotected file must be evicted", f2.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    private companion object {
        val V13_MESSAGES = """
            CREATE TABLE messages (
                id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                conversationId INTEGER NOT NULL,
                transportId TEXT NOT NULL,
                externalId TEXT,
                sender TEXT NOT NULL,
                body TEXT NOT NULL,
                timestamp INTEGER NOT NULL,
                outgoing INTEGER NOT NULL,
                status TEXT NOT NULL,
                mediaPath TEXT,
                mediaType TEXT,
                mediaUrl TEXT,
                reactions TEXT,
                replyToExternalId TEXT,
                replyToPreview TEXT,
                firstAttemptAt INTEGER
            )
        """.trimIndent()
    }
}
