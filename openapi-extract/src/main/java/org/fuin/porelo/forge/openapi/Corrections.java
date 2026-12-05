package org.fuin.porelo.forge.openapi;

import com.fasterxml.jackson.core.JsonPointer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/** Applies explicit corrections to a description's text and its extract. */
final class Corrections {
    private final ObjectMapper mapper;

    Corrections(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    /** Replaces literal text before the verified description is parsed. */
    record Replacement(String from, String to) {
        Replacement {
            if (from.isEmpty()) {
                throw new IllegalArgumentException("Replacement source must not be empty");
            }
        }
    }

    /**
     * A property a forge sends that its own description leaves out, added to the extract by name so
     * the strict reading of the tests keeps refusing every other unknown field.
     */
    record Addition(String schema, String property, String json) {
        Addition {
            if (schema.isBlank() || property.isBlank()) {
                throw new IllegalArgumentException(
                        "Addition schema and property names must not be blank");
            }
        }
    }

    /**
     * A value a forge's description gets wrong, set at a JSON pointer inside a kept schema, or from
     * the extract's root when the schema is empty: an existing node is replaced, a missing one
     * under an existing object is added. A pointer without a parent object, and a value the
     * description already has, are refused.
     */
    record Setting(String schema, String pointer, String json) {
        Setting {
            if ((!schema.isEmpty() && schema.isBlank())
                    || !pointer.startsWith("/")
                    || pointer.length() < 2) {
                throw new IllegalArgumentException(
                        "Setting must be [<schema>]#/<JSON pointer>=<JSON value>");
            }
        }
    }

    /** Answers the description's text with every replacement applied, in order. */
    static String replace(String text, List<Replacement> replacements) {
        for (Replacement replacement : replacements) {
            text = text.replace(replacement.from(), replacement.to());
        }
        return text;
    }

    /**
     * Adds the additions to the extract and then sets the settings in it, refusing them all with
     * one problem each when any cannot be applied.
     */
    void correct(ObjectNode extract, List<Addition> additions, List<Setting> settings)
            throws IOException {
        add(extract, additions);
        set(extract, settings);
    }

    private void add(ObjectNode extract, List<Addition> additions) throws IOException {
        List<String> problems = new ArrayList<>();
        for (Addition addition : additions) {
            JsonNode schema = extract.path("components").path("schemas").path(addition.schema());
            if (schema.isMissingNode()) {
                schema = extract.path("definitions").path(addition.schema());
            }
            if (!(schema.path("properties") instanceof ObjectNode properties)) {
                problems.add("No schema with properties to add to: " + addition.schema());
            } else if (properties.has(addition.property())) {
                problems.add(
                        "The description already has "
                                + addition.schema()
                                + "."
                                + addition.property()
                                + "; drop the addition");
            } else {
                properties.set(
                        addition.property(),
                        Json.requireObject(mapper.readTree(addition.json()), "addition"));
            }
        }
        if (!problems.isEmpty()) {
            throw new Problems(problems);
        }
    }

    private void set(ObjectNode extract, List<Setting> settings) throws IOException {
        List<String> problems = new ArrayList<>();
        for (Setting setting : settings) {
            JsonNode schema =
                    setting.schema().isEmpty()
                            ? extract
                            : extract.path("components").path("schemas").path(setting.schema());
            if (schema.isMissingNode()) {
                schema = extract.path("definitions").path(setting.schema());
            }
            JsonPointer pointer = JsonPointer.compile(setting.pointer());
            String name = setting.schema() + "#" + setting.pointer();
            JsonNode value = mapper.readTree(setting.json());
            if (!(schema instanceof ObjectNode)) {
                problems.add("No schema to set in: " + setting.schema());
            } else if (pointer.last().getMatchingProperty().isEmpty()) {
                problems.add("No name to set at: " + name);
            } else if (!(schema.at(pointer.head()) instanceof ObjectNode parent)) {
                problems.add("No object to set in: " + name);
            } else if (value == null || value.isMissingNode()) {
                problems.add("No JSON value to set at: " + name);
            } else if (value.equals(parent.get(pointer.last().getMatchingProperty()))) {
                problems.add("The description already has " + name + "; drop the setting");
            } else {
                parent.set(pointer.last().getMatchingProperty(), value);
            }
        }
        if (!problems.isEmpty()) {
            throw new Problems(problems);
        }
    }
}
