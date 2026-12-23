package org.fuin.porelo.forge.github;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import org.fuin.porelo.forge.github.GitHubGraphQl.IssueClose;
import org.fuin.porelo.forge.github.GitHubGraphQl.IssueComment;
import org.fuin.porelo.forge.github.GitHubGraphQl.NewComment;
import org.fuin.porelo.forge.github.GitHubGraphQl.StateReason;
import org.fuin.porelo.forge.github.replay.ReplayHttpClient;
import org.fuin.porelo.forge.http.Http;
import org.fuin.porelo.forge.http.HttpObserver;
import org.junit.jupiter.api.Test;

/**
 * Closing, reopening and commenting on many issues in one mutation, and reading many issues'
 * comments in one query: what each request carries and how each part's outcome is read.
 */
class GitHubIssueBatchesTest {
    private static final URI BASE = URI.create("https://api.github.com/");
    private static final String TOKEN = "synthetic-access-token";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String COST =
            "\"rateLimit\":{\"cost\":1,\"remaining\":4999,\"resetAt\":\"2026-01-01T01:00:00Z\"}";

    private static ReplayHttpClient answering(String body) {
        return new ReplayHttpClient().answer(200, Map.of(), body);
    }

    private static GitHubGraphQl graphQl(ReplayHttpClient http) {
        return new GitHubGraphQl(BASE, new Http(http, HttpObserver.NONE), Strictness.STRICT);
    }

    private static JsonNode request(ReplayHttpClient http) throws Exception {
        assertThat(http.requests()).as("one request").hasSize(1);
        return JSON.readTree(GitHubRecordingTest.requestBody(http.requests().get(0)));
    }

    // Prevents an issue from being closed with another reason than the caller gave, or not at all.
    @Test
    void closeIssuesSendsOneAliasPerIssueWithItsReason() throws Exception {
        var http =
                answering(
                        "{\"data\":{\"a0\":{\"issue\":{\"id\":\"I_1\"}},"
                                + "\"a1\":{\"issue\":{\"id\":\"I_2\"}}}}");
        var batch =
                graphQl(http)
                        .closeIssues(
                                TOKEN,
                                List.of(
                                        new IssueClose("I_1", StateReason.COMPLETED),
                                        new IssueClose("I_2", StateReason.NOT_PLANNED)));
        JsonNode sent = request(http);
        assertThat(sent.path("query").asText())
                .as("one closeIssue per issue, each from its own variable")
                .contains(
                        "$v0: CloseIssueInput!",
                        "a0: closeIssue(input: $v0)",
                        "a1: closeIssue(input: $v1)");
        assertThat(sent.path("variables").path("v0"))
                .as("the first issue, completed")
                .isEqualTo(JSON.readTree("{\"issueId\":\"I_1\",\"stateReason\":\"COMPLETED\"}"));
        assertThat(sent.path("variables").path("v1"))
                .as("the second issue, not planned")
                .isEqualTo(JSON.readTree("{\"issueId\":\"I_2\",\"stateReason\":\"NOT_PLANNED\"}"));
        assertThat(batch.outcomes())
                .as("each closed issue's id in its place")
                .extracting(Batch.Outcome::value)
                .containsExactly("I_1", "I_2");
    }

    // Prevents a refused close from hiding the closes GitHub saved beside it.
    @Test
    void aRefusedCloseKeepsTheClosesSavedBesideIt() {
        var http =
                answering(
                        "{\"data\":{\"a0\":{\"issue\":{\"id\":\"I_1\"}},\"a1\":null,"
                                + "\"a2\":{\"issue\":{\"id\":\"I_3\"}}},"
                                + "\"errors\":[{\"type\":\"NOT_FOUND\",\"path\":[\"a1\"],"
                                + "\"message\":\"Could not resolve to a node with the global id of 'I_X'\"}]}");
        var batch =
                graphQl(http)
                        .closeIssues(
                                TOKEN,
                                List.of(
                                        new IssueClose("I_1", StateReason.COMPLETED),
                                        new IssueClose("I_X", StateReason.COMPLETED),
                                        new IssueClose("I_3", StateReason.NOT_PLANNED)));
        assertThat(batch.complete()).as("one part refused").isFalse();
        assertThat(batch.outcomes())
                .as("the parts before and after the refused one are saved")
                .extracting(Batch.Outcome::saved)
                .containsExactly(true, false, true);
        assertThat(batch.outcomes().get(1).error())
                .as("GitHub's words for the refused part")
                .contains("Could not resolve");
    }

