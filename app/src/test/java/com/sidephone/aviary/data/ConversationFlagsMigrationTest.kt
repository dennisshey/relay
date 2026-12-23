package com.sidephone.aviary.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.sql.Connection
import java.sql.DriverManager

/**
 * v12 -> v13 against a real in-memory SQLite database. Existing conversations keep their data and
 * default to archived=0, pinned=0, blocked=0.
 */
class ConversationFlagsMigrationTest {

    @Test
    fun migrationAddsArchivePinBlockDefaultsAndIsIdempotent() {
        assertEquals(12, MIGRATION_12_13.startVersion)
        assertEquals(13, MIGRATION_12_13.endVersion)

        Class.forName("org.sqlite.JDBC")
        DriverManager.getConnection("jdbc:sqlite::memory:").use { conn ->
            conn.createStatement().use { it.execute(V12_CONVERSATIONS) }
            conn.createStatement().use {
                it.execute(
                    "INSERT INTO conversations (id, transportId, externalId, address, title, category, lastMessageAt, lastPreview, unreadCount, muted, draft, hidden, hiddenAt) " +
                        "VALUES (1, 'signal', 'aci-1', '+15550001', 'Maya', 'PRIMARY', 1000, 'hey', 1, 0, 'draft text', 0, 0)," +
                        "       (2, 'sms', 't-2', '+15550002', 'Dad', 'PRIMARY', 2000, 'call me', 0, 0, '', 0, 0)," +
                        "       (3, 'sms', 't-3', '+15550003', 'Old', 'SECONDARY', 3000, 'promo', 0, 0, '', 0, 0)",
                )
            }

            val statements = mutableListOf<String>()
            addConversationFlagColumns(columns(conn)) { sql ->
                statements += sql
                conn.createStatement().use { it.execute(sql) }
            }
            assertEquals(ADD_CONVERSATION_FLAGS_SQL.map { it.second }, statements)

            conn.createStatement().use { st ->
                st.executeQuery("SELECT id, title, draft, archived, pinned, blocked FROM conversations ORDER BY id").use { rs ->
                    assertTrue(rs.next())
                    assertEquals(1, rs.getInt("id"))
                    assertEquals("Maya", rs.getString("title"))
                    assertEquals("draft text", rs.getString("draft"))
                    assertEquals(0, rs.getInt("archived"))
                    assertEquals(0, rs.getInt("pinned"))
                    assertEquals(0, rs.getInt("blocked"))

                    assertTrue(rs.next())
                    assertEquals(2, rs.getInt("id"))
                    assertEquals(0, rs.getInt("archived"))
                    assertEquals(0, rs.getInt("pinned"))
                    assertEquals(0, rs.getInt("blocked"))

                    assertTrue(rs.next())
                    assertEquals(3, rs.getInt("id"))
                    assertFalse(rs.next())
                }
            }

            // Pin id=1 (older timestamp than id=2), archive id=3 -> verify ordering & separation.
            conn.createStatement().use {
                it.execute("UPDATE conversations SET pinned = 1 WHERE id = 1")
                it.execute("UPDATE conversations SET archived = 1 WHERE id = 3")
            }
            val activeIds = conn.createStatement().use { st ->
                st.executeQuery("SELECT id FROM conversations WHERE hidden = 0 AND archived = 0 ORDER BY pinned DESC, lastMessageAt DESC").use { rs ->
                    buildList { while (rs.next()) add(rs.getInt(1)) }
                }
            }
            assertEquals(listOf(1, 2), activeIds)

            val archivedIds = conn.createStatement().use { st ->
                st.executeQuery("SELECT id FROM conversations WHERE hidden = 0 AND archived = 1 ORDER BY lastMessageAt DESC").use { rs ->
                    buildList { while (rs.next()) add(rs.getInt(1)) }
                }
            }
            assertEquals(listOf(3), archivedIds)

            // Idempotent on re-run.
            val again = mutableListOf<String>()
            addConversationFlagColumns(columns(conn)) { again += it }
            assertTrue(again.isEmpty())
        }
    }

    @Test
    fun blockedConversationAlwaysSilencesNotifications() {
        val base = ConversationEntity(
            transportId = "signal",
            externalId = "group:abc",
            address = "group:abc",
            title = "Team",
            category = InboxCategory.PRIMARY,
        )
        assertFalse(base.shouldSilenceNotification(isGroup = true))
        assertTrue(base.copy(muted = true).shouldSilenceNotification(isGroup = true))
        assertFalse(base.copy(muted = true).shouldSilenceNotification(isGroup = true, aimedAtMe = true))

        // Blocked wins even over an @mention in a primary group.
        val blocked = base.copy(blocked = true)
        assertTrue(blocked.shouldSilenceNotification(isGroup = true, aimedAtMe = true))
        assertTrue(blocked.shouldSilenceNotification(isGroup = false))
    }

    private fun columns(conn: Connection): Set<String> {
        val out = HashSet<String>()
        conn.createStatement().use { st ->
            st.executeQuery("PRAGMA table_info(`conversations`)").use { rs ->
                while (rs.next()) out += rs.getString("name")
            }
        }
        return out
    }

    private companion object {
        val V12_CONVERSATIONS = """
            CREATE TABLE conversations (
                id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                transportId TEXT NOT NULL,
                externalId TEXT NOT NULL,
                address TEXT NOT NULL,
                title TEXT NOT NULL,
                category TEXT NOT NULL,
                lastMessageAt INTEGER NOT NULL,
                lastPreview TEXT NOT NULL,
                unreadCount INTEGER NOT NULL,
                muted INTEGER NOT NULL DEFAULT 0,
                draft TEXT NOT NULL DEFAULT '',
                hidden INTEGER NOT NULL DEFAULT 0,
                hiddenAt INTEGER NOT NULL DEFAULT 0,
                lastTransportId TEXT,
                groupName TEXT,
                protocolData TEXT,
                groupId TEXT
            )
        """.trimIndent()
    }
}
