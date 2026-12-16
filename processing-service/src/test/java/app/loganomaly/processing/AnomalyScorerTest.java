package app.loganomaly.processing;

import app.loganomaly.common.LogData.Baseline;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.*;

class AnomalyScorerTest {
    private final Baseline baseline = new Baseline("checkout", 0.02, 20, 80, Map.of("request", 1.0));

    @Test
    void producesIdenticalResultsAcrossWorkFactors() {
        var events = List.of("2026-01-15T10:00:00Z,INFO,request,42",
                "2026-01-15T10:00:01Z,ERROR,timeout,350");
        var first = AnomalyScorer.score(events, baseline, 1);
        assertThat(AnomalyScorer.score(events, baseline, 20)).isEqualTo(first);
        assertThat(first.errorRate()).isEqualTo(0.5);
        assertThat(first.meanDurationMs()).isEqualTo(196);
    }

    @Test
    void boundsRankingAndBreaksTiesAlphabetically() {
        var events = IntStream.rangeClosed(1, 8)
                .mapToObj(index -> "2026-01-15T10:00:00Z,INFO,type" + index + ",42").toList();
        var result = AnomalyScorer.score(events, baseline, 1);
        assertThat(result.anomalousEventTypes()).extracting("type")
                .containsExactly("request", "type1", "type2", "type3", "type4");
        assertThat(result.anomalyScore()).isBetween(0.0, 100.0);
    }
}
