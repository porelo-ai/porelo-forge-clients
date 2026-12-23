package org.fuin.porelo.forge.http;

import java.time.Duration;
import java.util.Objects;

/**
 * What a caller knows of a request before it is sent, bound to {@link Http#BEFORE}.
 *
 * @param attempt the number of the try, 1 for the first
 * @param queued how long the call waited for its turn
 * @param held how long the call was held back, such as by a rate limit
 * @param reason why it was held or tried again, a fixed word of the caller's; empty for none
 */
public record Before(int attempt, Duration queued, Duration held, String reason) {
    /** Requires a try of 1 or more and waits of 0 or more. */
    public Before {
        Objects.requireNonNull(reason, "reason");
        if (attempt < 1 || queued.isNegative() || held.isNegative()) {
            throw new IllegalArgumentException("Expected a try of 1 or more and no negative wait");
        }
    }
}
