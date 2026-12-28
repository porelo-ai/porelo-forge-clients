package org.fuin.porelo.forge.github;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.fasterxml.jackson.databind.JsonNode;
import java.net.URI;
import java.net.http.HttpRequest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import org.fuin.porelo.forge.github.GitHubGraphQl.FieldValue;
import org.fuin.porelo.forge.github.GitHubGraphQl.IssueNumber;
import org.fuin.porelo.forge.github.GitHubGraphQl.ItemChange;
import org.fuin.porelo.forge.github.GitHubGraphQl.ItemLimits;
import org.fuin.porelo.forge.github.model.IssuesUpdateCommentRequest;
import org.fuin.porelo.forge.github.replay.ReplayHttpClient;
import org.fuin.porelo.forge.http.Before;
import org.fuin.porelo.forge.http.Http;
import org.fuin.porelo.forge.http.Retry;
import org.junit.jupiter.api.Test;

/**
 * What an observer is told of the client's requests. Harm: a token, a name or a text that ends up
 * in a trace, a request nobody sees, or one that loses its caller's trace.
 */
class GitHubObservedTest {
    private static final URI BASE = URI.create("https://ghe.test/api/v3/");
    private static final URI WEB = URI.create("https://ghe.test/");
    private static final String TOKEN = "planted-token";

    private final ToldObserver told = new ToldObserver();
    private final ReplayHttpClient answers = new ReplayHttpClient();
    private final Http http = new Http(answers, told);
    private final GitHubClient client =
            new GitHubClient(BASE, WEB, http, Strictness.LENIENT).withRetry(Retry.NONE);
    private final GitHubGraphQl graphQl = new GitHubGraphQl(BASE, http).withRetry(Retry.NONE);

    @Test
    void aReadIsToldOnceWithItsRouteAndTheRepositoryThatAnswered() {
        answers.answer(200, Map.of("x-ratelimit-remaining", List.of("41")), "[]")
                .answer(304, Map.of("etag", List.of("\"t\"")), "");

        client.pulls(TOKEN, "o", "r.x", "open", 1, 5);
        client.issuesIfChanged(TOKEN, "o", "r.x", null, null, null, 1, 5, "\"t\"");

        assertThat(told.requests)
                .as("an answer and a 304 both confirm the name")
                .containsExactly(
                        "GET /repos/{owner}/{repo}/pulls ghe.test:443 200"
                                + " {x-ratelimit-remaining=[41]} bytes=2 porelo.repository=o/r.x",
                        "GET /repos/{owner}/{repo}/issues ghe.test:443 304 bytes=0"
                                + " porelo.repository=o/r.x");
        assertThat(answers.requests().getFirst().uri())
                .as("the address is what it was, below the base's own path")
                .isEqualTo(
                        URI.create(
                                "https://ghe.test/api/v3/repos/o/r%2Ex/pulls?state=open&page=1&per_page=5"));
    }

    @Test
    void nothingACallerPassesReachesTheObserverUnlessTheForgeConfirmedIt() {
        answers.otherwise(
                request -> new ReplayHttpClient.Answer(404, Map.of(), "{\"message\":\"planted\"}"));

        for (Runnable call :
                List.<Runnable>of(
                        () -> client.pulls(TOKEN, "planted-o", "planted-r", "planted-q", 1, 5),
                        () -> client.issue(TOKEN, "planted-o", "planted-r", 987_654),
                        () -> client.ref(TOKEN, "planted-o", "planted-r", "heads/planted"),
                        () -> client.profile("planted-login"),
                        () -> client.plainKeys("planted-login"),
                        () ->
                                client.createIssueComment(
                                        TOKEN,
                                        "planted-o",
                                        "planted-r",
                                        987_654,
                                        new IssuesUpdateCommentRequest("planted-body")),
                        () -> client.deleteLabel(TOKEN, "planted-o", "planted-r", "planted/label"),
                        () -> client.jobLogs(TOKEN, "planted-o", "planted-r", 987_654),
                        () ->
                                client.projectItemsIfChanged(
                                        TOKEN, "planted-org", 987_654, null, 5, null),
                        () -> graphQl.reviewThreads(TOKEN, "planted-o", "planted-r", 987, null))) {
            assertThat(catchThrowable(call::run)).as("refused").isNotNull();
        }

        assertThat(told.requests).as("each call is told").hasSize(10);
        assertThat(String.join("\n", told.requests))
                .as("a name the forge did not answer for may be anybody's text")
                .doesNotContain("planted", "987")
                .contains("porelo.repository=unknown", "porelo.board=unknown");
    }

