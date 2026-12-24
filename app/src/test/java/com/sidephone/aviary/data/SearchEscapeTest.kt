package com.sidephone.aviary.data

import org.junit.Assert.assertEquals
import org.junit.Test
import java.sql.DriverManager

class SearchEscapeTest {

    @Test
    fun escapesBackslashPercentAndUnderscore() {
        assertEquals("hello", escapeLikeQuery("hello"))
        assertEquals("100\\%", escapeLikeQuery("100%"))
        assertEquals("foo\\_bar", escapeLikeQuery("foo_bar"))
        assertEquals("a\\\\b", escapeLikeQuery("a\\b"))
        assertEquals("\\\\\\%\\_", escapeLikeQuery("\\%_"))
        assertEquals("", escapeLikeQuery(""))
    }

    @Test
    fun sqliteLikeQueryMatchesWildcardsLiterally() {
        DriverManager.getConnection("jdbc:sqlite::memory:").use { conn ->
            conn.createStatement().use { st ->
                st.execute("CREATE TABLE messages (conversationId INTEGER, body TEXT)")
                st.execute("INSERT INTO messages VALUES (1, 'Save 100% today')")
                st.execute("INSERT INTO messages VALUES (2, 'Save 1000 today')")
                st.execute("INSERT INTO messages VALUES (3, 'file_name.txt')")
                st.execute("INSERT INTO messages VALUES (4, 'fileXname.txt')")
                st.execute("INSERT INTO messages VALUES (5, 'C:\\temp')")
            }

            fun search(q: String): List<Long> = conn.prepareStatement(
                "SELECT DISTINCT conversationId FROM messages WHERE body LIKE '%' || ? || '%' ESCAPE '\\' ORDER BY conversationId"
            ).use { ps ->
                ps.setString(1, escapeLikeQuery(q))
                ps.executeQuery().use { rs ->
                    buildList { while (rs.next()) add(rs.getLong(1)) }
                }
            }

            assertEquals(listOf(1L), search("100%"))
            assertEquals(listOf(3L), search("file_name"))
            assertEquals(listOf(5L), search("C:\\temp"))
        }
    }
}
