package dev.cody.editor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TabListTest {
    private val one = "content://docs/one.py"
    private val two = "content://docs/two.rs"
    private val three = "content://docs/three.md"

    @Test
    fun openAddsAndActivatesATab() {
        val state = TabList().open(one, "one.py")

        assertEquals(1, state.tabs.size)
        assertEquals(one, state.activeUri)
        assertEquals("one.py", state.active?.name)
        assertFalse(state.active!!.dirty)
    }

    @Test
    fun duplicateOpenSwitchesWithoutDuplicatingOrLosingState() {
        val state = TabList()
            .open(one, "one.py")
            .open(two, "two.rs")
            .setDirty(one, true)
            .setCursor(one, 17)

        val reopened = state.open(one, "renamed.py")

        assertEquals(2, reopened.tabs.size)
        assertEquals(one, reopened.activeUri)
        assertTrue(reopened.active!!.dirty)
        assertEquals(17, reopened.active!!.cursor)
        assertEquals("one.py", reopened.active!!.name)
    }

    @Test
    fun switchingTabsKeepsAllTabsInOrder() {
        val state = TabList()
            .open(one, "one.py")
            .open(two, "two.rs")
            .open(three, "three.md")
            .activate(two)

        assertEquals(two, state.activeUri)
        assertEquals(listOf(one, two, three), state.tabs.map { it.uri })
        assertEquals(state, state.activate("content://docs/missing"))
    }

    @Test
    fun closingANonActiveTabKeepsTheActiveTab() {
        val state = TabList()
            .open(one, "one.py")
            .open(two, "two.rs")
            .activate(one)
            .close(two)

        assertEquals(one, state.activeUri)
        assertEquals(listOf(one), state.tabs.map { it.uri })
    }

    @Test
    fun closingTheActiveTabSelectsTheNextTab() {
        val state = TabList()
            .open(one, "one.py")
            .open(two, "two.rs")
            .open(three, "three.md")
            .activate(two)
            .close(two)

        assertEquals(three, state.activeUri)
        assertEquals(listOf(one, three), state.tabs.map { it.uri })
    }

    @Test
    fun closingTheLastActiveTabSelectsThePreviousTab() {
        val state = TabList()
            .open(one, "one.py")
            .open(two, "two.rs")
            .activate(two)
            .close(two)

        assertEquals(one, state.activeUri)
    }

    @Test
    fun closingTheOnlyTabLeavesNoActiveTab() {
        val state = TabList().open(one, "one.py").close(one)

        assertTrue(state.tabs.isEmpty())
        assertNull(state.activeUri)
        assertNull(state.active)
    }

    @Test
    fun dirtyStateCursorAndNameArePerTab() {
        val state = TabList()
            .open(one, "one.py")
            .open(two, "two.rs")
            .setDirty(one, true)
            .setCursor(one, 5)
            .setCursor(two, 9)
            .rename(two, "main.rs")

        val first = state.tabs.first { it.uri == one }
        val second = state.tabs.first { it.uri == two }
        assertTrue(first.dirty)
        assertEquals(5, first.cursor)
        assertFalse(second.dirty)
        assertEquals(9, second.cursor)
        assertEquals("main.rs", second.name)

        val cleared = state.setDirty(one, false)
        assertFalse(cleared.tabs.first { it.uri == one }.dirty)
    }
}
