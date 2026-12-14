#!/usr/bin/env python3
"""
PC Pulse 2.5 (Superfinal Edition) — Self-Profiling & Latency Benchmark Runner.

Standalone (zero external dependencies) WebSocket + HTTP benchmark tool:
  - 200x WS ping -> pong (Java server RTT, min/p50/p95/p99/jitter)
  - 50x WS worker_ping -> worker_pong (Java -> Python pipe -> Java RTT)
  - 50x WS mouse_move (throughput Hz & send latency)
  - Captures server self_metrics (java_cpu_pct, java_ram_mb, worker_ram_mb, ws_payload_bytes)
  - Saves detailed results to benchmark_results.csv
"""

import argparse
import base64
import csv
import hashlib
import json
import math
import os
import socket
import struct
import sys
import time
import urllib.error
import urllib.request


class SimpleWSClient:
    """Minimal RFC 6455 WebSocket client using Python stdlib only."""

    GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"

    def __init__(self, host: str, port: int, path: str, timeout: float = 10.0):
        self.host = host
        self.port = port
        self.path = path
        self.timeout = timeout
        self.sock = None
        self._buf = bytearray()

    def connect(self):
        self.sock = socket.create_connection((self.host, self.port), timeout=self.timeout)
        self.sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        self.sock.settimeout(self.timeout)

        key = base64.b64encode(os.urandom(16)).decode("ascii")
        req = (
            f"GET {self.path} HTTP/1.1\r\n"
            f"Host: {self.host}:{self.port}\r\n"
            f"Upgrade: websocket\r\n"
            f"Connection: Upgrade\r\n"
            f"Sec-WebSocket-Key: {key}\r\n"
            f"Sec-WebSocket-Version: 13\r\n\r\n"
        )
        self.sock.sendall(req.encode("ascii"))

        resp = b""
        while b"\r\n\r\n" not in resp:
            chunk = self.sock.recv(4096)
            if not chunk:
                raise ConnectionError("Connection closed during WebSocket handshake")
            resp += chunk

        header_end = resp.index(b"\r\n\r\n") + 4
        headers_raw = resp[:header_end].decode("iso-8859-1")
        self._buf.extend(resp[header_end:])

        status_line = headers_raw.split("\r\n", 1)[0]
        if "101" not in status_line:
            raise ConnectionError(f"WebSocket handshake failed: {status_line}")

        expected = base64.b64encode(
            hashlib.sha1((key + self.GUID).encode("ascii")).digest()
        ).decode("ascii")
        if expected not in headers_raw:
            raise ConnectionError("Invalid Sec-WebSocket-Accept header")

    def _recv_exact(self, n: int) -> bytes:
        while len(self._buf) < n:
            chunk = self.sock.recv(max(4096, n - len(self._buf)))
            if not chunk:
                raise ConnectionError("WebSocket closed unexpectedly")
            self._buf.extend(chunk)
        data = bytes(self._buf[:n])
        del self._buf[:n]
        return data

    def send_text(self, text: str):
        payload = text.encode("utf-8")
        mask_key = os.urandom(4)
        header = bytearray([0x81])  # FIN + text frame
        length = len(payload)
        if length < 126:
            header.append(0x80 | length)
        elif length < 65536:
            header.append(0x80 | 126)
            header.extend(struct.pack("!H", length))
        else:
            header.append(0x80 | 127)
            header.extend(struct.pack("!Q", length))
        header.extend(mask_key)
        masked = bytes(b ^ mask_key[i & 3] for i, b in enumerate(payload))
        self.sock.sendall(bytes(header) + masked)

    def _send_pong(self, payload: bytes):
        mask_key = os.urandom(4)
        header = bytearray([0x8A, 0x80 | len(payload)])
        header.extend(mask_key)
        masked = bytes(b ^ mask_key[i & 3] for i, b in enumerate(payload))
        self.sock.sendall(bytes(header) + masked)

    def recv_text(self, timeout: float = 5.0) -> str:
        self.sock.settimeout(timeout)
        while True:
            b1, b2 = self._recv_exact(2)
            opcode = b1 & 0x0F
            masked = (b2 & 0x80) != 0
            length = b2 & 0x7F
            if length == 126:
                length = struct.unpack("!H", self._recv_exact(2))[0]
            elif length == 127:
                length = struct.unpack("!Q", self._recv_exact(8))[0]
            mask_key = self._recv_exact(4) if masked else None
            payload = self._recv_exact(length)
            if mask_key:
                payload = bytes(b ^ mask_key[i & 3] for i, b in enumerate(payload))

            if opcode == 0x8:  # Close
                raise ConnectionError("Server closed WebSocket connection")
            elif opcode == 0x9:  # Ping
                self._send_pong(payload[:125])
                continue
            elif opcode == 0xA:  # Pong
                continue
            elif opcode in (0x1, 0x0):
                return payload.decode("utf-8", errors="replace")

    def close(self):
        if self.sock:
            try:
                self.sock.sendall(b"\x88\x80\x00\x00\x00\x00")
            except Exception:
                pass
            try:
                self.sock.close()
            except Exception:
                pass
            self.sock = None


