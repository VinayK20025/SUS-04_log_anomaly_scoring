package app.loganomaly.resource;

import app.loganomaly.common.Http;
import app.loganomaly.common.LogData;
import app.loganomaly.common.LogData.*;
import app.loganomaly.common.Telemetry;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

import java.util.Map;

public final class ResourceService {
    public static void main(String[] args) throws Exception {
        var telemetry = new Telemetry("resource-service");
        var http = new Http(telemetry);
        var config = new HikariConfig();
        config.setJdbcUrl(Http.setting("RESOURCE_JDBC_URL", "jdbc:h2:file:./data/batches"));
        config.setMaximumPoolSize(Http.number("DATABASE_POOL_SIZE", 4));
        config.setConnectionTimeout(2_000);
        var source = new HikariDataSource(config);
        var repository = new BatchRepository(source, telemetry);
        String auxiliary = Http.setting("AUXILIARY_URL", "http://localhost:8085");

        String overview = "/internal/services/{serviceId}/overview";
        String batches = "/internal/batches";
        String detail = batches + "/{id}";
        String state = detail + "/state";
        var app = http.server()
                .get(overview, http.route(overview, ctx -> {
                    String serviceId = LogData.serviceId(ctx.pathParam("serviceId"));
                    var summaries = repository.list(serviceId);
                    var baseline = http.get(auxiliary + "/internal/baselines/" + serviceId, Baseline.class);
                    ctx.json(new Overview(baseline, summaries));
                }))
                .post(batches, http.route(batches, ctx -> {
                    var input = Http.body(ctx, Submission.class);
                    LogData.serviceId(input.serviceId());
                    if (input.lines() == null || input.lines().isEmpty() || input.lines().size() > LogData.MAX_EVENTS) {
                        throw new Http.Failure(400, "Invalid batch size");
                    }
                    ctx.status(201).json(repository.insert(input));
                }))
                .get(detail, http.route(detail,
                        ctx -> ctx.json(repository.find(LogData.batchId(ctx.pathParam("id"))))))
                .post(state, http.route(state, ctx -> {
                    String id = LogData.batchId(ctx.pathParam("id"));
                    var change = Http.body(ctx, Change.class);
                    validate(change);
                    ctx.json(Map.of("changed", repository.transition(id, change)));
                }));
        Runtime.getRuntime().addShutdownHook(new Thread(source::close, "database-shutdown"));
        app.start(Http.number("PORT", 8082));
    }

    static void validate(Change change) {
        State next = change.next();
        boolean allowed = change.expected() != null && switch (change.expected()) {
            case SUBMITTED -> next == State.QUEUED;
            case QUEUED -> next == State.PROCESSING || next == State.FAILED || next == State.REJECTED;
            case PROCESSING -> next == State.COMPLETED || next == State.FAILED;
            default -> false;
        };
        boolean needsFailure = next == State.FAILED || next == State.REJECTED;
        if (!allowed || (next == State.COMPLETED) != (change.result() != null)
                || needsFailure != (change.failure() != null)
                || (needsFailure && (change.failure().isBlank() || change.failure().length() > 300))) {
            throw new Http.Failure(400, "Invalid batch state transition");
        }
    }
}
