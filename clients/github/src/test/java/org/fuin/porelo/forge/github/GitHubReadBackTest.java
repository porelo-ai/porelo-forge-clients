package org.fuin.porelo.forge.github;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.forge.github.GitHubGraphQl.FieldValue;
import org.fuin.porelo.forge.github.GitHubGraphQl.ItemChange;
import org.fuin.porelo.forge.github.replay.ReplayHttpClient;
import org.fuin.porelo.forge.http.Http;
import org.fuin.porelo.forge.http.HttpObserver;
import org.junit.jupiter.api.Test;

/** Changes whose parts read back the item they changed: what the request asks, how it reads. */
class GitHubReadBackTest {
    private static final URI BASE = URI.create("https://api.github.com/");
    private static final String TOKEN = "synthetic-access-token";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String PROJECT = "PVT_1";

    private static GitHubGraphQl graphQl(ReplayHttpClient http) {
        return new GitHubGraphQl(BASE, new Http(http, HttpObserver.NONE), Strictness.STRICT);
    }

    /** The first item of GitHub's recorded page of items, as the read-back's item answers it. */
    private static ObjectNode recordedItem() throws Exception {
        JsonNode recording = GitHubRecordingTest.recording("projectItems");
        JsonNode body = recording.path("body");
        if (body.isTextual()) body = JSON.readTree(body.asText());
        return (ObjectNode)
                body.path("data")
                        .path("organization")
                        .path("projectV2")
                        .path("items")
                        .path("nodes")
                        .path(0)
                        .deepCopy();
    }

    private static ObjectNode withProject(
            ObjectNode item, @org.jspecify.annotations.Nullable String id, String updatedAt) {
        ObjectNode copy = item.deepCopy();
        ObjectNode project = copy.putObject("project");
        if (id != null) project.put("id", id);
        project.put("updatedAt", updatedAt);
        return copy;
    }

