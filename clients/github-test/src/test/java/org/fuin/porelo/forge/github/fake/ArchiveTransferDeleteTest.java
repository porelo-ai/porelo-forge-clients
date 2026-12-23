package org.fuin.porelo.forge.github.fake;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.http.HttpClient;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.fuin.porelo.forge.github.GitHubGraphQl;
import org.fuin.porelo.forge.github.GitHubGraphQl.ItemStamp;
import org.fuin.porelo.forge.github.GitHubGraphQl.ItemStamps;
import org.fuin.porelo.forge.github.Strictness;
import org.fuin.porelo.forge.http.Http;
import org.fuin.porelo.forge.http.HttpObserver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * An item archived and unarchived, an issue transferred and one deleted by someone else, read
 * through the real client in its strict mode: what each leaves on the board and the times it moves,
 * as measured on GitHub.
 */
class ArchiveTransferDeleteTest {
    private static final String TOKEN = "synthetic-access-token";

    private Board board;
    private FakeGitHub github;
    private GitHubGraphQl graphQl;

    // The hand-built board: fake-org/one with #1 and #2 on the board and #3 off it, and a second
    // repository fake-org/two to transfer into.
    @BeforeEach
    void start() throws Exception {
        board = HandBuiltBoard.make();
        board.change(
                b -> {
                    long repoId = b.next();
                    Board.Repo two =
                            new Board.Repo(Board.nodeId("R", repoId), repoId, "fake-org", "two");
                    two.lastNumber = 40;
                    b.repos.put(two.id, two);
                });
        github = FakeGitHub.start(board, CostModel.measured());
        HttpClient http =
                HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        graphQl =
                new GitHubGraphQl(
                        github.base(), new Http(http, HttpObserver.NONE), Strictness.STRICT);
    }

    @AfterEach
    void stop() {
        github.close();
    }

    private Instant later() {
        Edits.advance(board, Duration.ofSeconds(60));
        return board.now();
    }

    private ItemStamps stamps() {
        return graphQl.projectItemStamps(TOKEN, "fake-org", 1, null, 100, null, true);
    }

    // Prevents an archived item from staying in the item list or its count, which GitHub leaves
    // it out of, or the archive from moving the issue's time, which GitHub leaves.
    @Test
    void anArchivedItemLeavesTheListAndComesBackUnarchived() {
        Board.Item first = board.items.getFirst();
        Instant archivedAt = later();

        Edits.archive(board, first.id, true);

        ItemStamps archived = stamps();
        assertThat(archived.items()).extracting(ItemStamp::id).doesNotContain(first.id);
        assertThat(archived.totalCount()).as("not counted while archived").isEqualTo(1);
        assertThat(first.updatedAt).as("the item's time").isEqualTo(archivedAt);
        assertThat(board.projectUpdatedAt).as("the project's time").isEqualTo(archivedAt);
        assertThat(HandBuiltBoard.issue(board, 1).updatedAt)
                .as("the issue's time stays")
                .isEqualTo(HandBuiltBoard.START);

        Instant back = later();
        Edits.archive(board, first.id, false);

        ItemStamps unarchived = stamps();
        assertThat(unarchived.items()).extracting(ItemStamp::id).contains(first.id);
        assertThat(unarchived.totalCount()).isEqualTo(2);
        assertThat(first.updatedAt).isEqualTo(back);
        assertThat(board.projectUpdatedAt).isEqualTo(back);
        assertThatIllegalArgumentException()
                .as("an item is unarchived only once")
                .isThrownBy(() -> Edits.archive(board, first.id, false));
    }

