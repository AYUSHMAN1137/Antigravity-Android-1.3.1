# Antigravity for Android — Plugin Compatibility Guide

Some Antigravity Marketplace plugins cannot run inside the **on-device Android PRoot** environment due to Android kernel/SELinux restrictions or desktop-only dependencies.

> [!NOTE]
> **Why `exebox` / trusted-CLI plugins fail on Android:**  
> Antigravity `2.38.0`'s `language_server` enforces its `exebox` Linux user-namespace sandbox (`CLONE_NEWUSER`) whenever a command invokes a trusted plugin CLI—even if `BypassSandbox: true` is passed. Android's kernel and SELinux block non-root apps from creating user namespaces (`CLONE_NEWUSER`), causing `fork/exec /usr/bin/language_server: operation not permitted`.

---

## ❌ Plugins That Do Not Work (On-Device PRoot Mode)

### 1. Trusted-CLI (`exebox`-Forced) Plugins
These plugins invoke local Go/CLI binaries that `language_server` forces through its `exebox` Linux namespace sandbox (`fork/exec /usr/bin/language_server: operation not permitted`):

| Plugin | ID / Name | Reason |
|--------|-----------|--------|
| **Google Drive** | `gdrive` | Confirmed `run_command.go` drops `BypassSandbox: true` and forces `exebox` (`CLONE_NEWUSER` blocked by Android). |
| **Gmail** | `gmail` | Uses the same Antigravity-managed OAuth/trusted-CLI `exebox` sandbox model as `gdrive`. |
| **Google Docs / Sheets / Slides** | `gdocs`, `gsheets`, `gslides` | Google Workspace CLI/trusted-CLI tools gated by the same `exebox` permission model. |
| **Google Cloud Developer (`gcloud`)** | `google-cloud-developer` (`gcloud`) | CLI invocations gated through `language_server` command sandboxing fail when `exebox` attempts `CLONE_NEWUSER`. |

### 2. Desktop-Only / Local Host Hardware Plugins
These plugins require a desktop OS, local Chrome binary, or host USB/ADB daemon rather than an unprivileged Android PRoot container:

| Plugin | ID / Name | Reason |
|--------|-----------|--------|
| **Chrome DevTools** | `chrome-devtools-plugin` | Requires a local desktop Google Chrome / Puppeteer runtime. |
| **Android CLI** | `android-cli-plugin` | Requires host Android SDK / `adb` daemon tooling targeting a connected device. |

---

## ✅ What *Does* Work on Android
- **Pure Remote HTTP / SSE MCP Servers** (plugins that communicate over HTTPS MCP endpoints without spawning `exebox`-gated local CLIs).
- **Text-Only Skills & Prompt Extensions** (custom rules, workflows, and instructions that don't rely on `exebox`-forced CLIs).
- **Standard PRoot Shell & Dev Tools** (`python3`, `pip`, `node`, `npm`, `git`, `curl`, `bash`) running normal commands outside `exebox`.
- **Google Drive / Workspace OAuth Sign-In UI**: Signing in and viewing connection status works; only `exebox`-enforced CLI execution is blocked on-device.

---

> **Tracking:** Native Android / non-`exebox` plugin support is tracked for **v1.4.0 Phase 4** in [PLAN_v1.4.0.md](Plans/PLAN_v1.4.0.md).
