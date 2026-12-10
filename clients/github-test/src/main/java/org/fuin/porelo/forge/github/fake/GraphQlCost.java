package org.fuin.porelo.forge.github.fake;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * A GraphQL query's cost in points as GitHub documents it: the requests needed to fulfil each
 * connection, taking its {@code first} or {@code last} as if every page were full and multiplying a
 * nested connection by the nodes of each connection around it, divided by 100 and rounded, at least
 * 1. The cost follows what the document asks, never what the board holds. A {@code nodes(ids:)}
 * list multiplies what it selects by its ids, as the recordings {@code issueBoard} and {@code
 * readIssueComments} cost it.
 */
final class GraphQlCost {
    /** The page a connection is charged at when its size is not given: GitHub's largest. */
    private static final int MOST_PAGE = 100;

    private GraphQlCost() {}

    /** The points the document costs with the variables given, their defaults taken. */
    static int of(GraphQlDocument.Parsed document, JsonNode variables) {
        double requests = requests(document.selection(), 1, document, variables, 1);
        return (int) Math.max(1, Math.min(Integer.MAX_VALUE, Math.round(requests / 100)));
    }

    private static double requests(
            List<GraphQlDocument.Field> selection,
            double around,
            GraphQlDocument.Parsed document,
            JsonNode variables,
            int depth) {
        // A spread of a fragment that spreads itself is no document GitHub runs; stop at the
        // reader's own depth rather than follow it.
        if (depth > GraphQlDocument.MOST_DEPTH) return 0;
        double total = 0;
        for (GraphQlDocument.Field field : selection) {
            // A field its @include or @skip leaves out costs nothing, as GitHub never reads it.
            if (!field.included(variables)) continue;
            if (field.name().equals("...")) {
                List<GraphQlDocument.Field> spread =
                        field.selection().isEmpty()
                                ? document.fragments().getOrDefault(field.alias(), List.of())
                                : field.selection();
                total += requests(spread, around, document, variables, depth + 1);
                continue;
            }
            Map<String, GraphQlDocument.Value> arguments = field.arguments();
            double inner = around;
            if (arguments.containsKey("first") || arguments.containsKey("last")) {
                GraphQlDocument.Value size =
                        arguments.containsKey("first")
                                ? arguments.get("first")
                                : arguments.get("last");
                total += around;
                inner = around * page(size == null ? null : size.resolve(variables));
            } else if (field.name().equals("nodes") && arguments.containsKey("ids")) {
                GraphQlDocument.Value ids = arguments.get("ids");
                JsonNode list = ids == null ? null : ids.resolve(variables);
                inner = around * (list != null && list.isArray() ? list.size() : 1);
            }
            total += requests(field.selection(), inner, document, variables, depth + 1);
        }
        return total;
    }

    private static int page(@Nullable JsonNode size) {
        if (size == null || !size.canConvertToInt()) return MOST_PAGE;
        return Math.clamp(size.asInt(), 0, MOST_PAGE);
    }
}