    // Prevents a transfer from keeping the issue's old id, which GitHub forgets, or from taking
    // its item off the board, which GitHub keeps holding the moved issue.
    @Test
    void aTransferredIssueHasANewIdAndKeepsItsItem() {
        Board.Issue old = HandBuiltBoard.issue(board, 1);
        String oldId = old.id;
        Board.Item item = board.itemOf(oldId);
        Board.Issue sub = HandBuiltBoard.issue(board, 3);
        Board.IssueField priority = board.issueFields.getFirst();
        Board.IssueFieldValue value =
                new Board.IssueFieldValue(
                        "IFSSV_1", priority.id, priority.options.getFirst(), null, null);
        board.change(
                b -> {
                    old.subIssues.add(sub.id);
                    sub.parentId = old.id;
                    old.fieldValues.put(priority.id, value);
                });
        Instant movedAt = later();

        String moved = Edits.transfer(board, "fake-org/one#1", "fake-org/two");

        assertThat(moved).isEqualTo("fake-org/two#41");
        assertThat(board.issues).doesNotContainKey(oldId);
        Board.Issue now = board.issues.get(item.contentId);
        assertThat(now.id).as("a new node id").isNotEqualTo(oldId);
        assertThat(now.repo.name).isEqualTo("two");
        assertThat(now.title).isEqualTo("Issue 1");
        assertThat(now.updatedAt).isEqualTo(movedAt);
        assertThat(sub.parentId).as("its sub-issue names it by its new id").isEqualTo(now.id);
        assertThat(now.fieldValues).as("its issue field values go with it").containsValue(value);
        ItemStamps read = stamps();
        assertThat(read.items())
                .filteredOn(stamp -> stamp.id().equals(item.id))
                .singleElement()
                .satisfies(
                        stamp -> {
                            assertThat(stamp.issueId()).isEqualTo(now.id);
                            assertThat(stamp.updatedAt()).isEqualTo(movedAt);
                        });
        assertThat(read.totalCount()).as("still on the board").isEqualTo(2);
        assertThat(board.projectUpdatedAt).isEqualTo(movedAt);
    }

    // Prevents a deleted issue from staying readable or keeping its item, or from leaving the
    // project's time, which GitHub moves.
    @Test
    void aDeletedIssueTakesItsItemAway() {
        Board.Issue deleted = HandBuiltBoard.issue(board, 2);
        String id = deleted.id;
        Board.Item item = board.itemOf(id);
        Board.Issue other = HandBuiltBoard.issue(board, 1);
        Board.Issue sub = HandBuiltBoard.issue(board, 3);
        board.change(
                b -> {
                    other.blockedBy.add(id);
                    other.subIssues.add(id);
                    sub.parentId = id;
                });
        Instant deletedAt = later();

        Edits.delete(board, "fake-org/one#2");

        assertThat(board.issues).doesNotContainKey(id);
        assertThat(other.blockedBy).as("no longer named as a blocker").isEmpty();
        assertThat(other.subIssues).as("no longer named as a sub-issue").isEmpty();
        assertThat(sub.parentId).as("no longer named as a parent").isNull();
        ItemStamps read = stamps();
        assertThat(read.items()).extracting(ItemStamp::id).doesNotContain(item.id);
        assertThat(read.totalCount()).isEqualTo(1);
        assertThat(board.projectUpdatedAt).isEqualTo(deletedAt);
        assertThat(graphQl.look(TOKEN, board.projectId(), List.of(), List.of(id)).issues())
                .as("its id is known no more")
                .isEmpty();
    }

    // Prevents the script form from missing an edit a scale rig sends as JSON.
    @Test
    void theScriptArchivesTransfersAndDeletes() throws Exception {
        String itemId = board.items.getFirst().id;
        var script =
                new ObjectMapper()
                        .readTree(
                                "[{\"edit\":\"archive\",\"item\":\""
                                        + itemId
                                        + "\"},{\"edit\":\"unarchive\",\"item\":\""
                                        + itemId
                                        + "\"},{\"edit\":\"transfer\",\"issue\":\"fake-org/one#3\","
                                        + "\"repo\":\"fake-org/two\"},"
                                        + "{\"edit\":\"delete\",\"issue\":\"fake-org/one#2\"}]");

        List<String> references = Edits.apply(board, script);

        assertThat(references).containsExactly("fake-org/two#41");
        assertThat(board.items).hasSize(1);
        assertThat(board.items.getFirst().archived).isFalse();
        assertThat(board.issues.values())
                .extracting(issue -> issue.repo.name + "#" + issue.number)
                .as("#2 deleted and #3 moved")
                .containsExactlyInAnyOrder("one#1", "two#41");
    }
}
