package org.fuin.porelo.forge.github.fake;

import java.time.Duration;
import java.util.Objects;

/**
 * One request the fake answered, as its record holds it.
 *
 * @param method the request's method
 * @param path the request's path, without its query
 * @param kind the request's kind, as its route named it, or {@code unknown} when none did
 * @param status the answer's status
 * @param bytes the answer body's bytes
 * @param charged the time the cost model charged for it
 * @param fault the fault the fault plan applied to it, or {@code none}
 * @param start when GitHub would have begun it, as charged, from the record's start: the latest end
 *     of the answers already sent when it arrived
 * @param end when GitHub would have answered it, its start plus its charge
 */
public record Served(
        String method,
        String path,
        String kind,
        int status,
        long bytes,
        Duration charged,
        String fault,
        Duration start,
        Duration end) {
    /** Requires every part. */
    public Served {
        Objects.requireNonNull(method, "method");
        Objects.requireNonNull(path, "path");
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(charged, "charged");
        Objects.requireNonNull(fault, "fault");
    }

    /** Returns whether the answer was a 304, a conditional request whose tag still held. */
    public boolean notModified() {
        return status == 304;
    }
}
