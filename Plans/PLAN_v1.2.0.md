# Antigravity for Android — v1.2.0 Release Plan

**Target Version:** `1.2.0` (`versionCode = 4`)  
**Theme:** Major Mobile UX Upgrade, Tablet/Foldable Support, Developer Tooling & Android System Integrations  

---

## Overview

While **v1.1.0 / v1.1.1** focused on ARMv8.0 compatibility, launcher shortcuts, Host Settings polish, and popup menu stability, **v1.2.0** is a major feature and quality-of-life release bringing adaptive tablet layouts, richer Android system integrations, built-in developer diagnostics/tooling, and key WebView & reliability fixes.

---

## Phase 1: Stability & Core Bug Fixes

1. **Fix `chevron_right` Submenu Arrow Matching in `JetskiBundleLoader.kt`**
   - Update `chevronSliceRegex` in `patchMainJsForMobile` so `chevron=true` matches across newer Antigravity Web bundles (e.g. when class names or helper symbols differ from `can-hover:group-focus:flex`), ensuring model thinking-level chevrons are always visible and independently tappable.
2. **Dynamic Keyboard Height / IME Viewport Resizing**
   - Smooth out IME animation padding in `JetskiWebViewHost.kt` and WebView viewport resize handling so the chat input bar and scroll position never jump or clip when the virtual keyboard opens/closes.
3. **WebSocket / gRPC-Web Connection Resiliency**
   - Add automatic reconnect with exponential backoff and stream deduplication in `LanguageServerGrpcWebHandler` / `JetskiBundleLoader.kt` when switching between Wi-Fi and mobile data or resuming from background.
4. **Notification & Foreground Service Reliability (Android 13–15)**
   - Audit `BackendKeepAliveService` wake-locks, notification channel importance, and battery-optimization prompts so long-running agent tasks don't get killed mid-turn.

---

## Phase 2: Tablet, Foldable & Mobile UI Enhancements

1. **Tablet & Foldable Adaptive Multi-Column Layout**
   - Detect `WindowSizeClass` / viewport width (>= 600dp / >= 840dp) in `JetskiBundleLoader.kt` and `JetskiWebViewHost.kt` to allow persistent sidebar + conversation + aux pane on tablets (like Galaxy Tab A8 / SM-X200) and foldables instead of forcing phone-style full-screen overlay drawers.
2. **Pinch-to-Zoom on Artifacts, Diagrams & Images**
   - Enable smooth multi-touch pinch-to-zoom and pan on generated artifacts, Mermaid diagrams, web preview screenshots, and inline images inside the WebView.
3. **Pull-to-Refresh & State Sync**
   - Add a pull-down gesture (or top-bar action) to trigger workspace file-tree rescans, conversation list refresh, and Hub health checks.
4. **Swipe-to-Action on Conversation List**
   - Support quick swipe actions in the sidebar conversation list (e.g. swipe to pin/archive/delete with haptic confirmation).
5. **In-App Code Syntax Theme Selector**
   - Add a Host Settings / WebView theme option for code blocks (e.g. Default Dark, GitHub Dark, One Dark, Monokai).

---

## Phase 3: Android System Integrations

1. **Android Share Sheet Receiver (`ACTION_SEND` / `ACTION_SEND_MULTIPLE`)**
   - Register intent filters in `AndroidManifest.xml` and handle incoming shared text, code snippets, URLs, and images in `MainActivity.kt` -> `JetskiWebViewHost.kt` so users can share directly into a new or active Antigravity chat.
2. **Android Quick Settings Tile (`TileService`)**
   - Add a Quick Settings tile in the notification shade to start/stop the standalone on-device backend or show its live status (`Running` / `Stopped`).
3. **Rich Ongoing Notification Controls**
   - Add action buttons on the `BackendKeepAliveService` notification (e.g., **Stop Backend**, **Open Workspace**, **Abort Active Task**).
4. **Biometric App Lock (Optional)**
   - Add an optional Fingerprint / Face Unlock gate in Host Settings (`BiometricPrompt`) to protect workspace access and stored credentials.

---

## Phase 4: Developer Tooling, Diagnostics & Storage

1. **Integrated Backend & Logcat Debug Console**
   - Add a dedicated **Logs & Diagnostics** view inside Host Settings (`SettingsScreen.kt`) displaying live `LocalBackendLifecycleManager` stdout/stderr, PRoot/QEMU status, memory RSS, and filterable app logs with a one-tap **Copy / Share Logs** button.
2. **Storage Cleaner & Cache Manager**
   - Add a Storage section in Host Settings showing PRoot rootfs size, cached web bundles, and temp files, with one-tap cleanup for safe caches (e.g., old bundles, pip/npm caches).
3. **ZeroConf / mDNS Desktop Hub Auto-Discovery**
   - Use Android `NsdManager` to automatically discover Desktop Antigravity Hub instances on the local Wi-Fi network so users don't have to manually type IP/port.
4. **Visual Git Diff & Commit Bottom Sheet (or WebView Enhancement)**
   - Improve mobile diff readability (horizontal scroll / word-wrap toggle and clearer +/- highlighting) and provide a quick git status/branch summary in the workspace header.

---

## Phase 5: Verification & Release Checklist

- [ ] Unit tests pass across `:core:network`, `:core:data`, and `:feature:settings` (`testDebugUnitTest`).
- [ ] Cold-start and warm-start verification of all launcher shortcuts (`new_chat`, `workspace`, `settings`) and Share Sheet intents.
- [ ] Phone verification on **Pixel 10a** (`arm64` native mode) — UI, mobile bottom-sheet menus, haptics, IME resize, downloads.
- [ ] Tablet & ARMv8.0 verification on **Galaxy Tab A8 (SM-X200)** — adaptive tablet layout + QEMU compatibility mode.
- [ ] Signed release build (`:app:assembleRelease`) with `versionCode = 4`, `versionName = "1.2.0"`, SHA-256 recorded in `RELEASE_v1.2.0.md`.