    // Prevents a part from asking for less than the page of items reads, so the caller's mapper
    // fails on it, or for the item on a payload field the mutation does not have.
    @Test
    void eachPayloadAsksForTheItemAsThePageOfItemsSelectsIt() throws Exception {
        // Refused as a fault of the document, which GitHub names by a code, so nothing ran and
        // the call goes on to the second request.
        String refused =
                "{\"errors\":[{\"extensions\":{\"code\":\"argumentLiteralsIncompatible\"},"
                        + "\"message\":\"the document is what is checked\"}]}";
        var http =
                new ReplayHttpClient()
                        .answer(200, Map.of(), refused)
                        .answer(200, Map.of(), refused);

        graphQl(http)
                .changeIssuesReadBack(
                        TOKEN,
                        PROJECT,
                        List.of(
                                new ItemChange.Value(FieldValue.number("PVTI_1", "F_1", 3)),
                                new ItemChange.Close("I_1", GitHubGraphQl.StateReason.COMPLETED),
                                new ItemChange.AddSub("I_2", "I_3", false),
                                new ItemChange.Assignees("I_4", List.of("someone")),
                                // Past the weight with its read-back, so the second request's.
                                new ItemChange.AddToBoard("I_5"),
                                new ItemChange.Comment("I_6", "echo marker"),
                                new ItemChange.Position("PVTI_2", null)));

        assertThat(http.requests()).as("the parts past the weight go on").hasSize(2);
        JsonNode sent = JSON.readTree(GitHubRecordingTest.requestBody(http.requests().get(0)));
        String query = sent.path("query").asText();
        String second =
                JSON.readTree(GitHubRecordingTest.requestBody(http.requests().get(1)))
                        .path("query")
                        .asText();
        String item = ProjectBoard.ITEM;
        String issue =
                "id projectItems(first: 20) { nodes { " + item + " project { id updatedAt } } }";
        assertThat(query)
                .as("the item selection in each payload that reads back")
                .contains(
                        "a0: updateProjectV2ItemFieldValue(input: $v0) { projectV2Item { "
                                + item
                                + " project { updatedAt } } }",
                        "a1: closeIssue(input: $v1) { issue { " + issue + " } }",
                        "a2: addSubIssue(input: $v2) { issue { id } subIssue { " + issue + " } }",
                        "a3: replaceActorsForAssignable(input: $v3) { assignable { ... on Issue { "
                                + issue
                                + " } } }")
                .contains("$labels: Int!, $subIssues: Int!, $blockedBy: Int!, $fieldValues: Int!");
        assertThat(second)
                .as("an add reads its item back, a comment and a place nothing")
                .contains(
                        "a0: addProjectV2ItemById(input: $v0) { item { "
                                + item
                                + " project { updatedAt } } }",
                        "a1: addComment(input: $v1) { commentEdge { node { id } } }",
                        "a2: updateProjectV2ItemPosition(input: $v2) { clientMutationId }");
        assertThat(ProjectBoard.PROJECT_ITEMS)
                .as("the page of items selects the same item")
                .contains("nodes { " + item + " } ");
        assertThat(sent.path("variables").path("fieldValues").asInt())
                .as("the nested lists' sizes travel as variables")
                .isEqualTo(GitHubGraphQl.ItemLimits.DEFAULT.fieldValues());

        var others =
                new ReplayHttpClient()
                        .otherwise(request -> new ReplayHttpClient.Answer(200, Map.of(), refused));
        graphQl(others)
                .changeIssuesReadBack(
                        TOKEN,
                        PROJECT,
                        List.of(
                                new ItemChange.Labels("I_10", List.of("LA_1")),
                                new ItemChange.IssueType("I_11", null),
                                new ItemChange.Text("I_12", "a title", null),
                                new ItemChange.Reopen("I_13"),
                                new ItemChange.AddBlocker("I_14", "I_15"),
                                new ItemChange.RemoveBlocker("I_16", "I_17"),
                                new ItemChange.RemoveSub("I_18", "I_19"),
                                new ItemChange.SubOrder("I_20", "I_21", "I_22", null)));
        StringBuilder all = new StringBuilder();
        for (var request : others.requests())
            all.append(
                            JSON.readTree(GitHubRecordingTest.requestBody(request))
                                    .path("query")
                                    .asText())
                    .append('\n');
        String onIssue = "issue { " + issue + " }";
        assertThat(all.toString())
                .as("every other kind asks for the item in its payload")
                .containsPattern(payload("updateIssueIssueType", onIssue))
                .containsPattern(payload("reopenIssue", onIssue))
                .containsPattern(payload("addBlockedBy", onIssue))
                .containsPattern(payload("removeBlockedBy", onIssue))
                .containsPattern(
                        payload("removeSubIssue", "issue { id } subIssue { " + issue + " }"))
                .containsPattern(payload("reprioritizeSubIssue", onIssue));
        assertThat(
                        java.util.regex.Pattern.compile(payload("updateIssue", onIssue))
                                .matcher(all)
                                .results()
                                .count())
                .as("a label change and a text change each ask for the item")
                .isEqualTo(2);
    }

    /** A pattern of one aliased payload of a field, asking for exactly this selection. */
    private static String payload(String field, String selection) {
        return "a\\d+: "
                + java.util.regex.Pattern.quote(field + "(input: $v")
                + "\\d+"
                + java.util.regex.Pattern.quote(") { " + selection + " }");
    }

    // Prevents an error deep in a part's read-back from reading as refused, although its write
    // ran and its payload came back: only an error on the part itself, or on a part answered
    // null, says nothing ran.
    @Test
    void anErrorInsideAnAnsweredPayloadReadsAsUnknown() throws Exception {
        ObjectNode data = JSON.createObjectNode();
        ObjectNode answered = data.putObject("a0").putObject("issue");
        answered.put("id", "I_1");
        answered.putNull("projectItems");
        data.putNull("a1");
        data.putNull("a2");
        ObjectNode saved = data.putObject("a3").putObject("issue");
        saved.put("id", "I_4");
        saved.putObject("projectItems").putArray("nodes");
        String errors =
                "[{\"path\":[\"a0\",\"issue\",\"projectItems\"],\"message\":\"deep\"},"
                        + "{\"path\":[\"a1\"],\"message\":\"on the part\"},"
                        + "{\"path\":[\"a2\",\"issue\"],\"message\":\"deep, part null\"}]";
        var http =
                new ReplayHttpClient()
                        .answer(
                                200,
                                Map.of(),
                                "{\"data\":"
                                        + JSON.writeValueAsString(data)
                                        + ",\"errors\":"
                                        + errors
                                        + "}");

        var outcomes =
                graphQl(http)
                        .changeIssuesReadBack(
                                TOKEN,
                                PROJECT,
                                java.util.stream.IntStream.rangeClosed(1, 4)
                                        .<ItemChange>mapToObj(
                                                index ->
                                                        new ItemChange.Labels(
                                                                "I_" + index, List.of("LA_1")))
                                        .toList())
                        .batch()
                        .outcomes();

        assertThat(outcomes)
                .extracting(Batch.Outcome::kind)
                .containsExactly(
                        Batch.Kind.UNKNOWN,
                        Batch.Kind.REFUSED,
                        Batch.Kind.REFUSED,
                        Batch.Kind.SAVED);
        assertThat(outcomes.get(0).error()).contains("deep");
    }

