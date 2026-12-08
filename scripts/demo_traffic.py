#!/usr/bin/env python3
"""SmartLB-AI live traffic and chaos demo. Python 3 standard library only.

Simulates real users browsing the sample college site through the gateway, so the dashboard's live charts move:

    python3 scripts/demo_traffic.py                  # ~15 req/s for 30 s
    python3 scripts/demo_traffic.py --chaos          # 75 s; Server-1 gets +2000 ms from 15 s to 40 s, then is reset
    python3 scripts/demo_traffic.py --rps 20 --duration 45

Every request goes to http://localhost:8080 with "Host: sample-clg.local" and a random page out of
/, /about, /departments, /admissions and /contact. Every 5 s it prints which server answered each request
(X-SmartLB-Target-Server) and how many were failed over (X-SmartLB-Retried: true).

--chaos posts /simulate/delay?ms=2000 to Server-1 (http://127.0.0.1:9001) a fifth of the way in, keeps it slow for a
third of the run so you can watch the AI router move traffic to Server-2 and Server-3, then posts /simulate/reset
and leaves time to watch Server-1 win its traffic back (its metrics use a 30 s window, so that takes ~30 s).
Server-1 is always reset on exit, Ctrl+C included.

If the gateway does not know sample-clg.local yet, the script sets it up first (disable with --no-setup):
it signs in as admin@sample-clg.local (registering it if needed), creates the sample_clg website and attaches
Server-1..3 at http://<backend-host>:9001..9003. Use --backend-host host.docker.internal when the gateway runs in
Docker Compose.
"""
import argparse
import http.client
import json
import queue
import random
import sys
import threading
import time
import urllib.error
import urllib.request
from collections import Counter, defaultdict
from urllib.parse import urlparse

PAGES = ["/", "/about", "/departments", "/admissions", "/contact"]
KNOWN_SERVERS = ["Server-1", "Server-2", "Server-3"]
REPORT_EVERY_S = 5.0
USE_COLOR = sys.stdout.isatty()


def color(text, code):
    return f"\033[{code}m{text}\033[0m" if USE_COLOR else text


# ------------------------------------------------------------------------------------------------ HTTP helpers

def api(base, method, path, body=None, token=None, timeout=10):
    """JSON call to the gateway API. Returns (status, parsed body or None)."""
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(base + path, data=data, method=method)
    req.add_header("Accept", "application/json")
    if data is not None:
        req.add_header("Content-Type", "application/json")
    if token:
        req.add_header("Authorization", f"Bearer {token}")
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            raw = r.read()
            return r.status, (json.loads(raw) if raw else None)
    except urllib.error.HTTPError as e:
        raw = e.read()
        try:
            return e.code, json.loads(raw) if raw else None
        except ValueError:
            return e.code, None


def simulate(control_url, action, timeout=5):
    """POST <control_url>/simulate/<action> on a demo backend."""
    req = urllib.request.Request(f"{control_url}/simulate/{action}", data=b"", method="POST")
    with urllib.request.urlopen(req, timeout=timeout) as r:
        return json.loads(r.read())


def probe_site(gateway, host):
    """One proxied GET / . Returns (status, headers dict) or (None, error string)."""
    u = urlparse(gateway)
    conn = http.client.HTTPConnection(u.hostname, u.port or 80, timeout=10)
    try:
        conn.request("GET", "/", headers={"Host": host})
        r = conn.getresponse()
        r.read()
        return r.status, {k.lower(): v for k, v in r.getheaders()}
    except OSError as e:
        return None, str(e)
    finally:
        conn.close()


# ------------------------------------------------------------------------------------------------ setup

