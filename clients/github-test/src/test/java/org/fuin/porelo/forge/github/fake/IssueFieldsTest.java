package org.fuin.porelo.forge.github.fake;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import org.fuin.porelo.forge.github.GitHubClient;
import org.fuin.porelo.forge.github.GitHubGraphQl;
import org.fuin.porelo.forge.github.GitHubGraphQl.IssueFieldOption;
import org.fuin.porelo.forge.github.Strictness;
import org.fuin.porelo.forge.github.model.IssueField;
import org.fuin.porelo.forge.github.model.IssueFieldValue;
import org.fuin.porelo.forge.github.model.IssuesCreateRequest;
import org.fuin.porelo.forge.github.model.IssuesCreateRequestIssueFieldValuesInner;
import org.fuin.porelo.forge.github.model.IssuesUpdateRequest;
import org.fuin.porelo.forge.github.model.IssuesUpdateRequestIssueFieldValuesInner;
import org.fuin.porelo.forge.http.Http;
import org.fuin.porelo.forge.http.HttpObserver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The organization's issue fields and an issue's values of them: read through REST, set by an
 * issue's REST create or update, and read back through REST and GraphQL.
 */
class IssueFieldsTest {
    private static final String TOKEN = "synthetic-access-token";
    private static final String ORG = "fake-org";
    private static final String REPO = "one";

    private Board board;
    private FakeGitHub github;
    private GitHubClient client;
    private GitHubGraphQl graphQl;

    @BeforeEach
    void start() throws Exception {
        board = HandBuiltBoard.make();
        github = FakeGitHub.start(board, CostModel.measured());
        HttpClient http = HttpClient.newHttpClient();
        client =
                new GitHubClient(
                        github.base(), new Http(http, HttpObserver.NONE), Strictness.STRICT);
        graphQl =
                new GitHubGraphQl(
                        github.base(), new Http(http, HttpObserver.NONE), Strictness.STRICT);
    }

    @AfterEach
    void stop() {
        github.close();
    }

    private IssueField field(String name) {
        return client.issueFields(TOKEN, ORG).stream()
                .filter(field -> field.name().equals(name))
                .findFirst()
                .orElseThrow();
    }

    private static IssuesUpdateRequest values(
            List<IssuesUpdateRequestIssueFieldValuesInner> values) {
        return new IssuesUpdateRequest(
                null, null, null, null, null, null, null, null, values, null);
    }

    private static IssuesUpdateRequestIssueFieldValuesInner value(IssueField field, Object value) {
        return new IssuesUpdateRequestIssueFieldValuesInner(field.id(), value, null, null, null);
    }

    private List<IssueFieldOption> graphQlOptions(int number) {
        String id = HandBuiltBoard.issue(board, number).id;
        var read = graphQl.issueBoard(TOKEN, List.of(id), board.projectId());
        return read.issues().getFirst().issue().fieldOptions();
    }

    private static List<String> names(List<IssueFieldValue> values) {
        return values.stream()
                .map(value -> value.issueFieldName() + "=" + value.singleSelectOption().name())
                .toList();
    }

    // Prevents a caller that looks up Priority's id and options by name from finding other
    // fields, options or ids than the board holds.
    @Test
    void theOrganizationsFieldsAreReadAsTheBoardHoldsThem() {
        List<IssueField> fields = client.issueFields(TOKEN, ORG);

        assertThat(fields)
                .extracting(IssueField::name)
                .as("GitHub's default fields of an organization, as recorded")
                .containsExactly("Priority", "Start date", "Target date", "Effort");
        assertThat(fields)
                .extracting(field -> field.dataType().getValue())
                .containsExactly("single_select", "date", "date", "single_select");
        assertThat(fields.getFirst().options())
                .extracting(option -> option.name() + ":" + option.priority())
                .as("Priority's options in GitHub's order, each with its rank")
                .containsExactly("High:2", "Low:4", "Medium:3", "Urgent:1");
        assertThat(fields)
                .extracting(IssueField::id)
                .as("the ids the board holds")
                .isEqualTo(board.issueFields.stream().map(field -> field.id).toList());
        assertThat(fields.getFirst().options())
                .extracting(option -> option.id())
                .isEqualTo(
                        board.issueFields.getFirst().options.stream()
                                .map(Board.IssueFieldOption::id)
                                .toList());
    }

