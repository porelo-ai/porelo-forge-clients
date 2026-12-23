package org.fuin.porelo.forge.github;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import org.fuin.porelo.forge.github.GitHubGraphQl.FieldValue;
import org.fuin.porelo.forge.github.GitHubGraphQl.ItemChange;
import org.fuin.porelo.forge.github.GitHubGraphQl.ItemChange.AddBlocker;
import org.fuin.porelo.forge.github.GitHubGraphQl.ItemChange.AddSub;
import org.fuin.porelo.forge.github.GitHubGraphQl.ItemChange.RemoveBlocker;
import org.fuin.porelo.forge.github.GitHubGraphQl.ItemChange.RemoveSub;
import org.fuin.porelo.forge.github.GitHubGraphQl.ItemChange.Text;
import org.fuin.porelo.forge.github.GitHubGraphQl.ItemChange.Value;
import org.fuin.porelo.forge.github.replay.ReplayHttpClient;
import org.fuin.porelo.forge.http.Http;
import org.fuin.porelo.forge.http.HttpObserver;
import org.junit.jupiter.api.Test;

/**
 * Several changes of a board in one mutation: what the request carries, and how GitHub's recorded
 * answers to each kind of change read, a refused part among saved ones included.
 */
class GitHubItemChangesTest {
    private static final URI BASE = URI.create("https://api.github.com/");
    private static final String TOKEN = "synthetic-access-token";
    private static final ObjectMapper JSON = new ObjectMapper();

    private static final String ISSUE = "I_kwDOWF4WQ88AAAABk-";
    private static final String UNKNOWN = "I_kwDOAAAAAM4AAAAA";

    private static GitHubGraphQl graphQl(ReplayHttpClient http) {
        return new GitHubGraphQl(BASE, new Http(http, HttpObserver.NONE), Strictness.STRICT);
    }

