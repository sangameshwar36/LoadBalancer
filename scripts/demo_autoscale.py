#!/usr/bin/env python3
"""SmartLB-AI autoscaling demo: watch the AI scale the pool down, up, and pre-warm it for a sale.
Python 3 standard library only. Needs the stack plus the 5 demo servers:

    scripts/start-local.sh --with-demo-backends
    python3 scripts/demo_autoscale.py                       # ~4 min, all four phases
    python3 scripts/demo_autoscale.py --calm 60 --surge 45  # shorter phases

Setup (idempotent): signs in as admin@sample-clg.local (registering it if needed), makes sure the sample_clg
website (sample-clg.local) has Server-1..5 on :9001-9005, gives every demo server a small worker pool
(/simulate/capacity?workers=2 plus 50 ms of work per page, so one server saturates around 25 req/s and latency
climbs a real queueing knee while CPU stays moderate), wakes any paused server and turns autoscaling on
(min 2, max 5, 15 s cooldown).

Phases:
  1. calm   ~6 req/s   the saturation matrix sees idle capacity: servers are drained and paused one by one
  2. surge  ~60 req/s  latency and in-flight requests climb the knee: paused servers are woken
  3. cool   ~6 req/s   back to low load: the pool shrinks again
  4. sale   a "Seasonal Sale" starting in 3 minutes is scheduled (5 min pre-warm, 5 servers): every paused
            server is woken before the sale starts, with no extra traffic at all

Every 5 s it prints the active pool and the latest decision. On exit (Ctrl+C included) it resets the demo servers'
simulations and deletes the demo sale. The dashboard (http://localhost:5173) shows the same story live.
"""
import argparse
import http.client
import os
import random
import sys
import threading
import time
from datetime import datetime, timedelta, timezone
from urllib.parse import urlparse

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from demo_traffic import PAGES, api, color, simulate  # noqa: E402

SERVERS = 5


def sign_in(base, email, password):
    st, body = api(base, "POST", "/api/auth/login", {"email": email, "password": password})
    if st == 401:
        st, body = api(base, "POST", "/api/auth/register", {"name": "Sample College", "email": email,
                                                             "password": password})
    if st not in (200, 201):
        sys.exit(f"Could not sign in as {email}: HTTP {st} {body}")
    return body["accessToken"]


def setup(args):
    base = args.url.rstrip("/")
    token = sign_in(base, args.email, args.password)
    st, sites = api(base, "GET", "/api/websites", token=token)
    if st != 200:
        sys.exit(f"Cannot reach the gateway API at {base}: HTTP {st}. Start it with scripts/start-local.sh")
    site = next((s for s in sites if s["domainHost"] == args.host), None)
    if site is None:
        st, site = api(base, "POST", "/api/websites", {"name": "sample_clg", "domainHost": args.host}, token)
        if st != 201:
            sys.exit(f"Could not create {args.host}: HTTP {st} {site}")
    wid = site["id"]
    st, servers = api(base, "GET", f"/api/websites/{wid}/servers", token=token)
    have = {s["baseUrl"]: s for s in servers}
    for i in range(1, SERVERS + 1):
        url = f"http://{args.backend_host}:900{i}"
        if url not in have:
            st, body = api(base, "POST", f"/api/websites/{wid}/servers", {"serverName": f"Server-{i}", "baseUrl": url},
                           token)
            if st != 201:
                sys.exit(f"Could not attach Server-{i} ({url}): HTTP {st} {body}")
            print(f"  attached Server-{i} -> {url}")
    for i in range(1, SERVERS + 1):
        control = f"http://127.0.0.1:900{i}"
        try:
            simulate(control, "reset")
            simulate(control, f"capacity?workers={args.workers}")
            simulate(control, f"delay?ms={args.work_ms}")
        except OSError as e:
            sys.exit(f"Server-{i} is not answering on {control} ({e}). Run scripts/start-local.sh --with-demo-backends")
    st, servers = api(base, "GET", f"/api/websites/{wid}/servers", token=token)
    for s in servers:
        if s["status"] == "PAUSED":
            api(base, "POST", f"/api/websites/{wid}/servers/{s['id']}/wake", token=token)
    st, body = api(base, "PUT", f"/api/websites/{wid}", {"autoscalingEnabled": True, "minActiveServers": args.min,
                                                         "maxActiveServers": SERVERS, "cooldownSeconds": args.cooldown},
                   token)
    if st != 200:
        sys.exit(f"Could not enable autoscaling: HTTP {st} {body}")
    print(f"Autoscaling on for {args.host}: min {args.min}, max {SERVERS}, cooldown {args.cooldown} s; "
          f"each demo server has {args.workers} workers and {args.work_ms} ms of work per page.\n")
    return base, token, wid


class Load:
    """Paced page requests through the gateway at a changeable rate."""

    def __init__(self, gateway, host, threads=48):
        u = urlparse(gateway)
        self.addr = (u.hostname, u.port or 80)
        self.host = host
        self.rps = 0.0
        self.stop = threading.Event()
        self.lock = threading.Lock()
        self.next_at = time.monotonic()
        self.done = 0
        self.errors = 0
        self.threads = [threading.Thread(target=self._run, daemon=True) for _ in range(threads)]
        for t in self.threads:
            t.start()

    def _ticket(self):
        while not self.stop.is_set():
            with self.lock:
                rps = self.rps
                if rps > 0:
                    now = time.monotonic()
                    if self.next_at < now - 1.0:
                        self.next_at = now
                    wait = self.next_at - now
                    self.next_at += 1.0 / rps
                else:
                    wait = 0.2
            if rps <= 0:
                time.sleep(wait)
                continue
            if wait > 0:
                time.sleep(wait)
            return True
        return False

    def _run(self):
        while self._ticket():
            conn = http.client.HTTPConnection(*self.addr, timeout=20)
            try:
                conn.request("GET", random.choice(PAGES), headers={"Host": self.host})
                r = conn.getresponse()
                r.read()
                with self.lock:
                    self.done += 1
                    self.errors += r.status >= 500
            except OSError:
                with self.lock:
                    self.errors += 1
            finally:
                conn.close()


