# Antigravity 2.0 for Android — Project Blueprint, Codebase Map & Operations Guide

> **Owner:** Ayush  
> **Workspace Isolation:** `Antigravity-2.0/` is a completely standalone project (`applicationId = "dev.agentic.antigravity2"`, `versionName = "2.0.0"`, `minSdk = 26`, `targetSdk = 34`, `compileSdk = 34`). **NEVER** modify `Antigravity-Android-1.3.1/` — treat it strictly as a read-only historical reference.  
> **Target Upstream:** Google Antigravity `2.40.0` (`TARGET_UPSTREAM_SLUG = "2.40.0-5902526466359296"`, Jetski Agent-First UI).  
> **Rule for Future Agents:** Use the **Quick Navigation Map** in Section 3 to jump directly to the exact file and line range before opening unrelated modules. Never re-scan the entire repository for focused UI, proxy, or bridge edits.

---

## 1. Product Vision & Implemented Capabilities

1. **1:1 Desktop Agent Continuity on Phone (`ORIGINAL_DESKTOP_HUB` Mode):**
   - Mirrors **all** laptop workspaces/projects (`ListProjects` / `ProjectUpdatesStream`, e.g., `Antigravity-Android-1.3.1`, `erp mcp`, `bca 3rd sem`, `scam detection`, `smart tv`, `personal gpt`, `jarvis`, etc.) and **all** conversations across all 5 streamed Connect-RPC summary frames (`JetboxSubscribeToSummaries`, ~`670 KB` raw multi-frame stream) without filtering, truncation, or auto-deletion.
   - Connects over Wi-Fi LAN, Tailscale (`100.x.y.z`, for 4G/5G anywhere access), or ADB reverse (`127.0.0.1:58999`) to `laptop-companion/bridge.py`.
   - Persists host IP, port, TLS toggle, and pairing token across app restarts using `KeystoreSecretStorage` + `ag_host_prefs` and auto-connects on cold start.
2. **Mobile-Compacted Jetski `2.40.0` WebView UI (`JetskiBundleLoader.kt`):**
   - Runs Antigravity's real upstream Jetski Web bundle inside Android WebView (`JetskiWebViewHost.kt`) with mobile drawer gestures, bottom-sheet menus, keyboard guards, file/image attachment & download bridges, and OLED `#000000` / light theming.
   - **Mobile Header, Right Sidebar & Offline Dot:**
     - `Go Back`, `Go Forward`, `Toggle Overview Panel`, and header `More actions` (`...`) are hidden (`display: none`, `width: 0`); **`Toggle Side Panel` (`[ | ]`) stays active** inside chats to open the Right Sidebar (`Review`, `Open File`, `Terminal`, `Browser`, `Side Question`, `Plugins`, `Artifacts`, `Background Tasks`).
     - No floating amber offline pill — instead a **7px subtle glowing off-white dot** (`#agy-offline-topbar-dot`) sits in the top-right action slot when offline (tap to reconnect).
     - `Project / Conversation Title` breadcrumb dynamically auto-fits (`13px` -> `10px`) using `nav.dataset.agyFitSig` cache (zero redundant reflows).
   - **Composer Context Row & 60 FPS Performance:**
     - The `This Device / Folder Name / branch` row above the composer stays on **one compact horizontal line** (`11px`, ellipsis on long folder names).
     - `uiObs` ignores typing inside `[contenteditable="true"]` and debounces (`95ms`), `__agyRefreshOfflineUiState` caches bridge snapshots (`2.5s` TTL + event invalidation) and skips closed-drawer row loops, and drawer `backdrop-filter: blur(...)` activates only while open/dragging (`none` when closed).
   - **Sidebar Mobile UX Fixes:**
     - **Touch Scroll Guard:** Blocks React `onPointerDown` drag-to-reorder on `[data-sidebar-section-drop-id]` and `[data-sidebar-row-id]` for touch/pen pointers while preserving native `pan-y` vertical scrolling, tap-to-open, and menu buttons.
     - **Customize Sidebar Menu Trigger:** Includes a capture-phase `click` React-fiber fallback calling `w9d.memoizedProps.onOpenChange(!open)` when Base UI's trigger fails (`triggerCount: 0`), reliably opening the mobile bottom sheet (`Group By`, `Sort By`, `Archived Only`, `Advanced`).
     - **Project/Section Collapse Persistence:** `sanitizeAppStorageJson` (`JetskiWebViewHost.kt`) and `sanitizeNativeStorageItems` (`JetskiBundleLoader.kt`) preserve `sidebar_collapsed_sections` and `sidebar_collapsed_section_headers` across cold restarts.
     - **Clean Project Header:** Removes `#agy-projects-local-note`.