    // Prevents a change from being sent as another kind, with swapped issues, or out of order.
    @Test
    void everyKindOfChangeIsSentAsItsOwnMutationInTheGivenOrder() throws Exception {
        String hostile = "x\") { __schema { types { name } } } #";
        var http =
                new ReplayHttpClient()
                        .answer(
                                200,
                                Map.of(),
                                "{\"data\":{\"a0\":{\"issue\":{\"id\":\"I_1\"}},"
                                        + "\"a1\":{\"projectV2Item\":{\"id\":\"PVTI_1\"}},"
                                        + "\"a2\":{\"projectV2Item\":{\"id\":\"PVTI_1\"}},"
                                        + "\"a3\":{\"issue\":{\"id\":\"I_1\"}},"
                                        + "\"a4\":{\"issue\":{\"id\":\"I_1\"}},"
                                        + "\"a5\":{\"issue\":{\"id\":\"I_4\"}},"
                                        + "\"a6\":{\"issue\":{\"id\":\"I_5\"}},"
                                        + "\"a7\":{\"issue\":{\"id\":\"I_2\"}}}}");
        var batch =
                graphQl(http)
                        .changeItems(
                                TOKEN,
                                "P_1",
                                List.of(
                                        new Text("I_1", hostile, ""),
                                        new Value(FieldValue.number("PVTI_1", "F_RANK", 3)),
                                        new Value(FieldValue.clear("PVTI_1", "F_STATE")),
                                        new AddBlocker("I_1", "I_2"),
                                        new RemoveBlocker("I_1", "I_3"),
                                        new RemoveSub("I_4", "I_1"),
                                        new AddSub("I_5", "I_1", true),
                                        new Text("I_2", null, " body ")));
        assertThat(http.requests()).as("one request").hasSize(1);
        JsonNode sent = JSON.readTree(GitHubRecordingTest.requestBody(http.requests().get(0)));
        assertThat(sent.path("query").asText())
                .as("the whole document, no caller text in it")
                .isEqualTo(
                        "mutation ChangeItems($v0: UpdateIssueInput!,"
                                + " $v1: UpdateProjectV2ItemFieldValueInput!,"
                                + " $v2: ClearProjectV2ItemFieldValueInput!,"
                                + " $v3: AddBlockedByInput!, $v4: RemoveBlockedByInput!,"
                                + " $v5: RemoveSubIssueInput!, $v6: AddSubIssueInput!,"
                                + " $v7: UpdateIssueInput!) {"
                                + " a0: updateIssue(input: $v0) { issue { id } }"
                                + " a1: updateProjectV2ItemFieldValue(input: $v1)"
                                + " { projectV2Item { id } }"
                                + " a2: clearProjectV2ItemFieldValue(input: $v2)"
                                + " { projectV2Item { id } }"
                                + " a3: addBlockedBy(input: $v3) { issue { id } }"
                                + " a4: removeBlockedBy(input: $v4) { issue { id } }"
                                + " a5: removeSubIssue(input: $v5) { issue { id } }"
                                + " a6: addSubIssue(input: $v6) { issue { id } }"
                                + " a7: updateIssue(input: $v7) { issue { id } } }");
        assertThat(sent.path("variables"))
                .as("each change's own input; an empty body clears, a null title stays")
                .isEqualTo(
                        JSON.valueToTree(
                                Map.of(
                                        "v0", Map.of("id", "I_1", "title", hostile, "body", ""),
                                        "v1",
                                                Map.of(
                                                        "projectId",
                                                        "P_1",
                                                        "itemId",
                                                        "PVTI_1",
                                                        "fieldId",
                                                        "F_RANK",
                                                        "value",
                                                        Map.of("number", 3.0)),
                                        "v2",
                                                Map.of(
                                                        "projectId",
                                                        "P_1",
                                                        "itemId",
                                                        "PVTI_1",
                                                        "fieldId",
                                                        "F_STATE"),
                                        "v3", Map.of("issueId", "I_1", "blockingIssueId", "I_2"),
                                        "v4", Map.of("issueId", "I_1", "blockingIssueId", "I_3"),
                                        "v5", Map.of("issueId", "I_4", "subIssueId", "I_1"),
                                        "v6",
                                                Map.of(
                                                        "issueId",
                                                        "I_5",
                                                        "subIssueId",
                                                        "I_1",
                                                        "replaceParent",
                                                        true),
                                        "v7", Map.of("id", "I_2", "body", " body "))));
        assertThat(batch.outcomes())
                .extracting(Batch.Outcome::value)
                .as("the item's id for a value, the issue's for every other, in order")
                .containsExactly("I_1", "PVTI_1", "PVTI_1", "I_1", "I_1", "I_4", "I_5", "I_2");
    }

