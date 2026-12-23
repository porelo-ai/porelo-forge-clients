package org.fuin.porelo.forge.github;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.forge.github.GitHubGraphQl.FieldOption;
import org.fuin.porelo.forge.github.GitHubGraphQl.IssueMark;
import org.fuin.porelo.forge.github.GitHubGraphQl.Look;
import org.fuin.porelo.forge.github.GitHubGraphQl.ProjectField;
import org.fuin.porelo.forge.github.GitHubGraphQl.RepositoryMark;
import org.fuin.porelo.forge.github.replay.ReplayHttpClient;
import org.fuin.porelo.forge.http.Http;
import org.fuin.porelo.forge.http.HttpObserver;
import org.junit.jupiter.api.Test;

/** A poll's look in one query: its document and variables, and which errors it drops. */
class GitHubLookTest {
    private static final URI BASE = URI.create("https://api.github.com/");
    private static final String TOKEN = "synthetic-access-token";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final List<String> REPOSITORIES =
            List.of("fixture-org/present", "fixture-org/no-such-repository-here");
    private static final List<String> UNKNOWN_ID = List.of("I_kwDOnosuchissue");

    private static final String DOCUMENT =
            "query Look($project: ID!, $o0: String!, $n0: String!, $o1: String!, $n1: String!,"
                    + " $issues: [ID!]!) {"
                    + " node(id: $project) { ... on ProjectV2 { updatedAt items { totalCount }"
                    + " fields(first: 100) { nodes { __typename"
                    + " ... on ProjectV2FieldCommon { id databaseId name dataType }"
                    + " ... on ProjectV2SingleSelectField { options { id name color description } } }"
                    + " pageInfo { hasNextPage endCursor } } } }"
                    + " r0: repository(owner: $o0, name: $n0) { issues(states: OPEN) { totalCount }"
                    + " newest: issues(orderBy: {field: UPDATED_AT, direction: DESC},"
                    + " first: 1) { nodes { updatedAt } } }"
                    + " r1: repository(owner: $o1, name: $n1) { issues(states: OPEN) { totalCount }"
                    + " newest: issues(orderBy: {field: UPDATED_AT, direction: DESC},"
                    + " first: 1) { nodes { updatedAt } } }"
                    + " nodes(ids: $issues) { ... on Issue { id updatedAt state } }"
                    + " rateLimit { cost remaining resetAt } }";

    /**
     * GitHub's answer to this document with two repositories, one unknown, and one unknown id, as
     * recorded, with the names replaced by fixture names. The token that recorded it saw no
     * project, so the project's {@code node} is made by hand in the shape the document asks for.
     */
    private static final String FIELDS =
            "\"fields\":{\"nodes\":["
                    + "{\"__typename\":\"ProjectV2Field\",\"id\":\"PVTF_title\",\"databaseId\":11,"
                    + "\"name\":\"Title\",\"dataType\":\"TITLE\"},"
                    + "{\"__typename\":\"ProjectV2SingleSelectField\",\"id\":\"PVTSSF_status\","
                    + "\"databaseId\":12,\"name\":\"Status\",\"dataType\":\"SINGLE_SELECT\","
                    + "\"options\":[{\"id\":\"o1\",\"name\":\"Todo\",\"color\":\"GRAY\","
                    + "\"description\":\"\"}]},"
                    + "{\"__typename\":\"ProjectV2IterationField\"}],"
                    + "\"pageInfo\":{\"hasNextPage\":%s,\"endCursor\":\"Mw\"}}";

    private static final String PROJECT =
            "\"node\":{\"updatedAt\":\"2026-12-01T10:00:00Z\",\"items\":{\"totalCount\":3500},"
                    + FIELDS.formatted("false")
                    + "},";

    private static String recorded(String project, String errors) {
        return "{\"data\":{"
                + project
                + "\"r0\":{\"issues\":{\"totalCount\":2},"
                + "\"newest\":{\"nodes\":[{\"updatedAt\":\"2026-11-20T11:33:12Z\"}]}},"
                + "\"r1\":null,\"nodes\":[null],"
                + "\"rateLimit\":{\"cost\":1,\"remaining\":4318,\"resetAt\":\"2026-12-09T15:36:42Z\"}},"
                + "\"errors\":"
                + errors
                + "}";
    }

