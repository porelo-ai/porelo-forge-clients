package org.fuin.porelo.forge.github.fake;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.forge.github.Batch;
import org.fuin.porelo.forge.github.GitHubGraphQl;
import org.fuin.porelo.forge.github.GitHubGraphQl.FieldValue;
import org.fuin.porelo.forge.github.GitHubGraphQl.ItemChange;
import org.fuin.porelo.forge.github.GitHubGraphQl.ProjectItem;
import org.fuin.porelo.forge.github.GitHubGraphQl.StateReason;
import org.fuin.porelo.forge.github.Strictness;
import org.fuin.porelo.forge.http.Http;
import org.fuin.porelo.forge.http.HttpObserver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** changeIssuesReadBack through the real client: each saved part answers its item. */
class ReadBackTest {
    private static final String TOKEN = "synthetic-access-token";
    private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");
    private static final Instant T1 = Instant.parse("2026-01-01T01:00:00Z");

    private Board board;
    private Board.Label bug;
    private Board.Field status;
    private Board.Field note;
    private final List<Board.Issue> issues = new ArrayList<>();
    private final List<Board.Item> items = new ArrayList<>();
    private FakeGitHub github;
    private GitHubGraphQl graphQl;

    // A board of one repository, four issues of which the first three are on the board, a
    // single-select and a text field, and a label; built by hand, not generated.
    @BeforeEach
    void start() throws Exception {
        board = new Board("fake-org", 1, Clock.fixed(T0, ZoneOffset.UTC));
        long repoId = board.next();
        Board.Repo repo = new Board.Repo(Board.nodeId("R", repoId), repoId, "fake-org", "alpha");
        board.repos.put(repo.fullName(), repo);
        long labelId = board.next();
        bug = new Board.Label(Board.nodeId("LA", labelId), labelId, "bug", "d73a4a", "Broken");
        repo.labels.put(bug.name, bug);
        status = field("Status", "SINGLE_SELECT");
        status.options.add(new Board.Option("0000aaaa", "Todo", "GRAY", ""));
        status.options.add(new Board.Option("0000bbbb", "Done", "GREEN", "Finished"));
        note = field("Note", "TEXT");
        for (int index = 0; index < 4; index++) {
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
            issues.add(issue);
            if (index < 3) {
                long itemId = board.next();
                Board.Item item =
                        new Board.Item(Board.nodeId("PVTI", itemId), itemId, issue.id, T0);
                board.items.add(item);
                items.add(item);
            }
        }
        github = FakeGitHub.start(board, CostModel.measured());
        graphQl =
                new GitHubGraphQl(
                        github.base(),
                        new Http(
                                HttpClient.newBuilder()
                                        .followRedirects(HttpClient.Redirect.NEVER)
                                        .build(),
                                HttpObserver.NONE),
                        Strictness.STRICT);
    }

    @AfterEach
    void stop() {
        github.close();
    }

    private Board.Field field(String name, String type) {
        long id = board.next();
        Board.Field field = new Board.Field(Board.nodeId("PVTF", id), id, name, type);
        board.fields.add(field);
        return field;
    }

    /** Each item as a following read of the board's items shows it. */
    private Map<String, ProjectItem> itemsRead() {
        Map<String, ProjectItem> read = new java.util.HashMap<>();
        for (ProjectItem item : graphQl.projectItems(TOKEN, "fake-org", 1, null).items())
            read.put(item.id(), item);
        return read;
    }

    // Prevents a part's read-back from answering the item before its write, another item, or less
    // than the board's own read of it: a value, a close, labels and a sub-issue added read back as
    // the page of items then shows them.
    @Test
    void eachSavedPartReadsBackItsItemAsTheBoardShowsIt() {
        board.clock(Clock.fixed(T1, ZoneOffset.UTC));

        GitHubGraphQl.Written written =
                graphQl.changeIssuesReadBack(
                        TOKEN,
                        board.projectId(),
                        List.of(
                                new ItemChange.Value(
                                        FieldValue.option(items.get(0).id, status.id, "0000bbbb")),
                                new ItemChange.Close(issues.get(1).id, StateReason.NOT_PLANNED),
                                new ItemChange.Labels(issues.get(2).id, List.of(bug.id)),
                                new ItemChange.AddSub(issues.get(3).id, issues.get(2).id, false)));

        var outcomes = written.batch().outcomes();
        assertThat(outcomes).extracting(Batch.Outcome::kind).containsOnly(Batch.Kind.SAVED);
        Map<String, ProjectItem> read = itemsRead();
        assertThat(outcomes.get(0).value())
                .as("the value's item")
                .isEqualTo(read.get(items.get(0).id));
        assertThat(outcomes.get(0).value().values())
                .extracting(GitHubGraphQl.ItemValue::name)
                .containsExactly("Done");
        assertThat(outcomes.get(1).value())
                .as("the closed issue's item")
                .isEqualTo(read.get(items.get(1).id));
        assertThat(outcomes.get(1).value().issue().state()).isEqualTo("CLOSED");
        assertThat(outcomes.get(1).value().issue().stateReason()).isEqualTo("NOT_PLANNED");
        assertThat(outcomes.get(2).value().issue().labels())
                .as("the labels as they stood after their own part")
                .containsExactly("bug");
        assertThat(outcomes.get(2).value().issue().parent())
                .as("before the sub-issue was added, as GitHub answers part by part")
                .isNull();
        assertThat(outcomes.get(3).value())
                .as("the sub-issue's item, its parent named")
                .isEqualTo(read.get(items.get(2).id));
        assertThat(outcomes.get(3).value().issue().parent().id()).isEqualTo(issues.get(3).id);
    }

