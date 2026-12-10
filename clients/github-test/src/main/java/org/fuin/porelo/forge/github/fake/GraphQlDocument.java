package org.fuin.porelo.forge.github.fake;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.MissingNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * A GraphQL query document read by its structure, so a read answered from it does not depend on the
 * document's whitespace, commas, comments, argument order or alias names: the first operation's
 * name, its variables' defaults and its selection, each field with its alias, name, arguments by
 * name and own selection; and the fragments by name. A fragment spread is kept by its name. Of the
 * directives only {@code @include(if:)} and {@code @skip(if:)} on a field or a fragment spread are
 * kept, as its conditions; every other directive is read and dropped.
 */
final class GraphQlDocument {
    private static final JsonNodeFactory JSON = JsonNodeFactory.instance;

    /**
     * The deepest selection, list or object literal and list type read; a deeper one is refused
     * rather than followed, so no document overflows the reader's stack.
     */
    static final int MOST_DEPTH = 64;

    /** A document GraphQL could not read. */
    static final class Unreadable extends RuntimeException {
        Unreadable(String message) {
            super(message, null, false, false);
        }
    }

    /** An argument's value: a variable by its name, or a literal. */
    record Value(@Nullable String variable, JsonNode literal) {
        /** The value, a variable's taken from the variables sent, missing when not sent. */
        JsonNode resolve(JsonNode variables) {
            if (variable == null) return literal;
            JsonNode sent = variables.get(variable);
            return sent == null ? MissingNode.getInstance() : sent;
        }
    }

    /**
     * A field's {@code @include(if:)}, when {@code include}, or {@code @skip(if:)}, and its
     * argument.
     */
    record Condition(boolean include, Value test) {
        /** Whether the field stands under this condition with the variables given. */
        boolean holds(JsonNode variables) {
            JsonNode value = test.resolve(variables);
            if (!value.isBoolean())
                throw new Unreadable(
                        "@" + (include ? "include" : "skip") + "(if:) takes a Boolean");
            return value.asBoolean() == include;
        }
    }

    /**
     * A field selected: its alias, or its name when it has none, its name, its arguments by name,
     * its own selection, and the conditions it is selected under; a fragment spread has the name
     * {@code ...} and its fragment as alias.
     */
    record Field(
            String alias,
            String name,
            Map<String, Value> arguments,
            List<Field> selection,
            List<Condition> conditions) {
        /** A field selected under no condition. */
        Field(String alias, String name, Map<String, Value> arguments, List<Field> selection) {
            this(alias, name, arguments, selection, List.of());
        }

        /** Whether every condition holds with the variables given, as GraphQL selects the field. */
        boolean included(JsonNode variables) {
            for (Condition condition : conditions) if (!condition.holds(variables)) return false;
            return true;
        }
    }

    /**
     * A document read: its first operation's name, null when it has none, the defaults of its
     * variables, its selection, and the selection of each fragment by the fragment's name.
     */
    record Parsed(
            @Nullable String name,
            Map<String, JsonNode> defaults,
            List<Field> selection,
            Map<String, List<Field>> fragments) {
        /** The variables sent, with each variable not sent taking its default. */
        JsonNode variables(@Nullable JsonNode sent) {
            if (defaults.isEmpty()) return sent == null ? MissingNode.getInstance() : sent;
            if (sent != null && !sent.isObject() && !sent.isMissingNode() && !sent.isNull())
                return sent;
            ObjectNode all = JSON.objectNode();
            defaults.forEach(all::set);
            if (sent != null && sent.isObject()) all.setAll((ObjectNode) sent);
            return all;
        }
    }

    private GraphQlDocument() {}

    /** The selection of the document's first operation. */
    static List<Field> operation(String document) {
        return read(document).selection();
    }

    /** The document read whole. */
    static Parsed read(String document) {
        return new Reader(document).document();
    }

    /** Reads the little of GraphQL's grammar a query holds. */
    private static final class Reader {
        private final String text;
        private int at;

        Reader(String text) {
            this.text = text;
        }