    private static final String RECORDED_ERRORS =
            "[{\"type\":\"NOT_FOUND\",\"path\":[\"r1\"],\"locations\":[{\"line\":4,\"column\":3}],"
                    + "\"message\":\"Could not resolve to a Repository with the name"
                    + " 'fixture-org/no-such-repository-here'.\"},"
                    + "{\"type\":\"NOT_FOUND\",\"path\":[\"nodes\",0],"
                    + "\"locations\":[{\"line\":6,\"column\":3}],"
                    + "\"message\":\"Could not resolve to a node with the global id of"
                    + " 'I_kwDOnosuchissue'\"}]";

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

    // Prevents the look from growing into several requests, or its document or variables from
    // drifting from what GitHub was measured to accept.
    @Test
    void theLookIsOneDocumentWithItsValuesInVariables() throws Exception {
        var http = answering(recorded(PROJECT, RECORDED_ERRORS));

        graphQl(http).look(TOKEN, "PVT_1", REPOSITORIES, UNKNOWN_ID);

        JsonNode sent = request(http);
        assertThat(sent.path("query").asText()).isEqualTo(DOCUMENT);
        assertThat(JSON.convertValue(sent.path("variables"), Map.class))
                .isEqualTo(
                        Map.of(
                                "project", "PVT_1",
                                "o0", "fixture-org",
                                "n0", "present",
                                "o1", "fixture-org",
                                "n1", "no-such-repository-here",
                                "issues", UNKNOWN_ID));
    }

    // Prevents an unknown repository or id from failing the whole look, or a known one from being
    // read wrong.
    @Test
    void theRecordedAnswerReadsWithTheUnknownLeftOut() {
        Look look =
                graphQl(answering(recorded(PROJECT, RECORDED_ERRORS)))
                        .look(TOKEN, "PVT_1", REPOSITORIES, UNKNOWN_ID);

        assertThat(look.projectUpdatedAt()).isEqualTo(Instant.parse("2026-12-01T10:00:00Z"));
        assertThat(look.itemCount()).isEqualTo(3500);
        assertThat(look.repositories())
                .as("the unknown repository is absent")
                .containsExactly(
                        Map.entry(
                                "fixture-org/present",
                                new RepositoryMark(Instant.parse("2026-11-20T11:33:12Z"), 2)));
        assertThat(look.issues()).as("the unknown id is absent").isEmpty();
        assertThat(look.cost().cost()).isEqualTo(1);
    }

    // Prevents the look's fields from being read otherwise than the read of the project's fields
    // reads them, or a project with more fields than the look holds from reading as complete.
    @Test
    void theFieldsAreReadAsTheReadOfFieldsReadsThem() {
        Look look =
                graphQl(answering(recorded(PROJECT, RECORDED_ERRORS)))
                        .look(TOKEN, "PVT_1", REPOSITORIES, UNKNOWN_ID);
        String more =
                "\"node\":{\"updatedAt\":\"2026-12-01T10:00:00Z\",\"items\":{\"totalCount\":3500},"
                        + FIELDS.formatted("true")
                        + "},";
        Look cut =
                graphQl(answering(recorded(more, RECORDED_ERRORS)))
                        .look(TOKEN, "PVT_1", REPOSITORIES, UNKNOWN_ID);

        assertThat(look.fields())
                .as("a field of no common kind is left out")
                .containsExactly(
                        new ProjectField("PVTF_title", "Title", "TITLE", List.of(), 11),
                        new ProjectField(
                                "PVTSSF_status",
                                "Status",
                                "SINGLE_SELECT",
                                List.of(new FieldOption("o1", "Todo", "GRAY", "")),
                                12));
        assertThat(look.moreFields()).isFalse();
        assertThat(cut.moreFields()).as("more fields than one page").isTrue();
        assertThat(cut.fields()).isEqualTo(look.fields());
    }

    // Prevents a look whose answer lost the project's fields from reading as a project without
    // fields, which a poll would take for a change.
    @Test
    void aLookWithoutFieldsFails() {
        String noFields =
                "\"node\":{\"updatedAt\":\"2026-12-01T10:00:00Z\",\"items\":{\"totalCount\":3500}},";
        String noPage =
                "\"node\":{\"updatedAt\":\"2026-12-01T10:00:00Z\",\"items\":{\"totalCount\":3500},"
                        + "\"fields\":{\"nodes\":[]}},";
        for (var broken : Map.of(noFields, "fields", noPage, "pageInfo").entrySet()) {
            assertThatExceptionOfType(GitHubException.class)
                    .as(broken.getKey())
                    .isThrownBy(
                            () ->
                                    graphQl(answering(recorded(broken.getKey(), RECORDED_ERRORS)))
                                            .look(TOKEN, "PVT_1", REPOSITORIES, UNKNOWN_ID))
                    .withMessageContaining("could not be read: " + broken.getValue());
        }
    }