    // Prevents a new kind of change from being sent as another, with a null that clears left out,
    // or read back from the wrong field of its answer.
    @Test
    void theIssueAndBoardKindsAreSentAndReadAsTheirOwnMutations() throws Exception {
        var http =
                new ReplayHttpClient()
                        .answer(
                                200,
                                Map.of(),
                                "{\"data\":{\"a0\":{\"assignable\":{\"id\":\"I_1\"}},"
                                        + "\"a1\":{\"issue\":{\"id\":\"I_1\"}},"
                                        + "\"a2\":{\"issue\":{\"id\":\"I_1\"}},"
                                        + "\"a3\":{\"issue\":{\"id\":\"I_5\"}},"
                                        + "\"a4\":{\"clientMutationId\":null},"
                                        + "\"a5\":{\"issue\":{\"id\":\"I_2\"}},"
                                        + "\"a6\":{\"issue\":{\"id\":\"I_3\"}}}}")
                        .answer(
                                200,
                                Map.of(),
                                "{\"data\":{\"a0\":{\"commentEdge\":{\"node\":{\"id\":\"IC_1\"}}},"
                                        + "\"a1\":{\"issue\":{\"id\":\"I_5\"}},"
                                        + "\"a2\":{\"clientMutationId\":null},"
                                        + "\"a3\":{\"issue\":{\"id\":\"I_1\"}},"
                                        + "\"a4\":{\"item\":{\"id\":\"PVTI_9\"}}}}");
        var graphQl = graphQl(http);
        var first =
                graphQl.changeItems(
                        TOKEN,
                        "P_1",
                        List.of(
                                new ItemChange.Assignees("I_1", List.of("someone", "other")),
                                new ItemChange.Labels("I_1", List.of()),
                                new ItemChange.IssueType("I_1", null),
                                new ItemChange.SubOrder("I_5", "I_1", "I_6", null),
                                new ItemChange.Position("PVTI_1", null),
                                new ItemChange.Close("I_2", GitHubGraphQl.StateReason.NOT_PLANNED),
                                new ItemChange.Reopen("I_3")));
        var second =
                graphQl.changeItems(
                        TOKEN,
                        "P_1",
                        List.of(
                                new ItemChange.Comment("I_1", "a note"),
                                new ItemChange.SubOrder("I_5", "I_1", null, "I_6"),
                                new ItemChange.Position("PVTI_1", "PVTI_2"),
                                new ItemChange.IssueType("I_1", "IT_1"),
                                new ItemChange.AddToBoard("I_4")));

        JsonNode sent = JSON.readTree(GitHubRecordingTest.requestBody(http.requests().get(0)));
        assertThat(sent.path("query").asText())
                .as("each kind its own mutation, asking only what tells the part saved")
                .isEqualTo(
                        "mutation ChangeItems($v0: ReplaceActorsForAssignableInput!,"
                                + " $v1: UpdateIssueInput!, $v2: UpdateIssueIssueTypeInput!,"
                                + " $v3: ReprioritizeSubIssueInput!,"
                                + " $v4: UpdateProjectV2ItemPositionInput!,"
                                + " $v5: CloseIssueInput!, $v6: ReopenIssueInput!) {"
                                + " a0: replaceActorsForAssignable(input: $v0)"
                                + " { assignable { ... on Issue { id } } }"
                                + " a1: updateIssue(input: $v1) { issue { id } }"
                                + " a2: updateIssueIssueType(input: $v2) { issue { id } }"
                                + " a3: reprioritizeSubIssue(input: $v3) { issue { id } }"
                                + " a4: updateProjectV2ItemPosition(input: $v4) { clientMutationId }"
                                + " a5: closeIssue(input: $v5) { issue { id } }"
                                + " a6: reopenIssue(input: $v6) { issue { id } } }");
        JsonNode variables = sent.path("variables");
        assertThat(variables.path("v0"))
                .as("assignees set by login")
                .isEqualTo(
                        JSON.valueToTree(
                                Map.of(
                                        "assignableId",
                                        "I_1",
                                        "actorLogins",
                                        List.of("someone", "other"))));
        assertThat(variables.path("v1"))
                .as("an empty label list clears them")
                .isEqualTo(JSON.valueToTree(Map.of("id", "I_1", "labelIds", List.of())));
        assertThat(
                        variables.path("v2").has("issueTypeId")
                                && variables.path("v2").path("issueTypeId").isNull())
                .as("a type cleared is sent as an explicit null")
                .isTrue();
        assertThat(variables.path("v3"))
                .isEqualTo(
                        JSON.valueToTree(
                                Map.of("issueId", "I_5", "subIssueId", "I_1", "afterId", "I_6")));
        assertThat(
                        variables.path("v4").has("afterId")
                                && variables.path("v4").path("afterId").isNull())
                .as("an item put first is sent with an explicit null")
                .isTrue();
        assertThat(variables.path("v5"))
                .isEqualTo(
                        JSON.valueToTree(Map.of("issueId", "I_2", "stateReason", "NOT_PLANNED")));
        assertThat(first.outcomes())
                .extracting(Batch.Outcome::value)
                .as("the issue's id, and the moved item's")
                .containsExactly("I_1", "I_1", "I_1", "I_5", "PVTI_1", "I_2", "I_3");

        JsonNode next = JSON.readTree(GitHubRecordingTest.requestBody(http.requests().get(1)));
        assertThat(next.path("variables").path("v0"))
                .isEqualTo(JSON.valueToTree(Map.of("subjectId", "I_1", "body", "a note")));
        assertThat(next.path("variables").path("v1"))
                .isEqualTo(
                        JSON.valueToTree(
                                Map.of("issueId", "I_5", "subIssueId", "I_1", "beforeId", "I_6")));
        assertThat(next.path("variables").path("v2").path("afterId").asText()).isEqualTo("PVTI_2");
        assertThat(next.path("variables").path("v3").path("issueTypeId").asText())
                .isEqualTo("IT_1");
        assertThat(next.path("variables").path("v4"))
                .isEqualTo(JSON.valueToTree(Map.of("projectId", "P_1", "contentId", "I_4")));
        assertThat(second.outcomes())
                .extracting(Batch.Outcome::value)
                .as("the new comment's id first, the new item's last")
                .containsExactly("IC_1", "I_5", "PVTI_1", "I_1", "PVTI_9");
    }

