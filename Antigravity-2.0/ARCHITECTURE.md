# Antigravity 2.0 — Technical Architecture & System Invariants

---

## 1. High-Level Two-Mode Continuity Topology

```text
  ┌──────────────────────────────────────────────────────────────────────────────┐
  │                  Antigravity 2.0 Android (`dev.agentic.antigravity2`)       │
  │                                                                              │
  │  Compose UI (`MainActivity`, `AppNavigation`, `HostSettingsDialog`)          │
  │    └── `JetskiWebViewHost` (`JetskiWebViewContent` — extracted for DEX <255) │
  │          ├── WebView Assets: `JetskiBundleLoader` (ZIP 2.40.0 + Decorator)   │
  │          │     ├── Mobile CSS + Drawer Gestures + Touch Drag-Reorder Guard   │
  │          │     ├── `w9d` Customize Sidebar Fiber Fallback + Auto-Fit Header  │
  │          │     └── `window.fetch` (`x-antigravity-post-body-b64` / Proxy)     │
  │          ├── Request Interception: `JetskiWebViewRequestInterceptor`         │
  │          │     └── `LanguageServerGrpcWebHandler` (`preferUnfiltered...`)    │
  │          │           ├── Primary: `RemoteHubProxyHandler` -> `bridge.py`     │
  │          │           └── Debug-only: `LOCAL_GEMINI_FALLBACK` (in-process) │
  │          ├── Streaming & WS Tunnel: `LocalStreamProxyServer` (127.0.0.1)     │
  │          │     └── `StreamAgentStateUpdates`, `StartNarration`, `/voice/ws`  │
  │          └── Persistence: `ConversationCacheStore` + `app_storage.json`      │
  └──────────────────────────┬───────────────────────────────┬───────────────────┘
                             │                               │
         PRIMARY (Laptop ON: LAN / Tailscale / ADB)   OFFLINE (Laptop / PC OFF)
                             ▼                               ▼
  ┌────────────────────────────────────────┐   ┌─────────────────────────────────┐
  │  `laptop-companion/bridge.py`          │   │  On-phone offline cache only    │
  │  • Listens `0.0.0.0:58999`             │   │  • Cached chats (Top 30+pending)│
  │  • Bearer Pairing Token Auth           │   │  • Offline outbox (FIFO replay) │
  │  • Fast Win32 Hub Discovery (PID+JSON) │   │  • No on-device agent (removed) │
  │  • HTTP / Chunked RPC / `/voice/*`     │   └─────────────────────────────────┘
  │  • Raw RFC-6455 `/voice/ws` WS Tunnel  │
  └──────────────────────────┬─────────────┘
                             │ 127.0.0.1:<hub_port> + live x-codeium-csrf-token
                             ▼
  ┌────────────────────────────────────────┐
  │  Desktop Antigravity Hub               │
  │  • `language_server` (`2.40.0`)        │
  │  • `~/.gemini/antigravity/daemon/`     │
  │  • All 26–31+ projects & 449+ chats    │
  └────────────────────────────────────────┘
```

---

## 2. Layer-by-Layer Architecture & Verified Mechanics

### 2.1 Laptop Companion Bridge (`laptop-companion/bridge.py`)
- **Zero-Dependency Runtime:** Pure Python 3 standard library (`ThreadingHTTPServer`, `http.client`, `socket`, `ssl`, `ctypes`, `subprocess`), listening on `0.0.0.0:58999` (`DEFAULT_LISTEN_PORT`).
- **Pairing & Config:** Auto-creates `bridge_config.json` (`listen_port`, `pairing_token`), validated via `Authorization: Bearer <token>`.
- **Fast Windows Hub Discovery (No WMI Hang):**
  - `_get_alive_language_servers()` uses `tasklist /NH /FO CSV` and `_query_windows_exe_path(pid)` uses `ctypes` `OpenProcess` + `QueryFullProcessImageNameW` (avoids slow/hanging `Get-CimInstance Win32_Process` WMI queries).
  - `_discover_hub_json_files()` reads `~/.gemini/antigravity/daemon/hub_*.json` for `pid`, `csrfToken`, `httpPort`, and `httpsPort`, probes **only** alive PIDs, and falls back to `Get-NetTCPConnection` if daemon JSONs are missing.
  - `_probe_hub_mode(port, csrf_token, use_tls, timeout=1.0)` explicitly tests HTTP and HTTPS separately so mismatched TLS sockets don't hang or misclassify live Hubs.
- **Concurrency & Stream Reliability:**
  - `BridgeState` protects cached Hub discovery/refresh with `_refresh_lock` (preventing concurrent parallel polls from spawning duplicate discovery probes or dropping active Hub state).
  - `_proxy_request` tracks `headers_sent` carefully so partial upstream disconnects never write duplicate HTTP status lines into chunked responses.
- **Endpoints & WebSockets:**
  - `/bridge/health` (liveness + active account/Hub metadata), `/bridge/status` (detailed diagnostics), `/bridge/jetski-bundle.zip` (extracts embedded upstream Jetski Web ZIP directly from desktop `language_server` via `extract_embedded_jetski_zip`), plus transparent Connect-RPC (`application/connect+proto`, `application/connect+json`, `application/grpc-web+proto`) and `/voice/*` forwarding.
  - `_proxy_websocket()` performs a raw socket HTTP/1.1 Upgrade for `/voice/ws?...`, **strips the browser `Origin` header** (preventing desktop Hub `403 Forbidden` CSRF origin rejections), injects the live desktop `x-codeium-csrf-token`, and relays bidirectional TCP frames cleanly between `LocalStreamProxyServer` and the desktop Hub.

### 2.2 Android Network & RPC Relay (`:core:network`)
1. **Request Capture & Header Bridge:**
   - WebView `shouldInterceptRequest` cannot read JS `fetch()` POST bodies directly on older/standard paths, so `JetskiBundleLoader.kt`'s `window.fetch` wrapper serializes `Uint8Array` / `ArrayBuffer` / `string` POST bodies into `x-antigravity-post-body-b64` headers before hitting `JetskiWebViewRequestInterceptor.intercept()`.
   - Long-lived server-push streams (`StreamAgentStateUpdates`, `StartNarration`, `StreamAudioTranscription`) set `useStreamProxy = true` and connect directly to `http://127.0.0.1:<LocalStreamProxyServer.port>/...`, avoiding `shouldInterceptRequest` blocking.
   - `window.WebSocket` rewrites `wss://.../voice/ws?...` -> `ws://127.0.0.1:<LocalStreamProxyServer.port>/voice/ws?...` (while `LocalStreamProxyServer` relays the WS upgrade + frames through `bridge.py` with pairing + CSRF auth).
2. **Backend Mode Propagation (`LanguageServerGrpcWebHandler.kt`):**
   - `hubProxyHandler?.preferUnfilteredDesktopSync = (mode == BackendMode.ORIGINAL_DESKTOP_HUB)` is set both in `init` and `setBackendMode(...)`.
   - When `ORIGINAL_DESKTOP_HUB` is active, the proxy acts as a **lossless mirror** of the laptop Hub — it never filters out projects/conversations or truncates Connect-RPC multi-frame responses.
3. **Multi-Frame Connect-RPC Streaming (`RemoteHubProxyHandler.kt`):**
   - **Protocol Behavior of Desktop Hub:** `JetboxSubscribeToSummaries` (`backend=0`) emits **5 Connect frames** (`100 + 100 + 100 + 100 + 49` = `449` conversations / ~`670 KB` across `26–31` projects) over a single HTTP stream, then stays open or completes. (`backend=2` cloud currently returns `failed_precondition` when cloud conversations are disabled.)
   - **Timeout & Activity Architecture (`readStreamSnapshot`):**
     - `readExact()` advances `lastFrameAtMs` as bytes actively flow in (not only after full-frame completion), preventing large `143–225 KB` Frame 0 payloads from timing out mid-read.
     - `isProjectOrSummaryStream` (`JetboxSubscribeToSummaries`, `ProjectUpdatesStream`) uses generous windows (`readTimeoutMs = 8000L`, `initialTimeoutMs = 4500L`, `maxTimeoutMs = 10000L`, `postFrameIdleMs = 280L`) so **all 5 frames** arrive cleanly before idle close.
     - `transformSummariesStreamWithCache` decodes **all** Connect-RPC data frames in `rawBytes` (`for (frame in allFrames)`) instead of only `frames.firstOrNull()`. When `preferUnfilteredDesktopSync` is true and live frames exist, raw multi-frame bytes are passed straight through and backed up atomically to `files/opened_chat_cache/desktop_summaries_b0.stream.bin` and `desktop_projects_b0.stream.bin`.
4. **Memory-Safe Streaming & On-Demand Per-Chat Caching (`RemoteHubProxyHandler.kt` + `ConversationCacheStore.kt`):**
   - `GetCascadeTrajectory` and `GetCascadeTrajectorySteps` can exceed `11–20 MB`. Reading entire bodies into Kotlin `ByteArray` / `JsonObject` causes Dalvik `OutOfMemoryError`.
   - **Rule:** Read only up to `MAX_TRAJECTORY_BUFFER_BYTES` (`512 KB`) prefix (`readPrefixWithinLimit`).
     - If `reachedEof` (`<= 512 KB`): save atomically via `saveOpenedChatBytes(effectiveCascadeId, kind, prefix, respContentType)`.
     - If `!reachedEof` (`> 512 KB`): open a `.tmp` `FileOutputStream` (`getOpenedChatFiles`), tee `prefix` + subsequent streamed chunks while Chromium reads `SequenceInputStream`, and finalize via `commitOpenedChatTemp(...)` on close without holding >512 KB in RAM.
   - `JetboxSubscribeToState` uses `isChatStateStream` timeouts (`8000L / 2500L / 6000L`, `150L` idle) and caches by `requestedCascadeId ?: extractUuidFromBodyOrNull(effectiveBodyBytes)`.
   - `fallbackOpenedChatOrStream(...)` serves cached `<cascadeId>_{traj|steps_<offset>|state}.bin` when the laptop bridge returns HTTP error or is unreachable.

### 2.3 Upstream Bundle Patching & Mobile UI Decorator (`JetskiBundleLoader.kt`)
1. **Bundle Validation & Cache Versioning:**
   - Supports embedded offsets from `2.40.0` (`KNOWN_240_ARM64_ZIP_OFFSET = 195_643_728L`) down to `2.35`, plus bridge-downloaded `/bridge/jetski-bundle.zip`.
   - Patched `main.js` is cached on disk under `${backingFile.name}.patched_v130_p2_${length}_${lastModified}.js`. **Critical invariant:** Any edit to `JetskiBundleLoader.kt`'s JS/CSS decorator automatically re-applies if `main.js` is re-patched (bump cache tag if ever changing cache format).
2. **Header & Navigation Adaptations:**
   - Desktop window reserves (`[data-testid="window-controls-reserve"]`, `[data-testid="legacy-window-controls-reserve"]`) and navigation arrows (`button[aria-label="Go Back"]`, `button[aria-label="Go Forward"]`) are hidden (`display: none !important; width: 0 !important;`).
   - `nav[aria-label="Breadcrumb"]` uses `flex: 1 1 0%; min-width: 0;` and CSS variable `--agy-hdr-fs`, dynamically calibrated inside `syncMobileUiState()` (`13, 12.5, 12, 11.5, 11, 10.5, 10 px`) so `ol.scrollWidth <= nav.clientWidth + 2` whenever possible.
3. **Touch Scrolling vs Desktop Drag-and-Drop (`pointerdown` Guard):**
   - Upstream React attaches `onPointerDown` drag-to-reorder handlers (`O=>{K(N,O)}`) on `[data-sidebar-section-drop-id]` and `[data-sidebar-row-id]`, bubbling to `#root`.
   - On touch (`e.pointerType === 'touch' || e.pointerType === 'pen'`), our capture-phase `document.addEventListener('pointerdown', ...)` calls `e.stopPropagation()` for sidebar rows/sections (unless the target is inside `[aria-haspopup]`, `[data-radix-dropdown-menu-trigger]`, `More options`, `Customize Sidebar`, `Create New Project`, or form controls). Touch swipes scroll smoothly via `touch-action: pan-y` while `click` (open chat / collapse folder) still fires normally.
4. **Base UI `Customize Sidebar` Trigger Fix (`v9d` / `w9d`):**
   - Upstream `v9d` renders a Base UI `Menu.Trigger` (`Ztb`) with `handle: Eb` (`Otb`) pointing to sibling `w9d` (`ub` in `F9d.Provider.sibling` right after `eMd`).
   - On Android WebView, `Ztb` fails to register its ref (`triggerCount: 0`), so clicks do nothing natively. Our capture `click` listener waits `30ms`; if `[data-testid="customize-sidebar-menu"]` did not toggle, it walks React fibers from `custBtn` to `eMd.return.sibling` (`w9d`) and invokes `w.memoizedProps.onOpenChange(!w.memoizedProps.open)` to open the native mobile bottom sheet.
5. **Sidebar Collapse Persistence & No Local Note:**
   - `localStorage` and `window.nativeStorage` (`files/app_storage.json`) pass `sidebar_collapsed_sections` and `sidebar_collapsed_section_headers` (`main-section-header`, `standalone`, project IDs) untouched.
   - `#agy-projects-local-note` is **not** injected under `Projects`.
6. **Voice Mode vs Dictation Mutual Exclusion:**
   - Composer mic (`button[data-tooltip-id="input-send-button-record-tooltip"]`) calls `window.__ANTIGRAVITY_ANDROID_BRIDGE__.startSpeechToText()`.
   - `[data-testid="voice-pill"]` (`Start Voice mode`) is excluded from `isComposerMicButton()`, allowing Jetski's WebView WebAudio + `/voice/ws` session to own the microphone cleanly (`WebChromeClient.onPermissionRequest` grants `RESOURCE_AUDIO_CAPTURE` -> native `RECORD_AUDIO` runtime permission in `MainActivity.kt`).

### 2.4 True Offline Continuity, Smart Incremental Sync & Outbox Replay
1. **`StreamAgentStateUpdates` Wire Format & EOF Wipe Prevention:**
   - Jetski `2.40.0` `kGe` runs with `useBinaryFormat: !1` (Connect-RPC `application/grpc-web+json`). `tda()` wipes React message state (`A = lg(b)`) if `StreamAgentStateUpdates` closes cleanly on EOF.
   - **Solution (`LocalStreamProxyServer.kt`):**
     - `Frame0DiskTee` tees Frame 0 bytes during live streams directly into `<cid>_agent_state.bin` (with `.ct`) on disk without holding multi-MB payloads in RAM.
     - Offline (`!isDesktopReachable` or connect failure), `tryServeOfflineAgentStateStream()` streams Frame 0 as HTTP `200` `Transfer-Encoding: chunked` and holds the socket open (`soTimeout = 400ms` loop checking client close OR `connectionEpoch` increment). When the laptop reconnects, `connectionEpoch` bumps, ending the offline stream cleanly so React's `tda()` immediately reconnects live and catches up any intermediate PC steps.
2. **Smart Top-30 + Pending Queue Incremental Sync (`SmartOfflineCacheSync.kt`):**
   - Runs as a coalesced non-cancelling background loop (`MainActivity.scheduleNonCancellingSmartSync`), syncing `pendingSyncIds` **first** followed by the Top 30 most recent chats from `desktop_summaries_b0.stream.bin` / `GetAllCascadeTrajectories`.
   - `ConversationCacheStore.isChatCacheUpToDate(...)` checks on-disk `<cid>_agent_state.bin` presence, non-`RUNNING` status, `lastModifiedTime`, and `stepCount` against `cache_index.json` so idle unchanged chats are skipped completely.
   - Chats with `<= 300` steps store complete history; mega-threads (`> 300` steps) request bounded `-50` recent steps with `{0, 0}` generator/executor metadata bounds to cut size cleanly while pruning unpinned excess over `500 MB`.
3. **Chromium HTTP/1.1 6-Socket Limit & Zero-Loop Streaming (`LocalStreamProxyServer.kt` + `RemoteHubProxyHandler.kt`):**
   - **Critical Invariant:** Chromium allows at most **6 concurrent HTTP/1.1 connections** per origin (`127.0.0.1:<port>`). Routing 7+ long-lived streams through `LocalStreamProxyServer` starves `StreamAgentStateUpdates`, trapping every chat on a black `"Loading..."` screen.
   - **Rule:** Route ONLY **`StreamAgentStateUpdates`**, **`JetboxSubscribeToSummaries`**, **`ProjectUpdatesStream`**, **`StartNarration`**, and **`StreamAudioTranscription`** (max ~3 concurrent open sockets) through `LocalStreamProxyServer` (`SnapshotDiskTee` captures up to `4 MB` initial bursts). Keep `SubscribeToPlugins` (`~725 KB`) & `SubscribeToMcpServerStates` (`~392 KB`) on `RemoteHubProxyHandler` backed by `sessionMetadataCache` (`120s` per-`connectionEpoch` in-memory TTL alongside `GetSlashCommands`, `GetMendelFlags`, `GetAllRules`, `GetAllWorkflows`, `GetCustomizationStates`, etc.) — achieving **0-socket starvation + ~94% wire traffic reduction**.
   - **Offline Snapshot Replay:** `tryServeOfflineSnapshotStream` and `tryServeOfflineAgentStateStream` share `holdOfflineStreamUntilReconnect()` so offline streams never emit premature EOF.
   - **Smart Sync Running Cooldown:** `SmartOfflineCacheSync` enforces a `45s` `RUNNING_CHAT_SYNC_COOLDOWN_MS` on already-cached `RUNNING` chats (`syncPendingAndTopRecent`) while keeping `planDirtyTargets()` pure for unit tests.
4. **60 FPS WebView UI, Header, Composer Bar & Outbox Guards (`JetskiBundleLoader.kt` + `JetskiWebViewHost.kt`):**
   - **MutationObserver Typing & Debounce Guard (`uiObs`, `3412`):** Ignores DOM mutations inside `[contenteditable="true"]`, `textarea`, and `input`, debounces general mutations (`95ms`), and reserves rAF immediate sync for drawer gestures.
   - **Offline Bridge Snapshot Cache (`4159+`):** `__agyRefreshOfflineUiState()` caches Kotlin bridge calls (`isDesktopOfflineMode`, `getCachedConversationIdsJson`, `getPendingSyncIdsJson`, `getOfflineOutboxJson`) for `2.5s` (invalidated via `__agyInvalidateOfflineSnapshot()` on offline actions, reconnect, or drawer open) and skips `[data-sidebar-row-id]` iteration when the drawer is closed.
   - **Reflow & GPU Blur Guards:** Breadcrumb auto-fit skips layout reads when `nav.dataset.agyFitSig === (ol.textContent + '|' + nav.clientWidth)`. `#agy-sidebar-scrim` applies `backdrop-filter: blur(...)` only on `.agy-sidebar-open` / `.agy-sidebar-dragging` (`none` when closed).
   - **Header & Context Bar:** `Go Back`, `Go Forward`, `Toggle Overview Panel`, and header `More actions` (`[data-main-content-header="true"] button[aria-label="More actions"]`) are CSS-hidden (`width: 0`); `Toggle Side Panel` (`[ | ]`) stays active; `#agy-offline-topbar-dot` shows a subtle `7px` glowing off-white dot when offline; `This Device / Folder / branch` stays single-line via `:has(> button:first-child):has(> div.contents)`.
   - **Folder Collapse Persistence:** `sanitizeAppStorageJson` & `sanitizeNativeStorageItems` clean only `antigravity-multi-conversation-layout*` and preserve `sidebar_collapsed_sections` & `sidebar_collapsed_section_headers`.
   - **Virtualizer & PRoot Guards:** Never apply `position: relative !important` to `[data-sidebar-row-id]`; `window.__agyMaybePromptGitLogin` skips PRoot prompts when `isDesktopHubMode()` is true.

### 2.5 Android Runtime & Dalvik Constraints
- **DEX Register Verifier Limit (`JetskiWebViewHost.kt`):** Large Compose lambdas holding dozens of remembered states/callbacks can exceed ART/DEX's 255-register verifier limit (`VerifyError` / install-time dex optimization failure). `JetskiWebViewContent` is intentionally split out of `JetskiWebViewHost` (floating Compose offline pill was removed in favor of `#agy-offline-topbar-dot`) — keep new composables modular.
- **Biometrics & Keepalive:** `AppNavigation.kt` manages Host Settings & optional biometric app lock; `BackendKeepAliveService.kt` maintains foreground process stability while bridging.
- **Bridge-Only Invariant (2026-12-19):** The on-device PRoot engine (right-hand "FALLBACK" box in the topology diagram above) is **removed**. Do not re-add `BackendProvisioningManager`, `LocalBackendLifecycleManager`, `STANDALONE_IN_APP_BACKEND`, `rootfs.tar.gz` or PRoot/QEMU `jniLibs`. Startup mode is always `ORIGINAL_DESKTOP_HUB`; when the laptop is off the app runs from the offline cache + outbox (Section 2.4). Leftover `files/rootfs` on old installs is deleted once by `MainActivity.cleanupLegacyOnDeviceEngineFiles()` (no symlink following — rootfs links can point into `/storage/emulated/0`).
