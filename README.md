# Tomato Live

Backend for food delivery in one city: it takes orders, finds the nearest free rider within seconds, and shows the customer the rider moving live with an ETA. An order never goes to two riders, and a rider never gets more orders than they can carry.

**Built with** Java 21, Spring Boot 4, Postgres 16, Redis 7, Spring AI with Groq, and a load simulator in Go.

**API docs:** Swagger UI at `/docs`, OpenAPI spec at `/docs/openapi.json`

## Feature status

| Requirement | Status |
|---|---|
| M1 Auth, roles, validation, one error format | Done |
| M2 Order state machine, idempotent creation | Done |
| M3 Rider locations, offline after 60 s | Done |
| M4 Dispatch, 30 s offers, safe in parallel | Done |
| M5 Live tracking with ETA | Done (SSE) |
| M6 Signed payment webhook | Done |
| M7 AI support and delay reasons | Done |
| G1 Race tests | Done |
| G2 Simulator | Done: `sim/`, 100 riders and 300 orders by default |
| Bonus: batching, surge, rate limiting | Done |
| Frontend | Not built (optional) |

## Results

Our simulator ran 300 orders with 100 moving riders in 2 minutes, on a laptop. Some riders ignored or declined offers on purpose.

| | Result |
|---|---|
| Orders delivered | **300 of 300** |
| Orders given to two riders | **0** |
| Riders over capacity | **0** |
| Food ready → first rider asked | 34.5 ms (p95) |
| Location ping | 5 ms (p95) |
| Rider ping → customer's map | 5 ms (p95) |
| Late accepts refused | 23 of 23 |
| Orders batched onto a rider's existing trip | 42 |

Behind it are 675 unit tests and 342 integration tests against real Postgres and Redis, including races between accepting, expiring and cancelling an offer.

## Architecture

![Clients call one Spring Boot app; Postgres holds the orders, Redis the positions, queue and live updates](docs/architecture.svg)

When the restaurant marks an order READY, the API only queues a job. A worker finds the nearest free rider and makes an offer that lasts 30 seconds. Every rider ping updates Redis and goes straight to the customers following that rider.

The offer flow step by step, the order states, the data model and the tradeoffs are in [ARCHITECTURE.md](ARCHITECTURE.md).

## Three hard questions

### How do you prevent double assignment?

The database guarantees it, so it holds with any number of workers.

- A rider's slot is **reserved when the offer is made**, not when it is accepted. A database check refuses any rider whose orders plus open offers exceed their capacity.
- Unique indexes allow **one open and one accepted offer per order**.
- Accepting locks the order, and sets its rider only if it has none.

`GET /api/admin/invariants` counts violations live. Both numbers must always be 0.

### What happens when a rider accepts after the timeout?

They get `409 OFFER_EXPIRED`. The accept succeeds only if the offer is still open and not expired **by the database clock**, so a rider's phone clock does not matter. If the accept and the expiry happen at the same moment, only one of them can win. The rider's slot is freed and the next rider is asked.

### How do location writes scale?

A ping is **one Redis script and never touches Postgres**. That single call updates the position, marks the rider online and publishes to the orders they carry. 5,000 riders pinging every 5 seconds are about 1,000 small in-memory writes per second. For more cities, the positions can be split into one Redis key per city.

## Features

- **Orders:** repeating a request with the same `Idempotency-Key` returns the same order. Only legal status changes are accepted.
- **Payments:** the webhook signature is checked on the raw body. Forged events and events older than 5 minutes get 401. A repeated event returns `duplicate: true` and changes nothing.
- **Presence:** a rider who stays silent for 60 seconds goes offline and gets no more offers.
- **Live tracking:** a stream of server-sent events (`snapshot`, `status`, `assigned`, `location`, `eta`). The ETA follows the rider's real speed.
- **AI support:** answers "where is my order?" and "why is it late?" by calling tools tied to that one order. Each answer is checked against the real status, times and delay reasons. If it does not match, or the AI is down, the customer gets a standard answer built from the same data.
- **Delay reasons for ops:** ten fixed rules, such as slow kitchen, no free rider or rider stopped moving.
- **When things fail:** if Redis is down, pings are refused quickly with a time to retry, and waiting orders are picked up again once it is back.