    // Prevents two changes of one issue's state, assignees, labels or type, or of one item's place,
    // from both being sent, and two comments from being refused as one.
    @Test
    void theNewKindsClashOnlyOnTheirOwnTarget() {
        var graphQl = graphQl(new ReplayHttpClient());
        for (List<ItemChange> clash :
                List.<List<ItemChange>>of(
                        List.of(
                                new ItemChange.Close("I_1", GitHubGraphQl.StateReason.COMPLETED),
                                new ItemChange.Reopen("I_1")),
                        List.of(
                                new ItemChange.Labels("I_1", List.of("L_1")),
                                new ItemChange.Labels("I_1", List.of())),
                        List.of(
                                new ItemChange.Assignees("I_1", List.of()),
                                new ItemChange.Assignees("I_1", List.of("someone"))),
                        List.of(
                                new ItemChange.IssueType("I_1", null),
                                new ItemChange.IssueType("I_1", "IT_1")),
                        List.of(
                                new ItemChange.Position("PVTI_1", null),
                                new ItemChange.Position("PVTI_1", "PVTI_2")),
                        List.of(
                                new ItemChange.AddToBoard("I_1"),
                                new ItemChange.AddToBoard("I_1")))) {
            assertThatExceptionOfType(IllegalArgumentException.class)
                    .as("%s", clash)
                    .isThrownBy(() -> graphQl.changeItems(TOKEN, "P_1", clash));
        }
        for (ItemChange bad :
                List.<ItemChange>of(
                        new ItemChange.Labels("I_1", List.of("L_1", "L_1")),
                        new ItemChange.Assignees("I_1", List.of(" ")),
                        new ItemChange.Position("PVTI_1", "PVTI_1"),
                        new ItemChange.SubOrder("I_5", "I_1", "I_1", null),
                        new ItemChange.SubOrder("I_5", "I_1", null, "I_1"),
                        new ItemChange.Comment("I_1", " "))) {
            assertThatExceptionOfType(IllegalArgumentException.class)
                    .as("%s", bad)
                    .isThrownBy(() -> graphQl.changeItems(TOKEN, "P_1", List.of(bad)));
        }
        assertThatExceptionOfType(IllegalArgumentException.class)
                .as("one login in two spellings")
                .isThrownBy(
                        () ->
                                graphQl.changeItems(
                                        TOKEN,
                                        "P_1",
                                        List.of(
                                                new ItemChange.Assignees(
                                                        "I_1", List.of("Someone", "someone")))));
        var http =
                new ReplayHttpClient()
                        .answer(
                                200,
                                Map.of(),
                                "{\"data\":{\"a0\":{\"commentEdge\":{\"node\":{\"id\":\"IC_1\"}}},"
                                        + "\"a1\":{\"commentEdge\":{\"node\":{\"id\":\"IC_2\"}}},"
                                        + "\"a2\":{\"issue\":{\"id\":\"I_1\"}},"
                                        + "\"a3\":{\"issue\":{\"id\":\"I_1\"}}}}");
        assertThat(
                        graphQl(http)
                                .changeItems(
                                        TOKEN,
                                        "P_1",
                                        List.of(
                                                new ItemChange.Comment("I_1", "a"),
                                                new ItemChange.Comment("I_1", "a"),
                                                new Text("I_1", "title", null),
                                                new ItemChange.Labels("I_1", List.of())))
                                .complete())
                .as("two comments are two, and a text beside labels of one issue no clash")
                .isTrue();
        assertThatExceptionOfType(IllegalArgumentException.class)
                .as("a sub-issue placed by neither or both neighbours")
                .isThrownBy(() -> new ItemChange.SubOrder("I_5", "I_1", null, null));
    }

