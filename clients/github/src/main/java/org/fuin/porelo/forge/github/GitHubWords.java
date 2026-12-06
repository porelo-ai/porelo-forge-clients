package org.fuin.porelo.forge.github;

import com.fasterxml.jackson.databind.JsonNode;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpHeaders;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * What GitHub itself said in a failed answer: its request id, its message, each error detail and
 * the page its {@code X-GitHub-SSO} header names, every text scrubbed of the request's credentials.
 */
record GitHubWords(
        @Nullable String requestId,
        @Nullable String message,
        List<String> details,
        @Nullable String singleSignOnUrl) {
    /** No answer, or one that said nothing of its own. */
    static final GitHubWords NONE = new GitHubWords(null, null, List.of());

    private static final Pattern REQUEST_ID = Pattern.compile("[A-Za-z0-9:-]{1,64}");

    /** Keeps the details from changing. */
    GitHubWords {
        details = List.copyOf(details);
    }

    /** Names whether a single sign-on page came, never the page, which is a one-time request. */
    @Override
    public String toString() {
        return "GitHubWords[requestId="
                + requestId
                + ", message="
                + message
                + ", details="
                + details
                + ", singleSignOnUrl="
                + (singleSignOnUrl == null ? "none" : "given")
                + "]";
    }

    /** Words without a single sign-on page, as a GraphQL answer or the client's own give them. */
    GitHubWords(@Nullable String requestId, @Nullable String message, List<String> details) {
        this(requestId, message, details, null);
    }

    /** Only the answer's request id and single sign-on page, for words the client's own. */
    static GitHubWords requestIdOf(HttpHeaders headers, List<String> credentials) {
        return new GitHubWords(
                requestId(headers, credentials),
                null,
                List.of(),
                singleSignOn(headers, credentials));
    }

    /** A REST answer's request id, top-level {@code message} and {@code errors[]} entries. */
    static GitHubWords rest(
            HttpHeaders headers, @Nullable JsonNode body, List<String> credentials) {
        String id = requestId(headers, credentials);
        String singleSignOn = singleSignOn(headers, credentials);
        if (body == null) return new GitHubWords(id, null, List.of(), singleSignOn);
        JsonNode message = body.path("message");
        List<String> details = new ArrayList<>();
        for (JsonNode error : body.path("errors")) {
            String detail = restDetail(error);
            if (detail != null) details.add(GitHubJson.safe(detail, credentials));
        }
        return new GitHubWords(
                id,
                said(message) ? GitHubJson.safe(message.asText(), credentials) : null,
                details,
                singleSignOn);
    }

    /** A GraphQL answer's request id, the named error's message and every error. */
    static GitHubWords graphQl(
            @Nullable String requestId, JsonNode named, JsonNode errors, List<String> credentials) {
        JsonNode message = named.path("message");
        List<String> details = new ArrayList<>();
        for (JsonNode error : errors) {
            String detail = graphQlDetail(error);
            if (detail != null) details.add(GitHubJson.safe(detail, credentials));
        }
        return new GitHubWords(
                requestId,
                said(message) ? GitHubJson.safe(message.asText(), credentials) : null,
                details);
    }

    /**
     * The answer's {@code X-GitHub-Request-Id}, kept only when it is a plain token that holds none
     * of the request's credentials.
     */
    static @Nullable String requestId(HttpHeaders headers, List<String> credentials) {
        return headers.firstValue("x-github-request-id")
                .filter(value -> REQUEST_ID.matcher(value).matches())
                .filter(
                        value ->
                                credentials.stream()
                                        .noneMatch(c -> !c.isEmpty() && value.contains(c)))
                .orElse(null);
    }

    /**
     * The page an {@code X-GitHub-SSO: required; url=<url>} header names for authorizing the token,
     * kept only when it is an https URL on exactly {@code github.com}, with no user info and no
     * port, that holds none of the request's credentials; any other form, among them the {@code
     * partial-results} of a list answer, gives null.
     */
    static @Nullable String singleSignOn(HttpHeaders headers, List<String> credentials) {
        String value = headers.firstValue("x-github-sso").orElse("").strip();
        int separator = value.indexOf(';');
        if (separator < 0 || !value.substring(0, separator).strip().equals("required")) {
            return null;
        }
        String rest = value.substring(separator + 1).strip();
        if (!rest.startsWith("url=")) return null;
        String url = rest.substring("url=".length()).strip();
        if (url.isEmpty() || credentials.stream().anyMatch(c -> !c.isEmpty() && url.contains(c))) {
            return null;
        }
        try {
            URI page = new URI(url);
            boolean github =
                    "https".equals(page.getScheme())
                            && "github.com".equals(page.getHost())
                            && page.getRawUserInfo() == null
                            && page.getPort() == -1
                            && page.getRawAuthority() != null
                            && page.getRawAuthority().equals("github.com");
            return github ? url : null;
        } catch (URISyntaxException notAUrl) {
            return null;
        }
    }

    /** Whether GitHub gave a message of its own: a blank one says nothing. */
    private static boolean said(JsonNode message) {
        return message.isTextual() && !message.asText().isBlank();
    }

    private static @Nullable String restDetail(JsonNode error) {
        if (error.isTextual()) return error.asText();
        if (error.path("message").isTextual()) return error.path("message").asText();
        List<String> parts = new ArrayList<>();
        for (String name : List.of("resource", "field", "code")) {
            if (error.path(name).isTextual()) parts.add(name + "=" + error.path(name).asText());
        }
        return parts.isEmpty() ? null : String.join(", ", parts);
    }

    private static @Nullable String graphQlDetail(JsonNode error) {
        if (!error.path("message").isTextual()) return null;
        List<String> where = new ArrayList<>();
        if (error.path("type").isTextual()) where.add("type " + error.path("type").asText());
        if (error.path("path").isArray() && !error.path("path").isEmpty()) {
            List<String> path = new ArrayList<>();
            error.path("path").forEach(step -> path.add(step.asText()));
            where.add("path " + String.join(".", path));
        }
        String message = error.path("message").asText();
        return where.isEmpty() ? message : message + " (" + String.join(", ", where) + ")";
    }
}
