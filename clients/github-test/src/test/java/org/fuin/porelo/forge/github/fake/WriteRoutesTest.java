package org.fuin.porelo.forge.github.fake;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.fuin.porelo.forge.github.Batch;
import org.fuin.porelo.forge.github.GitHubClient;
import org.fuin.porelo.forge.github.GitHubException;
import org.fuin.porelo.forge.github.GitHubGraphQl;
import org.fuin.porelo.forge.github.GitHubGraphQl.FieldValue;
import org.fuin.porelo.forge.github.GitHubGraphQl.IssueClose;
import org.fuin.porelo.forge.github.GitHubGraphQl.ItemChange;
import org.fuin.porelo.forge.github.GitHubGraphQl.NewComment;
import org.fuin.porelo.forge.github.GitHubGraphQl.NewIssue;
import org.fuin.porelo.forge.github.GitHubGraphQl.NewOption;
import org.fuin.porelo.forge.github.GitHubGraphQl.StateReason;
import org.fuin.porelo.forge.github.Strictness;
import org.fuin.porelo.forge.github.model.IssuesCreateLabelRequest;
import org.fuin.porelo.forge.github.model.IssuesCreateRequest;
import org.fuin.porelo.forge.github.model.IssuesUpdateCommentRequest;
import org.fuin.porelo.forge.github.model.IssuesUpdateLabelRequest;
import org.fuin.porelo.forge.github.model.IssuesUpdateRequest;
import org.fuin.porelo.forge.github.model.IssuesUpdateRequestAssigneesInnerOneOf;
import org.fuin.porelo.forge.http.Http;
import org.fuin.porelo.forge.http.HttpObserver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The fake's writes, through the real client: what each changes, refuses and moves in time. */
class WriteRoutesTest {
    private static final String TOKEN = "synthetic-access-token";
    private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");
    private static final Instant T1 = Instant.parse("2026-01-01T01:00:00Z");
    private static final Instant T2 = Instant.parse("2026-01-01T02:00:00Z");
    private static final ObjectMapper JSON = new ObjectMapper();

    private Board board;
    private Board.Repo repo;
    private Board.Label bug;
    private Board.Field status;
    private Board.Field note;
    private Board.Field size;
    private final List<Board.Issue> issues = new ArrayList<>();
    private final List<Board.Item> items = new ArrayList<>();
    private FakeGitHub github;
    private GitHubGraphQl graphQl;
    private GitHubClient rest;

