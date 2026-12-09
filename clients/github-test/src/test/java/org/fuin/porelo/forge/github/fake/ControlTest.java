package org.fuin.porelo.forge.github.fake;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import org.junit.jupiter.api.Test;

/** The fake's own endpoint under {@code /_fake/}, reached over HTTP as a caller process does. */
class ControlTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    private static HttpResponse<String> get(FakeGitHub github, String path) throws Exception {
        return HTTP.send(
                HttpRequest.newBuilder(github.base().resolve(path)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private static HttpResponse<String> post(FakeGitHub github, String path, String body)
            throws Exception {
        return HTTP.send(
                HttpRequest.newBuilder(github.base().resolve(path))
                        .POST(HttpRequest.BodyPublishers.ofString(body))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private static JsonNode json(HttpResponse<String> response) throws Exception {
        return JSON.readTree(response.body());
    }

    // Prevents the control requests from counting as GitHub's, which would skew every count and
    // charged time a caller measures through the endpoint.
    @Test
    void theRecordHoldsGitHubRequestsAndNoControlRequest() throws Exception {
        try (var github = FakeGitHub.start(HandBuiltBoard.make(), CostModel.measured())) {
            assertThat(get(github, "user/keys").statusCode()).isEqualTo(501);
            get(github, "_fake/charged");

            HttpResponse<String> served = get(github, "_fake/served");

            assertThat(served.statusCode()).isEqualTo(200);
            JsonNode record = json(served);
            assertThat(record).hasSize(1);
            JsonNode one = record.get(0);
            assertThat(one.get("method").asText()).isEqualTo("GET");
            assertThat(one.get("path").asText()).isEqualTo("/user/keys");
            assertThat(one.get("kind").asText()).isEqualTo("unknown");
            assertThat(one.get("status").asInt()).isEqualTo(501);
            assertThat(one.get("bytes").asLong()).isPositive();
            assertThat(one.get("chargedMillis").asLong()).isPositive();
            assertThat(one.get("fault").asText()).isEqualTo("none");
            assertThat(one.get("startMillis").asLong()).isZero();
            assertThat(one.get("endMillis").asLong()).isEqualTo(one.get("chargedMillis").asLong());
            assertThat(github.served()).as("control requests are never recorded").hasSize(1);
        }
    }

    // Prevents the charged total over HTTP from differing from the record's, or a clear from
    // leaving requests behind.
    @Test
    void chargedSumsTheRecordAndClearEmptiesIt() throws Exception {
        try (var github = FakeGitHub.start(HandBuiltBoard.make(), CostModel.measured())) {
            get(github, "user/keys");
            get(github, "user/keys");

            assertThat(json(get(github, "_fake/charged")).get("chargedMillis").asLong())
                    .isEqualTo(github.charged().toMillis())
                    .isPositive();
            assertThat(json(get(github, "_fake/charged")).get("elapsedMillis").asLong())
                    .as("two requests one after the other: the chain is their sum")
                    .isEqualTo(github.elapsed().toMillis())
                    .isEqualTo(github.charged().toMillis());

            assertThat(post(github, "_fake/served/clear", "").statusCode()).isEqualTo(200);
            assertThat(json(get(github, "_fake/served"))).isEmpty();
            assertThat(json(get(github, "_fake/charged")).get("chargedMillis").asLong()).isZero();
        }
    }

    // Prevents a fault planned over HTTP from missing the next GitHub requests, or from being
    // spent on a control request.
    @Test
    void faultsPlannedThroughTheEndpointApplyToTheNextGitHubRequests() throws Exception {
        try (var github = FakeGitHub.start(HandBuiltBoard.make(), CostModel.measured())) {
            assertThat(
                            post(
                                            github,
                                            "_fake/faults",
                                            "{\"count\":1,\"kindPrefix\":\"\",\"fault\":\"RATE_LIMIT\"}")
                                    .statusCode())
                    .isEqualTo(200);
            get(github, "_fake/served");

            assertThat(get(github, "user/keys").statusCode()).isEqualTo(403);
            assertThat(get(github, "user/keys").statusCode()).isEqualTo(501);

            post(
                    github,
                    "_fake/faults",
                    "{\"count\":2,\"kindPrefix\":\"\",\"fault\":\"RATE_LIMIT\"}");
            post(github, "_fake/faults/clear", "");
            assertThat(get(github, "user/keys").statusCode())
                    .as("a cleared plan faults nothing")
                    .isEqualTo(501);
            assertThat(github.served())
                    .extracting(Served::fault)
                    .containsExactly("RATE_LIMIT", "none", "none");
        }
    }

    // Prevents a malformed control request from failing silently or as a server error.
    @Test
    void aBadControlRequestIsRefusedPlainly() throws Exception {
        try (var github = FakeGitHub.start(HandBuiltBoard.make(), CostModel.measured())) {
            assertThat(
                            post(github, "_fake/faults", "{\"count\":1,\"fault\":\"NO_SUCH\"}")
                                    .statusCode())
                    .isEqualTo(400);
            assertThat(post(github, "_fake/edits", "{\"edit\":\"move\"}").statusCode())
                    .isEqualTo(400);
            assertThat(get(github, "_fake/nothing").statusCode()).isEqualTo(404);
        }
    }

    // Prevents an edit script sent over HTTP from being lost or applied outside the board.
    @Test
    void anEditScriptChangesTheBoard() throws Exception {
        Board board = HandBuiltBoard.make();
        try (var github = FakeGitHub.start(board, CostModel.measured())) {
            HttpResponse<String> applied =
                    post(
                            github,
                            "_fake/edits",
                            """
                            [{"edit":"move","item":0,"status":"Done"},
                             {"edit":"newIssue","repo":"fake-org/one","title":"echo marker","onBoard":false},
                             {"edit":"title","issue":"fake-org/one#2","title":"echo marker"},
                             {"edit":"link","parent":"fake-org/one#1","sub":"fake-org/one#4"},
                             {"edit":"close","issue":"fake-org/one#2"}]
                            """);

            assertThat(applied.statusCode()).as(applied.body()).isEqualTo(200);
            assertThat(json(applied).get("applied").asInt()).isEqualTo(5);
            assertThat(json(applied).get("opened").get(0).asText()).isEqualTo("fake-org/one#4");
            assertThat(board.items.getFirst().values).isNotEmpty();
            assertThat(HandBuiltBoard.issue(board, 2).open).isFalse();
            assertThat(HandBuiltBoard.issue(board, 2).title).isEqualTo("echo marker");
            assertThat(HandBuiltBoard.issue(board, 1).subIssues)
                    .containsExactly(HandBuiltBoard.issue(board, 4).id);
            assertThat(github.served()).isEmpty();
        }
    }

    // Prevents the clock endpoint from leaving the board's time where it was.
    @Test
    void theClockEndpointMovesTheBoardsTimeOn() throws Exception {
        Board board = HandBuiltBoard.make();
        try (var github = FakeGitHub.start(board, CostModel.measured())) {
            HttpResponse<String> moved = post(github, "_fake/clock", "{\"advanceSeconds\":3600}");

            assertThat(moved.statusCode()).isEqualTo(200);
            Instant expected = HandBuiltBoard.START.plusSeconds(3600);
            assertThat(board.now()).isEqualTo(expected);
            assertThat(json(moved).get("now").asText()).isEqualTo(expected.toString());
        }
    }

    // Prevents the clock's answer from naming a fraction of a second, which no other answer of
    // the fake or GitHub names.
    @Test
    void theClockEndpointAnswersItsTimeToTheSecond() throws Exception {
        Board board = HandBuiltBoard.make();
        board.clock(
                java.time.Clock.fixed(
                        HandBuiltBoard.START.plusMillis(250), java.time.ZoneOffset.UTC));
        try (var github = FakeGitHub.start(board, CostModel.measured())) {
            HttpResponse<String> moved = post(github, "_fake/clock", "{\"advanceSeconds\":60}");

            assertThat(json(moved).get("now").asText()).isEqualTo("2026-01-01T00:01:00Z");
        }
    }

    // Prevents a move of the clock past the last instant from being stored, which would break
    // every later request that reads the board's time.
    @Test
    void aClockMovePastTheLastInstantIsRefused() throws Exception {
        Board board = HandBuiltBoard.make();
        try (var github = FakeGitHub.start(board, CostModel.measured())) {
            HttpResponse<String> moved =
                    post(github, "_fake/clock", "{\"advanceSeconds\":" + Long.MAX_VALUE + "}");

            assertThat(moved.statusCode()).isEqualTo(400);
            assertThat(board.now()).isEqualTo(HandBuiltBoard.START);
            assertThat(get(github, "repos/fake-org/one/labels").statusCode())
                    .as("a later request is answered")
                    .isEqualTo(200);
        }
    }
}
