package org.fuin.porelo.forge.github.fake;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.Test;

/**
 * A GraphQL read's cost as GitHub computes it: the requests every connection would need at its
 * {@code first} or {@code last}, nested connections multiplied, divided by 100 and rounded, at
 * least 1.
 */
class GraphQlCostTest {
    /** Every recording of a GraphQL read whose answer holds its cost. */
    private static final List<String> RECORDED =
            List.of(
                    "issueBlockedBy",
                    "issueBoard",
                    "issueBoardByNumber",
                    "issueLabels",
                    "issueSubIssues",
                    "itemValues",
                    "keptItemStampsUpdatedSince",
                    "keptItemsUpdatedSince",
                    "projectFields",
                    "openIssueIds",
                    "projectItemStamps",
                    "projectItemStampsLean",
                    "projectItemValues",
                    "projectItems",
                    "projectItemsByRepo",
                    "projectItemsUnknownFilter",
                    "projectItemsUpdatedSince",
                    "readIssueComments",
                    "statusChanges");

    private static JsonNode recording(String name) throws IOException {
        try (InputStream in =
                GraphQlCostTest.class.getResourceAsStream(
                        "/org/fuin/porelo/forge/github/recordings/" + name + ".json")) {
            assertThat(in).as(name).isNotNull();
            return Raw.JSON.readTree(in);
        }
    }

    // Prevents a cost that counts the nodes answered rather than the maxima asked, which would
    // let a program read a page of few items for less than GitHub charges for it.
    @Test
    void everyRecordedReadCostsWhatGitHubCharged() throws Exception {
        SoftAssertions softly = new SoftAssertions();
        try (var github = FakeGitHub.start(HandBuiltBoard.make(), CostModel.measured())) {
            for (String name : RECORDED) {
                JsonNode recorded = recording(name);
                JsonNode request = recorded.path("request_body");
                JsonNode body =
                        recorded.path("body").isTextual()
                                ? Raw.JSON.readTree(recorded.path("body").asText())
                                : recorded.path("body");
                int charged = body.path("data").path("rateLimit").path("cost").asInt(-1);

                JsonNode answer =
                        Raw.graphQl(
                                github, request.path("query").asText(), request.path("variables"));

                softly.assertThat(answer.path("data").path("rateLimit").path("cost").asInt(-1))
                        .as(name)
                        .isEqualTo(charged);
            }
        }
        softly.assertAll();
    }

    // Prevents the cost of a page from following the board's size rather than the page asked.
    @Test
    void aPageCostsWhatItAsksWhateverItHolds() throws Exception {
        try (var github = FakeGitHub.start(HandBuiltBoard.make(), CostModel.measured())) {
            String document =
                    "query ProjectItemStamps($org: String!, $number: Int!, $first: Int!,"
                            + " $relations: Int!) { organization(login: $org) {"
                            + " projectV2(number: $number) { items(first: $first) { nodes { id"
                            + " content { ... on Issue { subIssues(first: $relations) { nodes"
                            + " { id } } blockedBy(first: $relations) { nodes { id } } } } } } } }"
                            + " rateLimit { cost } }";
            var variables = Raw.JSON.createObjectNode().put("org", "fake-org").put("number", 1);

            int small =
                    Raw.graphQl(
                                    github,
                                    document,
                                    variables.deepCopy().put("first", 2).put("relations", 1))
                            .path("data")
                            .path("rateLimit")
                            .path("cost")
                            .asInt();
            int large =
                    Raw.graphQl(
                                    github,
                                    document,
                                    variables.deepCopy().put("first", 100).put("relations", 100))
                            .path("data")
                            .path("rateLimit")
                            .path("cost")
                            .asInt();

            assertThat(small).isEqualTo(1);
            assertThat(large)
                    .as(
                            "1 request for the page, 200 for the relations of its 100 items, on a"
                                    + " board of 2 items")
                    .isEqualTo(2);
        }
    }
}
