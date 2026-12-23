package org.fuin.porelo.forge.forgejo;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import org.fuin.porelo.forge.http.Http;
import org.fuin.porelo.forge.http.HttpObserver;
import org.fuin.porelo.forge.http.Route;
import org.junit.jupiter.api.Test;

/**
 * Holds the routes to Forgejo's description. Harm: a misspelled route, whose requests reach the
 * wrong address or are recorded under a name nobody finds.
 */
class ForgejoRoutesTest {
    /** The page beside the API and the log's store, which no description of the API can hold. */
    private static final Map<String, String> OUTSIDE_THE_API =
            Map.of("PLAIN_KEYS", "/{username}.keys", "LOG_STORE", "/{log}");

    @Test
    void everyRouteOfTheApiIsInItsDescription() throws Exception {
        JsonNode paths = paths();
        Map<String, Route> routes = routes();
        assertThat(routes).as("the routes found by reflection").isNotEmpty();
        assertThat(routes.keySet())
                .as("the routes outside the API are still there")
                .containsAll(OUTSIDE_THE_API.keySet());
        routes.forEach(
                (name, route) -> {
                    assertThat(route.target()).as("the target of %s", name).isEqualTo("forgejo");
                    if (OUTSIDE_THE_API.containsKey(name)) {
                        assertThat(route.template())
                                .as("%s is the one address it is excepted for", name)
                                .isEqualTo(OUTSIDE_THE_API.get(name));
                    } else {
                        assertThat(described(paths, route))
                                .as("%s, %s %s, is described", name, route.method(), route)
                                .isTrue();
                    }
                });
    }

    @Test
    void aWrongRouteIsNotFoundInTheDescription() throws Exception {
        JsonNode paths = paths();
        assertThat(described(paths, new Route("forgejo", "GET", "/repos/{owner}/{name}")))
                .as("a parameter by another name")
                .isFalse();
        assertThat(described(paths, new Route("forgejo", "DELETE", "/version")))
                .as("a method the path does not have")
                .isFalse();
    }

    // Prevents a repository, login or commit from being asked for under another address because
    // a dot or slash in its name is encoded otherwise, or the base's own path is lost.
    @Test
    void anAddressKeepsItsEncodingAndTheBasesOwnPath() {
        var transport =
                new ReplayHttpClient()
                        .answer(200, Map.of(), "{}")
                        .answer(200, Map.of(), "[]")
                        .answer(200, Map.of("Content-Type", List.of("text/plain")), "");
        var client =
                new ForgejoClient(
                        URI.create("https://example.org/forgejo/api/v1/"),
                        new Http(transport, HttpObserver.NONE));

        client.branch("token", "an owner", "re.po", "feature/a.b+c");
        client.statuses("token", "o", "r", "refs/heads/x", 2, 3);
        client.plainKeys("a.b/c");

        assertThat(transport.requests)
                .extracting(request -> request.uri().toString())
                .as("the addresses sent")
                .containsExactly(
                        "https://example.org/forgejo/api/v1/repos/an%20owner/re%2Epo/branches/"
                                + "feature/a%2Eb%2Bc",
                        "https://example.org/forgejo/api/v1/repos/o/r/statuses/refs%2Fheads%2Fx"
                                + "?page=2&limit=3",
                        "https://example.org/forgejo/a%2Eb%2Fc.keys");
    }

    private static boolean described(JsonNode paths, Route route) {
        return paths.path(route.template()).has(route.method().toLowerCase(Locale.ROOT));
    }

    private static JsonNode paths() throws Exception {
        return new ObjectMapper()
                .readTree(Path.of("src/main/openapi/forgejo.json").toFile())
                .path("paths");
    }

    private static Map<String, Route> routes() throws IllegalAccessException {
        Map<String, Route> routes = new TreeMap<>();
        for (var field : ForgejoRoutes.class.getDeclaredFields()) {
            if (field.getType() == Route.class) {
                routes.put(field.getName(), (Route) field.get(null));
            }
        }
        return routes;
    }
}