    @Test
    void aGraphQlRequestIsToldWithItsOperationItsCostAndItsNames() {
        answers.answer(200, Map.of(), "{\"data\":{\"repository\":null}}")
                .answer(
                        200,
                        Map.of(),
                        "{\"data\":{\"repository\":{\"issues\":{\"totalCount\":0,\"nodes\":[],"
                                + "\"pageInfo\":{\"hasNextPage\":false,\"endCursor\":null}}},"
                                + "\"rateLimit\":{\"cost\":3,\"remaining\":9,"
                                + "\"resetAt\":\"2026-01-01T00:00:00Z\"}}}")
                .answer(
                        200,
                        Map.of(),
                        "{\"data\":{\"organization\":null},\"errors\":[{\"type\":\"NOT_FOUND\","
                                + "\"path\":[\"organization\"],\"message\":\"planted\"}]}");

        graphQl.reviewThreads(TOKEN, "o", "r", 1, null);
        graphQl.openIssueIds(TOKEN, "o/r", null, 5);
        catchThrowable(() -> graphQl.projectFields(TOKEN, "planted-org", 7, null));

        assertThat(told.requests)
                .as("a 200 with errors confirms no name; only a query that asks its cost has one")
                .containsExactly(
                        "POST /graphql ghe.test:443 200 bytes=28"
                                + " porelo.graphql.operation=ReviewThreads porelo.repository=o/r",
                        told.requests.get(1),
                        told.requests.get(2));
        assertThat(told.requests.get(1))
                .as("the cost, read from the body")
                .endsWith(
                        " porelo.graphql.operation=OpenIssueIds porelo.graphql.cost=3"
                                + " porelo.repository=o/r");
        assertThat(told.requests.get(2))
                .as("an organization GitHub does not know")
                .endsWith(" porelo.graphql.operation=ProjectFields porelo.board=unknown");
    }

    @Test
    void aGraphQlAnswerThatCannotBeReadConfirmsNoName() {
        answers.otherwise(request -> new ReplayHttpClient.Answer(200, Map.of(), "no JSON"));

        catchThrowable(() -> graphQl.reviewThreads(TOKEN, "planted-o", "planted-r", 1, null));
        catchThrowable(
                () ->
                        graphQl.withMostAnswerBytes(2)
                                .reviewThreads(TOKEN, "planted-o", "planted-r", 1, null));

        assertThat(told.requests)
                .as("one that is no JSON, and one past its bound")
                .hasSize(2)
                .allSatisfy(line -> assertThat(line).endsWith(" porelo.repository=unknown"));
    }

    @Test
    void aBoardThatAnsweredIsToldByItsOwnerAndNumber() {
        answers.answer(200, Map.of(), "[]");

        client.projectItemsIfChanged(TOKEN, "org", 7, null, 5, null);

        assertThat(told.requests.getFirst()).as("the board").endsWith(" porelo.board=org/7");
    }

    @Test
    void everyStepOfAJobLogIsToldWithoutTheStoresAddress() {
        answers.answer(
                        302,
                        Map.of("Location", List.of("https://store.test/planted/log?sig=planted")),
                        "")
                .answer(200, Map.of(), "text");

        ScopedValue.where(ToldObserver.TRACE, "t1")
                .run(() -> client.jobLogs(TOKEN, "o", "r", 987_654));

        assertThat(told.requests)
                .as("the forge answered for the repository by handing out its log")
                .containsExactly(
                        "GET /repos/{owner}/{repo}/actions/jobs/{job_id}/logs ghe.test:443 302"
                                + " bytes=0 porelo.repository=o/r",
                        "GET /{log} store.test:443 200 bytes=4");
        assertThat(answers.requests())
                .as("both steps belong to the caller's trace")
                .allSatisfy(request -> assertThat(trace(request)).isEqualTo("t1"));
    }

    @Test
    void aRedirectWithinTheApiKeepsTheRoute() {
        answers.answer(301, Map.of("Location", List.of("/api/v3/repositories/9/planted")), "")
                .answer(200, Map.of(), "text");

        client.jobLogs(TOKEN, "o", "r", 987_654);

        assertThat(told.requests)
                .as("a moved name is confirmed where it answers, and no address is told")
                .containsExactly(
                        "GET /repos/{owner}/{repo}/actions/jobs/{job_id}/logs ghe.test:443 301"
                                + " bytes=0 porelo.repository=unknown",
                        "GET /repos/{owner}/{repo}/actions/jobs/{job_id}/logs ghe.test:443 200"
                                + " bytes=4 porelo.repository=o/r");
    }

