package org.fuin.porelo.forge.github;

import java.time.Duration;
import java.util.Objects;

/**
 * One answer a client read, as its listener receives it: every answer with a status counts, a 304
 * and a refused or cut-off one included; a request that got no answer, or whose thread was
 * interrupted while it waited or read, does not.
 *
 * @param method the request's method, such as {@code GET} or {@code POST}
 * @param path the request's path, without its host or query, such as {@code /graphql}; each step of
 *     a followed redirect is told on its own, with the path it asked for
 * @param status the answer's status
 * @param bytes how many bytes of the answer's body were read, as GitHub sent them; the client asks
 *     for no compression, so they are the body's own. An answer past its bound counts what was read
 *     up to the stop, and one refused unread counts 0
 * @param time from sending the request to the end of reading its answer
 */
public record Exchange(String method, String path, int status, long bytes, Duration time) {
    /** Requires every part, and a count of 0 or more. */
    public Exchange {
        Objects.requireNonNull(method, "method");
        Objects.requireNonNull(path, "path");
        Objects.requireNonNull(time, "time");
        if (bytes < 0) throw new IllegalArgumentException("Expected a count of 0 or more");
    }
}
