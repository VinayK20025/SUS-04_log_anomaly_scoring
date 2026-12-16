package app.loganomaly.processing;

import app.loganomaly.common.LogData;
import app.loganomaly.common.LogData.*;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

public final class AnomalyScorer {
    private AnomalyScorer() {}

    public static Score score(List<String> lines, Baseline baseline, int workFactor) {
        if (lines.isEmpty() || workFactor < 1) {
            throw new IllegalArgumentException("Scoring requires event lines and a positive work factor");
        }
        var events = lines.stream().map(LogData::parse).toList();
        var counts = new TreeMap<String, Long>();
        baseline.eventFrequencies().keySet().forEach(type -> counts.put(type, 0L));
        long errorCount = 0;
        double totalDuration = 0;
        // Every pass contributes to the same aggregate. The work factor changes cost, not the result.
        for (int pass = 0; pass < workFactor; pass++) {
            double passDuration = 0;
            for (Event event : events) {
                counts.merge(event.type(), 1L, Long::sum);
                if (event.severity().equals("ERROR") || event.severity().equals("FATAL")) errorCount++;
                passDuration += event.durationMs();
            }
            // Each pass has the same sum and input order, so preserve it without summation drift.
            totalDuration = passDuration;
        }
        double mean = totalDuration / events.size();
        double errorRate = (double) (errorCount / workFactor) / events.size();
        var anomalies = counts.entrySet().stream()
                .map(entry -> anomaly(entry, workFactor, events.size(), baseline))
                .sorted(Comparator.comparingDouble(EventAnomaly::deviation).reversed()
                        .thenComparing(EventAnomaly::type)).toList();
        double frequencyDistance = anomalies.stream().mapToDouble(EventAnomaly::deviation).sum() / 2;
        double latencyDistance = Math.max(baseline.latencyLowMs() - mean, mean - baseline.latencyHighMs());
        double latencyPenalty = Math.max(0, latencyDistance) / baseline.latencyHighMs();
        double combined = 0.45 * Math.abs(errorRate - baseline.errorRate())
                + 0.35 * Math.min(1, latencyPenalty) + 0.20 * Math.min(1, frequencyDistance);
        double value = Math.round(combined * 10_000) / 100.0;
        return new Score(value, events.size(), errorRate, mean, anomalies.stream()
                .filter(anomaly -> anomaly.deviation() > 0).limit(5).toList());
    }

    private static EventAnomaly anomaly(Map.Entry<String, Long> entry, int workFactor, int eventCount,
                                        Baseline baseline) {
        long count = entry.getValue() / workFactor;
        double observed = (double) count / eventCount;
        double expected = baseline.eventFrequencies().getOrDefault(entry.getKey(), 0.0);
        return new EventAnomaly(entry.getKey(), count, observed, expected, Math.abs(observed - expected));
    }
}
