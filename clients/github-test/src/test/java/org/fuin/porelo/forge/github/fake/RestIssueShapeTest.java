package org.fuin.porelo.forge.github.fake;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import org.fuin.porelo.forge.github.GitHubClient;
import org.fuin.porelo.forge.github.Strictness;
import org.fuin.porelo.forge.http.Http;
import org.fuin.porelo.forge.http.HttpObserver;
import org.junit.jupiter.api.Test;

/** One issue answered alike by every REST route, a read or a write. */
class RestIssueShapeTest {
    private static final String TOKEN = "synthetic-access-token";

    /**
     * The hand-built board with issue #1 typed, authored, assigned, labelled and blocked by #3,
     * which is closed, so every part of the shape the reads and writes once disagreed on shows.
     */
    private static Board board() {
        Board board = HandBuiltBoard.make();
        board.change(
                b -> {
                    Board.Issue one = HandBuiltBoard.issue(b, 1);
                    Board.Issue three = HandBuiltBoard.issue(b, 3);
                    Board.Repo repo = one.repo;
                    long labelId = b.next();
                    Board.Label label =
                            new Board.Label(
                                    Board.nodeId("LA", labelId), labelId, "bug", "d73a4a", null);
                    repo.labels.put(label.id, label);
                    one.labels.add(label.id);
                    one.author = "user-01";
                    one.assignees.add("user-02");
                    one.issueType = "Bug";
                    three.author = "user-03";
                    three.open = false;
                    three.stateReason = "COMPLETED";
                    three.closedAt = HandBuiltBoard.START;
                    one.blockedBy.add(three.id);
                });
        return board;
    }

    private static JsonNode json(HttpResponse<String> answer) throws Exception {
        return Raw.JSON.readTree(answer.body());
    }

    // Prevents a write's answer from showing an issue other than a read of it does: its status,
    // its author's id, who closed it, its open blockers, its closing time, its type and its URLs.
    @Test
    void anIssueChangedAnswersAsAReadOfItAnswers() throws Exception {
        try (var github = FakeGitHub.start(board(), CostModel.measured())) {
            HttpResponse<String> closed =
                    Raw.send(
                            github,
                            "PATCH",
                            "/repos/fake-org/one/issues/1",
                            "{\"state\":\"closed\"}");
            HttpResponse<String> read = Raw.send(github, "GET", "/repos/fake-org/one/issues/1", "");

            assertThat(closed.statusCode()).isEqualTo(200);
            assertThat(json(closed)).as("closed, then read").isEqualTo(json(read));
            assertThat(json(read).path("url").asText())
                    .as("the URLs follow the base the request was sent to")
                    .startsWith(github.base().toString());

            HttpResponse<String> reopened =
                    Raw.send(
                            github,
                            "PATCH",
                            "/repos/fake-org/one/issues/1",
                            "{\"state\":\"open\"}");
            HttpResponse<String> readAgain =
                    Raw.send(github, "GET", "/repos/fake-org/one/issues/1", "");

            assertThat(json(reopened)).as("reopened, then read").isEqualTo(json(readAgain));
        }
    }

    // Prevents an issue made through REST from answering, or naming its place, in another shape
    // than the read of it.
    @Test
    void anIssueMadeAnswersAsAReadOfItAnswers() throws Exception {
        try (var github = FakeGitHub.start(board(), CostModel.measured())) {
            HttpResponse<String> made =
                    Raw.send(github, "POST", "/repos/fake-org/one/issues", "{\"title\":\"New\"}");
            String url = json(made).path("url").asText();
            HttpResponse<String> read =
                    Raw.send(github, "GET", url.substring(github.base().toString().length()), "");

            assertThat(made.statusCode()).isEqualTo(201);
            assertThat(json(made)).isEqualTo(json(read));
            assertThat(made.headers().firstValue("Location")).contains(url);
        }
    }

    // Prevents a blocker or sub-issue written through REST from answering its issue in another
    // shape than a list of related issues does: with its repository, without who closed it.
    @Test
    void aLinkWrittenAnswersItsIssueAsARelatedReadDoes() throws Exception {
        Board board = board();
        try (var github = FakeGitHub.start(board, CostModel.measured())) {
            long two = HandBuiltBoard.issue(board, 2).databaseId;
            HttpResponse<String> linked =
                    Raw.send(
                            github,
                            "POST",
                            "/repos/fake-org/one/issues/1/dependencies/blocked_by",
                            "{\"issue_id\":" + two + "}");
            HttpResponse<String> blocking =
                    Raw.send(
                            github,
                            "GET",
                            "/repos/fake-org/one/issues/2/dependencies/blocking",
                            "");

            assertThat(linked.statusCode()).isEqualTo(201);
            assertThat(json(blocking)).hasSize(1);
            assertThat(json(linked)).isEqualTo(json(blocking).get(0));
            assertThat(json(linked).has("repository")).isTrue();
            assertThat(json(linked).has("closed_by"))
                    .as("addBlockedBy.json answers no closed_by")
                    .isFalse();
            assertThat(linked.headers().firstValue("Location"))
                    .contains(json(linked).path("url").asText());

            // The client reads the write's answer as the issue of the path.
            var client =
                    new GitHubClient(
                            github.base(),
                            new Http(HttpClient.newHttpClient(), HttpObserver.NONE),
                            Strictness.STRICT);
            var answered = client.removeBlockedBy(TOKEN, "fake-org", "one", 1, two);
            assertThat(answered.number()).isEqualTo(1);
        }
    }
}
