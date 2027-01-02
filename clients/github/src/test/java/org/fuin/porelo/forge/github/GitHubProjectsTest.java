package org.fuin.porelo.forge.github;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.tuple;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.forge.github.GitHubGraphQl.FieldValue;
import org.fuin.porelo.forge.github.GitHubGraphQl.IssueNumber;
import org.fuin.porelo.forge.github.GitHubGraphQl.IssueParent;
import org.fuin.porelo.forge.github.GitHubGraphQl.NewIssue;
import org.fuin.porelo.forge.github.GitHubGraphQl.NewOption;
import org.fuin.porelo.forge.github.replay.ReplayHttpClient;
import org.fuin.porelo.forge.http.Http;
import org.fuin.porelo.forge.http.HttpObserver;
import org.junit.jupiter.api.Test;

/**
 * A project's board over GraphQL: what each request carries, how a batch's parts are told apart,
 * and how an answer's errors, unknown ids and unmodelled union variants are read.
 */
class GitHubProjectsTest {
    private static final URI BASE = URI.create("https://api.github.com/");
    private static final String TOKEN = "synthetic-access-token";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String COST =
            "\"rateLimit\":{\"cost\":1,\"remaining\":4999,\"resetAt\":\"2026-01-01T01:00:00Z\"}";
    private static final String PAGE = "\"pageInfo\":{\"hasNextPage\":false,\"endCursor\":null}";
    private static final String REFS = "{\"totalCount\":0,\"nodes\":[]," + PAGE + "}";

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

    private static String issue(String id) {
        return issue(id, "null");
    }

    private static String issue(String id, String closedAt) {
        return issue(id, closedAt, "{\"totalCount\":0,\"nodes\":[]}");
    }

    private static String issue(String id, String closedAt, String fieldValues) {
        return "{\"__typename\":\"Issue\",\"id\":\""
                + id
                + "\",\"databaseId\":5000000001,\"number\":7,\"title\":\"T\",\"body\":null,"
                + "\"state\":\"OPEN\",\"stateReason\":null,\"updatedAt\":\"2026-01-01T00:00:00Z\","
                + "\"closedAt\":"
                + closedAt
                + ",\"author\":{\"login\":\"bob\"},\"authorAssociation\":\"MEMBER\","
                + "\"assignees\":{\"totalCount\":1,\"nodes\":[{\"login\":\"alice\"}]}"
                + ",\"issueFieldValues\":"
                + fieldValues
                + ","
                + "\"repository\":{\"nameWithOwner\":\"o/r\"},"
                + "\"labels\":{\"totalCount\":1,\"nodes\":[{\"name\":\"story\"}],"
                + PAGE
                + "},\"parent\":null,\"subIssues\":"
                + REFS
                + ",\"blockedBy\":"
                + REFS;
    }

    private static final String TYPED =
            issue("I_1", "\"2026-02-03T04:05:06Z\"") + ",\"issueType\":{\"name\":\"Story\"}";
    private static final String UNTYPED = issue("I_2") + ",\"issueType\":null";

    // Prevents a caller's text from becoming part of a GraphQL document.
    @Test
    void callerValuesTravelOnlyInVariables() throws Exception {
        String hostile = "x\") { __schema { types { name } } } #";
        var http =
                answering(
                        "{\"data\":{\"a0\":{\"issue\":{\"id\":\"I_1\",\"databaseId\":1,\"number\":1,"
                                + "\"url\":\"https://github.com/o/r/issues/1\"}}}}");
        graphQl(http)
                .createIssues(
                        TOKEN, List.of(new NewIssue("R_1", hostile, hostile, null, List.of())));
        JsonNode sent = request(http);
        assertThat(sent.path("query").asText())
                .as("no caller text in the document")
                .doesNotContain(hostile)
                .doesNotContain("x\\\"");
        assertThat(sent.path("variables").path("v0").path("title").asText())
                .as("the title as a variable")
                .isEqualTo(hostile);
    }

    // Prevents values for several items from collapsing into one part, or a part from going unsent.
    @Test
    void setFieldValuesSendsOneAliasPerValue() throws Exception {
        var http =
                answering(
                        "{\"data\":{\"a0\":{\"projectV2Item\":{\"id\":\"PVTI_1\"}},"
                                + "\"a1\":{\"projectV2Item\":{\"id\":\"PVTI_2\"}},"
                                + "\"a2\":{\"projectV2Item\":{\"id\":\"PVTI_3\"}}}}");
        var batch =
                graphQl(http)
                        .setFieldValues(
                                TOKEN,
                                "P_1",
                                List.of(
                                        FieldValue.option("PVTI_1", "F_STATE", "OPT_1"),
                                        FieldValue.number("PVTI_2", "F_RANK", 3),
                                        FieldValue.clear("PVTI_3", "F_STATE")));
        JsonNode sent = request(http);
        String query = sent.path("query").asText();
        assertThat(query)
                .as("the first two update")
                .contains(
                        "a0: updateProjectV2ItemFieldValue(input: $v0)",
                        "a1: updateProjectV2ItemFieldValue(input: $v1)");
        assertThat(query)
                .as("the third clears")
                .contains(
                        "a2: clearProjectV2ItemFieldValue(input: $v2)",
                        "$v2: ClearProjectV2ItemFieldValueInput!");
        assertThat(
                        sent.path("variables")
                                .path("v0")
                                .path("value")
                                .path("singleSelectOptionId")
                                .asText())
                .as("the option")
                .isEqualTo("OPT_1");
        assertThat(sent.path("variables").path("v1").path("value").path("number").asDouble())
                .as("the number")
                .isEqualTo(3.0);
        assertThat(sent.path("variables").path("v2").has("value"))
                .as("a clear sends no value")
                .isFalse();
        assertThat(batch.complete()).as("all saved").isTrue();
        assertThat(batch.outcomes())
                .extracting(Batch.Outcome::value)
                .as("each item in order")
                .containsExactly("PVTI_1", "PVTI_2", "PVTI_3");
    }

    // Prevents a partly saved batch from reading as done, and a refusal from carrying the token.
    @Test
    void aBatchSaysWhichAliasFailed() {
        var http =
                answering(
                        "{\"data\":{\"a0\":{\"item\":{\"id\":\"PVTI_1\"}},\"a1\":null},"
                                + "\"errors\":[{\"type\":\"FORBIDDEN\",\"path\":[\"a1\"],"
                                + "\"message\":\"no access with "
                                + TOKEN
                                + "\"}]}");
        var batch = graphQl(http).addProjectItems(TOKEN, "P_1", List.of("I_1", "I_2"));
        assertThat(batch.complete()).as("not every part was saved").isFalse();
        assertThat(batch.outcomes().get(0).value()).as("the first saved").isEqualTo("PVTI_1");
        assertThat(batch.outcomes().get(1).error())
                .as("the second refused")
                .contains("no access")
                .doesNotContain(TOKEN);
    }

    // Prevents the parts GitHub saved before a rate limit from being lost and made twice on retry.
    @Test
    void aRateLimitedPartKeepsThePartsSaved() {
        var http =
                answering(
                        "{\"data\":{\"a0\":{\"item\":{\"id\":\"PVTI_1\"}},\"a1\":null,\"a2\":null},"
                                + "\"errors\":["
                                + "{\"type\":\"FORBIDDEN\",\"path\":[\"a1\"],\"message\":\"no\"},"
                                + "{\"type\":\"RATE_LIMITED\",\"path\":[\"a2\"],\"message\":\"limit\"}]}");
        var batch = graphQl(http).addProjectItems(TOKEN, "P_1", List.of("I_1", "I_2", "I_3"));
        assertThat(batch.outcomes().get(0).value()).as("the saved part").isEqualTo("PVTI_1");
        assertThat(batch.outcomes().get(1).rateLimited()).as("a refusal is no limit").isFalse();
        assertThat(batch.outcomes().get(2).rateLimited()).as("the limited part").isTrue();
        assertThat(batch.outcomes().get(2).error()).as("GitHub's words").isEqualTo("limit");
        assertThat(batch.complete()).as("not every part was saved").isFalse();
        assertThat(batch.rateLimited()).as("a later try may pass").isTrue();
        assertThat(batch.delay(java.time.Instant.EPOCH)).as("how long to wait").isNotNull();
    }

    // Prevents a part GitHub refused for creating content too fast from reading as one that never
    // passes, and its wait from running to the hourly reset while requests remain.
    @Test
    void aPartSubmittedTooQuicklyIsRateLimitedForAMinute() {
        java.time.Instant now = java.time.Instant.parse("2026-12-01T15:50:00Z");
        var http =
                new ReplayHttpClient()
                        .answer(
                                200,
                                Map.of(
                                        "x-ratelimit-remaining",
                                        List.of("4900"),
                                        "x-ratelimit-reset",
                                        List.of(
                                                String.valueOf(
                                                        now.plusSeconds(3000).getEpochSecond()))),
                                // As GitHub answered a comment past 80 in a minute.
                                "{\"data\":{\"a0\":{\"item\":{\"id\":\"PVTI_1\"}},\"a1\":null,\"a2\":null},"
                                        + "\"errors\":["
                                        + "{\"type\":\"UNPROCESSABLE\",\"path\":[\"a1\"],"
                                        + "\"locations\":[{\"line\":1,\"column\":32}],"
                                        + "\"message\":\"was submitted too quickly\"},"
                                        + "{\"type\":\"UNPROCESSABLE\",\"path\":[\"a2\"],"
                                        + "\"message\":\"Title can't be blank\"}]}");
        var batch = graphQl(http).addProjectItems(TOKEN, "P_1", List.of("I_1", "I_2", "I_3"));
        assertThat(batch.outcomes().get(1).rateLimited())
                .as("a part submitted too quickly may pass later")
                .isTrue();
        assertThat(batch.outcomes().get(1).error())
                .as("GitHub's words")
                .isEqualTo("was submitted too quickly");
        assertThat(batch.outcomes().get(2).rateLimited())
                .as("another unprocessable part never passes")
                .isFalse();
        assertThat(batch.delay(now))
                .as("a minute, not the hour until the reset, while requests remain")
                .isEqualTo(java.time.Duration.ofMinutes(1));
        assertThat(batch.namedDelay(now)).as("which GitHub did not name").isNull();
        assertThat(batch.namedDelay()).as("nor does the public method give one").isNull();
    }

    // Prevents a second error on one part from losing the parts saved, and hiding its rate limit.
    @Test
    void aPartWithTwoErrorsKeepsThePartsSavedAndItsRateLimit() {
        var http =
                new ReplayHttpClient()
                        .answer(
                                200,
                                Map.of("retry-after", List.of("30")),
                                "{\"data\":{\"a0\":{\"item\":{\"id\":\"PVTI_1\"}},\"a1\":null},"
                                        + "\"errors\":["
                                        + "{\"type\":\"FORBIDDEN\",\"path\":[\"a1\"],\"message\":\"no\"},"
                                        + "{\"type\":\"RATE_LIMITED\",\"path\":[\"a1\"],\"message\":\"limit\"}]}");
        var batch = graphQl(http).addProjectItems(TOKEN, "P_1", List.of("I_1", "I_2"));
        assertThat(batch.outcomes().get(0).value()).as("the saved part").isEqualTo("PVTI_1");
        assertThat(batch.outcomes().get(1).rateLimited()).as("its rate limit kept").isTrue();
        assertThat(batch.delay(java.time.Instant.EPOCH))
                .as("the answer's own wait")
                .isEqualTo(java.time.Duration.ofSeconds(30));
        assertThat(batch.namedDelay(java.time.Instant.EPOCH))
                .as("which GitHub named")
                .isEqualTo(java.time.Duration.ofSeconds(30));
    }