    // Prevents a reopen from reaching another issue than the one in its place.
    @Test
    void reopenIssuesSendsOneAliasPerIssue() throws Exception {
        var http =
                answering(
                        "{\"data\":{\"a0\":{\"issue\":{\"id\":\"I_1\"}},"
                                + "\"a1\":{\"issue\":{\"id\":\"I_2\"}}}}");
        var batch = graphQl(http).reopenIssues(TOKEN, List.of("I_1", "I_2"));
        JsonNode sent = request(http);
        assertThat(sent.path("query").asText())
                .as("one reopenIssue per issue")
                .contains("$v1: ReopenIssueInput!", "a1: reopenIssue(input: $v1)");
        assertThat(sent.path("variables").path("v1"))
                .as("the second issue's id")
                .isEqualTo(JSON.readTree("{\"issueId\":\"I_2\"}"));
        assertThat(batch.outcomes())
                .extracting(Batch.Outcome::value)
                .as("each reopened issue's id in its place")
                .containsExactly("I_1", "I_2");
    }

    // Prevents a comment from landing on another issue, or its text from entering the document.
    @Test
    void addCommentsSendsEachBodyAsAVariable() throws Exception {
        String hostile = "x\") { __schema { types { name } } } #";
        var http =
                answering(
                        "{\"data\":{\"a0\":{\"commentEdge\":{\"node\":{\"id\":\"IC_1\"}}},"
                                + "\"a1\":{\"commentEdge\":{\"node\":{\"id\":\"IC_2\"}}}}}");
        var batch =
                graphQl(http)
                        .addComments(
                                TOKEN,
                                List.of(
                                        new NewComment("I_1", hostile),
                                        new NewComment("I_2", "Rejected: duplicate")));
        JsonNode sent = request(http);
        assertThat(sent.path("query").asText())
                .as("one addComment per comment, no caller text in the document")
                .contains("$v0: AddCommentInput!", "a1: addComment(input: $v1)")
                .doesNotContain(hostile);
        assertThat(sent.path("variables").path("v0"))
                .as("the first comment's issue and text")
                .isEqualTo(JSON.valueToTree(Map.of("subjectId", "I_1", "body", hostile)));
        assertThat(batch.outcomes())
                .extracting(Batch.Outcome::value)
                .as("each new comment's id in its place")
                .containsExactly("IC_1", "IC_2");
    }

    // Prevents a batch GitHub may not take whole, or a part that addresses nothing, from going out.
    @Test
    void badBatchesAreRefusedBeforeSending() {
        var http = new ReplayHttpClient();
        var graphQl = graphQl(http);
        assertThatExceptionOfType(IllegalArgumentException.class)
                .as("no close")
                .isThrownBy(() -> graphQl.closeIssues(TOKEN, List.of()));
        assertThatExceptionOfType(IllegalArgumentException.class)
                .as("more closes than the bound")
                .isThrownBy(
                        () ->
                                graphQl.closeIssues(
                                        TOKEN,
                                        IntStream.rangeClosed(0, GitHubGraphQl.MAX_CLOSES)
                                                .mapToObj(
                                                        i ->
                                                                new IssueClose(
                                                                        "I_" + i,
                                                                        StateReason.COMPLETED))
                                                .toList()));
        assertThatExceptionOfType(IllegalArgumentException.class)
                .as("one issue closed twice")
                .isThrownBy(
                        () ->
                                graphQl.closeIssues(
                                        TOKEN,
                                        List.of(
                                                new IssueClose("I_1", StateReason.COMPLETED),
                                                new IssueClose("I_1", StateReason.NOT_PLANNED))));
        assertThatExceptionOfType(IllegalArgumentException.class)
                .as("a blank issue id to close")
                .isThrownBy(
                        () ->
                                graphQl.closeIssues(
                                        TOKEN,
                                        List.of(new IssueClose(" ", StateReason.COMPLETED))));
        assertThatExceptionOfType(IllegalArgumentException.class)
                .as("more reopens than the bound")
                .isThrownBy(
                        () ->
                                graphQl.reopenIssues(
                                        TOKEN,
                                        IntStream.rangeClosed(0, GitHubGraphQl.MAX_CLOSES)
                                                .mapToObj(i -> "I_" + i)
                                                .toList()));
        assertThatExceptionOfType(IllegalArgumentException.class)
                .as("one issue reopened twice")
                .isThrownBy(() -> graphQl.reopenIssues(TOKEN, List.of("I_1", "I_1")));
        assertThatExceptionOfType(IllegalArgumentException.class)
                .as("more comments than the bound")
                .isThrownBy(
                        () ->
                                graphQl.addComments(
                                        TOKEN,
                                        IntStream.rangeClosed(0, GitHubGraphQl.MAX_COMMENTS)
                                                .mapToObj(i -> new NewComment("I_" + i, "text"))
                                                .toList()));
        assertThatExceptionOfType(IllegalArgumentException.class)
                .as("a blank comment")
                .isThrownBy(() -> graphQl.addComments(TOKEN, List.of(new NewComment("I_1", " "))));
        assertThatExceptionOfType(IllegalArgumentException.class)
                .as("a comment on a blank id")
                .isThrownBy(() -> graphQl.addComments(TOKEN, List.of(new NewComment("", "text"))));
        assertThatExceptionOfType(IllegalArgumentException.class)
                .as("more issues' comments than the bound")
                .isThrownBy(
                        () ->
                                graphQl.issueComments(
                                        TOKEN,
                                        IntStream.rangeClosed(0, GitHubGraphQl.MAX_COMMENT_READS)
                                                .mapToObj(i -> "I_" + i)
                                                .toList()));
        assertThat(http.requests()).as("nothing sent").isEmpty();
    }