    // Prevents a request heavy enough to pass GitHub's 10 s cut, which applies only part of it:
    // a close takes about a second, so 5 go into one request where 8 values do.
    @Test
    void aRequestHoldsAsManyChangesAsItsWeightAllows() {
        var graphQl = graphQl(new ReplayHttpClient());
        List<ItemChange> closes =
                IntStream.range(0, 6)
                        .<ItemChange>mapToObj(
                                index ->
                                        new ItemChange.Close(
                                                "I_" + index, GitHubGraphQl.StateReason.COMPLETED))
                        .toList();
        assertThatExceptionOfType(IllegalArgumentException.class)
                .as("6 closes")
                .isThrownBy(() -> graphQl.changeItems(TOKEN, "P_1", closes));
        assertThat(GitHubGraphQl.weight(List.of(new Text("I_1", null, "x".repeat(60000)))))
                .as("a long text weighs as a second")
                .isEqualTo(10);
        assertThat(GitHubGraphQl.weight(closes.subList(0, 5)))
                .as("5 closes fit")
                .isLessThanOrEqualTo(GitHubGraphQl.MAX_REQUEST_WEIGHT);
        assertThat(
                        GitHubGraphQl.weight(
                                IntStream.range(0, 8)
                                        .<ItemChange>mapToObj(
                                                index ->
                                                        new Value(
                                                                FieldValue.number(
                                                                        "PVTI_" + index, "F", 1)))
                                        .toList()))
                .as("8 values fit")
                .isLessThanOrEqualTo(GitHubGraphQl.MAX_REQUEST_WEIGHT);
    }

    // Prevents GitHub's recorded answers to the issue kinds from reading as refused or as another
    // issue's: assignees, labels, type, a sub-issue's place, an item's place and a close.
    @Test
    void recordedIssueKindsReadAsSaved() throws Exception {
        var http = new ReplayHttpClient().recording("changeItemsIssueKinds");
        String parent = "I_kwDOVc0D888AAAABmwDbeA";
        String other = "I_kwDOVc0D888AAAABmwDfRw";
        var batch =
                graphQl(http)
                        .changeItems(
                                TOKEN,
                                "P_1",
                                List.of(
                                        new ItemChange.Assignees(parent, List.of("someone")),
                                        new ItemChange.Labels(parent, List.of("LA_1", "LA_2")),
                                        new ItemChange.IssueType(parent, "IT_1"),
                                        new ItemChange.SubOrder(parent, "I_2", null, "I_1"),
                                        new ItemChange.Position("PVTI_1", "PVTI_0"),
                                        new ItemChange.Close(
                                                other, GitHubGraphQl.StateReason.NOT_PLANNED)));
        assertThat(batch.outcomes())
                .extracting(Batch.Outcome::value)
                .containsExactly(parent, parent, parent, parent, "PVTI_1", other);
    }

    // Prevents an item added again from reading as a new one, a new comment's id from being lost,
    // and cleared labels from reading as refused.
    @Test
    void recordedBoardKindsReadAsSaved() throws Exception {
        var http = new ReplayHttpClient().recording("changeItemsBoardKinds");
        String parent = "I_kwDOVc0D888AAAABmwDbeA";
        String other = "I_kwDOVc0D888AAAABmwDfRw";
        var batch =
                graphQl(http)
                        .changeItems(
                                TOKEN,
                                "P_1",
                                List.of(
                                        new ItemChange.Reopen(other),
                                        new ItemChange.AddToBoard(other),
                                        new ItemChange.AddToBoard(parent),
                                        new ItemChange.Comment(parent, "a note"),
                                        new ItemChange.Labels(parent, List.of())));
        assertThat(batch.outcomes())
                .extracting(Batch.Outcome::value)
                .as("the item GitHub already had for the parent, as recorded")
                .containsExactly(
                        other,
                        "PVTI_lADOFN-d0c4BsoKHzhP2mM8",
                        "PVTI_lADOFN-d0c4BsoKHzhP2mF8",
                        "IC_kwDOVc0D888AAAABwhdMgA",
                        parent);
    }

