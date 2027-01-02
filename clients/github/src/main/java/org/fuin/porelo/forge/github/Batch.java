package org.fuin.porelo.forge.github;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * The answer to an aliased GraphQL mutation: one outcome per part, in the order the caller gave
 * them. GitHub may save some parts and refuse others, a rate limit among the reasons, so a caller
 * checks {@link #complete()} before it reads the batch as done and keeps the saved parts' values,
 * so its next try does not make them again.
 *
 * @param outcomes one per part sent, in the caller's order
 * @param rateLimit what the answer's headers said of the rate limit, or null when they said
 *     nothing; of several requests the one that leaves fewest, with the longest {@code Retry-After}
 *     of any unless its own reset is later; a mutation cannot ask for its cost in points
 * @param rateLimitDelay how long to wait after a rate limit whose answer names no wait
 */
public record Batch<T>(
        List<Outcome<T>> outcomes, @Nullable RateLimit rateLimit, Duration rateLimitDelay) {
    /** Keeps the outcomes from changing after the batch is read, and requires a positive wait. */
    public Batch {
        outcomes = List.copyOf(outcomes);
        if (rateLimitDelay.isNegative() || rateLimitDelay.isZero()) {
            throw new IllegalArgumentException("The rate-limit delay must be positive");
        }
    }

    /** Returns whether GitHub saved every part. */
    public boolean complete() {
        return outcomes.stream().allMatch(Outcome::saved);
    }

    /** Returns whether GitHub refused any part for its rate limit, so a later try may pass. */
    public boolean rateLimited() {
        return outcomes.stream().anyMatch(Outcome::rateLimited);
    }

    /**
     * Returns how long to wait before trying the refused parts again, or null when no part was
     * refused for the rate limit: the wait GitHub named, else the client's default; {@link
     * #namedDelay()} tells them apart.
     */
    public @Nullable Duration delay() {
        return delay(Instant.now());
    }

    /**
     * Returns the wait GitHub named, as {@link GitHubException#namedDelay()} does, or null when it
     * named none and when no part was refused for the rate limit.
     */
    public @Nullable Duration namedDelay() {
        return namedDelay(Instant.now());
    }

    @Nullable Duration namedDelay(Instant now) {
        return rateLimited() ? RateLimit.named(rateLimit, now) : null;
    }

    @Nullable Duration delay(Instant now) {
        return rateLimited() ? RateLimit.delay(rateLimit, now, rateLimitDelay) : null;
    }

    /** Returns whether any part may or may not have been saved, so the caller reads it back. */
    public boolean unknown() {
        return outcomes.stream().anyMatch(Outcome::isUnknown);
    }

    /** What became of one part. */
    public enum Kind {
        /** GitHub saved it. */
        SAVED,
        /** GitHub refused it; nothing of it was saved. */
        REFUSED,
        /** GitHub refused it for its rate limit, so a later try may pass. */
        RATE_LIMITED,
        /**
         * Its request was sent and its answer failed or could not be read: GitHub may have saved
         * it, so the caller reads it back before sending it again.
         */
        UNKNOWN,
        /** It was not sent, so it may be sent again. */
        NOT_SENT
    }

    /**
     * One part of a batch: what GitHub saved, or a message, scrubbed of credentials, saying why it
     * was not saved, GitHub's own where it gave one.
     *
     * @param value what GitHub answered for the part, null unless it saved it, and null for a saved
     *     part whose call says it reads nothing back for it
     * @param error why the part was not saved, null when it was
     * @param kind what became of the part
     */
    public record Outcome<T>(@Nullable T value, @Nullable String error, Kind kind) {
        /** Holds an error unless saved, and a value only when saved. */
        public Outcome {
            Objects.requireNonNull(kind, "kind");
            if ((kind == Kind.SAVED) == (error != null) || (value != null && error != null)) {
                throw new IllegalArgumentException("An outcome is a value or an error");
            }
        }

        /** Returns whether GitHub saved this part. */
        public boolean saved() {
            return kind == Kind.SAVED;
        }

        /** Returns whether GitHub refused the part for its rate limit, so a later try may pass. */
        public boolean rateLimited() {
            return kind == Kind.RATE_LIMITED;
        }

        /** Returns whether GitHub may or may not have saved the part. */
        public boolean isUnknown() {
            return kind == Kind.UNKNOWN;
        }

        /** Returns whether the part was not sent. */
        public boolean isNotSent() {
            return kind == Kind.NOT_SENT;
        }

        /** Makes the outcome of a saved part. */
        public static <T> Outcome<T> of(T value) {
            return new Outcome<>(Objects.requireNonNull(value, "value"), null, Kind.SAVED);
        }

        /**
         * Makes the outcome of a saved part whose call reads nothing back for it, or found nothing
         * to read back.
         */
        public static <T> Outcome<T> savedWithout() {
            return new Outcome<>(null, null, Kind.SAVED);
        }

        /** Makes the outcome of a refused part. */
        public static <T> Outcome<T> refused(String error) {
            return new Outcome<>(null, Objects.requireNonNull(error, "error"), Kind.REFUSED);
        }

        /** Makes the outcome of a part refused for GitHub's rate limit. */
        public static <T> Outcome<T> rateLimited(String error) {
            return new Outcome<>(null, Objects.requireNonNull(error, "error"), Kind.RATE_LIMITED);
        }

        /** Makes the outcome of a part GitHub may or may not have saved. */
        public static <T> Outcome<T> unknown(String error) {
            return new Outcome<>(null, Objects.requireNonNull(error, "error"), Kind.UNKNOWN);
        }

        /** Makes the outcome of a part that was not sent. */
        public static <T> Outcome<T> notSent(String error) {
            return new Outcome<>(null, Objects.requireNonNull(error, "error"), Kind.NOT_SENT);
        }
    }
}
