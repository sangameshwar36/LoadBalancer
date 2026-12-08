# SmartLB-AI

Multi-tenant, AI-powered **Load-Balancer-as-a-Service**. Customers sign in, register websites (matched by
`Host` header), attach a pool of backend servers to each, and an ML scoring engine weights traffic using live
server metrics.

| Component | Stack | Port | Status |
|---|---|---|---|
| `backend-gateway/` | Java 17, Spring Boot 3.3, Spring Security + JWT, JPA (H2 file DB / PostgreSQL) | `8080` | Auth + data model (Prompt 1) |
| `ml-engine/` | Python 3.11, FastAPI | `8000` | `/health` + heuristic `/score` stub |
| `frontend/` | Vite + React (later) | `5173` | Placeholder |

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
│       │   ├── common/exception/     # ApiError, GlobalExceptionHandler, ApiException subclasses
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
└── frontend/README.md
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
| `CORS_ALLOWED_ORIGINS` | `http://localhost:5173` | Dashboard origin(s) |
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

### Security rules

| Path | Access |
|---|---|
| `POST /api/auth/register`, `POST /api/auth/login`, `/actuator/health` | public |
| `/api/admin/**` | `ADMIN` role |
| `/api/**` | any valid JWT |
| `/actuator/**` (other) | `ADMIN` role |
| everything else | public; reserved for the Host-header reverse proxy (Prompt 4) |

Tokens are HS256, `sub` = customer UUID, plus `email`, `role`, `iss=smartlb-gateway`. Each request re-loads the
customer, so a deleted account's token stops working at once.

### Tests

```bash
cd backend-gateway && mvn test
```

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