    // Prevents a batch refused for other reasons from reading as one to try again later.
    @Test
    void aBatchWithoutARateLimitAsksNoWait() {
        var http =
                answering(
                        "{\"data\":{\"a0\":null},\"errors\":["
                                + "{\"type\":\"FORBIDDEN\",\"path\":[\"a0\"],\"message\":\"no\"}]}");
        var batch = graphQl(http).addProjectItems(TOKEN, "P_1", List.of("I_1"));
        assertThat(batch.rateLimited()).as("no rate limit").isFalse();
        assertThat(batch.delay(java.time.Instant.EPOCH)).as("no wait").isNull();
        assertThat(batch.namedDelay(java.time.Instant.EPOCH)).as("none named").isNull();
        assertThatExceptionOfType(IllegalArgumentException.class)
                .as("a saved part is never rate-limited")
                .isThrownBy(() -> new Batch.Outcome<>("PVTI_1", null, Batch.Kind.RATE_LIMITED));
        assertThatExceptionOfType(IllegalArgumentException.class)
                .as("a part not saved carries why")
                .isThrownBy(() -> new Batch.Outcome<>(null, null, Batch.Kind.UNKNOWN));
        assertThatExceptionOfType(IllegalArgumentException.class)
                .as("a saved part carries its value")
                .isThrownBy(() -> new Batch.Outcome<>(null, "no", Batch.Kind.SAVED));
    }

    // Prevents a rate limit on the whole request, or an unreadable batch, from reading as a batch.
    @Test
    void aRateLimitNamingNoPartFailsTheWholeBatch() {
        var http =
                answering(
                        "{\"data\":null,\"errors\":[{\"type\":\"RATE_LIMITED\",\"message\":\"limit\"}]}");
        assertThatExceptionOfType(GitHubException.class)
                .as("the whole call fails")
                .isThrownBy(
                        () -> graphQl(http).addProjectItems(TOKEN, "P_1", List.of("I_1", "I_2")))
                .satisfies(ex -> assertThat(ex.rateLimited()).as("as a rate limit").isTrue());
        var unnamed =
                answering(
                        "{\"data\":{\"a0\":{\"item\":{\"id\":\"PVTI_1\"}}},\"errors\":[{\"message\":\"broken\"}]}");
        assertThatExceptionOfType(GitHubException.class)
                .as("an error naming no part fails the call")
                .isThrownBy(() -> graphQl(unnamed).addProjectItems(TOKEN, "P_1", List.of("I_1")))
                .satisfies(
                        ex ->
                                assertThat(ex.kind())
                                        .as("a part was saved, so the batch may stand in part")
                                        .isEqualTo(FailureKind.WRITE_OUTCOME_UNKNOWN));
        var limitedAfterSaving =
                answering(
                        "{\"data\":{\"a0\":{\"item\":{\"id\":\"PVTI_1\"}}},"
                                + "\"errors\":[{\"type\":\"RATE_LIMITED\",\"message\":\"limit\"}]}");
        assertThatExceptionOfType(GitHubException.class)
                .as("a rate limit naming no part after a part was saved")
                .isThrownBy(
                        () ->
                                graphQl(limitedAfterSaving)
                                        .addProjectItems(TOKEN, "P_1", List.of("I_1", "I_2")))
                .satisfies(
                        ex -> {
                            assertThat(ex.kind()).isEqualTo(FailureKind.WRITE_OUTCOME_UNKNOWN);
                            assertThat(ex.rateLimited()).as("still says when to try").isTrue();
                        });
        var silent = answering("{\"data\":{}}");
        assertThatExceptionOfType(GitHubException.class)
                .as("a part with neither value nor error fails the call")
                .isThrownBy(() -> graphQl(silent).addProjectItems(TOKEN, "P_1", List.of("I_1")));
    }

    // Prevents a request GitHub would refuse, or one that writes a value twice, from being sent.
    @Test
    void badBatchesAreRefusedBeforeSending() {
        var http = answering("{}");
        var graphQl = graphQl(http);
        assertThatExceptionOfType(IllegalArgumentException.class)
                .as("empty")
                .isThrownBy(() -> graphQl.addProjectItems(TOKEN, "P_1", List.of()));
        assertThatExceptionOfType(IllegalArgumentException.class)
                .as("twice")
                .isThrownBy(() -> graphQl.addProjectItems(TOKEN, "P_1", List.of("I_1", "I_1")));
        assertThatExceptionOfType(IllegalArgumentException.class)
                .as("blank")
                .isThrownBy(() -> graphQl.issueBoard(TOKEN, List.of(" "), "P_1"));
        assertThatExceptionOfType(IllegalArgumentException.class)
                .as("over 5 items, more than GitHub adds within its request limit")
                .isThrownBy(
                        () ->
                                graphQl.addProjectItems(
                                        TOKEN,
                                        "P_1",
                                        java.util.stream.IntStream.range(0, 6)
                                                .mapToObj(i -> "I_" + i)
                                                .toList()));
        assertThatExceptionOfType(IllegalArgumentException.class)
                .as("over 5 issues, more than GitHub makes within its request limit")
                .isThrownBy(
                        () ->
                                graphQl.createIssues(
                                        TOKEN,
                                        java.util.stream.IntStream.range(0, 6)
                                                .mapToObj(
                                                        i ->
                                                                new NewIssue(
                                                                        "R_1", "T" + i, null, null,
                                                                        List.of()))
                                                .toList()));
        assertThatExceptionOfType(IllegalArgumentException.class)
                .as("over 10 field values, more than GitHub applies in one mutation")
                .isThrownBy(() -> graphQl.setFieldValues(TOKEN, "P_1", fieldValues(11)));
        assertThatExceptionOfType(IllegalArgumentException.class)
                .as("two values for one item and field")
                .isThrownBy(
                        () ->
                                graphQl.setFieldValues(
                                        TOKEN,
                                        "P_1",
                                        List.of(
                                                FieldValue.text("PVTI_1", "F_1", "a"),
                                                FieldValue.clear("PVTI_1", "F_1"))));
        assertThat(http.requests()).as("nothing sent").isEmpty();
    }

    // Prevents the bound from refusing a batch of field values GitHub applies whole.
    @Test
    void setFieldValuesSendsTenValuesInOneMutation() throws Exception {
        StringBuilder data = new StringBuilder("{\"data\":{");
        for (int i = 0; i < 10; i++) {
            data.append(i == 0 ? "" : ",")
                    .append("\"a")
                    .append(i)
                    .append("\":{\"projectV2Item\":{\"id\":\"PVTI_")
                    .append(i)
                    .append("\"}}");
        }
        var http = answering(data.append("}}").toString());
        var batch = graphQl(http).setFieldValues(TOKEN, "P_1", fieldValues(10));
        assertThat(request(http).path("variables").size())
                .as("all ten values in the one request")
                .isEqualTo(10);
        assertThat(batch.complete()).as("every value saved").isTrue();
    }

    private static List<FieldValue> fieldValues(int count) {
        return java.util.stream.IntStream.range(0, count)
                .mapToObj(i -> FieldValue.text("PVTI_" + i, "F_1", "v"))
                .toList();
    }

    // Prevents assignees GitHub counts past the ones it sent from being read as all of them.
    @Test
    void anIssueWithMoreAssigneesThanSentFails() {
        String body =
                "{\"data\":{\"nodes\":["
                        + issue("I_1")
                                .replace(
                                        "\"totalCount\":1,\"nodes\":[{\"login\"",
                                        "\"totalCount\":2,\"nodes\":[{\"login\"")
                        + ",\"issueType\":null,\"projectItems\":{\"nodes\":[],"
                        + PAGE
                        + "}}],"
                        + COST
                        + "}}";
        assertThatExceptionOfType(GitHubException.class)
                .as("an answer counting more assignees than it holds")
                .isThrownBy(() -> graphQl(answering(body)).issueBoard(TOKEN, List.of("I_1"), "P_1"))
                .withMessageContaining("assignees");
    }

    // Prevents an unknown id, or another project's values, from being read as this project's issue.
    @Test
    void issueBoardReadsOptionIds() {
        String item =
                ",\"projectItems\":{\"nodes\":["
                        + "{\"id\":\"PVTI_1\",\"isArchived\":true,\"project\":{\"id\":\"P_1\"},\"fieldValues\":{\"totalCount\":3,\"nodes\":["
                        + "{\"__typename\":\"ProjectV2ItemFieldSingleSelectValue\",\"optionId\":\"OPT_1\",\"name\":\"Todo\",\"updatedAt\":\"2026-01-01T00:00:00Z\",\"field\":{\"id\":\"F_STATE\"}},"
                        + "{\"__typename\":\"ProjectV2ItemFieldRepositoryValue\"},"
                        + "{\"__typename\":\"ProjectV2ItemFieldTextValue\",\"text\":\"OLD-1\",\"updatedAt\":\"2026-01-01T00:00:00Z\",\"field\":{\"id\":\"F_ID\"}}],"
                        + PAGE
                        + "}},"
                        + "{\"id\":\"PVTI_OTHER\",\"isArchived\":false,\"project\":{\"id\":\"P_2\"},\"fieldValues\":{\"totalCount\":0,\"nodes\":[],"
                        + PAGE
                        + "}}],"
                        + PAGE
                        + "}}";
        var http =
                answering(
                        "{\"data\":{\"nodes\":["
                                + issue("I_1")
                                + item
                                + ",null,{}],"
                                + COST
                                + "},\"errors\":[{\"type\":\"NOT_FOUND\",\"path\":[\"nodes\",1],\"message\":\"no\"}]}");
        var board = graphQl(http).issueBoard(TOKEN, List.of("I_1", "I_X", "PR_1"), "P_1");
        assertThat(board.issues()).as("one place per id").hasSize(3);
        var first = board.issues().get(0);
        assertThat(first).as("the issue read").isNotNull();
        assertThat(first.itemId()).as("this project's item").isEqualTo("PVTI_1");
        assertThat(first.values()).as("the modelled values only").hasSize(2);
        assertThat(first.values().get(0).optionId()).as("the option id").isEqualTo("OPT_1");
        assertThat(first.issue().databaseId()).as("an id past 32 bits").isEqualTo(5_000_000_001L);
        assertThat(first.issue().labels()).as("its labels").containsExactly("story");
        assertThat(first.archived())
                .as("this project's item's archiving, not the other project's")
                .isTrue();
        assertThat(first.issue().assignees()).as("its assignees").containsExactly("alice");
        assertThat(first.issue().author()).as("its author").isEqualTo("bob");
        assertThat(first.issue().authorAssociation())
                .as("its author's standing")
                .isEqualTo("MEMBER");
        assertThat(board.issues().get(1)).as("an unknown id").isNull();
        assertThat(board.issues().get(2)).as("an id of no issue").isNull();
        assertThat(board.cost().cost()).as("its cost").isEqualTo(1);
    }

    // Prevents a person's moves from being read without the status they came from.
    @Test
    void statusChangesReadsThePreviousStatus() {
        var http =
                answering(
                        "{\"data\":{\"node\":{\"timelineItems\":{\"nodes\":["
                                + "{\"__typename\":\"ProjectV2ItemStatusChangedEvent\",\"createdAt\":\"2026-01-01T00:00:00Z\","
                                + "\"previousStatus\":\"Todo\",\"status\":\"Done\",\"actor\":{\"login\":\"someone\"},\"project\":{\"id\":\"P_1\"}},"
                                + "{\"__typename\":\"AddedToProjectV2Event\"}],"
                                + PAGE
                                + "}},"
                                + COST
                                + "}}");
        var changes = graphQl(http).statusChanges(TOKEN, "I_1", null);
        assertThat(changes.changes()).as("only status moves").hasSize(1);
        assertThat(changes.changes().get(0).previousStatus())
                .as("where it came from")
                .isEqualTo("Todo");
        assertThat(changes.changes().get(0).actor()).as("who moved it").isEqualTo("someone");
    }

    // Prevents an option from being sent without the color or description GitHub requires.
    @Test
    void setFieldOptionsSendsEachOption() throws Exception {
        var http =
                answering(
                        "{\"data\":{\"updateProjectV2Field\":{\"projectV2Field\":{\"options\":["
                                + "{\"id\":\"n1\",\"name\":\"Todo\",\"color\":\"GRAY\",\"description\":\"\"}]}}}}");
        var options =
                graphQl(http)
                        .setFieldOptions(TOKEN, "F_1", List.of(new NewOption("Todo", "GRAY", "")));
        JsonNode option =
                request(http).path("variables").path("input").path("singleSelectOptions").path(0);
        assertThat(option.path("color").asText()).as("the color sent").isEqualTo("GRAY");
        assertThat(option.has("description")).as("the description sent").isTrue();
        assertThat(options.options().get(0).id()).as("the new id read").isEqualTo("n1");
    }

