package org.fuin.porelo.forge.http;

import java.net.http.HttpHeaders;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Locale;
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
    public static @Nullable RateLimit read(HttpHeaders headers, Instant now) {
        RateLimit found =
                new RateLimit(
                        count(headers, "x-ratelimit-limit"),
                        count(headers, "x-ratelimit-remaining"),
                        reset(headers),
                        retryAfter(headers.firstValue("retry-after").orElse(""), now));
        return found.equals(new RateLimit(null, null, null, null)) ? null : found;
    }

    /**
     * Returns the wait the answer asks for: its {@code retry-after}, else the time until the reset
     * when no request is left, 0 for a time already past. Null when it asks for none.
     */
    public @Nullable Duration delay(Instant now) {
        if (retryAfter != null) return retryAfter;
        if (reset == null || remaining == null || remaining > 0) return null;
        Duration until = Duration.between(now, reset);
        return until.isNegative() ? Duration.ZERO : until;
    }

    /** Keeps of an answer's headers those read here, each only when it can be read. */
    static HttpHeaders only(HttpHeaders headers) {
        return HttpHeaders.of(
                headers.map(),
                (name, value) ->
                        switch (name.toLowerCase(Locale.ROOT)) {
                            case "x-ratelimit-limit",
                                    "x-ratelimit-remaining",
                                    "x-ratelimit-reset" ->
                                    count(value) != null;
                            case "retry-after" -> retryAfter(value, Instant.EPOCH) != null;
                            default -> false;
                        });
    }

    private static @Nullable Long count(HttpHeaders headers, String name) {
        return count(headers.firstValue(name).orElse(""));
    }

    private static @Nullable Long count(String text) {
        String value = text.strip();
        return value.matches("[0-9]{1,18}") ? Long.valueOf(value) : null;
    }

    private static @Nullable Instant reset(HttpHeaders headers) {
        Long seconds = count(headers, "x-ratelimit-reset");
        if (seconds == null) {
            return null;
        }
        try {
            return Instant.ofEpochSecond(seconds);
        } catch (DateTimeException ex) {
            return null;
        }
    }

    private static @Nullable Duration retryAfter(String text, Instant now) {
        Long seconds = count(text);
        if (seconds != null) {
            return Duration.ofSeconds(seconds);
        }
        String value = text.strip();
        try {
            Instant at =
                    ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
            Duration until = Duration.between(now, at);
            return until.isNegative() ? Duration.ZERO : until;
        } catch (DateTimeParseException ex) {
            return null;
        }
    }
}