def ensure_site(args):
    status, headers = probe_site(args.url, args.host)
    if status is None:
        sys.exit(f"Cannot reach the gateway at {args.url}: {headers}\nStart it with scripts/start-local.sh")
    if status != 404 or "x-smartlb-target-server" in headers:
        if status == 503:
            print(color(f"! {args.host} has no routable server right now (503). Are the backends on 9001-9003 up?",
                        "33"))
        return
    if args.no_setup:
        sys.exit(f"The gateway does not know {args.host} (404). Register it in the dashboard or drop --no-setup.")

    print(f"Setting up {args.host} on the gateway (first run)...")
    base = args.url.rstrip("/")
    creds = {"email": args.email, "password": args.password}
    st, body = api(base, "POST", "/api/auth/login", creds)
    if st == 401:
        st, body = api(base, "POST", "/api/auth/register", {"name": "Sample College", **creds})
        if st not in (200, 201):
            sys.exit(f"Could not register {args.email}: HTTP {st} {body}")
        print(f"  registered {args.email}")
    elif st != 200:
        sys.exit(f"Could not sign in as {args.email}: HTTP {st} {body}")
    token = body["accessToken"]

    st, sites = api(base, "GET", "/api/websites", token=token)
    site = next((s for s in sites or [] if s.get("domainHost") == args.host), None)
    if site is None:
        st, site = api(base, "POST", "/api/websites", {"name": "sample_clg", "domainHost": args.host,
                                                       "routingStrategy": "AI_WEIGHTED"}, token)
        if st != 201:
            sys.exit(f"Could not create website {args.host}: HTTP {st} {site}\n"
                     "(409 means another account owns it: sign in as that account and attach the servers there.)")
        print(f"  created website sample_clg ({args.host})")
    elif not site.get("isActive", True):
        api(base, "PUT", f"/api/websites/{site['id']}", {"isActive": True}, token)
        print("  re-activated website sample_clg")
    wid = site["id"]

    st, servers = api(base, "GET", f"/api/websites/{wid}/servers", token=token)
    have = {s["baseUrl"] for s in servers or []}
    for i in (1, 2, 3):
        url = f"http://{args.backend_host}:900{i}"
        if url in have:
            continue
        st, body = api(base, "POST", f"/api/websites/{wid}/servers",
                       {"serverName": f"Server-{i}", "baseUrl": url}, token)
        if st != 201:
            sys.exit(f"Could not attach Server-{i} ({url}): HTTP {st} {body}")
        print(f"  attached Server-{i} -> {url}")
    api(base, "POST", f"/api/websites/{wid}/poll-now", token=token)
    print(f"  ready. Dashboard: http://localhost:5173 (sign in as {args.email} / {args.password})\n")


# ------------------------------------------------------------------------------------------------ traffic

class Stats:
    def __init__(self):
        self.lock = threading.Lock()
        self.interval = self._fresh()
        self.total = self._fresh()
        self.by_phase = defaultdict(Counter)  # phase -> server -> count

    @staticmethod
    def _fresh():
        return {"servers": Counter(), "latency": defaultdict(float), "retried": 0, "errors": 0, "requests": 0}

    def record(self, phase, server, latency_ms, retried, ok):
        with self.lock:
            for bucket in (self.interval, self.total):
                bucket["requests"] += 1
                if server:
                    bucket["servers"][server] += 1
                    bucket["latency"][server] += latency_ms
                bucket["retried"] += int(retried)
                bucket["errors"] += int(not ok)
            if server:
                self.by_phase[phase][server] += 1

    def take_interval(self):
        with self.lock:
            snap, self.interval = self.interval, self._fresh()
            return snap


class Phase:
    def __init__(self):
        self.name = "normal"


def worker(args, tickets, stats, phase, stop):
    u = urlparse(args.url)
    conn = None
    while not stop.is_set():
        try:
            tickets.get(timeout=0.5)
        except queue.Empty:
            continue
        current_phase = phase.name
        path = random.choice(PAGES)
        start = time.monotonic()
        server, retried, ok = None, False, False
        try:
            if conn is None:
                conn = http.client.HTTPConnection(u.hostname, u.port or 80, timeout=args.timeout)
            conn.request("GET", path, headers={"Host": args.host, "User-Agent": "smartlb-demo-traffic/1.0"})
            r = conn.getresponse()
            r.read()
            server = r.getheader("X-SmartLB-Target-Server")
            retried = (r.getheader("X-SmartLB-Retried") or "").lower() == "true"
            ok = 200 <= r.status < 400
            if (r.getheader("Connection") or "").lower() == "close":
                conn.close()
                conn = None
        except (OSError, http.client.HTTPException):
            if conn is not None:
                conn.close()
            conn = None
        stats.record(current_phase, server, (time.monotonic() - start) * 1000.0, retried, ok)
    if conn is not None:
        conn.close()


