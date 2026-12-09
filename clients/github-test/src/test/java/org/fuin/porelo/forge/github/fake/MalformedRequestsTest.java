package org.fuin.porelo.forge.github.fake;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Requests the client never sends, which the fake must still answer as GitHub would and record:
 * never by closing the connection or with a 500 of its own.
 */
class MalformedRequestsTest {
    private Board board;
    private FakeGitHub github;

    @BeforeEach
    void start() throws Exception {
        board = HandBuiltBoard.make();
        github = FakeGitHub.start(board, CostModel.measured());
    }

    @AfterEach
    void stop() {
        github.close();
    }

    // Prevents a GraphQL body that is no JSON from closing the connection unanswered, which a
    // caller reads as a broken line rather than its own mistake.
    @Test
    void aGraphQlBodyThatIsNoJsonIsAnswered400() throws Exception {
        var answer = Raw.send(github, "POST", "graphql", "{\"query\": ");

        assertThat(answer.statusCode()).isEqualTo(400);
        assertThat(Raw.JSON.readTree(answer.body()).path("message").asText())
                .isEqualTo("Problems parsing JSON");
        assertThat(github.served()).extracting(Served::status).containsExactly(400);
    }

    // Prevents a REST write whose body is no JSON from ending as a 500.
    @Test
    void aRestWriteBodyThatIsNoJsonIsAnswered400() throws Exception {
        var answer = Raw.send(github, "PATCH", "repos/fake-org/one/issues/1", "{\"title\":");

        assertThat(answer.statusCode()).isEqualTo(400);
        assertThat(Raw.JSON.readTree(answer.body()).path("message").asText())
                .isEqualTo("Problems parsing JSON");
        assertThat(HandBuiltBoard.issue(board, 1).title).isEqualTo("Issue 1");
    }

    // Prevents a number in a path or query too large for the fake's own types from ending as a
    // 500, where GitHub finds no such issue or refuses the parameter.
    @Test
    void numbersTooLargeAreAnsweredAsGitHubAnswersThem() throws Exception {
        String huge = "99999999999999999999";
        assertThat(status("GET", "repos/fake-org/one/issues/" + huge)).isEqualTo(404);
        assertThat(status("GET", "repos/fake-org/one/issues/" + huge + "/comments")).isEqualTo(404);
        assertThat(status("PATCH", "repos/fake-org/one/issues/" + huge)).isEqualTo(404);
        assertThat(status("DELETE", "repos/fake-org/one/issues/1/dependencies/blocked_by/" + huge))
                .isEqualTo(404);
        assertThat(status("GET", "orgs/fake-org/projectsV2/1/items?fields=abc")).isEqualTo(422);
        assertThat(status("GET", "orgs/fake-org/projectsV2/1/items?fields=" + huge)).isEqualTo(422);
        assertThat(github.served()).extracting(Served::status).doesNotContain(500);
    }

    private int status(String method, String path) throws Exception {
        return Raw.send(github, method, path, "").statusCode();
    }

    // Prevents a body too large from being read whole into memory and applied.
    @Test
    void aBodyAboveTenMegabytesIsRefused413() throws Exception {
        byte[] body = new byte[FakeGitHub.MOST_BODY + 1];
        Arrays.fill(body, (byte) ' ');
        byte[] json = "{\"title\":\"Too large\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        System.arraycopy(json, 0, body, 0, json.length);

        var answer = Raw.send(github, "PATCH", "repos/fake-org/one/issues/1", body);

        assertThat(answer.statusCode()).isEqualTo(413);
        assertThat(HandBuiltBoard.issue(board, 1).title).isEqualTo("Issue 1");
        assertThat(github.served()).extracting(Served::status).containsExactly(413);
    }

    // Prevents a request the fake fails on from missing in the record, so a count of requests
    // would not hold the one that failed.
    @Test
    void aRequestTheFakeFailsOnIsRecorded() throws Exception {
        Route failing =
                new Route() {
                    @Override
                    public @Nullable String kind(Request request) {
                        return "GET failing";
                    }

                    @Override
                    public Reply answer(Request request, Board board) {
                        throw new IllegalStateException("echo marker");
                    }
                };
        try (var own = FakeGitHub.start(board, CostModel.measured(), List.of(failing))) {
            var answer = Raw.send(own, "GET", "anything", "");

            assertThat(answer.statusCode()).isEqualTo(500);
            assertThat(own.served())
                    .singleElement()
                    .satisfies(
                            served -> {
                                assertThat(served.status()).isEqualTo(500);
                                assertThat(served.kind()).isEqualTo("GET failing");
                            });
        }
    }

    // Prevents an entity tag from changing with the Host header, or a conditional request in a
    // form GitHub takes - the weak form, a list, or any tag - from being answered in full.
    @Test
    void anEntityTagIsStrongStableAndTakenInEveryForm() throws Exception {
        String path = "/repos/fake-org/one/issues?state=all";
        String host = "127.0.0.1:" + github.base().getPort();
        var first = Raw.get(github, path, host, Map.of());
        var other = Raw.get(github, path, "localhost:" + github.base().getPort(), Map.of());
        String tag = first.headers().get("etag");

        assertThat(tag).as("a strong tag, as GitHub's").matches("\"[0-9a-f]{64}\"");
        assertThat(other.headers().get("etag")).as("the same under another host").isEqualTo(tag);
        for (String sent : List.of(tag, "W/" + tag, "\"other\", " + tag, "*"))
            assertThat(Raw.get(github, path, host, Map.of("If-None-Match", sent)).status())
                    .as(sent)
                    .isEqualTo(304);
        assertThat(Raw.get(github, path, host, Map.of("If-None-Match", "\"other\"")).status())
                .isEqualTo(200);
    }

    // Prevents a document of deeply nested lists, in a variable's type or an argument's literal,
    // from overflowing the fake's stack and closing the connection unanswered.
    @Test
    void deeplyNestedListsAreRefusedAsADocumentGitHubCannotRead() throws Exception {
        int depth = 100_000;
        String type =
                "query IssueBoardByNumber($deep: "
                        + "[".repeat(depth)
                        + "Int"
                        + "]".repeat(depth)
                        + ") { rateLimit { cost } }";
        String literal =
                "query IssueBoardByNumber { r0: repository(owner: "
                        + "[".repeat(depth)
                        + "]".repeat(depth)
                        + ", name: \"one\") { i0: issue(number: 1) { id } } }";

        for (String document : List.of(type, literal)) {
            var answer = Raw.graphQl(github, document, Raw.JSON.createObjectNode());
            assertThat(answer.path("errors").path(0).path("message").asText())
                    .as("the error of a document GraphQL cannot read")
                    .contains("too deep");
            assertThat(answer.has("data")).isFalse();
        }
        assertThat(github.served()).extracting(Served::status).containsExactly(200, 200);
    }

    // Prevents a route failing with an error rather than an exception, such as a stack overflow,
    // from closing the connection unanswered and missing in the record.
    @Test
    void aRouteFailingWithAnErrorIsAnswered500AndRecorded() throws Exception {
        Route failing =
                new Route() {
                    @Override
                    public @Nullable String kind(Request request) {
                        return "GET failing";
                    }

                    @Override
                    public Reply answer(Request request, Board board) {
                        throw new StackOverflowError("echo marker");
                    }
                };
        try (var own = FakeGitHub.start(board, CostModel.measured(), List.of(failing))) {
            var answer = Raw.send(own, "GET", "anything", "");

            assertThat(answer.statusCode()).isEqualTo(500);
            assertThat(own.served()).extracting(Served::status).containsExactly(500);
        }
    }
}