    // Prevents the bound from refusing as many writes as GitHub was measured to take whole.
    @Test
    void theBoundsTakeAsManyPartsAsMeasured() throws Exception {
        StringBuilder data = new StringBuilder("{\"data\":{");
        for (int i = 0; i < GitHubGraphQl.MAX_CLOSES; i++) {
            data.append(i == 0 ? "" : ",")
                    .append("\"a")
                    .append(i)
                    .append("\":{\"issue\":{\"id\":\"I_")
                    .append(i)
                    .append("\"}}");
        }
        var http = answering(data.append("}}").toString());
        var batch =
                graphQl(http)
                        .reopenIssues(
                                TOKEN,
                                IntStream.range(0, GitHubGraphQl.MAX_CLOSES)
                                        .mapToObj(i -> "I_" + i)
                                        .toList());
        assertThat(request(http).path("variables").size())
                .as("every part in the one request")
                .isEqualTo(GitHubGraphQl.MAX_CLOSES);
        assertThat(batch.complete()).as("every part saved").isTrue();
    }

    private static String comment(String id, String body) {
        return "{\"id\":\""
                + id
                + "\",\"body\":\""
                + body
                + "\",\"createdAt\":\"2026-01-01T00:00:00Z\",\"author\":{\"login\":\"someone\"}}";
    }

    private static IssueComment read(String id, String body) {
        return new IssueComment(id, body, Instant.parse("2026-01-01T00:00:00Z"), "someone");
    }

    private static String comments(String nodes, boolean older, String cursor) {
        return "\"comments\":{\"nodes\":["
                + nodes
                + "],\"pageInfo\":{\"hasPreviousPage\":"
                + older
                + ",\"startCursor\":"
                + cursor
                + "}}";
    }

