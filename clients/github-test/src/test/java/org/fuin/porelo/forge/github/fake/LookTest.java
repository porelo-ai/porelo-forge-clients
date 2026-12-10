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
        graphQl = new GitHubGraphQl(github.base(), http, Strictness.STRICT);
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

    // Prevents a test from taking the look's time of the answer for the board's clock: the JDK's
    // server writes the Date header itself from the real clock, after the fake has set its headers.
    @Test
    void theTimeOfTheAnswerIsTheRealClocks() {
        later(86_400);
        Instant before = Instant.now().truncatedTo(ChronoUnit.SECONDS);

        Look look = look();

        Instant after = Instant.now();
        assertThat(look.answeredAt())
                .as("the real time, not the board's, a day ahead")
                .isBetween(before, after);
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
    // would miss it.
    @Test
    void aCloseOrANewIssueMovesTheRepositorysMark() {
        RepositoryMark before = look().repositories().get(REPOSITORY);

        later(60);
        Edits.close(board, REPOSITORY + "#1");
        RepositoryMark closed = look().repositories().get(REPOSITORY);
        Instant opened = later(60);
        Edits.newIssue(board, REPOSITORY, "Opened", false);
        RepositoryMark added = look().repositories().get(REPOSITORY);

        assertThat(before).isEqualTo(new RepositoryMark(HandBuiltBoard.START, 3));
        assertThat(closed)
                .as("a closed issue no longer counts as open")
                .isEqualTo(new RepositoryMark(HandBuiltBoard.START, 2));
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