        Parsed document() {
            List<Field> first = null;
            String firstName = null;
            Map<String, JsonNode> firstDefaults = Map.of();
            Map<String, List<Field>> fragments = new LinkedHashMap<>();
            skip();
            while (at < text.length()) {
                if (peek() == '{') {
                    List<Field> selection = selection(1);
                    if (first == null) first = selection;
                } else {
                    String keyword = name();
                    switch (keyword) {
                        case "query", "mutation", "subscription" -> {
                            String name = null;
                            if (Character.isLetter(peek()) || peek() == '_') name = name();
                            Map<String, JsonNode> defaults =
                                    peek() == '(' ? definitions() : Map.of();
                            directives();
                            List<Field> selection = selection(1);
                            if (first == null) {
                                first = selection;
                                firstName = name;
                                firstDefaults = defaults;
                            }
                        }
                        case "fragment" -> {
                            String name = name();
                            if (!name().equals("on")) throw unreadable("Expected on");
                            name();
                            directives();
                            fragments.put(name, selection(1));
                        }
                        default -> throw unreadable("Unexpected " + keyword);
                    }
                }
                skip();
            }
            if (first == null) throw unreadable("The document holds no operation");
            return new Parsed(firstName, firstDefaults, first, fragments);
        }

        private Map<String, JsonNode> definitions() {
            expect('(');
            Map<String, JsonNode> defaults = new LinkedHashMap<>();
            while (peek() != ')') {
                expect('$');
                String name = name();
                expect(':');
                type(1);
                if (peek() == '=') {
                    at++;
                    skip();
                    Value value = value();
                    if (value.variable() != null)
                        throw unreadable("A default names the variable $" + value.variable());
                    defaults.put(name, value.literal());
                }
                directives();
            }
            expect(')');
            return defaults;
        }

        private void type(int depth) {
            if (peek() == '[') {
                if (depth > MOST_DEPTH) throw unreadable("A list type is nested too deep");
                expect('[');
                type(depth + 1);
                expect(']');
            } else {
                name();
            }
            if (peek() == '!') expect('!');
        }

        /** Reads the directives in place, keeping only {@code @include} and {@code @skip}. */
        private List<Condition> directives() {
            List<Condition> conditions = new ArrayList<>();
            while (peek() == '@') {
                expect('@');
                String name = name();
                Map<String, Value> arguments = peek() == '(' ? arguments() : Map.of();
                if (name.equals("include") || name.equals("skip")) {
                    Value test = arguments.get("if");
                    if (test == null || arguments.size() != 1)
                        throw unreadable("@" + name + " takes one argument, if");
                    conditions.add(new Condition(name.equals("include"), test));
                }
            }
            return conditions;
        }

        private List<Field> selection(int depth) {
            if (depth > MOST_DEPTH) throw unreadable("A selection is nested too deep");
            expect('{');
            List<Field> fields = new ArrayList<>();
            while (peek() != '}') {
                if (text.startsWith("...", at)) {
                    at += 3;
                    skip();
                    if (peek() == '{' || peek() == '@') {
                        List<Condition> conditions = directives();
                        fields.add(
                                new Field("", "...", Map.of(), selection(depth + 1), conditions));
                        continue;
                    }
                    String named = name();
                    if (named.equals("on")) {
                        name();
                        List<Condition> conditions = directives();
                        fields.add(
                                new Field("", "...", Map.of(), selection(depth + 1), conditions));
                    } else {
                        fields.add(new Field(named, "...", Map.of(), List.of(), directives()));
                    }
                    continue;
                }
                String alias = name();
                String name = alias;
                if (peek() == ':') {
                    expect(':');
                    name = name();
                }
                Map<String, Value> arguments = peek() == '(' ? arguments() : Map.of();
                List<Condition> conditions = directives();
                List<Field> inner = peek() == '{' ? selection(depth + 1) : List.of();
                fields.add(new Field(alias, name, arguments, inner, conditions));
            }
            expect('}');
            return fields;
        }

        private Map<String, Value> arguments() {
            expect('(');
            Map<String, Value> arguments = new LinkedHashMap<>();
            while (peek() != ')') {
                String name = name();
                expect(':');
                arguments.put(name, value());
            }
            expect(')');
            return arguments;
        }