    // Prevents a project's board from being read without its fields' option ids.
    @Test
    void projectFieldsAndItemsAreRead() {
        var fields =
                answering(
                        "{\"data\":{\"organization\":{\"projectV2\":{\"id\":\"P_1\",\"title\":\"Board\",\"updatedAt\":\"2026-01-01T00:00:00Z\","
                                + "\"fields\":{\"nodes\":["
                                + "{\"__typename\":\"ProjectV2SingleSelectField\",\"id\":\"F_STATE\",\"databaseId\":448097099,\"name\":\"Status\",\"dataType\":\"SINGLE_SELECT\",\"options\":[{\"id\":\"OPT_1\",\"name\":\"Todo\",\"color\":\"GRAY\",\"description\":\"\"}]},"
                                + "{\"__typename\":\"ProjectV2Field\",\"id\":\"F_ID\",\"databaseId\":448097434,\"name\":\"Id\",\"dataType\":\"TEXT\"},"
                                + "{\"__typename\":\"ProjectV2IterationField\"}],"
                                + PAGE
                                + "}}},"
                                + COST
                                + "}}");
        var read = graphQl(fields).projectFields(TOKEN, "o", 1, null);
        assertThat(read.fields()).as("the modelled fields").hasSize(2);
        assertThat(read.fields().get(0).options().get(0).id())
                .as("an option id")
                .isEqualTo("OPT_1");
        assertThat(read.fields())
                .extracting(GitHubGraphQl.ProjectField::databaseId)
                .as("each field's numeric id, which the REST item list names fields by")
                .containsExactly(448097099L, 448097434L);

        var items =
                answering(
                        "{\"data\":{\"organization\":{\"projectV2\":{\"items\":{\"totalCount\":205,\"nodes\":["
                                + "{\"id\":\"PVTI_1\",\"isArchived\":false,\"updatedAt\":\"2026-01-02T00:00:00Z\",\"content\":"
                                + issue("I_1")
                                + "},\"fieldValues\":{\"totalCount\":0,\"nodes\":[],"
                                + PAGE
                                + "}},"
                                + "{\"id\":\"PVTI_2\",\"isArchived\":true,\"updatedAt\":\"2026-01-02T00:00:00Z\",\"content\":{\"__typename\":\"DraftIssue\"},\"fieldValues\":{\"totalCount\":0,\"nodes\":[],"
                                + PAGE
                                + "}}],"
                                + PAGE
                                + "}}},"
                                + COST
                                + "}}");
        var page = graphQl(items).projectItems(TOKEN, "o", 1, null);
        assertThat(page.items()).as("both items").hasSize(2);
        assertThat(page.items().get(0).issue()).as("an issue item").isNotNull();
        assertThat(page.items().get(1).issue()).as("a draft has no issue").isNull();
        assertThat(page.items().get(0).archived()).as("a live item").isFalse();
        assertThat(page.items().get(1).archived()).as("an archived item").isTrue();
        assertThat(page.items().get(0).updatedAt())
                .as("the item's own time")
                .isEqualTo(java.time.Instant.parse("2026-01-02T00:00:00Z"));
        assertThat(page.totalCount())
                .as("the whole project's item count, beyond this page")
                .isEqualTo(205);
    }

    private static final String NO_ITEMS =
            "{\"data\":{\"organization\":{\"projectV2\":{\"items\":{\"totalCount\":3,"
                    + "\"nodes\":[],"
                    + PAGE
                    + "}}},"
                    + COST
                    + "}}";

    // Prevents a filter from reaching GitHub as part of the document, or an unfiltered read from
    // sending an empty one: the filter travels unchanged as a variable, and null leaves it out.
    @Test
    void anItemFilterTravelsAsAVariable() throws Exception {
        String filter = "repo:o/r\" } }";
        var filtered = answering(NO_ITEMS);
        var page = graphQl(filtered).projectItems(TOKEN, "o", 1, null, 100, filter);
        assertThat(request(filtered).path("variables").path("query").asText())
                .as("the filter as given")
                .isEqualTo(filter);
        assertThat(request(filtered).path("query").asText())
                .as("the document names the variable, not the filter")
                .contains("items(first: $first, after: $after, query: $query)")
                .doesNotContain("repo:");
        assertThat(page.totalCount()).as("the count under the filter").isEqualTo(3);

        var limited = answering(NO_ITEMS);
        graphQl(limited)
                .projectItems(
                        TOKEN,
                        "o",
                        1,
                        null,
                        100,
                        new GitHubGraphQl.ItemLimits(1, 1, 1, 1),
                        "updated:>=2026-12-01");
        assertThat(request(limited).path("variables").path("query").asText())
                .as("with nested limits too")
                .isEqualTo("updated:>=2026-12-01");

        var whole = answering(NO_ITEMS);
        graphQl(whole).projectItems(TOKEN, "o", 1, null, 100, (String) null);
        assertThat(request(whole).path("variables").has("query"))
                .as("no filter sent for every item")
                .isFalse();
    }

    // Prevents a slim walk from missing what tells a change: each item's id, archived flag and
    // time, its issue's id and time and its relations with their counts, and nothing for a draft.
    @Test
    void itemStampsReadWhatTellsAChange() throws Exception {
        String ref =
                "{\"id\":\"I_9\",\"databaseId\":9,\"number\":9,"
                        + "\"repository\":{\"nameWithOwner\":\"o/r\"}}";
        var stamps =
                answering(
                        "{\"data\":{\"organization\":{\"projectV2\":{\"items\":{\"totalCount\":7,"
                                + "\"nodes\":["
                                + "{\"id\":\"PVTI_1\",\"isArchived\":true,"
                                + "\"updatedAt\":\"2026-01-02T00:00:00Z\",\"content\":"
                                + "{\"__typename\":\"Issue\",\"id\":\"I_1\","
                                + "\"updatedAt\":\"2026-01-03T00:00:00Z\","
                                + "\"subIssues\":{\"totalCount\":2,\"nodes\":["
                                + ref
                                + "],"
                                + PAGE
                                + "},\"blockedBy\":{\"totalCount\":0,\"nodes\":[],"
                                + PAGE
                                + "}}},"
                                + "{\"id\":\"PVTI_2\",\"isArchived\":false,"
                                + "\"updatedAt\":\"2026-01-04T00:00:00Z\","
                                + "\"content\":{\"__typename\":\"DraftIssue\"}},"
                                + "{\"id\":\"PVTI_3\",\"isArchived\":false,"
                                + "\"updatedAt\":\"2026-01-05T00:00:00Z\","
                                + "\"content\":{\"__typename\":\"PullRequest\"}},"
                                + "{\"id\":\"PVTI_4\",\"isArchived\":false,"
                                + "\"updatedAt\":\"2026-01-06T00:00:00Z\",\"content\":null}],"
                                + PAGE
                                + "}}},"
                                + COST
                                + "}}");
        var page = graphQl(stamps).projectItemStamps(TOKEN, "o", 1, "C1", 100, "repo:o/r", true);
        JsonNode sent = request(stamps);
        assertThat(sent.path("variables").path("query").asText())
                .as("the filter as a variable")
                .isEqualTo("repo:o/r");
        assertThat(sent.path("variables").path("after").asText()).as("the cursor").isEqualTo("C1");
        assertThat(sent.path("query").asText())
                .as("no title, body, label or value asked")
                .doesNotContain("title", "body", "labels", "fieldValues");
        assertThat(page.totalCount()).as("the count under the filter").isEqualTo(7);
        var issue = page.items().get(0);
        assertThat(issue)
                .as("an archived issue's stamp")
                .extracting(
                        GitHubGraphQl.ItemStamp::id,
                        GitHubGraphQl.ItemStamp::archived,
                        GitHubGraphQl.ItemStamp::updatedAt,
                        GitHubGraphQl.ItemStamp::issueId,
                        GitHubGraphQl.ItemStamp::issueUpdatedAt)
                .containsExactly(
                        "PVTI_1",
                        true,
                        Instant.parse("2026-01-02T00:00:00Z"),
                        "I_1",
                        Instant.parse("2026-01-03T00:00:00Z"));
        assertThat(issue.subIssues().totalCount())
                .as("a cut list says so by its count")
                .isEqualTo(2);
        assertThat(issue.subIssues().nodes())
                .extracting(GitHubGraphQl.IssueRef::id)
                .containsExactly("I_9");
        assertThat(issue.blockedBy().totalCount()).as("no blocker").isZero();
        var draft = page.items().get(1);
        assertThat(draft.issueId()).as("a draft has no issue").isNull();
        assertThat(draft.issueUpdatedAt()).isNull();
        assertThat(draft.subIssues()).isNull();
        assertThat(draft.blockedBy()).isNull();
        assertThat(draft.updatedAt()).isEqualTo(Instant.parse("2026-01-04T00:00:00Z"));
        assertThat(page.items().subList(2, 4))
                .as("a pull request, and an item whose content the token cannot see, have no issue")
                .allSatisfy(stamp -> assertThat(stamp.issueId()).isNull());
    }

    // Prevents the times-only read from costing what the full one costs: it asks GitHub to leave
    // sub-issues and blockers out, and reads none, while each issue keeps its id and time.
    @Test
    void leanItemStampsAskNoRelations() throws Exception {
        var stamps =
                answering(
                        "{\"data\":{\"organization\":{\"projectV2\":{\"items\":{\"totalCount\":1,"
                                + "\"nodes\":["
                                + "{\"id\":\"PVTI_1\",\"isArchived\":false,"
                                + "\"updatedAt\":\"2026-01-02T00:00:00Z\",\"content\":"
                                + "{\"__typename\":\"Issue\",\"id\":\"I_1\","
                                + "\"updatedAt\":\"2026-01-03T00:00:00Z\"}}],"
                                + PAGE
                                + "}}},"
                                + COST
                                + "}}");
        var page = graphQl(stamps).projectItemStamps(TOKEN, "o", 1, null, 100, null, false);
        JsonNode sent = request(stamps);
        assertThat(sent.path("variables").path("withRelations").isBoolean())
                .as("the switch sent as a Boolean")
                .isTrue();
        assertThat(sent.path("variables").path("withRelations").asBoolean())
                .as("relations not asked")
                .isFalse();
        assertThat(sent.path("query").asText())
                .as("each list under the switch")
                .contains(
                        "subIssues(first: $relations) @include(if: $withRelations)",
                        "blockedBy(first: $relations) @include(if: $withRelations)");
        var stamp = page.items().getFirst();
        assertThat(stamp.issueId()).isEqualTo("I_1");
        assertThat(stamp.issueUpdatedAt()).isEqualTo(Instant.parse("2026-01-03T00:00:00Z"));
        assertThat(stamp.subIssues()).as("no sub-issues read").isNull();
        assertThat(stamp.blockedBy()).as("no blockers read").isNull();
    }

