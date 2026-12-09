package org.fuin.porelo.forge.github.fake;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.PrintStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * What a token sees of an organization's project, asked when the recorder's first read fails: the
 * token's account and the organization and project found or not, GitHub's errors by type and
 * message, and the permissions or scopes GitHub says it wanted. Only read requests; it prints no
 * login, title or id, and never the token.
 */
final class Diagnosis {
    private static final ObjectMapper JSON = new ObjectMapper();

    /** The headers that say what a token lacks, printed when GitHub sends them. */
    static final List<String> HEADERS =
            List.of(
                    "x-accepted-github-permissions",
                    "x-oauth-scopes",
                    "x-accepted-oauth-scopes",
                    "x-github-sso");

    private static final String QUERY =
            "query Diagnosis($org: String!, $number: Int!) { viewer { login }"
                    + " organization(login: $org) { id projectV2(number: $number) { id } } }";

    private final URI base;
    private final HttpClient http;

    Diagnosis(URI base, HttpClient http) {
        this.base = base;
        this.http = http;
    }

    /** Asks GitHub once by GraphQL and once by REST what the token sees, and prints it. */
    void print(String token, String org, int project, PrintStream err) {
        err.println("What the token sees, asked again without the recorder:");
        try {
            String body =
                    JSON.writeValueAsString(
                            Map.of(
                                    "query",
                                    QUERY,
                                    "variables",
                                    Map.of("org", org, "number", project)));
            HttpResponse<String> graphQl = send(token, "graphql", body);
            err.println("  GraphQL: HTTP " + graphQl.statusCode());
            headers(graphQl, err);
            JsonNode envelope = JSON.readTree(graphQl.body());
            JsonNode data = envelope.path("data");
            err.println("    token's account found: " + found(data.path("viewer")));
            err.println("    organization found: " + found(data.path("organization")));
            err.println("    project found: " + found(data.path("organization").path("projectV2")));
            errors(envelope, err, token);

            HttpResponse<String> rest = send(token, "orgs/" + org + "/projectsV2/" + project, null);
            err.println("  REST project: HTTP " + rest.statusCode());
            headers(rest, err);
            if (rest.statusCode() != 200) {
                String message = JSON.readTree(rest.body()).path("message").asText("");
                err.println("    message: " + safe(message, token));
            }
        } catch (IOException | RuntimeException failed) {
            err.println("  the diagnosis failed too: " + failed.getClass().getSimpleName());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private HttpResponse<String> send(
            String token, String path, @org.jspecify.annotations.Nullable String body)
            throws IOException, InterruptedException {
        HttpRequest.Builder request =
                HttpRequest.newBuilder(base.resolve(path))
                        .timeout(Duration.ofSeconds(30))
                        .header("Authorization", "Bearer " + token)
                        .header("Accept", "application/vnd.github+json");
        if (body == null) request.GET();
        else
            request.header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        return http.send(
                request.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private static String found(JsonNode node) {
        if (node.isMissingNode()) return "not answered";
        return node.isObject() ? "yes" : "no (null)";
    }

    private static void headers(HttpResponse<String> answer, PrintStream err) {
        for (String name : HEADERS)
            answer.headers()
                    .firstValue(name)
                    .ifPresent(value -> err.println("    " + name + ": " + value));
    }

    private static void errors(JsonNode envelope, PrintStream err, String token) {
        JsonNode errors = envelope.path("errors");
        if (!errors.isArray() || errors.isEmpty()) {
            err.println("    GitHub's errors: none");
            return;
        }
        for (JsonNode error : errors)
            err.println(
                    "    error "
                            + error.path("type").asText("(no type)")
                            + ": "
                            + safe(error.path("message").asText(""), token));
    }

    private static String safe(String message, String token) {
        return message.replace(token, "[token]");
    }
}