def bar(share, width=24):
    filled = int(round(share * width))
    return "#" * filled + "." * (width - filled)


def print_report(snap, elapsed, phase_name, rps_target):
    servers = KNOWN_SERVERS + sorted(s for s in snap["servers"] if s not in KNOWN_SERVERS)
    routed = sum(snap["servers"].values())
    label = color(" CHAOS: Server-1 +delay ", "41;97") if phase_name == "chaos" else \
        color(" recovery ", "42;30") if phase_name == "recovered" else color(" normal ", "44;97")
    print(f"\n[{elapsed:5.1f}s]{label} {snap['requests']} requests in the last {REPORT_EVERY_S:.0f}s "
          f"({snap['requests'] / REPORT_EVERY_S:.1f}/s, target {rps_target}/s)")
    for s in servers:
        n = snap["servers"].get(s, 0)
        share = n / routed if routed else 0.0
        avg = snap["latency"][s] / n if n else 0.0
        line = f"  {s:<10} {n:5d}  {share * 100:5.1f}%  {bar(share)}  avg {avg:7.0f} ms"
        print(color(line, "31") if (s == "Server-1" and phase_name == "chaos") else line)
    extra = f"  retried (X-SmartLB-Retried): {snap['retried']}   errors: {snap['errors']}"
    print(color(extra, "33") if snap["retried"] or snap["errors"] else extra)


