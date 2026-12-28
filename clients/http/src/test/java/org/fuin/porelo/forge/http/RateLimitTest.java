package org.fuin.porelo.forge.http;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/** Reads the wait out of what an answer says of a limit. */
class RateLimitTest {
    private static final Instant NOW = Instant.parse("2030-01-01T00:00:00Z");
    private static final Instant LATER = NOW.plusSeconds(30);
    private static final Duration ASKED = Duration.ofSeconds(7);

    // Prevents a caller from asking again too early, or waiting for a limit that is not spent.
    @Test
    void theDelayIsTheWaitAskedElseTheTimeUntilTheResetOfASpentLimit() {
        assertThat(delay(0L, LATER, ASKED)).as("the wait asked first").isEqualTo(ASKED);
        assertThat(delay(0L, LATER, null)).as("until the reset").isEqualTo(Duration.ofSeconds(30));
        assertThat(delay(0L, NOW.minusSeconds(1), null))
                .as("a reset in the past")
                .isEqualTo(Duration.ZERO);
        assertThat(delay(1L, LATER, null)).as("with a request left").isNull();
        assertThat(delay(null, LATER, null)).as("with nothing said of what is left").isNull();
        assertThat(delay(0L, null, null)).as("without a reset").isNull();
    }

    private static @Nullable Duration delay(
            @Nullable Long remaining, @Nullable Instant reset, @Nullable Duration retryAfter) {
        return new RateLimit(null, remaining, reset, retryAfter).delay(NOW);
    }
}
