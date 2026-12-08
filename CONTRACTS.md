# SmartLB-AI — Locked Shared JSON Contracts

**Status: LOCKED (v1.3).** Every component (backend servers, `backend-gateway`, `ml-engine`, dashboard) codes against
these shapes. A breaking change requires a new version section here, not an in-place edit.

| Version | Change |
|---|---|
| v1 | Initial contracts |
| v1.1 | Additive: optional `servers[].history` in `POST /score`; gateway timeouts and the health state machine (§4) documented |
| v1.2 | Additive: reverse proxy behaviour, `X-SmartLB-*` headers and passive failures (§5); `GET /api/websites/{id}/traffic` (§6) |
| v1.3 | Additive: backend URL (SSRF) policy (§5.1); hop-by-hop headers stripped from responses too, `PROXY_MAX_REQUEST_BODY` (§5) |

General rules for all contracts:

| Rule | Value |
|---|---|
| Encoding | `application/json; charset=utf-8` |
| Field naming | `snake_case` on the wire |
| Timestamps | ISO-8601 UTC, e.g. `"2026-12-08T10:15:30Z"` |
| IDs | UUID strings (the gateway's entity IDs) |
| Unknown fields | Receivers **must ignore** them (forward compatibility) |
| Missing / `null` metric | Means "unknown", **not** zero |

---

## 1. Backend server `GET /metrics`

Every backend server registered in a website pool exposes this at
`BackendServer.baseUrl + BackendServer.metricsEndpoint` (default `/metrics`).
The gateway's metric poller calls it on a fixed interval.

### Response `200 OK`

```json
{
  "cpu_usage": 37.5,
  "memory_usage": 61.2,
  "response_time_ms": 84.3,
  "active_requests": 12,
  "error_rate": 0.015,
  "timestamp": "2026-12-08T10:15:30Z"
}
```

| Field | Type | Unit / range | Required | Stored as (`ServerMetricLog`) |
|---|---|---|---|---|
| `cpu_usage` | number | percent, `0.0`–`100.0` | yes | `cpuUsage` |
| `memory_usage` | number | percent, `0.0`–`100.0` | yes | `memoryUsage` |
| `response_time_ms` | number | milliseconds, `>= 0`; mean latency over the server's recent window | yes | `responseTimeMs` |
| `active_requests` | integer | in-flight requests, `>= 0` | yes | `activeConnections` |
| `error_rate` | number | **fraction** `0.0`–`1.0` (5xx / total over the recent window) | yes | `errorRate` |
| `timestamp` | string | ISO-8601 UTC, when the sample was taken | no | `recordedAt` (gateway receive time used if absent) |

Gateway behaviour (details in §4):

* `GET healthEndpoint` (default `/health`, timeout **1 500 ms**) decides health: any `2xx` passes, its body is
  not parsed. Non-2xx, timeout or connection error is a **health failure** (`consecutiveFailures += 1`).
* `GET metricsEndpoint` (timeout **2 000 ms**) is only called after a passing health check.
  Non-2xx, timeout or unparsable JSON means no sample this cycle; it is *not* a health failure.
* Each successful sample is stored raw as one `ServerMetricLog` row (kept 24 h) and folded into an exponential
  moving average (`0.7 × new + 0.3 × previous`); ml-engine scores the smoothed values.
* Out-of-range values are clamped into range; `NaN`/infinite values are treated as missing.
* `timestamp` is used only if within 5 minutes of the gateway clock.
* Alias field names are accepted when the standard name is absent (the standard name wins if both are sent):
  `cpu_usage_percent`, `memory_usage_percent`, `avg_response_time_ms`, `active_connections`. If `error_rate` is
  absent it is computed as `total_errors / total_requests` when both are present and `total_requests > 0`,
  otherwise it is `0.0`.

Java mirror: `backend-gateway/.../contract/BackendMetricsPayload.java`.

---

## 2. `POST /score` — `backend-gateway` ➜ `ml-engine`

`POST {ML_ENGINE_URL}/score` (default `http://127.0.0.1:8000/score`, timeout **1 500 ms**), one call per website
per poll cycle (every 5 s, or every 100 routed requests, whichever comes first).

### Request

```json
{
  "request_id": "9a8b7c6d-5e4f-4a3b-8c2d-1e0f9a8b7c6d",
  "website_id": "3f1c2a7e-7d0b-4a51-9b7e-0d6f1b2c3d4e",
  "routing_strategy": "AI_WEIGHTED",
  "servers": [
    {
      "server_id": "11111111-1111-1111-1111-111111111111",
      "server_name": "Server-1",
      "status": "HEALTHY",
      "consecutive_failures": 0,
      "current_score": 50.0,
      "metrics": {
        "cpu_usage": 37.5,
        "memory_usage": 61.2,
        "response_time_ms": 84.3,
        "active_requests": 12,
        "error_rate": 0.015,
        "recorded_at": "2026-12-08T10:15:30Z"
      },
      "history": [
        { "cpu_usage": 35.0, "memory_usage": 60.8, "response_time_ms": 80.1, "active_requests": 11,
          "error_rate": 0.0, "recorded_at": "2026-12-08T10:15:20Z" },
        { "cpu_usage": 38.2, "memory_usage": 61.0, "response_time_ms": 86.0, "active_requests": 12,
          "error_rate": 0.02, "recorded_at": "2026-12-08T10:15:25Z" }
      ]
    },
    {
      "server_id": "22222222-2222-2222-2222-222222222222",
      "server_name": "Server-2",
      "status": "DOWN",
      "consecutive_failures": 4,
      "current_score": 12.0,
      "metrics": null
    }
  ]
}
```

| Field | Type | Notes |
|---|---|---|
| `request_id` | UUID | Correlation id, echoed back |
| `website_id` | UUID | `Website.id` |
| `routing_strategy` | `"AI_WEIGHTED"` \| `"ROUND_ROBIN"` | Informational |
| `servers[]` | array, 1–256 items | Every backend of the website, routable or not |
| `servers[].server_id` | UUID | `BackendServer.id` |
| `servers[].server_name` | string | `BackendServer.serverName` |
| `servers[].status` | `HEALTHY` \| `DEGRADED` \| `DOWN` \| `CIRCUIT_OPEN` | Gateway's current view |
| `servers[].consecutive_failures` | integer `>= 0` | |
| `servers[].current_score` | number `0`–`100` | Current `BackendServer.aiScore` |
| `servers[].metrics` | object \| `null` | **EMA-smoothed** metrics (§1 fields, `timestamp` renamed `recorded_at`); `null`/absent if none or the server is unroutable |
| `servers[].history` | array, optional (v1.1) | Up to 5 recent **raw** samples, oldest first, for trend/anomaly detection; empty or absent for unroutable servers. Receivers must accept its absence |

### Response `200 OK`

```json
{
  "request_id": "9a8b7c6d-5e4f-4a3b-8c2d-1e0f9a8b7c6d",
  "website_id": "3f1c2a7e-7d0b-4a51-9b7e-0d6f1b2c3d4e",
  "model_version": "multifactor-0.2",
  "scored_at": "2026-12-08T10:15:31Z",
  "scores": [
    {
      "server_id": "11111111-1111-1111-1111-111111111111",
      "score": 78.42,
      "weight": 1.0,
      "recommended_status": "HEALTHY",
      "reason": "nominal"
    },
    {
      "server_id": "22222222-2222-2222-2222-222222222222",
      "score": 0.0,
      "weight": 0.0,
      "recommended_status": "DOWN",
      "reason": "server is DOWN"
    }
  ]
}
```

| Field | Type | Notes |
|---|---|---|
| `request_id`, `website_id` | UUID | Echoed from the request |
| `model_version` | string | Identifies the scorer/model that produced the scores |
| `scored_at` | timestamp | |
| `scores[]` | array | Exactly one entry per request server, matched by `server_id` |
| `scores[].score` | number `0.0`–`100.0` | Written to `BackendServer.aiScore` (higher = more capacity). Always `0.0` for `DOWN`/`CIRCUIT_OPEN` |
| `scores[].weight` | number `0.0`–`1.0` | Routing share: softmax over the scores of routable servers; sums to `1.0` across them. `0.0` for `DOWN`/`CIRCUIT_OPEN`; all `0.0` if none is routable |
| `scores[].recommended_status` | status enum | Advisory; the gateway's health checks / circuit breaker stay authoritative for `DOWN` / `CIRCUIT_OPEN` |
| `scores[].reason` | string \| absent | Human-readable explanation for the dashboard |

### Errors and fallback

* `422` — request failed validation (FastAPI error body `{"detail": [...]}`).
* Unreachable, `5xx`, timeout (`smartlb.ml-engine.timeout`, default `1500ms`) or malformed body ⇒ the gateway
  scores the pool with its deterministic **local fallback** (CPU / latency / error rate, same overload decay;
  `model_version` `gateway-fallback-1`), so routing never breaks. One warning is logged per outage.
* A server missing from an otherwise valid response is scored by the local fallback.
* A score outside `0`–`100` is clamped by the gateway (`BackendServer#setAiScore`).

Java mirrors: `backend-gateway/.../contract/ScoreRequest.java`, `ScoreResponse.java`.
Python mirror: `ml-engine/app/schemas.py`.

---

## 3. Gateway REST error body (all `/api/**` errors)

```json
{
  "timestamp": "2026-12-08T10:15:30.123Z",
  "status": 400,
  "error": "Bad Request",
  "message": "Validation failed",
  "path": "/api/auth/register",
  "fieldErrors": { "email": "must be a well-formed email address" }
}
```

`fieldErrors` is present only for validation failures.

---

## 4. Health state machine (gateway)

Applied to each backend once per poll cycle; `failure-threshold` defaults to 3.

| Current status | `/health` result | New status | Effect |
|---|---|---|---|
| `HEALTHY` / `DEGRADED` | 2xx | from scoring | `consecutiveFailures = 0`; ml-engine's `recommended_status` picks `HEALTHY` or `DEGRADED` |
| `HEALTHY` / `DEGRADED` | failure, count < 3 | `DEGRADED` | still routable, score penalized by failures |
| `HEALTHY` / `DEGRADED` | failure, count ≥ 3 | `CIRCUIT_OPEN` | `aiScore = 0`, `/metrics` no longer polled |
| `CIRCUIT_OPEN` / `DOWN` | failure | unchanged | recovery probe each cycle, `aiScore = 0` |
| `CIRCUIT_OPEN` / `DOWN` | 2xx | `HEALTHY` | `consecutiveFailures = 0`, smoothing restarts, `/metrics` polled the same cycle |

The reverse proxy feeds the same machine with **passive failures** (§5): a failed forward counts exactly like a
failed health check, so 3 in a row (checks and requests combined) open the circuit.

`lastCheckedAt` is set on every probe. ml-engine never moves a server into or out of `DOWN`/`CIRCUIT_OPEN`.


---

## 5. Reverse proxy (end-user traffic)

Every request to the gateway whose path is **not** `/api/**`, `/actuator/**` or `/h2-console/**`, with method
`GET`, `POST`, `PUT`, `DELETE`, `PATCH`, `HEAD` or `OPTIONS`, is proxied. No JWT is needed or inspected; the
client's own `Authorization` header is passed to the backend untouched.

### Resolution

1. `Host` header → lower-case, `:port` and trailing `.` removed (`Sample-CLG.local:8080` → `sample-clg.local`).
2. Match an **active** `Website.domainHost`. None ⇒ `404` with the §3 error body,
   `"message": "No active website registered for host: <host>"`.
3. Candidates = servers with `status` `HEALTHY`/`DEGRADED` and `aiScore > 0` (if every routable server has
   score 0, they share traffic evenly). No routable server ⇒ `503`, `"message": "No healthy backend servers available"`.

### Selection

| `routingStrategy` | First attempt | Retry target |
|---|---|---|
| `AI_WEIGHTED` | Weighted random, P(server) = `aiScore / Σ aiScore` | Highest `aiScore` among the other candidates |
| `ROUND_ROBIN` | Per-website atomic cursor over candidates sorted by `serverName` | Next candidate in that order |

Each routed request calls `MetricCollectionCoordinator.recordRoutedRequest(websiteId)` once (100 ⇒ extra poll cycle).

### Forwarding

* Upstream URL: `server.baseUrl + rawPath + ("?" + rawQuery)`; method, headers and body forwarded as received.
  Hop-by-hop headers (`Connection`, `Keep-Alive`, `Transfer-Encoding`, `TE`, `Upgrade`, `Proxy-*`, `Trailer`,
  `Host`, `Content-Length`, `Expect`), plus any header named in `Connection`, are not copied, in either direction.
  The backend's `Content-Length`/`Transfer-Encoding` are not copied either: the gateway frames the response body
  itself. Redirects are returned to the client, not followed.
* Added upstream: `X-Forwarded-For` (client IP appended to any existing value), `X-Forwarded-Host` (original
  `Host`, with port), `X-Forwarded-Proto` (`http`/`https`).
* Limits (`smartlb.proxy.*`): connect timeout `2s`, read timeout `30s` (until response headers), request body
  up to `10 MiB` (`PROXY_MAX_REQUEST_BODY`; buffered so a retry can replay it; larger ⇒ `413`). The response
  body is streamed.

### 5.1 Backend URL policy (SSRF guard)

`BackendServer.baseUrl` hosts are resolved and every address is checked when a server is created or its `baseUrl`
changes, and again before every health/metrics probe and every forward.

| Addresses | `allow-private-backends=true` (dev, tests) | `false` (`postgres` profile) |
|---|---|---|
| `169.254.0.0/16`, `fd00:ec2::254` (cloud metadata), incl. IPv4-mapped forms | blocked | blocked |
| `127.0.0.0/8`, `::1`, `0.0.0.0/8`, `::`, `fe80::/10`, `10/8`, `172.16/12`, `192.168/16`, `fc00::/7`, `fec0::/10` | allowed | blocked |
| everything else | allowed | allowed |

* At registration a blocked URL is `400` with `fieldErrors.baseUrl` (§3). A host name that does not resolve yet is
  accepted.
* At probe time a blocked URL is a health failure (`"blocked by backend URL policy: ..."`); at forward time it is a
  failed attempt (passive failure + retry), so a DNS record re-pointed at a blocked address never receives a request.

### Failure handling

A **failed attempt** is a connection error, a timeout, or a backend answer `502`, `503` or `504`. It records a
passive failure on that server (`consecutiveFailures + 1`, `DEGRADED`, `CIRCUIT_OPEN` + `aiScore = 0` at 3) and the
request is **retried once** on the retry target above. The client gets the retry's response. If the retry also
fails: its `502`/`503`/`504` response is passed through, or for an I/O failure the gateway answers `502`
`"Backend server unavailable"` (`504` `"Backend server timed out"` for a timeout). Other statuses (including
`500`) are returned as-is, without retry.

### Response headers added for the client

| Header | Value |
|---|---|
| `X-SmartLB-Website` | `Website.name` |
| `X-SmartLB-Target-Server` | `serverName` of the server that produced the response (the retry target after a retry) |
| `X-SmartLB-Server-Score` | that server's `aiScore` at routing time, rounded to 2 decimals, e.g. `85.95` |
| `X-SmartLB-Retried` | `true`, only when the first attempt failed and the request was retried |

Backend headers named `X-SmartLB-*` are dropped so they cannot spoof these.

---

## 6. `GET /api/websites/{websiteId}/traffic` (dashboard)

JWT required, tenant-scoped (another customer's id ⇒ `404`). Like the rest of the management API, camelCase.
Counters are in memory, per gateway process, since `since` (first request after start; `null` if none yet).

```json
{
  "websiteId": "3f1c2a7e-7d0b-4a51-9b7e-0d6f1b2c3d4e",
  "websiteName": "sample_clg",
  "domainHost": "sample-clg.local",
  "routingStrategy": "AI_WEIGHTED",
  "since": "2026-12-08T10:15:30Z",
  "totalRequests": 62,
  "successfulResponses": 61,
  "failedResponses": 1,
  "retriedRequests": 2,
  "totalRoutedAttempts": 64,
  "servers": [
    { "serverId": "11111111-1111-1111-1111-111111111111", "serverName": "Server-1", "status": "HEALTHY",
      "aiScore": 85.95, "routedRequests": 40, "failedAttempts": 0, "percentage": 62.5 }
  ]
}
```

| Field | Meaning |
|---|---|
| `totalRequests` | Requests whose `Host` matched this website (including `503` no-backend answers) |
| `successfulResponses` / `failedResponses` | Final status sent to the client `< 500` / `>= 500` |
| `retriedRequests` | Requests whose first attempt failed and were retried |
| `totalRoutedAttempts` | Σ `servers[].routedRequests` (a retried request counts on both servers) |
| `servers[]` | Every current server of the website, sorted by `serverName`, zeros included |
| `servers[].routedRequests` | Forward attempts sent to the server |
| `servers[].failedAttempts` | Of those, connection errors / timeouts / `502`–`504` |
| `servers[].percentage` | `routedRequests / totalRoutedAttempts × 100`, 2 decimals (`0` when no traffic) |
