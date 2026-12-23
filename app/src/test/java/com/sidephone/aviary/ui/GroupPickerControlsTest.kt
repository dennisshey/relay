package com.sidephone.aviary.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GroupPickerControlsTest {

    @Test
    fun pinnedControlsShowNewGroupWhenNotInGroupMode() {
        val state = groupPickerControlsState(
            groupMode = false,
            selectedCount = 2,
            minMembers = SIGNAL_GROUP_MIN_MEMBERS,
        )
        assertEquals("New group", state.toggleLabel)
        assertNull(state.startLabel)
        assertFalse(state.showGroupNameField)
    }

    @Test
    fun pinnedSignalControlsShowCancelGroupNameAndStartFromOneMember() {
        val none = groupPickerControlsState(
            groupMode = true,
            selectedCount = 0,
            minMembers = SIGNAL_GROUP_MIN_MEMBERS,
        )
        assertEquals("Cancel", none.toggleLabel)
        assertNull(none.startLabel)
        assertTrue(none.showGroupNameField)

        val one = groupPickerControlsState(
            groupMode = true,
            selectedCount = 1,
            minMembers = SIGNAL_GROUP_MIN_MEMBERS,
        )
        assertEquals("Cancel", one.toggleLabel)
        assertEquals("Start (1)", one.startLabel)
        assertTrue(one.showGroupNameField)
    }

    @Test
    fun pinnedInstagramControlsShowStartFromTwoMembers() {
        val one = groupPickerControlsState(
            groupMode = true,
            selectedCount = 1,
            minMembers = INSTAGRAM_GROUP_MIN_MEMBERS,
        )
        assertEquals("Cancel", one.toggleLabel)
        assertNull(one.startLabel)
        assertTrue(one.showGroupNameField)

        val two = groupPickerControlsState(
            groupMode = true,
            selectedCount = 2,
            minMembers = INSTAGRAM_GROUP_MIN_MEMBERS,
        )
        assertEquals("Cancel", two.toggleLabel)
        assertEquals("Start (2)", two.startLabel)
        assertTrue(two.showGroupNameField)
    }
}
