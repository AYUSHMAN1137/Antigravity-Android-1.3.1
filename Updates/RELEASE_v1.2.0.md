# Antigravity for Android — v1.2.0

**Version:** `1.2.0` (`versionCode = 4`)  
**Release Artifact:** `dist/antigravity-v1.2.0-release.apk`  
**Size:** `43,585,096` bytes (~41.57 MB)  
**SHA-256:** `3649a571233daf4fe8294fddc5653cda5ababe4182bead832f5de3fafc9be811`

---

## What's New in v1.2.0

- **Antigravity `2.36.0` Support & Mandatory Migration:** Updated `BackendProvisioningManager` (`TARGET_UPSTREAM_VERSION = "2.36.0"`, `EXPECTED_BACKEND_SIZE = 222450352L`) and `JetskiBundleLoader` fast-path ZIP offsets for `2.36.0` (while keeping no proprietary Google binaries/assets inside the APK).
- **Instant `2.36.0` Model & Orchestrator Initialization:** Cached live `cascadeModelConfigData` and `orchestrator-model-roles` across `GetUserStatus` and `GetMendelFlags` in `RemoteHubProxyHandler` and `ConversationCacheStore` so `2.36.0` models, thinking effort groups, and merged Orchestrator selection appear immediately on launch without waiting for background flag polls.
- **Restored Model Thinking Effort & Fixed Focus Behavior:**
  - Disabled `2.36.0`'s mobile `hideThinkingEffort` override and preserved Base UI touch submenu behavior so Low / Medium / High effort selection works reliably.
  - Disabled `finalFocus` on the model selector popover so closing the model menu no longer auto-focuses the chat editor or pops up the keyboard.
- **Fixed Cloud Conversation Duplication:** Cleaned stale local/legacy summary caches against cloud `backend=2` IDs and remote projects in `ConversationCacheStore` and `RemoteHubProxyHandler`.
- **Automatic Landscape Tablet / Portrait Phone Switching:** Selecting **Tablet** or **Foldable** in Display Layout Emulation rotates to landscape; in **Auto** mode, rotating a phone to landscape automatically switches to Tablet layout and rotating back to portrait (on phones or tablets) switches back to Phone layout.
- **Streamlined Host Settings:** Defaulted permanently to **On-Device Standalone** and removed the experimental Backend Mode selector and redundant **Stop** button.
- **Platform Features:** Adaptive tablet/foldable multi-column UI, pinch-to-zoom on artifacts and diagrams, swipe gestures on conversation rows, Share Sheet (`ACTION_SEND`) integration, Android Quick Settings tile (`BackendQuickSettingsTileService`), ongoing notification controls (`BackendKeepAliveService`), optional Biometric lock, and Host Logs & Diagnostics viewer.

---

> **Install Note:** Signed release build (`versionCode = 4`, `versionName = "1.2.0"`). Uninstall any debug-signed build before installing if upgrading from a debug APK.
