package org.fuin.porelo.forge.github.fake;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpClient;
import java.util.Map;
import org.fuin.porelo.forge.github.GitHubClient;
import org.fuin.porelo.forge.github.Strictness;
import org.junit.jupiter.api.Test;

/** The control endpoint answers only a caller on this machine, never a page in a browser. */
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
                    new GitHubClient(github.base(), HttpClient.newHttpClient(), Strictness.STRICT);
            client.labels("synthetic-access-token", "fake-org", "one", 1, 30);

            assertThat(Raw.send(github, "GET", "/_fake/served", "").statusCode()).isEqualTo(200);
            assertThat(Raw.send(github, "POST", "/_fake/served/clear", "").statusCode())
                    .isEqualTo(200);
        }
    }
}