    // A board of one repository, four issues of which the first three are on the board, a
    // single-select, a text and a number field, and a label; built by hand, not generated.
    @BeforeEach
    void start() throws Exception {
        board = new Board("fake-org", 1, Clock.fixed(T0, ZoneOffset.UTC));
        long repoId = board.next();
        repo = new Board.Repo(Board.nodeId("R", repoId), repoId, "fake-org", "alpha");
        board.repos.put(repo.fullName(), repo);
        long labelId = board.next();
        bug = new Board.Label(Board.nodeId("LA", labelId), labelId, "bug", "d73a4a", "Broken");
        repo.labels.put(bug.name, bug);
        status = field("Status", "SINGLE_SELECT");
        status.options.add(new Board.Option("0000aaaa", "Todo", "GRAY", ""));
        status.options.add(new Board.Option("0000bbbb", "Done", "GREEN", "Finished"));
        note = field("Note", "TEXT");
        size = field("Size", "NUMBER");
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
        HttpClient http =
                HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        graphQl =
                new GitHubGraphQl(
                        github.base(), new Http(http, HttpObserver.NONE), Strictness.STRICT);
        rest =
                new GitHubClient(
                        github.base(), new Http(http, HttpObserver.NONE), Strictness.STRICT);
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

    private void at(Instant instant) {
        board.clock(Clock.fixed(instant, ZoneOffset.UTC));
    }

    private Board.Issue issue(int index) {
        return issues.get(index);
    }

    private Board.Item item(int index) {
        return items.get(index);
    }

    private String projectId() {
        return board.projectId();
    }

    // GraphQL: every kind

    // Prevents a field value, set or cleared, from landing on another field or item, or in the
    // wrong kind.
    @Test
    void fieldValuesAreSetAndCleared() {
        item(1).values.put(note.id, new Board.Value(null, "old", null, T0));

        Batch<String> batch =
                graphQl.setFieldValues(
                        TOKEN,
                        projectId(),
                        List.of(
                                FieldValue.option(item(0).id, status.id, "0000bbbb"),
                                FieldValue.text(item(0).id, note.id, "echo marker"),
                                FieldValue.number(item(2).id, size.id, 3),
                                FieldValue.clear(item(1).id, note.id)));

        assertThat(batch.outcomes())
                .extracting(Batch.Outcome::value)
                .containsExactly(item(0).id, item(0).id, item(2).id, item(1).id);
        assertThat(item(0).values.get(status.id).optionId()).isEqualTo("0000bbbb");
        assertThat(item(0).values.get(note.id).text()).isEqualTo("echo marker");
        assertThat(item(2).values.get(size.id).number()).isEqualTo(3.0);
        assertThat(item(1).values).as("the cleared value is gone").doesNotContainKey(note.id);
        assertThat(github.served())
                .extracting(Served::kind)
                .containsExactly("GraphQL mutation SetFieldValues");
    }

    // Prevents an issue's own changes from being dropped or written to another issue.
    @Test
    void anIssuesOwnChangesAreWritten() {
        issue(1).labels.add(bug.id);
        Batch<String> batch =
                graphQl.changeItems(
                        TOKEN,
                        projectId(),
                        List.of(
                                new ItemChange.Text(issue(0).id, "Renamed", "New body"),
                                new ItemChange.Labels(issue(0).id, List.of(bug.id)),
                                new ItemChange.Labels(issue(1).id, List.of()),
                                new ItemChange.Assignees(issue(2).id, List.of("octo-cat", "other")),
                                new ItemChange.IssueType(
                                        issue(0).id, BoardWrites.issueTypeId("Bug")),
                                new ItemChange.Close(issue(3).id, StateReason.NOT_PLANNED)));

        assertThat(batch.complete()).isTrue();
        assertThat(batch.outcomes())
                .extracting(Batch.Outcome::value)
                .containsExactly(
                        issue(0).id,
                        issue(0).id,
                        issue(1).id,
                        issue(2).id,
                        issue(0).id,
                        issue(3).id);
        assertThat(issue(0).title).isEqualTo("Renamed");
        assertThat(issue(0).body).isEqualTo("New body");
        assertThat(issue(0).labels).containsExactly(bug.id);
        assertThat(issue(1).labels).as("an empty list clears the labels").isEmpty();
        assertThat(issue(2).assignees).containsExactly("octo-cat", "other");
        assertThat(issue(0).issueType).isEqualTo("Bug");
        assertThat(issue(3).open).isFalse();
        assertThat(issue(3).stateReason).isEqualTo("NOT_PLANNED");
        assertThat(issue(3).closedAt).isEqualTo(T0);

        Batch<String> cleared =
                graphQl.changeItems(
                        TOKEN,
                        projectId(),
                        List.of(
                                new ItemChange.IssueType(issue(0).id, null),
                                new ItemChange.Reopen(issue(3).id)));
        assertThat(cleared.complete()).isTrue();
        assertThat(issue(0).issueType).as("a null type clears it").isNull();
        assertThat(issue(3).open).isTrue();
        assertThat(issue(3).closedAt).as("closedAt keeps the last close").isEqualTo(T0);
    }

    // Prevents links from being made the wrong way round, kept after their removal, or a
    // sub-issue's place from being lost.
    @Test
    void linksAreMadeRemovedAndOrdered() {
        Board.Issue parent = issue(0);
        Batch<String> made =
                graphQl.changeItems(
                        TOKEN,
                        projectId(),
                        List.of(
                                new ItemChange.AddSub(parent.id, issue(1).id, false),
                                new ItemChange.AddSub(parent.id, issue(2).id, false),
                                new ItemChange.AddSub(parent.id, issue(3).id, false),
                                new ItemChange.SubOrder(parent.id, issue(3).id, null, issue(1).id),
                                new ItemChange.AddBlocker(issue(1).id, issue(2).id)));

        assertThat(made.outcomes())
                .extracting(Batch.Outcome::value)
                .containsExactly(parent.id, parent.id, parent.id, parent.id, issue(1).id);
        assertThat(parent.subIssues)
                .as("the last sub-issue moved before the first")
                .containsExactly(issue(3).id, issue(1).id, issue(2).id);
        assertThat(issue(3).parentId).isEqualTo(parent.id);
        assertThat(issue(1).blockedBy).containsExactly(issue(2).id);
        assertThat(issue(2).blockedBy).as("the blocker is not blocked").isEmpty();

        Batch<String> removed =
                graphQl.changeItems(
                        TOKEN,
                        projectId(),
                        List.of(
                                new ItemChange.RemoveSub(parent.id, issue(1).id),
                                new ItemChange.RemoveBlocker(issue(1).id, issue(2).id),
                                new ItemChange.RemoveBlocker(issue(0).id, issue(3).id)));

        assertThat(removed.complete()).as("removing a link not there is saved").isTrue();
        assertThat(parent.subIssues).containsExactly(issue(3).id, issue(2).id);
        assertThat(issue(1).parentId).isNull();
        assertThat(issue(1).blockedBy).isEmpty();
    }

    // Prevents a sub-issue under another parent from moving without replaceParent, or staying
    // under its old parent with it.
    @Test
    void aSubIssueMovesOnlyWithReplaceParent() {
        Batch<String> first =
                graphQl.changeItems(
                        TOKEN,
                        projectId(),
                        List.of(new ItemChange.AddSub(issue(0).id, issue(2).id, false)));
        assertThat(first.complete()).isTrue();

        Batch<String> refused =
                graphQl.changeItems(
                        TOKEN,
                        projectId(),
                        List.of(new ItemChange.AddSub(issue(1).id, issue(2).id, false)));
        assertThat(refused.outcomes().getFirst().error())
                .as("GitHub's words, as recorded in changeItemsSubs")
                .isEqualTo(
                        "Failed to add sub-issue #3 to parent #2. Sub issue may only have one parent");
        assertThat(issue(2).parentId).isEqualTo(issue(0).id);

        Batch<String> moved =
                graphQl.changeItems(
                        TOKEN,
                        projectId(),
                        List.of(new ItemChange.AddSub(issue(1).id, issue(2).id, true)));
        assertThat(moved.complete()).isTrue();
        assertThat(issue(2).parentId).isEqualTo(issue(1).id);
        assertThat(issue(0).subIssues).isEmpty();
        assertThat(issue(1).subIssues).containsExactly(issue(2).id);
    }

    // Prevents items added, placed, commented on or deleted from changing the wrong item, and an
    // issue already on the board from getting a second item.
    @Test
    void theBoardsItemsAreAddedPlacedAndDeleted() {
        Batch<String> batch =
                graphQl.changeItems(
                        TOKEN,
                        projectId(),
                        List.of(
                                new ItemChange.AddToBoard(issue(3).id),
                                new ItemChange.AddToBoard(issue(0).id),
                                new ItemChange.Position(item(2).id, null),
                                new ItemChange.Position(item(0).id, item(1).id),
                                new ItemChange.Comment(issue(1).id, "echo marker")));

        assertThat(batch.complete()).isTrue();
        String added = batch.outcomes().get(0).value();
        assertThat(batch.outcomes().get(1).value())
                .as("an issue already on the board answers its item")
                .isEqualTo(item(0).id);
        assertThat(board.items)
                .extracting(item -> item.id)
                .containsExactly(item(2).id, item(1).id, item(0).id, added);
        assertThat(board.itemOf(issue(3).id)).isNotNull();
        assertThat(issue(1).comments)
                .singleElement()
                .satisfies(
                        comment -> {
                            assertThat(comment.id()).isEqualTo(batch.outcomes().get(4).value());
                            assertThat(comment.body()).isEqualTo("echo marker");
                        });

        Batch<String> deleted =
                graphQl.deleteProjectItems(TOKEN, projectId(), List.of(item(1).id, "PVTI_unknown"));
        assertThat(deleted.outcomes())
                .extracting(Batch.Outcome::kind)
                .containsExactly(Batch.Kind.SAVED, Batch.Kind.REFUSED);
        assertThat(deleted.outcomes().get(1).error())
                .isEqualTo("Could not resolve to a node with the global id of 'PVTI_unknown'.");
        assertThat(board.items).extracting(item -> item.id).doesNotContain(item(1).id);
        assertThat(board.issues).as("the issue stays in its repository").containsKey(issue(1).id);
    }

    // Prevents the batch calls of their own from answering parts the client cannot read, or
    // writing elsewhere than asked.
    @Test
    void theBatchCallsWriteTheirParts() {
        Batch<String> added = graphQl.addProjectItems(TOKEN, projectId(), List.of(issue(3).id));
        assertThat(board.itemOf(issue(3).id))
                .extracting(item -> item.id)
                .isEqualTo(added.outcomes().getFirst().value());

        Batch<String> closed =
                graphQl.closeIssues(
                        TOKEN,
                        List.of(
                                new IssueClose(issue(0).id, StateReason.COMPLETED),
                                new IssueClose(issue(1).id, StateReason.NOT_PLANNED)));
        assertThat(closed.complete()).isTrue();
        assertThat(issue(0).stateReason).isEqualTo("COMPLETED");
        assertThat(issue(1).stateReason).isEqualTo("NOT_PLANNED");

        Batch<String> reopened = graphQl.reopenIssues(TOKEN, List.of(issue(0).id, issue(2).id));
        assertThat(reopened.complete()).as("reopening an open issue is saved").isTrue();
        assertThat(issue(0).open).isTrue();

        Batch<String> comments =
                graphQl.addComments(
                        TOKEN,
                        List.of(
                                new NewComment(issue(2).id, "echo marker one"),
                                new NewComment(issue(2).id, "echo marker two")));
        assertThat(issue(2).comments)
                .extracting(Board.Comment::id)
                .containsExactly(
                        comments.outcomes().get(0).value(), comments.outcomes().get(1).value());

        var created =
                graphQl.createIssues(
                        TOKEN,
                        List.of(
                                new NewIssue(repo.id, "Made", "echo marker", null, List.of(bug.id)),
                                new NewIssue(repo.id, "Child", null, issue(0).id, List.of())));
        assertThat(created.complete()).isTrue();
        var made = created.outcomes().get(0).value();
        var child = created.outcomes().get(1).value();
        assertThat(made.number()).as("the repository's next number").isEqualTo(5);
        assertThat(child.number()).isEqualTo(6);
        assertThat(board.issues.get(made.id()).labels).containsExactly(bug.id);
        assertThat(board.issues.get(child.id()).parentId).isEqualTo(issue(0).id);
        assertThat(issue(0).subIssues).containsExactly(child.id());
    }

    // Prevents a client tested against the fake from keeping a value GitHub empties, or from
    // seeing the project's time move where GitHub's stays: setting a field's options anew gives
    // every option a new id, empties every item's value of that field, and moves no time.
    @Test
    void fieldOptionsAreReplacedAndEveryValueOfTheFieldIsEmptied() {
        item(0).values.put(status.id, new Board.Value("0000bbbb", null, null, T0));
        item(1).values.put(status.id, new Board.Value("0000aaaa", null, null, T0));
        Instant project = board.projectUpdatedAt;
        at(T1);

        var options =
                graphQl.setFieldOptions(
                        TOKEN,
                        status.id,
                        List.of(
                                new NewOption("Done", "GREEN", "Finished"),
                                new NewOption("Doing", "BLUE", "")));

        assertThat(options.options()).extracting(o -> o.name()).containsExactly("Done", "Doing");
        assertThat(options.options())
                .extracting(o -> o.id())
                .doesNotContain("0000aaaa", "0000bbbb");
        assertThat(status.options)
                .extracting(Board.Option::id)
                .containsExactlyElementsOf(options.options().stream().map(o -> o.id()).toList());
        assertThat(item(0).values)
                .as("a value loses its option even where the name stays")
                .doesNotContainKey(status.id);
        assertThat(item(1).values)
                .as("an option gone takes its values")
                .doesNotContainKey(status.id);
        assertThat(board.projectUpdatedAt)
                .as("no change of a field's definition moves the project's time")
                .isEqualTo(project);
    }

    // Prevents a client from reading an option id in GitHub's refusal of a stale option, which
    // names none.
    @Test
    void aValueWithAnOptionOfNoLongerTheFieldIsRefusedInGitHubsWords() {
        Batch<String> batch =
                graphQl.changeItems(
                        TOKEN,
                        projectId(),
                        List.of(
                                new ItemChange.Value(
                                        FieldValue.option(item(0).id, status.id, "0000ffff"))));

        assertThat(batch.outcomes())
                .extracting(Batch.Outcome::kind)
                .containsExactly(Batch.Kind.REFUSED);
        assertThat(batch.outcomes())
                .extracting(Batch.Outcome::error)
                .as("GitHub's words, which name no id")
                .containsExactly("The single select option Id does not belong to the field");
    }

    // Refusals, order and time

    // Prevents a refused part from stopping or undoing the parts beside it, or from reading in
    // other words than GitHub's.
    @Test
    void aRefusedPartLeavesTheOthersSaved() {
        Batch<String> batch =
                graphQl.changeItems(
                        TOKEN,
                        projectId(),
                        List.of(
                                new ItemChange.Text(issue(0).id, "Kept", null),
                                new ItemChange.Labels(issue(1).id, List.of("LA_unknown")),
                                new ItemChange.Assignees(issue(2).id, List.of("not a login")),
                                new ItemChange.AddBlocker(issue(3).id, issue(3).id),
                                new ItemChange.Position("PVTI_unknown", null),
                                new ItemChange.SubOrder(
                                        issue(0).id, issue(1).id, "I_unknown", null),
                                new ItemChange.Value(
                                        FieldValue.text(item(1).id, note.id, "Kept too"))));

        assertThat(batch.outcomes())
                .extracting(Batch.Outcome::kind)
                .containsExactly(
                        Batch.Kind.SAVED,
                        Batch.Kind.REFUSED,
                        Batch.Kind.REFUSED,
                        Batch.Kind.REFUSED,
                        Batch.Kind.REFUSED,
                        Batch.Kind.REFUSED,
                        Batch.Kind.SAVED);
        assertThat(batch.outcomes())
                .extracting(Batch.Outcome::error)
                .as(
                        "GitHub's words, as recorded in changeItemsKindsRefused and changeItemsBlockers")
                .containsExactly(
                        null,
                        "Could not resolve to a node with the global id of 'LA_unknown'",
                        "Could not resolve to a user or bot with the login 'not a login'.",
                        "An error occurred while adding the blocking issue to the issue. Validation"
                                + " failed: Target issue cannot be the same as the source issue",
                        "Could not resolve to a node with the global id of 'PVTI_unknown'.",
                        "Provided positional argument is not a sub-issue of the provided parent.",
                        null);
        assertThat(issue(0).title).isEqualTo("Kept");
        assertThat(item(1).values.get(note.id).text()).isEqualTo("Kept too");
        assertThat(issue(2).assignees).isEmpty();
        assertThat(issue(3).blockedBy).isEmpty();
        assertThat(board.items).containsExactlyElementsOf(items);
    }

    // Prevents a blocker or sub-issue already in place from being made twice, and a caller from
    // being tested against words GitHub does not use.
    @Test
    void aLinkAlreadyInPlaceIsRefused() {
        graphQl.changeItems(
                TOKEN,
                projectId(),
                List.of(
                        new ItemChange.AddSub(issue(0).id, issue(1).id, false),
                        new ItemChange.AddBlocker(issue(2).id, issue(3).id)));

        Batch<String> held =
                graphQl.changeItems(
                        TOKEN,
                        projectId(),
                        List.of(new ItemChange.AddSub(issue(0).id, issue(1).id, false)));
        Batch<String> again =
                graphQl.changeItems(
                        TOKEN,
                        projectId(),
                        List.of(
                                new ItemChange.AddSub(issue(0).id, issue(1).id, true),
                                new ItemChange.AddBlocker(issue(2).id, issue(3).id)));

        assertThat(Stream.concat(held.outcomes().stream(), again.outcomes().stream()))
                .extracting(Batch.Outcome::kind)
                .containsOnly(Batch.Kind.REFUSED);
        assertThat(Stream.concat(held.outcomes().stream(), again.outcomes().stream()))
                .extracting(Batch.Outcome::error)
                .as("GitHub's words, as measured")
                .containsExactly(
                        "Failed to add sub-issue #2 to parent #1. Issue may not contain duplicate"
                                + " sub-issues and Sub issue may only have one parent",
                        "Failed to add sub-issue #2 to parent #1. Issue may not contain duplicate"
                                + " sub-issues",
                        "An error occurred while adding the blocking issue to the issue. Validation"
                                + " failed: Target issue has already been taken");
        assertThat(issue(0).subIssues).containsExactly(issue(1).id);
        assertThat(issue(2).blockedBy).containsExactly(issue(3).id);
    }

    // Prevents parts from being applied out of the order sent: each part here holds only when
    // the one before it stood.
    @Test
    void thePartsAreAppliedInOrder() {
        Batch<String> batch =
                graphQl.changeItems(
                        TOKEN,
                        projectId(),
                        List.of(
                                new ItemChange.AddSub(issue(0).id, issue(1).id, false),
                                new ItemChange.AddSub(issue(0).id, issue(2).id, false),
                                new ItemChange.SubOrder(
                                        issue(0).id, issue(2).id, null, issue(1).id),
                                new ItemChange.Position(item(2).id, null),
                                new ItemChange.Position(item(1).id, null)));

        assertThat(batch.complete()).isTrue();
        assertThat(issue(0).subIssues).containsExactly(issue(2).id, issue(1).id);
        assertThat(board.items).containsExactly(item(1), item(2), item(0));
    }

    // Prevents a write from moving updatedAt where GitHub does not, or leaving it where GitHub
    // moves it: an issue's own change moves the issue's, the item's and the project's; a value
    // the item's and the project's, never its issue's; a link none; an item's place the item's
    // and the project's, never its issue's.
    @Test
    void updatedAtMovesAsOnGitHub() {
        at(T1);
        graphQl.changeItems(
                TOKEN,
                projectId(),
                List.of(
                        new ItemChange.Text(issue(0).id, "Renamed", null),
                        new ItemChange.Value(FieldValue.text(item(1).id, note.id, "echo marker"))));
        assertThat(issue(0).updatedAt).isEqualTo(T1);
        assertThat(item(0).updatedAt).isEqualTo(T1);
        assertThat(issue(1).updatedAt).as("a value leaves its issue's").isEqualTo(T0);
        assertThat(item(1).updatedAt).isEqualTo(T1);
        assertThat(item(1).values.get(note.id).updatedAt()).isEqualTo(T1);
        assertThat(issue(2).updatedAt).as("an issue not written stays").isEqualTo(T0);
        assertThat(item(2).updatedAt).isEqualTo(T0);
        assertThat(board.projectUpdatedAt).isEqualTo(T1);

        at(T2);
        Batch<String> links =
                graphQl.changeItems(
                        TOKEN,
                        projectId(),
                        List.of(
                                new ItemChange.AddSub(issue(2).id, issue(1).id, false),
                                new ItemChange.AddBlocker(issue(2).id, issue(0).id),
                                new ItemChange.Position(item(2).id, null)));
        assertThat(links.complete()).isTrue();
        assertThat(List.of(issue(0).updatedAt, issue(1).updatedAt, issue(2).updatedAt))
                .as("a link moves no issue")
                .containsExactly(T1, T0, T0);
        assertThat(List.of(item(0).updatedAt, item(1).updatedAt, item(2).updatedAt))
                .as("a link moves no item, a place the one placed")
                .containsExactly(T1, T1, T2);
        assertThat(board.projectUpdatedAt).as("a place moves the project's").isEqualTo(T2);
        assertThat(board.items.getFirst()).isSameAs(item(2));

        graphQl.changeItems(
                TOKEN, projectId(), List.of(new ItemChange.RemoveSub(issue(2).id, issue(1).id)));
        assertThat(issue(2).updatedAt).as("removing a link moves none either").isEqualTo(T0);

        graphQl.closeIssues(TOKEN, List.of(new IssueClose(issue(2).id, StateReason.COMPLETED)));
        assertThat(issue(2).updatedAt).isEqualTo(T2);
        assertThat(item(2).updatedAt).isEqualTo(T2);
        assertThat(board.projectUpdatedAt).isEqualTo(T2);
    }

    // Faults

    // Prevents a 502 from reading as nothing applied, or the call from going on past it: GitHub
    // has applied the first part, the client reads the request as unknown and sends no more.
    @Test
    void aBadGatewayAppliesTheFirstPartOnly() {
        List<ItemChange> changes = new ArrayList<>();
        for (int index = 0; index < 3; index++) {
            changes.add(
                    new ItemChange.Value(FieldValue.option(item(index).id, status.id, "0000aaaa")));
            changes.add(
                    new ItemChange.Value(FieldValue.text(item(index).id, note.id, "echo marker")));
            changes.add(new ItemChange.Value(FieldValue.number(item(index).id, size.id, index)));
        }
        github.faults().next(1, "GraphQL mutation ChangeItems", Fault.BAD_GATEWAY);

        Batch<String> batch = graphQl.changeIssues(TOKEN, projectId(), changes);

        List<Batch.Kind> expected = new ArrayList<>();
        for (int index = 0; index < 8; index++) expected.add(Batch.Kind.UNKNOWN);
        expected.add(Batch.Kind.NOT_SENT);
        assertThat(batch.outcomes())
                .extracting(Batch.Outcome::kind)
                .containsExactlyElementsOf(expected);
        assertThat(item(0).values).as("the first part was applied").containsOnlyKeys(status.id);
        assertThat(item(1).values).isEmpty();
        assertThat(item(2).values).as("the part not sent").isEmpty();
        assertThat(github.served())
                .singleElement()
                .satisfies(
                        served -> {
                            assertThat(served.status()).isEqualTo(502);
                            assertThat(served.fault()).isEqualTo("BAD_GATEWAY");
                        });
    }

    // Prevents GraphQL's rate limit on a mutation from reading as anything else, or applying a
    // part.
    @Test
    void aGraphQlRateLimitReadsAsRateLimited() {
        github.faults().next(1, "GraphQL mutation", Fault.GRAPHQL_RATE_LIMIT);

        Batch<String> batch =
                graphQl.changeIssues(
                        TOKEN,
                        projectId(),
                        List.of(
                                new ItemChange.Text(issue(0).id, "Not kept", null),
                                new ItemChange.Reopen(issue(1).id)));

        assertThat(batch.outcomes())
                .extracting(Batch.Outcome::kind)
                .containsExactly(Batch.Kind.RATE_LIMITED, Batch.Kind.RATE_LIMITED);
        assertThat(batch.rateLimited()).isTrue();
        assertThat(issue(0).title).isEqualTo("Issue 0");

        github.faults().next(1, "GraphQL mutation", Fault.GRAPHQL_RATE_LIMIT);
        assertThatExceptionOfType(GitHubException.class)
                .isThrownBy(
                        () ->
                                graphQl.closeIssues(
                                        TOKEN,
                                        List.of(
                                                new IssueClose(
                                                        issue(0).id, StateReason.COMPLETED))))
                .satisfies(failure -> assertThat(failure.rateLimited()).isTrue());
        assertThat(issue(0).open).isTrue();
    }

    // Prevents a mutation the fake does not know from passing as answered.
    @Test
    void anUnknownMutationIsAGap() {
        assertThatExceptionOfType(GitHubException.class)
                .isThrownBy(() -> graphQl.resolveReviewThread(TOKEN, "PRRT_unknown"))
                .satisfies(failure -> assertThat(failure.status()).isEqualTo(501));
        assertThat(github.served()).extracting(Served::kind).containsExactly("unknown");
    }

    // REST

    // Prevents a REST issue write from answering a shape the client refuses, or changing another
    // issue than its path names.
    @Test
    void restWritesAnIssue() throws Exception {
        var created =
                rest.createIssue(
                        TOKEN,
                        "fake-org",
                        "alpha",
                        JSON.readValue(
                                "{\"title\":\"Made\",\"body\":\"echo marker\",\"labels\":[\"bug\",\"new one\"],"
                                        + "\"assignees\":[\"octo-cat\"],\"type\":\"Task\"}",
                                IssuesCreateRequest.class));
        assertThat(created.number()).isEqualTo(5);
        Board.Issue made = board.issues.get(created.nodeId());
        assertThat(made.title).isEqualTo("Made");
        assertThat(made.issueType).isEqualTo("Task");
        assertThat(made.assignees).containsExactly("octo-cat");
        assertThat(made.labels).hasSize(2).startsWith(bug.id);
        assertThat(BoardWrites.labelByName(repo, "new one"))
                .as("a label name the repository lacks is made")
                .isNotNull();

        at(T1);
        var closed =
                rest.updateIssue(
                        TOKEN,
                        "fake-org",
                        "alpha",
                        issue(0).number,
                        JSON.readValue(
                                "{\"title\":\"Closed\",\"state\":\"closed\",\"state_reason\":\"not_planned\"}",
                                IssuesUpdateRequest.class));
        assertThat(closed.state()).isEqualTo("closed");
        assertThat(issue(0).title).isEqualTo("Closed");
        assertThat(issue(0).open).isFalse();
        assertThat(issue(0).stateReason).isEqualTo("NOT_PLANNED");
        assertThat(issue(0).updatedAt).isEqualTo(T1);
        assertThat(item(0).updatedAt).isEqualTo(T1);
        assertThat(issue(1).open).isTrue();

        var comment =
                rest.createIssueComment(
                        TOKEN,
                        "fake-org",
                        "alpha",
                        issue(1).number,
                        new IssuesUpdateCommentRequest("echo marker"));
        assertThat(issue(1).comments)
                .extracting(Board.Comment::id)
                .containsExactly(comment.nodeId());

        assertThatExceptionOfType(GitHubException.class)
                .isThrownBy(
                        () ->
                                rest.updateIssue(
                                        TOKEN,
                                        "fake-org",
                                        "alpha",
                                        99,
                                        JSON.readValue(
                                                "{\"title\":\"x\"}", IssuesUpdateRequest.class)))
                .satisfies(failure -> assertThat(failure.status()).isEqualTo(404));
        assertThat(github.served())
                .extracting(Served::kind)
                .containsExactly(
                        "POST /repos/{owner}/{repo}/issues",
                        "PATCH /repos/{owner}/{repo}/issues/{number}",
                        "POST /repos/{owner}/{repo}/issues/{number}/comments",
                        "PATCH /repos/{owner}/{repo}/issues/{number}");
    }

    // Prevents a test that assigns somebody through the client's update, which sends objects, from
    // finding an assignee without a name.
    @Test
    void anAssigneeIsReadFromAnObjectAndFromAPlainLogin() throws Exception {
        rest.updateIssue(
                TOKEN,
                "fake-org",
                "alpha",
                issue(0).number,
                new IssuesUpdateRequest(
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        List.of(
                                new IssuesUpdateRequestAssigneesInnerOneOf(
                                        "octo-cat", null, null, null)),
                        null,
                        null));
        assertThat(issue(0).assignees).as("as the client sends it").containsExactly("octo-cat");

        // The client's types write no plain login here, which GitHub takes too.
        patch(0, "{\"assignees\":[\"other\",{\"login\":\"octo-cat\"}]}", 200);
        assertThat(issue(0).assignees).as("both forms").containsExactly("other", "octo-cat");

        patch(0, "{\"assignees\":[]}", 200);
        assertThat(issue(0).assignees).as("an empty list clears them").isEmpty();
    }

    // Prevents a refused update or create from changing the board in part.
    @Test
    void anAssigneeWithoutALoginIsRefusedAndChangesNothing() throws Exception {
        issue(0).assignees.add("octo-cat");
        int count = board.issues.size();

        for (String entry : List.of("{\"rationale\":\"x\"}", "{\"login\":\" \"}", "\"\"", "7"))
            patch(0, "{\"title\":\"New\",\"assignees\":[\"other\"," + entry + "]}", 422);
        assertThat(issue(0).title).as("nothing of the update applied").isEqualTo("Issue 0");
        assertThat(issue(0).assignees).containsExactly("octo-cat");

        var create =
                Raw.send(
                        github,
                        "POST",
                        "/repos/fake-org/alpha/issues",
                        "{\"title\":\"New\",\"assignees\":[{}]}");
        assertThat(create.statusCode()).isEqualTo(422);
        assertThat(board.issues).as("no issue made").hasSize(count);
    }

    private void patch(int index, String body, int status) throws Exception {
        var answer =
                Raw.send(
                        github,
                        "PATCH",
                        "/repos/fake-org/alpha/issues/" + issue(index).number,
                        body);
        assertThat(answer.statusCode()).as("%s", body).isEqualTo(status);
    }

    // Prevents a label named with a slash, a space or a dot from missing its path, or a deleted
    // label from staying on its issues.
    @Test
    void restWritesALabel() {
        var label =
                rest.createLabel(
                        TOKEN,
                        "fake-org",
                        "alpha",
                        new IssuesCreateLabelRequest("topic a/b.c", "0e8a16", "Topic"));
        assertThat(label.name()).isEqualTo("topic a/b.c");
        Board.Label made = BoardWrites.labelByName(repo, "topic a/b.c");
        assertThat(made).isNotNull();
        issue(0).labels.add(made.id);

        var renamed =
                rest.updateLabel(
                        TOKEN,
                        "fake-org",
                        "alpha",
                        "topic a/b.c",
                        new IssuesUpdateLabelRequest("topic renamed", "b60205", null, null));
        assertThat(renamed.name()).isEqualTo("topic renamed");
        assertThat(made.color).isEqualTo("b60205");
        assertThat(repo.labels.keySet())
                .as("its place stays")
                .containsExactly("bug", "topic renamed");

        rest.deleteLabel(TOKEN, "fake-org", "alpha", "topic renamed");
        assertThat(repo.labels.values()).containsExactly(bug);
        assertThat(issue(0).labels).isEmpty();
        assertThatExceptionOfType(GitHubException.class)
                .isThrownBy(() -> rest.deleteLabel(TOKEN, "fake-org", "alpha", "topic renamed"))
                .satisfies(failure -> assertThat(failure.status()).isEqualTo(404));
    }

    // Prevents REST links from being made by number in place of id, or moving updatedAt.
    @Test
    void restWritesLinks() {
        Board.Issue parent = issue(0);
        rest.addSubIssue(TOKEN, "fake-org", "alpha", parent.number, issue(1).databaseId, false);
        rest.addSubIssue(TOKEN, "fake-org", "alpha", parent.number, issue(2).databaseId, false);
        var reordered =
                rest.reprioritizeSubIssue(
                        TOKEN,
                        "fake-org",
                        "alpha",
                        parent.number,
                        issue(2).databaseId,
                        null,
                        issue(1).databaseId);
        assertThat(reordered.nodeId()).as("the parent is answered").isEqualTo(parent.id);
        assertThat(parent.subIssues).containsExactly(issue(2).id, issue(1).id);
        rest.removeSubIssue(TOKEN, "fake-org", "alpha", parent.number, issue(2).databaseId);
        assertThat(parent.subIssues).containsExactly(issue(1).id);

        var blocked =
                rest.addBlockedBy(TOKEN, "fake-org", "alpha", issue(3).number, issue(1).databaseId);
        assertThat(blocked.nodeId())
                .as("the path's issue is answered, as recorded")
                .isEqualTo(issue(3).id);
        assertThat(issue(3).blockedBy).containsExactly(issue(1).id);
        assertThatExceptionOfType(GitHubException.class)
                .isThrownBy(
                        () ->
                                rest.addBlockedBy(
                                        TOKEN,
                                        "fake-org",
                                        "alpha",
                                        issue(3).number,
                                        issue(1).databaseId))
                .satisfies(failure -> assertThat(failure.status()).isEqualTo(422));
        rest.removeBlockedBy(TOKEN, "fake-org", "alpha", issue(3).number, issue(1).databaseId);
        assertThat(issue(3).blockedBy).isEmpty();

        assertThat(board.issues.values()).extracting(issue -> issue.updatedAt).containsOnly(T0);
        assertThat(board.projectUpdatedAt).isEqualTo(T0);
    }

    // Input the client never sends

    private static String updateIssues(int parts, String selection) {
        StringBuilder header = new StringBuilder("mutation Raw(");
        StringBuilder body = new StringBuilder();
        for (int index = 0; index < parts; index++) {
            header.append(index == 0 ? "" : ", ").append("$v").append(index);
            header.append(": UpdateIssueInput!");
            body.append(" a").append(index).append(": updateIssue(input: $v").append(index);
            body.append(") { ").append(selection).append(" }");
        }
        return header.append(") {").append(body).append(" }").toString();
    }

    private com.fasterxml.jackson.databind.node.ObjectNode retitle(int index, String title) {
        var input = JSON.createObjectNode();
        input.put("id", issue(index).id);
        input.put("title", title);
        return input;
    }

    // Prevents a refused REST change from applying the part of itself checked before the
    // refusal: its title, or a label it named.
    @Test
    void aRefusedRestPatchChangesNothing() throws Exception {
        String path = "repos/fake-org/alpha/issues/" + issue(0).number;
        var refused =
                Raw.send(
                        github,
                        "PATCH",
                        path,
                        "{\"title\":\"X\",\"state\":\"closed\",\"state_reason\":\"bogus\","
                                + "\"labels\":[\"brand new\"]}");
        var reopenedClosed =
                Raw.send(
                        github,
                        "PATCH",
                        path,
                        "{\"title\":\"Y\",\"state\":\"closed\",\"state_reason\":\"reopened\"}");

        assertThat(refused.statusCode()).isEqualTo(422);
        assertThat(reopenedClosed.statusCode()).isEqualTo(422);
        assertThat(issue(0).title).as("the title of a refused change").isEqualTo("Issue 0");
        assertThat(issue(0).open).isTrue();
        assertThat(BoardWrites.labelByName(repo, "brand new"))
                .as("a label named by a refused change")
                .isNull();
        assertThat(issue(0).updatedAt).isEqualTo(T0);
    }

    // Prevents a part whose input is malformed from ending the request as a 500 with the parts
    // before it applied: GitHub checks every variable before it applies any part, as
    // changeItemsNotValid records for input it cannot take.
    @Test
    void aMalformedInputRefusesTheRequestBeforeAnyPart() throws Exception {
        var variables = JSON.createObjectNode();
        variables.set("v0", retitle(0, "Applied"));
        var noId = JSON.createObjectNode();
        noId.put("title", "No id");
        variables.set("v1", noId);

        var answer = Raw.graphQl(github, updateIssues(2, "issue { id }"), variables);

        assertThat(answer.has("data")).as(answer.toString()).isFalse();
        assertThat(answer.path("errors").path(0).path("message").asText())
                .contains("$v1")
                .contains("id");
        assertThat(issue(0).title).as("no part is applied").isEqualTo("Issue 0");
    }

    // Prevents a variable the document declares and the request lacks from being skipped as if
    // the part were not there: GitHub refuses the request for a non-null variable not given.
    @Test
    void aMissingVariableIsAGraphQlError() throws Exception {
        var variables = JSON.createObjectNode();
        variables.set("v0", retitle(0, "Applied"));

        var answer = Raw.graphQl(github, updateIssues(2, "issue { id }"), variables);

        assertThat(answer.has("data")).as(answer.toString()).isFalse();
        assertThat(answer.path("errors").path(0).path("message").asText()).contains("$v1");
        assertThat(issue(0).title).isEqualTo("Issue 0");
    }

    // Prevents a write's answer from naming a time to the fraction of a second, which GitHub
    // never sends and a reader comparing stamps would take for another time.
    @Test
    void aWriteAnswersItsTimeToTheSecond() throws Exception {
        at(T1.plusMillis(123));
        var variables = JSON.createObjectNode();
        variables.set("v0", retitle(0, "Renamed"));

        var answer = Raw.graphQl(github, updateIssues(1, "issue { updatedAt }"), variables);
        var rest =
                Raw.send(
                        github,
                        "PATCH",
                        "repos/fake-org/alpha/issues/" + issue(1).number,
                        "{\"title\":\"Renamed too\"}");

        assertThat(answer.path("data").path("a0").path("issue").path("updatedAt").asText())
                .isEqualTo("2026-01-01T01:00:00Z");
        assertThat(JSON.readTree(rest.body()).path("updated_at").asText())
                .isEqualTo("2026-01-01T01:00:00Z");
    }

    // Prevents a blank title from answering its part null where GitHub answers its payload with
    // a null issue, as recorded in changeItemsBlankTitle.
    @Test
    void aBlankTitleAnswersAPayloadWithANullIssue() throws Exception {
        var variables = JSON.createObjectNode();
        variables.set("v0", retitle(0, ""));

        var answer = Raw.graphQl(github, updateIssues(1, "issue { id title }"), variables);

        assertThat(answer.path("data").path("a0").toString()).isEqualTo("{\"issue\":null}");
        assertThat(answer.path("errors").path(0).path("type").asText()).isEqualTo("UNPROCESSABLE");
        assertThat(answer.path("errors").path(0).path("message").asText())
                .isEqualTo("Title can't be blank");
    }

    // Prevents an aliased field inside a selection from answering under its field's name, and a
    // field the fake does not model from answering null as if GitHub had none to give.
    @Test
    void aSelectionAnswersItsAliasesAndNamesAFieldNotModelled() throws Exception {
        var variables = JSON.createObjectNode();
        variables.set("v0", retitle(0, "Aliased"));

        var aliased = Raw.graphQl(github, updateIssues(1, "issue { n: number id }"), variables);
        assertThat(aliased.path("data").path("a0").path("issue").path("n").asInt())
                .isEqualTo(issue(0).number);
        assertThat(aliased.path("data").path("a0").path("issue").has("number")).isFalse();

        variables.set("v0", retitle(0, "Not applied"));
        var unknown =
                Raw.graphQl(github, updateIssues(1, "issue { id milestone { id } }"), variables);
        assertThat(unknown.has("data")).as(unknown.toString()).isFalse();
        assertThat(unknown.path("errors").path(0).path("message").asText()).contains("milestone");
        assertThat(issue(0).title).isEqualTo("Aliased");
    }

    // Prevents a selection nested without end from exhausting the fake's stack.
    @Test
    void aSelectionNestedTooDeepIsRefused() throws Exception {
        String selection = "id ".repeat(1);
        for (int depth = 0; depth < 30; depth++) selection = "issue { " + selection + " }";
        var variables = JSON.createObjectNode();
        variables.set("v0", retitle(0, "Deep"));

        var answer = Raw.graphQl(github, updateIssues(1, selection), variables);

        assertThat(answer.has("data")).as(answer.toString()).isFalse();
        assertThat(answer.path("errors").path(0).path("message").asText()).contains("25");
        assertThat(issue(0).title).isEqualTo("Issue 0");
    }
}
