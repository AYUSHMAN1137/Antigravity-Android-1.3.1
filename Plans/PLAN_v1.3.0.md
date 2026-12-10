# Antigravity for Android — v1.3.0 Release Plan

**Target Version:** `1.3.0` (`versionCode = 5`)  
**Theme:** Tested Multi-Backend Modes (Desktop Hub & BYOK), Developer Terminal & Git Tooling, Split Web Preview, and Workspace Portability

---

## Overview

**v1.2.0** shipped Antigravity `2.36.0` support, instant model/Orchestrator initialization, landscape Tablet / portrait Phone auto-switching, adaptive multi-column layouts, Share Sheet & Quick Settings integrations, biometric lock, and Host Logs & Diagnostics while locking Host Settings to **On-Device Standalone** until remote/BYOK backends are fully verified.

**v1.3.0** focuses on end-to-end verification of alternative backend modes, in-app developer & web preview tooling, and richer workspace/Git workflows.

---

## Phase 0: Mobile UX Polish (Antigravity `2.36.0` / `2.38.0` Shell Fixes)

- [x] Header icons no longer clip on phones (desktop `window-controls-reserve` spacer and `avatarSpacer` removed).
- [x] Logo menu shows `Version 1.3.0`; the desktop-only Zoom item is hidden.
- [x] Android Back closes dialogs, the side panel, or the sidebar first, and otherwise backgrounds the app instead of jumping to Home.
- [x] Swipe-vs-hold detector (8px threshold) and `agy-sidebar-open` guard stop hold/hover popups (`Pin`, etc.) from appearing when swiping or when the sidebar is closed.
- [x] Newest-first conversation loading (smaller initial slice, gentle background prefetch, "Loading older messages…" guard on fast scroll-up).
- [x] Keyboard guard: no auto-focus on New Conversation or chat open, no typing into the chat box while the sidebar is open, and the keyboard hides when menus open.
- [x] IME inset handling no longer shifts the UI when the keyboard is swiped away.
- [x] Seasonal `"Hide snow"` pill auto-hides on touchscreens and reveals briefly when tapping the snow ridge.
- [x] Sidebar overlay uses a fixed `60px` right reveal gap with dynamic scaling backdrop blur (`0px`–`10px`).
- [x] Removed deprecated Argon quota group from the Usage menu; fixed Google Drive `curl` Context Provider bootstrap error.
- [x] Overhauled setup download into a sleek OS-style onboarding screen with cycling tips, live Git progress, Google Sans typography, and a clean-room Compose Canvas aurora glow.

---

## Phase 1: Multi-Backend Verification & Re-Enablement

1. **End-to-End Desktop Hub Pairing & mDNS Verification**
   - Test `DesktopHubDiscovery` (ZeroConf/mDNS) and manual host/port/CSRF pairing against a live desktop Antigravity Hub over Wi-Fi/LAN and Tailscale/WireGuard.
   - Verify streaming RPCs, file sync, and cloud/local project separation when switching between On-Device Standalone and Desktop Hub.
2. **Gemini API (BYOK) End-to-End Verification**
   - Validate `LOCAL_GEMINI_FALLBACK` with Android KeyStore-encrypted Gemini API keys, tool calling, streaming responses, and clear error reporting for invalid/rate-limited keys.
3. **Host Settings Mode Switcher Restoration**
   - Re-enable the **Backend Mode** selector (`On-Device Standalone`, `Desktop Hub`, `Gemini API (BYOK)`) in `SettingsScreen.kt` once both paths pass automated and on-device verification.

---

## Phase 2: In-App Web Preview & Developer Tooling

1. **Split Web Preview Tab & Local Port Forwarding UI**
   - Add a split/floating in-app WebView preview for local dev servers (`localhost:3000`, `5173`, `8080`, etc.) running inside PRoot, plus a port-forwarding manager in Host Settings / Browser tab.
2. **Custom User-Agent & Viewport Presets**
   - Allow toggling the in-app browser preview between Desktop, Tablet, and Phone viewports.
3. **Mobile DevTools Overlay**
   - Optional Eruda / vConsole toggle inside the in-app WebView preview for inspecting DOM elements, network requests, and console logs on-device.
4. **Full-Screen Terminal & Quick Shell Snippets**
   - Enhance `:feature:terminal` with a dedicated virtual key ribbon (`ESC`, `Ctrl`, `Alt`, `Tab`, arrows) and customizable one-tap command snippets (`git status`, `pytest`, `npm test`, `./gradlew`).

---

## Phase 3: Git, Storage & Workspace Portability

1. **Built-in Git Authentication & Key Manager**
   - Hardware-backed KeyStore storage for SSH private keys and GitHub Personal Access Tokens (PATs), injected cleanly into PRoot `git` operations.
2. **Git Branch & Commit Bottom Sheet**
   - Quick mobile UI for viewing changed files, switching branches, staging changes, and committing without typing long shell commands.
3. **Direct Repository Cloning & `.agproj` Export/Import**
   - Shallow-clone GitHub/GitLab repositories into `{Project Name}/main/` and export/import portable workspace archives.
4. **Two-Way Background SAF Sync & Thermal/Battery Throttling**
   - Reliable bidirectional sync with external Android folders and adaptive polling throttling under low battery / thermal pressure.

---

## Phase 4: Upstream Compatibility & Release Checklist

- [x] **Device smoke test** on Pixel 10a (`65251JEA314950`): cold start, loading splash with Google Sans & bottom tips, Google Drive Context Provider `Ready`, sidebar 60px gap & backdrop blur, auto-hidden snow pill.
- [x] **Bundle-patch resilience:** `patchMainJsForMobile` records `JetskiPatchReport` (`avatarSpacerFixed`, `appVersion`, `newestFirstFixed`, `browserAux`, etc.) and surfaces missed-anchor warnings in `Log.w` and Host Settings **Diagnostics & Logs**.
- [ ] **Performance pass:** profile large `.md` file open and cloud chat hydration; confirm no jank on the Galaxy Tab A8.
- [x] Track upstream Antigravity `2.38.0` (`2.38.0-4725664708952064`) in `BackendProvisioningManager` and `JetskiBundleLoader` (keeping zero proprietary Google binaries/assets in source or APK).
- [x] Pass unit tests across `:core:network`, `:core:data`, `:feature:browser`, and `:feature:terminal` (`testDebugUnitTest`).
- [ ] Verify On-Device Standalone, Desktop Hub pairing, and Gemini API (BYOK) on **Galaxy Tab A8 (SM-X200)** (`ARMv8.0` QEMU mode + landscape/portrait tablet layout).
- [x] Bump `app/build.gradle.kts` to `versionCode = 5` / `versionName = "1.3.0"`.
- [x] Update `README.md` (version, features, compatibility) and write `Updates/RELEASE_v1.3.0.md`.
- [x] Build signed release APK, record SHA-256 (`3219abeb31cd7060949c3d87094f56feef653e0e5f283173817a272d2e4600e0`) in `Updates/RELEASE_v1.3.0.md` (ready for git publish with zero binaries).
