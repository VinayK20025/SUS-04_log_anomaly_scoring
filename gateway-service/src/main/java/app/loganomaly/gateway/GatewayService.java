package app.loganomaly.gateway;

import app.loganomaly.common.Http;
import app.loganomaly.common.LogData;
import app.loganomaly.common.LogData.*;
import app.loganomaly.common.Telemetry;
import io.javalin.http.Context;
import io.javalin.http.Handler;
import io.javalin.http.HttpStatus;
import io.pebbletemplates.pebble.PebbleEngine;

import java.io.StringWriter;
import java.util.HashMap;
import java.util.Map;

public final class GatewayService {
    private static final String DEFAULT_SERVICE = "checkout";
    private static final String SAMPLE = """
            2026-01-15T10:00:00Z,INFO,request,42
            2026-01-15T10:00:01Z,INFO,query,58
            2026-01-15T10:00:02Z,ERROR,timeout,350""";

    private final Http http = new Http(new Telemetry("gateway-service"));
    private final PebbleEngine templates = new PebbleEngine.Builder().autoEscaping(true).build();
    private final String resource = Http.setting("RESOURCE_URL", "http://localhost:8082");
    private final String workflow = Http.setting("WORKFLOW_URL", "http://localhost:8083");

    public static void main(String[] args) {
        new GatewayService().start();
    }

    private void start() {
        String overview = "/api/services/{serviceId}/overview";
        String jobs = "/api/batches";
        String status = jobs + "/{id}";
        String listPage = "/batches";
        String statusPage = listPage + "/{id}";
        http.server()
                .get("/", page("/", ctx -> render(ctx, "home", Map.of())))
                .get("/app.css", ctx -> {
                    var css = GatewayService.class.getResourceAsStream("/public/app.css");
                    ctx.contentType("text/css; charset=utf-8").result(css);
                })
                .get(listPage, page(listPage, ctx -> {
                    String serviceId = LogData.serviceId(ctx.queryParamAsClass("serviceId", String.class)
                            .getOrDefault(DEFAULT_SERVICE));
                    render(ctx, "batches", Map.of("overview", view(overview(serviceId)), "serviceId", serviceId));
                }))
                .get("/lookup", page("/lookup", ctx -> {
                    String id = LogData.batchId(ctx.queryParam("id"));
                    ctx.redirect("/batches/" + id, HttpStatus.SEE_OTHER);
                }))
                .get("/submit", page("/submit", ctx -> render(ctx, "submit",
                        Map.of("serviceId", DEFAULT_SERVICE, "lines", SAMPLE))))
                .post("/submit", page("/submit", this::submitForm))
                .get(statusPage, page(statusPage,
                        ctx -> render(ctx, "status", Map.of("batch", view(status(ctx.pathParam("id")))))))
                .get(overview, http.route(overview, ctx -> ctx.json(overview(ctx.pathParam("serviceId")))))
                .post(jobs, http.route(jobs, ctx -> {
                    var accepted = submit(Http.body(ctx, Submission.class));
                    ctx.header("Location", jobs + "/" + accepted.id()).status(202).json(accepted);
                }))
                .get(status, http.route(status, ctx -> ctx.json(status(ctx.pathParam("id")))))
                .start(Http.number("PORT", 8080));
    }

    private Overview overview(String serviceId) {
        String id = LogData.serviceId(serviceId);
        return http.get(resource + "/internal/services/" + id + "/overview", Overview.class);
    }

    private Batch status(String batchId) {
        return http.get(workflow + "/internal/jobs/" + LogData.batchId(batchId), Batch.class);
    }

    private Summary submit(Submission submission) {
        return http.post(workflow + "/internal/jobs", submission, Summary.class);
    }

    private void submitForm(Context ctx) throws Exception {
        String serviceId = ctx.formParam("serviceId");
        String lines = ctx.formParam("lines");
        try {
            var accepted = submit(new Submission(serviceId, lines == null ? null : lines.strip().lines().toList()));
            ctx.redirect("/batches/" + accepted.id(), HttpStatus.SEE_OTHER);
        } catch (Http.Failure failure) {
            ctx.status(failure.status);
            render(ctx, "submit", Map.of("serviceId", serviceId == null ? "" : serviceId,
                    "lines", lines == null ? "" : lines, "error", failure.getMessage()));
        }
    }

    private Handler page(String path, Handler handler) {
        return http.route(path, handler, (ctx, error) -> {
            ctx.status(error.status);
            render(ctx, "error", Map.of("error", error.getMessage()));
        });
    }

    private Object view(Object record) {
        return Http.JSON.convertValue(record, Map.class);
    }

    private void render(Context ctx, String page, Map<String, ?> values) throws Exception {
        var model = new HashMap<String, Object>(values);
        model.put("page", page);
        var writer = new StringWriter();
        templates.getTemplate("templates/console.peb").evaluate(writer, model);
        ctx.html(writer.toString());
    }
}