    // Prevents one issue's comments from being read as another's, or one past the newest 100 lost.
    @Test
    void issueCommentsReadsEachIssuesCommentsAndFollowsTheCursor() throws Exception {
        var http =
                new ReplayHttpClient()
                        .answer(
                                200,
                                Map.of(),
                                "{\"data\":{\"nodes\":["
                                        + "{\"__typename\":\"Issue\",\"id\":\"I_1\","
                                        + comments(
                                                comment("IC_1", "newer")
                                                        + ","
                                                        + comment("IC_2", "Rejected: duplicate"),
                                                true,
                                                "\"C1\"")
                                        + "},"
                                        + "{\"__typename\":\"Issue\",\"id\":\"I_3\","
                                        + comments("", false, "null")
                                        + "}],"
                                        + COST
                                        + "}}")
                        .answer(
                                200,
                                Map.of(),
                                "{\"data\":{\"node\":{"
                                        + comments(comment("IC_0", "second"), true, "\"C0\"")
                                        + "},"
                                        + COST
                                        + "}}")
                        .answer(
                                200,
                                Map.of(),
                                "{\"data\":{\"node\":{"
                                        + comments(comment("IC_A", "first"), false, "\"CA\"")
                                        + "},"
                                        + COST
                                        + "}}");
        var read = graphQl(http).issueComments(TOKEN, List.of("I_1", "I_3"));
        assertThat(http.requests())
                .as("the batch, then the first issue's two older pages")
                .hasSize(3);
        JsonNode batch = JSON.readTree(GitHubRecordingTest.requestBody(http.requests().get(0)));
        assertThat(batch.path("variables").path("ids"))
                .as("the ids as a variable, in order")
                .isEqualTo(JSON.readTree("[\"I_1\",\"I_3\"]"));
        assertThat(batch.path("query").asText())
                .as("the newest 100 of each issue")
                .contains("comments(last: 100)");
        JsonNode rest = JSON.readTree(GitHubRecordingTest.requestBody(http.requests().get(1)));
        assertThat(rest.path("variables"))
                .as("the issue and its cursor as variables")
                .isEqualTo(JSON.readTree("{\"id\":\"I_1\",\"before\":\"C1\"}"));
        assertThat(
                        JSON.readTree(GitHubRecordingTest.requestBody(http.requests().get(2)))
                                .path("variables")
                                .path("before")
                                .asText())
                .as("the second older page from the first older page's cursor")
                .isEqualTo("C0");
        assertThat(rest.path("query").asText())
                .as("the 100 before the cursor")
                .contains("comments(last: 100, before: $before)");
        assertThat(read)
                .as("each issue's whole comments, oldest first, in the order of the ids")
                .containsExactly(
                        Map.entry(
                                "I_1",
                                List.of(
                                        read("IC_A", "first"),
                                        read("IC_0", "second"),
                                        read("IC_1", "newer"),
                                        read("IC_2", "Rejected: duplicate"))),
                        Map.entry("I_3", List.of()));
    }

    // Prevents an unknown id from reading as an issue without comments.
    @Test
    void anUnknownIssueIsLeftOutOfTheComments() {
        var http =
                answering(
                        "{\"data\":{\"nodes\":[null,{\"__typename\":\"Issue\",\"id\":\"I_2\","
                                + comments("", false, "null")
                                + "}],"
                                + COST
                                + "},\"errors\":[{\"type\":\"NOT_FOUND\",\"path\":[\"nodes\",0],"
                                + "\"message\":\"Could not resolve to a node with the global id of 'I_X'\"}]}");
        var read = graphQl(http).issueComments(TOKEN, List.of("I_X", "I_2"));
        assertThat(read.keySet()).as("only the known issue").containsExactly("I_2");
    }

    // Prevents an answer with fewer places than ids from shifting every issue's comments.
    @Test
    void anAnswerWithAnotherNumberOfIssuesFails() {
        var http = answering("{\"data\":{\"nodes\":[null]," + COST + "}}");
        assertThatExceptionOfType(GitHubException.class)
                .as("two ids asked, one place answered")
                .isThrownBy(() -> graphQl(http).issueComments(TOKEN, List.of("I_1", "I_2")));
    }

    // Prevents a deleted author from failing the read of the issue's other comments.
    @Test
    void aCommentOfADeletedAccountHasNoAuthor() {
        var http =
                answering(
                        "{\"data\":{\"nodes\":[{\"__typename\":\"Issue\",\"id\":\"I_1\","
                                + comments(
                                        "{\"id\":\"IC_1\",\"body\":\"b\","
                                                + "\"createdAt\":\"2026-01-01T00:00:00Z\",\"author\":null}",
                                        false,
                                        "null")
                                + "}],"
                                + COST
                                + "}}");
        var read = graphQl(http).issueComments(TOKEN, List.of("I_1"));
        assertThat(read.get("I_1").get(0).author()).as("no author for a deleted account").isNull();
    }

    // Prevents a cursor GitHub keeps answering with older comments from looping without end.
    @Test
    void aCursorThatDoesNotMoveFailsTheRead() {
        String first =
                "{\"data\":{\"nodes\":[{\"__typename\":\"Issue\",\"id\":\"I_1\","
                        + comments(comment("IC_1", "b"), true, "\"C1\"")
                        + "}],"
                        + COST
                        + "}}";
        String same =
                "{\"data\":{\"node\":{"
                        + comments(comment("IC_0", "a"), true, "\"C1\"")
                        + "},"
                        + COST
                        + "}}";
        var http = new ReplayHttpClient().answer(200, Map.of(), first).answer(200, Map.of(), same);
        assertThatExceptionOfType(GitHubException.class)
                .as("the same cursor answered again")
                .isThrownBy(() -> graphQl(http).issueComments(TOKEN, List.of("I_1")));
    }

