package org.fuin.porelo.forge.github.fake;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;

/** A person's changes of the board, and the {@code updatedAt} each moves as GitHub does. */
class EditsTest {
    private static final Instant LATER = HandBuiltBoard.START.plusSeconds(60);

    private static Board movedOn() {
        Board board = HandBuiltBoard.make();
        Edits.advance(board, Duration.ofSeconds(60));
        return board;
    }

    // Prevents a clock move from freezing or losing the board's time: a standing clock moves on by
    // exactly the time asked, twice over.
    @Test
    void theClockMovesOnByTheTimeAsked() {
        Board board = HandBuiltBoard.make();

        Edits.advance(board, Duration.ofSeconds(60));
        Edits.advance(board, Duration.ofSeconds(30));

        assertThat(board.now()).isEqualTo(HandBuiltBoard.START.plusSeconds(90));
    }

    // Prevents a move from leaving a stamp behind, so a program reading changes since a time would
    // miss the moved item, or from moving the issue's, which GitHub leaves for a value.
    @Test
    void aMoveSetsTheStatusAndMovesItemAndProjectButNotTheIssue() {
        Board board = movedOn();
        Board.Item item = board.items.get(1);

        Edits.move(board, 1, "Done");

        Board.Field status = board.fields.getFirst();
        assertThat(item.values.get(status.id).optionId()).isEqualTo("opt-done");
        assertThat(item.values.get(status.id).updatedAt()).isEqualTo(LATER);
        assertThat(item.updatedAt).isEqualTo(LATER);
        assertThat(HandBuiltBoard.issue(board, 2).updatedAt)
                .as("a value leaves its issue's time")
                .isEqualTo(HandBuiltBoard.START);
        assertThat(board.projectUpdatedAt).isEqualTo(LATER);
        assertThat(board.items.getFirst().updatedAt)
                .as("the other item is not moved")
                .isEqualTo(HandBuiltBoard.START);
    }

    // Prevents an item named by its node id from being missed or another one moved.
    @Test
    void aMoveFindsAnItemByItsId() {
        Board board = movedOn();
        Board.Item item = board.items.getFirst();

        Edits.move(board, item.id, "Todo");

        assertThat(item.values.get(board.fields.getFirst().id).optionId()).isEqualTo("opt-todo");
    }

    // Prevents a misspelled status from being stored as a value GitHub could never hold.
    @Test
    void aMoveToAnUnknownStatusIsRefused() {
        Board board = movedOn();

        assertThatIllegalArgumentException().isThrownBy(() -> Edits.move(board, 0, "Doing"));
        assertThat(board.items.getFirst().values).isEmpty();
    }

    // Prevents a close from leaving the issue open-looking or its item's and project's stamps old.
    @Test
    void aCloseClosesTheIssueAndMovesItemIssueAndProject() {
        Board board = movedOn();

        Edits.close(board, "fake-org/one#1");

        Board.Issue issue = HandBuiltBoard.issue(board, 1);
        assertThat(issue.open).isFalse();
        assertThat(issue.stateReason).isEqualTo("COMPLETED");
        assertThat(issue.closedAt).isEqualTo(LATER);
        assertThat(issue.updatedAt).isEqualTo(LATER);
        assertThat(board.itemOf(issue.id).updatedAt).isEqualTo(LATER);
        assertThat(board.projectUpdatedAt).isEqualTo(LATER);
    }

    // Prevents a close of an issue off the board from moving the project, which holds no item of
    // it.
    @Test
    void aCloseOffTheBoardLeavesTheProject() {
        Board board = movedOn();

        Edits.close(board, "fake-org/one#3");

        assertThat(HandBuiltBoard.issue(board, 3).updatedAt).isEqualTo(LATER);
        assertThat(board.projectUpdatedAt).isEqualTo(HandBuiltBoard.START);
    }

