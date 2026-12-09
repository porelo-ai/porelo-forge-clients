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
 * selection, each field with its alias, name, arguments by name and own selection. Fragments are
 * read past; a fragment spread is kept by its name.
 */
final class GraphQlDocument {
    private static final JsonNodeFactory JSON = JsonNodeFactory.instance;

    /** The deepest selection read; a deeper one is refused rather than followed. */
    private static final int MOST_DEPTH = 64;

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
     * A field selected: its alias, or its name when it has none, its name, its arguments by name,
     * and its own selection; a fragment spread has the name {@code ...} and its fragment as alias.
     */
    record Field(String alias, String name, Map<String, Value> arguments, List<Field> selection) {}

    private GraphQlDocument() {}

    /** The selection of the document's first operation. */
    static List<Field> operation(String document) {
        return new Reader(document).operation();
    }

    /** Reads the little of GraphQL's grammar a query holds. */
    private static final class Reader {
        private final String text;
        private int at;

        Reader(String text) {
            this.text = text;
        }

        List<Field> operation() {
            List<Field> first = null;
            skip();
            while (at < text.length()) {
                if (peek() == '{') {
                    List<Field> selection = selection(1);
                    if (first == null) first = selection;
                } else {
                    String keyword = name();
                    switch (keyword) {
                        case "query", "mutation", "subscription" -> {
                            if (Character.isLetter(peek()) || peek() == '_') name();
                            if (peek() == '(') definitions();
                            directives();
                            List<Field> selection = selection(1);
                            if (first == null) first = selection;
                        }
                        case "fragment" -> {
                            name();
                            if (!name().equals("on")) throw unreadable("Expected on");
                            name();
                            directives();
                            selection(1);
                        }
                        default -> throw unreadable("Unexpected " + keyword);
                    }
                }
                skip();
            }
            if (first == null) throw unreadable("The document holds no operation");
            return first;
        }

        private void definitions() {
            expect('(');
            while (peek() != ')') {
                expect('$');
                name();
                expect(':');
                type();
                if (peek() == '=') {
                    at++;
                    skip();
                    value();
                }
                directives();
            }
            expect(')');
        }

        private void type() {
            if (peek() == '[') {
                expect('[');
                type();
                expect(']');
            } else {
                name();
            }
            if (peek() == '!') expect('!');
        }

        private void directives() {
            while (peek() == '@') {
                expect('@');
                name();
                if (peek() == '(') arguments();
            }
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
                        directives();
                        fields.add(new Field("", "...", Map.of(), selection(depth + 1)));
                        continue;
                    }
                    String named = name();
                    if (named.equals("on")) {
                        name();
                        directives();
                        fields.add(new Field("", "...", Map.of(), selection(depth + 1)));
                    } else {
                        directives();
                        fields.add(new Field(named, "...", Map.of(), List.of()));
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
                directives();
                List<Field> inner = peek() == '{' ? selection(depth + 1) : List.of();
                fields.add(new Field(alias, name, arguments, inner));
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
            return new Value(null, literal());
        }

        private JsonNode literal() {
            char c = peek();
            if (c == '"') return JSON.textNode(string());
            if (c == '[') {
                expect('[');
                ArrayNode list = JSON.arrayNode();
                while (peek() != ']') list.add(literal());
                expect(']');
                return list;
            }
            if (c == '{') {
                expect('{');
                ObjectNode object = JSON.objectNode();
                while (peek() != '}') {
                    String name = name();
                    expect(':');
                    object.set(name, literal());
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
