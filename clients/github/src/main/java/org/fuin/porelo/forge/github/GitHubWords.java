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
 * What GitHub itself said in a failed answer: its request id, its message, each error detail, the
 * page its {@code X-GitHub-SSO} header names and each GraphQL error's type, every text scrubbed of
 * the request's credentials.
 */
record GitHubWords(
        @Nullable String requestId,
        @Nullable String message,
        List<String> details,
        @Nullable String singleSignOnUrl,
        List<String> errorTypes) {
    /** No answer, or one that said nothing of its own. */
    static final GitHubWords NONE = new GitHubWords(null, null, List.of());

    private static final Pattern REQUEST_ID = Pattern.compile("[A-Za-z0-9:-]{1,64}");
    private static final Pattern VISIBLE_ASCII = Pattern.compile("[\\x21-\\x7E]+");
    private static final Pattern ERROR_TYPE = Pattern.compile("[A-Z_]{1,64}");
    private static final Pattern SSO_PATH =
            Pattern.compile("/(orgs|enterprises)/[A-Za-z0-9._-]+/sso");

    /** Keeps the details and types from changing. */
    GitHubWords {
        details = List.copyOf(details);
        errorTypes = List.copyOf(errorTypes);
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
                + ", errorTypes="
                + errorTypes
                + "]";
    }

    /** Words without a single sign-on page, as a GraphQL answer or the client's own give them. */
    GitHubWords(@Nullable String requestId, @Nullable String message, List<String> details) {
        this(requestId, message, details, null);
    }

    /** Words without GraphQL error types, as a REST answer gives them. */
    GitHubWords(
            @Nullable String requestId,
            @Nullable String message,
            List<String> details,
            @Nullable String singleSignOnUrl) {
        this(requestId, message, details, singleSignOnUrl, List.of());
    }

    /**
     * Only the answer's request id, for an answer whose words are the client's own; it carries no
     * single sign-on page, since these answers come without the request's credentials to check it
     * against.
     */
    static GitHubWords requestIdOf(HttpHeaders headers, List<String> credentials) {
        return new GitHubWords(requestId(headers, credentials), null, List.of());
    }

    /** The credentials with the single sign-on page, a one-time address no text may repeat. */
    static List<String> withPage(@Nullable String page, List<String> credentials) {
        if (page == null) return credentials;
        List<String> lent = new ArrayList<>(credentials);
        lent.add(page);
        return lent;
    }

    /** A REST answer's request id, top-level {@code message} and {@code errors[]} entries. */
    static GitHubWords rest(
            HttpHeaders headers, @Nullable JsonNode body, List<String> credentials) {
        String id = requestId(headers, credentials);
        String singleSignOn = singleSignOn(headers, credentials);
        if (body == null) return new GitHubWords(id, null, List.of(), singleSignOn);
        List<String> lent = withPage(singleSignOn, credentials);
        JsonNode message = body.path("message");
        List<String> details = new ArrayList<>();
        for (JsonNode error : body.path("errors")) {
            String detail = restDetail(error);
            if (detail != null) details.add(GitHubJson.safe(detail, lent));
        }
        return new GitHubWords(
                id,
                said(message) ? GitHubJson.safe(message.asText(), lent) : null,
                details,
                singleSignOn);
    }

    /**
     * A GraphQL answer's request id, the named error's message, every error and each error's type
     * that is a plain word of capitals, which holds no credential and no free text.
     */
    static GitHubWords graphQl(
            @Nullable String requestId, JsonNode named, JsonNode errors, List<String> credentials) {
        JsonNode message = named.path("message");
        List<String> details = new ArrayList<>();
        List<String> types = new ArrayList<>();
        for (JsonNode error : errors) {
            String detail = graphQlDetail(error);
            if (detail != null) details.add(GitHubJson.safe(detail, credentials));
            JsonNode type = error.path("type");
            if (type.isTextual() && ERROR_TYPE.matcher(type.asText()).matches()) {
                types.add(type.asText());
            }
        }
        return new GitHubWords(
                requestId,
                said(message) ? GitHubJson.safe(message.asText(), credentials) : null,
                details,
                null,
                types);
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
     * from the first of its lines that is in that form and fit as {@link #singleSignOnPage} says;
     * any other form, among them the {@code partial-results} of a list answer, gives null.
     */
    static @Nullable String singleSignOn(HttpHeaders headers, List<String> credentials) {
        for (String line : headers.allValues("x-github-sso")) {
            String value = line.strip();
            int separator = value.indexOf(';');
            if (separator < 0 || !value.substring(0, separator).strip().equals("required")) {
                continue;
            }
            String rest = value.substring(separator + 1).strip();
            if (!rest.startsWith("url=")) continue;
            String page = singleSignOnPage(rest.substring("url=".length()), credentials);
            if (page != null) return page;
        }
        return null;
    }

    /**
     * Keeps a single sign-on page only when it is plain visible ASCII, an https URL on exactly
     * {@code github.com} with no user info and no port, whose path is an organization's or an
     * enterprise's {@code /sso} page, and holds none of the request's credentials; else null.
     */
    static @Nullable String singleSignOnPage(String url, List<String> credentials) {
        if (!VISIBLE_ASCII.matcher(url).matches()
                || credentials.stream().anyMatch(c -> !c.isEmpty() && url.contains(c))) {
            return null;
        }
        try {
            URI page = new URI(url);
            boolean github =
                    "https".equals(page.getScheme())
                            && "github.com".equals(page.getRawAuthority())
                            && page.getRawPath() != null
                            && SSO_PATH.matcher(page.getRawPath()).matches();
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