    // Prevents a sub-issue's read-back from reading the item of another sub-issue than the one
    // the change named.
    @Test
    void aSubIssueAnsweredForAnotherIssueIsNotRead() throws Exception {
        ObjectNode data = JSON.createObjectNode();
        ObjectNode part = data.putObject("a0");
        part.putObject("issue").put("id", "I_2");
        ObjectNode sub = part.putObject("subIssue");
        sub.put("id", "I_9");
        sub.putObject("projectItems").putArray("nodes");
        String answer = JSON.writeValueAsString(Map.of("data", data));

        for (ItemChange change :
                List.<ItemChange>of(
                        new ItemChange.AddSub("I_2", "I_3", false),
                        new ItemChange.RemoveSub("I_2", "I_3"))) {
            var http = new ReplayHttpClient().answer(200, Map.of(), answer);

            var outcome =
                    graphQl(http)
                            .changeIssuesReadBack(TOKEN, PROJECT, List.of(change))
                            .batch()
                            .outcomes()
                            .get(0);

            assertThat(outcome.kind()).as("%s", change).isEqualTo(Batch.Kind.UNKNOWN);
            assertThat(outcome.error()).as("%s", change).contains("subIssue.id");
        }
    }

    // Prevents a read-back from reading another project's item, a recorded item from failing the
    // page's mapper, or an issue off the board, a comment or a part answered without its payload
    // from reading as an item or as refused.
    @Test
    void aSavedPartReadsTheItemOnTheProject() throws Exception {
        ObjectNode recorded = recordedItem();
        ObjectNode data = JSON.createObjectNode();
        data.putObject("a0")
                .set("projectV2Item", withProject(recorded, null, "2026-12-09T05:12:45Z"));
        ObjectNode issue = data.putObject("a1").putObject("issue");
        issue.put("id", "I_1");
        var nodes = issue.putObject("projectItems").putArray("nodes");
        nodes.add(withProject(recorded, "PVT_OTHER", "2026-12-09T06:00:00Z"));
        nodes.add(withProject(recorded, PROJECT, "2026-12-09T05:12:50Z"));
        ObjectNode off = data.putObject("a2").putObject("issue");
        off.put("id", "I_2");
        off.putObject("projectItems").putArray("nodes");
        data.putObject("a3").putObject("commentEdge").putObject("node").put("id", "IC_1");
        data.putObject("a4").putNull("issue");
        var http =
                new ReplayHttpClient()
                        .answer(200, Map.of(), JSON.writeValueAsString(Map.of("data", data)));

        var written =
                graphQl(http)
                        .changeIssuesReadBack(
                                TOKEN,
                                PROJECT,
                                List.of(
                                        new ItemChange.Value(
                                                FieldValue.number(
                                                        recorded.path("id").asText(), "F_1", 3)),
                                        new ItemChange.Reopen("I_1"),
                                        new ItemChange.Text("I_2", "a title", null),
                                        new ItemChange.Comment("I_1", "echo marker"),
                                        new ItemChange.Close(
                                                "I_4", GitHubGraphQl.StateReason.NOT_PLANNED)));

        var outcomes = written.batch().outcomes();
        assertThat(outcomes)
                .extracting(Batch.Outcome::kind)
                .containsExactly(
                        Batch.Kind.SAVED,
                        Batch.Kind.SAVED,
                        Batch.Kind.SAVED,
                        Batch.Kind.SAVED,
                        Batch.Kind.UNKNOWN);
        var expected = ProjectBoard.projectItem(recorded);
        assertThat(outcomes.get(0).value()).as("the page's own mapper").isEqualTo(expected);
        assertThat(outcomes.get(1).value()).as("the item on the project asked").isEqualTo(expected);
        assertThat(outcomes.get(2).value()).as("an issue on no item of the project").isNull();
        assertThat(outcomes.get(3).value()).as("a comment reads nothing back").isNull();
        assertThat(outcomes.get(4).error()).as("no payload, no guess").isNotNull();
        assertThat(written.projectUpdatedAt())
                .as("the latest time of the project asked, not of another project")
                .isEqualTo(Instant.parse("2026-12-09T05:12:50Z"));
    }

