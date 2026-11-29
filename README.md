# DevRelay

**Reliable API workflows, without the glue code.**

Most integrations are a chain of HTTP calls: charge the card, reserve the stock, book the courier, send the email.
Each one can time out, rate-limit you or fall over halfway through. DevRelay runs that chain for you and makes it
dependable:

- **Retries that know what is safe.** Exponential or fixed backoff with jitter, `Retry-After` honoured, 4xx never
  retried, and a call that timed out after it was sent is flagged instead of blindly repeated.
- **Compensation.** When a critical step finally fails, the steps that already succeeded are undone in reverse
  order: the refund goes out, the stock is released.
- **Idempotency end to end.** Webhooks are de-duplicated on a key you choose, and every outbound call carries an
  `Idempotency-Key` so a retry never charges a customer twice.
- **Replay.** A failed execution resumes at the step that broke, reusing the outputs of the steps that worked.
- **Live debugger.** Watch every execution, step and attempt as it happens: request, response, timing and outcome,
  with secrets masked.

Workflows are plain JSON, versioned, and triggered by signed webhooks.

## Repository layout

| Folder              | What it is                                                                 |
|---------------------|----------------------------------------------------------------------------|
| `engine/`           | The workflow engine (Spring WebFlux, R2DBC/PostgreSQL, Redis)              |
| `mock-apis/`        | Fake payments, inventory, shipping and email APIs with switchable failures |
| `ui/`               | The live debugger (React + Vite)                                           |
| `infra/`            | Prometheus scrape config and Grafana provisioning                          |
| `docker-compose.yml`| PostgreSQL, Redis, Prometheus, Grafana                                     |
| `requests.http`     | Ready-made calls for every endpoint                                        |

## How to run

Prerequisites: Java 21, Maven 3.9+, Node 20+, Docker.

```bash
# 1. Infrastructure (PostgreSQL, Redis, Prometheus, Grafana)
docker compose up -d
docker compose ps          # wait until everything is "healthy"

# 2. Mock downstream APIs
mvn -f mock-apis/pom.xml spring-boot:run

# 3. Engine (in a second terminal)
mvn -f engine/pom.xml spring-boot:run

# 4. UI (in a third terminal)
cd ui
npm install
npm run dev
```

Open http://localhost:5174. The engine expects the header `X-Api-Key: dev-key-123` on `/api/**`
(set `devrelay.api-key` to change it).

Build and test everything Java at once with `mvn clean verify` from the repository root.

Stop the infrastructure with `docker compose down` (add `-v` to also delete the database and Grafana volumes).

## Ports

| Component       | Address                                   |
|-----------------|-------------------------------------------|
| Engine          | http://localhost:8098                     |
| Mock APIs       | http://localhost:8099                     |
| UI (Vite dev)   | http://localhost:5174                     |
| PostgreSQL 16   | localhost:5434 (db/user/password `devrelay`) |
| Redis 7         | localhost:6382                            |
| Prometheus      | http://localhost:9095                     |
| Grafana         | http://localhost:3002 (admin / admin)     |

Prometheus scrapes `/actuator/prometheus` on the engine and the mock APIs; Grafana comes with Prometheus already
set up as its data source.

## Mock APIs

The mock services keep everything in memory and honour `Idempotency-Key`: a repeated key gets the first response
back (with `Idempotent-Replayed: true`) and the effect is not applied again. Each call has 50–150 ms of artificial
latency.

Switch a service's behaviour with `POST /admin/behaviour {"service": "...", "mode": "...", "failureRate": 0.3}`:

| Mode         | Effect                                                                               |
|--------------|--------------------------------------------------------------------------------------|
| `NORMAL`     | Answers normally                                                                     |
| `FAIL`       | Always 500, nothing is applied                                                       |
| `FLAKY`      | 500 with probability `failureRate` (default 0.5), nothing is applied on failure       |
| `TIMEOUT`    | The effect **is** applied, then no answer for 60 s: the classic "did it go through?" |
| `RATE_LIMIT` | Always 429 with `Retry-After: 2`                                                     |

Services: `payments`, `inventory`, `shipping`, `email`. `GET /admin/ledger` shows every charge, refund,
reservation, release and shipment plus `duplicatesPrevented`; `POST /admin/reset` wipes it all.

## Demo in 3 minutes

Everything below is in `requests.http`; run the requests from your editor or copy them into curl.

1. **Create the workflow.** Run *Create a workflow*. Copy `id` and `webhookSecret` from the response into the
   `@workflowId` and `@webhookSecret` variables at the top of `requests.http`. Store the payment key with
   *Store a secret*.
2. **Send webhooks.** Run *Fire the webhook*. The execution appears in the UI and walks through payment,
   inventory, shipping and email. Fire the same body again: the engine answers `duplicate: true` and nothing runs
   twice. Change `orderId` and fire a few more.
3. **Break inventory.** Run *Break inventory* (`inventory` → `FAIL`) and fire a webhook with a new `orderId`.
   In the UI, watch the inventory step retry with growing back-off, then give up.
4. **Watch compensation.** Because inventory is critical, the engine undoes what already happened: the payment is
   refunded. Open *Ledger* on the mock APIs: the charge now has a matching refund. Try `payments` → `TIMEOUT`
   too: the engine times out, retries with the same key, and once you heal payments the ledger shows a single
   charge and `duplicatesPrevented` going up.
5. **Replay.** Heal inventory (*Heal a service*), then press **Replay** on a failed execution in the UI (or run
   *Replay*). It resumes at the step that broke, reusing the earlier outputs, and finishes `SUCCEEDED`.

Open Grafana at http://localhost:3002 to see retries, latency and throughput while you do this.

---

© DevRelay. All rights reserved.