        private Value value() {
            char c = peek();
            if (c == '$') {
                expect('$');
                return new Value(name(), MissingNode.getInstance());
            }
            return new Value(null, literal(1));
        }

        private JsonNode literal(int depth) {
            char c = peek();
            if (c == '"') return JSON.textNode(string());
            if ((c == '[' || c == '{') && depth > MOST_DEPTH)
                throw unreadable("A list or object value is nested too deep");
            if (c == '[') {
                expect('[');
                ArrayNode list = JSON.arrayNode();
                while (peek() != ']') list.add(literal(depth + 1));
                expect(']');
                return list;
            }
            if (c == '{') {
                expect('{');
                ObjectNode object = JSON.objectNode();
                while (peek() != '}') {
                    String name = name();
                    expect(':');
                    object.set(name, literal(depth + 1));
                }
                expect('}');
                return object;
            }
            if (c == '-' || Character.isDigit(c)) return number();
            String name = name();
            return switch (name) {
                case "true" -> JSON.booleanNode(true);
                case "false" -> JSON.booleanNode(false);
                case "null" -> JSON.nullNode();
                default -> JSON.textNode(name);
            };
        }

        private JsonNode number() {
            int start = at;
            if (text.charAt(at) == '-') at++;
            while (at < text.length() && "0123456789.eE+-".indexOf(text.charAt(at)) >= 0) at++;
            String digits = text.substring(start, at);
            skip();
            try {
                if (digits.matches("-?\\d+")) return JSON.numberNode(Long.parseLong(digits));
                return JSON.numberNode(Double.parseDouble(digits));
            } catch (NumberFormatException unreadable) {
                throw unreadable("Not a number: " + digits);
            }
        }

        private String string() {
            if (text.startsWith("\"\"\"", at)) {
                int end = text.indexOf("\"\"\"", at + 3);
                if (end < 0) throw unreadable("An unclosed block string");
                String value = text.substring(at + 3, end);
                at = end + 3;
                skip();
                return value;
            }
            at++;
            StringBuilder value = new StringBuilder();
            while (true) {
                if (at >= text.length()) throw unreadable("An unclosed string");
                char c = text.charAt(at++);
                if (c == '"') break;
                if (c == '\\') {
                    if (at >= text.length()) throw unreadable("An unclosed string");
                    char escaped = text.charAt(at++);
                    switch (escaped) {
                        case 'n' -> value.append('\n');
                        case 't' -> value.append('\t');
                        case 'r' -> value.append('\r');
                        case 'b' -> value.append('\b');
                        case 'f' -> value.append('\f');
                        case 'u' -> {
                            if (at + 4 > text.length()) throw unreadable("A short escape");
                            try {
                                value.append(
                                        (char) Integer.parseInt(text.substring(at, at + 4), 16));
                            } catch (NumberFormatException bad) {
                                throw unreadable("A malformed escape");
                            }
                            at += 4;
                        }
                        default -> value.append(escaped);
                    }
                } else {
                    value.append(c);
                }
            }
            skip();
            return value.toString();
        }

        private String name() {
            int start = at;
            while (at < text.length()
                    && (Character.isLetterOrDigit(text.charAt(at)) || text.charAt(at) == '_')) at++;
            if (start == at || Character.isDigit(text.charAt(start)))
                throw unreadable("Expected a name at " + start);
            String name = text.substring(start, at);
            skip();
            return name;
        }

        /** Skips what GraphQL ignores: white space, commas and comments. */
        private void skip() {
            while (at < text.length()) {
                char c = text.charAt(at);
                if (Character.isWhitespace(c) || c == ',' || c == '﻿') {
                    at++;
                } else if (c == '#') {
                    while (at < text.length() && text.charAt(at) != '\n' && text.charAt(at) != '\r')
                        at++;
                } else {
                    return;
                }
            }
        }

        private char peek() {
            if (at >= text.length()) throw unreadable("The document ends early");
            return text.charAt(at);
        }

        private void expect(char c) {
            if (peek() != c) throw unreadable("Expected " + c + " at " + at);
            at++;
            skip();
        }

        private static Unreadable unreadable(String message) {
            return new Unreadable(message);
        }
    }
}
