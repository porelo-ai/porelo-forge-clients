package org.fuin.porelo.forge.github.fake;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.forge.github.Batch;
import org.fuin.porelo.forge.github.GitHubGraphQl;
import org.fuin.porelo.forge.github.GitHubGraphQl.FieldValue;
import org.fuin.porelo.forge.github.GitHubGraphQl.ItemChange;
import org.fuin.porelo.forge.github.Strictness;
import org.fuin.porelo.forge.http.Http;
import org.fuin.porelo.forge.http.HttpObserver;
import org.junit.jupiter.api.Test;

/** changeIssues side by side, as the fake's charged time shows it. */
class SideBySideTest {
    private static final String TOKEN = "synthetic-access-token";
    private static final Duration LATENCY = Duration.ofMillis(1000);

    private static Board board() {
        return BoardGenerator.generate(
                "fake-org",
                1,
                BoardShape.small(),
                3,
                Clock.fixed(Instant.parse("2026-06-01T00:00:00Z"), ZoneOffset.UTC),
                List.of(
                        FieldSpec.singleSelect("Status", "Todo", "Done"),
                        FieldSpec.number("Rank"),
                        FieldSpec.number("Estimate")));
    }

    // Every request is charged 1 s, of which the fake waits half. Requests share a start only when
    // each arrives before the others' answers end, so the wait leaves a loaded machine 500 ms to
    // send them, while a test of two rounds stays near 1 s.
    private static final double WAIT_FACTOR = 0.5;

    private static FakeGitHub start(Board board) throws Exception {
        return FakeGitHub.start(
                board, new CostModel(Map.of(), LATENCY, Long.MAX_VALUE / 2, WAIT_FACTOR));
    }

    private static GitHubGraphQl client(FakeGitHub github, int sideBySide) {
        return new GitHubGraphQl(
                        github.base(),
                        new Http(HttpClient.newHttpClient(), HttpObserver.NONE),
                        Strictness.STRICT)
                .withRequestsSideBySide(sideBySide);
    }

    private static String field(Board board, String name) {
        return board.fields.stream().filter(f -> f.name.equals(name)).findFirst().orElseThrow().id;
    }

    /** A number of a field on each of the items from..to, one change each. */
    private static List<ItemChange> values(Board board, String field, int from, int to) {
        List<ItemChange> changes = new ArrayList<>();
        for (int index = from; index < to; index++)
            changes.add(
                    new ItemChange.Value(
                            FieldValue.number(
                                    board.items.get(index).id, field(board, field), index)));
        return changes;
    }

    // Prevents a batch of independent changes from waiting on GitHub one request at a time: three
    // requests of eight take one request's time.
    @Test
    void independentRequestsGoSideBySide() throws Exception {
        Board board = board();
        try (var github = start(board)) {
            Batch<String> batch =
                    client(github, 4)
                            .changeIssues(TOKEN, board.projectId(), values(board, "Rank", 0, 24));

            assertThat(batch.complete()).isTrue();
            assertThat(github.served()).hasSize(3);
            assertThat(github.elapsed()).as("three requests at once").isEqualTo(LATENCY);
            assertThat(batch.outcomes())
                    .extracting(Batch.Outcome::value)
                    .as("the outcomes keep the changes' order")
                    .containsExactlyElementsOf(
                            board.items.subList(0, 24).stream().map(item -> item.id).toList());
        }
    }

    // Prevents a change of an item from passing an earlier change of the same item: the request
    // that touches it again waits for the one before.
    @Test
    void aRequestWaitsForAnEarlierOneThatTouchesItsItems() throws Exception {
        Board board = board();
        try (var github = start(board)) {
            List<ItemChange> changes = new ArrayList<>(values(board, "Rank", 0, 16));
            changes.addAll(values(board, "Estimate", 0, 8));

            Batch<String> batch = client(github, 4).changeIssues(TOKEN, board.projectId(), changes);

            assertThat(batch.complete()).isTrue();
            assertThat(github.elapsed())
                    .as("the third request follows the first, the second runs beside them")
                    .isEqualTo(LATENCY.multipliedBy(2));
        }
    }

