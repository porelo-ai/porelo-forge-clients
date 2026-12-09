package org.fuin.porelo.forge.github.fake;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * What the fake answers to one request.
 *
 * @param status the HTTP status
 * @param headers the answer's headers, beyond the rate limit's, which the fake adds
 * @param body the body, empty for none
 */
public record Reply(int status, Map<String, String> headers, byte[] body) {
    /** Keeps the headers from changing. */
    public Reply {
        headers = Map.copyOf(headers);
        Objects.requireNonNull(body, "body");
    }

    /** A JSON answer. */
    public static Reply json(int status, JsonNode body) {
        return json(status, body, Map.of());
    }

    /** A JSON answer with headers of its own, such as an {@code ETag} or a {@code Link}. */
    public static Reply json(int status, JsonNode body, Map<String, String> headers) {
        Map<String, String> all = new LinkedHashMap<>(headers);
        all.put("Content-Type", "application/json; charset=utf-8");
        return new Reply(status, all, body.toString().getBytes(StandardCharsets.UTF_8));
    }

    /** An answer without a body, such as a 204 or a 304. */
    public static Reply empty(int status, Map<String, String> headers) {
        return new Reply(status, headers, new byte[0]);
    }
}