    // Prevents a caller from reading another organization's fields as this one's.
    @Test
    void anUnknownOrganizationsFieldsAreNotFound() throws Exception {
        HttpResponse<String> answer = Raw.send(github, "GET", "/orgs/other-org/issue-fields", "");

        assertThat(answer.statusCode()).isEqualTo(404);
    }

    // Prevents a Priority written with no read before it from being lost: the update's answer,
    // a REST read and the GraphQL board read all hold it.
    @Test
    void aPrioritySetByAnUpdateReadsBackInRestAndGraphQl() {
        IssueField priority = field("Priority");

        var answer =
                client.updateIssue(TOKEN, ORG, REPO, 1, values(List.of(value(priority, "High"))));

        assertThat(names(answer.issueFieldValues()))
                .as("the update's answer")
                .containsExactly("Priority=High");
        IssueFieldValue written = answer.issueFieldValues().getFirst();
        assertThat(written.issueFieldId()).isEqualTo(priority.id());
        assertThat(written.dataType().getValue()).isEqualTo("single_select");
        assertThat(written.singleSelectOption().id()).isEqualTo(optionId(priority, "High"));
        assertThat(((Number) written.value()).longValue())
                .as("the value is the option's id, as recorded")
                .isEqualTo(optionId(priority, "High"));
        assertThat(names(client.issue(TOKEN, ORG, REPO, 1).issueFieldValues()))
                .as("a REST read")
                .containsExactly("Priority=High");
        assertThat(graphQlOptions(1))
                .as("the GraphQL board read")
                .containsExactly(new IssueFieldOption("Priority", "High"));
        assertThat(graphQlOptions(2)).as("another issue keeps none").isEmpty();
    }

    // Prevents an issue made with a Priority from losing it.
    @Test
    void aPrioritySetWhenAnIssueIsMadeReadsBack() {
        IssueField priority = field("Priority");
        var request =
                new IssuesCreateRequest(
                        "New",
                        null,
                        null,
                        null,
                        null,
                        List.of(new IssuesCreateRequestIssueFieldValuesInner(priority.id(), "Low")),
                        null,
                        null);

        var made = client.createIssue(TOKEN, ORG, REPO, request);

        assertThat(names(made.issueFieldValues())).containsExactly("Priority=Low");
        assertThat(names(client.issue(TOKEN, ORG, REPO, made.number()).issueFieldValues()))
                .containsExactly("Priority=Low");
    }

    // Prevents an update from merging its values into the old ones: GitHub replaces the whole
    // list with the one sent.
    @Test
    void aSecondUpdateKeepsOnlyWhatItSent() {
        IssueField priority = field("Priority");
        IssueField effort = field("Effort");
        client.updateIssue(TOKEN, ORG, REPO, 1, values(List.of(value(priority, "High"))));

        var answer = client.updateIssue(TOKEN, ORG, REPO, 1, values(List.of(value(effort, "Low"))));

        assertThat(names(answer.issueFieldValues())).containsExactly("Effort=Low");
        assertThat(names(client.issue(TOKEN, ORG, REPO, 1).issueFieldValues()))
                .containsExactly("Effort=Low");
        assertThat(graphQlOptions(1)).containsExactly(new IssueFieldOption("Effort", "Low"));
    }

    // Prevents an unknown option or field from being stored, or a refused update from applying
    // its other parts.
    @Test
    void anUnknownOptionOrFieldIsRefusedAndChangesNothing() throws Exception {
        IssueField priority = field("Priority");
        client.updateIssue(TOKEN, ORG, REPO, 1, values(List.of(value(priority, "High"))));
        Instant before = HandBuiltBoard.issue(board, 1).updatedAt;
        board.clock(Clock.fixed(HandBuiltBoard.START.plusSeconds(600), ZoneOffset.UTC));

        for (String values :
                List.of(
                        "[{\"field_id\":" + priority.id() + ",\"value\":\"Nope\"}]",
                        "[{\"field_id\":999999,\"value\":\"High\"}]")) {
            HttpResponse<String> answer =
                    Raw.send(
                            github,
                            "PATCH",
                            "/repos/fake-org/one/issues/1",
                            "{\"title\":\"Changed\",\"issue_field_values\":" + values + "}");

            assertThat(answer.statusCode()).as(values).isEqualTo(422);
            JsonNode body = Raw.JSON.readTree(answer.body());
            assertThat(body.path("message").asText()).isEqualTo("Validation Failed");
            assertThat(body.path("errors").isArray()).isTrue();
        }
        var read = client.issue(TOKEN, ORG, REPO, 1);
        assertThat(names(read.issueFieldValues())).containsExactly("Priority=High");
        assertThat(read.title()).as("the title sent beside it").isEqualTo("Issue 1");
        assertThat(HandBuiltBoard.issue(board, 1).updatedAt).isEqualTo(before);
    }

