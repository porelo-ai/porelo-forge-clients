package org.fuin.porelo.forge.github.fake;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.http.HttpClient;
import java.net.http.HttpResponse;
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

/**
 * What a write costs: each part of a mutation charged as GitHub takes it, and a request past
 * GitHub's cut answered 502 with only the parts before the cut applied.
 */
class WriteCostTest {
    private static final String TOKEN = "synthetic-access-token";
    private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int ON_BOARD = 8;
    private static final int OFF_BOARD = 25;
    private static final Duration TEN = Duration.ofSeconds(10);

    private final Board board = new Board("fake-org", 1, Clock.fixed(T0, ZoneOffset.UTC));
    private final List<Board.Issue> onBoard = new ArrayList<>();
    private final List<Board.Issue> offBoard = new ArrayList<>();
    private final List<Board.Item> items = new ArrayList<>();
    private final Board.Field note;

    // A board of one repository, eight issues on the board and 25 off it, and a text field;
    // built by hand, not generated.
    WriteCostTest() {
        long repoId = board.next();
        Board.Repo repo = new Board.Repo(Board.nodeId("R", repoId), repoId, "fake-org", "alpha");
        board.repos.put(repo.fullName(), repo);
        long fieldId = board.next();
        note = new Board.Field(Board.nodeId("PVTF", fieldId), fieldId, "Note", "TEXT");
        board.fields.add(note);
        for (int index = 0; index < ON_BOARD + OFF_BOARD; index++) {
            long id = board.next();
            Board.Issue issue =
                    new Board.Issue(
                            Board.nodeId("I", id),
                            id,
                            ++repo.lastNumber,
                            repo,
                            "Issue " + index,
                            "",
                            T0);
            board.issues.put(issue.id, issue);
            if (index < ON_BOARD) {
                onBoard.add(issue);
                long itemId = board.next();
                Board.Item item =
                        new Board.Item(Board.nodeId("PVTI", itemId), itemId, issue.id, T0);
                board.items.add(item);
                items.add(item);
            } else {
                offBoard.add(issue);
            }
        }
    }

    private static GitHubGraphQl client(FakeGitHub github) {
        HttpClient http =
                HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        return new GitHubGraphQl(
                github.base(), new Http(http, HttpObserver.NONE), Strictness.STRICT);
    }

    private List<ItemChange> addFive() {
        List<ItemChange> changes = new ArrayList<>();
        for (int index = 0; index < 5; index++)
            changes.add(new ItemChange.AddToBoard(offBoard.get(index).id));
        return changes;
    }

    private boolean onTheBoard(Board.Issue issue) {
        return board.items.stream().anyMatch(item -> issue.id.equals(item.contentId));
    }

    /** Closes the first {@code count} issues off the board in one mutation, as the client does. */
    private HttpResponse<String> closeInOne(FakeGitHub github, int count) throws Exception {
        StringBuilder declared = new StringBuilder();
        StringBuilder parts = new StringBuilder();
        ObjectNode variables = JSON.createObjectNode();
        for (int index = 0; index < count; index++) {
            declared.append(index == 0 ? "" : ", ").append("$v" + index + ": CloseIssueInput!");
            parts.append(" a" + index + ": closeIssue(input: $v" + index + ") { issue { id } }");
            variables
                    .putObject("v" + index)
                    .put("issueId", offBoard.get(index).id)
                    .put("stateReason", "COMPLETED");
        }
        ObjectNode envelope = JSON.createObjectNode();
        envelope.put("query", "mutation CloseIssues(" + declared + ") {" + parts + " }");
        envelope.set("variables", variables);
        return Raw.send(github, "POST", "graphql", envelope.toString());
    }