    // Prevents a new issue from taking a number already used, or from missing the board's end.
    @Test
    void aNewIssueOnTheBoardTakesTheNextNumberAndAnItemAtTheEnd() {
        Board board = movedOn();

        String reference = Edits.newIssue(board, "fake-org/one", "echo marker", true);

        assertThat(reference).isEqualTo("fake-org/one#4");
        Board.Issue issue = HandBuiltBoard.issue(board, 4);
        assertThat(issue.title).isEqualTo("echo marker");
        assertThat(issue.open).isTrue();
        assertThat(issue.createdAt).isEqualTo(LATER);
        assertThat(board.items.getLast().contentId).isEqualTo(issue.id);
        assertThat(board.items.getLast().updatedAt).isEqualTo(LATER);
        assertThat(board.projectUpdatedAt).isEqualTo(LATER);
    }

    // Prevents an issue opened off the board from appearing on it.
    @Test
    void aNewIssueOffTheBoardAddsNoItem() {
        Board board = movedOn();

        Edits.newIssue(board, "fake-org/one", "echo marker", false);

        assertThat(board.items).hasSize(2);
        assertThat(board.projectUpdatedAt).isEqualTo(HandBuiltBoard.START);
    }

    // Prevents a retitle from hiding from a program that finds changes by the item's stamp: on
    // GitHub a title moves the item's and the project's updatedAt, as a value does.
    @Test
    void aTitleMovesTheIssueTheItemAndTheProject() {
        Board board = movedOn();

        Edits.title(board, "fake-org/one#2", "echo marker");

        Board.Issue issue = HandBuiltBoard.issue(board, 2);
        assertThat(issue.title).isEqualTo("echo marker");
        assertThat(issue.updatedAt).isEqualTo(LATER);
        assertThat(board.itemOf(issue.id).updatedAt).isEqualTo(LATER);
        assertThat(board.projectUpdatedAt).isEqualTo(LATER);
    }

    // Prevents a comment by someone else from leaving the issue as it was, where GitHub moves the
    // issue's updatedAt and its comment count, and so the repository's open-issue list tag and
    // the look's newest time, while the project's updatedAt is not shown to move.
    @Test
    void aCommentMovesTheIssueAndCountsOnIt() {
        Board board = movedOn();
        Board.Issue issue = HandBuiltBoard.issue(board, 2);
        int comments = issue.comments.size();
        Instant project = board.projectUpdatedAt;

        Edits.comment(board, "fake-org/one#2", "echo marker");

        assertThat(issue.comments).hasSize(comments + 1);
        assertThat(issue.comments.getLast().body()).isEqualTo("echo marker");
        assertThat(issue.comments.getLast().author()).isEqualTo(Edits.EDITOR);
        assertThat(issue.updatedAt).isEqualTo(LATER);
        assertThat(board.projectUpdatedAt).isEqualTo(project);
    }

    // Prevents a link from moving any stamp, so a program that finds new sub-issues only through
    // a stamp is caught by the test that links.
    @Test
    void aLinkMovesNoStamp() {
        Board board = movedOn();

        Edits.link(board, "fake-org/one#1", "fake-org/one#3");

        Board.Issue parent = HandBuiltBoard.issue(board, 1);
        Board.Issue sub = HandBuiltBoard.issue(board, 3);
        assertThat(parent.subIssues).containsExactly(sub.id);
        assertThat(sub.parentId).isEqualTo(parent.id);
        assertThat(parent.updatedAt).isEqualTo(HandBuiltBoard.START);
        assertThat(sub.updatedAt).isEqualTo(HandBuiltBoard.START);
        assertThat(board.projectUpdatedAt).isEqualTo(HandBuiltBoard.START);
    }

    // Prevents a script from skipping an edit or hiding which one failed.
    @Test
    void aScriptAppliesInOrderAndNamesTheEditThatFails() throws Exception {
        Board board = movedOn();
        var script =
                new ObjectMapper()
                        .readTree(
                                """
                                [{"edit":"move","item":0,"status":"Done"},
                                 {"edit":"newIssue","repo":"fake-org/one","title":"echo marker","onBoard":true},
                                 {"edit":"close","issue":"fake-org/one#9"}]
                                """);

        assertThatIllegalArgumentException()
                .isThrownBy(() -> Edits.apply(board, script))
                .withMessageStartingWith("Edit 2:");
        assertThat(board.items).hasSize(3);
        assertThat(board.items.getFirst().values).isNotEmpty();
    }
}
