package dev.agentic.feature.browser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BrowserPreviewTest {

    @Test
    fun `normalizePreviewUrl resolves local ports and hostnames properly`() {
        assertEquals("http://127.0.0.1:3000", normalizePreviewUrl(""))
        assertEquals("http://127.0.0.1:5173", normalizePreviewUrl(":5173"))
        assertEquals("http://127.0.0.1:8080", normalizePreviewUrl("8080"))
        assertEquals("http://localhost:3000", normalizePreviewUrl("localhost:3000"))
        assertEquals("http://127.0.0.1:4200", normalizePreviewUrl("127.0.0.1:4200"))
        assertEquals("https://example.com", normalizePreviewUrl("example.com"))
        assertEquals("http://192.168.1.10:3000", normalizePreviewUrl("192.168.1.10:3000"))
    }

    @Test
    fun `viewport presets expose expected bounds and desktop user-agent flags`() {
        assertEquals(390, ViewportPreset.PHONE.maxWidthDp)
        assertFalse(ViewportPreset.PHONE.desktopUserAgent)
        assertEquals(820, ViewportPreset.TABLET.maxWidthDp)
        assertFalse(ViewportPreset.TABLET.desktopUserAgent)
        assertTrue(ViewportPreset.DESKTOP.desktopUserAgent)
        assertTrue(DEFAULT_FORWARDED_PORTS.containsAll(listOf(3000, 5173, 8080)))
    }
}