def http_json(url: str, data=None, timeout: float = 5.0):
    body = json.dumps(data).encode("utf-8") if data is not None else None
    headers = {"Content-Type": "application/json"} if body is not None else {}
    req = urllib.request.Request(url, data=body, headers=headers, method="POST" if body else "GET")
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        return json.loads(resp.read().decode("utf-8"))


def obtain_token(host: str, port: int, token: str, pin: str) -> str:
    if token:
        return token
    if not pin and host in ("127.0.0.1", "localhost", "::1"):
        try:
            st = http_json(f"http://{host}:{port}/local/status")
            pin = str(st.get("pin", ""))
            if pin:
                print(f"[Auth] Auto-fetched local PIN from /local/status: {pin}")
        except Exception as e:
            print(f"[Auth] Could not auto-fetch local PIN: {e}")

    if not pin:
        pin = input("Enter 6-digit PC Pulse PIN: ").strip()

    resp = http_json(f"http://{host}:{port}/auth/pair", data={"pin": pin})
    tok = resp.get("token")
    if not tok:
        raise RuntimeError(f"Pairing failed: {resp}")
    print("[Auth] Paired successfully.")
    return tok


def percentile(sorted_vals, p: float) -> float:
    if not sorted_vals:
        return 0.0
    k = (len(sorted_vals) - 1) * (p / 100.0)
    f = math.floor(k)
    c = math.ceil(k)
    if f == c:
        return sorted_vals[int(k)]
    return sorted_vals[f] * (c - k) + sorted_vals[c] * (k - f)


def compute_stats(samples):
    if not samples:
        return {"count": 0, "min": 0.0, "p50": 0.0, "p95": 0.0, "p99": 0.0, "max": 0.0, "mean": 0.0, "jitter": 0.0}
    s = sorted(samples)
    diffs = [abs(samples[i] - samples[i - 1]) for i in range(1, len(samples))]
    jitter = (sum(diffs) / len(diffs)) if diffs else 0.0
    return {
        "count": len(samples),
        "min": min(s),
        "p50": percentile(s, 50),
        "p95": percentile(s, 95),
        "p99": percentile(s, 99),
        "max": max(s),
        "mean": sum(s) / len(s),
        "jitter": jitter,
    }


def wait_for_reply(ws: SimpleWSClient, expected_type: str, expected_seq: int, self_metrics_holder: dict, timeout: float = 5.0):
    deadline = time.perf_counter() + timeout
    while True:
        rem = deadline - time.perf_counter()
        if rem <= 0:
            raise TimeoutError(f"Timed out waiting for {expected_type} seq={expected_seq}")
        raw = ws.recv_text(timeout=rem)
        try:
            msg = json.loads(raw)
        except Exception:
            continue
        if isinstance(msg, dict):
            if "self_metrics" in msg and isinstance(msg["self_metrics"], dict):
                self_metrics_holder.update(msg["self_metrics"])
            if msg.get("type") == expected_type and int(msg.get("seq", -1)) == expected_seq:
                return msg


