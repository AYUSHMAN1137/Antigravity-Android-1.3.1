#!/usr/bin/env python3
"""
Antigravity 2.0 — Laptop Companion Bridge
=========================================
Runs on your Windows/Linux/macOS laptop and bridges your Android Antigravity 2.0 app
to your currently running desktop Antigravity Language Server Hub.

Why this exists:
- Desktop Antigravity binds to 127.0.0.1:<random_port> with a random CSRF token per restart.
- This bridge auto-discovers the live Hub on your laptop, validates a static pairing token
  stored on your phone, injects the live Hub CSRF token, and streams Connect-RPC / gRPC-Web
  requests (including StreamAgentStateUpdates) over Tailscale, Wi-Fi LAN, or ADB reverse.
"""

from __future__ import annotations

import argparse
import http.client
import json
import os
import re
import secrets
import shutil
import socket
import ssl
import struct
import subprocess
import sys
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Any

DEFAULT_LISTEN_PORT = 58999
CONFIG_PATH = Path(__file__).resolve().parent / "bridge_config.json"

HOP_BY_HOP_HEADERS = {
    "connection",
    "keep-alive",
    "proxy-authenticate",
    "proxy-authorization",
    "te",
    "trailers",
    "transfer-encoding",
    "upgrade",
    "host",
    "content-length",
}


class HubTarget:
    def __init__(
        self,
        port: int,
        csrf_token: str,
        use_tls: bool,
        pid: int = 0,
        exe_path: str | None = None,
        user_name: str | None = None,
        user_email: str | None = None,
        server_version: str | None = None,
    ) -> None:
        self.port = port
        self.csrf_token = csrf_token
        self.use_tls = use_tls
        self.pid = pid
        self.exe_path = exe_path
        self.user_name = user_name
        self.user_email = user_email
        self.server_version = server_version
        self.discovered_at = time.time()


def load_or_create_config(config_path: Path = CONFIG_PATH) -> dict[str, Any]:
    if config_path.exists():
        try:
            data = json.loads(config_path.read_text(encoding="utf-8"))
            if isinstance(data, dict) and data.get("pairing_token"):
                data.setdefault("listen_port", DEFAULT_LISTEN_PORT)
                return data
        except Exception:
            pass
    data = {
        "listen_port": DEFAULT_LISTEN_PORT,
        "pairing_token": f"ag2-{secrets.token_urlsafe(18)}",
    }
    config_path.write_text(json.dumps(data, indent=2) + "\n", encoding="utf-8")
    return data


def _probe_hub_mode(port: int, csrf_token: str, use_tls: bool, timeout: float = 1.0) -> HubTarget | None:
    """Probes 127.0.0.1:<port> with GetUserStatus using an explicit protocol."""
    conn = None
    try:
        if use_tls:
            ctx = ssl._create_unverified_context()
            conn = http.client.HTTPSConnection("127.0.0.1", port, timeout=timeout, context=ctx)
        else:
            conn = http.client.HTTPConnection("127.0.0.1", port, timeout=timeout)
        headers = {
            "Content-Type": "application/json; charset=utf-8",
            "Connect-Protocol-Version": "1",
            "x-codeium-csrf-token": csrf_token,
        }
        conn.request("POST", "/exa.language_server_pb.LanguageServerService/GetUserStatus", b"{}", headers)
        resp = conn.getresponse()
        raw = resp.read()
        if resp.status == 200:
            parsed = {}
            try:
                parsed = json.loads(raw.decode("utf-8", errors="replace"))
            except Exception:
                pass
            user_status = parsed.get("userStatus") or {}
            return HubTarget(
                port=port,
                csrf_token=csrf_token,
                use_tls=use_tls,
                user_name=user_status.get("name"),
                user_email=user_status.get("email"),
                server_version=parsed.get("version"),
            )
    except Exception:
        pass
    finally:
        if conn is not None:
            try:
                conn.close()
            except Exception:
                pass
    return None


def _probe_hub(port: int, csrf_token: str, prefer_tls: bool | None = None) -> HubTarget | None:
    """Probes 127.0.0.1:<port> with GetUserStatus over HTTPS/HTTP cleanly."""
    modes = (prefer_tls,) if prefer_tls is not None else (False, True)
    for use_tls in modes:
        res = _probe_hub_mode(port, csrf_token, use_tls, timeout=1.0)
        if res is not None:
            return res
    return None


