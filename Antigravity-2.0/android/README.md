# Google Antigravity for Android (Unofficial Port)

[![Platform: Android](https://img.shields.io/badge/Platform-Android%208.0%2B%20(ARM64%20%2F%20ARMv8.0)-3DDC84.svg?style=flat&logo=android)](https://www.android.com/)
[![Built with: Kotlin & Jetpack Compose](https://img.shields.io/badge/Built%20with-Kotlin%20%7C%20Jetpack%20Compose-7F52FF.svg?style=flat&logo=kotlin)](https://developer.android.com/jetpack/compose)
[![Latest Release](https://img.shields.io/github/v/release/monsterbag293-cloud/Antigravity-Android?include_prereleases&label=latest%20release&color=blue)](https://github.com/monsterbag293-cloud/Antigravity-Android/releases/latest)
[![GitHub Stars](https://img.shields.io/github/stars/monsterbag293-cloud/Antigravity-Android?style=flat&logo=github)](https://github.com/monsterbag293-cloud/Antigravity-Android/stargazers)

An unofficial native Android port and mobile compatibility runtime for **Google Antigravity**, allowing developers to run Antigravity's autonomous agent environment and workspace directly on Android phones and tablets without requiring a desktop tether.

> **Current Mobile App Release:** `v1.3.0` · **Supported Antigravity Version:** `2.38.0`

---

## 📥 Quick Download

**Get the latest version in one click:**

[![Download Latest Release](https://img.shields.io/badge/Download-Latest%20Release-blue?style=for-the-badge&logo=github)](https://github.com/monsterbag293-cloud/Antigravity-Android/releases/latest)

| Source | What you get | Recommended for |
|--------|--------------|-----------------|
| **[GitHub Releases](https://github.com/monsterbag293-cloud/Antigravity-Android/releases/latest)** | Latest signed APKs + release notes + SHA-256 checksums | Most users |

> Prefer the **Releases** page for the latest version, changelogs, and checksums.

---

## Table of Contents

- [Screenshots](#screenshots)
- [Features](#features)
- [Plugin Compatibility](PLUGIN_COMPATIBILITY.md)
- [Installation](#installation)
- [Project Structure](#project-structure)
- [Building from Source](#building-from-source)
- [Community, Issues & Feedback](#community-issues--feedback)

---

## Screenshots

<p align="center">
  <img src="docs/screenshots/antigravity_android_showcase.png" alt="Antigravity for Android UI Showcase" width="100%" />
</p>

| Google Sans Splash / Loading | Single-Conversation Chat | Interactive Sidebar Drawer | File Viewer |
| :---: | :---: | :---: | :---: |
| <img src="docs/screenshots/loading_screen.png" width="200" alt="Loading screen" /> | <img src="docs/screenshots/chat_view.png" width="200" alt="Chat view" /> | <img src="docs/screenshots/sidebar_drawer.png" width="200" alt="Sidebar Drawer" /> | <img src="docs/screenshots/Screenshot_20261122-175940.png" width="200" alt="Files and Web View" /> |

---

## Features

- **Antigravity `2.38.0` Support**: Current mobile runtime targets Antigravity **`2.38.0`** (`2.36.0`+ backward-compatible patching), with thinking effort levels (Low / Medium / High), merged Orchestrator selection, auto-hiding seasonal snow pill, and version-gated runtime migration.
- **OS-Style Onboarding, Git Login & Permissions Flow**: Full-screen onboarding download experience with cycling tips, live Git & tool progress, Google Sans / Google Sans Flex typography, a 100% original Jetpack Compose `Canvas` fluid aurora glow, and seamless Git login & Android permissions prompts.
- **Sidebar Reveal Gap & Dynamic Backdrop Blur**: Overlay drawer leaves a `60px` right-edge reveal gap with a dynamic scrim backdrop blur (`0px`–`6px`) as you open or swipe the drawer.
- **Native Edge-to-Edge & Voice Input**: Edge-to-edge Android layout with gesture-bar inset awareness and native Android `SpeechRecognizer` voice dictation directly into the chat composer.
- **Plugin & Skill Support**: Supports remote HTTP/SSE MCP servers, text skills, and plugin OAuth connections; see [PLUGIN_COMPATIBILITY.md](PLUGIN_COMPATIBILITY.md) for the full list of plugins that do not work inside Android PRoot due to `exebox` (`CLONE_NEWUSER`) or desktop-only requirements.
- **Bundle Patch Resilience & Diagnostics**: Tracks mobile `main.js` hook health (`JetskiPatchReport`) and surfaces missed-anchor warnings in **Host Settings -> Diagnostics & Logs**.
- **Native PRoot & Language Server Runtime**: Runs local language servers, gRPC-Web proxy streams, Python 3.12, Node.js v22, and Git natively inside an unprivileged Debian 12 ARM64 PRoot environment.
- **ARMv8.0 Compatibility Mode (QEMU)**: Bundled `libqemu-aarch64.so` with automatic `SIGILL` fallback (and a manual toggle in Host Settings) so older ARMv8.0 devices without LSE atomics can run the standalone backend.
- **Adaptive Tablet & Landscape Mode**: Automatically switches to Tablet layout in landscape and back to Phone layout in portrait, with manual Tablet / Foldable / Phone emulation in Host Settings.
- **Android System Integrations**: Share Sheet (`ACTION_SEND`) receiver, Quick Settings tile, rich ongoing notification controls, optional Biometric app lock, and Host Logs & Diagnostics viewer.
- **Mobile-Optimized Popup Menus & Bottom Sheets**: Touch-friendly stacked bottom sheets for menus like Model -> View Usage, 3-dot menus, and Projects.
- **Android Launcher App Shortcuts**: Long-press the app icon for **New Chat**, **Workspace**, or **Settings** shortcuts that work on both cold and warm starts.
- **Secret Host Settings & Cloud Downloads**: Hold the sidebar **Settings** button for 10 seconds to toggle the Google-themed **Host Settings** menu ON or OFF; supports downloading cloud workspace files directly to your device.
- **Swarm & Automations Support**: Full Swarm sidecar UI, persistent scheduled automations with conversation reuse, and rich Android notifications showing the assistant's actual response.
- **Clean Project & Chat Storage**: Separates workspace files (`{Project Name}/main/`) from synced conversation databases (`{Project Name}/chats/{Chat Name}/`).
- **Mobile Touch Drawer & Haptics**: Fluid, GPU-accelerated left panel with live finger tracking, horizontal swipe gestures, and native haptic feedback.
- **Strict Single-Conversation Layout**: Removes desktop split-view anomalies on narrow viewports; sequential conversation clicks load cleanly within the viewport.
- **Customization & Plugin OAuth Support**: Single-tap Marketplace installs and external authentication flows (e.g. Google Drive, GitHub) via Chrome Custom Tabs.
- **Bottom-Anchored Conversation Loading**: Opening a conversation lands cleanly at the bottom without scroll loops, and loading older messages preserves your current scroll position.
- **Native Sidebar Scrolling**: Smooth native vertical finger scrolling across Unread, Idle, and Project sections in the left sidebar.
- **Adaptive Vector Launcher Icon & Native Typography**: Official Antigravity gradient glyph inside Android's adaptive icon safe zone, paired with Google Sans and Material 3 design tokens.

---

## Installation

### Method 1: Direct Install on Android Phone / Tablet (Recommended)
1. Download the APK from the [latest version](https://github.com/monsterbag293-cloud/Antigravity-Android/releases/latest) on the Releases page.
2. Tap the downloaded file in your browser or File Manager.
3. If prompted, allow “Install from unknown sources” for your browser / file manager.
4. Tap **Install** and open the app. *(If upgrading from an older debug build to a release-signed build, uninstall the debug build first.)*

### Method 2: Via ADB (Android Debug Bridge)
If your device is connected to a computer with USB debugging enabled:

```bash
# Install the downloaded APK:
adb install -r path/to/antigravity-release.apk
```

To launch the app directly via command line:
```bash
adb shell am start -n dev.agentic.workspace/.MainActivity
```

---

## Project Structure

```text
Antigravity-Port/
├── app/                        # Android application module (Compose UI, MainActivity)
│   ├── src/main/kotlin/        # App navigation, WebView host, native bridges
│   └── src/main/res/           # Adaptive launcher icons, shortcuts, drawables, themes
├── core/
│   ├── data/                   # Local storage, key-value repositories
│   ├── designsystem/           # Themes, colors, typography (Google Sans)
│   ├── model/                  # Domain models (Conversations, Projects, Agents)
│   └── network/                # Jetski bundle loader, gRPC-Web frame codec, HTTP interceptor
├── feature/
│   ├── agentmanager/           # Custom agent creation and runtime controller
│   ├── browser/                # Integrated web browser pane
│   ├── conversations/          # Chat history and thread management
│   ├── files/                  # Workspace file browser and editor
│   ├── projects/               # Local folder projects and workspace manager
│   ├── settings/               # Host Settings UI and connection configuration
│   └── terminal/               # Local command runner and terminal shell
├── docs/screenshots/           # Screenshots shown in this README
├── dist/                       # Local packaged APK binaries (gitignored)
└── .github/                    # Issue forms, discussion templates, CI/CD workflows
```

---

## Building from Source

### System Requirements
- **Local Engine (Standalone PRoot):** 64-bit ARM device (`arm64-v8a`) running **Android 8.0 (API 26) or higher**. ARMv8.1+ CPUs run natively; older ARMv8.0 CPUs without LSE atomics are supported via the built-in QEMU Compatibility Mode.
- **Remote Host / Cloud Mode:** **Android 8.0 (API 26) or higher** on any 64-bit device.
- **RAM Recommendation:** 6 GB+ recommended for the local standalone engine (4 GB for remote mode).

### Prerequisites (Building from Source)
- JDK 17 or higher
- Android SDK (API 34 / Build-Tools 34.0.0)

### Build Steps
```bash
# Debug build
./gradlew :app:assembleDebug

# Release build (requires keystore.properties if signing locally)
./gradlew :app:assembleRelease
```

---

## Community, Issues & Feedback

- **Bug Reports**: Encountered a visual glitch or gesture conflict? Open a [Bug Report](https://github.com/monsterbag293-cloud/Antigravity-Android/issues/new?template=bug_report.yml) with your device model and steps to reproduce.
- **Feature Requests**: Have an idea for mobile UI improvements? Submit a [Feature Request](https://github.com/monsterbag293-cloud/Antigravity-Android/issues/new?template=feature_request.yml&labels=enhancement).
- **Discussions & Ideas**: Share mobile workflows and suggest ideas in [GitHub Discussions](https://github.com/monsterbag293-cloud/Antigravity-Android/discussions).

---

> [!IMPORTANT]
> ### Legal Disclaimer & Trademark Notice
> This project is an **independent, community-maintained compatibility layer** and is **not** created, endorsed, sponsored, or affiliated with Google LLC or Alphabet Inc.
>
> * **Google Antigravity**, **Gemini**, and related trademarks, logos, and service assets are the exclusive intellectual property of **Google LLC**.
> * This repository **does NOT claim any ownership or license** over Google's proprietary binaries, assets, or trademarks.
> * All rights to the underlying Antigravity software remain reserved by their respective copyright holders.
