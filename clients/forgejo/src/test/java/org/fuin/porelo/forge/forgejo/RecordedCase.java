package org.fuin.porelo.forge.forgejo;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpTimeoutException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.fuin.porelo.forge.http.Http;
import org.fuin.porelo.forge.http.HttpObserver;
import org.fuin.porelo.forge.http.Retry;

/**
 * A case moved from the adapters' recordings, in {@code recordings/cases/<case>.json}: its
 * exchanges in order, each with the request it answered. A body made by hand may be given as {@code
 * body_bytes}, that many bytes of {@code x} ending in {@code END\n}; a status of 0 is a request
 * whose connection failed, as its {@code failure} names.
 */
final class RecordedCase {
    static final String TOKEN = "synthetic-access-token";
    private static final ObjectMapper JSON = new ObjectMapper();

    final String name;
    final List<JsonNode> exchanges = new ArrayList<>();
    final ReplayHttpClient transport = new ReplayHttpClient();
    final ForgejoClient client;

    private RecordedCase(String name) throws IOException {
        this.name = name;
        try (var input =
                RecordedCase.class.getResourceAsStream("/recordings/cases/" + name + ".json")) {
            if (input == null) {
                throw new IOException("Recorded case is missing: " + name);
            }
            JSON.readTree(input).path("exchanges").forEach(exchanges::add);
        }
        for (JsonNode exchange : exchanges) {
            int status = exchange.path("status").intValue();
            if (status == 0) {
                transport.lost(
                        "timeout".equals(exchange.path("failure").asText())
                                ? new HttpTimeoutException("request timed out")
                                : new ConnectException("connection refused"));
            } else {
                transport.answer(
                        status,
                        JSON.convertValue(exchange.path("headers"), new TypeReference<>() {}),
                        body(exchange));
            }
        }
        client =
                new ForgejoClient(
                                URI.create("http://example.org/api/v1/"),
                                new Http(transport, HttpObserver.NONE),
                                Strictness.LENIENT)
                        .withRetry(Retry.NONE);
    }

    /** Loads a case and the client that replays it. */
    static RecordedCase of(String name) throws IOException {
        return new RecordedCase(name);
    }

    /** The recorded body of an exchange, as the forge answered it. */
    static String body(JsonNode exchange) {
        if (exchange.has("body_bytes")) {
            char[] body = new char[exchange.path("body_bytes").intValue()];
            Arrays.fill(body, 'x');
            "END\n".getChars(0, 4, body, body.length - 4);
            return new String(body);
        }
        return exchange.path("body").asText();
    }

    /** The recorded body of the exchange at an index. */
    String body(int index) {
        return body(exchanges.get(index));
    }

    /**
     * Requires that every recorded exchange was asked for, in its order, with its method, path,
     * query and body, and nothing more.
     */
    void requireReplayedWhole() {
        assertThat(transport.requests)
                .as("%s: the client asked exactly for the recorded exchanges", name)
                .hasSize(exchanges.size());
        assertThat(transport.unanswered())
                .as("%s: no recorded answer was left unused", name)
                .isZero();
        for (int i = 0; i < exchanges.size(); i++) {
            JsonNode exchange = exchanges.get(i);
            var request = transport.requests.get(i);
            URI recorded = URI.create(exchange.path("request_uri").asText());
            assertThat(request.method())
                    .as("%s exchange %d uses the recorded method", name, i + 1)
                    .isEqualTo(exchange.path("method").asText());
            // Raw, so an encoded slash is not taken for the slash Forgejo was recorded answering.
            assertThat(request.uri().getRawPath().replace("%2E", "."))
                    .as("%s exchange %d addresses the recorded path", name, i + 1)
                    .isEqualTo(recorded.getRawPath());
            assertThat(parameters(request.uri().getRawQuery()))
                    .as("%s exchange %d sends the recorded query, in any order", name, i + 1)
                    .containsExactlyInAnyOrderElementsOf(parameters(recorded.getRawQuery()));
            if (exchange.has("request_body")) {
                assertThat(withoutNulls(readTree(ForgejoRecordingTest.requestBody(request))))
                        .as("%s exchange %d sends the recorded body", name, i + 1)
                        .isEqualTo(withoutNulls(exchange.path("request_body")));
            }
        }
    }

    private static List<String> parameters(String query) {
        return query == null ? List.of() : List.of(query.split("&"));
    }

    private static JsonNode readTree(String text) {
        try {
            return JSON.readTree(text);
        } catch (IOException ex) {
            throw new AssertionError("The request body is no JSON", ex);
        }
    }

    private static JsonNode withoutNulls(JsonNode value) {
        if (value.isObject()) {
            ObjectNode result = JSON.createObjectNode();
            value.properties()
                    .forEach(
                            field -> {
                                if (!field.getValue().isNull()) {
                                    result.set(field.getKey(), withoutNulls(field.getValue()));
                                }
                            });
            return result;
        }
        if (value.isArray()) {
            var result = JSON.createArrayNode();
            value.forEach(element -> result.add(withoutNulls(element)));
            return result;
        }
        return value;
    }

    /** The names of every moved case, as the recordings directory holds them. */
    static final List<String> ALL =
            List.of(
                    "absent-branch",
                    "account-forgejo",
                    "account-refused-forgejo",
                    "action-required",
                    "cancelled",
                    "credential-refused",
                    "failed",
                    "failed-tests",
                    "head",
                    "log-tail",
                    "logs-all",
                    "logs-failure",
                    "logs-none",
                    "many-jobs",
                    "many-runs",
                    "no-build",
                    "no-repository",
                    "passed",
                    "primary-rate-limited",
                    "pull-request-open",
                    "pull-request-opened",
                    "pull-request-refused",
                    "pull-request-reviews",
                    "queued",
                    "rate-limited",
                    "running",
                    "shared-logs",
                    "triggers",
                    "unreachable");
}
