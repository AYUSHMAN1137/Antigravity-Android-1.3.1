# Antigravity for Android — v1.3.0

**Version:** `1.3.0` (`versionCode = 5`)  
**Release Artifact:** `dist/antigravity-v1.3.0-release.apk`  
**Size:** `43,743,780` bytes (~41.72 MB)  
**SHA-256:** `59d770ec6ff19e93420ae0d27dc200ede01c46cdbe00fa5d1875c138d62fb457`

---

## What's New in v1.3.0

- **Antigravity `2.38.0` Support & Version-Gated Migration:** Updated `BackendProvisioningManager` (`TARGET_UPSTREAM_VERSION = "2.38.0"`, `TARGET_UPSTREAM_SLUG = "2.38.0-4725664708952064"`, `EXPECTED_BACKEND_SIZE = 227562472L`) and `JetskiBundleLoader` fast-path ZIP offsets (`187_918_349L`, length `6_481_915L`). The migration prompt automatically appears only when an older runtime (`< 2.38.0`) is installed.
- **Fast Cold-Start & Zero Grey-Screen Boot:**
  - Moved APK/bundle ZIP inspection off the `MainActivity` main thread, added `Theme.Antigravity` (`windowBackground = #000000`), and guarded `ProcessRuntime` + `globalLifecycleMutex` across Activity recreations so cold start never stalls or kills a freshly launched backend.
  - Replaced `patchMainJsForMobile`'s slow full-bundle regex with a bounded slice lookup (`0.9s` vs `~107s`) and added on-disk pre-patched `main.js` caching.
  - Moved slow Debian `apt-get` git provisioning out of the blocking startup path (`ensureCurlShim` stays instant; background `apt-get` cleans stale `/var/lib/dpkg/status-old` and lock files).
  - Kept the Google Sans `"ANTIGRAVITY Loading..."` splash visible until `#root` mounts (with automatic `about:blank` recovery).
- **Edge-to-Edge Navigation Bar (No Permanent Black Bottom Bar):** Removed fixed bottom `navigationBars` Compose padding and transparentized the navigation bar so Antigravity's background & aurora extend behind the white gesture pill while `--ag-nav-bar-bottom` keeps interactive bars, modals, and sheets above it.
- **Seamless Git Login & Permissions Flow:**
  - Added 1-tap **Sign in to Git** (embedded GitHub/GitLab WebView sign-in with Google OAuth / `Continue with Google` support, external browser fallback, and automatic token capture + `/user` name/email fetch into `KeystoreSecretStorage` -> PRoot `.antigravity-git-askpass.sh`/`.gitconfig`) and **Log out of Git** in Host Settings (with optional expandable manual PAT/SSH fallback).
  - Moved **Enable all Permissions** (including All Files Access `MANAGE_EXTERNAL_STORAGE` with `ON_RESUME` refresh, Notifications, Microphone) and **Login with Git** out of the main setup menu and into the animated post-install Aurora screen alongside a **Skip** / **Continue** pill button.
  - Added **On-Demand PRoot Git Auto-Prompt**: automatically prompts for Git login when running PRoot or Git account-based commands (`git clone/push/pull/fetch/commit`, `gh`, or Git auth errors) or cloning/committing in Settings without credentials, and activates `[core] askPass` in `/root/.gitconfig` immediately without restarting the backend.
- **Sidebar Swipe Polish (Row Icons, Rename Popup & Blur Fix):**
  - Kept conversation row action icons (`conversation-archive-button`, `conversation-kebab`, `conversation-pin-button`) visible during sidebar swipes/holds while suppressing floating `[role="menu"]` context menus via synthetic `touchcancel`/`pointercancel` and menu dismissal when closed or swiping.
  - Fixed the swipe-right blur flicker (`blur -> unblur -> blur`) by pinning `--agy-sb-blur` cleanly to `0`/`1` before ending drag until the 220ms transition completes.
- **OS-Style Onboarding Install Screen & Clean-Room Aurora Glow:** Clicking **Download & Install Latest** transitions seamlessly out of the static setup cards into a full-screen onboarding experience featuring genuine **Google Sans** typography, cycling helpful pro tips, live streamed Git & runtime install progress (no longer appearing frozen at 39%), and an original clean-room Jetpack Compose `Canvas` fluid aurora glow at the bottom edge.
- **Upgraded Loading Splash:** Both startup loading overlays now render `"ANTIGRAVITY"` in **Google Sans Flex / Google Sans** and display cycling bottom tips (e.g., holding Settings for 10s to toggle Host Settings).
- **Fixed Usage Quota Catalog (Removed Argon):** Updated `DesktopModelCatalog` and `LanguageServerGrpcWebHandler` to remove legacy `"Gemini 4 Argon"` groups/models so Usage displays live current quota groups (`Gemini Models`, `Claude and GPT models`).
- **Fixed Google Drive Context Providers & Plugin CLIs:** Added automatic Debian `curl` + `git` provisioning with a Python 3.12 `/usr/local/bin/curl` fallback shim and unified `/root/.gemini -> /tmp/gemini_app` symlink, plus longer unary proxy timeouts (`25s`), fixing `"curl: not found"` / `"Error"` under **Context Providers** and `"Log in"` prompts after signing into Google Drive.
- **Sidebar Overlay Reveal Gap, Dynamic Blur & Gesture Guards:**
  - Phone sidebar overlay uses `calc(100vw - 60px)` to leave a fixed `60px` backdrop reveal gap on the right edge (tappable to dismiss).
  - Underlying chat interface scales blur smoothly from `0px` to `10px` (`--agy-sb-blur`) alongside a translucent scrim as the sidebar opens or is swiped away.
  - Conversation hold/hover action buttons (`Pin`, `Archive`, `More`) can no longer pop up during swipes or when the sidebar is closed/animating, and the `"Hide snow"` seasonal pill auto-hides unless briefly revealed by tapping the snow ridge.
  - Restricted unwanted chatbox auto-focus when tapping conversations, clicking **New Conversation**, or interacting inside the sidebar, fixed the upward UI jump when swiping left to close the keyboard, and fixed `/onboarding` `Skip`/`Continue` tap reliability.
  - Restored the **Customizations** button, added **Duplicate Conversation Detection & Cleanup** (removing broken/unloaded cloud or local duplicates), and fixed **Landscape / Tablet Mode** top status-bar spacing via live `WindowInsetsCompat` updates.
  - Added smooth open/close animations and swipe gestures for Settings and the right-side Workspace panel.
- **Bundle Patch Resilience Diagnostics (Phase 4):** `JetskiBundleLoader` now records a `JetskiPatchReport` (`lastPatchReport`), logs warnings if an upstream bundle update misses expected mobile anchors, and surfaces patch health inside Host Settings **Diagnostics & Logs**.

---

> **Install Note:** Signed release build (`versionCode = 5`, `versionName = "1.3.0"`). Uninstall any debug-signed build before installing if upgrading from a debug APK.
