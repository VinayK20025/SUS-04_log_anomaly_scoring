package app.loganomaly.gateway;

import io.restassured.response.Response;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.*;

class GatewaySmokeIT {
    private final String baseUrl = System.getProperty("gateway.url", "http://localhost:8080");

    @Test
    void returnsServiceOverviewAndBaseline() {
        given().baseUri(baseUrl).get("/api/services/checkout/overview").then()
                .statusCode(200).body("baseline.serviceId", equalTo("checkout"))
                .body("batches", instanceOf(List.class));
    }

    @Test
    void retrievesStatusForAKnownBatch() {
        String location = submitBatch().then().statusCode(202).extract().header("Location");
        given().baseUri(baseUrl).get(location).then().statusCode(200)
                .body("id", equalTo(location.substring("/api/batches/".length())))
                .body("serviceId", equalTo("checkout"));
    }

    @Test
    void acceptsAndScoresAnAsynchronousBatch() throws InterruptedException {
        String location = submitBatch().then().statusCode(202)
                .body("state", equalTo("QUEUED")).extract().header("Location");
        assertThat(location).startsWith("/api/batches/");

        long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
        Response response;
        String state;
        do {
            response = given().baseUri(baseUrl).get(location);
            response.then().statusCode(200);
            state = response.jsonPath().getString("state");
            if (List.of("COMPLETED", "FAILED", "REJECTED").contains(state)) break;
            Thread.sleep(100);
        } while (System.nanoTime() < deadline);

        assertThat(state).as(response.asString()).isEqualTo("COMPLETED");
        response.then().body("result.eventCount", equalTo(2))
                .body("result.anomalyScore", greaterThan(0f))
                .body("result.anomalousEventTypes.size()", lessThanOrEqualTo(5));
    }

    private Response submitBatch() {
        var input = Map.of("serviceId", "checkout", "lines", List.of(
                "2026-01-15T10:00:00Z,INFO,request,42",
                "2026-01-15T10:00:01Z,ERROR,timeout,350"));
        return given().baseUri(baseUrl).contentType("application/json").body(input).post("/api/batches");
    }
}
