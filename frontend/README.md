# SmartLB-AI — Frontend Dashboard (placeholder)

The Vite + React dashboard is scaffolded in a later prompt. It will:

* log in through `POST /api/auth/login` on `backend-gateway` (`http://localhost:8080`) and keep the JWT in memory,
* send `Authorization: Bearer <token>` on every `/api/**` call,
* run on the Vite dev server at `http://localhost:5173` (already allowed by the gateway's CORS config,
  `smartlb.cors.allowed-origins`).

API error bodies follow CONTRACTS.md §3.