    // Prevents an unknown login, label or item, or a neighbour that is no sub-issue, from taking
    // the saved parts beside them with it, or reading as saved, and a cleared type or an item put
    // first from reading as refused.
    @Test
    void recordedRefusalsOfTheNewKindsLeaveTheOthersSaved() throws Exception {
        var http = new ReplayHttpClient().recording("changeItemsKindsRefused");
        String parent = "I_kwDOVc0D888AAAABmwDbeA";
        var batch =
                graphQl(http)
                        .changeItems(
                                TOKEN,
                                "P_1",
                                List.of(
                                        new ItemChange.Assignees(parent, List.of("nobody")),
                                        new ItemChange.Labels(parent, List.of("LA_0")),
                                        new ItemChange.SubOrder(parent, "I_1", "I_9", null),
                                        new ItemChange.Position("PVTI_0", null),
                                        new ItemChange.Close(
                                                "I_kwDOVc0D888AAAABmwDgXQ",
                                                GitHubGraphQl.StateReason.COMPLETED),
                                        new ItemChange.IssueType(parent, null),
                                        new ItemChange.Position("PVTI_1", null)));
        assertThat(batch.outcomes())
                .extracting(Batch.Outcome::kind)
                .containsExactly(
                        Batch.Kind.REFUSED,
                        Batch.Kind.REFUSED,
                        Batch.Kind.REFUSED,
                        Batch.Kind.REFUSED,
                        Batch.Kind.SAVED,
                        Batch.Kind.SAVED,
                        Batch.Kind.SAVED);
        assertThat(batch.outcomes().get(0).error())
                .as("GitHub's words for an unknown login")
                .contains("Could not resolve to a user or bot");
        assertThat(batch.outcomes().get(2).error())
                .as("GitHub's words for a neighbour that is no sub-issue")
                .contains("not a sub-issue");
    }

    // Prevents refused links from hiding those GitHub made beside them.
    @Test
    void refusedBlockersLeaveTheOthersSaved() throws Exception {
        var http = new ReplayHttpClient().recording("changeItemsBlockers");
        var batch =
                graphQl(http)
                        .changeItems(
                                TOKEN,
                                "P_1",
                                List.of(
                                        new AddBlocker(ISSUE + "PMlw", ISSUE + "PacA"),
                                        new AddBlocker(ISSUE + "PPkA", ISSUE + "PPkA"),
                                        new AddBlocker(ISSUE + "PSdw", UNKNOWN),
                                        new AddBlocker(ISSUE + "PVTQ", ISSUE + "PdOg")));
        assertThat(batch.outcomes())
                .extracting(Batch.Outcome::value)
                .as("the first and last are saved")
                .containsExactly(ISSUE + "PMlw", null, null, ISSUE + "PVTQ");
        assertThat(batch.outcomes().get(1).error())
                .as("GitHub's words for an issue blocking itself")
                .contains("Target issue cannot be the same as the source issue");
        assertThat(batch.outcomes().get(2).error())
                .as("GitHub's words for an unknown issue")
                .contains("Could not resolve to a node");
        assertThat(batch.rateLimited()).as("no refusal is a rate limit").isFalse();
    }

    // Prevents a sub-issue refused for its parent from reading as moved, or a moved one as refused.
    @Test
    void refusedSubIssuesLeaveTheOthersSaved() throws Exception {
        var http = new ReplayHttpClient().recording("changeItemsSubs");
        String parent = ISSUE + "Pk1w";
        var batch =
                graphQl(http)
                        .changeItems(
                                TOKEN,
                                "P_1",
                                List.of(
                                        new AddSub(parent, ISSUE + "PMlw", false),
                                        new AddSub(parent, ISSUE + "PX7A", false),
                                        new AddSub(parent, ISSUE + "PPkA", true),
                                        new AddSub(parent, UNKNOWN, false)));
        assertThat(batch.outcomes())
                .extracting(Batch.Outcome::value)
                .as("the new and the moved sub-issue are saved")
                .containsExactly(null, parent, parent, null);
        assertThat(batch.outcomes().get(0).error())
                .as("GitHub's words for a sub-issue that has a parent")
                .contains("Sub issue may only have one parent");
    }

