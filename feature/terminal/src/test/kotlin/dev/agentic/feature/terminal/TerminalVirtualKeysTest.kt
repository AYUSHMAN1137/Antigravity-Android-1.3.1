package dev.agentic.feature.terminal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TerminalVirtualKeysTest {

    @Test
    fun `virtual keys support history navigation, tab, esc, and ctrl shortcuts`() {
        val history = listOf("git status", "pytest")

        val up1 = applyVirtualTerminalKey("", "↑", ctrlActive = false, history = history, historyIndex = -1)
        assertEquals("pytest", up1.updatedInput)
        assertEquals(1, up1.nextHistoryIndex)

        val up2 = applyVirtualTerminalKey(up1.updatedInput, "↑", ctrlActive = false, history = history, historyIndex = up1.nextHistoryIndex)
        assertEquals("git status", up2.updatedInput)
        assertEquals(0, up2.nextHistoryIndex)

        val down = applyVirtualTerminalKey(up2.updatedInput, "↓", ctrlActive = false, history = history, historyIndex = up2.nextHistoryIndex)
        assertEquals("pytest", down.updatedInput)

        val tab = applyVirtualTerminalKey("ls", "TAB", ctrlActive = false, history = history, historyIndex = -1)
        assertEquals("ls  ", tab.updatedInput)

        val esc = applyVirtualTerminalKey("echo hi", "ESC", ctrlActive = false, history = history, historyIndex = 0)
        assertEquals("", esc.updatedInput)
        assertEquals(-1, esc.nextHistoryIndex)

        val ctrlC = applyVirtualTerminalKey("sleep 10", "c", ctrlActive = true, history = history, historyIndex = -1)
        assertTrue(ctrlC.cancelCommand)
        assertEquals("", ctrlC.updatedInput)

        val ctrlL = applyVirtualTerminalKey("status", "l", ctrlActive = true, history = history, historyIndex = -1)
        assertTrue(ctrlL.clearOutput)
        assertEquals("status", ctrlL.updatedInput)
    }
}
