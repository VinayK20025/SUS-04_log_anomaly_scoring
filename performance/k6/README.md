# Service overview load test

Start the system, then run this command from the project directory.

```sh
docker compose --profile performance run --rm k6 run /scripts/example.js
```

The example calls the synchronous service overview for `checkout`. It works with an empty database. k6 prints request throughput, failure rate and response time percentiles.

| Variable | Default | Meaning |
| --- | --- | --- |
| `BASE_URL` | `http://gateway-service:8080` | Gateway URL as seen by k6 |
| `VUS` | `5` | Concurrent virtual users |
| `DURATION` | `30s` | Test duration |

```sh
docker compose --profile performance run --rm -e VUS=10 -e DURATION=60s k6 run /scripts/example.js
```
