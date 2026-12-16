package app.loganomaly.processing;

import app.loganomaly.common.Http;
import app.loganomaly.common.LogData;
import app.loganomaly.common.LogData.*;
import app.loganomaly.common.Telemetry;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.ConnectionFactory;
import com.rabbitmq.client.Delivery;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.propagation.TextMapGetter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static app.loganomaly.common.LogData.*;

public final class ProcessingService {
    private static final Logger LOG = LoggerFactory.getLogger(ProcessingService.class);
    private static final TextMapGetter<Map<String, Object>> HEADERS = new TextMapGetter<>() {
        public Iterable<String> keys(Map<String, Object> headers) { return headers.keySet(); }
        public String get(Map<String, Object> headers, String key) {
            Object value = headers == null ? null : headers.get(key);
            return value == null ? null : value.toString();
        }
    };

    private final Telemetry telemetry = new Telemetry("processing-service");
    private final Http http = new Http(telemetry);
    private final String batches = Http.setting("RESOURCE_URL", "http://localhost:8082") + "/internal/batches";
    private final String baselines = Http.setting("AUXILIARY_URL", "http://localhost:8085") + "/internal/baselines";
    private final int workFactor = Http.number("WORK_FACTOR", 180);

    public static void main(String[] args) throws Exception {
        new ProcessingService().start();
    }

    private void start() throws Exception {
        int threads = Http.number("WORKER_THREADS", 2);
        int capacity = Http.number("WORKER_QUEUE_CAPACITY", 8);
        if (workFactor < 1) throw new IllegalArgumentException("WORK_FACTOR must be positive");
        var workers = new ThreadPoolExecutor(threads, threads, 0, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(capacity), new ThreadPoolExecutor.AbortPolicy());
        var factory = new ConnectionFactory();
        factory.setUri(Http.setting("RABBITMQ_URI", "amqp://guest:guest@localhost:5672"));
        var connection = factory.newConnection("processing-consumer");
        var channel = connection.createChannel();
        channel.exchangeDeclare(WORK_EXCHANGE, "direct", true);
        channel.queueDeclare(WORK_QUEUE, true, false, false, null);
        channel.queueBind(WORK_QUEUE, WORK_EXCHANGE, WORK_KEY);
        channel.basicQos(threads + capacity + 1);
        channel.basicConsume(WORK_QUEUE, false, (tag, delivery) -> {
            try {
                workers.execute(() -> consume(channel, delivery, false));
            } catch (RejectedExecutionException full) {
                consume(channel, delivery, true);
            }
        }, tag -> LOG.error("RabbitMQ cancelled consumer {}", tag));
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            workers.shutdownNow();
            connection.abort();
        }, "consumer-shutdown"));
        http.server().start(Http.number("PORT", 8084));
    }

    private void consume(Channel channel, Delivery delivery, boolean overloaded) {
        long tag = delivery.getEnvelope().getDeliveryTag();
        var parent = telemetry.otel.getPropagators().getTextMapPropagator()
                .extract(Context.root(), delivery.getProperties().getHeaders(), HEADERS);
        var span = telemetry.tracer.spanBuilder("process " + WORK_QUEUE).setParent(parent)
                .setSpanKind(SpanKind.CONSUMER).setAttribute("messaging.system", "rabbitmq")
                .setAttribute("messaging.destination.name", WORK_QUEUE)
                .setAttribute("messaging.operation.name", "process").startSpan();
        try (var scope = span.makeCurrent()) {
            Work work = Http.JSON.readValue(delivery.getBody(), Work.class);
            if (work == null) throw new Http.Failure(400, "Empty work message");
            String id = LogData.batchId(work.batchId());
            span.setAttribute("messaging.message.id", id);
            if (overloaded) {
                // A redelivery may already own the PROCESSING state. Leave it for an available worker.
                var batch = http.get(batches + "/" + id, Batch.class);
                if (batch.state() == State.PROCESSING && delivery.getEnvelope().isRedeliver()) {
                    retry(channel, tag);
                    return;
                }
                transition(id, State.QUEUED, State.REJECTED, null, "Processing worker queue is full");
            } else {
                process(id, delivery.getEnvelope().isRedeliver());
            }
            acknowledge(channel, tag, false, false);
        } catch (Http.Failure failure) {
            span.recordException(failure);
            span.setStatus(StatusCode.ERROR);
            LOG.warn("Work delivery failed: {}", failure.getMessage());
            if (failure.status >= 500) retry(channel, tag);
            else acknowledge(channel, tag, true, false);
        } catch (IOException malformed) {
            span.recordException(malformed);
            span.setStatus(StatusCode.ERROR);
            LOG.warn("Discarding malformed work message", malformed);
            acknowledge(channel, tag, true, false);
        } finally {
            span.end();
        }
    }

    private void process(String id, boolean redelivered) {
        boolean claimed = transition(id, State.QUEUED, State.PROCESSING, null, null);
        if (!claimed && !redelivered) return;
        var batch = http.get(batches + "/" + id, Batch.class);
        if (batch.state() != State.PROCESSING) return;

        Score result;
        try {
            var baseline = http.get(baselines + "/" + batch.serviceId(), Baseline.class);
            result = score(batch, baseline);
        } catch (RuntimeException failure) {
            LOG.warn("Scoring failed for batch {}", id, failure);
            transition(id, State.PROCESSING, State.FAILED, null, "Could not obtain a baseline or score the batch");
            return;
        }
        transition(id, State.PROCESSING, State.COMPLETED, result, null);
    }

    private Score score(Batch batch, Baseline baseline) {
        var span = telemetry.tracer.spanBuilder("score log batch")
                .setAttribute("log.batch.event_count", batch.lines().size())
                .setAttribute("log.batch.work_factor", workFactor).startSpan();
        try (var scope = span.makeCurrent()) {
            return AnomalyScorer.score(batch.lines(), baseline, workFactor);
        } catch (RuntimeException failure) {
            span.recordException(failure);
            span.setStatus(StatusCode.ERROR);
            throw failure;
        } finally {
            span.end();
        }
    }

    private boolean transition(String id, State expected, State next, Score result, String reason) {
        var response = http.post(batches + "/" + id + "/state", new Change(expected, next, result, reason), Map.class);
        return Boolean.TRUE.equals(response.get("changed"));
    }

    private void retry(Channel channel, long tag) {
        try {
            Thread.sleep(250);
            acknowledge(channel, tag, true, true);
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        }
    }

    private void acknowledge(Channel channel, long tag, boolean negative, boolean requeue) {
        synchronized (channel) {
            try {
                if (negative) channel.basicNack(tag, false, requeue);
                else channel.basicAck(tag, false);
            } catch (IOException | com.rabbitmq.client.AlreadyClosedException failure) {
                LOG.warn("Could not acknowledge delivery {}", tag, failure);
            }
        }
    }
}