def run(args):
    stats, phase, stop = Stats(), Phase(), threading.Event()
    tickets = queue.Queue()
    threads = [threading.Thread(target=worker, args=(args, tickets, stats, phase, stop), daemon=True)
               for _ in range(args.concurrency)]
    for t in threads:
        t.start()

    chaos_on = chaos_off = None
    if args.chaos:
        chaos_on = args.chaos_start if args.chaos_start is not None else args.duration * 0.2
        chaos_off = chaos_on + (args.chaos_length if args.chaos_length is not None else args.duration / 3)

    mode = f"chaos: Server-1 +{args.chaos_delay_ms} ms from {chaos_on:.0f}s to {chaos_off:.0f}s" if args.chaos \
        else "steady traffic"
    print(f"Sending ~{args.rps} req/s to {args.url} (Host: {args.host}) for {args.duration}s, {mode}. Ctrl+C stops.")

    begin = time.monotonic()
    next_ticket = begin
    next_report = begin + REPORT_EVERY_S
    dropped = 0
    chaos_injected = False
    try:
        while True:
            now = time.monotonic()
            elapsed = now - begin
            if elapsed >= args.duration:
                break
            if now >= next_report:
                print_report(stats.take_interval(), elapsed, phase.name, args.rps)
                next_report += REPORT_EVERY_S
            if args.chaos and not chaos_injected and elapsed >= chaos_on and phase.name == "normal":
                simulate(args.chaos_url, f"delay?ms={args.chaos_delay_ms}")
                chaos_injected = True
                phase.name = "chaos"
                print(color(f"\n>>> [{elapsed:5.1f}s] CHAOS: injected {args.chaos_delay_ms} ms delay on Server-1 "
                            f"({args.chaos_url}). Watch its share drop.", "1;31"))
            if args.chaos and phase.name == "chaos" and elapsed >= chaos_off:
                simulate(args.chaos_url, "reset")
                phase.name = "recovered"
                print(color(f"\n>>> [{elapsed:5.1f}s] RESET: Server-1 is fast again. Its score recovers over the "
                            "next poll cycles.", "1;32"))
            while next_ticket <= now:
                if tickets.qsize() < args.concurrency * 2:
                    tickets.put(1)
                else:
                    dropped += 1  # every worker is busy: don't build an unbounded backlog
                next_ticket += 1.0 / args.rps
            time.sleep(min(0.02, max(0.0, next_ticket - time.monotonic())))
    except KeyboardInterrupt:
        print("\nInterrupted.")
    finally:
        stop.set()
        if chaos_injected and phase.name == "chaos":
            try:
                simulate(args.chaos_url, "reset")
                print(color("Server-1 reset (simulate/reset).", "32"))
            except OSError as e:
                print(f"! Could not reset Server-1 at {args.chaos_url}: {e}. Run: "
                      f"curl -X POST {args.chaos_url}/simulate/reset")
        for t in threads:
            t.join(timeout=args.timeout + 1)

    total = stats.total
    routed = sum(total["servers"].values())
    print("\n" + "=" * 72)
    print(f"Total: {total['requests']} requests, {routed} routed, {total['retried']} failed over, "
          f"{total['errors']} errors" + (f", {dropped} skipped (all workers busy)" if dropped else ""))
    for s in KNOWN_SERVERS + sorted(s for s in total["servers"] if s not in KNOWN_SERVERS):
        n = total["servers"].get(s, 0)
        print(f"  {s:<10} {n:6d}  {(n / routed * 100 if routed else 0):5.1f}%")
    if args.chaos and stats.by_phase:
        print("\nShare of traffic per phase:")
        print(f"  {'phase':<10} " + " ".join(f"{s:>10}" for s in KNOWN_SERVERS))
        for name in ("normal", "chaos", "recovered"):
            c = stats.by_phase.get(name)
            if not c:
                continue
            n = sum(c.values())
            print(f"  {name:<10} " + " ".join(f"{c.get(s, 0) / n * 100:9.1f}%" for s in KNOWN_SERVERS))
    print("=" * 72)
    return 0 if routed else 1


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--url", default="http://localhost:8080", help="gateway base URL (default %(default)s)")
    p.add_argument("--host", default="sample-clg.local", help="Host header to send (default %(default)s)")
    p.add_argument("--rps", type=float, default=15.0, help="target requests per second (default %(default)s)")
    p.add_argument("--duration", type=float, default=None, help="seconds to run (default 30, or 75 with --chaos)")
    p.add_argument("--concurrency", type=int, default=24, help="parallel simulated users (default %(default)s)")
    p.add_argument("--timeout", type=float, default=15.0, help="per-request timeout in seconds")
    p.add_argument("--chaos", action="store_true", help="slow Server-1 down mid-run, then reset it")
    p.add_argument("--chaos-url", default="http://127.0.0.1:9001", help="Server-1 control URL (default %(default)s)")
    p.add_argument("--chaos-delay-ms", type=int, default=2000, help="delay to inject (default %(default)s)")
    p.add_argument("--chaos-start", type=float, default=None, help="seconds in to inject (default 20%% of run)")
    p.add_argument("--chaos-length", type=float, default=None, help="seconds to keep it (default a third of the run)")
    p.add_argument("--no-setup", action="store_true", help="never register the account, website or servers")
    p.add_argument("--backend-host", default="127.0.0.1",
                   help="host the gateway uses to reach 9001-9003 when setting up (default %(default)s)")
    p.add_argument("--email", default="admin@sample-clg.local")
    p.add_argument("--password", default="ChangeMe123!")
    args = p.parse_args()
    if args.duration is None:
        args.duration = 75.0 if args.chaos else 30.0
    if args.rps <= 0 or args.concurrency <= 0 or args.duration <= 0:
        p.error("--rps, --concurrency and --duration must be positive")

    ensure_site(args)
    if args.chaos:
        try:
            simulate(args.chaos_url, "reset")
        except OSError as e:
            sys.exit(f"--chaos needs Server-1's control API at {args.chaos_url}/simulate: {e}")
    sys.exit(run(args))


if __name__ == "__main__":
    main()
