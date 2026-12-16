package app.loganomaly.common;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

public final class LogData {
    private static final Set<String> SEVERITIES = Set.of("DEBUG", "INFO", "WARN", "ERROR", "FATAL");
    public static final String WORK_QUEUE = "log-batch.work";
    public static final String WORK_EXCHANGE = "log-anomaly";
    public static final String WORK_KEY = "score";
    public static final int MAX_EVENTS = 5_000;

    private LogData() {}

    public enum State {
        SUBMITTED, QUEUED, PROCESSING, COMPLETED, FAILED, REJECTED
    }

    public record Submission(String serviceId, List<String> lines) {}
    public record Event(Instant timestamp, String severity, String type, double durationMs) {}
    public record Baseline(String serviceId, double errorRate, double latencyLowMs, double latencyHighMs,
                           Map<String, Double> eventFrequencies) {}
    public record EventAnomaly(String type, long count, double observedFrequency, double expectedFrequency,
                               double deviation) {}
    public record Score(double anomalyScore, int eventCount, double errorRate, double meanDurationMs,
                        List<EventAnomaly> anomalousEventTypes) {}
    public record Summary(String id, String serviceId, State state, String submittedAt) {}
    public record Batch(String id, String serviceId, List<String> lines, State state, String submittedAt,
                        Score result, String failure) {}
    public record Overview(Baseline baseline, List<Summary> batches) {}
    public record Change(State expected, State next, Score result, String failure) {}
    public record Work(String batchId) {}

    public static String serviceId(String value) {
        if (value == null || !value.matches("[a-z][a-z0-9-]{0,39}")) {
            throw new Http.Failure(400, "Service ID must start with a lowercase letter and use up to 40 lowercase letters, digits or hyphens");
        }
        return value;
    }

    public static String batchId(String value) {
        try {
            if (value != null && UUID.fromString(value).toString().equals(value)) return value;
        } catch (IllegalArgumentException ignored) {
            // Keep the response the same for all malformed identifiers.
        }
        throw new Http.Failure(400, "Invalid batch ID");
    }

    public static void validate(Submission input) {
        serviceId(input.serviceId());
        var lines = input.lines();
        if (lines == null || lines.isEmpty() || lines.size() > MAX_EVENTS) {
            throw new Http.Failure(400, "Provide between 1 and " + MAX_EVENTS + " event lines");
        }
        for (int i = 0; i < lines.size(); i++) {
            try {
                parse(lines.get(i));
            } catch (IllegalArgumentException invalid) {
                throw new Http.Failure(400, "Invalid event on line " + (i + 1) + ". " + invalid.getMessage());
            }
        }
    }

    public static Event parse(String line) {
        if (line == null || line.length() > 200) {
            throw new IllegalArgumentException("Expected timestamp,severity,type,durationMs");
        }
        String[] parts = line.split(",", -1);
        if (parts.length != 4) {
            throw new IllegalArgumentException("Expected timestamp,severity,type,durationMs");
        }
        try {
            Instant timestamp = Instant.parse(parts[0].strip());
            String severity = parts[1].strip();
            String type = parts[2].strip();
            double duration = Double.parseDouble(parts[3].strip());
            if (!SEVERITIES.contains(severity) || !type.matches("[a-z][a-z0-9_-]{0,39}")
                    || !Double.isFinite(duration) || duration < 0 || duration > 3_600_000) {
                throw new IllegalArgumentException("Check severity, event type and duration (0–3600000 ms)");
            }
            return new Event(timestamp, severity, type, duration);
        } catch (DateTimeParseException | NumberFormatException invalid) {
            throw new IllegalArgumentException("Expected an ISO-8601 timestamp and numeric duration");
        }
    }
}