    // Prevents a reader that watches the item's or the project's time from missing a field set
    // on an issue: GitHub moves the issue's, the item's about 1 s later, and the project's to the
    // item's.
    @Test
    void aFieldSetMovesTheIssueThenItsItemAndTheProject() {
        IssueField priority = field("Priority");
        Instant at = HandBuiltBoard.START.plusSeconds(60);
        board.clock(Clock.fixed(at, ZoneOffset.UTC));

        client.updateIssue(TOKEN, ORG, REPO, 1, values(List.of(value(priority, "Urgent"))));

        Board.Issue issue = HandBuiltBoard.issue(board, 1);
        assertThat(issue.updatedAt).as("the issue's").isEqualTo(at);
        assertThat(board.itemOf(issue.id).updatedAt)
                .as("the item's, 1 s after")
                .isEqualTo(at.plusSeconds(1));
        assertThat(board.projectUpdatedAt).as("the project's").isEqualTo(at.plusSeconds(1));

        Instant later = at.plusSeconds(60);
        board.clock(Clock.fixed(later, ZoneOffset.UTC));
        client.updateIssue(TOKEN, ORG, REPO, 1, values(List.of()));
        assertThat(issue.updatedAt).as("a field removed, the issue's").isEqualTo(later);
        assertThat(board.itemOf(issue.id).updatedAt).isEqualTo(later.plusSeconds(1));
        assertThat(board.projectUpdatedAt).isEqualTo(later.plusSeconds(1));
        assertThat(graphQlOptions(1)).as("every value removed").isEmpty();
    }

    // Prevents a poll from seeing the project's time run back: a change in the second after a field
    // set, whose item GitHub moves a second ahead, leaves the project's time where it is.
    @Test
    void theProjectsTimeNeverRunsBack() {
        IssueField priority = field("Priority");
        Instant at = HandBuiltBoard.START.plusSeconds(60);
        board.clock(Clock.fixed(at, ZoneOffset.UTC));
        client.updateIssue(TOKEN, ORG, REPO, 1, values(List.of(value(priority, "Urgent"))));

        Edits.move(board, 1, "Done");

        assertThat(board.projectUpdatedAt).isEqualTo(at.plusSeconds(1));
    }

    // Prevents an unchanged value from looking new to a caller that tells values by their node id:
    // a value sent again keeps its id, as GitHub's recordings show, and a changed one does not.
    @Test
    void aValueSentAgainKeepsItsId() {
        IssueField priority = field("Priority");
        client.updateIssue(TOKEN, ORG, REPO, 1, values(List.of(value(priority, "High"))));
        String first = HandBuiltBoard.issue(board, 1).fieldValues.get(priority.id()).nodeId();

        client.updateIssue(TOKEN, ORG, REPO, 1, values(List.of(value(priority, "High"))));
        String again = HandBuiltBoard.issue(board, 1).fieldValues.get(priority.id()).nodeId();
        client.updateIssue(TOKEN, ORG, REPO, 1, values(List.of(value(priority, "Low"))));
        String changed = HandBuiltBoard.issue(board, 1).fieldValues.get(priority.id()).nodeId();

        assertThat(again).isEqualTo(first);
        assertThat(changed).isNotEqualTo(first);
    }

    private static long optionId(IssueField field, String name) {
        return field.options().stream()
                .filter(option -> option.name().equals(name))
                .findFirst()
                .orElseThrow()
                .id();
    }
}
