package app.loganomaly.auxiliary;

import app.loganomaly.common.Http;
import app.loganomaly.common.LogData;
import app.loganomaly.common.LogData.Baseline;
import app.loganomaly.common.Telemetry;

import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

public final class AuxiliaryService {
    public static void main(String[] args) {
        var http = new Http(new Telemetry("auxiliary-service"));
        int threads = Http.number("AUXILIARY_THREADS", 2);
        int capacity = Http.number("AUXILIARY_QUEUE_CAPACITY", 16);
        int delayMs = Http.number("AUXILIARY_DELAY_MS", 20);
        if (delayMs < 0) throw new IllegalArgumentException("AUXILIARY_DELAY_MS must be nonnegative");
        var workers = new ThreadPoolExecutor(threads, threads, 0, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(capacity));
        String path = "/internal/baselines/{serviceId}";
        http.server().get(path, http.route(path, ctx -> {
            var id = LogData.serviceId(ctx.pathParam("serviceId"));
            try {
                var response = workers.submit(() -> {
                    Thread.sleep(delayMs);
                    return baseline(id);
                });
                ctx.json(response.get());
            } catch (RejectedExecutionException busy) {
                throw new Http.Failure(503, "Baseline service is busy");
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
                throw new Http.Failure(503, "Baseline request interrupted");
            } catch (ExecutionException failed) {
                throw new IllegalStateException("Baseline lookup failed", failed.getCause());
            }
        })).start(Http.number("PORT", 8085));
        Runtime.getRuntime().addShutdownHook(new Thread(workers::shutdownNow, "baseline-shutdown"));
    }

    static Baseline baseline(String serviceId) {
        int variant = Math.floorMod(serviceId.hashCode(), 12);
        return new Baseline(serviceId, (1 + variant % 4) / 100.0,
                15 + variant, 70 + 5 * variant,
                Map.of("request", 0.60, "query", 0.25, "cache_hit", 0.14, "timeout", 0.01));
    }
}