    // Prevents a poll from settling a mark by its own clock, which may run ahead of GitHub's: the
    // look carries GitHub's time of the answer, and none when GitHub sent none it can read.
    @Test
    void theLookCarriesGitHubsTimeOfTheAnswer() {
        String body = recorded(PROJECT, RECORDED_ERRORS);
        Look dated =
                graphQl(
                                new ReplayHttpClient()
                                        .answer(
                                                200,
                                                Map.of(
                                                        "date",
                                                        List.of("Wed, 09 Dec 2026 16:58:07 GMT")),
                                                body))
                        .look(TOKEN, "PVT_1", REPOSITORIES, UNKNOWN_ID);
        Look undated = graphQl(answering(body)).look(TOKEN, "PVT_1", REPOSITORIES, UNKNOWN_ID);
        Look unreadable =
                graphQl(
                                new ReplayHttpClient()
                                        .answer(200, Map.of("date", List.of("yesterday")), body))
                        .look(TOKEN, "PVT_1", REPOSITORIES, UNKNOWN_ID);

        assertThat(dated.answeredAt()).isEqualTo(Instant.parse("2026-12-09T16:58:07Z"));
        assertThat(undated.answeredAt()).as("no Date header").isNull();
        assertThat(unreadable.answeredAt()).as("a Date header that is no date").isNull();
    }

    // Prevents an error GitHub raises for anything but an unknown repository or id from being
    // dropped with them.
    @Test
    void everyOtherErrorFailsTheLook() {
        String forbidden =
                "[{\"type\":\"FORBIDDEN\",\"path\":[\"r1\"],\"message\":\"kept-forbidden\"}]";
        String answered =
                "[{\"type\":\"NOT_FOUND\",\"path\":[\"r0\"],\"message\":\"kept-answered\"}]";
        String project =
                "[{\"type\":\"NOT_FOUND\",\"path\":[\"node\"],\"message\":\"kept-project\"}]";
        for (var kept :
                Map.of(
                                "a FORBIDDEN at an unknown repository",
                                recorded(PROJECT, forbidden),
                                "a NOT_FOUND at a repository it answered",
                                recorded(PROJECT, answered),
                                "a NOT_FOUND at the project, answered null",
                                recorded("\"node\":null,", project))
                        .entrySet()) {
            String body = kept.getValue();
            String message = body.substring(body.indexOf("kept-"), body.lastIndexOf("\"}]"));
            assertThatExceptionOfType(GitHubException.class)
                    .as(kept.getKey())
                    .isThrownBy(
                            () ->
                                    graphQl(answering(body))
                                            .look(TOKEN, "PVT_1", REPOSITORIES, UNKNOWN_ID))
                    .withMessageContaining(message);
        }
    }

    // Prevents a node of another kind from reading as an issue, or an issue's state from being
    // lost.
    @Test
    void onlyIssuesAreMarked() {
        String body =
                "{\"data\":"
                        + "{"
                        + PROJECT
                        + "\"nodes\":[{\"id\":\"I_1\",\"updatedAt\":\"2026-12-02T00:00:00Z\","
                        + "\"state\":\"CLOSED\"},{},"
                        + "{\"id\":\"I_3\",\"updatedAt\":\"2026-12-03T00:00:00Z\",\"state\":\"OPEN\"}],"
                        + "\"rateLimit\":{\"cost\":1,\"remaining\":4999,\"resetAt\":\"2026-12-09T15:00:00Z\"}}}";

        Look look =
                graphQl(answering(body))
                        .look(TOKEN, "PVT_1", List.of(), List.of("I_1", "PVTI_2", "I_3"));

        assertThat(look.issues())
                .containsExactly(
                        Map.entry(
                                "I_1", new IssueMark(Instant.parse("2026-12-02T00:00:00Z"), false)),
                        Map.entry(
                                "I_3", new IssueMark(Instant.parse("2026-12-03T00:00:00Z"), true)));
        assertThat(look.repositories()).isEmpty();
    }