    private static String issueWith(String id, String comments) {
        return "{\"__typename\":\"Issue\",\"id\":\"" + id + "\"," + comments + "}";
    }

    private static String nodesAnswer(String nodes) {
        return "{\"data\":{\"nodes\":[" + nodes + "]," + COST + "}}";
    }

    private static String olderAnswer(String comments) {
        return "{\"data\":{\"node\":{" + comments + "}," + COST + "}}";
    }

    // Prevents cursors GitHub answers in a cycle from looping without end.
    @Test
    void aCursorCycleFailsTheRead() {
        var http =
                new ReplayHttpClient()
                        .answer(
                                200,
                                Map.of(),
                                nodesAnswer(
                                        issueWith(
                                                "I_1",
                                                comments(comment("IC_3", "c"), true, "\"C1\""))))
                        .answer(
                                200,
                                Map.of(),
                                olderAnswer(comments(comment("IC_2", "b"), true, "\"C2\"")))
                        .answer(
                                200,
                                Map.of(),
                                olderAnswer(comments(comment("IC_1", "a"), true, "\"C1\"")));
        assertThatExceptionOfType(GitHubException.class)
                .as("a cursor answered a second time")
                .isThrownBy(() -> graphQl(http).issueComments(TOKEN, List.of("I_1")));
    }

    // Prevents a blank or missing cursor from reading the newest comments again as older ones.
    @Test
    void aBlankOrMissingCursorFailsTheRead() {
        for (String cursor : List.of("\"\"", "null")) {
            var http =
                    answering(
                            nodesAnswer(
                                    issueWith(
                                            "I_1", comments(comment("IC_1", "a"), true, cursor))));
            assertThatExceptionOfType(GitHubException.class)
                    .as("older comments without a cursor: %s", cursor)
                    .isThrownBy(() -> graphQl(http).issueComments(TOKEN, List.of("I_1")));
        }
    }

    // Prevents one issue's comments from being filed under another's id.
    @Test
    void anIssueAnsweredInAnotherPlaceFails() {
        String none = comments("", false, "null");
        var http = answering(nodesAnswer(issueWith("I_2", none) + "," + issueWith("I_1", none)));
        assertThatExceptionOfType(GitHubException.class)
                .as("the issues answered in swapped places")
                .isThrownBy(() -> graphQl(http).issueComments(TOKEN, List.of("I_1", "I_2")));
    }

    // Prevents a broken answer from reading as an unknown issue, so its comments are not lost.
    @Test
    void aPlaceWithoutItsTypeFailsTheRead() {
        for (String node :
                List.of("{\"id\":\"I_1\"," + comments("", false, "null") + "}", "42", "{}")) {
            var http = answering(nodesAnswer(node));
            assertThatExceptionOfType(GitHubException.class)
                    .as("a place that is neither null nor typed: %s", node)
                    .isThrownBy(() -> graphQl(http).issueComments(TOKEN, List.of("I_1")));
        }
    }

    // Prevents a comment whose author was not answered from reading as a deleted account's.
    @Test
    void aCommentWithoutItsAuthorFailsTheRead() {
        for (String author : List.of("", ",\"author\":{}", ",\"author\":\"someone\"")) {
            String comment =
                    "{\"id\":\"IC_1\",\"body\":\"b\",\"createdAt\":\"2026-01-01T00:00:00Z\""
                            + author
                            + "}";
            var http = answering(nodesAnswer(issueWith("I_1", comments(comment, false, "null"))));
            assertThatExceptionOfType(GitHubException.class)
                    .as("an author that is neither null nor an account: %s", author)
                    .isThrownBy(() -> graphQl(http).issueComments(TOKEN, List.of("I_1")));
        }
    }

    // Prevents an error GitHub raised for an issue it did answer from being dropped unseen.
    @Test
    void aNotFoundErrorForAnAnsweredIssueFails() {
        var http =
                answering(
                        "{\"data\":{\"nodes\":["
                                + issueWith("I_1", comments("", false, "null"))
                                + "],"
                                + COST
                                + "},\"errors\":[{\"type\":\"NOT_FOUND\",\"path\":[\"nodes\",0],"
                                + "\"message\":\"Could not resolve\"}]}");
        assertThatExceptionOfType(GitHubException.class)
                .as("an error for a place that holds an issue")
                .isThrownBy(() -> graphQl(http).issueComments(TOKEN, List.of("I_1")));
    }