    // Prevents the hard refresh's values-only read from asking the issues' content, or from reading
    // an item's values, its issue or its repository wrong, a draft's and a pull request's included.
    @Test
    void itemValuesReadEachItemsValuesAndIssueAlone() throws Exception {
        String values =
                "\"fieldValues\":{\"totalCount\":2,\"nodes\":["
                        + "{\"__typename\":\"ProjectV2ItemFieldSingleSelectValue\",\"optionId\":\"OPT_1\","
                        + "\"name\":\"Todo\",\"updatedAt\":\"2026-01-01T00:00:00Z\","
                        + "\"field\":{\"id\":\"F_STATE\"}},"
                        + "{\"__typename\":\"ProjectV2ItemFieldTextValue\",\"text\":\"OLD-1\","
                        + "\"updatedAt\":\"2026-01-01T00:00:00Z\",\"field\":{\"id\":\"F_ID\"}}],"
                        + "\"pageInfo\":{\"hasNextPage\":true,\"endCursor\":\"V2\"}}";
        String none = "\"fieldValues\":{\"totalCount\":0,\"nodes\":[]," + PAGE + "}";
        var http =
                answering(
                        "{\"data\":{\"organization\":{\"projectV2\":{\"items\":{\"totalCount\":9,"
                                + "\"nodes\":["
                                + "{\"id\":\"PVTI_1\",\"isArchived\":true,"
                                + "\"updatedAt\":\"2026-01-02T00:00:00Z\",\"content\":"
                                + "{\"__typename\":\"Issue\",\"id\":\"I_1\","
                                + "\"repository\":{\"nameWithOwner\":\"o/r\"}},"
                                + values
                                + "},"
                                + "{\"id\":\"PVTI_2\",\"isArchived\":false,"
                                + "\"updatedAt\":\"2026-01-04T00:00:00Z\","
                                + "\"content\":{\"__typename\":\"DraftIssue\"},"
                                + none
                                + "},"
                                + "{\"id\":\"PVTI_3\",\"isArchived\":false,"
                                + "\"updatedAt\":\"2026-01-05T00:00:00Z\","
                                + "\"content\":{\"__typename\":\"PullRequest\"},"
                                + none
                                + "},"
                                + "{\"id\":\"PVTI_4\",\"isArchived\":false,"
                                + "\"updatedAt\":\"2026-01-06T00:00:00Z\",\"content\":null,"
                                + none
                                + "}],"
                                + PAGE
                                + "}}},"
                                + COST
                                + "}}");
        var page = graphQl(http).projectItemValues(TOKEN, "o", 1, "C1", 50, 20, "repo:o/r");
        JsonNode sent = request(http);
        assertThat(sent.path("variables").path("fieldValues").asInt())
                .as("the values asked per item")
                .isEqualTo(20);
        assertThat(sent.path("variables").path("first").asInt()).as("the page").isEqualTo(50);
        assertThat(sent.path("variables").path("query").asText())
                .as("the filter as a variable")
                .isEqualTo("repo:o/r");
        assertThat(sent.path("variables").path("after").asText()).as("the cursor").isEqualTo("C1");
        assertThat(sent.path("query").asText())
                .as("none of the issue's own content asked")
                .doesNotContain(
                        "title", "body", "labels", "assignees", "subIssues", "blockedBy", "parent");
        assertThat(page.totalCount()).as("the count under the filter").isEqualTo(9);
        var issue = page.items().get(0);
        assertThat(issue)
                .as("an archived issue's item with its issue and repository")
                .extracting(
                        GitHubGraphQl.ItemValues::id,
                        GitHubGraphQl.ItemValues::archived,
                        GitHubGraphQl.ItemValues::updatedAt,
                        GitHubGraphQl.ItemValues::issueId,
                        GitHubGraphQl.ItemValues::repository)
                .containsExactly(
                        "PVTI_1", true, Instant.parse("2026-01-02T00:00:00Z"), "I_1", "o/r");
        assertThat(issue.values())
                .as("each value by its field")
                .extracting(
                        GitHubGraphQl.ItemValue::fieldId,
                        GitHubGraphQl.ItemValue::optionId,
                        GitHubGraphQl.ItemValue::text)
                .containsExactly(tuple("F_STATE", "OPT_1", null), tuple("F_ID", null, "OLD-1"));
        assertThat(issue.valuesPage())
                .as("more values follow")
                .isEqualTo(new GitHubGraphQl.PageInfo(true, "V2"));
        assertThat(page.items().subList(1, 4))
                .as(
                        "a draft, a pull request and an item whose content the token cannot see"
                                + " name no issue and no repository")
                .allSatisfy(
                        item -> {
                            assertThat(item.issueId()).as("no issue").isNull();
                            assertThat(item.repository()).as("no repository").isNull();
                            assertThat(item.values()).as("no values").isEmpty();
                        });
    }

    // Prevents a page or a value list larger than GitHub gives from reaching GitHub.
    @Test
    void itemValuesRefuseSizesGitHubDoesNotGive() {
        var graphQl = graphQl(answering("{}"));
        assertThatIllegalArgumentException()
                .as("a page above 100 items")
                .isThrownBy(() -> graphQl.projectItemValues(TOKEN, "o", 1, null, 101, 50, null));
        assertThatIllegalArgumentException()
                .as("an empty page")
                .isThrownBy(() -> graphQl.projectItemValues(TOKEN, "o", 1, null, 0, 50, null));
        assertThatIllegalArgumentException()
                .as("no values")
                .isThrownBy(() -> graphQl.projectItemValues(TOKEN, "o", 1, null, 100, 0, null));
        assertThatIllegalArgumentException()
                .as("more than 100 values")
                .isThrownBy(() -> graphQl.projectItemValues(TOKEN, "o", 1, null, 100, 101, null));
    }

    // Prevents a full read that GitHub answered without relations from passing as a lean one.
    @Test
    void aFullStampWithoutItsRelationsFails() {
        var stamps =
                answering(
                        "{\"data\":{\"organization\":{\"projectV2\":{\"items\":{\"totalCount\":1,"
                                + "\"nodes\":["
                                + "{\"id\":\"PVTI_1\",\"isArchived\":false,"
                                + "\"updatedAt\":\"2026-01-02T00:00:00Z\",\"content\":"
                                + "{\"__typename\":\"Issue\",\"id\":\"I_1\","
                                + "\"updatedAt\":\"2026-01-03T00:00:00Z\"}}],"
                                + PAGE
                                + "}}},"
                                + COST
                                + "}}");
        assertThatExceptionOfType(GitHubException.class)
                .isThrownBy(
                        () ->
                                graphQl(stamps)
                                        .projectItemStamps(TOKEN, "o", 1, null, 100, null, true));
    }

    // Prevents a repository's open issue ids from being read without their count or cursor, the
    // repository's name from entering the document, or a page from asking more than GitHub gives.
    @Test
    void openIssueIdsReadTheIdsTheirCountAndCursor() throws Exception {
        var http =
                answering(
                        "{\"data\":{\"repository\":{\"issues\":{\"totalCount\":3,"
                                + "\"nodes\":[{\"id\":\"I_1\"},{\"id\":\"I_2\"}],"
                                + "\"pageInfo\":{\"hasNextPage\":true,\"endCursor\":\"Y3Vyc29y\"}}},"
                                + COST
                                + "}}");

        var page = graphQl(http).openIssueIds(TOKEN, "o/r", "C1", 2);

        JsonNode sent = request(http);
        assertThat(sent.path("query").asText())
                .isEqualTo(
                        "query OpenIssueIds($owner: String!, $name: String!, $first: Int!,"
                                + " $after: String) { repository(owner: $owner, name: $name) {"
                                + " issues(states: OPEN, first: $first, after: $after) { totalCount"
                                + " nodes { id } pageInfo { hasNextPage endCursor } } }"
                                + " rateLimit { cost remaining resetAt } }");
        assertThat(JSON.convertValue(sent.path("variables"), Map.class))
                .isEqualTo(Map.of("owner", "o", "name", "r", "first", 2, "after", "C1"));
        assertThat(page.ids()).containsExactly("I_1", "I_2");
        assertThat(page.totalCount()).isEqualTo(3);
        assertThat(page.pageInfo()).isEqualTo(new GitHubGraphQl.PageInfo(true, "Y3Vyc29y"));
        assertThat(page.cost().cost()).isEqualTo(1);
    }

    // Prevents an unknown repository from reading as one without open issues.
    @Test
    void openIssueIdsOfAnUnknownRepositoryFail() {
        String unknown =
                "{\"data\":{\"repository\":null,"
                        + COST
                        + "},\"errors\":[{\"type\":\"NOT_FOUND\",\"path\":[\"repository\"],"
                        + "\"message\":\"Could not resolve to a Repository with the name 'o/r'.\"}]}";
        String silent = "{\"data\":{\"repository\":null," + COST + "}}";
        assertThatExceptionOfType(GitHubException.class)
                .as("as GitHub answers it")
                .isThrownBy(() -> graphQl(answering(unknown)).openIssueIds(TOKEN, "o/r", null, 2))
                .withMessageContaining("Could not resolve to a Repository");
        assertThatExceptionOfType(GitHubException.class)
                .as("null without an error")
                .isThrownBy(() -> graphQl(answering(silent)).openIssueIds(TOKEN, "o/r", null, 2))
                .withMessageContaining("repository");
    }

    // Prevents a page GitHub would refuse, or a repository not owner/name, from being sent.
    @Test
    void openIssueIdsOutsideTheirBoundsAreNotSent() {
        var http = answering("{}");
        var graphQl = graphQl(http);
        for (int first : new int[] {0, GitHubGraphQl.MAX_OPEN_ISSUE_IDS + 1})
            assertThatExceptionOfType(IllegalArgumentException.class)
                    .as("a page of %d", first)
                    .isThrownBy(() -> graphQl.openIssueIds(TOKEN, "o/r", null, first));
        assertThatExceptionOfType(IllegalArgumentException.class)
                .as("a repository without its owner")
                .isThrownBy(() -> graphQl.openIssueIds(TOKEN, "r", null, 2));
        assertThat(http.requests()).as("nothing sent").isEmpty();
    }

    // Prevents a stamp from naming an issue without its time or relations, or the reverse.
    @Test
    void anItemStampKeepsItsIssuesPartsTogether() {
        var none =
                new GitHubGraphQl.IssueRefs(List.of(), new GitHubGraphQl.PageInfo(false, null), 0);
        Instant now = Instant.parse("2026-01-01T00:00:00Z");
        assertThatExceptionOfType(IllegalArgumentException.class)
                .as("an issue without its time")
                .isThrownBy(
                        () ->
                                new GitHubGraphQl.ItemStamp(
                                        "PVTI_1", false, now, "I_1", null, none, none));
        assertThatExceptionOfType(IllegalArgumentException.class)
                .as("relations without an issue")
                .isThrownBy(
                        () ->
                                new GitHubGraphQl.ItemStamp(
                                        "PVTI_1", false, now, null, null, none, null));
        assertThat(
                        new GitHubGraphQl.ItemStamp("PVTI_1", false, now, null, null, null, null)
                                .issueId())
                .as("an item without an issue")
                .isNull();
    }

    // Prevents a list whose count is below the issues it shows, which a caller comparing counts
    // would read as nothing removed, and a parent without a number GitHub can give.
    @Test
    void aListCountsAtLeastWhatItShowsAndAParentHasANumber() {
        var ref = new GitHubGraphQl.IssueRef("I_1", 1, 1, "o/r");
        var end = new GitHubGraphQl.PageInfo(false, null);
        assertThatExceptionOfType(IllegalArgumentException.class)
                .as("two issues counted as one")
                .isThrownBy(
                        () ->
                                new GitHubGraphQl.IssueRefs(
                                        List.of(
                                                ref,
                                                new GitHubGraphQl.IssueRef("I_2", 2, 2, "o/r")),
                                        end,
                                        1));
        assertThat(new GitHubGraphQl.IssueRefs(List.of(ref), end, 3).totalCount())
                .as("more counted than shown")
                .isEqualTo(3);
        assertThatExceptionOfType(IllegalArgumentException.class)
                .as("a parent numbered 0")
                .isThrownBy(() -> new GitHubGraphQl.IssueParent("I_1", 0, "o/r"));
    }

    // Prevents an item read without its time from passing as unchanged.
    @Test
    void anItemStampWithoutItsTimeFails() {
        String body =
                "{\"data\":{\"organization\":{\"projectV2\":{\"items\":{\"totalCount\":1,"
                        + "\"nodes\":[{\"id\":\"PVTI_2\",\"isArchived\":false,"
                        + "\"content\":{\"__typename\":\"DraftIssue\"}}],"
                        + PAGE
                        + "}}},"
                        + COST
                        + "}}";
        assertThatExceptionOfType(GitHubException.class)
                .isThrownBy(
                        () ->
                                graphQl(answering(body))
                                        .projectItemStamps(TOKEN, "o", 1, null, 100, null, true))
                .withMessageContaining("updatedAt");
    }

    // Prevents a story from being known only by its label: a project's items read each issue's
    // type name, or null when the issue has none.
    @Test
    void anItemsIssueReadsItsType() throws Exception {
        var items =
                answering(
                        "{\"data\":{\"organization\":{\"projectV2\":{\"items\":{\"totalCount\":2,\"nodes\":["
                                + "{\"id\":\"PVTI_1\",\"isArchived\":false,\"updatedAt\":\"2026-01-02T00:00:00Z\",\"content\":"
                                + TYPED
                                + "},\"fieldValues\":{\"totalCount\":0,\"nodes\":[],"
                                + PAGE
                                + "}},"
                                + "{\"id\":\"PVTI_2\",\"isArchived\":false,\"updatedAt\":\"2026-01-02T00:00:00Z\",\"content\":"
                                + UNTYPED
                                + "},\"fieldValues\":{\"totalCount\":0,\"nodes\":[],"
                                + PAGE
                                + "}}],"
                                + PAGE
                                + "}}},"
                                + COST
                                + "}}");
        var page = graphQl(items).projectItems(TOKEN, "o", 1, null);
        assertThat(request(items).path("query").asText())
                .as("the item read asks for the issue's type")
                .contains("issueType { name }");
        assertThat(page.items().get(0).issue().issueType()).as("a typed issue").isEqualTo("Story");
        assertThat(page.items().get(1).issue().issueType()).as("an untyped issue").isNull();
    }

