package org.fuin.porelo.forge.forgejo;

import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.Nulls;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.exc.InvalidNullException;
import com.fasterxml.jackson.databind.exc.UnrecognizedPropertyException;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import java.util.List;
import java.util.Objects;

final class ForgejoJson {
    private ForgejoJson() {}

    static ObjectMapper mapper(Strictness strictness) {
        Objects.requireNonNull(strictness);
        ObjectMapper mapper = new ObjectMapper();
        // A null inside a list or map, at any depth, would reach a caller the records promise it
        // never does.
        mapper.setDefaultSetterInfo(JsonSetter.Value.forContentNulls(Nulls.FAIL));
        var untyped = new com.fasterxml.jackson.databind.module.SimpleModule();
        untyped.addDeserializer(Object.class, new NonNullUntypedReader());
        return mapper.registerModule(untyped)
                .registerModule(new JavaTimeModule())
                .configure(
                        DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES,
                        strictness == Strictness.STRICT)
                .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    }

    static <T> T read(ObjectMapper mapper, String body, JavaType type, String token) {
        return read(mapper, body, type, List.of(token));
    }

    static <T> T read(ObjectMapper mapper, String body, JavaType type, List<String> credentials) {
        try {
            T result = mapper.readValue(body, type);
            if (result == null) {
                throw new ForgejoException(0, "Expected a JSON value");
            }
            return result;
        } catch (InvalidNullException ex) {
            throw new ForgejoException(0, "Expected non-null JSON list elements and map values");
        } catch (UnrecognizedPropertyException ex) {
            throw new ForgejoException(
                    0, safe("Unknown JSON field: " + ex.getPropertyName(), credentials));
        } catch (JsonProcessingException ex) {
            // Jackson messages and causes can contain the input, including credentials.
            throw new ForgejoException(0, "Invalid JSON or missing required field");
        }
    }

    private static final class NonNullUntypedReader
            extends com.fasterxml.jackson.databind.deser.std.UntypedObjectDeserializer {
        NonNullUntypedReader() {
            super((JavaType) null, (JavaType) null);
        }

        @Override
        public Object deserialize(
                com.fasterxml.jackson.core.JsonParser parser,
                com.fasterxml.jackson.databind.DeserializationContext context)
                throws java.io.IOException {
            return unmodifiable(super.deserialize(parser, context));
        }

        // Jackson builds each map and list it reads mutable; a record hands out none a caller could
        // change.
        private static Object unmodifiable(Object value) {
            if (value instanceof java.util.Map<?, ?> map) {
                var copy = new java.util.LinkedHashMap<Object, Object>();
                for (var entry : map.entrySet()) {
                    copy.put(entry.getKey(), unmodifiable(required(entry.getValue())));
                }
                return java.util.Collections.unmodifiableMap(copy);
            } else if (value instanceof java.util.Collection<?> items) {
                var copy = new java.util.ArrayList<Object>(items.size());
                for (var item : items) {
                    copy.add(unmodifiable(required(item)));
                }
                return java.util.Collections.unmodifiableList(copy);
            }
            return value;
        }

        private static Object required(@org.jspecify.annotations.Nullable Object item) {
            if (item == null)
                throw new ForgejoException(
                        0, "Expected non-null JSON list elements and map values");
            return item;
        }
    }

    static String safe(String message, List<String> credentials) {
        String result = message;
        for (String credential : credentials) {
            if (!credential.isEmpty()) {
                result = result.replace(credential, "[redacted]");
            }
        }
        return result;
    }
}
