#!/usr/bin/env python3
"""SmartLB-AI demo backend: a stand-in "college server" for local testing. Standard library only.

Implements CONTRACTS.md §1 (GET /health, GET /metrics) plus simulation controls:

    POST /simulate/delay?ms=2000      add latency to normal page requests (not to /health or /metrics)
    POST /simulate/cpu?percent=95     pin reported CPU usage (omit percent to clear)
    POST /simulate/errors?rate=0.3    fail this fraction of page requests with HTTP 500
    POST /simulate/health?up=false    make /health return 503 (exercise the circuit breaker)
    POST /simulate/capacity?workers=4 serve pages with at most N concurrent workers, queueing the rest (0 = unlimited).
                                      Latency then grows non-linearly with load (a real queueing knee) while CPU stays
                                      moderate, like an I/O-bound server whose worker pool saturates
    POST /simulate/reset              clear all simulations
    GET  /simulate                    current simulation state

Autoscaling lifecycle hooks (CONTRACTS.md §8), called best-effort by the gateway:

    POST /lifecycle/pause             park the server (standby): /health and /metrics report "paused": true and
                                      idle resource usage; pages are still served if something calls it directly
    POST /lifecycle/resume            back to active duty

Any other path is a page of the sample college site (/, /about, /departments, /admissions, /contact), served
for every method (sleeps for the simulated delay). Each page shows which server answered, so you can watch the
SmartLB-AI proxy spread clicks across the pool. Unknown paths get a 404 page.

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

PAGES = {
    "/": ("Home", "Welcome to Sample College of Engineering. Explore our departments, admissions and campus life."),
    "/about": ("About", "Founded in 1998, Sample College offers undergraduate and postgraduate engineering programs."),
    "/departments": ("Departments", "Computer Science, Electronics, Mechanical, Civil and Electrical Engineering."),
    "/admissions": ("Admissions", "Applications for the 2027 batch are open. Entrance exam scores are required."),
    "/contact": ("Contact", "Sample College, 1 Campus Road. Email: office@sample-clg.local"),
}
COLORS = ["#2563eb", "#16a34a", "#dc2626", "#9333ea", "#ea580c", "#0891b2"]


def render_page(server_name: str, path: str):
    """Returns (status, html) for a college page; the banner names the server that served it."""
    key = path.rstrip("/") or "/"
    if key.endswith(".html"):
        key = key[:-5] if key != "/index.html" else "/"
    title, text = PAGES.get(key, ("Not found", f"No page at {path}"))
    color = COLORS[sum(map(ord, server_name)) % len(COLORS)]
    nav = " | ".join(f'<a href="{p}">{t}</a>' for p, (t, _) in PAGES.items())
    html = f"""<!DOCTYPE html>
