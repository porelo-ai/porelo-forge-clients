package org.fuin.porelo.forge.github.fake;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

import java.net.http.HttpClient;
import java.time.Duration;
import org.fuin.porelo.forge.github.GitHubException;
import org.fuin.porelo.forge.github.GitHubGraphQl;
import org.fuin.porelo.forge.github.GitHubGraphQl.OpenIssueIds;
import org.fuin.porelo.forge.github.Strictness;
import org.fuin.porelo.forge.http.Http;
import org.fuin.porelo.forge.http.HttpObserver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * A repository's open issue ids read alone, page by page, through the real client in its strict
 * mode: the board's open issues of that repository, in the order they were created.
 */
class OpenIssueIdsTest {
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

    // Prevents a closed issue from being read as open, the open ones from being read in another
    // order than GitHub's, or a page from losing its place, so a caller that compares the ids
    // with the issues it holds would miss one or see one twice.
    @Test
    void theOpenIssuesArePagedInTheOrderTheyWereCreated() {
        Edits.advance(board, Duration.ofSeconds(60));
        Edits.newIssue(board, REPOSITORY, "Fourth", false);
        Edits.advance(board, Duration.ofSeconds(60));
        Edits.close(board, REPOSITORY + "#1");

        OpenIssueIds first = graphQl.openIssueIds(TOKEN, REPOSITORY, null, 2);
        OpenIssueIds second =
                graphQl.openIssueIds(TOKEN, REPOSITORY, first.pageInfo().endCursor(), 2);

        assertThat(first.ids())
                .as("the first two open issues, the closed one left out")
                .containsExactly(
                        HandBuiltBoard.issue(board, 2).id, HandBuiltBoard.issue(board, 3).id);
        assertThat(first.totalCount()).as("every open issue counts").isEqualTo(3);
        assertThat(first.pageInfo().hasNextPage()).isTrue();
        assertThat(first.pageInfo().endCursor()).isNotNull();
        assertThat(second.ids())
                .as("the newest issue last")
                .containsExactly(HandBuiltBoard.issue(board, 4).id);
        assertThat(second.totalCount()).isEqualTo(3);
        assertThat(second.pageInfo().hasNextPage()).isFalse();
        assertThat(first.cost().cost()).as("a page costs one point").isEqualTo(1);
        assertThat(github.served())
                .extracting(Served::kind)
                .containsExactly("GraphQL OpenIssueIds", "GraphQL OpenIssueIds");
    }

    // Prevents a repository GitHub does not know from reading as one without open issues.
    @Test
    void anUnknownRepositoryFails() {
        assertThatExceptionOfType(GitHubException.class)
                .isThrownBy(() -> graphQl.openIssueIds(TOKEN, "fake-org/missing", null, 2))
                .withMessageContaining("Could not resolve to a Repository");
    }
}