    // Prevents the default from changing for callers that rely on the order of their requests.
    @Test
    void oneAtATimeIsTheDefault() throws Exception {
        Board board = board();
        try (var github = start(board)) {
            var graphQl =
                    new GitHubGraphQl(
                            github.base(),
                            new Http(HttpClient.newHttpClient(), HttpObserver.NONE),
                            Strictness.STRICT);

            graphQl.changeIssues(TOKEN, board.projectId(), values(board, "Rank", 0, 24));

            assertThat(github.elapsed()).isEqualTo(LATENCY.multipliedBy(3));
        }
    }

    // Prevents more requests than asked from being in flight at once.
    @Test
    void noMoreRequestsThanAskedAreInFlight() throws Exception {
        Board board = board();
        try (var github = start(board)) {
            client(github, 2).changeIssues(TOKEN, board.projectId(), values(board, "Rank", 0, 32));

            assertThat(github.served()).hasSize(4);
            assertThat(github.elapsed())
                    .as("four requests, two at a time")
                    .isEqualTo(LATENCY.multipliedBy(2));
        }
    }

    // Prevents a rate limit from being met again by requests sent after it: once one request met
    // it, a request that had to wait is not sent.
    @Test
    void aRateLimitStopsTheRequestsNotYetSent() throws Exception {
        Board board = board();
        try (var github = start(board)) {
            github.faults().next(1, "GraphQL mutation", Fault.GRAPHQL_RATE_LIMIT);
            List<ItemChange> changes = new ArrayList<>(values(board, "Rank", 0, 8));
            changes.addAll(values(board, "Estimate", 0, 8));

            Batch<String> batch = client(github, 4).changeIssues(TOKEN, board.projectId(), changes);

            assertThat(github.served()).as("the second request waited and was not sent").hasSize(1);
            assertThat(batch.outcomes().subList(0, 8))
                    .allSatisfy(o -> assertThat(o.kind()).isEqualTo(Batch.Kind.RATE_LIMITED));
            assertThat(batch.outcomes().subList(8, 16))
                    .allSatisfy(o -> assertThat(o.kind()).isEqualTo(Batch.Kind.NOT_SENT));
        }
    }

    // Prevents a request already in flight from being lost when another meets the rate limit:
    // what it saved is read and reported.
    @Test
    void aRequestInFlightBesideARateLimitedOneKeepsWhatItSaved() throws Exception {
        Board board = board();
        try (var github = start(board)) {
            github.faults().next(1, "GraphQL mutation", Fault.GRAPHQL_RATE_LIMIT);

            Batch<String> batch =
                    client(github, 4)
                            .changeIssues(TOKEN, board.projectId(), values(board, "Rank", 0, 16));

            assertThat(github.served()).hasSize(2);
            assertThat(batch.outcomes())
                    .extracting(Batch.Outcome::kind)
                    .as("one request met the limit, the other saved its eight")
                    .containsOnly(Batch.Kind.RATE_LIMITED, Batch.Kind.SAVED)
                    .filteredOn(kind -> kind == Batch.Kind.SAVED)
                    .hasSize(8);
        }
    }

    // Prevents a cut request beside others from reading as saved: its parts are unknown, the
    // first applied, and the requests that waited for it are not sent.
    @Test
    void aCutRequestReadsAsUnknownAndStopsTheOnesThatWaitForIt() throws Exception {
        Board board = board();
        try (var github = start(board)) {
            github.faults().next(1, "GraphQL mutation", Fault.BAD_GATEWAY);
            List<ItemChange> changes = new ArrayList<>(values(board, "Rank", 0, 8));
            changes.addAll(values(board, "Estimate", 0, 8));

            Batch<String> batch = client(github, 4).changeIssues(TOKEN, board.projectId(), changes);

            assertThat(batch.outcomes().subList(0, 8))
                    .allSatisfy(o -> assertThat(o.kind()).isEqualTo(Batch.Kind.UNKNOWN));
            assertThat(batch.outcomes().subList(8, 16))
                    .allSatisfy(o -> assertThat(o.kind()).isEqualTo(Batch.Kind.NOT_SENT));
        }
    }
}
