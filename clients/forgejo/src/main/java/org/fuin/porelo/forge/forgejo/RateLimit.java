package org.fuin.porelo.forge.forgejo;

import java.net.http.HttpHeaders;
import java.time.Duration;
import java.time.Instant;
import org.jspecify.annotations.Nullable;

/**
 * What an answer says of a rate limit. A value the answer does not carry, or carries in a form that
 * cannot be read, is null. Forgejo 17 has no limiter of its own; these come from what stands before
 * it, such as a reverse proxy.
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

    /** How long to wait: what the answer asks, else until the reset, else the caller's wait. */
    static Duration delay(@Nullable RateLimit limit, Instant now, Duration withoutAWord) {
        if (limit == null) {
            return withoutAWord;
        }
        Duration asked = limit.told().delay(now);
        if (asked != null) {
            return asked;
        }
        if (limit.reset() != null) {
            Duration until = Duration.between(now, limit.reset());
            return until.isNegative() ? Duration.ZERO : until;
        }
        return withoutAWord;
    }

    private org.fuin.porelo.forge.http.RateLimit told() {
        return new org.fuin.porelo.forge.http.RateLimit(limit, remaining, reset, retryAfter);
    }
}
