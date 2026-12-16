# Log Anomaly Scoring

Submit a batch of structured application logs for one logical service, then retrieve its score when processing completes. Scoring compares error rate, mean duration and event-type frequencies with a deterministic baseline. Each result includes a score from 0 to 100 and up to five event types with the largest frequency deviations.

## Services

| Service | Responsibility |
| --- | --- |
| `gateway-service` | Serves the Pebble GUI and public REST API, then routes requests over HTTP. |
| `resource-service` | Owns the H2 batch database, recent-batch listings, status transitions and results. |
| `workflow-service` | Coordinates submissions and publishes batch IDs to RabbitMQ with publisher confirms. |
| `processing-service` | Consumes work, scores batches in a bounded executor and writes outcomes over HTTP. |
| `auxiliary-service` | Computes a deterministic baseline per service ID with configurable delay and concurrency. |
| `intake-service` | Validates the batch and individual event lines before forwarding valid submissions for persistence. |

`common` holds the shared wire types and HTTP/tracing support. `benchmark-tools` runs the JMH benchmark. Both are Maven modules.

## Use cases

| # | Use case | Type | Gateway endpoint | Services involved |
|---|---|---|---|---|
| UC1 | **Look up a service overview** | Synchronous | `GET /api/services/{serviceId}/overview` | gateway, resource, auxiliary |
| UC2 | **Check a batch status** | Synchronous | `GET /api/batches/{id}` | gateway, workflow, resource |
| UC3 | **Submit a batch for scoring** | Asynchronous (RabbitMQ) | `POST /api/batches` → `202 Accepted`, then poll the `Location` URL with UC2 | gateway, workflow, intake, resource, RabbitMQ, processing, auxiliary |

- **UC1 — Look up a service overview (synchronous).** The gateway asks the resource service for up to 50 recent batches and the expected baseline. The resource service makes a synchronous HTTP call to the auxiliary service.
- **UC2 — Check a batch status (synchronous).** The gateway asks the workflow service for the batch, and the workflow service reads it from the resource service. The response includes the current state, original logs and any result.
- **UC3 — Submit a batch for scoring (asynchronous).** The gateway forwards the request to the workflow service, which asks the intake service to validate and store it. The workflow service marks the batch queued and publishes a work message. The submission returns HTTP 202 after the broker confirms publication. The processing service reads the batch and its baseline over HTTP, scores it, and stores the outcome. Refresh the status page to see the latest state.

In UC3, batches move through `SUBMITTED`, `QUEUED`, `PROCESSING` and `COMPLETED`. If publication or processing fails, the terminal state is `FAILED`. If the worker pool and its local queue are full when a new delivery arrives, the terminal state is `REJECTED`. Invalid input returns HTTP 400 before the batch is stored. The broker message carries the batch ID and trace context. Processing acknowledges the message after persisting the outcome.

In UC3, state changes are conditional on the previous state. If persisting an outcome fails, the consumer requeues the delivery, and a redelivery can resume a batch in `PROCESSING`. The database update and broker publish are separate operations. A workflow process that stops between them can leave a batch in `SUBMITTED` or `QUEUED`.

## Start the application

Install Docker with Docker Compose v2. Run this command from the project directory.

```sh
docker compose up --build
```

| Site | URL | Credentials |
| --- | --- | --- |
| Web GUI and REST API | http://localhost:8080 | — |
| Grafana | http://localhost:3000 | `admin` / `anomaly-local` |
| RabbitMQ management UI | http://localhost:15672 | `anomaly` / `anomaly-local` |

The published ports bind to loopback. Batch records and broker state persist in named volumes. The JMH runner and the k6 benchmark are launched separately.

If another process owns port 8080, run
`GATEWAY_HOST_PORT=8081 docker compose up --build` and open
http://127.0.0.1:8081. Use that port for host-side health checks and tests.

## Run the use cases in the browser

Start the application and open http://localhost:8080. If you changed
`GATEWAY_HOST_PORT`, use that port instead. Run the steps in this order to
create a batch you can look up, even on a fresh installation. The walkthrough
runs UC3, UC2 and UC1 in that order.

1. **UC3 — Submit a batch for scoring.** On the home page, click **Submit a log
   batch**. Enter `checkout` as the service ID and paste these two events
   into the log field, one per line.

   ```text
   2026-01-15T10:00:00Z,INFO,request,42
   2026-01-15T10:00:01Z,ERROR,timeout,350
   ```

   Click **Submit for scoring**. The app opens the **Batch status** page (UC2).
   Copy the batch UUID shown at the top (the UUID uses the standard hexadecimal format, e.g., *2cddefbc-6d4c-4ba7-bedb-14ad29a5e887*). Scoring runs in the background,
   so the batch may still be queued or processing when the page loads.
2. **UC2 — Check a batch status.** Return to the home page, paste the UUID under
   **Find a batch**, and click **View status**. Use **Refresh status** until
   the batch reaches `COMPLETED`. The **Anomaly result** section shows
   the score, and **Submitted events** shows the original input.
