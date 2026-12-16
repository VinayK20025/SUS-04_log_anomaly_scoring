package app.loganomaly.auxiliary;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.*;

class AuxiliaryServiceTest {
    @Test
    void sameServiceAlwaysHasTheSameBaseline() {
        assertThat(AuxiliaryService.baseline("checkout")).isEqualTo(AuxiliaryService.baseline("checkout"));
    }

    @Test
    void returnsNormalizedEventFrequenciesAndAnOrderedLatencyBand() {
        var baseline = AuxiliaryService.baseline("inventory");
        double frequencySum = baseline.eventFrequencies().values().stream().mapToDouble(Double::doubleValue).sum();
        assertThat(frequencySum).isCloseTo(1, within(1e-12));
        assertThat(baseline.latencyHighMs()).isGreaterThan(baseline.latencyLowMs());
    }
}
