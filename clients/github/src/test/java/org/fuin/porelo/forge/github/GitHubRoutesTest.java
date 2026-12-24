package org.fuin.porelo.forge.github;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.lang.reflect.Modifier;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.fuin.porelo.forge.http.Route;
import org.junit.jupiter.api.Test;

/** Harm: a trace that names a route GitHub does not have, so nobody finds its requests. */
class GitHubRoutesTest {
    @Test
    void everyRouteIsInTheExtractOrANamedException() throws Exception {
        JsonNode paths =
                new ObjectMapper()
                        .readTree(Path.of("src/main/openapi/github.json").toFile())
                        .path("paths");
        List<Route> routes = new ArrayList<>();
        for (var field : GitHubRoutes.class.getDeclaredFields()) {
            if (Modifier.isStatic(field.getModifiers()) && field.getType() == Route.class) {
                routes.add((Route) field.get(null));
            }
        }

        assertThat(routes).as("the routes read").hasSizeGreaterThan(60);
        assertThat(described(paths, new Route("github", "GET", "/repos/{owner}/{repo}/wrong")))
                .as("a route GitHub does not have")
                .isFalse();
        assertThat(routes)
                .filteredOn(route -> !described(paths, route))
                .as("those no description of the REST API names")
                .containsExactlyInAnyOrder(
                        GitHubRoutes.GRAPHQL,
                        GitHubRoutes.KEY_PAGE,
                        GitHubRoutes.LOG_STORE,
                        GitHubRoutes.ATTACHMENT_UPLOAD,
                        GitHubRoutes.ATTACHMENT_ON_PAGE,
                        GitHubRoutes.ATTACHMENT_STORE);
    }

    private static boolean described(JsonNode paths, Route route) {
        return paths.path(route.template()).has(route.method().toLowerCase(Locale.ROOT));
    }
}