def _discover_windows_hubs() -> list[tuple[int, str, list[int], str | None]]:
    """Finds running language_server processes and their listening localhost ports on Windows."""
    ps_script = r"""
$procs = Get-CimInstance Win32_Process | Where-Object {
    $_.Name -like 'language_server*' -and $_.CommandLine -like '*csrf_token*'
}
$result = @()
foreach ($p in $procs) {
    $ports = @(Get-NetTCPConnection -OwningProcess $p.ProcessId -State Listen -ErrorAction SilentlyContinue |
        Where-Object { $_.LocalAddress -eq '127.0.0.1' -or $_.LocalAddress -eq '::1' } |
        Select-Object -ExpandProperty LocalPort -Unique)
    $result += [PSCustomObject]@{
        pid = [int]$p.ProcessId
        exe = [string]$p.ExecutablePath
        cmd = [string]$p.CommandLine
        ports = $ports
    }
}
$result | ConvertTo-Json -Depth 4 -Compress
"""
    try:
        proc = subprocess.run(
            ["powershell", "-NoProfile", "-Command", ps_script],
            capture_output=True,
            text=True,
            timeout=10,
        )
        out = proc.stdout.strip()
        if not out:
            return []
        items = json.loads(out)
        if isinstance(items, dict):
            items = [items]
        candidates: list[tuple[int, str, list[int], str | None]] = []
        for item in items:
            cmd = item.get("cmd") or ""
            pid = int(item.get("pid") or 0)
            exe = item.get("exe") or None
            ports = [int(p) for p in (item.get("ports") or []) if isinstance(p, int) or str(p).isdigit()]
            m = re.search(r"--csrf_token(?:=|\s+)([^\s\"']+)", cmd)
            if m and ports:
                candidates.append((pid, m.group(1), ports, exe))
        return candidates
    except Exception:
        return []


def _discover_posix_hubs() -> list[tuple[int, str, list[int], str | None]]:
    """Finds running language_server processes on Linux/macOS."""
    try:
        proc = subprocess.run(["ps", "-eo", "pid,args"], capture_output=True, text=True, timeout=5)
        candidates: list[tuple[int, str, list[int], str | None]] = []
        for line in proc.stdout.splitlines():
            if "language_server" not in line or "--csrf_token" not in line:
                continue
            parts = line.strip().split(None, 1)
            if len(parts) < 2:
                continue
            pid = int(parts[0])
            cmd = parts[1]
            exe = cmd.split()[0] if cmd else None
            m = re.search(r"--csrf_token(?:=|\s+)([^\s\"']+)", cmd)
            if not m:
                continue
            csrf = m.group(1)
            ports: list[int] = []
            if shutil.which("ss"):
                ss_out = subprocess.run(["ss", "-tlnp"], capture_output=True, text=True, timeout=5).stdout
                for sline in ss_out.splitlines():
                    if f"pid={pid}," in sline:
                        pm = re.search(r":(\d+)\s", sline)
                        if pm:
                            ports.append(int(pm.group(1)))
            if ports:
                candidates.append((pid, csrf, ports, exe))
        return candidates
    except Exception:
        return []


def _query_windows_exe_path(pid: int) -> str | None:
    """Resolves executable path for a PID on Windows via Win32 API without PowerShell/CIM."""
    if os.name != "nt" or pid <= 0:
        return None
    try:
        import ctypes
        PROCESS_QUERY_LIMITED_INFORMATION = 0x1000
        kernel32 = ctypes.windll.kernel32
        handle = kernel32.OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, False, int(pid))
        if not handle:
            return None
        try:
            buf_len = ctypes.c_ulong(1024)
            buf = ctypes.create_unicode_buffer(buf_len.value)
            if kernel32.QueryFullProcessImageNameW(handle, 0, buf, ctypes.byref(buf_len)):
                path = buf.value
                return path if path and os.path.isfile(path) else None
        finally:
            kernel32.CloseHandle(handle)
    except Exception:
        pass
    return None


