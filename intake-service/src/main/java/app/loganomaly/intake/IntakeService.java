package app.loganomaly.intake;

import app.loganomaly.common.Http;
import app.loganomaly.common.LogData;
import app.loganomaly.common.LogData.Submission;
import app.loganomaly.common.LogData.Summary;
import app.loganomaly.common.Telemetry;

public final class IntakeService {
    public static void main(String[] args) {
        var http = new Http(new Telemetry("intake-service"));
        String resource = Http.setting("RESOURCE_URL", "http://localhost:8082");
        String path = "/internal/intake";
        http.server().post(path, http.route(path, ctx -> {
            var input = Http.body(ctx, Submission.class);
            LogData.validate(input);
            ctx.status(201).json(http.post(resource + "/internal/batches", input, Summary.class));
        })).start(Http.number("PORT", 8086));
    }
}
