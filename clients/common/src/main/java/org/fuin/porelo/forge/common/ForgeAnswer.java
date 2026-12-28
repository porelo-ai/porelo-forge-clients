package org.fuin.porelo.forge.common;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.http.HttpHeaders;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import org.fuin.porelo.forge.http.RateLimit;
import org.jspecify.annotations.Nullable;

/**
 * What a forge answered to a failed call. Its texts are cleaned as {@link ForgeWords#clean} says.
 *
 * @param status the HTTP status
 * @param code the forge's error code, or null when it gave none
 * @param message the forge's message, or null when it gave none
 * @param retryAfter how long the forge asks to wait, in whole seconds rounded up, or null
 */
public record ForgeAnswer(
        int status,
        @Nullable String code,
        @Nullable String message,
        @Nullable Duration retryAfter) {
    private static final ObjectMapper JSON = new ObjectMapper();

    /** Cleans the texts of what no credential can be in, and rounds the wait up. */
    public ForgeAnswer {
        code = cleaned(code, List.of());
        message = cleaned(message, List.of());
        retryAfter = retryAfter == null ? null : wholeSeconds(retryAfter);
    }

    /** Makes an answer whose texts are cleaned of the values lent to the call, too. */
    public static ForgeAnswer of(
            int status,
            @Nullable String code,
            @Nullable String message,
            @Nullable Duration retryAfter,
            Collection<String> lent) {
        return new ForgeAnswer(status, cleaned(code, lent), cleaned(message, lent), retryAfter);
    }

    /**
     * Reads an answer. The message of a JSON body is the first of {@code message}, {@code
     * error_description}, {@code errorMessage}, the first of {@code errors} and {@code error}; its
     * code the first of {@code errcode}, {@code code} and an {@code error} that is not the message.
     * Any other body gives its first line that is not blank, and an HTML page only its name.
     *
     * @param body the answer's body, empty for none or one that was not read
     * @param lent every credential and signed address the call was given
     */
    public static ForgeAnswer read(
            int status, HttpHeaders headers, String body, Instant now, Collection<String> lent) {
        RateLimit limit = RateLimit.read(headers, now);
        Duration wait = limit == null ? null : limit.delay(now);
        JsonNode json = json(body);
        if (json == null) {
            return of(status, null, line(headers, body, lent), wait, lent);
        }
        String error = text(json.path("error"));
        String message =
                first(
                        text(json.path("message")),
                        text(json.path("error_description")),
                        text(json.path("errorMessage")),
                        text(json.path("errors").path(0).path("message")));
        String code = first(text(json.path("errcode")), text(json.path("code")));
        if (message == null) return of(status, code, error, wait, lent);
        return of(status, code != null ? code : error, message, wait, lent);
    }

    /**
     * Returns the answer as one line, such as {@code HTTP 429 (code: message), retry after 30 s}.
     */
    public String rendered() {
        StringBuilder line = new StringBuilder("HTTP ").append(status);
        if (code != null || message != null) {
            line.append(" (").append(code != null ? code : "");
            if (code != null && message != null) line.append(": ");
            line.append(message != null ? message : "").append(')');
        }
        if (retryAfter != null) {
            line.append(", retry after ").append(retryAfter.toSeconds()).append(" s");
        }
        return line.toString();
    }

    private static @Nullable JsonNode json(String body) {
        try {
            JsonNode value = JSON.readTree(body);
            return value != null && value.isContainerNode() ? value : null;
        } catch (JsonProcessingException notJson) {
            return null;
        }
    }

    private static @Nullable String line(
            HttpHeaders headers, String body, Collection<String> lent) {
        String type = headers.firstValue("Content-Type").orElse("").strip();
        if (body.isBlank()) return null;
        if (type.toLowerCase(Locale.ROOT).startsWith("text/html")
                || body.stripLeading().startsWith("<")) {
            return "an HTML page";
        }
        // Hidden before a line is chosen: a value that holds a line break would be cut in two.
        return ForgeWords.hidden(body, lent)
                .lines()
                .map(String::strip)
                .filter(line -> !line.isEmpty())
                .findFirst()
                .orElse(null);
    }

    private static @Nullable String text(JsonNode member) {
        return member.isTextual() || member.isNumber() ? said(member.asText()) : null;
    }

    private static @Nullable String first(@Nullable String... texts) {
        for (String text : texts) {
            if (text != null) return text;
        }
        return null;
    }

    private static @Nullable String cleaned(@Nullable String text, Collection<String> lent) {
        return text == null ? null : said(ForgeWords.clean(text, lent));
    }

    /** A blank text says nothing. */
    private static @Nullable String said(String text) {
        return text.isBlank() ? null : text;
    }

    private static Duration wholeSeconds(Duration wait) {
        if (wait.isNegative()) return Duration.ZERO;
        return wait.getNano() == 0 || wait.getSeconds() == Long.MAX_VALUE
                ? Duration.ofSeconds(wait.getSeconds())
                : Duration.ofSeconds(wait.getSeconds() + 1);
    }
}