    // Prevents a story's test day from being guessed: a project's items read when each issue was
    // closed, or null while it never was.
    @Test
    void anItemsIssueReadsWhenItWasClosed() throws Exception {
        var items =
                answering(
                        "{\"data\":{\"organization\":{\"projectV2\":{\"items\":{\"totalCount\":2,\"nodes\":["
                                + "{\"id\":\"PVTI_1\",\"isArchived\":false,\"updatedAt\":\"2026-01-02T00:00:00Z\",\"content\":"
                                + TYPED
                                + "},\"fieldValues\":{\"totalCount\":0,\"nodes\":[],"
                                + PAGE
                                + "}},"
                                + "{\"id\":\"PVTI_2\",\"isArchived\":false,\"updatedAt\":\"2026-01-02T00:00:00Z\",\"content\":"
                                + UNTYPED
                                + "},\"fieldValues\":{\"totalCount\":0,\"nodes\":[],"
                                + PAGE
                                + "}}],"
                                + PAGE
                                + "}}},"
                                + COST
                                + "}}");
        var page = graphQl(items).projectItems(TOKEN, "o", 1, null);
        assertThat(request(items).path("query").asText())
                .as("the item read asks when the issue was closed")
                .contains(" closedAt ");
        assertThat(page.items().get(0).issue().closedAt())
                .as("a closed issue's time")
                .isEqualTo(Instant.parse("2026-02-03T04:05:06Z"));
        assertThat(page.items().get(1).issue().closedAt()).as("an open issue's").isNull();
    }

    // Prevents a priority set on GitHub from going unseen: each board issue carries its
    // single-select field values by field and option name, other kinds left out, as GitHub sends
    // them.
    @Test
    void anItemsIssueReadsItsSelectedFieldOptions() throws Exception {
        String values =
                "{\"totalCount\":3,\"nodes\":["
                        + "{\"__typename\":\"IssueFieldSingleSelectValue\",\"name\":\"Urgent\","
                        + "\"field\":{\"name\":\"Priority\"}},"
                        + "{\"__typename\":\"IssueFieldDateValue\"},"
                        + "{\"__typename\":\"IssueFieldSingleSelectValue\",\"name\":\"Low\","
                        + "\"field\":{\"name\":\"Effort\"}}]}";
        var items = answering(itemsWith(issue("I_1", "null", values) + ",\"issueType\":null"));
        var page = graphQl(items).projectItems(TOKEN, "o", 1, null);
        assertThat(request(items).path("query").asText())
                .as("the item read asks for the issue's field values")
                .contains("issueFieldValues(first: 100)");
        assertThat(page.items().get(0).issue().fieldOptions())
                .as("the select values, the date left out")
                .containsExactly(
                        new GitHubGraphQl.IssueFieldOption("Priority", "Urgent"),
                        new GitHubGraphQl.IssueFieldOption("Effort", "Low"));

        String more = "{\"totalCount\":101,\"nodes\":[{\"__typename\":\"IssueFieldDateValue\"}]}";
        var cut = answering(itemsWith(issue("I_1", "null", more) + ",\"issueType\":null"));
        assertThatExceptionOfType(GitHubException.class)
                .as("more values than one read holds, which would drop some")
                .isThrownBy(() -> graphQl(cut).projectItems(TOKEN, "o", 1, null));
    }

    // Prevents a priority from being read as missing when GitHub's answer is broken: a select
    // value without its field's or its option's name fails the read.
    @Test
    void aSelectedFieldOptionWithoutItsNamesFailsTheRead() {
        for (String value :
                List.of(
                        "{\"__typename\":\"IssueFieldSingleSelectValue\",\"name\":\"High\",\"field\":{}}",
                        "{\"__typename\":\"IssueFieldSingleSelectValue\","
                                + "\"field\":{\"name\":\"Priority\"}}")) {
            String values = "{\"totalCount\":1,\"nodes\":[" + value + "]}";
            var broken = answering(itemsWith(issue("I_1", "null", values) + ",\"issueType\":null"));
            assertThatExceptionOfType(GitHubException.class)
                    .as("a select value reading %s", value)
                    .isThrownBy(() -> graphQl(broken).projectItems(TOKEN, "o", 1, null));
        }
    }

    private static String itemsWith(String issue) {
        return "{\"data\":{\"organization\":{\"projectV2\":{\"items\":{\"totalCount\":1,\"nodes\":["
                + "{\"id\":\"PVTI_1\",\"isArchived\":false,\"updatedAt\":\"2026-01-02T00:00:00Z\",\"content\":"
                + issue
                + "},\"fieldValues\":{\"totalCount\":0,\"nodes\":[],"
                + PAGE
                + "}}],"
                + PAGE
                + "}}},"
                + COST
                + "}}";
    }

    // Prevents a closed issue from passing as never closed when GitHub's answer is broken: a
    // missing or unreadable closing time fails the read.
    @Test
    void anUnreadableClosingTimeFailsTheRead() {
        for (String typed :
                List.of(
                        issue("I_1").replace("\"closedAt\":null,", ""),
                        issue("I_1", "123"),
                        issue("I_1", "\"yesterday\""))) {
            var items =
                    answering(
                            "{\"data\":{\"organization\":{\"projectV2\":{\"items\":{\"totalCount\":1,\"nodes\":["
                                    + "{\"id\":\"PVTI_1\",\"isArchived\":false,\"updatedAt\":\"2026-01-02T00:00:00Z\",\"content\":"
                                    + typed
                                    + "},\"fieldValues\":{\"totalCount\":0,\"nodes\":[],"
                                    + PAGE
                                    + "}}],"
                                    + PAGE
                                    + "}}},"
                                    + COST
                                    + "}}");
            assertThatExceptionOfType(GitHubException.class)
                    .as("an issue reading <%s>", typed)
                    .isThrownBy(() -> graphQl(items).projectItems(TOKEN, "o", 1, null));
        }
    }

    // Prevents a story's test day from being guessed: an issue read by its node id reads when it
    // was closed, or null while it never was.
    @Test
    void anIssueReadByIdReadsWhenItWasClosed() throws Exception {
        String onBoard = ",\"projectItems\":{\"nodes\":[]," + PAGE + "}}";
        var board =
                answering(
                        "{\"data\":{\"nodes\":["
                                + TYPED
                                + onBoard
                                + ","
                                + UNTYPED
                                + onBoard
                                + "],"
                                + COST
                                + "}}");
        var issues = graphQl(board).issueBoard(TOKEN, List.of("I_1", "I_2"), "P_1").issues();
        assertThat(issues.get(0).issue().closedAt())
                .as("a closed issue's time")
                .isEqualTo(Instant.parse("2026-02-03T04:05:06Z"));
        assertThat(issues.get(1).issue().closedAt()).as("an open issue's").isNull();
    }

    // Prevents a story from being known only by its label: an issue read by its node id reads
    // its type name, or null when the issue has none.
    @Test
    void anIssueReadByIdReadsItsType() throws Exception {
        String onBoard =
                ",\"projectItems\":{\"nodes\":[{\"id\":\"PVTI_1\",\"isArchived\":false,\"project\":{\"id\":\"P_1\"},"
                        + "\"fieldValues\":{\"totalCount\":0,\"nodes\":[],"
                        + PAGE
                        + "}}],"
                        + PAGE
                        + "}}";
        var board =
                answering(
                        "{\"data\":{\"nodes\":["
                                + TYPED
                                + onBoard
                                + ","
                                + UNTYPED
                                + onBoard
                                + "],"
                                + COST
                                + "}}");
        var issues = graphQl(board).issueBoard(TOKEN, List.of("I_1", "I_2"), "P_1").issues();
        assertThat(request(board).path("query").asText())
                .as("the read by node id asks for the issue's type")
                .contains("issueType { name }");
        assertThat(issues.get(0).issue().issueType()).as("a typed issue").isEqualTo("Story");
        assertThat(issues.get(1).issue().issueType()).as("an untyped issue").isNull();
    }

    private static String withParent(String issue, String parent) {
        return issue.replace("\"parent\":null", "\"parent\":" + parent);
    }

    // Prevents a caller from reading a parent anew only to name it: an issue read by its node id
    // names its parent's node id, number and repository, which may be another than its own.
    @Test
    void anIssueReadByIdNamesItsParent() throws Exception {
        String onBoard = ",\"projectItems\":{\"nodes\":[]," + PAGE + "}}";
        String child =
                withParent(
                        UNTYPED,
                        "{\"id\":\"I_9\",\"number\":12,"
                                + "\"repository\":{\"nameWithOwner\":\"o/other\"}}");
        var board =
                answering(
                        "{\"data\":{\"nodes\":["
                                + child
                                + onBoard
                                + ","
                                + TYPED
                                + onBoard
                                + "],"
                                + COST
                                + "}}");
        var issues = graphQl(board).issueBoard(TOKEN, List.of("I_2", "I_1"), "P_1").issues();
        assertThat(request(board).path("query").asText())
                .as("the read by node id asks for the parent's number and repository")
                .contains("parent { id number repository { nameWithOwner } }");
        assertThat(issues.get(0).issue().parent())
                .as("a sub-issue's parent in another repository")
                .isEqualTo(new IssueParent("I_9", 12, "o/other"));
        assertThat(issues.get(1).issue().parent()).as("an issue without a parent").isNull();
    }

    // Prevents a parent GitHub sent without its repository from being named wrong.
    @Test
    void aParentWithoutItsRepositoryFails() {
        String body =
                "{\"data\":{\"nodes\":["
                        + withParent(UNTYPED, "{\"id\":\"I_9\",\"number\":12}")
                        + ",\"projectItems\":{\"nodes\":[],"
                        + PAGE
                        + "}}],"
                        + COST
                        + "}}";
        assertThatExceptionOfType(GitHubException.class)
                .as("a parent without its repository")
                .isThrownBy(() -> graphQl(answering(body)).issueBoard(TOKEN, List.of("I_2"), "P_1"))
                .withMessageContaining("nameWithOwner");
    }

    // Prevents a blocker the token cannot read from passing as no blocker: an issue's lists carry
    // GitHub's whole count beside the nodes it shows.
    @Test
    void anIssuesBlockersAndSubIssuesCarryGitHubsCount() throws Exception {
        String ref =
                "{\"id\":\"I_9\",\"databaseId\":9,\"number\":9,"
                        + "\"repository\":{\"nameWithOwner\":\"o/r\"}}";
        String counted =
                issue("I_1")
                                .replace(
                                        "\"subIssues\":" + REFS,
                                        "\"subIssues\":{\"totalCount\":3,\"nodes\":[],"
                                                + PAGE
                                                + "}")
                                .replace(
                                        "\"blockedBy\":" + REFS,
                                        "\"blockedBy\":{\"totalCount\":2,\"nodes\":["
                                                + ref
                                                + "],"
                                                + PAGE
                                                + "}")
                        + ",\"issueType\":null";
        var items =
                answering(
                        "{\"data\":{\"organization\":{\"projectV2\":{\"items\":{\"totalCount\":1,\"nodes\":["
                                + "{\"id\":\"PVTI_1\",\"isArchived\":false,\"updatedAt\":\"2026-01-02T00:00:00Z\",\"content\":"
                                + counted
                                + "},\"fieldValues\":{\"totalCount\":0,\"nodes\":[],"
                                + PAGE
                                + "}}],"
                                + PAGE
                                + "}}},"
                                + COST
                                + "}}");
        var issue = graphQl(items).projectItems(TOKEN, "o", 1, null).items().get(0).issue();
        assertThat(issue.blockedBy().totalCount())
                .as("every blocker GitHub counts, one of them unreadable")
                .isEqualTo(2);
        assertThat(issue.blockedBy().nodes()).as("the blockers it shows").hasSize(1);
        assertThat(issue.subIssues().totalCount()).as("every sub-issue GitHub counts").isEqualTo(3);
    }