    @Test
    void requestsSideBySideCarryTheirCallersTraceAndWhatItKnows() {
        // Eight at once, so none runs on the calling thread after all.
        var together = new CyclicBarrier(8);
        answers.otherwise(
                request -> {
                    try {
                        together.await(20, TimeUnit.SECONDS);
                    } catch (Exception alone) {
                        throw new IllegalStateException("not side by side", alone);
                    }
                    return new ReplayHttpClient.Answer(200, Map.of(), "{\"data\":{}}");
                });
        List<ItemChange> changes =
                IntStream.range(0, 64)
                        .<ItemChange>mapToObj(
                                i -> new ItemChange.Value(FieldValue.number("I_" + i, "F", i)))
                        .toList();

        ScopedValue.where(ToldObserver.TRACE, "t1")
                .where(Http.BEFORE, new Before(2, Duration.ZERO, Duration.ZERO, ""))
                .run(() -> graphQl.withRequestsSideBySide(8).changeIssues(TOKEN, "P", changes));

        assertThat(answers.requests()).as("requests").hasSize(8);
        assertThat(answers.requests())
                .as("a request without its caller's trace starts one of its own")
                .allSatisfy(request -> assertThat(trace(request)).isEqualTo("t1"));
        assertThat(told.requests)
                .as("each is told the number of the try")
                .allSatisfy(line -> assertThat(line).contains(" try=2 "));
    }

    @Test
    void withNothingBoundARequestCarriesNoTrace() {
        answers.answer(200, Map.of(), "[]");

        client.ownKeys(TOKEN, 1, 1);

        assertThat(trace(answers.requests().getFirst())).as("no trace").isEqualTo("none");
        assertThat(told.requests.getFirst()).as("no try").doesNotContain("try=");
    }

    @Test
    void anAnswerPastItsBoundIsToldAndClosed() {
        answers.answer(200, Map.of(), "[1,2,3]");

        catchThrowable(() -> client.withMostAnswerBytes(2).pulls(TOKEN, "o", "r", "open", 1, 5));

        assertThat(told.requests).as("told once, though the call fails").hasSize(1);
    }

    // Harm: a key the collector does not know is dropped without a word.
    @Test
    void everyKeyIsInTheOneListOfKeys() throws Exception {
        List<String> known = new ArrayList<>();
        try (var in = getClass().getResourceAsStream("/attribute-keys.txt")) {
            known.addAll(new String(in.readAllBytes()).lines().toList());
        }
        assertThat(known)
                .as("the list")
                .contains(Asked.REPOSITORY, Asked.BOARD, Asked.OPERATION, Asked.COST);

        aGraphQlRequestIsToldWithItsOperationItsCostAndItsNames();
        assertThat(told.keys).as("the keys told").isNotEmpty().isSubsetOf(known);
    }

    @Test
    void aFailingListenerLeavesNoRequestOpen() {
        answers.answer(200, Map.of(), "[]");
        GitHubClient listened =
                client.withListener(
                        exchange -> {
                            throw new AssertionError("listener");
                        });

        catchThrowable(() -> listened.pulls(TOKEN, "o", "r", "open", 1, 5));

        assertThat(told.requests).as("a request never closed is never reported").hasSize(1);
    }

    @Test
    void issuesAskedByNumberNameTheirRepositoryWhenItIsOne() {
        answers.otherwise(request -> new ReplayHttpClient.Answer(200, Map.of(), "{\"data\":{}}"));

        for (List<String> repositories : List.of(List.of("a"), List.of("a", "b"))) {
            Map<String, Object> asked =
                    ProjectBoard.issueBoardByNumber(
                            repositories.stream().map(r -> new IssueNumber("o", r, 1)).toList(),
                            ItemLimits.DEFAULT);
            client.graphQl(TOKEN, asked, JsonNode.class);
        }

        assertThat(told.requests.getFirst()).as("one").endsWith(" porelo.repository=o/a");
        assertThat(told.requests.getLast()).as("several").doesNotContain("porelo.repository");
    }

    private static String trace(HttpRequest request) {
        return request.headers().firstValue("traceparent").orElse("none");
    }
}
