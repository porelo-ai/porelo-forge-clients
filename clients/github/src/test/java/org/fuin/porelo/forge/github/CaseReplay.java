package org.fuin.porelo.forge.github;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import org.fuin.porelo.forge.github.replay.ReplayHttpClient;
import org.fuin.porelo.forge.http.Http;
import org.fuin.porelo.forge.http.HttpObserver;
import org.fuin.porelo.forge.http.Retry;

/**
 * Replays one of the cases a caller's tests once proved GitHub's behavior with, through the real
 * clients, and checks afterward that every recorded exchange was asked for as recorded and nothing
 * else was.
 */
final class CaseReplay {
    static final URI BASE = URI.create("https://example.org/");
    static final String TOKEN = "synthetic-access-token";
    private static final ObjectMapper JSON = new ObjectMapper();

    private final String name;
    private final List<JsonNode> exchanges = new ArrayList<>();
    private final ReplayHttpClient http = new ReplayHttpClient();

    /**
     * Queues a case's answers; the exchanges named as skipped are left out, for a call the client
     * does not make.
     */
    CaseReplay(String name, int... skipped) throws Exception {
        this.name = name;
        JsonNode recording = recording(name);
        var answers = ReplayHttpClient.recorded(name);
        Set<Integer> skip = Set.copyOf(Arrays.stream(skipped).boxed().toList());
        for (int i = 0; i < answers.size(); i++) {
            if (skip.contains(i)) continue;
            exchanges.add(recording.path("exchanges").path(i));
            http.answer(answers.get(i));
        }
    }

    static JsonNode recording(String name) throws Exception {
        try (var input =
                CaseReplay.class.getResourceAsStream(
                        ReplayHttpClient.RECORDINGS + name + ".json")) {
            if (input == null) throw new IllegalStateException("Missing recording " + name);
            return JSON.readTree(input);
        }
    }

    /** The recorded exchange at an index of the case, skipped ones counted. */
    static JsonNode exchange(String name, int index) throws Exception {
        return recording(name).path("exchanges").path(index);
    }

    GitHubClient client() {
        return new GitHubClient(BASE, BASE, new Http(http, HttpObserver.NONE), Strictness.LENIENT)
                .withRetry(Retry.NONE);
    }

    GitHubGraphQl graphQl() {
        return new GitHubGraphQl(BASE, new Http(http, HttpObserver.NONE), Strictness.LENIENT)
                .withRetry(Retry.NONE);
    }

    HttpClient http() {
        return http;
    }

    /** Checks every exchange was asked for as recorded, in order, and nothing more. */
    void verify() throws Exception {
        List<HttpRequest> requests = http.requests();
        assertThat(requests)
                .as("%s asks for every recorded exchange and nothing unrecorded", name)
                .hasSize(exchanges.size());
        for (int i = 0; i < requests.size(); i++) {
            HttpRequest request = requests.get(i);
            JsonNode recorded = exchanges.get(i);
            URI expected = BASE.resolve(recorded.path("request_uri").asText());
            assertThat(request.method())
                    .as("%s request %d uses the recorded method", name, i)
                    .isEqualTo(recorded.path("method").asText());
            assertThat(request.uri().getHost())
                    .as("%s request %d goes to the recorded host", name, i)
                    .isEqualTo(expected.getHost());
            assertThat(request.uri().getRawPath())
                    .as("%s request %d asks for the recorded path", name, i)
                    .isEqualTo(expected.getRawPath());
            assertThat(parameters(request.uri()))
                    .as("%s request %d sends the recorded parameters, in any order", name, i)
                    .containsExactlyInAnyOrderElementsOf(parameters(expected));
            if (expected.getHost().equals(BASE.getHost())) {
                assertThat(request.headers().firstValue("Authorization"))
                        .as("%s request %d carries the token to the API", name, i)
                        .contains("Bearer " + TOKEN);
            } else {
                assertThat(request.headers().firstValue("Authorization"))
                        .as("%s request %d carries no credential to another host", name, i)
                        .isEmpty();
            }
            if (recorded.has("request_body")) {
                JsonNode sent = JSON.readTree(GitHubRecordingTest.requestBody(request));
                JsonNode wanted = recorded.path("request_body");
                if (wanted.has("query")) {
                    assertThat(sent.path("variables"))
                            .as("%s request %d sends the recorded GraphQL variables", name, i)
                            .isEqualTo(wanted.path("variables"));
                    assertThat(firstLine(sent.path("query").asText()))
                            .as("%s request %d sends the recorded GraphQL operation", name, i)
                            .isEqualTo(firstLine(wanted.path("query").asText()));
                } else {
                    for (var field : wanted.properties()) {
                        assertThat(sent.path(field.getKey()))
                                .as("%s request %d sends field %s", name, i, field.getKey())
                                .isEqualTo(field.getValue());
                    }
                }
            }
        }
    }

    private static String firstLine(String query) {
        return query.strip().lines().findFirst().orElse("");
    }

    private static List<String> parameters(URI uri) {
        String query = uri.getRawQuery();
        if (query == null) return List.of();
        return Arrays.stream(query.split("&"))
                .map(each -> URLDecoder.decode(each, StandardCharsets.UTF_8))
                .toList();
    }
}
