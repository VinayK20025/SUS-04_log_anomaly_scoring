package app.loganomaly.resource;

import app.loganomaly.common.Http;
import app.loganomaly.common.LogData.*;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.*;

class ResourceServiceTest {
    @Test
    void completingABatchRequiresAResult() {
        assertThatThrownBy(() -> ResourceService.validate(new Change(State.PROCESSING, State.COMPLETED, null, null)))
                .isInstanceOf(Http.Failure.class);
        var result = new Score(0, 1, 0, 30, List.of());
        assertThatCode(() -> ResourceService.validate(new Change(State.PROCESSING, State.COMPLETED, result, null)))
                .doesNotThrowAnyException();
    }

    @Test
    void aTerminalStateCannotReenterTheQueue() {
        assertThatThrownBy(() -> ResourceService.validate(new Change(State.COMPLETED, State.QUEUED, null, null)))
                .isInstanceOf(Http.Failure.class);
    }
}