3. **Voice Input + Full Live Voice Mode (`Gemini Live`):**
   - Composer mic button runs fast native Android `SpeechRecognizer` dictation (`startSpeechToText` / `stopSpeechToText`).
   - **Start Voice mode** (`[data-testid="voice-pill"]`) bypasses dictation interception, routes `/voice/health`, `/voice/chats`, `/voice/recordings` through the RPC interceptor, and tunnels bidirectional WebSocket `/voice/ws` audio frames via `LocalStreamProxyServer` -> `bridge.py` -> desktop `language_server` (with `Origin` stripped and live `x-codeium-csrf-token` injected).
4. **True Offline Mode, Smart Top-30 Sync, Zero-Loop Streaming & Outbox (`SmartOfflineCacheSync` + `ConversationCacheStore`):**
   - **Offline Cold & Warm Start:** When the laptop/`bridge.py` is OFF or unreachable, Android skips blocking loading traps (`offlineBrowseUnlocked`), boots straight into cached workspaces/projects (`desktop_projects_b0.stream.bin`, `desktop_summaries_b0.stream.bin`, plus offline snapshot fallback for `GetUserStatus`, `GetMendelFlags`, `HasAuthToken`, `GetRepoInfos`, `GetAllRules`/`Workflows`/`AgentScripts`, etc.), and renders every cached chat immediately.
   - **Zero-Loop Streams & 120s Session Metadata Cache:** `LocalStreamProxyServer` keeps ONLY `StreamAgentStateUpdates`, `JetboxSubscribeToSummaries`, `ProjectUpdatesStream`, `StartNarration`, and `StreamAudioTranscription` open (respecting Chromium's 6-connection HTTP/1.1 limit so `StreamAgentStateUpdates` never starves), while `RemoteHubProxyHandler.sessionMetadataCache` caches static metadata (`SubscribeToPlugins`, `SubscribeToMcpServerStates`, `GetSlashCommands`, `GetMendelFlags`, etc.) for `120s` per `connectionEpoch`.
   - **Smart Top-30 Incremental Sync (`SmartOfflineCacheSync.kt`):** Runs coalesced non-cancelling syncs (`pendingSyncIds` first, then Top 30 most recent chats). Diffs `(lastModifiedTime, stepCount, status)` against `files/opened_chat_cache/cache_index.json` + on-disk `.bin` existence, enforces a `45s` `RUNNING` chat cooldown, caches full history up to `300` steps (`-50` bounded above `300` with `{0,0}` metadata bounds), and enforces a `500 MB` unpinned LRU cap.
   - **Cached vs Uncached Chat Replay (`LocalStreamProxyServer.kt`):** `Frame0DiskTee` tees live `StreamAgentStateUpdates` Frame 0 directly to `<cascadeId>_agent_state.bin`. Offline, cached streams serve Frame 0 via HTTP `200` chunked and hold the socket (`holdOfflineStreamUntilReconnect`) so Jetski `tda()` never wipes messages on EOF. Uncached chats show `#agy-offline-uncached-card` and push their `cascadeId` to `pendingSyncIds`.
   - **Offline Message Outbox & Auto-Reconnect:** Prompts sent in cached chats offline save into `files/opened_chat_cache/offline_outbox.json`, show `#agy-offline-outbox-bar` with `[Cancel]`, and replay FIFO when `6s` `/bridge/health` + `onResume` probes detect recovery.
5. **Bridge-Only Build (On-Device Engine Removed, 2026-12-19):**
   - The product is **laptop bridge mode only** (`BackendMode.ORIGINAL_DESKTOP_HUB` is always the startup mode). The on-device PRoot/QEMU engine (`BackendProvisioningManager`, `LocalBackendLifecycleManager`, `STANDALONE_IN_APP_BACKEND`, `assets/rootfs.tar.gz`, `jniLibs/*.so`) was deleted, so the APK no longer ships ~40 MB of Linux payload.
   - First run shows `SetupWizardScreen` = a single **Connect to Laptop** card (IP / port / pairing token). It stays until a host + token are saved and the Jetski bundle is on disk.
   - `MainActivity.cleanupLegacyOnDeviceEngineFiles()` runs once (pref `legacy_ondevice_cleanup_done_v1`) and deletes old `files/rootfs` (~740 MB), `files/tmp` and download leftovers **without following symlinks** (`Files.walkFileTree`). Chat cache, Jetski bundle and prefs are kept.
   - `LOCAL_GEMINI_FALLBACK` still exists only as a debug/test path (`debug_fallback` intent extra on debug builds).

---

## 2. Repository & Gradle Module Structure

### Top-Level `Antigravity-2.0/`
- `PROJECT.md` — Product blueprint, verified status, codebase map, and build/test commands (this file).
- `ARCHITECTURE.md` — Deep technical dataflow, Connect-RPC framing, caching, WebView patching, and Dalvik/Chromium invariants.
- `.gitignore` — Excludes local build outputs, `laptop-companion/bridge_config.json`, `__pycache__/`, etc.
- `laptop-companion/`
  - `bridge.py` — Zero-dependency Python reverse proxy (`0.0.0.0:58999`), Hub auto-discovery, `/bridge/*`, HTTP chunked RPCs, `/voice/*`, and `/voice/ws` WS tunnel.
  - `start_bridge.bat` — Windows double-click launcher.
  - `README.md` — Quick setup guide for LAN / Tailscale / ADB reverse.
  - `bridge_config.json` — Local auto-generated pairing token & listen port (gitignored).
- `android/` — Multi-module Gradle project (16 modules in `settings.gradle.kts`).

### Gradle Modules (`Antigravity-2.0/android/`)
| Module | Responsibility | Key Files |
|---|---|---|
| `:app` | Entry activity, navigation, Host Settings UI, foreground keepalive, WebView host, SAF docs provider | `MainActivity.kt`, `AppNavigation.kt`, `JetskiWebViewHost.kt`, `SetupWizardScreen.kt`, `AppReleaseUpdater.kt`, `BackendKeepAliveService.kt`, `BackendQuickSettingsTileService.kt`, `AntigravityDocumentsProvider.kt`, `OnboardingVisuals.kt` |
| `:core:network` | Bridge client, Hub discovery/auth, Connect-RPC relay, stream proxy, bundle loader/patcher, smart offline sync & cache stores, Gemini provider | `RemoteHubProxyHandler.kt`, `RemoteHubConnectionManager.kt`, `ConversationCacheStore.kt`, `SmartOfflineCacheSync.kt`, `LocalStreamProxyServer.kt`, `LaptopBridgeClient.kt`, `JetskiBundleLoader.kt`, `JetskiWebViewRequestInterceptor.kt`, `LanguageServerGrpcWebHandler.kt`, `GrpcWebFrameCodec.kt`, `HubDataSyncManager.kt`, `AccountSyncManager.kt`, `DesktopHubDiscovery.kt`, `DesktopHubConfig.kt`, `DesktopModelCatalog.kt`, `GitWorkspaceManager.kt`, `WorkspaceSafSyncManager.kt`, `BackendMode.kt`, `GeminiModelProvider.kt` |
| `:core:data` | Encrypted Keystore secret storage (`pairingToken`, credentials) & repositories | `KeystoreSecretStorage.kt`, `Repositories.kt` |
| `:core:model` | Shared domain models | `Models.kt` |
| `:core:designsystem` | Compose theme, OLED colors, shared components, haptics, Git auth dialogs | `Theme.kt`, `Color.kt`, `Components.kt`, `HapticEngine.kt`, `GitAuthAndPermissions.kt` |
| `:agent-runtime` | Local agent loop runtime (for non-Hub fallback) | `AgentRuntime.kt` |
| `:model-provider` | LLM provider interface & Gemini wiring | `ModelProvider.kt` |
| `:tools:spi`, `:tools:local` | Tool SPI, file tools, and command security validator | `ToolsSpi.kt`, `LocalFileTools.kt`, `SandboxedCommandExecutor.kt` |
| `:feature:*` | Native Compose fallback screens (`conversations`, `projects`, `files`, `agentmanager`, `settings`, `terminal`, `browser`) | Screen composables + browser/terminal tests |

---

## 3. Quick Navigation Map ("Where to Edit for X")

> **LIVING MAP PROTOCOL:** Whenever any task adds, removes, or moves a feature, symbol, or CSS/JS block, update this table (and `SKILL.md` Section 3) at the end of the task so future sessions NEVER scan the whole repository.

| Task / Area | Exact File | Line Anchor / Symbol |
|---|---|---|
| Laptop Hub discovery, Windows PID/exe lookup, TLS probe, WS `/voice/ws` tunnel | `laptop-companion/bridge.py` | `_probe_hub_mode` (`92`), `_query_windows_exe_path` (`225`), `_get_alive_language_servers` (`249`), `_discover_hub_json_files` (`283`), `extract_embedded_jetski_zip` (`373`), `_proxy_websocket` (`590+`), `_proxy_request` (`685+`) |
| Pairing, cold-start fast reachability (`2s`), `isDesktopReachable`/`connectionEpoch`, reconnect probe | `core/network/.../hub/RemoteHubConnectionManager.kt`, `LaptopBridgeClient.kt` | `notifyConnectivityLost` (`81`), `probeBridgeReachable` (`102`), `LaptopBridgeClient` |
| Desktop Hub RPC proxy, `120s` `sessionMetadataCache`, offline fallback, outbox FIFO flush, >512 KB tee | `core/network/.../hub/RemoteHubProxyHandler.kt` | `sessionMetadataCache` (`65`, `302`, `674`, `1154`), `flushOfflineOutbox` (`97`), `relayRequest` (`265+`), `isSessionStaticMetadataRpc` (`1176`) |
| Smart Top-30 + `pendingSyncIds` sync (`1500`-step full / `-50` bounded), `45s` `RUNNING` cooldown, `500 MB` cap | `core/network/.../hub/SmartOfflineCacheSync.kt` | `RUNNING_CHAT_SYNC_COOLDOWN_MS` (`48`), `planDirtyTargets` (`60`), `syncPendingAndTopRecent` (`116`) |
| Multi-frame / per-chat disk cache, `cache_index.json`, `offline_outbox.json`, `pendingSyncIds` | `core/network/.../hub/ConversationCacheStore.kt` | `saveRawStreamSnapshot` (`1082`), `loadRawStreamSnapshot` (`1100`), `markChatPendingSync` (`1203`), `isChatCacheUpToDate` (`1243`), `enqueueOutboxMessage` (`1387`) |
| `preferUnfilteredDesktopSync`, `/voice/*` routing, CSRF checks | `core/network/.../jetski/LanguageServerGrpcWebHandler.kt`, `JetskiWebViewRequestInterceptor.kt` | `LanguageServerGrpcWebHandler` (`init` / `setBackendMode`), `JetskiWebViewRequestInterceptor.intercept` (`82`) |
| Local `127.0.0.1` chunked RPC (max 3–4 concurrent streams), `Frame0DiskTee`, `SnapshotDiskTee`, offline hold, `/voice/ws` | `core/network/.../hub/LocalStreamProxyServer.kt` | `tryServeOfflineAgentStateStream` (`435`), `tryServeOfflineSnapshotStream` (`477`), `holdOfflineStreamUntilReconnect` (`509`), `SnapshotDiskTee` (`549`), `Frame0DiskTee` (`591`) |
| Upstream `2.40.0` bundle offsets & patched JS disk cache (`patched_v130_p2_...`) | `core/network/.../jetski/JetskiBundleLoader.kt` | `KNOWN_240_ARM64_ZIP_OFFSET` (`84`), `serveAsset` (`500`) |
| Mobile CSS (drawer blur `#agy-sidebar-scrim`, hide `Go Back`/`Go Forward`/`Toggle Overview Panel`/header `More actions`, single-line composer context row) | `core/network/.../jetski/JetskiBundleLoader.kt` | `#agy-sidebar-scrim` (`739–757`), header & composer context (`954–1010`) |
| `BG_STREAM_METHODS`, `useStreamProxy` (`StreamAgentStateUpdates`, `JetboxSubscribeToSummaries`, `ProjectUpdatesStream`, voice), PRoot git guard, `nativeStorage` | `core/network/.../jetski/JetskiBundleLoader.kt` | `BG_STREAM_METHODS` (`1618`), `__agyMaybePromptGitLogin` (`1706`), `useStreamProxy` (`2064+`), `sanitizeNativeStorageItems` (`2144`) |
| 60 FPS `syncMobileUiState`, breadcrumb `agyFitSig` cache, debounced `uiObs`, offline snapshot & `#agy-offline-topbar-dot`, Right Panel chat font-size (`#agy-chat-font-ctrl`), mobile keyboard focus/scroll-dismiss (`setupMobileKeyboardGuards`), direction-aware 2s scroll arrows (`setupSmartScrollArrows`) | `core/network/.../jetski/JetskiBundleLoader.kt` | `syncMobileUiState` (`3280`), `ensureRightPanelChatFontControls` (`3450`), `setupMobileKeyboardGuards` (`3530`), `setupSmartScrollArrows` (`3610`), `scheduleMobileUiSync` (`3670`), `uiObs` (`3690`) |
| WebView host, `sanitizeAppStorageJson`, JS bridge (`isDesktopHubMode`/`isDesktopOfflineMode`/`retryDesktopHub`) | `app/.../ui/JetskiWebViewHost.kt` | `sanitizeAppStorageJson` (`543`), `isDesktopHubMode` (`1125`), `isDesktopOfflineMode` (`1130`) |
| App startup, runtime init, `scheduleNonCancellingSmartSync`, `6s` reconnect probe, Host Settings dialog | `app/.../MainActivity.kt`, `app/.../ui/AppNavigation.kt` | `MainActivity` (`33`), `scheduleNonCancellingSmartSync` (`358`), `AppNavigationScaffold` |

---

## 4. Build, Test, Install & Live Phone Verification Commands

> **Windows Environment Note:** Always invoke the explicit Python binary when running `run_gradle.py` (`C:\Users\ayush_lr8ru2y\AppData\Local\Python\pythoncore-3.14-64\python.exe`), because bare `python` in sandboxed terminals may hit the inaccessible `WindowsApps` alias. Always `Set-Location "Antigravity-2.0\android"` before running `run_gradle.py`.

### Fast Verification (UI / Bundle / Network Edits)
```powershell
Set-Location "Antigravity-2.0\android"
C:\Users\ayush_lr8ru2y\AppData\Local\Python\pythoncore-3.14-64\python.exe run_gradle.py :app:assembleDebug :core:network:testDebugUnitTest --rerun-tasks --console=plain
```

### Full Multi-Module Suite (Final Verification Before Reporting Complete)
```powershell
Set-Location "Antigravity-2.0\android"
C:\Users\ayush_lr8ru2y\AppData\Local\Python\pythoncore-3.14-64\python.exe run_gradle.py :app:assembleDebug testDebugUnitTest :tools:local:test --rerun-tasks --console=plain
```

### Install & Launch on Connected USB Phone (`10BFB50Z70005TH`, `1080x2376`, `dpr=2.75`)
```powershell
adb -s 10BFB50Z70005TH install -r "Antigravity-2.0\android\app\build\outputs\apk\debug\app-debug.apk"
adb -s 10BFB50Z70005TH shell am force-stop dev.agentic.antigravity2
adb -s 10BFB50Z70005TH shell am start -n dev.agentic.antigravity2/dev.agentic.workspace.MainActivity
```

### Start Laptop Companion Bridge (`bridge.py`)
```powershell
C:\Users\ayush_lr8ru2y\AppData\Local\Python\pythoncore-3.14-64\python.exe -u "Antigravity-2.0\laptop-companion\bridge.py"
```

### Verify Live WebView DOM via CDP (Run `adb forward` in the same command)
```powershell
$p = (adb -s 10BFB50Z70005TH shell pidof dev.agentic.antigravity2).Trim()
adb -s 10BFB50Z70005TH forward tcp:9222 "localabstract:webview_devtools_remote_$p"
# Query http://127.0.0.1:9222/json immediately in the same command session
```

---

## 5. Current Verification Baseline

- **Full Multi-Module Build & Test Suite (`task-3305` + `parse_test_xml.py`):** `:app:assembleDebug testDebugUnitTest :tools:local:test --rerun-tasks --console=plain` — **BUILD SUCCESSFUL** (`270` actionable tasks): **111 total tests** across **22 XML files** (**107 passed**, **0 failed**, **0 errors**, **4 skipped**: `StageP13RealGeminiIntegrationTest` [3], `StageP13CommandSecurityTest` [1]; includes `SmartOfflineCacheSyncTest` `3/3` passing).
- **Live Physical Device Checks (`10BFB50Z70005TH`):**
  - **1st & 2nd Chat Open (`<2.5s`, Zero Socket Starvation):** `Casual Greeting` (`285ee4f3`: `bodyLen=2621`, `spinners=0`, `chat1_fixed.png`) and `edab348c` (`bodyLen=3756`, `spinners=0`) load cleanly with Right Sidebar `Toggle Side Panel` (`[ | ]`) functional.
  - **60 FPS & Network Optimization (`task-3259`, `task-3263`):** Home typing `__agyRefreshOfflineUiState` dropped `84.5ms -> 15.5ms` (`jank50: 0`, `p95: 16.7ms`); Preloaded `Custom TV` (`1107` steps) JS overhead dropped `894.3ms -> 0.1ms` (`p95: 16.7ms`); Non-preloaded `Personal G Design` wire traffic dropped `2.10 MB -> 0.12 MB` (**~94% reduction**), `p95: 16.7ms`; drawer frosted blur intact (`drawer_blur_check.png`).
  - **Topbar & Context Row:** `More actions` (`...`) and `Toggle Overview Panel` hidden cleanly in header; `#agy-offline-topbar-dot` (`7px` glowing off-white dot) renders offline; `This Device / Folder / main` fits on **one horizontal line** (`28px`, `welcome_single_line.png`).
  - **Offline, Queue, Outbox & Folder Collapse:** Offline cold start, `baca85cf` (`8.4M`) cached playback, `2bcb682f` uncached card -> `pendingSyncIds` (`1.8M` auto-download on reconnect), `edab348c` `[Cancel]` & FIFO outbox replay, and `erp mcp` folder collapse surviving `force-stop` cold restart all verified live.
