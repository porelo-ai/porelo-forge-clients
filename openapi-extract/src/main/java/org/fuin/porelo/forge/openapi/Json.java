package org.fuin.porelo.forge.openapi;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import org.jspecify.annotations.Nullable;

/** Validates the JSON object nodes that extraction requires. */
final class Json {
    private Json() {}

    /** Answers the node as an object, or fails naming what was expected to be one. */
    static ObjectNode requireObject(@Nullable JsonNode node, String name) throws IOException {
        if (!(node instanceof ObjectNode object)) {
            throw new IOException("Expected an object for " + name);
        }
        return object;
    }
}
