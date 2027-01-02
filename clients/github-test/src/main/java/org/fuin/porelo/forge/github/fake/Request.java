package org.fuin.porelo.forge.github.fake;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * One request the fake received.
 *
 * @param method the HTTP method, upper case
 * @param path the path without its query, such as {@code /repos/o/r/issues}
 * @param query the query's parameters, decoded, each with its values in order
 * @param headers the request's headers, names in lower case, the first value of each
 * @param body the body as sent, empty for none
 * @param operation a GraphQL request's operation name, such as {@code ProjectItems}, null for REST
 *     or an unnamed document
 * @param document a GraphQL request's document, null for REST
 * @param variables a GraphQL request's variables, null for REST
 */
public record Request(
        String method,
        String path,
        Map<String, List<String>> query,
        Map<String, String> headers,
        byte[] body,
        @Nullable String operation,
        @Nullable String document,
        @Nullable JsonNode variables) {
    /** Requires every part a request has. */
    public Request {
        Objects.requireNonNull(method, "method");
        Objects.requireNonNull(path, "path");
        query = Map.copyOf(query);
        headers = Map.copyOf(headers);
        Objects.requireNonNull(body, "body");
    }

    /** Returns whether this is a GraphQL request. */
    public boolean graphQl() {
        return document != null;
    }

    /** Whether this is a GraphQL mutation or a REST request of any method but GET and HEAD. */
    boolean write() {
        return document != null
                ? document.stripLeading().startsWith("mutation")
                : !method.equals("GET") && !method.equals("HEAD");
    }

    /** Returns the first value of a query parameter, or null. */
    public @Nullable String parameter(String name) {
        List<String> values = query.get(name);
        return values == null || values.isEmpty() ? null : values.getFirst();
    }

    /** Returns a header's value, by its name in any case, or null. */
    public @Nullable String header(String name) {
        return headers.get(name.toLowerCase(java.util.Locale.ROOT));
    }
}
