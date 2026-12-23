package org.fuin.porelo.forge.github;

import java.net.http.HttpHeaders;
import java.time.Duration;
import java.time.Instant;
import org.jspecify.annotations.Nullable;

/**
 * What an answer says of a rate limit. A value the answer does not carry, or carries in a form that
 * cannot be read, is null.
 *
 * @param limit the requests allowed in the window
 * @param remaining the requests left in the window
 * @param reset when the window starts anew
 * @param retryAfter how long the answer asks to wait
 */
public record RateLimit(
        @Nullable Long limit,
        @Nullable Long remaining,
        @Nullable Instant reset,
        @Nullable Duration retryAfter) {

    /** Reads an answer's headers, or null when it has none of them. */
    static @Nullable RateLimit read(HttpHeaders headers, Instant now) {
        var read = org.fuin.porelo.forge.http.RateLimit.read(headers, now);
        return read == null
                ? null
                : new RateLimit(read.limit(), read.remaining(), read.reset(), read.retryAfter());
    }

    /**
     * How long to wait: what the answer asks, else until the reset unless requests remain, else the
     * caller's wait. With requests left the limit was a secondary one, which the reset does not
     * end.
     */
    static Duration delay(@Nullable RateLimit limit, Instant now, Duration withoutAWord) {
        if (limit != null && limit.retryAfter() != null) {
            return limit.retryAfter();
        }
        boolean requestsLeft = limit != null && limit.remaining() != null && limit.remaining() > 0;
        if (limit != null && limit.reset() != null && !requestsLeft) {
            Duration until = Duration.between(now, limit.reset());
            return until.isNegative() ? Duration.ZERO : until;
        }
        return withoutAWord;
    }
}
