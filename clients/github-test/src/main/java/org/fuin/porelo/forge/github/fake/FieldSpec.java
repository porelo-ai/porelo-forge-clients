package org.fuin.porelo.forge.github.fake;

import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * A project field a generated board is to have, by the name and type a program maps it by.
 *
 * @param name the field's name, such as {@code Status}
 * @param dataType {@code SINGLE_SELECT}, {@code TEXT} or {@code NUMBER}
 * @param options a single-select field's option names in their order, empty for the others
 */
public record FieldSpec(String name, String dataType, List<String> options) {
    private static final Set<String> TYPES = Set.of("SINGLE_SELECT", "TEXT", "NUMBER");

    /** Requires a name, a known type, and options exactly for a single-select field. */
    public FieldSpec {
        Objects.requireNonNull(name, "name");
        if (name.isBlank()) throw new IllegalArgumentException("Expected a field name");
        if (!TYPES.contains(dataType))
            throw new IllegalArgumentException("Expected one of " + TYPES + ": " + dataType);
        options = List.copyOf(options);
        if (dataType.equals("SINGLE_SELECT") == options.isEmpty())
            throw new IllegalArgumentException(
                    "Expected options for a single-select field and none for another: " + name);
        if (Set.copyOf(options).size() != options.size())
            throw new IllegalArgumentException("Expected distinct options: " + name);
    }

    /** A single-select field with its options in order. */
    public static FieldSpec singleSelect(String name, String... options) {
        return new FieldSpec(name, "SINGLE_SELECT", List.of(options));
    }

    /** A text field. */
    public static FieldSpec text(String name) {
        return new FieldSpec(name, "TEXT", List.of());
    }

    /** A number field. */
    public static FieldSpec number(String name) {
        return new FieldSpec(name, "NUMBER", List.of());
    }
}