    // Prevents one of the board's reads from leaving the counts out, so its caller would take a
    // list with an unreadable blocker as complete, or a label or value past the first page as
    // no change.
    @Test
    void eachBoardReadAsksForItsListsCounts() {
        for (String query : List.of(ProjectBoard.PROJECT_ITEMS, ProjectBoard.ISSUE_BOARD))
            assertThat(query)
                    .as("each read asks for its lists' counts")
                    .contains("blockedBy(first: $blockedBy) { totalCount ")
                    .contains("subIssues(first: $subIssues) { totalCount ")
                    .contains("labels(first: $labels) { totalCount ")
                    .contains("fieldValues(first: $fieldValues) { totalCount ");
    }

    // Prevents a label or value added past the first page from leaving the board unchanged to its
    // caller: an issue's labels and an item's values carry GitHub's whole count.
    @Test
    void anIssuesLabelsAndAnItemsValuesCarryGitHubsCount() throws Exception {
        String labelled =
                issue("I_1")
                                .replace(
                                        "\"labels\":{\"totalCount\":1,",
                                        "\"labels\":{\"totalCount\":4,")
                        + ",\"issueType\":null";
        var items =
                answering(
                        "{\"data\":{\"organization\":{\"projectV2\":{\"items\":{\"totalCount\":1,\"nodes\":["
                                + "{\"id\":\"PVTI_1\",\"isArchived\":false,\"updatedAt\":\"2026-01-02T00:00:00Z\",\"content\":"
                                + labelled
                                + "},\"fieldValues\":{\"totalCount\":7,\"nodes\":[],"
                                + PAGE
                                + "}}],"
                                + PAGE
                                + "}}},"
                                + COST
                                + "}}");
        var item = graphQl(items).projectItems(TOKEN, "o", 1, null).items().get(0);
        assertThat(item.issue().labelCount()).as("every label GitHub counts").isEqualTo(4);
        assertThat(item.valueCount()).as("every value GitHub counts").isEqualTo(7);

        var board =
                answering(
                        "{\"data\":{\"nodes\":["
                                + labelled
                                + ",\"projectItems\":{\"nodes\":[{\"id\":\"PVTI_1\",\"isArchived\":false,\"project\":{\"id\":\"P_1\"},"
                                + "\"fieldValues\":{\"totalCount\":5,\"nodes\":[],"
                                + PAGE
                                + "}},{\"id\":\"PVTI_9\",\"isArchived\":false,\"project\":{\"id\":\"P_2\"},"
                                + "\"fieldValues\":{\"totalCount\":1,\"nodes\":["
                                + "{\"__typename\":\"ProjectV2ItemFieldRepositoryValue\"}],"
                                + PAGE
                                + "}}],"
                                + PAGE
                                + "}},"
                                + labelled.replace("\"id\":\"I_1\"", "\"id\":\"I_2\"")
                                + ",\"projectItems\":{\"nodes\":[],"
                                + PAGE
                                + "}}],"
                                + COST
                                + "}}");
        var issues = graphQl(board).issueBoard(TOKEN, List.of("I_1", "I_2"), "P_1").issues();
        assertThat(issues.get(0).issue().labelCount())
                .as("an issue read by id counts its labels")
                .isEqualTo(4);
        assertThat(issues.get(0).valueCount())
                .as("an issue read by id counts its values in this project, not another's")
                .isEqualTo(5);
        assertThat(issues.get(1).valueCount()).as("an issue off the board has none").isZero();
    }

    // Prevents an answer without a count from reading as a list GitHub counted empty.
    @Test
    void anAnswerWithoutALabelOrValueCountFails() {
        String uncounted =
                issue("I_1").replace("\"labels\":{\"totalCount\":1,", "\"labels\":{")
                        + ",\"issueType\":null";
        for (String[] answer :
                new String[][] {
                    {uncounted, "\"totalCount\":0,", "labels"},
                    {issue("I_1") + ",\"issueType\":null", "", "fieldValues"}
                }) {
            String body =
                    "{\"data\":{\"organization\":{\"projectV2\":{\"items\":{\"totalCount\":1,\"nodes\":["
                            + "{\"id\":\"PVTI_1\",\"isArchived\":false,\"updatedAt\":\"2026-01-02T00:00:00Z\",\"content\":"
                            + answer[0]
                            + "},\"fieldValues\":{"
                            + answer[1]
                            + "\"nodes\":[],"
                            + PAGE
                            + "}}],"
                            + PAGE
                            + "}}},"
                            + COST
                            + "}}";
            assertThatExceptionOfType(GitHubException.class)
                    .as("an answer without the %s count", answer[2])
                    .isThrownBy(() -> graphQl(answering(body)).projectItems(TOKEN, "o", 1, null))
                    .withMessageContaining("totalCount");
        }
        String uncountedById =
                "{\"data\":{\"nodes\":["
                        + issue("I_1")
                        + ",\"projectItems\":{\"nodes\":[{\"id\":\"PVTI_1\",\"isArchived\":false,\"project\":{\"id\":\"P_1\"},"
                        + "\"fieldValues\":{\"nodes\":[],"
                        + PAGE
                        + "}}],"
                        + PAGE
                        + "}}],"
                        + COST
                        + "}}";
        assertThatExceptionOfType(GitHubException.class)
                .as("an issue read by id without its values' count")
                .isThrownBy(
                        () ->
                                graphQl(answering(uncountedById))
                                        .issueBoard(TOKEN, List.of("I_1"), "P_1"))
                .withMessageContaining("totalCount");
    }

    // Prevents a board too heavy for one page of 100 from never reading: the caller sets the
    // page's size, and nothing outside 1 to 100 is sent.
    @Test
    void aPageOfItemsHasTheSizeTheCallerGives() throws Exception {
        var http =
                answering(
                        "{\"data\":{\"organization\":{\"projectV2\":{\"items\":{\"totalCount\":0,"
                                + "\"nodes\":[],"
                                + PAGE
                                + "}}},"
                                + COST
                                + "}}");
        graphQl(http).projectItems(TOKEN, "o", 1, null, 25);
        assertThat(request(http).path("variables").path("first").asInt())
                .as("the page size sent")
                .isEqualTo(25);
        for (int first : new int[] {0, 101}) {
            assertThatExceptionOfType(IllegalArgumentException.class)
                    .as("a page of %d refused before sending", first)
                    .isThrownBy(
                            () ->
                                    graphQl(answering("{}"))
                                            .projectItems(TOKEN, "o", 1, null, first));
        }
    }

    // Prevents a smaller nested list from losing what lies past it: the sizes reach GitHub, and a
    // list with more to read says so with its cursor, for labels and values as for links.
    @Test
    void nestedListsHaveTheCallersSizesAndSayWhetherMoreFollow() throws Exception {
        String more = "\"pageInfo\":{\"hasNextPage\":true,\"endCursor\":\"%s\"}";
        String issue =
                issue("I_1")
                        .replace(
                                "\"labels\":{\"totalCount\":1,\"nodes\":[{\"name\":\"story\"}],"
                                        + PAGE,
                                "\"labels\":{\"totalCount\":1,\"nodes\":[{\"name\":\"story\"}],"
                                        + more.formatted("L1"));
        var http =
                answering(
                        "{\"data\":{\"organization\":{\"projectV2\":{\"items\":{\"totalCount\":1,"
                                + "\"nodes\":[{\"id\":\"PVTI_1\",\"isArchived\":false,\"updatedAt\":\"2026-01-02T00:00:00Z\",\"content\":"
                                + issue
                                + "},\"fieldValues\":{\"totalCount\":0,\"nodes\":[],"
                                + more.formatted("V1")
                                + "}}],"
                                + PAGE
                                + "}}},"
                                + COST
                                + "}}");
        var item =
                graphQl(http)
                        .projectItems(
                                TOKEN,
                                "o",
                                1,
                                null,
                                50,
                                new GitHubGraphQl.ItemLimits(20, 50, 20, 20))
                        .items()
                        .getFirst();
        JsonNode variables = request(http).path("variables");
        assertThat(
                        List.of(
                                variables.path("labels").asInt(),
                                variables.path("subIssues").asInt(),
                                variables.path("blockedBy").asInt(),
                                variables.path("fieldValues").asInt()))
                .as("each nested list's size sent")
                .containsExactly(20, 50, 20, 20);
        assertThat(item.issue().labelsPage())
                .as("more labels follow, from their cursor")
                .isEqualTo(new GitHubGraphQl.PageInfo(true, "L1"));
        assertThat(item.valuesPage())
                .as("more values follow, from their cursor")
                .isEqualTo(new GitHubGraphQl.PageInfo(true, "V1"));

        var board =
                answering(
                        "{\"data\":{\"nodes\":["
                                + issue
                                + ",\"projectItems\":{\"nodes\":[{\"id\":\"PVTI_1\",\"isArchived\":false,\"project\":{\"id\":\"P_1\"},"
                                + "\"fieldValues\":{\"totalCount\":0,\"nodes\":[],"
                                + more.formatted("V2")
                                + "}}],"
                                + PAGE
                                + "}}],"
                                + COST
                                + "}}");
        var onBoard = graphQl(board).issueBoard(TOKEN, List.of("I_1"), "P_1").issues().getFirst();
        assertThat(onBoard.valuesPage())
                .as("an issue read by id says too whether more values follow")
                .isEqualTo(new GitHubGraphQl.PageInfo(true, "V2"));
        assertThat(request(board).path("variables").path("fieldValues").asInt())
                .as("an issue read by id takes the default sizes")
                .isEqualTo(50);

        var past =
                answering(
                        "{\"data\":{\"nodes\":["
                                + issue
                                + ",\"projectItems\":{\"nodes\":[{\"id\":\"PVTI_9\",\"isArchived\":false,\"project\":{\"id\":\"P_2\"},"
                                + "\"fieldValues\":{\"totalCount\":0,\"nodes\":[],"
                                + PAGE
                                + "}}],"
                                + more.formatted("P1")
                                + "}}],"
                                + COST
                                + "}}");
        assertThatExceptionOfType(GitHubException.class)
                .as(
                        "an issue whose item may lie past its first projects is not read as off the board")
                .isThrownBy(() -> graphQl(past).issueBoard(TOKEN, List.of("I_1"), "P_1"));

        for (int size : new int[] {0, 101}) {
            assertThatExceptionOfType(IllegalArgumentException.class)
                    .as("a list size of %d is refused", size)
                    .isThrownBy(() -> new GitHubGraphQl.ItemLimits(size, 1, 1, 1));
        }
    }

    private static String rest(String connection, String nodes) {
        return "{\"data\":{\"node\":{\""
                + connection
                + "\":{\"nodes\":["
                + nodes
                + "],\"pageInfo\":{\"hasNextPage\":true,\"endCursor\":\"N2\"}}},"
                + COST
                + "}}";
    }

