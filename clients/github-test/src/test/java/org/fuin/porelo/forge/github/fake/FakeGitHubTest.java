package org.fuin.porelo.forge.github.fake;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import org.fuin.porelo.forge.github.GitHubClient;
import org.fuin.porelo.forge.github.GitHubException;
import org.fuin.porelo.forge.github.Strictness;
import org.junit.jupiter.api.Test;

/** The fake as a server: reached by the client through its base, recording and faulting. */
class FakeGitHubTest {
    private static final String TOKEN = "synthetic-access-token";

    private static Board board() {
        return new Board(
                "fake-org", 1, Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC));
    }

    private static HttpClient http() {
        return HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
    }

    // Prevents a request no route answers from passing unseen: it is refused naming itself, and
    // recorded as unknown, so a gap in the fake shows in the test that met it.
    @Test
    void aRequestWithoutARouteIsRefusedAndRecorded() throws Exception {
        try (var github = FakeGitHub.start(board(), CostModel.measured())) {
            var client = new GitHubClient(github.base(), http(), Strictness.STRICT);

            assertThatExceptionOfType(GitHubException.class)
                    .isThrownBy(() -> client.ownKeys(TOKEN, 1, 1))
                    .satisfies(ex -> assertThat(ex.status()).isEqualTo(501));

            assertThat(github.served())
                    .singleElement()
                    .satisfies(
                            served -> {
                                assertThat(served.path()).isEqualTo("/user/keys");
                                assertThat(served.kind()).isEqualTo("unknown");
                                assertThat(served.charged()).isPositive();
                            });
        }
    }

    // Prevents a planned fault from being skipped or applied to more requests than planned.
    @Test
    void aPlannedFaultAnswersOnlyTheRequestsPlanned() throws Exception {
        try (var github = FakeGitHub.start(board(), CostModel.measured())) {
            var client = new GitHubClient(github.base(), http(), Strictness.STRICT);
            github.faults().next(1, "", Fault.RATE_LIMIT);

            assertThatExceptionOfType(GitHubException.class)
                    .isThrownBy(() -> client.ownKeys(TOKEN, 1, 1))
                    .satisfies(ex -> assertThat(ex.rateLimited()).isTrue());
            assertThatExceptionOfType(GitHubException.class)
                    .isThrownBy(() -> client.ownKeys(TOKEN, 1, 1))
                    .satisfies(ex -> assertThat(ex.status()).isEqualTo(501));
            assertThat(github.served())
                    .extracting(Served::fault)
                    .containsExactly("RATE_LIMIT", "none");
        }
    }
}