    // Prevents a write of many parts from being charged one flat latency, so a caller's write
    // times read far shorter than GitHub's.
    @Test
    void aWriteIsChargedByItsParts() throws Exception {
        try (var github = FakeGitHub.start(board, CostModel.measured())) {
            Batch<String> added = client(github).changeIssues(TOKEN, board.projectId(), addFive());

            assertThat(added.complete()).isTrue();
            assertThat(github.served()).singleElement().extracting(Served::status).isEqualTo(200);
            assertThat(github.charged())
                    .as("5 items added took GitHub 4.6 to 5.3 s, as measured")
                    .isBetween(Duration.ofMillis(4600), Duration.ofMillis(5300));

            github.clearServed();
            List<ItemChange> values = new ArrayList<>();
            for (Board.Item item : items)
                values.add(new ItemChange.Value(FieldValue.text(item.id, note.id, "echo marker")));
            Batch<String> set = client(github).changeIssues(TOKEN, board.projectId(), values);

            assertThat(set.complete()).isTrue();
            assertThat(github.served()).hasSize(1);
            assertThat(github.charged())
                    .as("8 values took GitHub 4.6 s, as measured")
                    .isBetween(Duration.ofMillis(4400), Duration.ofMillis(5000));
        }
    }

    // Prevents a write past GitHub's cut from passing whole, or from applying none of its parts,
    // so a caller never meets the 502 and the read back it needs.
    @Test
    void aWritePastTheCutAnswers502WithThePartsBeforeIt() throws Exception {
        CostModel measured = CostModel.measured();
        // Heavier parts than measured, since the client splits its requests well short of the
        // cut: 5 parts of 2.5 s pass it after the third.
        CostModel slow =
                new CostModel(
                        measured.latencies(),
                        measured.otherLatency(),
                        measured.bytesPerSecond(),
                        0,
                        Map.of("addProjectV2ItemById", Duration.ofMillis(2500)),
                        measured.cut());
        try (var github = FakeGitHub.start(board, slow)) {
            Batch<String> batch = client(github).changeIssues(TOKEN, board.projectId(), addFive());

            assertThat(batch.outcomes())
                    .extracting(Batch.Outcome::kind)
                    .as("a 502 leaves the client unsure which parts landed")
                    .containsOnly(Batch.Kind.UNKNOWN)
                    .hasSize(5);
            assertThat(offBoard.subList(0, 5))
                    .extracting(this::onTheBoard)
                    .as("the parts before the cut were applied, the rest not")
                    .containsExactly(true, true, true, false, false);
            assertThat(github.served())
                    .singleElement()
                    .satisfies(
                            served -> {
                                assertThat(served.status()).isEqualTo(502);
                                assertThat(served.fault()).isEqualTo("none");
                                assertThat(served.charged())
                                        .as("GitHub answers at its cut")
                                        .isEqualTo(Duration.ofSeconds(10));
                            });
        }
    }

    // Prevents the measured model from passing a write GitHub always cut: 25 closes answered 502,
    // while 10 took up to 10 s.
    @Test
    void twentyFiveClosesAreCutAsGitHubCutThem() throws Exception {
        try (var github = FakeGitHub.start(board, CostModel.measured())) {
            HttpResponse<String> answer = closeInOne(github, 25);

            assertThat(answer.statusCode()).isEqualTo(502);
            assertThat(github.charged()).as("a cut request takes GitHub its cut").isEqualTo(TEN);
            assertThat(github.served())
                    .singleElement()
                    .satisfies(served -> assertThat(served.status()).isEqualTo(502));
            assertThat(offBoard)
                    .extracting(issue -> issue.open)
                    .as("the closes that ended before the cut")
                    .containsExactlyElementsOf(
                            java.util.stream.IntStream.range(0, OFF_BOARD)
                                    .mapToObj(index -> index >= 10)
                                    .toList());

            github.clearServed();
            assertThat(closeInOne(github, 10).statusCode()).isEqualTo(200);
            assertThat(github.charged())
                    .as("10 closes took GitHub up to 10 s, as measured")
                    .isLessThan(Duration.ofSeconds(10));
        }
    }

    // Prevents a planned 502 from taking GitHub a fraction of the time the same 502 takes when the
    // cost model cuts the write: GitHub answers it at its cut either way.
    @Test
    void aPlannedBadGatewayIsChargedTheCut() throws Exception {
        try (var github = FakeGitHub.start(board, CostModel.measured())) {
            github.faults().next(1, "GraphQL", Fault.BAD_GATEWAY);

            assertThat(closeInOne(github, 5).statusCode()).isEqualTo(502);
            assertThat(github.charged()).isEqualTo(TEN);
        }
    }

