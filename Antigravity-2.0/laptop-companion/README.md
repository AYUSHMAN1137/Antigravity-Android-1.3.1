# Antigravity 2.0 — Laptop Companion Bridge

Lightweight zero-dependency Python reverse proxy that exposes your laptop's running Antigravity Hub (`language_server`) safely to your Android **Antigravity 2.0** app — including Connect-RPC streams, `/bridge/jetski-bundle.zip` bundle extraction, and bidirectional **Voice Mode** WebSocket tunneling (`/voice/ws`).

## Why It Exists
- Antigravity's desktop backend binds only to `127.0.0.1:<random_port>` with a random per-session `csrfToken`.
- `bridge.py` listens on `0.0.0.0:58999`, verifies your static **Pairing Token** (`bridge_config.json`), auto-discovers the active Antigravity Hub via `~/.gemini/antigravity/daemon/hub_*.json` + live process checks, and forwards HTTP RPCs, chunked streams, `/voice/*` endpoints, and `/voice/ws` WebSocket sessions.

## Usage
1. Open Antigravity on your laptop.
2. Run `start_bridge.bat` (or `python bridge.py`).
3. Enter the printed **Tailscale IP** (or **Wi-Fi IP**), port `58999`, and **Pairing Token** once in the Android app under **Setup -> Connect to Laptop Companion** or **Sidebar -> Host -> Laptop Companion & Mode**.
4. Keep TLS **OFF** when connecting directly to `bridge.py` on port `58999`.
5. **For 4G/5G Anywhere Access:** Install [Tailscale](https://tailscale.com/download) on laptop + phone, sign into both with the same account, and enter your laptop's `100.x.y.z` Tailscale IP once in **Host Settings -> Laptop Companion**.
