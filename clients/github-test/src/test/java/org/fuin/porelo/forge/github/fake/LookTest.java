package org.fuin.porelo.forge.github.fake;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpClient;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import org.fuin.porelo.forge.github.GitHubGraphQl;
import org.fuin.porelo.forge.github.GitHubGraphQl.IssueClose;
import org.fuin.porelo.forge.github.GitHubGraphQl.IssueMark;
import org.fuin.porelo.forge.github.GitHubGraphQl.Look;
import org.fuin.porelo.forge.github.GitHubGraphQl.RepositoryMark;
import org.fuin.porelo.forge.github.GitHubGraphQl.StateReason;
import org.fuin.porelo.forge.github.Strictness;
import org.fuin.porelo.forge.http.Http;
import org.fuin.porelo.forge.http.HttpObserver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * A poll's look in one request, through the real client in its strict mode: its marks must be the
 * board's and move with every change a poll watches for.
 */
class LookTest {
    private static final String TOKEN = "synthetic-access-token";
    private static final String REPOSITORY = "fake-org/one";

    private Board board;
    private FakeGitHub github;
    private GitHubGraphQl graphQl;

    // The hand-built board: fake-org/one with #1 and #2 on the board and #3 off it.
    @BeforeEach
    void start() throws Exception {
        board = HandBuiltBoard.make();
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

    private Look look(List<String> repositories, List<String> issueIds) {
        return graphQl.look(TOKEN, board.projectId(), repositories, issueIds);
    }

    private Look look() {
        return look(List.of(REPOSITORY), List.of());
    }

    private Instant later(int seconds) {
        Edits.advance(board, Duration.ofSeconds(seconds));
        return board.now();
    }

    // Prevents a client that takes GitHub's time from the Date header from reading the board's
    // times as in the future once its clock moved on: the answer's time is the board's.
    @Test
    void theTimeOfTheAnswerIsTheBoardsClock() {
        Instant board = later(86_400).truncatedTo(ChronoUnit.SECONDS);

        Look look = look();

        assertThat(look.answeredAt()).as("the board's time, not the real one").isEqualTo(board);
    }

    // Prevents the look from answering marks other than the board's, or from taking more than one
    // request.
    @Test
    void theMarksAreTheBoards() {
        Instant newest = later(60);
        board.change(b -> HandBuiltBoard.issue(b, 3).updatedAt = newest);
        String offBoard = HandBuiltBoard.issue(board, 3).id;

        Look look = look(List.of(REPOSITORY), List.of(offBoard));

        assertThat(look.projectUpdatedAt()).isEqualTo(HandBuiltBoard.START);
        assertThat(look.itemCount()).isEqualTo(2);
        assertThat(look.repositories())
                .as("the issue off the board counts and is the newest")
                .containsEntry(REPOSITORY, new RepositoryMark(newest, 3));
        assertThat(look.issues()).containsEntry(offBoard, new IssueMark(newest, true));
        assertThat(github.served())
                .as("one request, of the look's kind")
                .extracting(Served::kind)
                .containsExactly("GraphQL Look");
    }

    // Prevents a closed or a new issue from leaving the repository's mark where it was, so a poll
    // would miss it: the newest is of any state, so a closed issue that changed last is the newest.
    @Test
    void aCloseOrANewIssueMovesTheRepositorysMark() {
        RepositoryMark before = look().repositories().get(REPOSITORY);

        Instant closedAt = later(60);
        Edits.close(board, REPOSITORY + "#1");
        RepositoryMark closed = look().repositories().get(REPOSITORY);
        Instant opened = later(60);
        Edits.newIssue(board, REPOSITORY, "Opened", false);
        RepositoryMark added = look().repositories().get(REPOSITORY);

        assertThat(before).isEqualTo(new RepositoryMark(HandBuiltBoard.START, 3));
        assertThat(closed)
                .as("a closed issue no longer counts as open, and is the newest")
                .isEqualTo(new RepositoryMark(closedAt, 2));
        assertThat(added)
                .as("a new issue counts and is the newest")
                .isEqualTo(new RepositoryMark(opened, 3));
    }

    // Prevents a move on the board from leaving the project's mark where it was, or from moving
    // the repository's, which GitHub leaves for a value, so a client tested here would read the
    // repository again where on GitHub it would not.
    @Test
    void aMoveMovesTheProjectsMarkAndNotTheRepositorys() {
        RepositoryMark before = look().repositories().get(REPOSITORY);
        Instant moved = later(60);

        Edits.move(board, 0, "Done");
        Look after = look();

        assertThat(after.projectUpdatedAt()).isEqualTo(moved);
        assertThat(after.repositories().get(REPOSITORY))
                .as("a value leaves the repository's mark")
                .isEqualTo(before);
    }

    // Prevents a change to a closed issue from going unseen: the newest is the issue that changed
    // last, closed or open.
    @Test
    void aClosedIssueThatChangedLastIsTheNewest() {
        later(60);
        Edits.close(board, REPOSITORY + "#1");
        Instant changed = later(60);
        board.change(b -> HandBuiltBoard.issue(b, 1).updatedAt = changed);

        assertThat(look().repositories().get(REPOSITORY))
                .as("the closed issue's change, with two open")
                .isEqualTo(new RepositoryMark(changed, 2));
    }

    // Prevents the look's fields from drifting from what the read of the project's fields gives,
    // so a poll would see a change of fields where there is none, or miss one.
    @Test
    void theFieldsAreThoseTheReadOfFieldsGives() {
        var read = graphQl.projectFields(TOKEN, board.org(), board.projectNumber(), null);

        Look look = look();

        assertThat(look.fields()).isNotEmpty().isEqualTo(read.fields());
        assertThat(look.moreFields()).as("one page holds them").isFalse();
    }

    // Prevents one repository the token cannot see from failing the whole look.
    @Test
    void anUnknownRepositoryIsAbsent() {
        Look look = look(List.of("fake-org/missing", REPOSITORY), List.of("I_fakeunknown"));

        assertThat(look.repositories()).containsOnlyKeys(REPOSITORY);
        assertThat(look.issues()).as("an unknown id is absent").isEmpty();
    }

    // Prevents a blocker off the board from reading open after a program closed it.
    @Test
    void anOffBoardBlockerClosedByAWriteReadsClosed() {
        String blocker = HandBuiltBoard.issue(board, 3).id;
        Instant closed = later(60);

        graphQl.closeIssues(TOKEN, List.of(new IssueClose(blocker, StateReason.COMPLETED)));

        assertThat(look(List.of(), List.of(blocker)).issues())
                .containsExactly(java.util.Map.entry(blocker, new IssueMark(closed, false)));
    }
}