def _get_alive_language_servers() -> dict[int, str | None]:
    """Returns a map of {pid: exe_path} for currently running language_server processes."""
    alive: dict[int, str | None] = {}
    if os.name == "nt":
        # Fast CSV tasklist (~40ms) + direct Win32 path lookup (<1ms) avoids slow PowerShell WMI calls.
        try:
            import csv
            proc = subprocess.run(
                ["tasklist", "/FI", "IMAGENAME eq language_server*", "/FO", "CSV", "/NH"],
                capture_output=True,
                text=True,
                timeout=3,
            )
            for row in csv.reader(proc.stdout.splitlines()):
                if len(row) >= 2 and "language_server" in row[0].lower() and row[1].strip().isdigit():
                    pid = int(row[1].strip())
                    alive[pid] = _query_windows_exe_path(pid)
        except Exception:
            pass
        return alive
    try:
        proc = subprocess.run(["ps", "-eo", "pid,comm"], capture_output=True, text=True, timeout=4)
        for line in proc.stdout.splitlines():
            if "language_server" in line:
                parts = line.strip().split(None, 1)
                if parts and parts[0].isdigit():
                    pid = int(parts[0])
                    link = f"/proc/{pid}/exe"
                    alive[pid] = os.path.realpath(link) if os.path.exists(link) else None
    except Exception:
        pass
    return alive


def _discover_hub_json_files(
    alive_servers: dict[int, str | None]
) -> list[tuple[int, str, list[tuple[int, bool | None]], str | None]]:
    """Discovers live Antigravity Hub metadata from ~/.gemini/antigravity/daemon/hub_*.json."""
    gemini_dir = Path.home() / ".gemini"
    search_roots = [
        gemini_dir / "antigravity" / "daemon",
        gemini_dir / "antigravity",
        gemini_dir,
    ]
    seen_files: set[Path] = set()
    hub_files: list[Path] = []
    for root in search_roots:
        if not root.is_dir():
            continue
        for p in root.glob("hub_*.json"):
            if p not in seen_files:
                seen_files.add(p)
                hub_files.append(p)
    found: list[tuple[int, str, list[tuple[int, bool | None]], str | None]] = []
    candidates = sorted(hub_files, key=lambda p: p.stat().st_mtime, reverse=True)
    for hub_file in candidates:
        try:
            data = json.loads(hub_file.read_text(encoding="utf-8"))
            pid = int(data.get("pid") or 0)
            if alive_servers and pid not in alive_servers:
                continue
            csrf = str(data.get("csrfToken") or "").strip()
            ports: list[tuple[int, bool | None]] = []
            http_port = data.get("httpPort")
            https_port = data.get("httpsPort")
            if isinstance(http_port, int) and http_port > 0:
                ports.append((int(http_port), False))
            if isinstance(https_port, int) and https_port > 0:
                ports.append((int(https_port), True))
            if csrf and ports:
                exe_path = alive_servers.get(pid) or _query_windows_exe_path(pid)
                found.append((pid, csrf, ports, exe_path))
                if len(found) >= 3:
                    break
        except Exception:
            continue
    return found


def _probe_candidates(
    candidates: list[tuple[int, str, list[tuple[int, bool | None]], str | None]]
) -> HubTarget | None:
    best: HubTarget | None = None
    seen_pairs: set[tuple[int, str, bool | None]] = set()
    for pid, csrf, ports, exe in candidates:
        for port, prefer_tls in ports:
            key = (port, csrf, prefer_tls)
            if key in seen_pairs:
                continue
            seen_pairs.add(key)
            probed = _probe_hub(port, csrf, prefer_tls=prefer_tls)
            if probed is not None:
                probed.pid = pid
                probed.exe_path = exe
                if probed.user_name or probed.user_email:
                    return probed
                if best is None:
                    best = probed
    return best


def discover_active_hub(manual_port: int | None = None, manual_csrf: str | None = None) -> HubTarget | None:
    if manual_port and manual_csrf:
        target = _probe_hub(manual_port, manual_csrf)
        if target:
            return target
        return HubTarget(port=manual_port, csrf_token=manual_csrf, use_tls=False)

    alive_servers = _get_alive_language_servers()
    json_candidates = _discover_hub_json_files(alive_servers)
    found = _probe_candidates(json_candidates)
    if found is not None and (found.user_name or found.user_email):
        return found

    # Only fall back to slower process command-line inspection if hub_*.json did not find a signed-in Hub
    fallback_raw = _discover_windows_hubs() if os.name == "nt" else _discover_posix_hubs()
    fallback_candidates: list[tuple[int, str, list[tuple[int, bool | None]], str | None]] = [
        (pid, csrf, [(p, None) for p in ports], exe or _query_windows_exe_path(pid))
        for pid, csrf, ports, exe in fallback_raw
    ]
    fallback_found = _probe_candidates(fallback_candidates)
    return fallback_found or found


