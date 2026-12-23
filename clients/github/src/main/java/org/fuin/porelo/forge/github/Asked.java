package org.fuin.porelo.forge.github;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.Arrays;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.fuin.porelo.forge.http.Route;
import org.fuin.porelo.forge.http.Sent;
import org.jspecify.annotations.Nullable;

/**
 * What one request asks: its route, its own path and query, and what of it an observer may learn
 * once GitHub answered for it. A name may be a caller's invention, so it is told only when GitHub
 * confirmed it.
 *
 * @param path the path below the base, without a leading slash, and the query if there is one
 * @param repository {@code owner/name}, or null when the request names none
 * @param board {@code owner/number}, or null when the request names none
 * @param operation the name of the GraphQL document, or null for a REST request
 */
record Asked(
        Route route,
        String path,
        @Nullable String repository,
        @Nullable String board,
        @Nullable String operation) {
    static final Asked LOG_STORE = new Asked(GitHubRoutes.LOG_STORE, "", null, null, null);

    static final String REPOSITORY = "porelo.repository";
    static final String BOARD = "porelo.board";
    static final String OPERATION = "porelo.graphql.operation";
    static final String COST = "porelo.graphql.cost";

    private static final String UNKNOWN = "unknown";
    private static final Pattern NAME = Pattern.compile("\\s*(?:query|mutation)\\s+(\\w+)");

    /** Asks a route with its arguments, each encoded. */
    static Asked of(Route route, String... encoded) {
        // Without its slash the path stays below a base that has a path of its own.
        return new Asked(route, route.path(encoded).substring(1), null, null, null);
    }

    /** Asks a route of a repository, named as it is, with the further arguments encoded. */
    static Asked ofRepo(Route route, String owner, String repo, String... encoded) {
        String[] all =
                Stream.concat(
                                Stream.of(GitHubClient.segment(owner), GitHubClient.segment(repo)),
                                Arrays.stream(encoded))
                        .toArray(String[]::new);
        return new Asked(route, of(route, all).path(), owner + "/" + repo, null, null);
    }

    /**
     * Asks GraphQL with a body of the client's own: its document names the operation, and its
     * variables a repository or a board, if they do not name them by a node id.
     */
    static Asked graphQl(Object body) {
        Map<?, ?> request = body instanceof Map<?, ?> map ? map : Map.of();
        Matcher name = NAME.matcher(String.valueOf(request.get("query")));
        Map<?, ?> variables = request.get("variables") instanceof Map<?, ?> map ? map : Map.of();
        Object repo = variables.get("repo") != null ? variables.get("repo") : variables.get("name");
        String repository = joined(variables.get("owner"), repo);
        // Issues asked by number name each repository apart; only a single one is the request's.
        if (repository == null && !variables.containsKey("o1")) {
            repository = joined(variables.get("o0"), variables.get("n0"));
        }
        return new Asked(
                GitHubRoutes.GRAPHQL,
                of(GitHubRoutes.GRAPHQL).path(),
                repository,
                joined(variables.get("org"), variables.get("number")),
                name.lookingAt() ? name.group(1) : UNKNOWN);
    }

    private static @Nullable String joined(@Nullable Object owner, @Nullable Object of) {
        return owner == null || of == null ? null : owner + "/" + of;
    }

    Asked query(String query) {
        return new Asked(route, path + "?" + query, repository, board, operation);
    }

    Asked onBoard(String board) {
        return new Asked(route, path, repository, board, operation);
    }

    /**
     * Tells what a status confirms. GraphQL answers 200 to a name it does not know, so its status
     * confirms none: {@link #tellGraphQl} tells the name once the body is read, {@link #tellUnread}
     * when it cannot be.
     */
    void tell(Sent<?> sent, int status) {
        if (operation != null) {
            sent.detail(OPERATION, operation);
            if (status != 200) tellNames(sent, false);
            return;
        }
        boolean redirected =
                status == 302
                        && route.equals(GitHubRoutes.ACTIONS_DOWNLOAD_JOB_LOGS_FOR_WORKFLOW_RUN);
        tellNames(sent, status >= 200 && status < 300 || status == 304 || redirected);
    }

    /** Tells what a GraphQL answer cost and, when it has no error, the names it was asked for. */
    void tellGraphQl(Sent<?> sent, JsonNode envelope) {
        if (operation == null) return;
        JsonNode cost = envelope.path("data").path("rateLimit").path("cost");
        if (cost.isIntegralNumber()) sent.detail(COST, cost.longValue());
        tellNames(sent, envelope.path("errors").isEmpty() && envelope.path("data").isObject());
    }

    /** Tells that a GraphQL answer of status 200 could not be read, so it confirmed no name. */
    void tellUnread(Sent<?> sent) {
        if (operation != null) tellNames(sent, false);
    }

    private void tellNames(Sent<?> sent, boolean confirmed) {
        if (repository != null) sent.detail(REPOSITORY, confirmed ? repository : UNKNOWN);
        if (board != null) sent.detail(BOARD, confirmed ? board : UNKNOWN);
    }
}