    // Prevents a part that ends exactly at the cut from being applied: GitHub has ended the
    // request by then, so only the parts that end before it stand.
    @Test
    void aPartEndingAtTheCutIsNotApplied() throws Exception {
        CostModel exact =
                new CostModel(
                        Map.of(),
                        Duration.ZERO,
                        Long.MAX_VALUE / 2,
                        0,
                        Map.of("closeIssue", Duration.ofSeconds(2)),
                        TEN);
        try (var github = FakeGitHub.start(board, exact)) {
            assertThat(closeInOne(github, 5).statusCode())
                    .as("the fifth close ends at 10 s, the cut")
                    .isEqualTo(502);
            assertThat(offBoard.subList(0, 5))
                    .extracting(issue -> issue.open)
                    .containsExactly(false, false, false, false, true);
        }
    }

    // Prevents a 502 that applied parts from leaving the project's updatedAt, by which a caller
    // finds that the board moved, or one that applied none from moving it.
    @Test
    void aBadGatewayMovesTheProjectsTimeOnlyWithThePartsApplied() throws Exception {
        Edits.advance(board, Duration.ofMinutes(1));
        try (var github = FakeGitHub.start(board, addsTaking(Duration.ofSeconds(11)))) {
            addAnswered502(github, 0);
            assertThat(onTheBoard(offBoard.get(0))).as("the first part passes the cut").isFalse();
            assertThat(board.projectUpdatedAt).as("nothing applied").isEqualTo(T0);

            github.faults().next(1, "GraphQL", Fault.BAD_GATEWAY);
            addAnswered502(github, 0);
            assertThat(onTheBoard(offBoard.get(0))).as("a planned 502's first part").isTrue();
            assertThat(board.projectUpdatedAt).isEqualTo(T0.plusSeconds(60));
        }

        Edits.advance(board, Duration.ofMinutes(1));
        try (var github = FakeGitHub.start(board, addsTaking(Duration.ofMillis(2500)))) {
            addAnswered502(github, 5);
            assertThat(onTheBoard(offBoard.get(5))).as("the part before the cut").isTrue();
            assertThat(onTheBoard(offBoard.get(9))).as("the part after the cut").isFalse();
            assertThat(board.projectUpdatedAt).isEqualTo(T0.plusSeconds(120));
        }
    }

    private static CostModel addsTaking(Duration part) {
        return new CostModel(
                Map.of(),
                Duration.ZERO,
                Long.MAX_VALUE / 2,
                0,
                Map.of("addProjectV2ItemById", part),
                TEN);
    }

    /** Adds five issues off the board, from the index given, in one write answered 502. */
    private void addAnswered502(FakeGitHub github, int from) {
        github.clearServed();
        List<ItemChange> changes = new ArrayList<>();
        for (int index = from; index < from + 5; index++)
            changes.add(new ItemChange.AddToBoard(offBoard.get(index).id));
        client(github).changeIssues(TOKEN, board.projectId(), changes);
        assertThat(github.served())
                .singleElement()
                .satisfies(served -> assertThat(served.status()).isEqualTo(502));
    }

    // Prevents a test's zero or plain cost model from charging parts or cutting a write.
    @Test
    void aZeroCostModelChargesNothingAndCutsNothing() throws Exception {
        CostModel zero = new CostModel(Map.of(), Duration.ZERO, Long.MAX_VALUE / 2, 0);
        try (var github = FakeGitHub.start(board, zero)) {
            Batch<String> added = client(github).changeIssues(TOKEN, board.projectId(), addFive());

            assertThat(added.complete()).isTrue();
            assertThat(closeInOne(github, 25).statusCode()).isEqualTo(200);
            assertThat(offBoard).extracting(issue -> issue.open).containsOnly(false);
            assertThat(github.charged()).isEqualTo(Duration.ZERO);
        }
    }
}