def run_benchmark(args):
    token = obtain_token(args.host, args.port, args.token, args.pin)
    ws = SimpleWSClient(args.host, args.port, f"/ws?token={token}")
    print(f"[WS] Connecting to ws://{args.host}:{args.port}/ws ...")
    ws.connect()
    print("[WS] Connected! Starting benchmarks...\n")

    self_metrics = {}
    csv_rows = []

    try:
        # 1. WS ping -> pong (Java server latency)
        ping_rtts = []
        print(f"[1/4] Running {args.ping_iters}x WS ping -> pong ...")
        for seq in range(1, args.ping_iters + 1):
            t0 = time.perf_counter()
            t_client_ms = int(time.time() * 1000)
            ws.send_text(json.dumps({"action": "ping", "seq": seq, "t_client": t_client_ms}))
            wait_for_reply(ws, "pong", seq, self_metrics, timeout=3.0)
            rtt_ms = (time.perf_counter() - t0) * 1000.0
            ping_rtts.append(rtt_ms)
            csv_rows.append(("ws_ping", seq, f"{rtt_ms:.4f}"))

        # 2. worker_ping -> worker_pong (Java -> Python pipe -> Java latency)
        worker_rtts = []
        print(f"[2/4] Running {args.worker_ping_iters}x WS worker_ping -> worker_pong ...")
        for seq in range(1, args.worker_ping_iters + 1):
            t0 = time.perf_counter()
            t_client_ms = int(time.time() * 1000)
            ws.send_text(json.dumps({"action": "worker_ping", "seq": seq, "t_client": t_client_ms}))
            try:
                wait_for_reply(ws, "worker_pong", seq, self_metrics, timeout=3.0)
                rtt_ms = (time.perf_counter() - t0) * 1000.0
                worker_rtts.append(rtt_ms)
                csv_rows.append(("worker_ping", seq, f"{rtt_ms:.4f}"))
            except TimeoutError as e:
                print(f"  [!] {e} (is worker.exe running?)")
                break

        # 3. mouse_move burst (throughput & send latency, zero net cursor drift)
        mouse_latencies = []
        print(f"[3/4] Running {args.mouse_iters}x WS mouse_move burst ...")
        t_burst_start = time.perf_counter()
        for seq in range(1, args.mouse_iters + 1):
            dx = 1 if (seq % 2 == 1) else -1
            t0 = time.perf_counter()
            ws.send_text(json.dumps({"action": "mouse_move", "dx": dx, "dy": 0}))
            dt_ms = (time.perf_counter() - t0) * 1000.0
            mouse_latencies.append(dt_ms)
            csv_rows.append(("mouse_move_send", seq, f"{dt_ms:.4f}"))
        burst_elapsed = max(1e-6, time.perf_counter() - t_burst_start)
        mouse_hz = len(mouse_latencies) / burst_elapsed

        # 4. Ensure we have fresh self_metrics from telemetry stream
        print("[4/4] Capturing server self_metrics ...")
        if not self_metrics:
            deadline = time.perf_counter() + 3.0
            while time.perf_counter() < deadline:
                try:
                    raw = ws.recv_text(timeout=max(0.1, deadline - time.perf_counter()))
                    msg = json.loads(raw)
                    if isinstance(msg, dict) and isinstance(msg.get("self_metrics"), dict):
                        self_metrics.update(msg["self_metrics"])
                        break
                except Exception:
                    break
    finally:
        ws.close()

    ping_stats = compute_stats(ping_rtts)
    worker_stats = compute_stats(worker_rtts)
    mouse_stats = compute_stats(mouse_latencies)

    # Save CSV
    with open(args.output, "w", newline="", encoding="utf-8") as f:
        w = csv.writer(f)
        w.writerow(["benchmark", "seq", "latency_ms"])
        w.writerows(csv_rows)
        w.writerow([])
        w.writerow(["summary_metric", "count", "min_ms", "p50_ms", "p95_ms", "p99_ms", "max_ms", "mean_ms", "jitter_ms"])
        for name, st in [("ws_ping", ping_stats), ("worker_ping", worker_stats), ("mouse_move_send", mouse_stats)]:
            w.writerow([
                name, st["count"],
                f"{st['min']:.3f}", f"{st['p50']:.3f}", f"{st['p95']:.3f}",
                f"{st['p99']:.3f}", f"{st['max']:.3f}", f"{st['mean']:.3f}", f"{st['jitter']:.3f}",
            ])
        w.writerow([])
        w.writerow(["self_metric", "value"])
        w.writerow(["mouse_move_hz", f"{mouse_hz:.1f}"])
        for k in ("java_cpu_pct", "java_ram_mb", "worker_ram_mb", "ws_payload_bytes"):
            w.writerow([k, self_metrics.get(k, "N/A")])

    # Console summary
    print("\n" + "=" * 78)
    print(" PC PULSE 2.5 (SUPERFINAL EDITION) — BENCHMARK SUMMARY")
    print("=" * 78)
    hdr = f"{'Benchmark':<18} {'N':>4} {'Min':>8} {'p50':>8} {'p95':>8} {'p99':>8} {'Jitter':>8}"
    print(hdr)
    print("-" * 78)
    for label, st in [
        ("WS ping (Java)", ping_stats),
        ("worker_ping (IPC)", worker_stats),
        ("mouse_move (send)", mouse_stats),
    ]:
        print(
            f"{label:<18} {st['count']:>4} "
            f"{st['min']:>7.2f}ms {st['p50']:>7.2f}ms {st['p95']:>7.2f}ms "
            f"{st['p99']:>7.2f}ms {st['jitter']:>7.2f}ms"
        )
    print("-" * 78)
    print(f" mouse_move send rate : {mouse_hz:,.1f} Hz ({args.mouse_iters} events in {burst_elapsed*1000:.2f} ms)")
    print(f" Java CPU / RAM       : {self_metrics.get('java_cpu_pct', 'N/A')}% / {self_metrics.get('java_ram_mb', 'N/A')} MB")
    print(f" Worker RAM           : {self_metrics.get('worker_ram_mb', 'N/A')} MB")
    print(f" WS Telemetry Payload : {self_metrics.get('ws_payload_bytes', 'N/A')} bytes")
    print("=" * 78)
    print(f"[Done] Results saved to: {os.path.abspath(args.output)}")


def main():
    parser = argparse.ArgumentParser(description="PC Pulse 2.5 Benchmark Runner")
    parser.add_argument("--host", default="127.0.0.1", help="PC Pulse server host (default: 127.0.0.1)")
    parser.add_argument("--port", type=int, default=5000, help="PC Pulse server port (default: 5000)")
    parser.add_argument("--token", default="", help="Auth Bearer/WS token")
    parser.add_argument("--pin", default="", help="6-digit pairing PIN")
    parser.add_argument("--output", default="benchmark_results.csv", help="Output CSV path")
    parser.add_argument("--ping-iters", type=int, default=200, help="WS ping iterations (default: 200)")
    parser.add_argument("--worker-ping-iters", type=int, default=50, help="worker_ping iterations (default: 50)")
    parser.add_argument("--mouse-iters", type=int, default=50, help="mouse_move iterations (default: 50)")
    args = parser.parse_args()

    try:
        run_benchmark(args)
    except KeyboardInterrupt:
        print("\nInterrupted.")
        sys.exit(1)
    except Exception as e:
        print(f"[ERROR] {e}", file=sys.stderr)
        sys.exit(1)


if __name__ == "__main__":
    main()