    // Prevents one part's unreadable read-back from throwing away the items the parts beside it
    // read back, or from stopping the requests after it, so a caller reads its whole board again.
    @Test
    void aPartThatCannotBeReadLeavesTheOthersTheirItems() throws Exception {
        ObjectNode recorded = recordedItem();
        ObjectNode broken = withProject(recorded, null, "2026-12-09T09:00:00Z");
        broken.put("id", "PVTI_1");
        broken.remove("updatedAt");
        ObjectNode data = JSON.createObjectNode();
        List<ItemChange> changes = new java.util.ArrayList<>();
        for (int index = 0; index < 5; index++) {
            ObjectNode item = withProject(recorded, null, "2026-12-09T05:12:4" + index + "Z");
            item.put("id", "PVTI_" + index);
            data.putObject("a" + index).set("projectV2Item", index == 1 ? broken : item);
            changes.add(new ItemChange.Value(FieldValue.number("PVTI_" + index, "F_1", index)));
        }
        ObjectNode next = JSON.createObjectNode();
        ObjectNode last = withProject(recorded, null, "2026-12-09T05:12:40Z");
        last.put("id", "PVTI_5");
        next.putObject("a0").set("projectV2Item", last);
        changes.add(new ItemChange.Value(FieldValue.number("PVTI_5", "F_1", 5)));
        var http =
                new ReplayHttpClient()
                        .answer(200, Map.of(), JSON.writeValueAsString(Map.of("data", data)))
                        .answer(200, Map.of(), JSON.writeValueAsString(Map.of("data", next)));

        var written = graphQl(http).changeIssuesReadBack(TOKEN, PROJECT, changes);

        var outcomes = written.batch().outcomes();
        assertThat(http.requests()).as("the request after it is sent").hasSize(2);
        assertThat(outcomes)
                .extracting(Batch.Outcome::kind)
                .containsExactly(
                        Batch.Kind.SAVED,
                        Batch.Kind.UNKNOWN,
                        Batch.Kind.SAVED,
                        Batch.Kind.SAVED,
                        Batch.Kind.SAVED,
                        Batch.Kind.SAVED);
        assertThat(outcomes.get(0).value().id()).as("the part before it").isEqualTo("PVTI_0");
        assertThat(outcomes.get(2).value().id()).as("the part after it").isEqualTo("PVTI_2");
        assertThat(outcomes.get(1).error())
                .as("the field, and no value of the answer")
                .isEqualTo("GitHub's GraphQL answer could not be read: updatedAt");
        assertThat(written.projectUpdatedAt())
                .as("the unread part gives no time")
                .isEqualTo(Instant.parse("2026-12-09T05:12:44Z"));
    }

    // Prevents the read-back from leaving requests as heavy as GitHub cuts: each part that reads
    // back weighs what reading it back was measured to take, a comment and a place nothing.
    @Test
    void aPartThatReadsBackWeighsWhatItsReadBackTook() {
        List<ItemChange> values =
                java.util.stream.IntStream.range(0, 8)
                        .<ItemChange>mapToObj(
                                index ->
                                        new ItemChange.Value(
                                                FieldValue.number("PVTI_" + index, "F", index)))
                        .toList();
        assertThat(GitHubGraphQl.requests(values, false)).extracting(List::size).containsExactly(8);
        assertThat(GitHubGraphQl.requests(values, true))
                .extracting(List::size)
                .as("8 values weigh 80 with their read-backs, 5 of them 50")
                .containsExactly(5, 3);
        assertThat(
                        GitHubGraphQl.weight(
                                List.of(
                                        new ItemChange.Comment("I_1", "a"),
                                        new ItemChange.Position("PVTI_1", null)),
                                true))
                .isEqualTo(
                        GitHubGraphQl.weight(
                                List.of(
                                        new ItemChange.Comment("I_1", "a"),
                                        new ItemChange.Position("PVTI_1", null))));
    }
}
