package app.loganomaly.common;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.javalin.Javalin;
import io.javalin.http.Context;
import io.javalin.http.Handler;
import io.javalin.http.HttpResponseException;
import io.javalin.json.JavalinJackson;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.context.propagation.TextMapGetter;
import org.eclipse.jetty.util.thread.QueuedThreadPool;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;

public final class Http {
    public static final ObjectMapper JSON = new ObjectMapper();
    private static final TextMapGetter<Context> HEADERS = new TextMapGetter<>() {
        public Iterable<String> keys(Context ctx) { return ctx.headerMap().keySet(); }
        public String get(Context ctx, String key) { return ctx == null ? null : ctx.header(key); }
    };

    private final Telemetry telemetry;
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();

    public Http(Telemetry telemetry) {
        this.telemetry = telemetry;
    }

    public Javalin server() {
        var app = Javalin.create(config -> {
            config.showJavalinBanner = false;
            int maxRequestBytes = 4_000_000;
            config.http.maxRequestSize = maxRequestBytes;
            config.jetty.modifyServletContextHandler(context -> context.setMaxFormContentSize(maxRequestBytes));
            config.jsonMapper(new JavalinJackson(JSON, false));
            config.jetty.threadPool = new QueuedThreadPool(number("HTTP_THREADS", 20), 8);
        });
        return app.get("/health", ctx -> ctx.json(Map.of("status", "up")));
    }

    public Handler route(String path, Handler handler) {
        return route(path, handler, (ctx, error) ->
                ctx.status(error.status).json(Map.of("error", error.getMessage())));
    }

    @FunctionalInterface
    public interface ErrorHandler {
        void handle(Context ctx, Failure error) throws Exception;
    }

    public Handler route(String path, Handler handler, ErrorHandler errors) {
        return ctx -> {
            var parent = telemetry.otel.getPropagators().getTextMapPropagator()
                    .extract(io.opentelemetry.context.Context.root(), ctx, HEADERS);
            var span = telemetry.tracer.spanBuilder(ctx.method() + " " + path)
                    .setParent(parent).setSpanKind(SpanKind.SERVER)
                    .setAttribute("http.request.method", ctx.method().name())
                    .setAttribute("http.route", path).startSpan();
            try (var scope = span.makeCurrent()) {
                ctx.header("X-Trace-Id", span.getSpanContext().getTraceId());
                try {
                    handler.handle(ctx);
                } catch (Failure expected) {
                    errors.handle(ctx, expected);
                } catch (HttpResponseException expected) {
                    errors.handle(ctx, new Failure(expected.getStatus(), expected.getMessage()));
                } catch (Exception unexpected) {
                    LoggerFactory.getLogger(Http.class).error("Request failed on {}", path, unexpected);
                    span.recordException(unexpected);
                    errors.handle(ctx, new Failure(500, "Internal service error"));
                }
                int status = ctx.res().getStatus();
                span.setAttribute("http.response.status_code", status);
                if (status >= 500) span.setStatus(StatusCode.ERROR);
            } finally {
                span.end();
            }
        };
    }

    public <T> T get(String url, Class<T> type) {
        return request("GET", url, null, type);
    }

    public <T> T post(String url, Object body, Class<T> type) {
        return request("POST", url, body, type);
    }

    private <T> T request(String method, String url, Object body, Class<T> type) {
        URI uri = URI.create(url);
        var span = telemetry.tracer.spanBuilder(method + " " + uri.getHost())
                .setSpanKind(SpanKind.CLIENT).setAttribute("http.request.method", method)
                .setAttribute("server.address", uri.getHost()).setAttribute("url.full", url).startSpan();
        try (var scope = span.makeCurrent()) {
            var request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(10));
            telemetry.otel.getPropagators().getTextMapPropagator().inject(
                    io.opentelemetry.context.Context.current(), request, HttpRequest.Builder::header);
            if (body == null) {
                request.GET();
            } else {
                request.header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
            }
            var response = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
            int status = response.statusCode();
            span.setAttribute("http.response.status_code", status);
            if (status >= 400) {
                span.setStatus(StatusCode.ERROR);
                var payload = JSON.readTree(response.body());
                String message = payload == null ? "Downstream request failed"
                        : payload.path("error").asText("Downstream request failed");
                throw new Failure(status >= 500 && status != 503 ? 502 : status, message);
            }
            return JSON.readValue(response.body(), type);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            span.setStatus(StatusCode.ERROR);
            throw new Failure(503, "Downstream request interrupted");
        } catch (IOException failure) {
            span.recordException(failure);
            span.setStatus(StatusCode.ERROR);
            throw new Failure(502, "Cannot reach " + uri.getHost() + " or read its response");
        } finally {
            span.end();
        }
    }

    public static <T> T body(Context ctx, Class<T> type) {
        try {
            T value = JSON.readValue(ctx.body(), type);
            if (value != null) return value;
        } catch (JsonProcessingException ignored) {
            // The public error describes the required input without echoing log lines.
        }
        throw new Failure(400, "Invalid JSON request");
    }

    public static String setting(String name, String fallback) {
        String value = System.getenv(name);
        return value == null ? fallback : value;
    }

    public static int number(String name, int fallback) {
        return Integer.parseInt(setting(name, Integer.toString(fallback)));
    }

    public static final class Failure extends RuntimeException {
        public final int status;

        public Failure(int status, String message) {
            super(message);
            this.status = status;
        }
    }
}
