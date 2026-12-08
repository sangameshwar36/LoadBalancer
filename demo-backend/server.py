#!/usr/bin/env python3
"""SmartLB-AI demo backend: a stand-in "college server" for local testing. Standard library only.

Implements CONTRACTS.md §1 (GET /health, GET /metrics) plus simulation controls:

    POST /simulate/delay?ms=2000      add latency to normal page requests (not to /health or /metrics)
    POST /simulate/cpu?percent=95     pin reported CPU usage (omit percent to clear)
    POST /simulate/errors?rate=0.3    fail this fraction of page requests with HTTP 500
    POST /simulate/health?up=false    make /health return 503 (exercise the circuit breaker)
    POST /simulate/reset              clear all simulations
    GET  /simulate                    current simulation state

Any other GET path is a "page" served by this server (sleeps for the simulated delay).

Usage:  python3 server.py --port 9001 --name Server-1
"""
import argparse
import json
import random
import threading
import time
from collections import deque
from datetime import datetime, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlparse

WINDOW_SECONDS = 30.0


class State:
    def __init__(self, name: str, base_cpu: float, base_latency_ms: float):
        self.name = name
        self.base_cpu = base_cpu
        self.base_latency_ms = base_latency_ms
        self.lock = threading.Lock()
        self.active = 0
        self.samples = deque()  # (finished_at, latency_ms, is_error)
        self.reset()

    def reset(self):
        self.delay_ms = 0
        self.cpu_override = None
        self.error_rate = 0.0
        self.healthy = True

    def snapshot(self):
        return {"server": self.name, "delay_ms": self.delay_ms, "cpu_override": self.cpu_override,
                "error_rate": self.error_rate, "healthy": self.healthy}

    def record(self, latency_ms: float, is_error: bool):
        with self.lock:
            self.samples.append((time.time(), latency_ms, is_error))
            self._trim()

    def _trim(self):
        cutoff = time.time() - WINDOW_SECONDS
        while self.samples and self.samples[0][0] < cutoff:
            self.samples.popleft()

    def metrics(self) -> dict:
        with self.lock:
            self._trim()
            recent = list(self.samples)
            active = self.active
        if recent:
            latency = sum(s[1] for s in recent) / len(recent)
            observed_errors = sum(1 for s in recent if s[2]) / len(recent)
        else:  # no traffic yet: report what a request would cost right now
            latency = self.base_latency_ms + self.delay_ms + random.uniform(-5, 5)
            observed_errors = self.error_rate
        cpu = self.cpu_override if self.cpu_override is not None else \
            min(100.0, self.base_cpu + random.uniform(-4, 4) + 2.0 * active)
        return {
            "cpu_usage": round(cpu, 1),
            "memory_usage": round(40.0 + random.uniform(-3, 3) + 0.5 * active, 1),
            "response_time_ms": round(max(latency, 0.0), 1),
            "active_requests": active,
            "error_rate": round(max(observed_errors, self.error_rate if not recent else 0.0), 4),
            "timestamp": datetime.now(timezone.utc).isoformat().replace("+00:00", "Z"),
        }


def make_handler(state: State):
    class Handler(BaseHTTPRequestHandler):
        server_version = "SmartLB-Demo/1.0"

        def log_message(self, fmt, *args):  # quiet
            pass

        def _send(self, status: int, body, content_type="application/json"):
            data = (json.dumps(body) if not isinstance(body, str) else body).encode()
            self.send_response(status)
            self.send_header("Content-Type", content_type)
            self.send_header("Content-Length", str(len(data)))
            self.send_header("X-Served-By", state.name)
            self.end_headers()
            self.wfile.write(data)

        def do_GET(self):
            path = urlparse(self.path).path
            if path == "/health":
                return self._send(200 if state.healthy else 503,
                                  {"status": "UP" if state.healthy else "DOWN", "server": state.name})
            if path == "/metrics":
                return self._send(200, state.metrics())
            if path == "/simulate":
                return self._send(200, state.snapshot())
            self._serve_page(path)

        def do_POST(self):
            url = urlparse(self.path)
            q = {k: v[-1] for k, v in parse_qs(url.query).items()}
            try:
                if url.path == "/simulate/delay":
                    state.delay_ms = max(0, int(q.get("ms", "0")))
                elif url.path == "/simulate/cpu":
                    state.cpu_override = None if "percent" not in q else max(0.0, min(100.0, float(q["percent"])))
                elif url.path == "/simulate/errors":
                    state.error_rate = max(0.0, min(1.0, float(q.get("rate", "0"))))
                elif url.path == "/simulate/health":
                    state.healthy = q.get("up", "true").lower() != "false"
                elif url.path == "/simulate/reset":
                    state.reset()
                else:
                    return self._send(404, {"error": "unknown simulation"})
            except ValueError as e:
                return self._send(400, {"error": str(e)})
            self._send(200, state.snapshot())

        def _serve_page(self, path: str):
            with state.lock:
                state.active += 1
            start = time.time()
            is_error = True  # if anything below raises, the request counts as failed
            try:
                if state.delay_ms:
                    time.sleep(state.delay_ms / 1000.0)
                time.sleep(state.base_latency_ms / 1000.0)
                is_error = random.random() < state.error_rate
                if is_error:
                    self._send(500, {"error": "simulated failure", "server": state.name})
                else:
                    self._send(200, f"<h1>{state.name}</h1><p>Served {path}</p>", "text/html")
            finally:
                with state.lock:
                    state.active -= 1
                state.record((time.time() - start) * 1000.0, is_error)

    return Handler


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--port", type=int, required=True)
    p.add_argument("--name", default=None)
    p.add_argument("--host", default="127.0.0.1")
    p.add_argument("--base-cpu", type=float, default=25.0)
    p.add_argument("--base-latency-ms", type=float, default=30.0)
    a = p.parse_args()
    state = State(a.name or f"Server-{a.port}", a.base_cpu, a.base_latency_ms)
    httpd = ThreadingHTTPServer((a.host, a.port), make_handler(state))
    print(f"{state.name} listening on http://{a.host}:{a.port}", flush=True)
    try:
        httpd.serve_forever()
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