def report(base, token, wid, phase, elapsed, seen):
    st, a = api(base, "GET", f"/api/websites/{wid}/autoscaling", token=token)
    st2, site = api(base, "GET", f"/api/websites/{wid}", token=token)
    if st != 200 or st2 != 200:
        print(f"  [{elapsed:5.0f}s] gateway not answering (HTTP {st})")
        return
    pool = " ".join(
        color(s["serverName"][-1], "32") if s["status"] in ("HEALTHY", "DEGRADED")
        else color(s["serverName"][-1], "90") if s["status"] == "PAUSED"
        else color(s["serverName"][-1], "33") for s in site["servers"])
    d = a.get("lastDecision") or {}
    pct = lambda v: "  -  " if v is None else f"{v * 100:4.0f}%"  # noqa: E731
    line = (f"  [{elapsed:5.0f}s] {phase:<5} active {a['activeServers']}/{len(site['servers'])} [{pool}]  "
            f"sat {pct(d.get('currentSaturation'))} -> {pct(d.get('predictedSaturation'))}  "
            f"rps {d.get('currentRps') or 0:5.1f} -> {d.get('predictedRps') or 0:5.1f}  "
            f"{d.get('action', '-'):<10} {d.get('reason', '')}")
    print(line)
    st, events = api(base, "GET", f"/api/websites/{wid}/scaling-events?limit=10", token=token)
    for e in reversed(events or []):
        if e["id"] in seen:
            continue
        seen.add(e["id"])
        verb = "WOKE  " if e["action"] == "SCALE_UP" else "PAUSED"
        tint = "36" if e["action"] == "SCALE_UP" else "35"
        print(color(f"          >>> {verb} {e['serverName']}  ({e['trigger'].lower()}: {e['reason']})", tint))


def run(args):
    base, token, wid = setup(args)
    st, old = api(base, "GET", f"/api/websites/{wid}/scaling-events?limit=200", token=token)
    seen = {e["id"] for e in old or []}
    load = Load(args.url, args.host)
    event_id = None
    phases = [("calm", args.calm, args.calm_rps), ("surge", args.surge, args.surge_rps),
              ("cool", args.cool, args.calm_rps), ("sale", args.sale, args.calm_rps)]
    t0 = time.monotonic()
    try:
        for name, seconds, rps in phases:
            if seconds <= 0:
                continue
            load.rps = rps
            print(color(f"\n=== {name.upper()}: {rps:g} req/s for {seconds:g} s ===", "1"))
            if name == "sale":
                start = datetime.now(timezone.utc) + timedelta(minutes=3)
                st, ev = api(base, "POST", f"/api/websites/{wid}/traffic-events", {
                    "eventName": "Seasonal Sale", "startTime": start.isoformat(),
                    "endTime": (start + timedelta(hours=1)).isoformat(), "preWarmMinutes": 5,
                    "targetMinServers": SERVERS, "expectedTrafficMultiplier": 4.0}, token)
                if st == 201:
                    event_id = ev["id"]
                    print(f"  scheduled 'Seasonal Sale' at {start:%H:%M:%S} UTC (pre-warm 5 min, {SERVERS} servers)")
            end = time.monotonic() + seconds
            while time.monotonic() < end:
                time.sleep(min(5.0, max(0.0, end - time.monotonic())))
                report(base, token, wid, name, time.monotonic() - t0, seen)
    except KeyboardInterrupt:
        print("\nStopped.")
    finally:
        load.rps = 0
        load.stop.set()
        if event_id:
            api(base, "DELETE", f"/api/websites/{wid}/traffic-events/{event_id}", token=token)
        for i in range(1, SERVERS + 1):
            try:
                simulate(f"http://127.0.0.1:900{i}", "reset")
            except OSError:
                pass
        print(f"\n{load.done} requests sent, {load.errors} failed. Demo servers reset; autoscaling stays on "
              f"(turn it off in the dashboard).")


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--url", default="http://localhost:8080", help="gateway base URL (default %(default)s)")
    p.add_argument("--host", default="sample-clg.local")
    p.add_argument("--backend-host", default="127.0.0.1", help="host the gateway uses to reach :9001-9005")
    p.add_argument("--email", default="admin@sample-clg.local")
    p.add_argument("--password", default="ChangeMe123!")
    p.add_argument("--calm", type=float, default=90, help="seconds of low traffic (default %(default)s)")
    p.add_argument("--surge", type=float, default=60, help="seconds of surge traffic (default %(default)s)")
    p.add_argument("--cool", type=float, default=75, help="seconds of low traffic after the surge")
    p.add_argument("--sale", type=float, default=20, help="seconds to watch the Seasonal Sale pre-warm")
    p.add_argument("--calm-rps", type=float, default=6.0)
    p.add_argument("--surge-rps", type=float, default=60.0)
    p.add_argument("--workers", type=int, default=1, help="worker pool per demo server (default %(default)s)")
    p.add_argument("--work-ms", type=int, default=0, help="extra work per page, ms (default %(default)s)")
    p.add_argument("--min", type=int, default=2, help="minActiveServers (default %(default)s)")
    p.add_argument("--cooldown", type=int, default=15, help="cooldownSeconds (default %(default)s)")
    run(p.parse_args())


if __name__ == "__main__":
    main()