def extract_embedded_jetski_zip(exe_path: str | None) -> bytes | None:
    """Extracts the embedded Jetski Web ZIP archive from the desktop language_server binary."""
    if not exe_path or not os.path.isfile(exe_path):
        return None
    try:
        import io
        import zipfile
        with open(exe_path, "rb") as f:
            data = f.read()
        pos = 0
        while True:
            pos = data.find(b"\x50\x4b\x05\x06", pos)
            if pos < 0:
                break
            if pos + 22 <= len(data):
                _, _, _, _, cd_size, cd_offset, comment_len = struct.unpack_from("<HHHHIIH", data, pos + 4)
                zip_start = (pos - cd_size) - cd_offset
                zip_end = pos + 22 + comment_len
                if 0 <= zip_start < pos and zip_end <= len(data) and data[zip_start:zip_start + 4] == b"\x50\x4b\x03\x04":
                    blob = data[zip_start:zip_end]
                    try:
                        with zipfile.ZipFile(io.BytesIO(blob)) as zf:
                            names = set(zf.namelist())
                            if "index.html" in names and "main.js" in names:
                                return blob
                    except Exception:
                        pass
            pos += 4
        return None
    except Exception:
        return None


def get_local_ips() -> dict[str, list[str]]:
    tailscale_ips: list[str] = []
    lan_ips: list[str] = []
    # Check Tailscale CLI if present
    ts_bin = shutil.which("tailscale") or (
        r"C:\Program Files\Tailscale\tailscale.exe" if os.name == "nt" and os.path.exists(r"C:\Program Files\Tailscale\tailscale.exe") else None
    )
    if ts_bin:
        try:
            out = subprocess.run([ts_bin, "ip", "-4"], capture_output=True, text=True, timeout=3).stdout.strip()
            for line in out.splitlines():
                ip = line.strip()
                if ip and re.match(r"^\d+\.\d+\.\d+\.\d+$", ip):
                    tailscale_ips.append(ip)
        except Exception:
            pass
    try:
        hostname = socket.gethostname()
        for info in socket.getaddrinfo(hostname, None, socket.AF_INET):
            ip = info[4][0]
            if ip.startswith("127.") or ip.startswith("169.254."):
                continue
            if ip.startswith("100.") and ip not in tailscale_ips:
                tailscale_ips.append(ip)
            elif ip not in tailscale_ips and ip not in lan_ips:
                lan_ips.append(ip)
    except Exception:
        pass
    return {"tailscale": tailscale_ips, "lan": lan_ips}


class BridgeState:
    def __init__(
        self,
        pairing_token: str,
        manual_port: int | None = None,
        manual_csrf: str | None = None,
    ) -> None:
        self.pairing_token = pairing_token
        self.manual_port = manual_port
        self.manual_csrf = manual_csrf
        self._lock = threading.Lock()
        self._refresh_lock = threading.Lock()
        self._target: HubTarget | None = None
        self._cached_bundle_exe: str | None = None
        self._cached_bundle_zip: bytes | None = None

    def get_jetski_bundle_zip(self) -> bytes | None:
        target = self.get_target() or self.get_target(force_refresh=True)
        exe_path = target.exe_path if target else None
        if not exe_path:
            return None
        with self._lock:
            if self._cached_bundle_zip is not None and self._cached_bundle_exe == exe_path:
                return self._cached_bundle_zip
        blob = extract_embedded_jetski_zip(exe_path)
        if blob is not None:
            with self._lock:
                self._cached_bundle_exe = exe_path
                self._cached_bundle_zip = blob
        return blob

    def get_target(self, force_refresh: bool = False) -> HubTarget | None:
        with self._lock:
            cached = self._target
        if not force_refresh and cached is not None and (time.time() - cached.discovered_at) < 60:
            return cached

        with self._refresh_lock:
            with self._lock:
                cached = self._target
            if not force_refresh and cached is not None and (time.time() - cached.discovered_at) < 60:
                return cached
            # Fast-path: check current Hub directly in ~2ms before spawning process discovery
            if cached is not None:
                probed = _probe_hub_mode(cached.port, cached.csrf_token, cached.use_tls, timeout=1.0)
                if probed is not None:
                    probed.pid = cached.pid
                    probed.exe_path = cached.exe_path or _query_windows_exe_path(cached.pid)
                    with self._lock:
                        self._target = probed
                    return probed
            discovered = discover_active_hub(self.manual_port, self.manual_csrf)
            with self._lock:
                self._target = discovered
            return discovered


