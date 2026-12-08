# SmartLB-AI — Customer Dashboard

Vite + React 19 + TypeScript + Tailwind CSS 4 (charts: Recharts). Dev server on **port 5173**, talking to
`backend-gateway` at **`http://localhost:8080`** (override with `VITE_API_BASE_URL`, see `.env.example`).

| Route | Page |
|---|---|
| `/login`, `/register` | Sign in / create an account (`POST /api/auth/login`, `POST /api/auth/register`) |
| `/dashboard` | My websites: name, domain host, routing strategy, healthy / total servers, active state; register and delete websites |
| `/websites/:websiteId` | Load balancer console: strategy and active toggles, **Poll & rescore now**, live server pool (refreshes every 5 s), add / remove servers, traffic share chart, response-time and AI-score history charts |
| `/admin` | **Admin Console** (`ADMIN` role only, linked in the top bar): platform KPI cards (tenants, websites, servers, healthy / unhealthy, routed traffic) and an explorer of every tenant's backend servers, grouped by tenant and domain, searchable and filterable by tenant and status. Refreshes every 10 s. Local dev admin: `superadmin@smartlb.local` / `AdminChangeMe123!` |

The JWT is kept in `localStorage` (`smartlb.token`) and sent as `Authorization: Bearer <token>` on every API
call. The account's `role` (from `customer.role` in the login/register response) is kept with it; a `CUSTOMER`
opening `/admin` is sent back to `/dashboard`, and the gateway answers `403` on `/api/admin/**` anyway. Any `401` from an authenticated call clears it and returns to `/login`. Error messages and per-field
validation errors come from the gateway's error body (CONTRACTS.md §3).

Empty states and outages:

* A website with **0 servers** is flagged "No servers yet" in the list, and its console explains that visitors get
  `503` until a server is added. A pool where every server is down or circuit-open shows a red warning.
* Adding or removing a server, or registering a website, confirms with a toast (bottom right).
* If `backend-gateway` is unreachable (network error, or `502`/`503`/`504` from a proxy in front of it), an amber
  banner appears under the header, the last data stays on screen, and the dashboard re-checks
  `/actuator/health` every 5 s (or on **Retry now**). When the gateway is back the banner disappears and a
  "Reconnected" toast confirms it.

## Run it

Requires Node.js 20.19+ (or 22.12+) and npm.

```bash
cd frontend
npm install
npm run dev          # http://localhost:5173
```

Other scripts:

```bash
npm test             # vitest (API client, 401 handling, auth flow, badges, history bucketing)
npm run typecheck    # tsc -b
npm run build        # type-check + production bundle in dist/
npm run preview      # serve dist/ on 5173
```

CORS: `backend-gateway` allows `http://localhost:5173` and `http://127.0.0.1:5173` on `/api/**` by default
(`CorsConfig`, `smartlb.cors.allowed-origins`). For another origin, start the gateway with e.g.
`CORS_ALLOWED_ORIGINS=http://localhost:5173,http://my-host:5173`.

## Walkthrough: watch `sample_clg` live

1. Start the stack, each in its own terminal from the repository root:

   ```bash
   cd ml-engine && source .venv/bin/activate && uvicorn app.main:app --host 127.0.0.1 --port 8000
   ```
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
   ```bash
   cd frontend && npm install && npm run dev
   ```

2. Open <http://localhost:5173>. You land on `/login`.
   * If `admin@sample-clg.local` doesn't exist yet, click **Create an account**: name `Sample College`, email
     `admin@sample-clg.local`, password `ChangeMe123!`.
   * Otherwise sign in with that email and password.

3. On **My websites**, if `sample_clg` isn't listed, click **+ Register website**: name `sample_clg`, domain
   host `sample-clg.local`, **AI weighted**. You're taken to its console.
   (If you registered it with curl as in the root README, it is already listed; click it.)

4. In **Add backend server**, add the three demo servers (the name defaults to `Server-N`):
   `http://127.0.0.1:9001`, `http://127.0.0.1:9002`, `http://127.0.0.1:9003`, keeping `/health` and `/metrics`.

5. Click **Poll & rescore now**. The line under the header reports the cycle (servers polled, healthy /
   degraded / unavailable, model version); the pool table shows each server's status, AI score bar, CPU,
   memory, response time, error rate and consecutive failures, and keeps refreshing every 5 seconds.

6. Send traffic through the gateway so the traffic chart fills in:

   ```bash
   for i in $(seq 1 100); do curl -s -o /dev/null -H 'Host: sample-clg.local' http://localhost:8080/departments; done
   ```

7. Make the servers misbehave and watch the console react within a few cycles:

   ```bash
   curl -s -X POST "http://127.0.0.1:9002/simulate/cpu?percent=90"     # Server-2: score drops, Degraded, less traffic
   curl -s -X POST "http://127.0.0.1:9003/simulate/health?up=false"   # Server-3: failures climb, Circuit open after 3
   curl -s -X POST "http://127.0.0.1:9003/simulate/reset"             # Server-3 recovers to Healthy
   ```

   The **AI score** history chart shows Server-2's score falling; **Traffic share by server** shifts toward the
   healthy servers. Switch to **Round robin** in the header to spread traffic evenly again, or toggle
   **Active** off to pause the website (the gateway answers `404` for `sample-clg.local` while paused).
