package org.fuin.porelo.forge.github.fake;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Collectors;
import org.fuin.porelo.forge.github.Batch;
import org.fuin.porelo.forge.github.Conditional;
import org.fuin.porelo.forge.github.Delivery;
import org.fuin.porelo.forge.github.GitHubClient;
import org.fuin.porelo.forge.github.GitHubException;
import org.fuin.porelo.forge.github.GitHubGraphQl;
import org.fuin.porelo.forge.github.GitHubGraphQl.FieldValue;
import org.fuin.porelo.forge.github.Page;
import org.fuin.porelo.forge.github.Strictness;
import org.fuin.porelo.forge.github.model.Issue;
import org.fuin.porelo.forge.github.model.IssuesCreateLabelRequest;
import org.fuin.porelo.forge.http.Http;
import org.fuin.porelo.forge.http.HttpObserver;
import org.fuin.porelo.forge.http.Retry;
import org.junit.jupiter.api.Test;

/** The fake as a server: reached by the client through its base, recording and faulting. */
class FakeGitHubTest {
    private static final String TOKEN = "synthetic-access-token";
    private static final IssuesCreateLabelRequest MADE =
            new IssuesCreateLabelRequest("made", "0e8a16", "Made");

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
            var client =
                    new GitHubClient(
                                    github.base(),
                                    new Http(http(), HttpObserver.NONE),
                                    Strictness.STRICT)
                            .withRetry(Retry.NONE);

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
            var client =
                    new GitHubClient(
                                    github.base(),
                                    new Http(http(), HttpObserver.NONE),
                                    Strictness.STRICT)
                            .withRetry(Retry.NONE);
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

    // Prevents a base of an IPv6 loopback address from being no URI, or one whose port is read
    // as part of its host.
    @Test
    void anIpv6AddressMakesABaseInBrackets() throws Exception {
        InetAddress loopback = Inet6Address.getByName("::1");

        URI base = FakeGitHub.base(new InetSocketAddress(loopback, 8080));

        assertThat(base.getHost()).isEqualTo("[0:0:0:0:0:0:0:1]");
        assertThat(base.getPort()).isEqualTo(8080);
        assertThat(base.resolve("graphql").getPath()).isEqualTo("/graphql");
    }

