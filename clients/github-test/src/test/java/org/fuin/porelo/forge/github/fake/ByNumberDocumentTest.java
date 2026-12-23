package org.fuin.porelo.forge.github.fake;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import org.fuin.porelo.forge.github.GitHubGraphQl;
import org.fuin.porelo.forge.github.GitHubGraphQl.IssueNumber;
import org.fuin.porelo.forge.github.Strictness;
import org.fuin.porelo.forge.http.Http;
import org.fuin.porelo.forge.http.HttpObserver;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/**
 * A read of issues by number is answered from the document's structure, its aliases, fields and
 * arguments, never from its exact text.
 */
class ByNumberDocumentTest {
    private static final String TOKEN = "synthetic-access-token";

    /** A route that keeps every request it sees and answers none, before the fake's own. */
    private static final class Keeper implements Route {
        final List<Request> seen = new ArrayList<>();

        @Override
        public @Nullable String kind(Request request) {
            seen.add(request);
            return null;
        }

        @Override
        public Reply answer(Request request, Board board) {
            throw new IllegalStateException("Answers nothing");
        }
    }

    private static Board board() {
        return BoardGenerator.generate(
                "fake-org",
                1,
                BoardShape.small(),
                11,
                Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC));
    }

    /** Two issues of one repository and one of another, by number. */
    private static List<IssueNumber> asked(Board board) {
        List<Board.Issue> all = new ArrayList<>(board.issues.values());
        Board.Repo first = all.getFirst().repo;
        List<Board.Issue> ofFirst =
                all.stream().filter(issue -> issue.repo == first).limit(2).toList();
        Board.Issue other =
                all.stream().filter(issue -> issue.repo != first).findFirst().orElseThrow();
        List<IssueNumber> asked = new ArrayList<>();
        for (Board.Issue issue : List.of(ofFirst.get(0), ofFirst.get(1), other))
            asked.add(new IssueNumber(issue.repo.owner, issue.repo.name, issue.number));
        return asked;
    }

    private static JsonNode send(FakeGitHub github, Request sent, String document)
            throws Exception {
        return Raw.graphQl(github, document, sent.variables());
    }

    // Prevents the fake from answering the client's own document by its exact text only, and an
    // answer of the client's from failing to read.
    @Test
    void theClientsDocumentIsAnswered() throws Exception {
        Board board = board();
        Keeper keeper = new Keeper();
        List<Route> routes = new ArrayList<>(List.of(keeper));
        routes.addAll(FakeGitHub.routes());
        try (var github = FakeGitHub.start(board, CostModel.measured(), routes)) {
            var graphQl =
                    new GitHubGraphQl(
                            github.base(),
                            new Http(HttpClient.newHttpClient(), HttpObserver.NONE),
                            Strictness.STRICT);
            List<IssueNumber> asked = asked(board);

            var read = graphQl.issueBoardByNumber(TOKEN, asked, board.projectId());

            assertThat(read.issues()).hasSize(3).doesNotContainNull();
            for (int index = 0; index < 3; index++)
                assertThat(read.issues().get(index).issue().number())
                        .isEqualTo(asked.get(index).number());
        }
    }

    // Prevents a document the fake reads by its text from answering nothing, {"data":{}}, when
    // its whitespace, the order of its arguments or its aliases differ from the client's.
    @Test
    void aReformattedCopyIsAnsweredAlike() throws Exception {
        Board board = board();
        Keeper keeper = new Keeper();
        List<Route> routes = new ArrayList<>(List.of(keeper));
        routes.addAll(FakeGitHub.routes());
        try (var github = FakeGitHub.start(board, CostModel.measured(), routes)) {
            var graphQl =
                    new GitHubGraphQl(
                            github.base(),
                            new Http(HttpClient.newHttpClient(), HttpObserver.NONE),
                            Strictness.STRICT);
            graphQl.issueBoardByNumber(TOKEN, asked(board), board.projectId());
            Request sent = keeper.seen.getLast();
            String document = sent.document();
            assertThat(document).contains("r0: repository(owner: $o0, name: $n0)");

            String reformatted =
                    document.replaceAll(
                                    "repository\\(owner: (\\$o\\d+), name: (\\$n\\d+)\\)",
                                    "repository (\n  name :$2 ,owner:\t$1\n)")
                            .replaceAll("\\br(\\d+): ", "repo_$1 :\n ")
                            .replaceAll("\\bi(\\d+): issue\\(number: ", "issue_$1:issue( number:")
                            .replace(" { ", " {\n\t");

            JsonNode original = send(github, sent, document);
            JsonNode copy = send(github, sent, reformatted);

            assertThat(copy.path("errors").isMissingNode()).as(copy.toString()).isTrue();
            assertThat(original.path("data").path("r0").path("i0"))
                    .isEqualTo(copy.path("data").path("repo_0").path("issue_0"));
            assertThat(original.path("data").path("r1").path("i2"))
                    .isEqualTo(copy.path("data").path("repo_1").path("issue_2"));
            assertThat(original.path("data").path("r0").path("i0").path("number").isInt()).isTrue();
        }
    }

    // Prevents an alias the fake cannot read from being answered as nothing, {"data":{}}, which
    // a caller reads as issues that do not exist.
    @Test
    void anAliasTheFakeCannotReadIsAnErrorNamingIt() throws Exception {
        try (var github = FakeGitHub.start(board(), CostModel.measured())) {
            var variables = Raw.JSON.createObjectNode();
            variables.put("o0", "fake-org").put("n0", "repo-01").put("x0", 1);

            JsonNode top =
                    Raw.graphQl(
                            github,
                            "query IssueBoardByNumber($o0: String!, $n0: String!, $x0: Int!) {"
                                    + " me: viewer { login } r0: repository(owner: $o0, name: $n0)"
                                    + " { i0: issue(number: $x0) { id } } }",
                            variables);
            JsonNode inner =
                    Raw.graphQl(
                            github,
                            "query IssueBoardByNumber($o0: String!, $n0: String!, $x0: Int!) {"
                                    + " r0: repository(owner: $o0, name: $n0)"
                                    + " { p0: pullRequest(number: $x0) { id } } }",
                            variables);

            assertThat(top.path("errors").toString()).contains("'me'");
            assertThat(top.path("data").isMissingNode() || top.path("data").isNull()).isTrue();
            assertThat(inner.path("errors").toString()).contains("'p0'");
            assertThat(inner.path("data").isMissingNode() || inner.path("data").isNull()).isTrue();
        }
    }
}
