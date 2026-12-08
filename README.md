# SmartLB-AI

Multi-tenant, AI-powered **Load-Balancer-as-a-Service**. Customers sign in, register websites (matched by
`Host` header), attach a pool of backend servers to each, and an ML scoring engine weights traffic using live
server metrics.

| Component | Stack | Port | Status |
|---|---|---|---|
| `backend-gateway/` | Java 17, Spring Boot 3.3, Spring Security + JWT, JPA (H2 file DB / PostgreSQL) | `8080` | Auth, website & server pool APIs, metric poller + health monitor, Host-header reverse proxy with AI routing and failover |
| `ml-engine/` | Python 3.11, FastAPI | `8000` | Multi-factor `/score` (overload/latency penalties, trend awareness, softmax weights) |
| `demo-backend/` | Python 3 standard library | `9001`+ | Stand-in college server: 5 pages, `/health`, `/metrics`, `/simulate/*` |
| `frontend/` | Vite + React 19 + TypeScript + Tailwind CSS 4, Recharts | `5173` | Customer dashboard: login/register, websites, live load balancer console with traffic and history charts |

Shared wire formats are locked in **[CONTRACTS.md](CONTRACTS.md)**.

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
│       ├── main/resources/           # application.yml, application-postgres.yml
│       └── test/                     # MockMvc integration tests (in-memory H2)
├── ml-engine/
│   ├── requirements.txt
│   ├── app/                          # main.py (FastAPI), schemas.py, scorer.py
│   └── tests/
├── demo-backend/                     # server.py (fake college server), show_scores.py (table printer)
└── frontend/                         # Vite dashboard (see frontend/README.md)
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
| `JWT_SECRET` | dev key in `application.yml` | Base64 HMAC key, ≥ 256 bits. **Set it outside local dev:** `openssl rand -base64 48` |
| `JWT_EXPIRATION` | `24h` | Token lifetime |
| `SPRING_PROFILES_ACTIVE` | – | `postgres` switches to PostgreSQL |
| `DB_URL`, `DB_USERNAME`, `DB_PASSWORD` | H2 file DB | Datasource override |
| `ML_ENGINE_URL` | `http://127.0.0.1:8000` | ml-engine base URL |
| `ML_ENGINE_TIMEOUT` | `1500ms` | `POST /score` timeout before local fallback |
| `POLLER_ENABLED` | `true` | Scheduled 5 s poll ticks and 24 h log pruning (`poll-now` always works) |
| `POLLER_INTERVAL_MS` | `5000` | Fixed delay between scheduled poll ticks |
| `PROXY_CONNECT_TIMEOUT` | `2s` | Backend connect timeout before failover |
| `PROXY_READ_TIMEOUT` | `30s` | Time allowed until a backend's response headers before failover |
| `CORS_ALLOWED_ORIGINS` | `http://localhost:5173,http://127.0.0.1:5173` | Dashboard origin(s), comma-separated |
| `H2_CONSOLE_ENABLED` | `true` | Disable outside local dev |

Switch to PostgreSQL:

```bash
SPRING_PROFILES_ACTIVE=postgres DB_URL=jdbc:postgresql://localhost:5432/smartlb DB_USERNAME=smartlb DB_PASSWORD=smartlb mvn spring-boot:run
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

### Tests

```bash
cd backend-gateway && mvn test
```

## Run the dashboard

See **[frontend/README.md](frontend/README.md)**: `cd frontend && npm install && npm run dev`, then open
<http://localhost:5173> and sign in as `admin@sample-clg.local`.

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