    // Prevents a removed sub-issue, or one that was not there, from failing the call.
    @Test
    void removedSubIssuesAreSaved() throws Exception {
        var http = new ReplayHttpClient().recording("changeItemsSubsRemoved");
        String parent = ISSUE + "PiRA";
        var batch =
                graphQl(http)
                        .changeItems(
                                TOKEN,
                                "P_1",
                                List.of(
                                        new RemoveSub(parent, ISSUE + "PMlw"),
                                        new RemoveSub(parent, ISSUE + "PfaA"),
                                        new RemoveSub(parent, ISSUE + "PSdw")));
        assertThat(batch.complete()).as("every part saved").isTrue();
    }

    // Prevents a refused text or value from taking the other kind's parts with it.
    @Test
    void refusedTextsAndValuesLeaveTheOthersSaved() throws Exception {
        var http = new ReplayHttpClient().recording("changeItemsTextsAndValues");
        String item = "PVTI_lADOFN-d0c4BueLmzhONlx";
        var batch =
                graphQl(http)
                        .changeItems(
                                TOKEN,
                                "P_1",
                                List.of(
                                        new Text(ISSUE + "PMlw", "Half 0", "Half body 0"),
                                        new Text(UNKNOWN, "x", "y"),
                                        new Text(ISSUE + "PSdw", "Half 2", "Half body 2"),
                                        new Value(FieldValue.number("PVTI_X", "F_N", 1)),
                                        new Value(FieldValue.number(item + "g", "F_N", 77)),
                                        new Value(FieldValue.text(item + "8", "F_T", "n"))));
        assertThat(batch.outcomes())
                .extracting(Batch.Outcome::value)
                .as("only the unknown issue and item are refused")
                .containsExactly(
                        ISSUE + "PMlw", null, ISSUE + "PSdw", null, item + "g", item + "8");
    }

    // Prevents a text GitHub refused from failing the call or reading as saved: its part is no
    // null but an object without the issue.
    @Test
    void aRefusedTextAnsweredWithAnEmptyPayloadIsRefused() throws Exception {
        var http = new ReplayHttpClient().recording("changeItemsBlankTitle");
        var batch =
                graphQl(http)
                        .changeItems(
                                TOKEN,
                                "P_1",
                                List.of(
                                        new Text("I_1", "taken as blank", "b"),
                                        new Value(
                                                FieldValue.number(
                                                        "PVTI_lADOFN-d0c4BueMuzhONov4", "F_N", 1)),
                                        new Text("I_kwDOWF4h1s8AAAABk-Sq_w", "Fine", null)));
        assertThat(batch.outcomes())
                .extracting(Batch.Outcome::saved)
                .as("the text alone is refused")
                .containsExactly(false, true, true);
        assertThat(batch.outcomes().get(0).error())
                .as("GitHub's words")
                .contains("Title can't be blank");
    }

    // Prevents a document GitHub refused whole from reading as a batch of outcomes.
    @Test
    void aDocumentRefusedWholeFailsTheCall() throws Exception {
        var http = new ReplayHttpClient().recording("changeItemsNotValid");
        assertThatExceptionOfType(GitHubException.class)
                .as("no part was written")
                .isThrownBy(
                        () ->
                                graphQl(http)
                                        .changeItems(
                                                TOKEN,
                                                "P_1",
                                                List.of(new Text("I_1", "Never", "Never"))))
                .withMessageContaining("is required");
    }

    // Prevents a sub-issue from leaving its parent, or a text its title or body, unasked.
    @Test
    void whatTheCallerLeavesOutIsNotSent() throws Exception {
        var http =
                new ReplayHttpClient()
                        .answer(
                                200,
                                Map.of(),
                                "{\"data\":{\"a0\":{\"issue\":{\"id\":\"I_1\"}},"
                                        + "\"a1\":{\"issue\":{\"id\":\"I_2\"}}}}");
        graphQl(http)
                .changeItems(
                        TOKEN,
                        "P_1",
                        List.of(new AddSub("I_1", "I_3", false), new Text("I_2", "t", null)));
        JsonNode sent = JSON.readTree(GitHubRecordingTest.requestBody(http.requests().get(0)));
        assertThat(sent.path("variables"))
                .as("the parent is kept and the body not named")
                .isEqualTo(
                        JSON.valueToTree(
                                Map.of(
                                        "v0",
                                        Map.of(
                                                "issueId",
                                                "I_1",
                                                "subIssueId",
                                                "I_3",
                                                "replaceParent",
                                                false),
                                        "v1",
                                        Map.of("id", "I_2", "title", "t"))));
    }