class AntigravityBridgeHandler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    state: BridgeState  # injected on subclass

    def log_message(self, format: str, *args: Any) -> None:
        # Suppress noisy standard logs; print concise request errors only when needed
        pass

    def _is_authorized(self) -> bool:
        expected = self.state.pairing_token
        csrf = self.headers.get("x-codeium-csrf-token", "")
        auth = self.headers.get("Authorization", "")
        if secrets.compare_digest(csrf, expected):
            return True
        if auth.startswith("Bearer ") and secrets.compare_digest(auth[7:].strip(), expected):
            return True
        return False

    def _send_cors_headers(self) -> None:
        self.send_header("Access-Control-Allow-Origin", "*")
        self.send_header("Access-Control-Allow-Headers", "*")
        self.send_header("Access-Control-Allow-Methods", "GET, POST, OPTIONS")

    def _send_json(self, code: int, payload: dict[str, Any]) -> None:
        raw = json.dumps(payload).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(raw)))
        self._send_cors_headers()
        self.end_headers()
        self.wfile.write(raw)

    def do_OPTIONS(self) -> None:
        self.send_response(204)
        self.send_header("Content-Length", "0")
        self._send_cors_headers()
        self.end_headers()

    def do_GET(self) -> None:
        if self.path == "/bridge/health":
            self._send_json(200, {"ok": True, "service": "antigravity-2.0-laptop-bridge"})
            return

        if not self._is_authorized():
            self._send_json(401, {"error": "Invalid or missing pairing token"})
            return

        if self.path == "/bridge/jetski-bundle.zip":
            bundle = self.state.get_jetski_bundle_zip()
            if bundle is None:
                self._send_json(404, {"error": "Desktop Jetski bundle unavailable (is Antigravity running?)"})
                return
            self.send_response(200)
            self.send_header("Content-Type", "application/zip")
            self.send_header("Content-Length", str(len(bundle)))
            self._send_cors_headers()
            self.end_headers()
            self.wfile.write(bundle)
            self.wfile.flush()
            return

        if self.path == "/bridge/status":
            target = self.state.get_target(force_refresh=True)
            ips = get_local_ips()
            self._send_json(
                200,
                {
                    "ok": target is not None,
                    "hostName": socket.gethostname(),
                    "tailscaleIps": ips["tailscale"],
                    "lanIps": ips["lan"],
                    "hub": None
                    if target is None
                    else {
                        "port": target.port,
                        "pid": target.pid,
                        "useTls": target.use_tls,
                        "userName": target.user_name,
                        "userEmail": target.user_email,
                        "serverVersion": target.server_version,
                    },
                },
            )
            return

        if self.headers.get("Upgrade", "").lower() == "websocket":
            self._proxy_websocket()
            return

        self._proxy_request(b"")

    def do_POST(self) -> None:
        if not self._is_authorized():
            self._send_json(401, {"error": "Invalid or missing pairing token"})
            return

        content_len = int(self.headers.get("Content-Length", "0") or 0)
        body = self.rfile.read(content_len) if content_len > 0 else b""
        self._proxy_request(body)

    def _open_raw_upstream(self, target: HubTarget, timeout: float) -> socket.socket:
        sock = socket.create_connection(("127.0.0.1", target.port), timeout=timeout)
        if target.use_tls:
            ctx = ssl._create_unverified_context()
            return ctx.wrap_socket(sock, server_hostname="127.0.0.1")
        return sock

    def _proxy_websocket(self) -> None:
        target = self.state.get_target()
        if target is None:
            target = self.state.get_target(force_refresh=True)
        if target is None:
            self._send_json(503, {"error": "No running Antigravity Desktop Hub found on laptop."})
            return

        upstream: socket.socket | None = None
        try:
            upstream = self._open_raw_upstream(target, timeout=15.0)
            lines = [f"GET {self.path} HTTP/1.1", f"Host: 127.0.0.1:{target.port}"]
            for k, v in self.headers.items():
                kl = k.lower()
                if kl in ("host", "origin", "x-codeium-csrf-token"):
                    continue
                lines.append(f"{k}: {v}")
            lines.append(f"x-codeium-csrf-token: {target.csrf_token}")
            lines.append("")
            lines.append("")
            upstream.sendall("\r\n".join(lines).encode("latin-1"))

            # Read HTTP handshake response header block
            buf = bytearray()
            while b"\r\n\r\n" not in buf:
                chunk = upstream.recv(4096)
                if not chunk:
                    break
                buf.extend(chunk)
                if len(buf) > 65536:
                    break

            sep = buf.find(b"\r\n\r\n")
            if sep < 0:
                self._send_json(502, {"error": "Invalid WebSocket handshake from Desktop Hub"})
                return

            handshake_and_tail = bytes(buf)
            self.connection.sendall(handshake_and_tail)
            status_line = handshake_and_tail[:sep].split(b"\r\n", 1)[0].decode("latin-1", "ignore")
            print(f"[WS] {self.path} -> {status_line}", flush=True)

            if " 101 " not in status_line:
                self.close_connection = True
                return

            self.close_connection = True
            self.connection.settimeout(None)
            upstream.settimeout(None)

            def pipe(src: socket.socket, dst: socket.socket) -> None:
                try:
                    while True:
                        data = src.recv(16384)
                        if not data:
                            break
                        dst.sendall(data)
                except OSError:
                    pass
                finally:
                    try:
                        dst.shutdown(socket.SHUT_WR)
                    except OSError:
                        pass

            t1 = threading.Thread(target=pipe, args=(self.connection, upstream), daemon=True)
            t2 = threading.Thread(target=pipe, args=(upstream, self.connection), daemon=True)
            t1.start()
            t2.start()
            t1.join()
            t2.join()
        except OSError as exc:
            print(f"[WS error] {self.path} -> {exc}", flush=True)
            self.close_connection = True
        finally:
            if upstream is not None:
                try:
                    upstream.close()
                except OSError:
                    pass

    def _open_upstream(self, target: HubTarget, timeout: float) -> http.client.HTTPConnection:
        if target.use_tls:
            ctx = ssl._create_unverified_context()
            return http.client.HTTPSConnection("127.0.0.1", target.port, timeout=timeout, context=ctx)
        return http.client.HTTPConnection("127.0.0.1", target.port, timeout=timeout)

    def _proxy_request(self, body: bytes) -> None:
        target = self.state.get_target()
        if target is None:
            target = self.state.get_target(force_refresh=True)
        if target is None:
            self._send_json(
                503,
                {"error": "No running Antigravity Desktop Hub found on laptop. Open Antigravity on laptop first."},
            )
            return

        is_stream = "Stream" in self.path or "Subscribe" in self.path or "StartNarration" in self.path
        timeout = 300.0 if is_stream else 60.0

        for attempt in range(2):
            conn = None
            headers_sent = False
            try:
                conn = self._open_upstream(target, timeout)
                out_headers: dict[str, str] = {}
                for k, v in self.headers.items():
                    kl = k.lower()
                    if kl not in HOP_BY_HOP_HEADERS and kl != "x-codeium-csrf-token":
                        out_headers[k] = v
                out_headers["x-codeium-csrf-token"] = target.csrf_token
                if body or self.command == "POST":
                    out_headers["Content-Length"] = str(len(body))

                conn.request(self.command, self.path, body=body if body else None, headers=out_headers)
                resp = conn.getresponse()

                if resp.status in (401, 403) and attempt == 0:
                    conn.close()
                    target = self.state.get_target(force_refresh=True)
                    if target is None:
                        break
                    continue

                self.send_response(resp.status)
                resp_headers = {k.lower(): v for k, v in resp.getheaders()}
                use_chunked = is_stream or "content-length" not in resp_headers
                for k, v in resp.getheaders():
                    kl = k.lower()
                    if kl in HOP_BY_HOP_HEADERS or kl == "access-control-allow-origin":
                        continue
                    self.send_header(k, v)
                self._send_cors_headers()

                if use_chunked:
                    print(f"[RPC chunked start] {self.path} -> {resp.status}", flush=True)
                    self.send_header("Transfer-Encoding", "chunked")
                    self.end_headers()
                    headers_sent = True
                    total_bytes = 0
                    while True:
                        chunk = resp.read1(4096) if hasattr(resp, "read1") else resp.read(4096)
                        if not chunk:
                            break
                        total_bytes += len(chunk)
                        self.wfile.write(f"{len(chunk):X}\r\n".encode("ascii") + chunk + b"\r\n")
                        self.wfile.flush()
                    self.wfile.write(b"0\r\n\r\n")
                    self.wfile.flush()
                    print(f"[RPC chunked end] {self.path} -> {resp.status} ({total_bytes} B)", flush=True)
                else:
                    data = resp.read()
                    print(f"[RPC unary] {self.path} -> {resp.status} ({len(data)} B)", flush=True)
                    self.send_header("Content-Length", str(len(data)))
                    self.end_headers()
                    headers_sent = True
                    self.wfile.write(data)
                    self.wfile.flush()
                return
            except (ConnectionRefusedError, ConnectionResetError, BrokenPipeError, OSError):
                if headers_sent:
                    # Downstream client disconnected mid-response; close cleanly without retrying
                    self.close_connection = True
                    return
                if attempt == 0:
                    target = self.state.get_target(force_refresh=True)
                    if target is not None:
                        continue
                if not self.wfile.closed:
                    try:
                        self._send_json(502, {"error": "Upstream Antigravity Hub disconnected"})
                    except Exception:
                        pass
                return
            finally:
                if conn is not None:
                    try:
                        conn.close()
                    except Exception:
                        pass