    // Prevents the rest of a list from being read from the wrong place or in part: each read asks
    // for its node's own list from the cursor given, reads it with whether more follow, and a node
    // of another kind fails instead of reading as an empty list.
    @Test
    void theRestOfAListIsReadByItsCursor() throws Exception {
        String ref =
                "{\"id\":\"I_2\",\"databaseId\":2,\"number\":2,\"repository\":{\"nameWithOwner\":\"o/r\"}}";
        var labels = answering(rest("labels", "{\"name\":\"story\"}"));
        var subs = answering(rest("subIssues", ref));
        var blockers = answering(rest("blockedBy", ref));
        var values =
                answering(
                        rest(
                                "fieldValues",
                                "{\"__typename\":\"ProjectV2ItemFieldTextValue\",\"text\":\"K-1\","
                                        + "\"updatedAt\":\"2026-01-01T00:00:00Z\",\"field\":{\"id\":\"F_ID\"}}"));
        var more = new GitHubGraphQl.PageInfo(true, "N2");
        assertThat(graphQl(labels).issueLabels(TOKEN, "I_1", "L1"))
                .as("the labels after the cursor")
                .isEqualTo(
                        new GitHubGraphQl.ListPage<>(
                                List.of("story"),
                                more,
                                new GraphQlCost(
                                        1, 4999, java.time.Instant.parse("2026-01-01T01:00:00Z"))));
        assertThat(graphQl(subs).issueSubIssues(TOKEN, "I_1", "S1").nodes())
                .as("the sub-issues after the cursor")
                .containsExactly(new GitHubGraphQl.IssueRef("I_2", 2, 2, "o/r"));
        assertThat(graphQl(blockers).issueBlockedBy(TOKEN, "I_1", "B1").pageInfo())
                .as("the blockers say more follow")
                .isEqualTo(more);
        assertThat(graphQl(values).itemValues(TOKEN, "PVTI_1", "V1").nodes())
                .as("the values after the cursor")
                .containsExactly(
                        new GitHubGraphQl.ItemValue(
                                "F_ID",
                                null,
                                null,
                                "K-1",
                                null,
                                Instant.parse("2026-01-01T00:00:00Z")));
        for (var sent :
                List.of(
                        List.of(labels, "labels", "I_1", "L1"),
                        List.of(subs, "subIssues", "I_1", "S1"),
                        List.of(blockers, "blockedBy", "I_1", "B1"),
                        List.of(values, "fieldValues", "PVTI_1", "V1"))) {
            JsonNode request = request((ReplayHttpClient) sent.get(0));
            assertThat(request.path("query").asText())
                    .as("the query asks for the node's own list")
                    .contains(sent.get(1) + "(first: 100, after: $after)");
            assertThat(
                            List.of(
                                    request.path("variables").path("id").asText(),
                                    request.path("variables").path("after").asText()))
                    .as("the node and cursor sent")
                    .containsExactly((String) sent.get(2), (String) sent.get(3));
        }

        var otherKind = answering("{\"data\":{\"node\":{}," + COST + "}}");
        assertThatExceptionOfType(GitHubException.class)
                .as("a node that is no issue has no labels to read")
                .isThrownBy(() -> graphQl(otherKind).issueLabels(TOKEN, "PVTI_1", null));
        var none = answering("{\"data\":{\"node\":null," + COST + "}}");
        assertThatExceptionOfType(GitHubException.class)
                .as("no node, no values")
                .isThrownBy(() -> graphQl(none).itemValues(TOKEN, "PVTI_1", null));
    }

    // Prevents a value's age from being read wrong or not at all: each value of every kind the
    // board reads carries when it was last set, asked for in the reads that already fetch it, a
    // value GitHub gives no time for reads as null, and an answer leaving the time out fails.
    @Test
    void eachValueCarriesWhenItWasLastSet() throws Exception {
        String values =
                "{\"__typename\":\"ProjectV2ItemFieldSingleSelectValue\",\"optionId\":\"OPT_1\","
                        + "\"name\":\"Todo\",\"updatedAt\":\"2026-11-20T10:00:00Z\",\"field\":{\"id\":\"F_STATE\"}},"
                        + "{\"__typename\":\"ProjectV2ItemFieldTextValue\",\"text\":\"K-1\","
                        + "\"updatedAt\":\"2026-11-21T11:00:00Z\",\"field\":{\"id\":\"F_ID\"}},"
                        + "{\"__typename\":\"ProjectV2ItemFieldNumberValue\",\"number\":3.0,"
                        + "\"updatedAt\":\"2026-11-22T12:00:00Z\",\"field\":{\"id\":\"F_RANK\"}},"
                        + "{\"__typename\":\"ProjectV2ItemFieldNumberValue\",\"number\":4.0,"
                        + "\"updatedAt\":null,\"field\":{\"id\":\"F_SIZE\"}}";
        var http = answering(rest("fieldValues", values));
        assertThat(graphQl(http).itemValues(TOKEN, "PVTI_1", null).nodes())
                .as("each kind with its time, none where GitHub gives none")
                .containsExactly(
                        new GitHubGraphQl.ItemValue(
                                "F_STATE",
                                "OPT_1",
                                "Todo",
                                null,
                                null,
                                Instant.parse("2026-11-20T10:00:00Z")),
                        new GitHubGraphQl.ItemValue(
                                "F_ID",
                                null,
                                null,
                                "K-1",
                                null,
                                Instant.parse("2026-11-21T11:00:00Z")),
                        new GitHubGraphQl.ItemValue(
                                "F_RANK",
                                null,
                                null,
                                null,
                                3.0,
                                Instant.parse("2026-11-22T12:00:00Z")),
                        new GitHubGraphQl.ItemValue("F_SIZE", null, null, null, 4.0, null));
        for (var read :
                Map.of(
                                "projectItems", ProjectBoard.PROJECT_ITEMS,
                                "issueBoard", ProjectBoard.ISSUE_BOARD,
                                "itemValues", ProjectBoard.ITEM_VALUES)
                        .entrySet()) {
            String query = read.getValue();
            for (String kind :
                    List.of(
                            "ProjectV2ItemFieldSingleSelectValue",
                            "ProjectV2ItemFieldTextValue",
                            "ProjectV2ItemFieldNumberValue")) {
                String fragment = query.substring(query.indexOf("... on " + kind + " {"));
                assertThat(fragment.substring(0, fragment.indexOf('}')))
                        .as("%s asks for a %s's time", read.getKey(), kind)
                        .contains(" updatedAt ");
            }
        }
        var timeless =
                answering(
                        rest(
                                "fieldValues",
                                "{\"__typename\":\"ProjectV2ItemFieldTextValue\",\"text\":\"K-1\","
                                        + "\"field\":{\"id\":\"F_ID\"}}"));
        assertThatExceptionOfType(GitHubException.class)
                .as("an answer without the time asked for fails")
                .isThrownBy(() -> graphQl(timeless).itemValues(TOKEN, "PVTI_1", null));
    }

    // Prevents a caller from reading GitHub's end of a too costly query as any other failure, so
    // it can read the same board in smaller pages instead of stopping.
    @Test
    void aQueryGitHubEndsForItsResourcesIsToldApart() {
        String ended =
                "{\"data\":{\"organization\":{\"projectV2\":{\"items\":null}}},\"errors\":["
                        + "{\"message\":\"Resource limits for this query exceeded.\","
                        + "\"locations\":[{\"line\":1,\"column\":1}]}]}";
        assertThatExceptionOfType(GitHubException.class)
                .isThrownBy(() -> graphQl(answering(ended)).projectItems(TOKEN, "o", 1, null, 100))
                .satisfies(
                        failure ->
                                assertThat(failure.resourceLimited())
                                        .as("a resource limit")
                                        .isTrue());
        String other =
                "{\"data\":null,\"errors\":[{\"message\":\"Something went wrong while executing"
                        + " your query.\"}]}";
        assertThatExceptionOfType(GitHubException.class)
                .isThrownBy(() -> graphQl(answering(other)).projectItems(TOKEN, "o", 1, null, 100))
                .satisfies(
                        failure ->
                                assertThat(failure.resourceLimited())
                                        .as("any other failure is none")
                                        .isFalse());
    }

    // Prevents an answer missing a part from reading as a board with that part empty.
    @Test
    void anAnswerMissingAPartFailsNamingIt() {
        var http = answering("{\"data\":{\"organization\":{\"projectV2\":null}," + COST + "}}");
        assertThatExceptionOfType(GitHubException.class)
                .isThrownBy(() -> graphQl(http).projectFields(TOKEN, "o", 1, null))
                .withMessageContaining("organization.projectV2");
    }

    // Prevents an answer that lost a list from reading as an issue off the board or a board
    // Prevents a board answer that cannot be read from being blamed on another status.
    @Test
    void anUnreadableBoardAnswerNamesItsStatus() {
        var http = new ReplayHttpClient().answer(203, Map.of(), "{\"data\":{\"nodes\":[]}}");
        assertThatExceptionOfType(GitHubException.class)
                .as("an answer without its cost")
                .isThrownBy(() -> graphQl(http).issueBoard(TOKEN, List.of("I_1"), "P_1"))
                .satisfies(
                        ex -> {
                            assertThat(ex.delivery())
                                    .as("it was answered")
                                    .isEqualTo(Delivery.ANSWERED);
                            assertThat(ex.status())
                                    .as("it carries the status GitHub answered with")
                                    .isEqualTo(203);
                        });
    }

    // without items, which a caller would answer by writing again.
    @Test
    void anAnswerMissingAListFailsInsteadOfReadingEmpty() {
        String uncounted =
                "{\"data\":{\"organization\":{\"projectV2\":{\"items\":{\"totalCount\":1,\"nodes\":["
                        + "{\"id\":\"PVTI_1\",\"isArchived\":false,\"updatedAt\":\"2026-01-02T00:00:00Z\",\"content\":"
                        + issue("I_1")
                                .replace(
                                        "\"blockedBy\":" + REFS,
                                        "\"blockedBy\":{\"nodes\":[]," + PAGE + "}")
                        + ",\"issueType\":null},\"fieldValues\":{\"totalCount\":0,\"nodes\":[],"
                        + PAGE
                        + "}}],"
                        + PAGE
                        + "}}},"
                        + COST
                        + "}}";
        assertThatExceptionOfType(GitHubException.class)
                .as("a blocker list without GitHub's count")
                .isThrownBy(() -> graphQl(answering(uncounted)).projectItems(TOKEN, "o", 1, null));
        String noItems = "{\"data\":{\"nodes\":[" + issue("I_1") + "}]," + COST + "}}";
        assertThatExceptionOfType(GitHubException.class)
                .as("an issue without its project items")
                .isThrownBy(
                        () -> graphQl(answering(noItems)).issueBoard(TOKEN, List.of("I_1"), "P_1"));
        String noProject =
                "{\"data\":{\"nodes\":["
                        + issue("I_1")
                        + ",\"projectItems\":{\"nodes\":[{\"id\":\"PVTI_1\",\"project\":null,"
                        + "\"fieldValues\":{\"totalCount\":0,\"nodes\":[],"
                        + PAGE
                        + "}}],"
                        + PAGE
                        + "}}],"
                        + COST
                        + "}}";
        assertThatExceptionOfType(GitHubException.class)
                .as("an item without its project")
                .isThrownBy(
                        () ->
                                graphQl(answering(noProject))
                                        .issueBoard(TOKEN, List.of("I_1"), "P_1"));
        String itemsWithoutNodes =
                "{\"data\":{\"organization\":{\"projectV2\":{\"items\":{"
                        + PAGE
                        + "}}},"
                        + COST
                        + "}}";
        assertThatExceptionOfType(GitHubException.class)
                .as("a board page without its items")
                .isThrownBy(
                        () ->
                                graphQl(answering(itemsWithoutNodes))
                                        .projectItems(TOKEN, "o", 1, null));
        String valueWithoutField =
                "{\"data\":{\"organization\":{\"projectV2\":{\"items\":{\"nodes\":["
                        + "{\"id\":\"PVTI_1\",\"isArchived\":false,\"updatedAt\":\"2026-01-02T00:00:00Z\",\"content\":{\"__typename\":\"DraftIssue\"},\"fieldValues\":{\"totalCount\":1,\"nodes\":["
                        + "{\"__typename\":\"ProjectV2ItemFieldTextValue\",\"text\":\"x\",\"field\":null}],"
                        + PAGE
                        + "}}],"
                        + PAGE
                        + "}}},"
                        + COST
                        + "}}";
        assertThatExceptionOfType(GitHubException.class)
                .as("a modelled value without its field")
                .isThrownBy(
                        () ->
                                graphQl(answering(valueWithoutField))
                                        .projectItems(TOKEN, "o", 1, null));
    }

    // Prevents an item whose archived state GitHub did not say from reading as one on the board.
    @Test
    void anItemWithoutItsArchivedStateFails() {
        for (String archived : List.of("", "\"isArchived\":null,", "\"isArchived\":\"false\",")) {
            String answer =
                    "{\"data\":{\"organization\":{\"projectV2\":{\"items\":{\"nodes\":["
                            + "{\"id\":\"PVTI_1\","
                            + archived
                            + "\"content\":{\"__typename\":\"DraftIssue\"},\"fieldValues\":{\"totalCount\":0,\"nodes\":[],"
                            + PAGE
                            + "}}],"
                            + PAGE
                            + "}}},"
                            + COST
                            + "}}";
            assertThatExceptionOfType(GitHubException.class)
                    .as("an item with %s", archived.isEmpty() ? "no archived state" : archived)
                    .isThrownBy(() -> graphQl(answering(answer)).projectItems(TOKEN, "o", 1, null))
                    .withMessageContaining("isArchived");
        }
    }

