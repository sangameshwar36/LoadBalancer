# SmartLB-AI — Locked Shared JSON Contracts

**Status: LOCKED (v1).** Every component (backend servers, `backend-gateway`, `ml-engine`, dashboard) codes against
these shapes. A breaking change requires a new version section here, not an in-place edit.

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

Gateway behaviour:

* Non-2xx, timeout, connection error or unparsable JSON ⇒ the poll **fails**:
  `consecutiveFailures += 1`, no metric row is written.
* A successful poll resets `consecutiveFailures` to `0` and writes one `ServerMetricLog` row.
* Out-of-range values are clamped into range before storage.
* `healthEndpoint` (default `/health`) only needs to return any `2xx`; its body is not parsed.

Java mirror: `backend-gateway/.../contract/BackendMetricsPayload.java`.

---

## 2. `POST /score` — `backend-gateway` ➜ `ml-engine`

`POST {ML_ENGINE_URL}/score` (default `http://127.0.0.1:8000/score`), one call per website per scoring cycle.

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
      }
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
| `servers[].metrics` | object \| `null` | Latest sample (§1 fields, `timestamp` renamed `recorded_at`); `null` if none |

### Response `200 OK`

```json
{
  "request_id": "9a8b7c6d-5e4f-4a3b-8c2d-1e0f9a8b7c6d",
  "website_id": "3f1c2a7e-7d0b-4a51-9b7e-0d6f1b2c3d4e",
  "model_version": "heuristic-stub-0.1",
  "scored_at": "2026-12-08T10:15:31Z",
  "scores": [
    {
      "server_id": "11111111-1111-1111-1111-111111111111",
      "score": 78.42,
      "weight": 1.0,
      "recommended_status": "HEALTHY",
      "reason": "heuristic"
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
| `scores[].score` | number `0.0`–`100.0` | Written to `BackendServer.aiScore` (higher = more capacity) |
| `scores[].weight` | number `0.0`–`1.0` | `score / Σscores`; sums to `1.0` (or all `0` if every score is `0`) |
| `scores[].recommended_status` | status enum | Advisory; the gateway's health checks / circuit breaker stay authoritative for `DOWN` / `CIRCUIT_OPEN` |
| `scores[].reason` | string \| absent | Human-readable explanation for the dashboard |

### Errors and fallback

* `422` — request failed validation (FastAPI error body `{"detail": [...]}`).
* `5xx` / timeout (gateway default `500ms`, `smartlb.ml-engine.timeout`) ⇒ the gateway **keeps the previous
  `aiScore` values** and, if scores are stale, routes that website `ROUND_ROBIN` across routable servers.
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
