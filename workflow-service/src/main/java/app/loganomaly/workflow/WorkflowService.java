package app.loganomaly.workflow;

import app.loganomaly.common.Http;
import app.loganomaly.common.LogData;
import app.loganomaly.common.LogData.*;
import app.loganomaly.common.Telemetry;
import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.ConnectionFactory;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static app.loganomaly.common.LogData.*;

public final class WorkflowService {
    public static void main(String[] args) throws Exception {
        var telemetry = new Telemetry("workflow-service");
        var http = new Http(telemetry);
        String resource = Http.setting("RESOURCE_URL", "http://localhost:8082") + "/internal/batches";
        String intake = Http.setting("INTAKE_URL", "http://localhost:8086") + "/internal/intake";
        var factory = new ConnectionFactory();
        factory.setUri(Http.setting("RABBITMQ_URI", "amqp://guest:guest@localhost:5672"));
        var connection = factory.newConnection("workflow-publisher");
        try (var channel = connection.createChannel()) {
            channel.exchangeDeclare(WORK_EXCHANGE, "direct", true);
            channel.queueDeclare(WORK_QUEUE, true, false, false, null);
            channel.queueBind(WORK_QUEUE, WORK_EXCHANGE, WORK_KEY);
        }
        Runtime.getRuntime().addShutdownHook(new Thread(connection::abort, "publisher-shutdown"));

        String submission = "/internal/jobs";
        String detail = submission + "/{id}";
        http.server()
                .get(detail, http.route(detail,
                        ctx -> ctx.json(http.get(resource + "/" + LogData.batchId(ctx.pathParam("id")), Batch.class))))
                .post(submission, http.route(submission, ctx -> {
                    var input = Http.body(ctx, Submission.class);
                    var batch = http.post(intake, input, Summary.class);
                    String stateUrl = resource + "/" + batch.id() + "/state";
                    http.post(stateUrl, new Change(State.SUBMITTED, State.QUEUED, null, null), Map.class);
                    try {
                        publish(connection, telemetry, new Work(batch.id()));
                    } catch (Exception brokerError) {
                        if (brokerError instanceof InterruptedException) Thread.currentThread().interrupt();
                        LoggerFactory.getLogger(WorkflowService.class)
                                .error("Publish failed for batch {}", batch.id(), brokerError);
                        http.post(stateUrl, new Change(State.QUEUED, State.FAILED, null,
                                "RabbitMQ did not confirm publication"), Map.class);
                        throw new Http.Failure(503, "Unable to queue batch " + batch.id());
                    }
                    ctx.status(202).json(new Summary(batch.id(), batch.serviceId(), State.QUEUED,
                            batch.submittedAt()));
                })).start(Http.number("PORT", 8083));
    }

    private static void publish(Connection connection, Telemetry telemetry, Work work) throws Exception {
        var span = telemetry.tracer.spanBuilder("publish " + WORK_EXCHANGE).setSpanKind(SpanKind.PRODUCER)
                .setAttribute("messaging.system", "rabbitmq")
                .setAttribute("messaging.destination.name", WORK_EXCHANGE)
                .setAttribute("messaging.operation.name", "publish")
                .setAttribute("messaging.message.id", work.batchId()).startSpan();
        try (var scope = span.makeCurrent(); var channel = connection.createChannel()) {
            var headers = new HashMap<String, Object>();
            telemetry.otel.getPropagators().getTextMapPropagator()
                    .inject(io.opentelemetry.context.Context.current(), headers, HashMap::put);
            var properties = new AMQP.BasicProperties.Builder().contentType("application/json")
                    .deliveryMode(2).messageId(work.batchId()).headers(headers).build();
            channel.confirmSelect();
            var returned = new AtomicBoolean();
            channel.addReturnListener(message -> returned.set(true));
            channel.basicPublish(WORK_EXCHANGE, WORK_KEY, true, properties, Http.JSON.writeValueAsBytes(work));
            channel.waitForConfirmsOrDie(3_000);
            if (returned.get()) throw new IOException("No RabbitMQ queue accepted the work message");
        } catch (Exception failure) {
            span.recordException(failure);
            span.setStatus(StatusCode.ERROR);
            throw failure;
        } finally {
            span.end();
        }
    }
}