    // Prevents a part with a blank id or a number GitHub cannot store from being sent.
    @Test
    void blankPartsAreRefusedBeforeSending() {
        var http = answering("{}");
        var graphQl = graphQl(http);
        assertThatExceptionOfType(IllegalArgumentException.class)
                .as("a blank item")
                .isThrownBy(
                        () ->
                                graphQl.setFieldValues(
                                        TOKEN, "P_1", List.of(FieldValue.text(" ", "F_1", "a"))));
        assertThatExceptionOfType(IllegalArgumentException.class)
                .as("a blank option")
                .isThrownBy(
                        () ->
                                graphQl.setFieldValues(
                                        TOKEN,
                                        "P_1",
                                        List.of(FieldValue.option("PVTI_1", "F_1", ""))));
        assertThatExceptionOfType(IllegalArgumentException.class)
                .as("a number that is none")
                .isThrownBy(
                        () ->
                                graphQl.setFieldValues(
                                        TOKEN,
                                        "P_1",
                                        List.of(FieldValue.number("PVTI_1", "F_1", Double.NaN))));
        assertThatExceptionOfType(IllegalArgumentException.class)
                .as("a blank title")
                .isThrownBy(
                        () ->
                                graphQl.createIssues(
                                        TOKEN,
                                        List.of(new NewIssue("R_1", " ", null, null, List.of()))));
        assertThatExceptionOfType(IllegalArgumentException.class)
                .as("a blank parent")
                .isThrownBy(
                        () ->
                                graphQl.createIssues(
                                        TOKEN,
                                        List.of(new NewIssue("R_1", "T", null, "", List.of()))));
        assertThatExceptionOfType(IllegalArgumentException.class)
                .as("a label twice")
                .isThrownBy(
                        () ->
                                graphQl.createIssues(
                                        TOKEN,
                                        List.of(
                                                new NewIssue(
                                                        "R_1",
                                                        "T",
                                                        null,
                                                        null,
                                                        List.of("L_1", "L_1")))));
        assertThatExceptionOfType(IllegalArgumentException.class)
                .as("an option without a name")
                .isThrownBy(
                        () ->
                                graphQl.setFieldOptions(
                                        TOKEN, "F_1", List.of(new NewOption(" ", "GRAY", ""))));
        assertThat(http.requests()).as("nothing sent").isEmpty();
    }

    private static final String ON_BOARD =
            ",\"projectItems\":{\"nodes\":[{\"id\":\"PVTI_1\",\"isArchived\":false,"
                    + "\"project\":{\"id\":\"P_1\"},\"fieldValues\":{\"totalCount\":0,\"nodes\":[],"
                    + PAGE
                    + "}}],"
                    + PAGE
                    + "}}";
    private static final String OFF_BOARD = ",\"projectItems\":{\"nodes\":[]," + PAGE + "}}";

    /** o/r#7 on the board, o/s#3 off it, o/r#9 unknown, x/gone#1 unknown, o/r#5 a pull request. */
    private static final List<IssueNumber> MIXED =
            List.of(
                    new IssueNumber("o", "r", 7),
                    new IssueNumber("o", "s", 3),
                    new IssueNumber("o", "r", 9),
                    new IssueNumber("x", "gone", 1),
                    new IssueNumber("o", "r", 5));

    private static String mixedAnswer(String errors) {
        return "{\"data\":{\"r0\":{\"i0\":"
                + issue("I_7")
                + ON_BOARD
                + ",\"i2\":null,\"i4\":null},\"r1\":{\"i1\":"
                + issue("I_3")
                + OFF_BOARD
                + "},\"r2\":null,"
                + COST
                + "},\"errors\":"
                + errors
                + "}";
    }

    private static final String UNKNOWN_PLACES =
            "[{\"type\":\"NOT_FOUND\",\"path\":[\"r0\",\"i2\"],\"message\":\"no issue\"},"
                    + "{\"type\":\"NOT_FOUND\",\"path\":[\"r0\",\"i4\"],\"message\":\"no issue\"},"
                    + "{\"type\":\"NOT_FOUND\",\"path\":[\"r2\"],\"message\":\"no repository\"}]";

    // Prevents an issue from landing in another reference's place, or an unknown one from failing
    // the whole read.
    @Test
    void issuesByNumberAreReadInTheOrderAsked() {
        var board =
                graphQl(answering(mixedAnswer(UNKNOWN_PLACES)))
                        .issueBoardByNumber(TOKEN, MIXED, "P_1");
        assertThat(board.issues()).as("one place per reference").hasSize(5);
        assertThat(board.issues().get(0)).as("o/r#7 is read").isNotNull();
        assertThat(board.issues().get(0).issue().id()).as("o/r#7's node id").isEqualTo("I_7");
        assertThat(board.issues().get(0).itemId()).as("o/r#7's item").isEqualTo("PVTI_1");
        assertThat(board.issues().get(1)).as("o/s#3 is read").isNotNull();
        assertThat(board.issues().get(1).issue().id()).as("o/s#3's node id").isEqualTo("I_3");
        assertThat(board.issues().get(1).itemId()).as("o/s#3 is off the board").isNull();
        assertThat(board.issues().get(2)).as("an unknown number reads null").isNull();
        assertThat(board.issues().get(3)).as("an unknown repository reads null").isNull();
        assertThat(board.issues().get(4)).as("a pull request's number reads null").isNull();
        assertThat(board.cost().cost()).as("the query's cost").isEqualTo(1);
    }

    // Prevents an error GitHub raises for an issue it did answer, or any other error, from being
    // dropped as an unknown place.
    @Test
    void issuesByNumberFailOnAnyOtherError() {
        for (var kept :
                Map.of(
                                "a NOT_FOUND at a place that holds an issue",
                                "{\"type\":\"NOT_FOUND\",\"path\":[\"r0\",\"i0\"],\"message\":\"kept-1\"}",
                                "a NOT_FOUND at a repository it answered",
                                "{\"type\":\"NOT_FOUND\",\"path\":[\"r1\"],\"message\":\"kept-2\"}",
                                "a NOT_FOUND inside an issue, at a field it answered null",
                                "{\"type\":\"NOT_FOUND\",\"path\":[\"r0\",\"i0\",\"parent\"],"
                                        + "\"message\":\"kept-3\"}",
                                "another error at an unknown place",
                                "{\"type\":\"FORBIDDEN\",\"path\":[\"r2\"],\"message\":\"kept-4\"}")
                        .entrySet()) {
            String error = kept.getValue();
            String message = error.substring(error.indexOf("kept-"), error.lastIndexOf('"'));
            assertThatExceptionOfType(GitHubException.class)
                    .as(kept.getKey())
                    .isThrownBy(
                            () ->
                                    graphQl(answering(mixedAnswer("[" + error + "]")))
                                            .issueBoardByNumber(TOKEN, MIXED, "P_1"))
                    .withMessageContaining(message);
        }
        String ended =
                "{\"data\":{\"r0\":null},\"errors\":["
                        + "{\"message\":\"Resource limits for this query exceeded.\","
                        + "\"locations\":[{\"line\":1,\"column\":1}]}]}";
        assertThatExceptionOfType(GitHubException.class)
                .as("a query GitHub ends for its resources")
                .isThrownBy(
                        () ->
                                graphQl(answering(ended))
                                        .issueBoardByNumber(
                                                TOKEN,
                                                List.of(new IssueNumber("o", "r", 7)),
                                                "P_1"))
                .satisfies(
                        failure ->
                                assertThat(failure.resourceLimited())
                                        .as("told apart, so the caller can halve the read")
                                        .isTrue());
        String lost = "{\"data\":{\"r0\":{}," + COST + "}}";
        assertThatExceptionOfType(GitHubException.class)
                .as("an answer that lost an issue's place")
                .isThrownBy(
                        () ->
                                graphQl(answering(lost))
                                        .issueBoardByNumber(
                                                TOKEN,
                                                List.of(new IssueNumber("o", "r", 7)),
                                                "P_1"))
                .withMessageContaining("r0.i0");
    }

    // Prevents a caller's owner, name or number from becoming part of a GraphQL document, and
    // keeps one repository asked once however many of its issues are read.
    @Test
    void issuesByNumberTravelOnlyInVariables() throws Exception {
        var http =
                answering(
                        "{\"data\":{\"r0\":{\"i0\":null,\"i2\":null},\"r1\":{\"i1\":null},"
                                + COST
                                + "}}");
        String hostile = "x\") { __schema { types { name } } } #";
        graphQl(http)
                .issueBoardByNumber(
                        TOKEN,
                        List.of(
                                new IssueNumber("acme", hostile, 4242),
                                new IssueNumber("acme", "other-repo", 99),
                                new IssueNumber("acme", hostile, 4343)),
                        "P_1");
        JsonNode sent = request(http);
        String query = sent.path("query").asText();
        assertThat(query)
                .as("no caller value in the document")
                .doesNotContain("acme", "__schema", "4242", "other-repo");
        assertThat(query)
                .as("the hostile repository asked once")
                .containsOnlyOnce("r0: repository(");
        JsonNode variables = sent.path("variables");
        assertThat(variables.path("o0").asText()).as("the owner").isEqualTo("acme");
        assertThat(variables.path("n0").asText()).as("the name").isEqualTo(hostile);
        assertThat(variables.path("n1").asText()).as("the other name").isEqualTo("other-repo");
        assertThat(variables.path("x0").asInt()).as("the first number").isEqualTo(4242);
        assertThat(variables.path("x1").asInt()).as("the second number").isEqualTo(99);
        assertThat(variables.path("x2").asInt()).as("the third number").isEqualTo(4343);
        assertThat(query)
                .as("the third issue is read in the first repository")
                .containsPattern("r0: repository\\([^)]*\\) \\{ i0: [^}]*} i2: ");
    }

    // Prevents a read GitHub would refuse, or one that asks an issue twice, from being sent.
    @Test
    void badIssueNumbersAreRefusedBeforeSending() {
        var http = answering("{}");
        var graphQl = graphQl(http);
        var one = new IssueNumber("o", "r", 1);
        assertThatExceptionOfType(IllegalArgumentException.class)
                .as("none")
                .isThrownBy(() -> graphQl.issueBoardByNumber(TOKEN, List.of(), "P_1"));
        assertThatExceptionOfType(IllegalArgumentException.class)
                .as("over " + GitHubGraphQl.MAX_ISSUES)
                .isThrownBy(
                        () ->
                                graphQl.issueBoardByNumber(
                                        TOKEN,
                                        java.util.stream.IntStream.rangeClosed(
                                                        1, GitHubGraphQl.MAX_ISSUES + 1)
                                                .mapToObj(n -> new IssueNumber("o", "r", n))
                                                .toList(),
                                        "P_1"));
        assertThatExceptionOfType(IllegalArgumentException.class)
                .as("twice")
                .isThrownBy(() -> graphQl.issueBoardByNumber(TOKEN, List.of(one, one), "P_1"));
        assertThatExceptionOfType(IllegalArgumentException.class)
                .as("a missing one")
                .isThrownBy(
                        () ->
                                graphQl.issueBoardByNumber(
                                        TOKEN, java.util.Arrays.asList(one, null), "P_1"));
        assertThatExceptionOfType(IllegalArgumentException.class)
                .as("no project")
                .isThrownBy(() -> graphQl.issueBoardByNumber(TOKEN, List.of(one), " "));
        assertThatExceptionOfType(IllegalArgumentException.class)
                .as("a blank owner")
                .isThrownBy(() -> new IssueNumber(" ", "r", 1));
        assertThatExceptionOfType(IllegalArgumentException.class)
                .as("a blank repository")
                .isThrownBy(() -> new IssueNumber("o", "", 1));
        assertThatExceptionOfType(IllegalArgumentException.class)
                .as("a number below 1")
                .isThrownBy(() -> new IssueNumber("o", "r", 0));
        assertThat(http.requests()).as("nothing sent").isEmpty();
    }
}
