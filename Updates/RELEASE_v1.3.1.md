# Antigravity for Android — v1.3.1

**Version:** `1.3.1` (`versionCode = 6`)  
**Release Artifact:** `dist/antigravity-v1.3.1-release.apk`  
**Size:** `43,810,424` bytes (~41.78 MB)  
**SHA-256:** `ef11ede43584abbe7b7b070004d3f9c7457c6b24f5dc0d98cf5b4d9f6f13e8ac`

---

## What's New in v1.3.1 (Hotfix)

- **Updated App Logo:** Replaced the legacy white arch/horseshoe emblem with the updated gradient **Antigravity** app logo across the Android launcher icon, Setup Wizard, Onboarding install screen, and both loading splash overlays.
- **In-App GitHub Release Auto-Updater:** Added an automatic startup check against GitHub's latest stable release (`prerelease == false` only, ignoring upcoming nightly pre-releases) with an Antigravity-styled **Update Available** dialog (**Update Later** / **Update**), live APK download progress, and one-tap Android Package Installer launch.
- **Fixed Chat File Uploads:**
  - Picked external storage files are mapped directly to `/tmp/gemini_app/storage/...` with zero copy when All Files Access is granted, and opaque `content://` uploads are staged into `/tmp/gemini_app/uploads/` with automatic pruning (>2 hours / >50 MB).
  - Captured `<input type="file">` selections and forwarded staged `/tmp/gemini_app/...` paths cleanly into `sendUserCascadeMessage` so the AI can read uploaded files immediately without asking for paths.
- **Fixed Duplicate File Naming Across All File Types:**
  - Added a `MediaStore.Downloads` collision probe and pre-resolved unique names (`stem ($counter).ext`, e.g. `cool (1).html` instead of `cool.html (1)`) for base64/HTTP downloads and Android's **Save As** (`ACTION_CREATE_DOCUMENT`) picker with real `MimeTypeMap` MIME types.
- **Fixed "View in File Manager" on Uploaded & No-Project Files:**
  - Stripped `#L...` line fragments, `?query` parameters, and URL encoding in `revealInFilePicker` and `AntigravityDocumentsProvider.resolveHostPathForWorkspaceUri`.
  - No-project internal PRoot files now open Android's native **Save As** picker (pre-filled with a clean filename) instead of creating a bogus folder in `Downloads`.
- **Fixed Older Messages Scroll Teleport:** Fixed `[data-step-list]` remounting on the same conversation URL (`location.pathname`) from snapping the viewport back to the bottom while loading/unloading older messages.
- **Simplified Host Settings:** Removed the **Backend Mode** card and custom BYOK Gemini API key UI (which caused a black screen on reload), and refreshed `GEMINI.md` / `global_rules.md` + `JetboxWriteState` sandbox disablement on every backend boot.

---

> **Install Note:** Signed release build (`versionCode = 6`, `versionName = "1.3.1"`). Uninstall any debug-signed build before installing if upgrading from a debug APK.
