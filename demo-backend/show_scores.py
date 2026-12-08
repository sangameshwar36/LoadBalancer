#!/usr/bin/env python3
"""Pretty-prints the gateway's /metrics/latest or /poll-now JSON from stdin as a table.

    curl -s .../metrics/latest -H "Authorization: Bearer $TOKEN" | python3 demo-backend/show_scores.py
"""
import json
import sys

data = json.load(sys.stdin)
if "cycle" in data:
    c = data["cycle"]
    print(f"cycle: trigger={c['trigger']} scoredBy={c['scoringSource']} model={c['modelVersion']} "
          f"took={c['durationMs']}ms healthy={c['healthy']} degraded={c['degraded']} unavailable={c['unavailable']}")
    data = data["latest"]
if "servers" not in data:
    sys.exit(f"unexpected response: {data}")
print(f"{'server':10} {'status':13} {'aiScore':>8} {'fails':>5} {'cpu%':>6} {'mem%':>6} {'latencyMs':>10} {'errRate':>8}")
for s in data["servers"]:
    m = s.get("metrics") or {}
    fmt = lambda v, f="{:.1f}": "-" if v is None else f.format(v)
    print(f"{s['serverName']:10} {s['status']:13} {s['aiScore']:8.2f} {s['consecutiveFailures']:5d} "
          f"{fmt(m.get('cpuUsage')):>6} {fmt(m.get('memoryUsage')):>6} {fmt(m.get('responseTimeMs')):>10} "
          f"{fmt(m.get('errorRate'), '{:.3f}'):>8}")