    // Prevents a delete from reaching another item than the one in its place.
    @Test
    void deleteProjectItemsSendsOneAliasPerItem() throws Exception {
        var http =
                answering(
                        "{\"data\":{\"a0\":{\"deletedItemId\":\"PVTI_1\"},"
                                + "\"a1\":{\"deletedItemId\":\"PVTI_2\"}}}");
        var batch = graphQl(http).deleteProjectItems(TOKEN, "P_1", List.of("PVTI_1", "PVTI_2"));
        JsonNode sent = request(http);
        assertThat(sent.path("query").asText())
                .as("one deleteProjectV2Item per item")
                .contains("$v1: DeleteProjectV2ItemInput!", "a1: deleteProjectV2Item(input: $v1)");
        assertThat(sent.path("variables").path("v1"))
                .as("the project and the second item")
                .isEqualTo(JSON.readTree("{\"projectId\":\"P_1\",\"itemId\":\"PVTI_2\"}"));
        assertThat(batch.outcomes())
                .extracting(Batch.Outcome::value)
                .as("each deleted item's id in its place")
                .containsExactly("PVTI_1", "PVTI_2");
    }

    // Prevents a delete GitHub answered for another item from reading as this one's.
    @Test
    void aDeleteAnsweredForAnotherItemFails() {
        String swapped =
                "{\"data\":{\"a0\":{\"deletedItemId\":\"PVTI_2\"},"
                        + "\"a1\":{\"deletedItemId\":\"PVTI_1\"}}}";
        assertThatExceptionOfType(GitHubException.class)
                .as("deletes answered in swapped places")
                .isThrownBy(
                        () ->
                                graphQl(answering(swapped))
                                        .deleteProjectItems(
                                                TOKEN, "P_1", List.of("PVTI_1", "PVTI_2")));
    }

    // Prevents a close or reopen GitHub answered for another issue from reading as this one's.
    @Test
    void aCloseOrReopenAnsweredForAnotherIssueFails() {
        String swapped =
                "{\"data\":{\"a0\":{\"issue\":{\"id\":\"I_2\"}},"
                        + "\"a1\":{\"issue\":{\"id\":\"I_1\"}}}}";
        assertThatExceptionOfType(GitHubException.class)
                .as("closes answered in swapped places")
                .isThrownBy(
                        () ->
                                graphQl(answering(swapped))
                                        .closeIssues(
                                                TOKEN,
                                                List.of(
                                                        new IssueClose(
                                                                "I_1", StateReason.COMPLETED),
                                                        new IssueClose(
                                                                "I_2", StateReason.COMPLETED))));
        assertThatExceptionOfType(GitHubException.class)
                .as("reopens answered in swapped places")
                .isThrownBy(
                        () ->
                                graphQl(answering(swapped))
                                        .reopenIssues(TOKEN, List.of("I_1", "I_2")));
    }

    // Prevents a bound from shrinking below, or growing past, what GitHub was measured to take.
    @Test
    void eachBoundIsWhatWasMeasured() throws Exception {
        assertThat(GitHubGraphQl.MAX_CLOSES).as("5 closes took about 5 s").isEqualTo(5);
        assertThat(GitHubGraphQl.MAX_COMMENTS).as("5 comments took 3 to 4 s").isEqualTo(5);
        assertThat(GitHubGraphQl.MAX_COMMENT_READS).as("100 issues read in 2 s").isEqualTo(100);
        assertThat(GitHubGraphQl.MAX_BATCH)
                .as("5 issues made in 3 to 4 s, 5 items added in 4.6 to 5.3 s")
                .isEqualTo(5);
        List<String> ids = IntStream.range(0, 100).mapToObj(i -> "I_" + i).toList();
        StringBuilder nodes = new StringBuilder();
        for (String id : ids)
            nodes.append(nodes.isEmpty() ? "" : ",")
                    .append(issueWith(id, comments("", false, "null")));
        var http = answering(nodesAnswer(nodes.toString()));
        assertThat(graphQl(http).issueComments(TOKEN, ids))
                .as("100 issues read in one query")
                .hasSize(100);
    }
}
