# SmartLB-AI

Multi-tenant, AI-powered **Load-Balancer-as-a-Service**. Customers sign in, register websites (matched by
`Host` header), attach a pool of backend servers to each, and an ML scoring engine weights traffic using live
server metrics.

## Contents

1. [System architecture](#system-architecture)
2. [Request & AI scoring lifecycle](#request--ai-scoring-lifecycle)
3. [Quick start (local)](#quick-start) and [live demo](#live-demo-walkthrough)
   and [AI autoscaling](#ai-driven-autoscaling)
4. [Production security](#production-security)
5. [Cloud deployment guide](#cloud-deployment-guide) (Docker Compose + PostgreSQL + your own domain)
6. [Component reference](#layout): gateway API, poller, proxy, dashboard, ml-engine
7. [Tests](#tests-all-components)

## System architecture

```mermaid
flowchart LR
    V["Website visitors<br/>Host: www.example-college.edu"] -->|HTTPS| C
    U["Customer (browser)"] -->|HTTPS| C
    C["Caddy (TLS, prod only)"] -->|"app.example.com"| F["frontend<br/>React console :5173 / nginx :80"]
    C -->|"api.example.com + customer hosts"| G
    U -. "JSON API + JWT" .-> G

    subgraph G["backend-gateway :8080 (Spring Boot)"]
      direction TB
      RP["ReverseProxyFilter<br/>Host → website → backend<br/>failover + X-SmartLB-* headers"]
      API["REST API<br/>/api/auth, /api/websites, /metrics, /traffic"]
      POL["Metric poller + health monitor<br/>5 s / 100-request trigger, EMA, circuit breaker"]
      SSRF["BackendUrlPolicy<br/>SSRF guard"]
    end

    G <-->|JPA| DB[("H2 file DB (dev)<br/>PostgreSQL (prod)")]
    POL -->|"POST /score (1.5 s)"| ML["ml-engine :8000<br/>FastAPI multi-factor scorer"]
    POL -->|"GET /health, /metrics"| P
    RP -->|"proxied traffic"| P

    subgraph P["Multi-tenant backend pools"]
      direction TB
      P1["Customer A: Server-1..3<br/>(e.g. 127.0.0.1:9001-9003 in dev)"]
      P2["Customer B: its own pool"]
    end
```

The same picture in plain text:

```
                      ┌──────────────────────────── backend-gateway :8080 ───────────────────────────┐
 Visitors ─ Host: ──► │ ReverseProxyFilter ──► AI_WEIGHTED / ROUND_ROBIN pick ──► forward + 1 retry  │ ──► Backend pool (tenant A)
 site.example.edu     │        ▲                                                                     │      Server-1 / -2 / -3
                      │        │ aiScore, status                                                     │
 Dashboard ─ JWT ───► │ REST API (/api/**) ◄──► H2 (dev) / PostgreSQL (prod)                         │ ──► Backend pool (tenant B)
 (React :5173)        │        ▲                                                                     │
                      │ Poller: GET /health + /metrics ──► EMA ──► POST /score ──► ml-engine :8000   │
                      └──────────────────────────────────────────────────────────────────────────────┘
```

| Component | Stack | Port | Responsibility |
|---|---|---|---|
| `backend-gateway/` | Java 17, Spring Boot 3.3, Spring Security + JWT, JPA (H2 file DB / PostgreSQL) | `8080` | Auth, website & server pool APIs, metric poller + health monitor, Host-header reverse proxy with AI routing and failover, SSRF guard |
| `ml-engine/` | Python 3.11, FastAPI | `8000` | Multi-factor `/score` (overload/latency penalties, trend awareness, softmax weights) |
| `frontend/` | Vite + React 19 + TypeScript + Tailwind CSS 4, Recharts | `5173` | Customer console: login/register, websites, live pool, traffic and history charts |
| `demo-backend/` | Python 3 standard library | `9001`+ | Stand-in college server: 5 pages, `/health`, `/metrics`, `/simulate/*` |
| `deploy/` + `docker-compose.prod.yml` | Caddy 2, PostgreSQL 16 | `80`/`443` | Production overlay: automatic HTTPS, database, only Caddy exposed |

Multi-tenancy: every API call is scoped to the JWT's customer, so another customer's website or server id is a
`404`. Each website owns its own backend pool and is matched by its `Host` header (`domainHost`, unique across the
platform). Shared wire formats are locked in **[CONTRACTS.md](CONTRACTS.md)**.

## Request & AI scoring lifecycle

Two loops run side by side: the **scoring loop** keeps every server's `aiScore` fresh, and the **request path**
uses the latest scores for each visitor request.

```mermaid
sequenceDiagram
    autonumber
    participant B as Visitor browser
    participant G as backend-gateway
    participant S as Backend servers
    participant M as ml-engine
    Note over G: Scoring loop: every 5 s, or after 100 routed requests (≥ 1 s apart)
    G->>S: GET /health (1.5 s), then GET /metrics (2 s) if healthy
    G->>G: circuit breaker (3 failures → CIRCUIT_OPEN), EMA 0.7·new + 0.3·prev
    G->>M: POST /score: smoothed metrics + last 5 raw samples
    M-->>G: score 0-100 + softmax weight per server
    G->>G: store aiScore, HEALTHY / DEGRADED
    Note over B,S: Request path
    B->>G: GET /admissions (Host: sample-clg.local)
    G->>G: Host → website → routable servers → weighted pick by aiScore
    G->>S: forward (hop-by-hop headers stripped, X-Forwarded-* added)
    alt connection error, timeout or 502/503/504
        G->>G: passive failure (counts toward the circuit breaker)
        G->>S: retry once on the next-best server
    end
    S-->>G: response (streamed)
    G-->>B: response + X-SmartLB-Target-Server / -Server-Score / -Retried
```

1. **Hybrid poller.** `MetricCollectionCoordinator` starts a poll cycle per website every **5 s**
   (`@Scheduled(fixedDelay)`) *and* whenever the proxy has routed **100 requests** to that website since the last
   cycle, so a sudden traffic spike is re-scored within seconds rather than at the next tick. Traffic-triggered
   cycles are debounced to one per second per website, and cycles of one website never overlap.
2. **Probe.** Every server is probed in parallel: `GET /health` (any `2xx`, 1 500 ms), then `GET /metrics`
   (2 000 ms) only if healthy. The URL is re-checked against the SSRF policy before each probe.
3. **Circuit breaker.** Each failed health check (or passive proxy failure) increments `consecutiveFailures`.
   1-2 failures make a server `DEGRADED`; the **3rd** opens the circuit (`CIRCUIT_OPEN`, `aiScore` 0, no traffic).
   Open servers keep being health-checked every cycle and one passing check closes the circuit.
4. **EMA smoothing.** Each raw sample is stored in `ServerMetricLog` (kept 24 h) and folded into an exponential
   moving average, `0.7 × new + 0.3 × previous`, so one noisy sample cannot swing routing but a real slowdown shows
   up within one or two cycles.
5. **ML scoring.** The pool's smoothed metrics plus the last 5 raw samples go to ml-engine `POST /score`.
   `score = 100 × base × overload × latency × errors × failures × trend`:
   * *base*: weighted CPU headroom (30 %), latency `1/(1+(ms/250)²)` (30 %), memory headroom (15 %),
     errors `e^(-10·rate)` (15 %), in-flight requests (10 %);
   * **non-linear overload penalties**: `e^(-0.3·(pct-85))` above 85 % CPU or memory (95 % CPU scores under 10
     however fast the server is), quadratic latency decay above 500 ms, `(1-rate)³` for errors, `0.85^n` for
     recent failures, and a trend penalty when latency spikes 1.5× above its recent median or CPU climbs 15+ points;
   * **softmax routing weights** over routable servers (temperature 12) are returned with each score.
   If ml-engine is down or slow (> 1.5 s), `LocalFallbackScorer` scores the pool in-process, so routing never stops.
6. **Routing.** For each visitor request the proxy resolves the website from the `Host` header and picks among
   `HEALTHY`/`DEGRADED` servers: `AI_WEIGHTED` is a weighted random pick proportional to `aiScore`
   (80 / 50 / 20 ⇒ ~53 % / 33 % / 13 %), which favours the best server without herding every request onto it;
   `ROUND_ROBIN` rotates in name order.
7. **Transparent retry.** A connection error, timeout or `502`/`503`/`504` counts as a passive failure and the
   request is replayed once on the next-best server (the body is buffered up to `PROXY_MAX_REQUEST_BODY`), so the
   visitor still gets a `200` and sees `X-SmartLB-Retried: true`.
8. **Observe.** Every response carries `X-SmartLB-Website`, `X-SmartLB-Target-Server` and `X-SmartLB-Server-Score`;
   the dashboard polls `/metrics/latest`, `/metrics/history` and `/traffic` every 5 s.

## Quick Start

You need **JDK 17+** (21 recommended), **Maven 3.9+**, **Python 3.11+** and **Node.js 20.19+ / 22.12+**.

```bash
scripts/start-local.sh --with-demo-backends
```

That one command checks the prerequisites (on macOS it switches to JDK 21 when `/usr/libexec/java_home -v 21`
finds one), creates `ml-engine/.venv` and installs `frontend/node_modules` on first run, builds the gateway jar
when its sources changed, and starts:

| Service | URL | Ready when |
|---|---|---|
| ml-engine | <http://localhost:8000/docs> | `GET /health` is `200` |
| backend-gateway | <http://localhost:8080> | `GET /actuator/health` is `200` |
| dashboard | <http://localhost:5173> | the dev server answers |
| Server-1..3 (only with `--with-demo-backends`) | `http://127.0.0.1:9001`..`9003` | `GET /health` is `200` |

Leave out `--with-demo-backends` to use servers you already run on 9001-9003. PIDs are kept in `.pids/` and logs
in `.logs/` (`tail -f .logs/backend-gateway.log`). The first run takes a few minutes (Maven and npm downloads);
later runs start in about 20 s. If any service fails to come up, the script prints the end of its log and stops
the rest.

```bash
scripts/stop-local.sh        # SIGTERM to everything in .pids/, SIGKILL after 15 s
```

To open the proxied site in a browser, map the demo host to your machine once:

```bash
echo "127.0.0.1 sample-clg.local" | sudo tee -a /etc/hosts
```

### Docker Compose

```bash
docker compose up --build -d                  # ml-engine :8000, gateway :8080, dashboard :5173
docker compose --profile demo up --build -d   # ...plus Server-1..3 on :9001-9003
docker compose --profile demo down            # add -v to drop the gateway's H2 volume
```

Inside Docker the gateway reaches backend servers through the host, so register them as
`http://host.docker.internal:<port>` (`python3 scripts/demo_traffic.py --backend-host host.docker.internal`
does that for the sample site). The dashboard image is static nginx with the gateway URL baked in at build time:
build with `VITE_API_BASE_URL=https://gateway.example.com docker compose build frontend` for a cloud host, and set
`JWT_SECRET` on the gateway (see `docker-compose.yml`). For a real server with PostgreSQL and HTTPS on your own
domain, use the production overlay: [Cloud deployment guide](#cloud-deployment-guide).

## Live Demo Walkthrough

1. **Start everything:** `scripts/start-local.sh --with-demo-backends`.
2. **Start traffic with chaos:**

   ```bash
   python3 scripts/demo_traffic.py --chaos
   ```

   On the first run it registers `admin@sample-clg.local` / `ChangeMe123!`, creates the `sample_clg` website
   (`sample-clg.local`) and attaches Server-1..3. It then sends about 15 requests per second across `/`, `/about`,
   `/departments`, `/admissions` and `/contact` with `Host: sample-clg.local` for 75 s, and every 5 s prints how
   many landed on each server (`X-SmartLB-Target-Server`) and how many were failed over (`X-SmartLB-Retried`).
3. **Open the dashboard:** <http://localhost:5173>, sign in as `admin@sample-clg.local` / `ChangeMe123!`, and
   open **sample_clg**. The pool, traffic share and history charts refresh every 5 s.
4. **Watch the chaos:** 15 s in, the script injects a 2 000 ms delay on Server-1
   (`POST http://127.0.0.1:9001/simulate/delay?ms=2000`). Within one or two poll cycles Server-1's AI score falls and its share of traffic drops while Server-2 and Server-3 pick it up. At 40 s the script
   resets Server-1, and over the next ~30 s (the demo server's metric window) its score and share climb back.
   The final summary shows the share per phase, for example:

   ```
   phase        Server-1   Server-2   Server-3
   normal          28.9%      39.1%      32.0%
   chaos           19.2%      38.7%      42.1%
   recovered        9.3%      47.6%      43.0%
   ```

5. **Try failover by hand:** while the script runs, stop one server
   (`kill $(head -n 1 .pids/demo-server-3.pid)`). The next few requests that hit it come back with
   `X-SmartLB-Retried: true` and still succeed; after 3 failures its circuit opens and it gets no traffic.

Useful options: `--rps 20`, `--duration 45`, `--chaos-delay-ms 3000`, `--chaos-start 10 --chaos-length 20`,
`--no-setup` (never create the account or website). Without `--chaos` it runs steady traffic for 30 s.
`python3 scripts/demo_traffic.py --help` lists everything. Ctrl+C stops it and always resets Server-1.

## AI-driven autoscaling

Per website (off by default), SmartLB-AI keeps between `minActiveServers` and `maxActiveServers` of its pool active
and parks the rest as **standby** capacity. There is no "scale up at 85 % CPU" rule: ml-engine's
`POST /predict-scale` (`ml-engine/app/autoscaler.py`, [CONTRACTS.md §7](CONTRACTS.md)) decides from one continuous model.

* **Saturation matrix.** Each active server is a row of five pressures in [0, 1]: CPU, memory (cubed, so it only
  bites near full), latency as queueing utilization `1 - baseline/latency` (an M/M/1 queue at 2× its unloaded
  latency is 50 % utilized), in-flight requests `n/(n+8)`, and errors. A weighted power mean plus a
  latency-acceleration term gives the **Effective Saturation Index** `L_i`, never below the server's direct queueing
  pressure `max(latency, in-flight)` so a lightweight container at 2× latency counts as 50 % saturated even with idle
  CPU/RAM (inflation under 25 ms of absolute delay is jitter). The pool's saturation is their mean. In-flight is the
  larger of what the backend reports and what the gateway has outstanding on it.
* **Latency knee.** Response time grows as `1/(1-L)`: the *linear regime* ends at 1.25× (`L = 0.2`) and the *knee*
  starts at 2× (`L = 0.5`). The measured latency elasticity `d ln latency / d ln (rps per server)` flags the knee
  directly (≥ 1: latency grows faster than load), even when CPU is moderate.
* **Holt forecaster.** Damped double exponential smoothing over the request-rate series and the composite
  saturation forecasts the next 60 s; the matrix is re-evaluated at the forecast load (Little's law for in-flight).
* **Decisions** (each pass, after every poll cycle): wake paused servers for a scheduled event in its pre-warm window
  (`PREDICTIVE_SCHEDULED_EVENT`), for a forecast or current knee (`PREDICTIVE_SURGE`, `SATURATION_KNEE_SCALE_UP`);
  wake one paused server when an active server is `DEGRADED` (`DEGRADED_SERVER_SCALE_UP`) or, under load, one server
  is at its knee or failing ≥ 5 % of requests (`SERVER_STRESS_SCALE_UP`), even if the pool average is below the knee;
  pause the lowest-scored server when spreading the load over N−1 keeps latency linear and the index under the
  1.6× sizing target and no server is struggling (`EXCESS_CAPACITY_SCALE_DOWN`); otherwise `HOLD`.

The gateway applies decisions gracefully ([CONTRACTS.md §8](CONTRACTS.md)): scale-down is `HEALTHY → DRAINING` (no new
requests; waits for in-flight ones, at most 3 s) `→ PAUSED` plus a best-effort `POST /lifecycle/pause` to the backend;
scale-up is `POST /lifecycle/resume`, a health check, then `HEALTHY`. Paused servers get no traffic and no probes.
Scale-downs wait `cooldownSeconds` (default 25) after any scaling action; so do the one-server-at-a-time
struggling-server scale-ups, while knee, surge, event and policy scale-ups never do. The gateway also wakes a paused
server itself when an active one is `DEGRADED` and the decision was `HOLD`, so this works even if ml-engine is down;
otherwise, without ml-engine, it only enforces the min/max bounds and event floors and never scales on load.

In the dashboard's **AI Autoscaling & Seasonal Events** card: turn it on, set min/max/cooldown, watch current and
predicted saturation and the RPS forecast, schedule surge windows (a "Seasonal Sale" with pre-warm minutes and a
target server count), and follow the decisions timeline. The server table has **Pause** / **Wake** buttons.

**Demo** (about 4 minutes, needs the five demo servers):

```bash
scripts/start-local.sh --with-demo-backends
python3 scripts/demo_autoscale.py
```

It gives each demo server a one-worker pool (`/simulate/capacity`, so latency climbs a real queueing knee), turns
autoscaling on (min 2, max 5, 15 s cooldown) and runs four phases: calm 6 req/s (servers are drained and paused down
to 2), surge 60 req/s (paused servers are woken), calm again (the pool shrinks) and a scheduled Seasonal Sale three
minutes out (every paused server is woken during its pre-warm window, with no extra traffic). A recorded run:

```text
  [   40s] calm  active 2/5  sat 14% -> 14%  rps  6.1 ->   6.2  SCALE_DOWN EXCESS_CAPACITY_SCALE_DOWN
          >>> PAUSED Server-3  (autoscaler: EXCESS_CAPACITY_SCALE_DOWN)
  [  100s] surge active 3/5  sat 27% -> 54%  rps 21.7 ->  29.1  SCALE_UP   PREDICTIVE_SURGE
          >>> WOKE   Server-1  (autoscaler: PREDICTIVE_SURGE)
  [  230s] sale  active 5/5  sat 21% -> 28%  rps  6.2 ->  27.8  SCALE_UP   PREDICTIVE_SCHEDULED_EVENT
```

API (JWT, tenant-scoped): `PUT /api/websites/{id}` with `autoscalingEnabled`, `minActiveServers`, `maxActiveServers`,
`cooldownSeconds`; `GET /api/websites/{id}/autoscaling`; `GET /api/websites/{id}/scaling-events`;
`POST|GET /api/websites/{id}/traffic-events`, `DELETE /api/websites/{id}/traffic-events/{eventId}`;
`POST /api/websites/{id}/servers/{serverId}/pause|wake`.

## Production security

| Guard | Default (dev / tests) | `postgres` profile (production) |
|---|---|---|
| **SSRF guard for backend `baseUrl`s** (`smartlb.security.allow-private-backends`) | `true`: loopback / private backends allowed so `http://127.0.0.1:9001-9003` works | `false`: loopback (`127.0.0.0/8`, `::1`), link-local, RFC-1918 (`10/8`, `172.16/12`, `192.168/16`), IPv6 unique-local and `0.0.0.0` are rejected with `400` |
| Cloud metadata endpoints (`169.254.0.0/16`, `fd00:ec2::254`, also as IPv4-mapped IPv6) | always blocked | always blocked |
| JWT signing key | dev key in `application.yml` (override with `JWT_SECRET`) | `${JWT_SECRET}` with **no fallback**: startup fails with a clear message if it is missing |
| H2 console | on (`H2_CONSOLE_ENABLED`) | off, not overridable |
| Bootstrap platform admin | `superadmin@smartlb.local` / `AdminChangeMe123!` seeded on startup (warning logged) | none unless `SMARTLB_ADMIN_EMAIL` and `SMARTLB_ADMIN_PASSWORD` are set |
| Proxy request body | 10 MiB (`PROXY_MAX_REQUEST_BODY`), larger is `413` before anything is forwarded | same; Caddy enforces the same limit in front |
| Request headers | 16 KB total (`server.max-http-request-header-size`) | same |

How the SSRF guard works (`security/BackendUrlPolicy`):

* Host names are resolved and **every** address is checked, so `http://localhost`, a public name pointing at
  `10.x`, or `http://[::ffff:169.254.169.254]` are all caught.
* The check runs when a server is added or its `baseUrl` changes (`400`, `fieldErrors.baseUrl`), **and again
  before every health probe and every proxied request**. A DNS record re-pointed at a blocked address after
  registration (DNS rebinding) therefore only produces health failures and an open circuit, never a request.
* Redirects are never followed by the prober or the proxy, so a backend cannot bounce the gateway elsewhere.
* Set `SMARTLB_ALLOW_PRIVATE_BACKENDS=true` in production only when your backend pools really are in the same
  private network (VPC) as the gateway.

Proxy header hygiene (`proxy/ProxyForwarder`): hop-by-hop headers (`Connection`, `Keep-Alive`,
`Transfer-Encoding`, `TE`, `Trailer`, `Upgrade`, `Proxy-Authorization`, `Proxy-Authenticate`, `Proxy-Connection`)
and any header named in `Connection` are stripped in **both directions**. `Content-Length`/`Transfer-Encoding` are
never copied verbatim: the gateway re-frames the body itself, so a chunked backend response can never conflict with
a declared length. `X-SmartLB-*` headers sent by a backend are dropped (only the gateway sets them), and `X-Forwarded-For/-Host/-Proto`
are always set by the gateway.

## Cloud deployment guide

This deploys the whole stack on one Linux VM (AWS EC2, GCP Compute Engine, Azure VM, DigitalOcean, Hetzner...)
with Docker Compose, PostgreSQL and automatic HTTPS for three kinds of hostnames:

| Hostname (example) | Serves |
|---|---|
| `app.example.com` | the customer dashboard |
| `api.example.com` | the gateway's management API (the dashboard calls it) |
| `www.example-college.edu` | a customer website, load-balanced by SmartLB-AI |

### 1. Create the VM

* Ubuntu 24.04 LTS, **2 vCPU / 4 GB RAM** is comfortable (the gateway JVM takes ~512 MB-1 GB).
* Give it a **static public IP** (Elastic IP, reserved static address, floating IP).
* Firewall / security group: allow inbound **22** (from your IP only), **80** and **443** (TCP, and UDP 443 for
  HTTP/3). Nothing else: the gateway, ml-engine, dashboard and PostgreSQL are not published.

### 2. Point DNS at the VM

At your DNS provider create records pointing at the VM's public IP:

```
app.example.com.          A      203.0.113.10
api.example.com.          A      203.0.113.10
www.example-college.edu.  A      203.0.113.10     ; or CNAME to api.example.com
```

For a customer's apex domain (`example-college.edu` without `www`) use an `A` record (or your provider's
ALIAS/ANAME). Check propagation with `dig +short app.example.com` before continuing: Caddy can only obtain a
certificate once the name resolves to this VM.

### 3. Install Docker and get the code

```bash
ssh ubuntu@203.0.113.10
curl -fsSL https://get.docker.com | sudo sh
sudo usermod -aG docker $USER && newgrp docker
docker compose version          # needs v2.24 or newer
git clone https://github.com/sangameshwar36/LoadBalancer.git smartlb && cd smartlb
```

### 4. Configure secrets and domains

```bash
cp deploy/prod.env.example .env
sed -i "s|^JWT_SECRET=.*|JWT_SECRET=$(openssl rand -base64 48)|" .env
sed -i "s|^DB_PASSWORD=.*|DB_PASSWORD=$(openssl rand -base64 24 | tr -d '/+=')|" .env
nano .env                       # set APP_DOMAIN, API_DOMAIN, SITE_DOMAINS, ACME_EMAIL
chmod 600 .env
```

`.env` is git-ignored. `docker compose` refuses to start if any required value is missing.

### 5. Start the stack

```bash
docker compose -f docker-compose.yml -f docker-compose.prod.yml up --build -d
docker compose -f docker-compose.yml -f docker-compose.prod.yml ps        # all services healthy / running
docker compose -f docker-compose.yml -f docker-compose.prod.yml logs -f caddy backend-gateway
```

The production overlay (`docker-compose.prod.yml`) adds PostgreSQL 16 with a named volume, runs the gateway with
`SPRING_PROFILES_ACTIVE=postgres` (JWT secret required, H2 console off, SSRF guard strict), builds the dashboard
with `VITE_API_BASE_URL=https://$API_DOMAIN`, sets `CORS_ALLOWED_ORIGINS=https://$APP_DOMAIN`, removes every
published port except Caddy's, and starts Caddy with [`deploy/Caddyfile`](deploy/Caddyfile), which obtains and
renews Let's Encrypt certificates automatically. Caddy passes the `Host` header through unchanged, which is what
the gateway routes on.

Verify:

```bash
curl -s https://api.example.com/actuator/health          # {"status":"UP"}
curl -sI https://app.example.com | head -1                 # HTTP/2 200
```

### 6. Onboard a customer website

1. Open `https://app.example.com`, register an account and **Register website** with `domainHost`
   `www.example-college.edu` (exactly as listed in `SITE_DOMAINS`).
2. Add the customer's backend servers by their **public** URLs, e.g. `https://origin1.example-college.edu`.
   Private/loopback addresses are rejected with `400` unless you set `SMARTLB_ALLOW_PRIVATE_BACKENDS=true`.
   Each backend must expose `GET /health` and `GET /metrics` ([CONTRACTS.md §1](CONTRACTS.md)).
3. Browse `https://www.example-college.edu`: the response headers show `X-SmartLB-Target-Server` and
   `X-SmartLB-Server-Score`, and the console shows the traffic split live.

To add another customer domain later: create its DNS record, append it to `SITE_DOMAINS` in `.env`, and run
`docker compose -f docker-compose.yml -f docker-compose.prod.yml up -d caddy`.

### 7. Operate

| Task | Command |
|---|---|
| Upgrade | `git pull && docker compose -f docker-compose.yml -f docker-compose.prod.yml up --build -d` |
| Back up the database | `docker compose -f docker-compose.yml -f docker-compose.prod.yml exec -T postgres pg_dump -U smartlb smartlb \| gzip > smartlb-$(date +%F).sql.gz` |
| Restore | `gunzip -c backup.sql.gz \| docker compose -f docker-compose.yml -f docker-compose.prod.yml exec -T postgres psql -U smartlb smartlb` |
| Rotate `JWT_SECRET` | edit `.env`, `up -d backend-gateway` (everyone signs in again) |
| Stop | `docker compose -f docker-compose.yml -f docker-compose.prod.yml down` (add `-v` only to delete the data) |

Tip: `alias dc='docker compose -f docker-compose.yml -f docker-compose.prod.yml'` shortens all of the above.
Traffic counters are in memory and reset when the gateway restarts; scores, pools and metric history are in
PostgreSQL. A single gateway instance is the supported topology (poller state and counters are per-process).

## Layout

```
.
├── CONTRACTS.md                      # locked /metrics, /score and error-body contracts
├── backend-gateway/
│   ├── pom.xml
│   └── src/
│       ├── main/java/com/smartlb/gateway/
│       │   ├── SmartLbGatewayApplication.java
│       │   ├── auth/                 # AuthController, AuthService, dto/
│       │   ├── website/              # WebsiteController, WebsiteService, dto/
│       │   ├── server/               # BackendServerController, BackendServerService, dto/
│       │   ├── monitoring/           # poller, coordinator, health state machine, EMA, endpoints
│       │   ├── proxy/                # ReverseProxyFilter, ProxyRoutingService, ProxyForwarder, traffic stats
│       │   │   └── scoring/          # MlScoringClient, LocalFallbackScorer
│       │   ├── common/exception/     # ApiError, GlobalExceptionHandler, ApiException subclasses
│       │   ├── common/util/          # HostNormalizer, UrlNormalizer
│       │   ├── common/validation/    # @NullOrNotBlank
│       │   ├── config/               # SecurityConfig, CorsConfig, MlEngineProperties
│       │   ├── contract/             # Java mirrors of CONTRACTS.md
│       │   ├── domain/               # Customer, Website, BackendServer, ServerMetricLog, enums
│       │   ├── repository/           # Spring Data JPA repositories
│       │   └── security/             # JwtService, JwtAuthenticationFilter, principal, entry point
│       ├── main/resources/           # application.yml, application-postgres.yml (production)
│       └── test/                     # MockMvc integration tests (in-memory H2)
├── ml-engine/
│   ├── requirements.txt
│   ├── app/                          # main.py (FastAPI), schemas.py, scorer.py
│   └── tests/
├── demo-backend/                     # server.py (fake college server), show_scores.py (table printer)
├── frontend/                         # Vite dashboard (see frontend/README.md)
├── scripts/                          # start-local.sh, stop-local.sh, demo_traffic.py
├── deploy/                           # Caddyfile, prod.env.example (production overlay inputs)
├── docker-compose.yml                # containerized stack (each service has its own Dockerfile)
└── docker-compose.prod.yml           # production overlay: PostgreSQL, postgres profile, Caddy HTTPS
```

## Data model

```
Customer 1──* Website 1──* BackendServer 1──* ServerMetricLog
```

* All entities carry `createdAt` / `updatedAt` (UTC `Instant`).
* `Customer`, `Website`, `BackendServer` use UUID keys (not guessable across tenants); `ServerMetricLog` uses a
  `Long` identity key (high-volume time series).
* `Website.domainHost` is unique and indexed; the proxy looks it up with
  `WebsiteRepository.findByDomainHostIgnoreCaseAndIsActiveTrue`.
* Deleting a website cascades to its backend servers and their metric logs.
* `(website_id, base_url)` is unique: the same backend URL can appear in different websites' pools, not twice in one.

## Run backend-gateway

Requires JDK 17+ and Maven 3.9+.

```bash
cd backend-gateway
mvn spring-boot:run
```

Or build a jar and run it:

```bash
cd backend-gateway && mvn clean package && java -jar target/backend-gateway-0.1.0-SNAPSHOT.jar
```

The H2 database file is created at `backend-gateway/data/smartlb.mv.db` (relative to the working directory).
`AUTO_SERVER=TRUE` lets the app, the H2 console and an IDE open it at the same time without lock errors.
H2 console: <http://localhost:8080/h2-console>, JDBC URL
`jdbc:h2:file:./data/smartlb;AUTO_SERVER=TRUE;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH`, user `sa`, empty password.

### Configuration (environment variables)

| Variable | Default | Purpose |
|---|---|---|
| `JWT_SECRET` | dev key in `application.yml`; **required** (no default) with the `postgres` profile | Base64 HMAC key, ≥ 256 bits: `openssl rand -base64 48` |
| `JWT_EXPIRATION` | `24h` | Token lifetime |
| `SPRING_PROFILES_ACTIVE` | – | `postgres` = production profile: PostgreSQL, JWT secret required, H2 console off, strict SSRF guard |
| `SMARTLB_ALLOW_PRIVATE_BACKENDS` | `true` (`false` with `postgres`) | Allow loopback / private-network backend `baseUrl`s. Cloud metadata IPs are always refused |
| `DB_URL`, `DB_USERNAME`, `DB_PASSWORD` | H2 file DB | Datasource override |
| `ML_ENGINE_URL` | `http://127.0.0.1:8000` | ml-engine base URL |
| `ML_ENGINE_TIMEOUT` | `1500ms` | `POST /score` timeout before local fallback |
| `POLLER_ENABLED` | `true` | Scheduled 5 s poll ticks and 24 h log pruning (`poll-now` always works) |
| `POLLER_INTERVAL_MS` | `5000` | Fixed delay between scheduled poll ticks |
| `PROXY_CONNECT_TIMEOUT` | `2s` | Backend connect timeout before failover |
| `PROXY_READ_TIMEOUT` | `30s` | Time allowed until a backend's response headers before failover |
| `PROXY_MAX_REQUEST_BODY` | `10485760` (10 MiB) | Largest proxied request body in bytes; larger is `413` |
| `CORS_ALLOWED_ORIGINS` | `http://localhost:5173,http://127.0.0.1:5173` | Dashboard origin(s), comma-separated |
| `H2_CONSOLE_ENABLED` | `true` | Local dev only; always off with the `postgres` profile |
| `SMARTLB_ADMIN_EMAIL`, `SMARTLB_ADMIN_PASSWORD` | `superadmin@smartlb.local` / `AdminChangeMe123!` (empty with `postgres`) | Bootstrap `ADMIN` account, created on startup only if no account with that email exists. Blank = skip |
| `SMARTLB_ADMIN_SEED_ENABLED` | `true` | `false` turns the admin seeder off |

Switch to PostgreSQL:

```bash
SPRING_PROFILES_ACTIVE=postgres JWT_SECRET=$(openssl rand -base64 48) DB_URL=jdbc:postgresql://localhost:5432/smartlb DB_USERNAME=smartlb DB_PASSWORD=smartlb mvn spring-boot:run
```

### Try the auth API

Register (returns `201` with a JWT and the profile):

```bash
curl -s -X POST http://localhost:8080/api/auth/register \
  -H 'Content-Type: application/json' \
  -d '{"name":"Sample College","email":"admin@sample-clg.local","password":"ChangeMe123!"}'
```

Log in and keep the token:

```bash
TOKEN=$(curl -s -X POST http://localhost:8080/api/auth/login \
  -H 'Content-Type: application/json' \
  -d '{"email":"admin@sample-clg.local","password":"ChangeMe123!"}' \
  | python3 -c 'import sys,json; print(json.load(sys.stdin)["accessToken"])')
```

Call the protected profile endpoint:

```bash
curl -s http://localhost:8080/api/auth/me -H "Authorization: Bearer $TOKEN"
```

Without a token you get the standard error body:

```bash
curl -s http://localhost:8080/api/auth/me
```

```json
{"timestamp":"...","status":401,"error":"Unauthorized","message":"Authentication required: provide a valid 'Authorization: Bearer <token>' header","path":"/api/auth/me"}
```

Health check (public): `curl -s http://localhost:8080/actuator/health`

### Website & backend pool API

All endpoints require `Authorization: Bearer <token>` and only ever act on the caller's own data.
An id that does not exist **or belongs to another customer** returns `404` with the same body, so ids
cannot be probed.

| Method & path | Body | Success |
|---|---|---|
| `POST /api/websites` | `{"name","domainHost","routingStrategy"?}` | `201` + `Location`, website detail |
| `GET /api/websites` | – | `200`, list with `serverCount` / `healthyServerCount` |
| `GET /api/websites/{websiteId}` | – | `200`, detail incl. `servers[]` |
| `PUT /api/websites/{websiteId}` | any of `{"name","domainHost","routingStrategy","isActive"}` | `200`, detail |
| `DELETE /api/websites/{websiteId}` | – | `204` (servers + metric logs removed) |
| `POST /api/websites/{websiteId}/servers` | `{"serverName","baseUrl","healthEndpoint"?,"metricsEndpoint"?}` | `201` + `Location`, server |
| `GET /api/websites/{websiteId}/servers` | – | `200`, servers sorted by name |
| `GET /api/websites/{websiteId}/servers/{serverId}` | – | `200`, server |
| `PUT /api/websites/{websiteId}/servers/{serverId}` | any of `{"serverName","baseUrl","healthEndpoint","metricsEndpoint"}` | `200`, server |
| `DELETE /api/websites/{websiteId}/servers/{serverId}` | – | `204` (its metric logs removed) |

Rules:

* `PUT` is a partial update: omitted fields keep their value.
* `domainHost` is lower-cased and stripped of scheme, port, path and trailing dot
  (`HTTP://Sample-CLG.local:8080/home` becomes `sample-clg.local`). It is unique across the platform: `409`.
* `baseUrl` must be an absolute `http://` or `https://` URL without credentials, query or fragment. It is
  stored lower-case, without trailing slash or default port (`HTTP://127.0.0.1:9001/` becomes
  `http://127.0.0.1:9001`). It is unique within a website's pool: `409`.
* New servers start `HEALTHY`, `aiScore` `50.0`, `consecutiveFailures` `0`, `lastCheckedAt` `null`.
  Changing a server's `baseUrl` resets it to that state, because it now points at a different machine.
* `healthEndpoint` / `metricsEndpoint` default to `/health` and `/metrics` and must start with `/`.
* A pool holds at most 256 servers (the `/score` contract limit): `422` beyond that.

### Register `sample_clg` and attach three local servers

Log in (register first, as above, if needed) and keep the token:

```bash
TOKEN=$(curl -s -X POST http://localhost:8080/api/auth/login -H 'Content-Type: application/json' -d '{"email":"admin@sample-clg.local","password":"ChangeMe123!"}' | python3 -c 'import sys,json; print(json.load(sys.stdin)["accessToken"])')
```

Create the website and keep its id:

```bash
WEBSITE_ID=$(curl -s -X POST http://localhost:8080/api/websites -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' -d '{"name":"sample_clg","domainHost":"sample-clg.local","routingStrategy":"AI_WEIGHTED"}' | python3 -c 'import sys,json; print(json.load(sys.stdin)["id"])')
```

Attach the three servers:

```bash
for i in 1 2 3; do curl -s -X POST "http://localhost:8080/api/websites/$WEBSITE_ID/servers" -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' -d "{\"serverName\":\"Server-$i\",\"baseUrl\":\"http://127.0.0.1:900$i\",\"healthEndpoint\":\"/health\",\"metricsEndpoint\":\"/metrics\"}"; echo; done
```

Check the result:

```bash
curl -s "http://localhost:8080/api/websites/$WEBSITE_ID" -H "Authorization: Bearer $TOKEN" | python3 -m json.tool
```

### Metric poller & health monitor

A **poll cycle** for one website:

1. probes every backend in parallel: `GET /health` (1 500 ms), then `GET /metrics` (2 000 ms) only if healthy;
2. applies the circuit breaker: 3 consecutive health failures make the server `CIRCUIT_OPEN` with `aiScore` 0.
   Open servers are still health-probed each cycle, and a `2xx` restores `HEALTHY`. See CONTRACTS.md §4;
3. stores each raw sample in `ServerMetricLog` and keeps an EMA (`0.7 × new + 0.3 × previous`) per server;
4. sends the pool's smoothed metrics plus 5 recent raw samples to ml-engine `POST /score` (1 500 ms), or scores
   locally if ml-engine is unavailable;
5. writes `aiScore` and `HEALTHY`/`DEGRADED` back to each server.

**Triggers** (`MetricCollectionCoordinator`), whichever comes first:

* **time:** every active website every 5 s (`@Scheduled(fixedDelay)`);
* **traffic:** every 100 requests routed to a website. The reverse proxy calls
  `recordRoutedRequest(websiteId)`, which is lock-free; the cycle runs on a poller thread.

Every cycle resets the website's request counter. Cycles of one website never overlap, and traffic-triggered
cycles are at most one per second per website (`min-request-trigger-gap`). Logs older than 24 h are pruned
every 10 minutes.

| Method & path | Returns |
|---|---|
| `GET /api/websites/{websiteId}/metrics/latest` | each server's `status`, `aiScore`, `consecutiveFailures`, `lastCheckedAt`, smoothed `metrics` |
| `GET /api/websites/{websiteId}/metrics/history?limit=50` | per server, the last `limit` (1–500) raw samples, oldest first; each sample's `aiScore` is the score its poll cycle assigned (`null` for rows stored before scoring) |
| `POST /api/websites/{websiteId}/poll-now` | runs a cycle immediately; returns its summary (`scoringSource` `ML_ENGINE`/`FALLBACK`) and the latest view |

All three are tenant-scoped like the rest of `/api/websites` (another customer's id is `404`).

### Live demo: watch `aiScore` react to a slow server

Start ml-engine (see below), three demo backends and the gateway, each in its own terminal:

```bash
python3 demo-backend/server.py --port 9001 --name Server-1
```

```bash
python3 demo-backend/server.py --port 9002 --name Server-2
```

```bash
python3 demo-backend/server.py --port 9003 --name Server-3
```

```bash
cd backend-gateway && mvn spring-boot:run
```

Register `sample_clg` and its servers as shown above (`TOKEN` and `WEBSITE_ID` set). Then, before:

```bash
curl -s "http://localhost:8080/api/websites/$WEBSITE_ID/metrics/latest" -H "Authorization: Bearer $TOKEN" | python3 demo-backend/show_scores.py
```

Slow down Server-1's pages by 2 s:

```bash
curl -s -X POST "http://127.0.0.1:9001/simulate/delay?ms=2000"
```

Rescore immediately (or wait for the next 5 s tick):

```bash
curl -s -X POST "http://localhost:8080/api/websites/$WEBSITE_ID/poll-now" -H "Authorization: Bearer $TOKEN" | python3 demo-backend/show_scores.py
```

Server-1 drops from about 85 to about 12 at once (EMA weights the new 2 s sample 70 %), then to about 6 after two
more ticks, and becomes `DEGRADED`. Server-2 and Server-3 stay around 86. Other experiments:

```bash
curl -s -X POST "http://127.0.0.1:9003/simulate/health?up=false"
```

Server-3 is `DEGRADED` after 1 and 2 failed checks and `CIRCUIT_OPEN` with `aiScore` 0 after the third (about 15 s).
`?up=true` restores it on the next tick. `POST /simulate/cpu?percent=95` shows the overload penalty,
`POST /simulate/reset` clears everything, and stopping ml-engine switches `scoringSource` to `FALLBACK`.

Raw history for charts:

```bash
curl -s "http://localhost:8080/api/websites/$WEBSITE_ID/metrics/history?limit=20" -H "Authorization: Bearer $TOKEN" | python3 -m json.tool
```

### Reverse proxy, AI traffic router and failover

Any request that is not `/api/**`, `/actuator/**` or `/h2-console/**` is end-user traffic. The gateway matches its
`Host` header (port stripped, lower-cased) to an active website and forwards it to one of that website's
`HEALTHY`/`DEGRADED` servers:

* **`AI_WEIGHTED`:** weighted random by `aiScore`. Scores 80 / 50 / 20 give about 53 % / 33 % / 13 % of the
  traffic, so the best server gets the most without every request herding onto it.
* **`ROUND_ROBIN`:** strict rotation in server-name order.
* **Failover:** a connection error, timeout, or `502`/`503`/`504` from the chosen server counts as a passive
  failure (3 in a row opens its circuit, same as failed health checks) and the request is retried once on the
  next-best server. The browser just gets the `200`.
* **Errors:** unknown host is a JSON `404`; a website with no routable server is a JSON `503`.
* **Response headers:** `X-SmartLB-Website`, `X-SmartLB-Target-Server`, `X-SmartLB-Server-Score`, and
  `X-SmartLB-Retried: true` after a failover. The backend receives `X-Forwarded-For`, `-Host` and `-Proto`.

Traffic counters for the dashboard (tenant-scoped, in memory since gateway start):

```bash
curl -s "http://localhost:8080/api/websites/$WEBSITE_ID/traffic" -H "Authorization: Bearer $TOKEN" | python3 -m json.tool
```

It returns `totalRequests`, `successfulResponses`, `failedResponses`, `retriedRequests` and, per server,
`routedRequests`, `failedAttempts` and `percentage`. Full rules: CONTRACTS.md §5 and §6.

### Browse `sample-clg.local` through SmartLB-AI

1. Point `sample-clg.local` at your machine. On macOS or Linux, add this line to `/etc/hosts`:

   ```bash
   echo "127.0.0.1 sample-clg.local" | sudo tee -a /etc/hosts
   ```

   On Windows, add `127.0.0.1 sample-clg.local` to `C:\Windows\System32\drivers\etc\hosts` from an editor run
   as Administrator. Check it with `ping -c 1 sample-clg.local` (it should answer from `127.0.0.1`).

2. Start ml-engine (optional, the gateway scores locally without it), the three demo servers and the gateway as in
   the live demo above, and register `sample_clg` with `domainHost` `sample-clg.local` and its three servers.

3. Open <http://sample-clg.local:8080> and click through **Home, About, Departments, Admissions, Contact**. The
   coloured bar at the top of each page says which server answered; refresh a few times to see it change. Your
   browser's dev tools (Network tab, response headers) show `X-SmartLB-Target-Server` and `X-SmartLB-Server-Score`.

4. Generate some traffic and look at the distribution:

   ```bash
   for i in $(seq 1 100); do curl -s -o /dev/null http://sample-clg.local:8080/departments; done
   curl -s "http://localhost:8080/api/websites/$WEBSITE_ID/traffic" -H "Authorization: Bearer $TOKEN" | python3 -m json.tool
   ```

5. Try failover: stop Server-3 (Ctrl+C in its terminal) and keep clicking. Every page still loads; the first
   requests that hit Server-3 come back with `X-SmartLB-Retried: true`, and after 3 failures it is
   `CIRCUIT_OPEN` and gets no traffic. Restart it and the next poll cycle (5 s) closes the circuit again.
   `curl -s -X POST "http://127.0.0.1:9001/simulate/delay?ms=2000"` instead makes Server-1 slow, its score drops,
   and it gets a much smaller share.

To remove the entry later, delete the `sample-clg.local` line from `/etc/hosts`.

### Security rules

| Path | Access |
|---|---|
| `POST /api/auth/register`, `POST /api/auth/login`, `/actuator/health` | public |
| `/api/admin/**` | `ADMIN` role |
| `/api/**` | any valid JWT |
| `/actuator/**` (other) | `ADMIN` role |
| everything else | public; the Host-header reverse proxy (no JWT; runs before Spring Security) |

Tokens are HS256, `sub` = customer UUID, plus `email`, `role`, `iss=smartlb-gateway`. Each request re-loads the
customer, so a deleted account's token stops working at once.

### Platform admin API (`ADMIN` role)

Accounts have a `role`: `CUSTOMER` (every self-registered tenant) or `ADMIN`. Registration always creates
`CUSTOMER`; the only way to get an `ADMIN` is the startup seeder (`admin/AdminAccountSeeder`), which creates
`SMARTLB_ADMIN_EMAIL` if no account with that email exists. It never promotes or changes an existing account.
In local/dev that is `superadmin@smartlb.local` / `AdminChangeMe123!`.

| Endpoint | Returns |
|---|---|
| `GET /api/admin/overview` | `totalCustomers`, `totalAdmins`, `totalWebsites`, `activeWebsites`, `servers{total,healthy,degraded,down,circuitOpen,unhealthy}`, `traffic{since,totalRequests,successfulResponses,failedResponses,retriedRequests}` (in-memory, since gateway start) |
| `GET /api/admin/websites` | Every website of every tenant: `customerId`, `customerName`, `customerEmail`, `domainHost`, `routingStrategy`, `isActive`, `totalRequests` and `servers[]` with `status`, `aiScore`, `consecutiveFailures`, `routedRequests`, `metricsSource` and latest `metrics` |
| `GET /api/admin/customers` | Every account with `role`, `websiteCount`, `serverCount`, `healthyServerCount` |

A `CUSTOMER` token gets `403` on `/api/admin/**` (URL rule plus `@PreAuthorize`). `/api/websites/**` stays
tenant-scoped for everyone, admins included: an admin's own `/api/websites` lists only websites the admin created.

```bash
ADMIN=$(curl -s -X POST localhost:8080/api/auth/login -H 'Content-Type: application/json' \
  -d '{"email":"superadmin@smartlb.local","password":"AdminChangeMe123!"}' | jq -r .accessToken)
curl -s localhost:8080/api/admin/overview -H "Authorization: Bearer $ADMIN" | jq
```

### Gateway tests

```bash
cd backend-gateway && mvn test
```

All three suites are listed under [Tests (all components)](#tests-all-components).

## Run the dashboard

See **[frontend/README.md](frontend/README.md)**: `cd frontend && npm install && npm run dev`, then open
<http://localhost:5173> and sign in as `admin@sample-clg.local`. Sign in as `superadmin@smartlb.local` instead to
get the **Admin Console** link (`/admin`): platform KPIs and a searchable explorer of every tenant's servers.

## Run ml-engine

Requires Python 3.11+.

```bash
cd ml-engine
python3 -m venv .venv && source .venv/bin/activate
pip install -r requirements.txt
uvicorn app.main:app --host 127.0.0.1 --port 8000 --reload
```

```bash
curl -s http://127.0.0.1:8000/health
```

OpenAPI docs: <http://127.0.0.1:8000/docs>. Tests: `cd ml-engine && pytest -q`.

### Scoring model (`multifactor-0.2`)

`score = 100 × base × overload × latency × errors × failures × trend`, clamped to 0–100.

* **base:** weighted mean of normalized features: CPU headroom 30 %, latency `1/(1+(ms/250)²)` 30 %,
  memory headroom 15 %, errors `e^(-10·rate)` 15 %, in-flight requests 10 %.
* **overload:** `e^(-0.3·(pct-85))` above 85 % CPU or memory, so a 95 % CPU server scores under 10 however fast it is.
* **latency:** quadratic decay above 500 ms (2 000 ms gives ×0.10). **errors:** `(1-rate)³`. **failures:** `0.85^n`.
* **trend:** small extra penalty when latency spikes above 1.5× its recent median or CPU climbs 15+ points
  above its recent mean (uses the optional `history`).
* **weights:** softmax over routable servers' scores (temperature 12). `DOWN`/`CIRCUIT_OPEN` get score 0 and weight 0.

## Tests (all components)

| Component | Command | What it covers |
|---|---|---|
| backend-gateway | `cd backend-gateway && mvn test` | 153 tests: auth, tenant isolation, pool API, poller/EMA/circuit breaker, ml-engine fallback, reverse proxy (routing, failover, hop-by-hop headers, chunked responses, 413), SSRF guard in both modes, admin API, autoscaling (drain/pause/wake, cooldown, events, fallback, schema upgrade) |
| ml-engine | `cd ml-engine && .venv/bin/python -m pytest -q` | 41 tests: scoring factors, overload penalties, trend detection, softmax weights, API contract, autoscaler (matrix, Holt, knee, counterfactual scale-down, pre-warm) |
| frontend | `cd frontend && npm test` (and `npm run build`) | 39 tests: API client, auth flow, gateway-unreachable banner and reconnect, toasts, empty states, charts data, admin console, autoscaling card |

End-to-end check of the local workflow: `scripts/start-local.sh --with-demo-backends`, then
`python3 scripts/demo_traffic.py --chaos` (see [Live Demo Walkthrough](#live-demo-walkthrough)).