    // Prevents GitHub's end of a query for its resources from being unreachable in a test, so a
    // caller's smaller pages after it are never tried.
    @Test
    void aResourceLimitFaultReadsAsResourceLimited() throws Exception {
        Board board =
                BoardGenerator.generate(
                        "fake-org",
                        1,
                        BoardShape.small(),
                        3,
                        Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC));
        try (var github = FakeGitHub.start(board, CostModel.measured())) {
            var graphQl =
                    new GitHubGraphQl(
                                    github.base(),
                                    new Http(http(), HttpObserver.NONE),
                                    Strictness.STRICT)
                            .withRetry(Retry.NONE);
            github.faults().next(1, "GraphQL ProjectItems", Fault.RESOURCE_LIMITS);

            assertThatExceptionOfType(GitHubException.class)
                    .isThrownBy(() -> graphQl.projectItems(TOKEN, "fake-org", 1, null, 100))
                    .satisfies(failure -> assertThat(failure.resourceLimited()).isTrue());
            assertThat(graphQl.projectItems(TOKEN, "fake-org", 1, null, 50).items())
                    .as("the next page is answered")
                    .hasSize(50);
            assertThat(github.served())
                    .extracting(Served::fault)
                    .containsExactly("RESOURCE_LIMITS", "none");
        }
    }

    // Prevents a cut connection from reading as an answer, or as a request never sent. A POST,
    // since the JDK's client sends a cut GET once more on its own.
    @Test
    void aCutReadsAsSentAndUnanswered() throws Exception {
        try (var github = FakeGitHub.start(HandBuiltBoard.make(), CostModel.measured())) {
            var graphQl =
                    new GitHubGraphQl(
                                    github.base(),
                                    new Http(http(), HttpObserver.NONE),
                                    Strictness.STRICT)
                            .withRetry(Retry.NONE);
            github.faults().next(1, "GraphQL ProjectFields", Fault.CUT);

            assertThatExceptionOfType(GitHubException.class)
                    .isThrownBy(() -> graphQl.projectFields(TOKEN, "fake-org", 1, null))
                    .satisfies(
                            failure ->
                                    assertThat(failure.delivery())
                                            .isEqualTo(Delivery.SENT_UNANSWERED));
            assertThat(graphQl.projectFields(TOKEN, "fake-org", 1, null).fields()).hasSize(1);
            assertThat(github.served()).extracting(Served::fault).containsExactly("CUT", "none");
        }
    }

    // Prevents a secondary rate limit from reading as a refusal, or without the wait it names.
    @Test
    void aSecondaryRateLimitReadsAsRateLimitedWithItsWait() throws Exception {
        try (var github = FakeGitHub.start(HandBuiltBoard.make(), CostModel.measured())) {
            var client =
                    new GitHubClient(
                                    github.base(),
                                    new Http(http(), HttpObserver.NONE),
                                    Strictness.STRICT)
                            .withRetry(Retry.NONE);
            github.faults().next(1, "", Fault.SECONDARY_RATE_LIMIT);

            assertThatExceptionOfType(GitHubException.class)
                    .isThrownBy(() -> client.labels(TOKEN, "fake-org", "one", 1, 30))
                    .satisfies(
                            failure -> {
                                assertThat(failure.rateLimited()).isTrue();
                                assertThat(failure.delay()).isEqualTo(Duration.ofSeconds(60));
                            });
        }
    }

    // Prevents a refusal of writes alone from being met by a read, from changing the board or from
    // naming a wait, so a caller's growing pause would be tested against another GitHub.
    @Test
    void aSecondaryWriteLimitRefusesEveryWriteAndNoReadUntilItIsCleared() throws Exception {
        Board board = HandBuiltBoard.make();
        Board.Issue issue = HandBuiltBoard.issue(board, 1);
        try (var github = FakeGitHub.start(board, CostModel.measured())) {
            var http = new Http(http(), HttpObserver.NONE);
            var rest =
                    new GitHubClient(github.base(), http, Strictness.STRICT).withRetry(Retry.NONE);
            var graphQl =
                    new GitHubGraphQl(github.base(), http, Strictness.STRICT).withRetry(Retry.NONE);
            List<GitHubGraphQl.ItemChange> change =
                    List.of(new GitHubGraphQl.ItemChange.Text(issue.id, "Changed", null));
            github.faults().next(Integer.MAX_VALUE, "", Fault.SECONDARY_WRITE_LIMIT);

            for (int round = 0; round < 2; round++) {
                assertThat(rest.labels(TOKEN, "fake-org", "one", 1, 30).items())
                        .as("a REST read is answered")
                        .isEmpty();
                assertThat(graphQl.projectFields(TOKEN, "fake-org", 1, null).fields())
                        .as("a GraphQL read is answered")
                        .hasSize(1);
                assertThatExceptionOfType(GitHubException.class)
                        .isThrownBy(() -> rest.createLabel(TOKEN, "fake-org", "one", MADE))
                        .satisfies(
                                failure -> {
                                    assertThat(failure.status()).isEqualTo(403);
                                    assertThat(failure.rateLimited()).isTrue();
                                    assertThat(failure.namedDelay()).as("no wait named").isNull();
                                });
                Batch<String> refused = graphQl.changeIssues(TOKEN, board.projectId(), change);
                assertThat(refused.rateLimited()).isTrue();
                assertThat(refused.namedDelay()).as("no wait named").isNull();
            }
            assertThat(issue.title).as("nothing applied").isEqualTo("Issue 1");
            assertThat(rest.labels(TOKEN, "fake-org", "one", 1, 30).items()).isEmpty();

            github.faults().clear();
            rest.createLabel(TOKEN, "fake-org", "one", MADE);
            assertThat(graphQl.changeIssues(TOKEN, board.projectId(), change).complete()).isTrue();
            assertThat(issue.title).isEqualTo("Changed");
            assertThat(rest.labels(TOKEN, "fake-org", "one", 1, 30).items()).hasSize(1);
        }
    }

    // Prevents a wait factor from waiting nothing or the whole charged time, so a run that asks
    // for a share of GitHub's time would not take it.
    @Test
    void aWaitFactorWaitsThatShareOfTheChargedTime() throws Exception {
        CostModel second = new CostModel(Map.of(), Duration.ofSeconds(1), 1_000_000_000L, 0);
        try (var github = FakeGitHub.start(HandBuiltBoard.make(), second.waiting(0.25))) {
            var client =
                    new GitHubClient(
                                    github.base(),
                                    new Http(http(), HttpObserver.NONE),
                                    Strictness.STRICT)
                            .withRetry(Retry.NONE);
            client.labels(TOKEN, "fake-org", "one", 1, 30);

            long start = System.nanoTime();
            client.labels(TOKEN, "fake-org", "one", 1, 30);
            Duration took = Duration.ofNanos(System.nanoTime() - start);

            assertThat(took)
                    .as("a quarter of the second charged, well short of all of it")
                    .isBetween(Duration.ofMillis(240), Duration.ofMillis(800));
        }
    }

    // Prevents a 304 from counting against the rate limit, which GitHub does not count.
    @Test
    void aNotModifiedLeavesTheRemainingRequests() throws Exception {
        try (var github = FakeGitHub.start(HandBuiltBoard.make(), CostModel.measured())) {
            var client =
                    new GitHubClient(
                                    github.base(),
                                    new Http(http(), HttpObserver.NONE),
                                    Strictness.STRICT)
                            .withRetry(Retry.NONE);

            Conditional<Page<Issue>> first =
                    client.issuesIfChanged(
                            TOKEN, "fake-org", "one", "all", null, null, 1, 30, null);
            Conditional<Page<Issue>> again =
                    client.issuesIfChanged(
                            TOKEN, "fake-org", "one", "all", null, null, 1, 30, first.etag());
            Conditional<Page<Issue>> full =
                    client.issuesIfChanged(
                            TOKEN, "fake-org", "one", "all", null, null, 1, 30, null);

            assertThat(again.changed()).isFalse();
            assertThat(again.rateLimit().remaining()).isEqualTo(first.rateLimit().remaining());
            assertThat(full.rateLimit().remaining()).isEqualTo(first.rateLimit().remaining() - 1);
        }
    }

    // Prevents requests at the same time from being lost, recorded twice or answered from a
    // board half changed: 32 clients read and write at once, each its own item.
    @Test
    void manyClientsAtOnceAreEachAnsweredAndRecordedOnce() throws Exception {
        Board board =
                BoardGenerator.generate(
                        "fake-org",
                        1,
                        BoardShape.small(),
                        5,
                        Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC));
        Board.Field text =
                board.fields.stream()
                        .filter(field -> field.dataType.equals("TEXT"))
                        .findFirst()
                        .orElseThrow();
        int clients = 32;
        int rounds = 5;
        try (var github = FakeGitHub.start(board, CostModel.measured());
                ExecutorService pool = Executors.newFixedThreadPool(clients)) {
            var graphQl =
                    new GitHubGraphQl(
                                    github.base(),
                                    new Http(http(), HttpObserver.NONE),
                                    Strictness.STRICT)
                            .withRetry(Retry.NONE);
            var rest =
                    new GitHubClient(
                                    github.base(),
                                    new Http(http(), HttpObserver.NONE),
                                    Strictness.STRICT)
                            .withRetry(Retry.NONE);
            List<Callable<Integer>> work = new ArrayList<>();
            for (int client = 0; client < clients; client++) {
                String itemId = board.items.get(client).id;
                int index = client;
                work.add(
                        () -> {
                            for (int round = 0; round < rounds; round++) {
                                assertThat(
                                                graphQl.projectItems(TOKEN, "fake-org", 1, null, 20)
                                                        .items())
                                        .hasSize(20);
                                Batch<String> saved =
                                        graphQl.setFieldValues(
                                                TOKEN,
                                                board.projectId(),
                                                List.of(
                                                        FieldValue.text(
                                                                itemId,
                                                                text.id,
                                                                "echo marker " + index)));
                                assertThat(saved.complete()).isTrue();
                                rest.labels(TOKEN, "fake-org", "repo-01", 1, 30);
                            }
                            return index;
                        });
            }
            for (Future<Integer> done : pool.invokeAll(work)) done.get();

            List<Served> served = github.served();
            assertThat(served).as("every request is recorded once").hasSize(clients * rounds * 3);
            assertThat(served).extracting(Served::status).containsOnly(200);
            Map<String, Long> byKind =
                    served.stream()
                            .collect(Collectors.groupingBy(Served::kind, Collectors.counting()));
            assertThat(byKind.values()).containsOnly((long) clients * rounds);
            assertThat(board.items).hasSize(BoardShape.small().items());
            for (int client = 0; client < clients; client++)
                assertThat(board.items.get(client).values.get(text.id).text())
                        .isEqualTo("echo marker " + client);
            assertThat(board.lock().isLocked()).as("no request kept the lock").isFalse();
        }
    }
}
