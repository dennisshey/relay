package com.sidephone.aviary.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar

class ReactionToggleTest {

    @Test
    fun tappingOwnReactionRemovesAndDifferentReactionReplaces() {
        assertNull(ownReaction(null))
        assertTrue(shouldAddReaction(null, "❤️"))

        val otherOnly = """{"aci-1":"❤️"}"""
        assertNull(ownReaction(otherOnly))
        assertTrue(shouldAddReaction(otherOnly, "❤️"))

        val mine = """{"me":"❤️","aci-1":"👍"}"""
        assertEquals("❤️", ownReaction(mine))
        assertFalse(shouldAddReaction(mine, "❤️"))
        assertTrue(shouldAddReaction(mine, "👍"))
        assertTrue(shouldAddReaction(mine, "😂"))

        assertNull(ownReaction("not-json"))
        assertTrue(shouldAddReaction("not-json", "❤️"))
    }

    @Test
    fun formatInboxTimeDistinguishesTodayYesterdayWeekdayAndOlder() {
        assertEquals("", formatInboxTime(0L))
        val cal = Calendar.getInstance().apply {
            set(2026, Calendar.DECEMBER, 23, 14, 0, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val now = cal.timeInMillis
        val yesterday = (cal.clone() as Calendar).apply { add(Calendar.DAY_OF_YEAR, -1) }.timeInMillis
        assertEquals("Yesterday", formatInboxTime(yesterday, now))

        val threeDaysAgo = (cal.clone() as Calendar).apply { add(Calendar.DAY_OF_YEAR, -3) }.timeInMillis
        val weekday = formatInboxTime(threeDaysAgo, now)
        assertTrue("Expected short weekday, got '$weekday'", weekday.length in 2..4 && weekday != "Yesterday")
    }

    @Test
    fun compactWidthTriggersForXhdpiNotHdpi() {
        assertTrue(isCompactWidthDp(240))
        assertFalse(isCompactWidthDp(320))
        assertFalse(isCompactWidthDp(360))
    }
}
