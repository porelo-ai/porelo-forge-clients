package org.fuin.porelo.forge.github.fake;

import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The cost model's bounds, so the fake never sleeps forever or charges a time before its start. */
class CostModelTest {
    // Prevents a wait factor that every comparison lets through, NaN, or one that waits forever.
    @Test
    void aWaitFactorThatIsNoFiniteNumberIsRefused() {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> CostModel.measured().waiting(Double.NaN));
        assertThatIllegalArgumentException()
                .isThrownBy(() -> CostModel.measured().waiting(Double.POSITIVE_INFINITY));
    }

    // Prevents a negative latency from ending an answer before it started.
    @Test
    void aNegativeLatencyIsRefused() {
        assertThatIllegalArgumentException()
                .isThrownBy(
                        () ->
                                new CostModel(
                                        Map.of("GET one", Duration.ofMillis(-1)),
                                        Duration.ZERO,
                                        1,
                                        0));
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new CostModel(Map.of(), Duration.ofMillis(-1), 1, 0));
    }
}