    // Prevents the project's time from being missed or taken from before the write, so the
    // caller's copy reads as older than the board.
    @Test
    void theProjectsTimeIsTheBoardsAfterTheWrite() {
        board.clock(Clock.fixed(T1, ZoneOffset.UTC));

        GitHubGraphQl.Written written =
                graphQl.changeIssuesReadBack(
                        TOKEN,
                        board.projectId(),
                        List.of(
                                new ItemChange.Value(
                                        FieldValue.text(items.get(1).id, note.id, "echo marker"))));

        assertThat(written.projectUpdatedAt()).isEqualTo(board.projectUpdatedAt).isEqualTo(T1);
        assertThat(graphQl.projectFields(TOKEN, "fake-org", 1, null).updatedAt())
                .as("as the project's own read shows it")
                .isEqualTo(written.projectUpdatedAt());
    }

    // Prevents an issue off the board from reading as refused or unknown, or as another issue's
    // item, and a comment from reading as anything but saved.
    @Test
    void anIssueOffTheBoardReadsSavedWithoutAnItem() {
        GitHubGraphQl.Written written =
                graphQl.changeIssuesReadBack(
                        TOKEN,
                        board.projectId(),
                        List.of(
                                new ItemChange.Close(issues.get(3).id, StateReason.COMPLETED),
                                new ItemChange.Comment(issues.get(0).id, "echo marker")));

        assertThat(written.batch().outcomes())
                .allSatisfy(
                        outcome -> {
                            assertThat(outcome.kind()).isEqualTo(Batch.Kind.SAVED);
                            assertThat(outcome.value()).isNull();
                        });
        assertThat(issues.get(3).open).isFalse();
        assertThat(written.projectUpdatedAt()).as("no saved part answered the project").isNull();
    }

    // Prevents a 502 from reading as saved with a guessed item: GitHub may have applied the parts,
    // and nothing was read back.
    @Test
    void aBadGatewayReadsUnknownWithoutAnItem() {
        github.faults().next(1, "GraphQL mutation ChangeItems", Fault.BAD_GATEWAY);

        GitHubGraphQl.Written written =
                graphQl.changeIssuesReadBack(
                        TOKEN,
                        board.projectId(),
                        List.of(
                                new ItemChange.Value(
                                        FieldValue.text(items.get(0).id, note.id, "echo marker")),
                                new ItemChange.Close(issues.get(1).id, StateReason.COMPLETED)));

        assertThat(written.batch().outcomes())
                .allSatisfy(
                        outcome -> {
                            assertThat(outcome.kind()).isEqualTo(Batch.Kind.UNKNOWN);
                            assertThat(outcome.value()).isNull();
                        });
        assertThat(written.projectUpdatedAt()).isNull();
    }

    // Prevents requests sent side by side from mixing up whose item each outcome holds.
    @Test
    void sideBySideKeepsTheOutcomesInOrder() throws Exception {
        Board generated =
                BoardGenerator.generate(
                        "fake-org",
                        1,
                        BoardShape.small(),
                        3,
                        Clock.fixed(Instant.parse("2026-06-01T00:00:00Z"), ZoneOffset.UTC),
                        List.of(
                                FieldSpec.singleSelect("Status", "Todo", "Done"),
                                FieldSpec.number("Rank")));
        String rank =
                generated.fields.stream()
                        .filter(field -> field.name.equals("Rank"))
                        .findFirst()
                        .orElseThrow()
                        .id;
        List<ItemChange> changes = new ArrayList<>();
        for (int index = 0; index < 20; index++)
            changes.add(
                    new ItemChange.Value(
                            FieldValue.number(generated.items.get(index).id, rank, index)));
        try (var other =
                FakeGitHub.start(
                        generated,
                        new CostModel(
                                Map.of(),
                                java.time.Duration.ofMillis(200),
                                Long.MAX_VALUE / 2,
                                0.05))) {
            GitHubGraphQl.Written written =
                    new GitHubGraphQl(
                                    other.base(),
                                    new Http(HttpClient.newHttpClient(), HttpObserver.NONE),
                                    Strictness.STRICT)
                            .withRequestsSideBySide(4)
                            .changeIssuesReadBack(TOKEN, generated.projectId(), changes);

            assertThat(written.batch().complete()).isTrue();
            assertThat(other.served()).as("5 values a request with their read-backs").hasSize(4);
            assertThat(written.batch().outcomes())
                    .extracting(outcome -> outcome.value().id())
                    .containsExactlyElementsOf(
                            generated.items.subList(0, 20).stream().map(item -> item.id).toList());
            for (int index = 0; index < 20; index++) {
                double rankSet = index;
                assertThat(written.batch().outcomes().get(index).value().values())
                        .as("each item's own value")
                        .anySatisfy(value -> assertThat(value.number()).isEqualTo(rankSet));
            }
        }
    }
}