### Bonus

| Feature | What it does | Where to see it |
|---|---|---|
| Batching | Prefers a rider already going the same way | `batched` and `batch_with` in the offer |
| Surge-aware assignment | Busy areas search farther, batch more and raise the delivery fee, up to 1.5× | `GET /api/admin/surge`, `surge_multiplier` in the order |
| Rate limiting | Limits orders, pings and AI questions per user | `X-RateLimit-*` headers, 429 `RATE_LIMITED` |

## API

| Endpoint | Who | What |
|---|---|---|
| `POST /api/orders` | Customer | Place an order, with an `Idempotency-Key` header |
| `GET /api/orders/{id}` | People in the order | Status, total, ETA and timeline |
| `POST /api/orders/{id}/status` | Depends on the step | Move the order on |
| `GET /api/orders/{id}/track` | People in the order | Live stream (SSE); the token may be sent as `?access_token=` |
| `POST /api/riders/{id}/location` | Rider | Send a position |
| `GET /api/riders/{id}/offers` | Rider | Open offers |
| `POST /api/riders/{id}/offers/{offerId}/accept` or `/decline` | Rider | Answer an offer |
| `POST /api/payments/webhook` | Payment provider | Signed payment result |
| `POST /api/support/ask` | Customer | Ask about an order |
| `GET /api/orders/{id}/delay`, `GET /api/admin/delays` | Admin | Why orders are late |
| `GET /api/admin/riders`, `/invariants`, `/surge`, `/metrics` | Admin | Operations |
| `POST /api/eval/actors` | Test hook | Create riders, restaurants and customers |

Every error has the same shape:

```json
{"error": {"code": "OFFER_EXPIRED", "message": "...", "details": {}, "request_id": "..."}}
```

## Test logins

- **Customers, restaurants and riders:** `POST /api/eval/actors` creates them and returns a token for each:

  ```json
  {"riders": 2, "restaurants": 1, "customers": 1, "near": {"lat": 12.97, "lng": 77.59}, "rider_capacity": 2}
  ```
- **Admin:** `POST /api/auth/login` returns the token.

  | | Email | Password |
  |---|---|---|
  | Live | `admin@tomato.local` | `tomato-demo-admin` |
  | Local | `admin@tomato.local` | `admin123` |

In Swagger, click **Authorize** and paste the token. The live server holds demo data only.

## Setup

Needs Java 21, Maven and Docker.

```bash
cp .env.example backend/.env        # optional: add a Groq key for AI answers
docker compose up -d                # Postgres and Redis
cd backend && mvn spring-boot:run -Dspring-boot.run.profiles=local
```

The app runs on `http://localhost:8080`. The local profile starts with an empty database every time.

| Check | Command |
|---|---|
| All tests | `cd backend && mvn verify` |
| API check, step by step | `scripts/smoke.sh` |
| Simulator (needs Go) | `cd sim && go run .` |

To run it on an Ubuntu server with HTTPS: `sudo deploy/setup.sh`.

## AI usage log

This project was built with **Claude Code** (Anthropic). It wrote most of the code, tests and documents; I set the direction, made the decisions and ran the checks.

| Step | What the AI did | What I did |
|---|---|---|
| Planning | Drafted the requirements and the build order | Chose the stack, the scope and a local-first, step-by-step order |
| Backend and tests | Wrote the code and tests for each step | Tested each step and decided when it was ready to commit |
| Review | Separate QA and code review agents looked for gaps, which were then fixed | Asked for the reviews and approved the changes |
| Dispatch | Proposed asking several riders after 10 s | Kept to the brief: one rider at a time, 30 s each |
| AI support | Built the tools and the answer check | Chose Spring AI, an off-topic rule and an ETA in every answer |
| Simulator, scripts, deployment files, docs | Wrote them | Ran the simulator and the API checks |

In the product itself, a Groq model (`openai/gpt-oss-120b`) writes the support answers. It can call four read-only tools: `get_order_status`, `get_order_timeline`, `get_rider_location_and_eta` and `get_delay_analysis`.

## Code

- `backend/`: the Spring Boot app, one package per module
- `sim/`: the Go simulator with customers, restaurants and moving riders
- `scripts/`: end-to-end checks of the API
- `deploy/`: production setup for one server