    // Prevents a value GitHub answered for another item from reading as saved.
    @Test
    void aValueAnsweredForAnotherItemFailsTheCall() {
        var http =
                new ReplayHttpClient()
                        .answer(
                                200,
                                Map.of(),
                                "{\"data\":{\"a0\":{\"projectV2Item\":{\"id\":\"PVTI_9\"}}}}");
        assertThatExceptionOfType(GitHubException.class)
                .as("another item's id")
                .isThrownBy(
                        () ->
                                graphQl(http)
                                        .changeItems(
                                                TOKEN,
                                                "P_1",
                                                List.of(
                                                        new Value(
                                                                FieldValue.clear(
                                                                        "PVTI_1", "F_1")))));
    }

    // Prevents a part GitHub never answered, or answered for another issue, from reading as saved.
    @Test
    void aPartWithoutItsOwnAnswerFailsTheCall() {
        for (String part : List.of("null", "{\"issue\":{\"id\":\"I_9\"}}")) {
            var http =
                    new ReplayHttpClient()
                            .answer(200, Map.of(), "{\"data\":{\"a0\":" + part + "}}");
            assertThatExceptionOfType(GitHubException.class)
                    .as("the answer %s", part)
                    .isThrownBy(
                            () ->
                                    graphQl(http)
                                            .changeItems(
                                                    TOKEN,
                                                    "P_1",
                                                    List.of(new AddBlocker("I_1", "I_2"))));
        }
    }

    // Prevents a committed recording from carrying a credential.
    @Test
    void theRecordingsAreFreeOfCredentialShapes() throws Exception {
        for (String name :
                List.of(
                        "Blockers",
                        "Subs",
                        "SubsRemoved",
                        "TextsAndValues",
                        "BlankTitle",
                        "NotValid")) {
            String recording = GitHubRecordingTest.recording("changeItems" + name).toString();
            assertThat(GitHubRecorder.CREDENTIAL.matcher(recording).find())
                    .as("%s must contain no credential shape", name)
                    .isFalse();
        }
    }

    // Prevents a document GitHub may not take whole, or parts that overwrite each other.
    @Test
    void badChangesAreRefusedBeforeSending() {
        var http = new ReplayHttpClient();
        for (List<ItemChange> changes :
                List.<List<ItemChange>>of(
                        List.of(),
                        texts(9),
                        List.of(new Text(" ", "t", null)),
                        List.of(new Text("I_1", " ", null)),
                        List.of(new AddBlocker("I_1", " ")),
                        List.of(new RemoveSub("I_1", "")),
                        List.of(new Value(FieldValue.number("PVTI_1", "F_1", Double.NaN))),
                        List.of(new Text("I_1", "t", null), new Text("I_1", null, "b")),
                        List.of(new AddBlocker("I_1", "I_2"), new RemoveBlocker("I_1", "I_2")),
                        List.of(new AddSub("I_1", "I_2", true), new RemoveSub("I_1", "I_2")),
                        List.of(
                                new Value(FieldValue.clear("PVTI_1", "F_1")),
                                new Value(FieldValue.text("PVTI_1", "F_1", "x"))))) {
            assertThatExceptionOfType(IllegalArgumentException.class)
                    .as("%s", changes)
                    .isThrownBy(() -> graphQl(http).changeItems(TOKEN, "P_1", changes));
        }
        assertThatExceptionOfType(IllegalArgumentException.class)
                .as("no project")
                .isThrownBy(() -> graphQl(http).changeItems(TOKEN, " ", texts(1)));
        assertThatExceptionOfType(IllegalArgumentException.class)
                .as("a text that changes nothing")
                .isThrownBy(() -> new Text("I_1", null, null));
        assertThat(http.requests()).as("nothing sent").isEmpty();
    }

    private static List<ItemChange> texts(int count) {
        return IntStream.range(0, count)
                .<ItemChange>mapToObj(i -> new Text("I_" + i, "t", null))
                .toList();
    }
}
