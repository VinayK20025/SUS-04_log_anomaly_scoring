package app.loganomaly.common;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.*;

class LogDataTest {
    @Test
    void parsesStructuredEvent() {
        var event = LogData.parse("2026-01-15T10:00:00Z,INFO,cache_hit,12.5");
        assertThat(event.type()).isEqualTo("cache_hit");
        assertThat(event.durationMs()).isEqualTo(12.5);
    }

    @Test
    void reportsTheInvalidLineNumber() {
        var input = new LogData.Submission("checkout",
                List.of("2026-01-15T10:00:00Z,INFO,request,42", "2026-01-15T10:00:03Z,INFO,query,NaN"));
        assertThatThrownBy(() -> LogData.validate(input)).isInstanceOf(Http.Failure.class)
                .hasMessageContaining("line 2");
    }

    @Test
    void requiresAtLeastOneEvent() {
        assertThatThrownBy(() -> LogData.validate(new LogData.Submission("checkout", List.of())))
                .isInstanceOf(Http.Failure.class).hasMessageContaining("event lines");
    }
}
