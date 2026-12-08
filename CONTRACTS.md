# SmartLB-AI — Locked Shared JSON Contracts

**Status: LOCKED (v1.1).** Every component (backend servers, `backend-gateway`, `ml-engine`, dashboard) codes against
these shapes. A breaking change requires a new version section here, not an in-place edit.

| Version | Change |
|---|---|
| v1 | Initial contracts |
| v1.1 | Additive: optional `servers[].history` in `POST /score`; gateway timeouts and the health state machine (§4) documented |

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

`lastCheckedAt` is set on every probe. ml-engine never moves a server into or out of `DOWN`/`CIRCUIT_OPEN`.
