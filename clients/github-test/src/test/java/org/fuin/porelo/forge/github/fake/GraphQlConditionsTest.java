package org.fuin.porelo.forge.github.fake;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import org.junit.jupiter.api.Test;

/** A field's {@code @include(if:)} and {@code @skip(if:)}, from a variable or a literal. */
class GraphQlConditionsTest {
    private static final String DOCUMENT =
            "query Q($with: Boolean!, $without: Boolean!) { a @include(if: $with) { id }"
                    + " b @skip(if: $without) { id } c @include(if: true) d @skip(if: true)"
                    + " e @deprecated { id } }";

    private static List<String> included(String variables) throws Exception {
        GraphQlDocument.Parsed parsed = GraphQlDocument.read(DOCUMENT);
        JsonNode sent = parsed.variables(Raw.JSON.readTree(variables));
        return parsed.selection().stream()
                .filter(field -> field.included(sent))
                .map(GraphQlDocument.Field::name)
                .toList();
    }

    // Prevents the fake from answering a field GitHub leaves out, or leaving out one it answers:
    // each condition is taken from its variable or its literal, and any other directive is dropped.
    @Test
    void eachConditionSelectsAsGraphQlDoes() throws Exception {
        assertThat(included("{\"with\":true,\"without\":false}"))
                .containsExactly("a", "b", "c", "e");
        assertThat(included("{\"with\":false,\"without\":true}")).containsExactly("c", "e");
    }

    // Prevents a fragment spread under a condition from being answered and charged as if selected.
    @Test
    void aSpreadKeepsItsCondition() throws Exception {
        GraphQlDocument.Parsed parsed =
                GraphQlDocument.read(
                        "query Q($with: Boolean!) { a { ... on Issue @include(if: $with) { id }"
                                + " ...F @skip(if: true) } } fragment F on Issue { id }");
        JsonNode sent = parsed.variables(Raw.JSON.readTree("{\"with\":false}"));
        assertThat(parsed.selection().getFirst().selection())
                .extracting(field -> field.included(sent))
                .containsExactly(false, false);
    }

    // Prevents a condition that is no Boolean, or one without its argument, from passing unread.
    @Test
    void aConditionThatIsNoBooleanIsRefused() {
        assertThatExceptionOfType(GraphQlDocument.Unreadable.class)
                .isThrownBy(() -> included("{\"with\":\"yes\",\"without\":false}"));
        assertThatExceptionOfType(GraphQlDocument.Unreadable.class)
                .isThrownBy(() -> GraphQlDocument.read("{ a @include { id } }"));
    }
}