3. **UC1 — Look up a service overview.** On the home page, enter `checkout` under
   **Look up a service** and click **View overview**. The page shows the
   baseline and recent batches for that service. Click the new batch UUID
   in the table to reopen its status page (UC2).

The browser uses `GET /submit` and `POST /submit` for UC3, `GET /lookup?id={id}` and `GET /batches/{id}` for UC2, and `GET /batches?serviceId={serviceId}` for UC1.

## REST examples

An event line uses `timestamp,severity,type,durationMs`. Timestamps use ISO-8601, severity is one of `DEBUG`, `INFO`, `WARN`, `ERROR` or `FATAL`, and the numeric duration is in milliseconds. Batch size is 1–5,000 events. Service IDs start with a lowercase letter and may include lowercase letters, digits and hyphens.

```sh
# UC1 - look up a service overview
curl -i http://localhost:8080/api/services/checkout/overview

# UC3 - submit a batch for scoring
curl -i -X POST http://localhost:8080/api/batches \
  -H 'Content-Type: application/json' \
  --data '{
    "serviceId": "checkout",
    "lines": [
      "2026-01-15T10:00:00Z,INFO,request,42",
      "2026-01-15T10:00:01Z,ERROR,timeout,350"
    ]
  }'

# UC2 - check batch status using the Location response header from UC3.
BATCH_ID=replace-with-batch-id
curl -i "http://localhost:8080/api/batches/$BATCH_ID"
```

Use the `X-Trace-Id` response header to find the trace for any of the examples.

## Concurrency settings

Set these variables in the shell or in Compose's local `.env` file before starting the system.

| Variable | Default | Effect |
| --- | ---: | --- |
| `HTTP_THREADS` | 20 | Maximum Jetty threads per service, including server internals |
| `DATABASE_POOL_SIZE` | 4 | HikariCP connections to H2 |
| `WORKER_THREADS` | 2 | Processing workers |
| `WORKER_QUEUE_CAPACITY` | 8 | Processing executor waiting slots |
| `WORK_FACTOR` | 180 | Number of aggregation passes per score |
| `AUXILIARY_THREADS` | 2 | Baseline workers |
| `AUXILIARY_QUEUE_CAPACITY` | 16 | Baseline executor waiting slots |
| `AUXILIARY_DELAY_MS` | 20 | Delay per baseline calculation in milliseconds |

The default worker prefetch is the processing thread count plus queue capacity plus one. That last delivery can reach the overload path when the executor is full. Changing the work factor changes the CPU cost while preserving the score for the same logs and baseline.

## Unit tests, smoke tests and JMH

Local development uses Java 17 and Maven. The build runs the seed unit tests and produces runnable JARs. With the gateway running, run `verify` to include the REST Assured smoke tests for UC1, UC2 and UC3.

```sh
mvn clean package
mvn clean verify -Dgateway.url=http://localhost:8080

java -jar benchmark-tools/target/benchmark-tools-1.0.0-run.jar ScoringBenchmark
# Example parameter override
java -jar benchmark-tools/target/benchmark-tools-1.0.0-run.jar ScoringBenchmark -p events=1000 -p workFactor=100
```

## k6

```sh
docker compose --profile performance run --rm k6 run /scripts/example.js
docker compose --profile performance run --rm -e VUS=10 -e DURATION=60s k6 run /scripts/example.js
```

`BASE_URL` defaults to `http://gateway-service:8080` on the Compose network, `VUS` to `5` and `DURATION` to `30s`. The script benchmarks the service overview (UC1) and reports throughput, errors and response-time percentiles.

Compose waits for the gateway and its dependencies to become healthy before starting k6. If the Docker CLI is connected to rootless Podman and the scheduled probes fail with `crun: write to /proc/self/oom_score_adj: Permission denied`, apply the verified workaround to the Java services and RabbitMQ:

```sh
export HEALTHCHECK_OOM_SCORE_ADJ=200
docker compose --profile performance run --rm k6 run /scripts/example.js
```

Keep the variable set for later Compose commands against the same stack. If startup still fails, inspect the health probe output and service logs:

```sh
docker compose ps -a
docker compose logs --tail=100 resource-service auxiliary-service rabbitmq
docker inspect --format '{{json .State.Health}}' "$(docker compose ps -a -q resource-service)"
```

## Inspect traces in Grafana

1. Run a REST example for UC1, UC2 or UC3 and copy its `X-Trace-Id` response header.
2. In [Grafana](http://localhost:3000), open **Explore**, choose the provisioned **Tempo** data source, and select query type **Trace ID**.
3. Paste the ID and run the query. Allow a few seconds for the trace export and retry the query if needed.
4. For a UC3 submission, expand the publish and consume spans. They share the original submission trace, which also includes intake validation, calls for baseline and batch data, scoring and state updates. UC2 status requests return their own trace IDs.

The Javalin services use explicit OpenTelemetry spans and propagate W3C trace context over HTTP and RabbitMQ. The collector forwards traces to Tempo.
