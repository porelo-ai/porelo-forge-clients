package org.fuin.porelo.forge.github.fake;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpClient;
import java.util.Map;
import org.fuin.porelo.forge.github.GitHubClient;
import org.fuin.porelo.forge.github.Strictness;
import org.fuin.porelo.forge.http.Http;
import org.fuin.porelo.forge.http.HttpObserver;
import org.junit.jupiter.api.Test;

/**
 * The fake answers only a caller on this machine, never a page in a browser: the control endpoint
 * and every GitHub route alike.
 */
class ControlGuardTest {
    // Prevents a page a browser loads from another name, rebound to the loopback address, from
    // reading the record or changing the board through the control endpoint.
    @Test
    void aControlRequestForAnotherHostIsRefused() throws Exception {
        try (var github = FakeGitHub.start(HandBuiltBoard.make(), CostModel.measured())) {
            int port = github.base().getPort();

            assertThat(
                            Raw.get(github, "/_fake/served", "attacker.example:" + port, Map.of())
                                    .status())
                    .isEqualTo(403);
            assertThat(
                            Raw.get(github, "/_fake/served", "127.0.0.1:" + (port + 1), Map.of())
                                    .status())
                    .as("another port")
                    .isEqualTo(403);
            assertThat(Raw.get(github, "/_fake/served", "127.0.0.1", Map.of()).status())
                    .as("no port")
                    .isEqualTo(403);
            assertThat(Raw.get(github, "/_fake/served", "localhost:" + port, Map.of()).status())
                    .isEqualTo(200);
            assertThat(Raw.get(github, "/_fake/served", "127.0.0.1:" + port, Map.of()).status())
                    .isEqualTo(200);
        }
    }

    // Prevents a page in a browser from reaching the control endpoint at all: a browser names the
    // page's origin, a test client does not.
    @Test
    void aControlRequestWithAnOriginIsRefused() throws Exception {
        try (var github = FakeGitHub.start(HandBuiltBoard.make(), CostModel.measured())) {
            String host = "127.0.0.1:" + github.base().getPort();

            Raw.Answer refused =
                    Raw.get(github, "/_fake/served", host, Map.of("Origin", "http://" + host));

            assertThat(refused.status()).isEqualTo(403);
            assertThat(refused.body()).doesNotContain("\"path\"");
        }
    }

    // Prevents the guard from refusing the callers it is for: the JDK's client and the GitHub
    // client, which send no Origin.
    @Test
    void theJdksClientAndTheGitHubClientStillPass() throws Exception {
        try (var github = FakeGitHub.start(HandBuiltBoard.make(), CostModel.measured())) {
            var client =
                    new GitHubClient(
                            github.base(),
                            new Http(HttpClient.newHttpClient(), HttpObserver.NONE),
                            Strictness.STRICT);
            client.labels("synthetic-access-token", "fake-org", "one", 1, 30);

            assertThat(Raw.send(github, "GET", "/_fake/served", "").statusCode()).isEqualTo(200);
            assertThat(Raw.send(github, "POST", "/_fake/served/clear", "").statusCode())
                    .isEqualTo(200);
        }
    }

    // Prevents a page in a browser from posting a GraphQL document as text/plain to the fake,
    // which needs no preflight, and so reading or changing the board through GitHub's own routes.
    @Test
    void aGitHubRouteWithAnOriginIsRefused() throws Exception {
        try (var github = FakeGitHub.start(HandBuiltBoard.make(), CostModel.measured())) {
            String host = "127.0.0.1:" + github.base().getPort();
            Map<String, String> fromPage =
                    Map.of("Origin", "http://page.example", "Content-Type", "text/plain");
            String document =
                    "{\"query\":\"query ProjectFields($org: String!, $number: Int!) {"
                            + " organization(login: $org) { projectV2(number: $number) { id } } }\","
                            + " \"variables\": {\"org\": \"fake-org\", \"number\": 1}}";

            Raw.Answer graphQl = Raw.exchange(github, "POST", "/graphql", host, fromPage, document);
            Raw.Answer rest =
                    Raw.exchange(github, "GET", "/repos/fake-org/one/issues", host, fromPage, "");

            assertThat(graphQl.status()).as("a GraphQL read").isEqualTo(403);
            assertThat(graphQl.body()).doesNotContain("projectV2");
            assertThat(rest.status()).as("a REST read").isEqualTo(403);
            assertThat(rest.body()).doesNotContain("Issue 1");
        }
    }

    // Prevents a request that names no host, or another one, from reaching a GitHub route: a page
    // of another name rebound to the loopback address sends its own name.
    @Test
    void aGitHubRouteForAnotherOrNoHostIsRefused() throws Exception {
        try (var github = FakeGitHub.start(HandBuiltBoard.make(), CostModel.measured())) {
            int port = github.base().getPort();
            String path = "/repos/fake-org/one/issues";

            assertThat(Raw.exchange(github, "GET", path, null, Map.of(), "").status())
                    .as("no Host, refused")
                    .isIn(400, 403);
            assertThat(Raw.get(github, path, "attacker.example:" + port, Map.of()).status())
                    .as("another name")
                    .isEqualTo(403);
            assertThat(Raw.get(github, path, "localhost:" + port, Map.of()).status())
                    .isEqualTo(200);
            assertThat(github.served()).as("a refused request is no GitHub request").hasSize(1);
        }
    }

    // Prevents a control request of any size from being read whole into memory.
    @Test
    void aControlBodyAbove64KilobytesIsRefused() throws Exception {
        try (var github = FakeGitHub.start(HandBuiltBoard.make(), CostModel.measured())) {
            byte[] body = new byte[64 * 1024 + 1];
            java.util.Arrays.fill(body, (byte) ' ');

            var answer = Raw.send(github, "POST", "/_fake/edits", body);

            assertThat(answer.statusCode()).isEqualTo(413);
        }
    }
}
