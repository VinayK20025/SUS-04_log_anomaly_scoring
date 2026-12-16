package app.loganomaly.benchmark;

import app.loganomaly.common.LogData.Baseline;
import app.loganomaly.common.LogData.Score;
import app.loganomaly.processing.AnomalyScorer;
import org.openjdk.jmh.annotations.*;

import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MILLISECONDS)
@Fork(1)
@Warmup(iterations = 2, time = 1)
@Measurement(iterations = 3, time = 1)
@State(Scope.Thread)
public class ScoringBenchmark {
    @Param("500")
    public int events;

    @Param("50")
    public int workFactor;

    private List<String> lines;
    private Baseline baseline;

    @Setup
    public void prepare() {
        lines = IntStream.range(0, events).mapToObj(index -> index % 20 == 0
                ? "2026-01-15T10:00:00Z,ERROR,timeout,350"
                : "2026-01-15T10:00:00Z,INFO,request," + (30 + index % 80)).toList();
        baseline = new Baseline("checkout", 0.03, 20, 80, Map.of("request", 0.99, "timeout", 0.01));
    }

    @Benchmark
    public Score score() {
        return AnomalyScorer.score(lines, baseline, workFactor);
    }
}