<html><head><meta charset="utf-8"><title>{title} - Sample College</title></head>
<body style="font-family:sans-serif;margin:0">
<div style="background:{color};color:#fff;padding:8px 16px">Served by <b>{server_name}</b></div>
<div style="padding:16px"><nav>{nav}</nav><h1>{title}</h1><p>{text}</p></div>
</body></html>"""
    return (200 if key in PAGES else 404), html


class State:
    def __init__(self, name: str, base_cpu: float, base_latency_ms: float):
        self.name = name
        self.base_cpu = base_cpu
        self.base_latency_ms = base_latency_ms
        self.lock = threading.Lock()
        self.active = 0
        self.samples = deque()  # (finished_at, latency_ms, is_error)
        self.paused = False
        self.paused_at = None
        self.lifecycle_events = 0
        self.busy = 0  # requests holding a worker (<= workers when capacity is limited)
        self.reset()

    def reset(self):
        self.delay_ms = 0
        self.cpu_override = None
        self.error_rate = 0.0
        self.healthy = True
        self.set_workers(0)

    def set_workers(self, workers: int):
        self.workers = max(0, workers)
        self.slots = threading.BoundedSemaphore(self.workers) if self.workers else None

    def set_paused(self, paused: bool):
        with self.lock:
            if paused != self.paused:
                self.lifecycle_events += 1
            self.paused = paused
            self.paused_at = datetime.now(timezone.utc).isoformat().replace("+00:00", "Z") if paused else None

    def snapshot(self):
        return {"server": self.name, "delay_ms": self.delay_ms, "cpu_override": self.cpu_override,
                "error_rate": self.error_rate, "healthy": self.healthy, "workers": self.workers,
                "paused": self.paused}

    def lifecycle(self):
        return {"server": self.name, "paused": self.paused, "paused_at": self.paused_at,
                "lifecycle_events": self.lifecycle_events}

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
            busy = self.busy
            paused = self.paused
        if paused:  # standby: resources released, nothing in flight
            return {
                "cpu_usage": round(max(1.0, self.base_cpu * 0.2 + random.uniform(-1, 1)), 1),
                "memory_usage": round(20.0 + random.uniform(-2, 2), 1),
                "response_time_ms": round(self.base_latency_ms, 1),
                "active_requests": active,
                "error_rate": 0.0,
                "paused": True,
                "timestamp": datetime.now(timezone.utc).isoformat().replace("+00:00", "Z"),
            }
        if recent:
            latency = sum(s[1] for s in recent) / len(recent)
            observed_errors = sum(1 for s in recent if s[2]) / len(recent)
        else:  # no traffic yet: report what a request would cost right now
            latency = self.base_latency_ms + self.delay_ms + random.uniform(-5, 5)
            observed_errors = self.error_rate
        if self.cpu_override is not None:
            cpu = self.cpu_override
        elif self.workers:  # I/O-bound worker pool: CPU tracks busy workers, queued requests cost none
            cpu = min(100.0, self.base_cpu + random.uniform(-4, 4) + 30.0 * busy / self.workers)
        else:
            cpu = min(100.0, self.base_cpu + random.uniform(-4, 4) + 2.0 * active)
        return {
            "cpu_usage": round(cpu, 1),
            "memory_usage": round(40.0 + random.uniform(-3, 3) + 0.5 * active, 1),
            "response_time_ms": round(max(latency, 0.0), 1),
            "active_requests": active,
            "error_rate": round(max(observed_errors, self.error_rate if not recent else 0.0), 4),
            "paused": False,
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
                status = ("PAUSED" if state.paused else "UP") if state.healthy else "DOWN"
                return self._send(200 if state.healthy else 503,
                                  {"status": status, "server": state.name, "paused": state.paused})
            if path == "/lifecycle":
                return self._send(200, state.lifecycle())
            if path == "/metrics":
                return self._send(200, state.metrics())
            if path == "/simulate":
                return self._send(200, state.snapshot())
            self._serve_page(path)

        def do_POST(self):
            url = urlparse(self.path)
            if url.path in ("/lifecycle/pause", "/lifecycle/resume"):
                self._drain_body()
                state.set_paused(url.path.endswith("/pause"))
                print(f"{state.name} {'paused (standby)' if state.paused else 'resumed'} by the gateway", flush=True)
                return self._send(200, state.lifecycle())
            if not url.path.startswith("/simulate/"):
                self._drain_body()
                return self._serve_page(url.path)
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
                elif url.path == "/simulate/capacity":
                    state.set_workers(int(q.get("workers", "0")))
                elif url.path == "/simulate/reset":
                    state.reset()
                else:
                    return self._send(404, {"error": "unknown simulation"})
            except ValueError as e:
                return self._send(400, {"error": str(e)})
            self._send(200, state.snapshot())

        def _drain_body(self):
            length = int(self.headers.get("Content-Length") or 0)
            if length:
                self.rfile.read(length)

        def do_PUT(self):
            self._drain_body()
            self._serve_page(urlparse(self.path).path)

        do_PATCH = do_PUT
        do_DELETE = do_PUT

        def _serve_page(self, path: str):
            with state.lock:
                state.active += 1
            start = time.time()
            is_error = True  # if anything below raises, the request counts as failed
            slots = state.slots
            if slots:
                slots.acquire()  # queue for a worker: waiting time is part of the latency
                with state.lock:
                    state.busy += 1
            try:
                if state.delay_ms:
                    time.sleep(state.delay_ms / 1000.0)
                time.sleep(state.base_latency_ms / 1000.0)
                is_error = random.random() < state.error_rate
                if is_error:
                    self._send(500, {"error": "simulated failure", "server": state.name})
                else:
                    status, html = render_page(state.name, path)
                    self._send(status, html, "text/html; charset=utf-8")
            finally:
                with state.lock:
                    state.active -= 1
                    if slots:
                        state.busy -= 1
                if slots:
                    slots.release()
                state.record((time.time() - start) * 1000.0, is_error)

    return Handler


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--port", type=int, required=True)
    p.add_argument("--name", default=None)
    p.add_argument("--host", default="127.0.0.1")
    p.add_argument("--base-cpu", type=float, default=25.0)
    p.add_argument("--base-latency-ms", type=float, default=30.0)
    p.add_argument("--workers", type=int, default=0, help="concurrent page workers, 0 = unlimited (see /simulate/capacity)")
    a = p.parse_args()
    state = State(a.name or f"Server-{a.port}", a.base_cpu, a.base_latency_ms)
    state.set_workers(a.workers)
    httpd = ThreadingHTTPServer((a.host, a.port), make_handler(state))
    print(f"{state.name} listening on http://{a.host}:{a.port}", flush=True)
    try:
        httpd.serve_forever()
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
