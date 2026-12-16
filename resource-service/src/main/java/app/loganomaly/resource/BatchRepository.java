package app.loganomaly.resource;

import app.loganomaly.common.Http;
import app.loganomaly.common.LogData.*;
import app.loganomaly.common.Telemetry;
import com.fasterxml.jackson.core.type.TypeReference;
import com.zaxxer.hikari.HikariDataSource;
import io.opentelemetry.api.trace.SpanKind;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

final class BatchRepository {
    private final HikariDataSource dataSource;
    private final Telemetry telemetry;

    BatchRepository(HikariDataSource dataSource, Telemetry telemetry) throws SQLException {
        this.dataSource = dataSource;
        this.telemetry = telemetry;
        try (var connection = dataSource.getConnection(); var statement = connection.createStatement()) {
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS batches (
                        id VARCHAR(36) PRIMARY KEY,
                        service_id VARCHAR(40) NOT NULL,
                        submitted_at TIMESTAMP(9) WITH TIME ZONE DEFAULT CURRENT_TIMESTAMP NOT NULL,
                        state VARCHAR(16) NOT NULL,
                        lines CLOB NOT NULL,
                        result CLOB,
                        failure VARCHAR(300)
                    )
                    """);
            statement.execute("CREATE INDEX IF NOT EXISTS batches_by_service ON batches(service_id, submitted_at)");
        }
    }

    Summary insert(Submission input) throws Exception {
        return database("INSERT", connection -> {
            String id = UUID.randomUUID().toString();
            Instant now = Instant.now();
            try (var sql = connection.prepareStatement("""
                    INSERT INTO batches(id, service_id, submitted_at, state, lines)
                    VALUES (?, ?, ?, 'SUBMITTED', ?)
                    """)) {
                sql.setString(1, id);
                sql.setString(2, input.serviceId());
                sql.setObject(3, now);
                sql.setString(4, Http.JSON.writeValueAsString(input.lines()));
                sql.executeUpdate();
            }
            return new Summary(id, input.serviceId(), State.SUBMITTED, now.toString());
        });
    }

    List<Summary> list(String serviceId) throws Exception {
        return database("SELECT", connection -> {
            try (var sql = connection.prepareStatement("""
                    SELECT id, service_id, state, submitted_at FROM batches
                    WHERE service_id = ? ORDER BY submitted_at DESC, id LIMIT 50
                    """)) {
                sql.setString(1, serviceId);
                try (var rows = sql.executeQuery()) {
                    var batches = new ArrayList<Summary>();
                    while (rows.next()) batches.add(summary(rows));
                    return batches;
                }
            }
        });
    }

    Batch find(String id) throws Exception {
        return database("SELECT", connection -> {
            try (var sql = connection.prepareStatement("SELECT * FROM batches WHERE id = ?")) {
                sql.setString(1, id);
                try (var rows = sql.executeQuery()) {
                    if (!rows.next()) throw new Http.Failure(404, "Batch not found");
                    var summary = summary(rows);
                    List<String> lines = Http.JSON.readValue(rows.getString("lines"), new TypeReference<>() {});
                    String result = rows.getString("result");
                    return new Batch(id, summary.serviceId(), lines, summary.state(), summary.submittedAt(),
                            result == null ? null : Http.JSON.readValue(result, Score.class),
                            rows.getString("failure"));
                }
            }
        });
    }

    boolean transition(String id, Change change) throws Exception {
        return database("UPDATE", connection -> {
            try (var sql = connection.prepareStatement("""
                    UPDATE batches SET state = ?, result = ?, failure = ? WHERE id = ? AND state = ?
                    """)) {
                sql.setString(1, change.next().name());
                sql.setString(2, change.result() == null ? null : Http.JSON.writeValueAsString(change.result()));
                sql.setString(3, change.failure());
                sql.setString(4, id);
                sql.setString(5, change.expected().name());
                return sql.executeUpdate() == 1;
            }
        });
    }

    private Summary summary(ResultSet row) throws SQLException {
        return new Summary(row.getString("id"), row.getString("service_id"),
                State.valueOf(row.getString("state")), row.getObject("submitted_at", Instant.class).toString());
    }

    private <T> T database(String operation, Query<T> query) throws Exception {
        var span = telemetry.tracer.spanBuilder(operation + " batches").setSpanKind(SpanKind.CLIENT)
                .setAttribute("db.system.name", "h2").setAttribute("db.operation.name", operation)
                .setAttribute("db.collection.name", "batches").startSpan();
        try (var scope = span.makeCurrent(); var connection = dataSource.getConnection()) {
            return query.run(connection);
        } catch (SQLException failure) {
            span.recordException(failure);
            span.setStatus(io.opentelemetry.api.trace.StatusCode.ERROR);
            throw failure;
        } finally {
            span.end();
        }
    }

    @FunctionalInterface
    private interface Query<T> {
        T run(Connection connection) throws Exception;
    }
}