def main() -> None:
    parser = argparse.ArgumentParser(description="Antigravity 2.0 Laptop Companion Bridge")
    parser.add_argument("--port", type=int, default=None, help="Bridge listen port (default: 58999)")
    parser.add_argument("--hub-port", type=int, default=None, help="Optional manual local Antigravity Hub port")
    parser.add_argument("--hub-csrf", type=str, default=None, help="Optional manual local Antigravity CSRF token")
    args = parser.parse_args()

    cfg = load_or_create_config()
    listen_port = args.port or int(cfg.get("listen_port", DEFAULT_LISTEN_PORT))
    pairing_token = str(cfg["pairing_token"])

    state = BridgeState(pairing_token=pairing_token, manual_port=args.hub_port, manual_csrf=args.hub_csrf)
    target = state.get_target(force_refresh=True)
    ips = get_local_ips()

    print("=" * 64)
    print("  Antigravity 2.0 — Laptop Companion Bridge")
    print("=" * 64)
    print(f"  Listen Port   : {listen_port}")
    print(f"  Pairing Token : {pairing_token}")
    if ips["tailscale"]:
        print(f"  Tailscale IP  : {', '.join(ips['tailscale'])}  (Best: works anywhere!)")
    else:
        print("  Tailscale IP  : Not detected (install Tailscale for 4G/5G access)")
    if ips["lan"]:
        print(f"  Wi-Fi/LAN IP  : {', '.join(ips['lan'])}")
    print(f"  ADB Loopback  : 127.0.0.1:{listen_port} (if using adb reverse)")
    print("-" * 64)
    if target:
        proto = "HTTPS" if target.use_tls else "HTTP"
        user = f"{target.user_name or 'Unknown'} ({target.user_email or '-'})"
        print(f"  Desktop Hub   : CONNECTED -> {proto} 127.0.0.1:{target.port} (PID {target.pid})")
        print(f"  Account       : {user}")
    else:
        print("  Desktop Hub   : WAITING (Start Antigravity on laptop; bridge auto-detects it)")
    print("=" * 64)
    print("  Keep this window open while using Antigravity 2.0 from your phone.")
    print("  Press Ctrl+C to stop.\n")

    class BoundServer(ThreadingHTTPServer):
        allow_reuse_address = os.name != "nt"

        def handle_error(self, request: Any, client_address: Any) -> None:
            exc_type = sys.exc_info()[0]
            if exc_type is not None and issubclass(
                exc_type, (ConnectionResetError, ConnectionAbortedError, BrokenPipeError, TimeoutError)
            ):
                return
            super().handle_error(request, client_address)

    class BoundHandler(AntigravityBridgeHandler):
        pass

    BoundHandler.state = state
    server = BoundServer(("0.0.0.0", listen_port), BoundHandler)
    server.daemon_threads = True
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        print("\nStopping Antigravity Laptop Companion Bridge...")
        server.shutdown()


if __name__ == "__main__":
    main()
