package org.fuin.porelo.forge.github.fake;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

import com.fasterxml.jackson.databind.JsonNode;
import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import org.fuin.porelo.forge.github.GitHubClient;
import org.fuin.porelo.forge.github.GitHubException;
import org.fuin.porelo.forge.github.GitHubGraphQl;
import org.fuin.porelo.forge.github.Strictness;
import org.fuin.porelo.forge.http.Http;
import org.fuin.porelo.forge.http.HttpObserver;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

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
            var rest =
                    new GitHubClient(
                            github.base(), new Http(http(), HttpObserver.NONE), Strictness.STRICT);
            var graphQl =
                    new GitHubGraphQl(
                            github.base(), new Http(http(), HttpObserver.NONE), Strictness.STRICT);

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
            var rest =
                    new GitHubClient(
                            github.base(), new Http(http(), HttpObserver.NONE), Strictness.STRICT);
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

    // Prevents a planned fault from spending the budget: GitHub refuses such a request, or fails
    // on it, without counting it, so a program retrying it would run out early.
    @ParameterizedTest
    @EnumSource(
            value = Fault.class,
            names = {
                "RATE_LIMIT",
                "SECONDARY_RATE_LIMIT",
                "GRAPHQL_RATE_LIMIT",
                "BAD_GATEWAY",
                "RESOURCE_LIMITS"
            })
    void aFaultSpendsNothing(Fault fault) throws Exception {
        try (var github = FakeGitHub.start(HandBuiltBoard.make(), CostModel.measured())) {
            github.rateLimit(100);
            boolean graphQl = fault == Fault.GRAPHQL_RATE_LIMIT || fault == Fault.RESOURCE_LIMITS;
            github.faults().next(1, "", fault);

            send(github, graphQl);
            HttpResponse<String> after = send(github, graphQl);

            assertThat(header(after, "x-ratelimit-remaining"))
                    .as("only the request after the fault spent")
                    .isEqualTo("99");
        }
    }

    // Prevents the refusal of writes from spending the budget: once it is spent, the answers name
    // the reset as a wait, which this refusal must not.
    @Test
    void aRefusedWriteSpendsNothing() throws Exception {
        Board board = HandBuiltBoard.make();
        String issue = board.issues.keySet().iterator().next();
        try (var github = FakeGitHub.start(board, CostModel.measured())) {
            github.rateLimit(100);
            github.faults().next(2, "", Fault.SECONDARY_WRITE_LIMIT);

            HttpResponse<String> graphQl = Raw.send(github, "POST", "graphql", comment(issue));
            HttpResponse<String> rest =
                    Raw.send(github, "POST", "/repos/fake-org/one/labels", "{\"name\":\"x\"}");

            assertThat(graphQl.statusCode()).isEqualTo(200);
            assertThat(rest.statusCode()).isEqualTo(403);
            for (HttpResponse<String> refused : java.util.List.of(graphQl, rest)) {
                assertThat(header(refused, "x-ratelimit-remaining")).isEqualTo("100");
                assertThat(refused.headers().firstValue("retry-after")).isEmpty();
            }
        }
    }

    // Prevents a write answered 502 from spending another budget than the fake means it to: a
    // planned one nothing, one the cost model cuts a point, as any write. What GitHub itself
    // charges for a write it cuts is not measured; this holds the fake to what it does.
    @Test
    void aPlannedBadGatewayOnAWriteSpendsNothingAndACutOneAPoint() throws Exception {
        CostModel cutting =
                new CostModel(
                        Map.of(),
                        Duration.ZERO,
                        Long.MAX_VALUE / 2,
                        0,
                        Map.of("addComment", Duration.ofSeconds(11)),
                        Duration.ofSeconds(10));
        Board board = HandBuiltBoard.make();
        String issue = board.issues.keySet().iterator().next();
        try (var github = FakeGitHub.start(board, cutting)) {
            github.rateLimit(100);
            github.faults().next(1, "GraphQL", Fault.BAD_GATEWAY);

            HttpResponse<String> planned = Raw.send(github, "POST", "graphql", comment(issue));
            HttpResponse<String> cut = Raw.send(github, "POST", "graphql", comment(issue));

            assertThat(planned.statusCode()).isEqualTo(502);
            assertThat(header(planned, "x-ratelimit-remaining")).isEqualTo("100");
            assertThat(cut.statusCode()).isEqualTo(502);
            assertThat(header(cut, "x-ratelimit-remaining")).isEqualTo("99");
        }
    }

    private static String comment(String issue) {
        var envelope = Raw.JSON.createObjectNode();
        envelope.put(
                "query",
                "mutation ChangeItems($v0: AddCommentInput!) { a0: addComment(input: $v0) {"
                        + " commentEdge { node { id } } } }");
        envelope.putObject("variables")
                .putObject("v0")
                .put("subjectId", issue)
                .put("body", "echo marker");
        return envelope.toString();
    }

    private static HttpResponse<String> send(FakeGitHub github, boolean graphQl) throws Exception {
        return graphQl
                ? Raw.send(github, "POST", "graphql", fieldsQuery())
                : Raw.send(github, "GET", "/repos/fake-org/one/labels", "");
    }

    // Prevents a request the fake cannot read from slipping past a spent budget: GitHub answers
    // the rate limit before it reads the body.
    @Test
    void aMalformedOrTooLargeRequestAnswersTheRateLimitOnceSpent() throws Exception {
        try (var github = FakeGitHub.start(HandBuiltBoard.make(), CostModel.measured())) {
            github.rateLimit(1);
            Raw.send(github, "POST", "graphql", fieldsQuery());
            Raw.send(github, "GET", "/repos/fake-org/one/labels", "");
            byte[] large = new byte[FakeGitHub.MOST_BODY + 1];
            java.util.Arrays.fill(large, (byte) ' ');

            HttpResponse<String> malformed = Raw.send(github, "POST", "graphql", "{\"query\": ");
            HttpResponse<String> tooLarge =
                    Raw.send(github, "PATCH", "/repos/fake-org/one/issues/1", large);

            assertThat(malformed.statusCode()).isEqualTo(200);
            assertThat(
                            Raw.JSON
                                    .readTree(malformed.body())
                                    .path("errors")
                                    .path(0)
                                    .path("type")
                                    .asText())
                    .isEqualTo("RATE_LIMITED");
            assertThat(tooLarge.statusCode()).isEqualTo(403);
            assertThat(header(tooLarge, "x-ratelimit-remaining")).isEqualTo("0");
        }
    }

    // Prevents the primary rate limit's words from differing from GitHub's, which
    // primary-rate-limited.json records with a closing period, or its reset from going missing.
    @Test
    void thePrimaryRateLimitSaysWhatGitHubSays() throws Exception {
        try (var github = FakeGitHub.start(HandBuiltBoard.make(), CostModel.measured())) {
            github.rateLimit(1);
            Raw.send(github, "GET", "/repos/fake-org/one/labels", "");

            HttpResponse<String> limited =
                    Raw.send(github, "GET", "/repos/fake-org/one/labels", "");

            assertThat(limited.statusCode()).isEqualTo(403);
            assertThat(Raw.JSON.readTree(limited.body()).path("message").asText())
                    .isEqualTo("API rate limit exceeded.");
            assertThat(header(limited, "x-ratelimit-reset")).isNotBlank();
            assertThat(header(limited, "x-ratelimit-used")).isEqualTo("1");
        }
    }

    // Prevents a request's headers from showing what requests answered while it waited spent:
    // the headers must say what the body's rateLimit says, as GitHub's do.
    @Test
    void theHeadersSayWhatTheRequestsOwnSpendingLeft() throws Exception {
        CostModel slow =
                new CostModel(
                                Map.of("GraphQL ProjectFields", Duration.ofMillis(1500)),
                                Duration.ZERO,
                                1_000_000_000L,
                                0)
                        .waiting(1);
        try (var github = FakeGitHub.start(HandBuiltBoard.make(), slow)) {
            github.rateLimit(100);
            HttpClient http = http();
            var waiting =
                    http.sendAsync(
                            java.net.http.HttpRequest.newBuilder(github.base().resolve("graphql"))
                                    .POST(
                                            java.net.http.HttpRequest.BodyPublishers.ofString(
                                                    fieldsQuery()))
                                    .build(),
                            HttpResponse.BodyHandlers.ofString());
            while (github.served().isEmpty()) Thread.onSpinWait();
            Raw.send(github, "POST", "graphql", fieldsQuery().replace("ProjectFields", "Other"));

            HttpResponse<String> first = waiting.get();
            JsonNode limit = Raw.JSON.readTree(first.body()).path("data").path("rateLimit");

            assertThat(limit.path("remaining").asInt()).isEqualTo(99);
            assertThat(header(first, "x-ratelimit-remaining"))
                    .as("the request's own spending, not the one answered while it waited")
                    .isEqualTo("99");
        }
    }

    private static String header(HttpResponse<String> answer, String name) {
        return answer.headers().firstValue(name).orElseThrow();
    }
}
