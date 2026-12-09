package org.fuin.porelo.forge.github.fake;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

import com.fasterxml.jackson.databind.JsonNode;
import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import org.fuin.porelo.forge.github.GitHubClient;
import org.fuin.porelo.forge.github.GitHubException;
import org.fuin.porelo.forge.github.GitHubGraphQl;
import org.fuin.porelo.forge.github.Strictness;
import org.junit.jupiter.api.Test;

/** The fake's primary rate limit: one budget per resource, spent, run out and reset. */
class RateBudgetTest {
    private static final String TOKEN = "synthetic-access-token";
    private static final String FIELDS =
            "query ProjectFields($org: String!, $number: Int!) { organization(login: $org) {"
                    + " projectV2(number: $number) { id } } rateLimit { cost remaining resetAt } }";

    private static HttpClient http() {
        return HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
    }

    private static String fieldsQuery() {
        var envelope = Raw.JSON.createObjectNode();
        envelope.put("query", FIELDS);
        envelope.putObject("variables").put("org", "fake-org").put("number", 1);
        return envelope.toString();
    }

    // Prevents a program's handling of GitHub's primary rate limit from going untested: a budget
    // spent to its end answers the limit, through the client, for REST and GraphQL alike, and
    // one resource running out leaves the other.
    @Test
    void aBudgetSpentAnswersTheRateLimit() throws Exception {
        try (var github = FakeGitHub.start(HandBuiltBoard.make(), CostModel.measured())) {
            github.rateLimit(2);
            var rest = new GitHubClient(github.base(), http(), Strictness.STRICT);
            var graphQl = new GitHubGraphQl(github.base(), http(), Strictness.STRICT);

            rest.labels(TOKEN, "fake-org", "one", 1, 30);
            rest.labels(TOKEN, "fake-org", "one", 1, 30);
            assertThatExceptionOfType(GitHubException.class)
                    .isThrownBy(() -> rest.labels(TOKEN, "fake-org", "one", 1, 30))
                    .satisfies(
                            failure -> {
                                assertThat(failure.status()).isEqualTo(403);
                                assertThat(failure.rateLimited()).isTrue();
                                assertThat(failure.rateLimit().remaining()).isZero();
                            });

            graphQl.projectFields(TOKEN, "fake-org", 1, null);
            graphQl.projectFields(TOKEN, "fake-org", 1, null);
            assertThatExceptionOfType(GitHubException.class)
                    .isThrownBy(() -> graphQl.projectFields(TOKEN, "fake-org", 1, null))
                    .satisfies(failure -> assertThat(failure.rateLimited()).isTrue());
        }
    }

    // Prevents a budget from staying spent once its hour is over, so a program that waits for
    // the reset would wait forever, or from coming back before it.
    @Test
    void theBudgetComesBackWhenTheClockPassesItsReset() throws Exception {
        Board board = HandBuiltBoard.make();
        try (var github = FakeGitHub.start(board, CostModel.measured())) {
            github.rateLimit(1);
            var rest = new GitHubClient(github.base(), http(), Strictness.STRICT);
            rest.labels(TOKEN, "fake-org", "one", 1, 30);

            Edits.advance(board, Duration.ofMinutes(59));
            assertThatExceptionOfType(GitHubException.class)
                    .isThrownBy(() -> rest.labels(TOKEN, "fake-org", "one", 1, 30))
                    .satisfies(
                            failure -> {
                                assertThat(failure.rateLimited()).isTrue();
                                assertThat(failure.rateLimit().reset())
                                        .as("an hour after the first request spent")
                                        .isEqualTo(HandBuiltBoard.START.plusSeconds(3600));
                            });

            Edits.advance(board, Duration.ofMinutes(2));
            var again =
                    rest.issuesIfChanged(TOKEN, "fake-org", "one", "all", null, null, 1, 30, null);
            assertThat(again.rateLimit().remaining()).isZero();
            assertThat(again.rateLimit().limit()).isEqualTo(1L);
            assertThat(again.rateLimit().reset())
                    .as("a new hour from the first request after the reset")
                    .isEqualTo(HandBuiltBoard.START.plusSeconds(61 * 60 + 3600));
        }
    }

    // Prevents the headers and GraphQL's own rateLimit from counting apart, so a program reading
    // either would see another budget than the fake keeps.
    @Test
    void headersAndGraphQlsRateLimitAgree() throws Exception {
        try (var github = FakeGitHub.start(HandBuiltBoard.make(), CostModel.measured())) {
            github.rateLimit(100);
            HttpResponse<String> labels = Raw.send(github, "GET", "/repos/fake-org/one/labels", "");
            HttpResponse<String> first = Raw.send(github, "POST", "graphql", fieldsQuery());
            Raw.send(github, "GET", "/repos/fake-org/one/issues", "");
            HttpResponse<String> second = Raw.send(github, "POST", "graphql", fieldsQuery());
            JsonNode limit = Raw.JSON.readTree(second.body()).path("data").path("rateLimit");

            assertThat(header(labels, "x-ratelimit-resource")).isEqualTo("core");
            assertThat(header(labels, "x-ratelimit-remaining")).isEqualTo("99");
            assertThat(header(labels, "x-ratelimit-limit")).isEqualTo("100");
            assertThat(header(first, "x-ratelimit-resource")).isEqualTo("graphql");
            assertThat(header(first, "x-ratelimit-remaining")).isEqualTo("99");
            assertThat(limit.path("cost").asInt()).isEqualTo(1);
            assertThat(limit.path("remaining").asInt())
                    .as("the GraphQL budget, untouched by the REST reads between")
                    .isEqualTo(98);
            assertThat(header(second, "x-ratelimit-remaining")).isEqualTo("98");
            assertThat(header(second, "x-ratelimit-used")).isEqualTo("2");
            assertThat(Instant.parse(limit.path("resetAt").asText()).getEpochSecond())
                    .isEqualTo(Long.parseLong(header(second, "x-ratelimit-reset")));
        }
    }

    private static String header(HttpResponse<String> answer, String name) {
        return answer.headers().firstValue(name).orElseThrow();
    }
}
