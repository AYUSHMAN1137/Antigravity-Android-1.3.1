package dev.agentic.core.network.hub

/**
 * Defines the active execution and RPC routing backend for Antigravity 2.0 (bridge-only build).
 *
 * - [ORIGINAL_DESKTOP_HUB]: The product mode. Relays to the desktop Antigravity Language Server Hub through
 *   `laptop-companion/bridge.py` over Wi-Fi/LAN, Tailscale or ADB reverse. The on-device PRoot engine
 *   (former STANDALONE_IN_APP_BACKEND / Mode B) was removed to keep the app light.
 *
 * - [LOCAL_GEMINI_FALLBACK]: An isolated fallback engine (P1.2/P1.3). Serves RPC requests in-process on Android
 *   using local tools and a BYOK Gemini API key stored in Android Keystore.
 */
enum class BackendMode(val displayName: String, val description: String) {
    ORIGINAL_DESKTOP_HUB(
        displayName = "Original Antigravity Desktop Hub (Mode A)",
        description = "Relays to a running desktop Antigravity Language Server Hub over Wi-Fi/LAN with authentic Google authentication."
    ),
    LOCAL_GEMINI_FALLBACK(
        displayName = "Local Gemini Agent Engine (Fallback)",
        description = "In-process Android agent engine using an independent BYOK Gemini API key and sandboxed local tools."
    )
}