    // Prevents an answer that lost a repository's place or an issue's id from reading as nothing
    // changed.
    @Test
    void aBrokenAnswerFails() {
        String lostRepository =
                "{\"data\":{"
                        + PROJECT
                        + "\"rateLimit\":{\"cost\":1,\"remaining\":4999,\"resetAt\":\"2026-12-09T15:00:00Z\"}}}";
        assertThatExceptionOfType(GitHubException.class)
                .isThrownBy(
                        () ->
                                graphQl(answering(lostRepository))
                                        .look(TOKEN, "PVT_1", List.of("o/r"), List.of()))
                .withMessageContaining("r0");
        String otherId =
                "{\"data\":{"
                        + PROJECT
                        + "\"nodes\":[{\"id\":\"I_9\",\"updatedAt\":\"2026-12-02T00:00:00Z\","
                        + "\"state\":\"OPEN\"}],"
                        + "\"rateLimit\":{\"cost\":1,\"remaining\":4999,\"resetAt\":\"2026-12-09T15:00:00Z\"}}}";
        assertThatExceptionOfType(GitHubException.class)
                .as("an issue in another id's place")
                .isThrownBy(
                        () ->
                                graphQl(answering(otherId))
                                        .look(TOKEN, "PVT_1", List.of(), List.of("I_1")));
    }

    // Prevents a caller's owner or name from becoming part of the document, and an empty list from
    // sending a part GitHub was never measured to answer.
    @Test
    void callerValuesTravelOnlyInVariablesAndEmptyPartsAreLeftOut() throws Exception {
        String hostile = "x\") { __schema { types { name } } } #";
        var http =
                answering(
                        "{\"data\":{"
                                + PROJECT
                                + "\"r0\":{\"issues\":{\"totalCount\":0},\"newest\":{\"nodes\":[]}},"
                                + "\"rateLimit\":{\"cost\":1,\"remaining\":4999,"
                                + "\"resetAt\":\"2026-12-09T15:00:00Z\"}}}");

        Look look = graphQl(http).look(TOKEN, "PVT_1", List.of("acme/" + hostile), List.of());

        String query = request(http).path("query").asText();
        assertThat(query).as("no caller text in the document").doesNotContain(hostile);
        assertThat(query).as("no issue part without ids").doesNotContain("nodes(ids:");
        assertThat(look.repositories())
                .as("no open issue reads as no newest")
                .containsExactly(Map.entry("acme/" + hostile, new RepositoryMark(null, 0)));
    }

    // Prevents a look GitHub would refuse, or one whose answer could not be keyed, from being sent.
    @Test
    void aLookOutsideItsBoundsIsNotSent() {
        GitHubGraphQl graphQl = graphQl(answering("{}"));
        List<String> many = new ArrayList<>();
        for (int index = 0; index <= GitHubGraphQl.MAX_LOOK_REPOSITORIES; index++)
            many.add("o/r" + index);
        List<String> ids = new ArrayList<>();
        for (int index = 0; index <= GitHubGraphQl.MAX_ISSUES; index++) ids.add("I_" + index);
        for (var refused :
                Map.of(
                                "too many repositories",
                                (Runnable) () -> graphQl.look(TOKEN, "P", many, List.of()),
                                "too many ids",
                                () -> graphQl.look(TOKEN, "P", List.of(), ids),
                                "a blank id",
                                () -> graphQl.look(TOKEN, "P", List.of(), List.of(" ")),
                                "an id twice",
                                () -> graphQl.look(TOKEN, "P", List.of(), List.of("I", "I")),
                                "a repository without its owner",
                                () -> graphQl.look(TOKEN, "P", List.of("r"), List.of()),
                                "a repository with a blank name",
                                () -> graphQl.look(TOKEN, "P", List.of("o/ "), List.of()),
                                "a repository twice",
                                () -> graphQl.look(TOKEN, "P", List.of("o/r", "o/r"), List.of()),
                                "a blank project",
                                () -> graphQl.look(TOKEN, " ", List.of(), List.of()))
                        .entrySet()) {
            assertThatIllegalArgumentException()
                    .as(refused.getKey())
                    .isThrownBy(refused.getValue()::run);
        }
    }
}
