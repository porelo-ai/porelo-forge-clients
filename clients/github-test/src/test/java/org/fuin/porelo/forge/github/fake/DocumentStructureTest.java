package org.fuin.porelo.forge.github.fake;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Documents the client never sends but GitHub reads alike: the fake must read them by their
 * structure, never by their text.
 */
class DocumentStructureTest {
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

    private static ObjectNode variables() {
        return Raw.JSON.createObjectNode();
    }

    // Prevents a look written in another layout, its arguments in another order, from silently
    // answering no repository.
    @Test
    void aLookIsReadByItsStructure() throws Exception {
        String document =
                "query Look($project: ID!, $o0: String!, $n0: String!) {\n"
                        + "  node(id: $project) { ... on ProjectV2 { updatedAt items { totalCount } } }\n"
                        + "  r0:repository(name:$n0,owner:$o0){issues(states: OPEN){totalCount}"
                        + " newest: issues(states: OPEN, first: 1) { nodes { updatedAt } } }\n"
                        + "}";
        ObjectNode sent = variables().put("project", board.projectId());
        sent.put("o0", "fake-org").put("n0", "one");

        JsonNode answer = Raw.graphQl(github, document, sent);

        assertThat(answer.path("data").path("r0").path("issues").path("totalCount").asInt())
                .as("the repository under its alias")
                .isEqualTo(3);
    }

    // Prevents a document that names rateLimit only in a comment from being answered a rateLimit
    // it did not select, or one that selects it under an alias from missing it.
    @Test
    void rateLimitIsAnsweredOnlyWhereItIsSelected() throws Exception {
        String commented =
                "query ProjectFields($org: String!, $number: Int!) {\n"
                        + "  # rateLimit { cost }\n"
                        + "  organization(login: $org) { projectV2(number: $number) { id } }\n"
                        + "}";
        String aliased =
                "query ProjectFields($org: String!, $number: Int!) {"
                        + " organization(login: $org) { projectV2(number: $number) { id } }"
                        + " budget: rateLimit { cost remaining resetAt } }";
        ObjectNode sent = variables().put("org", "fake-org").put("number", 1);

        JsonNode plain = Raw.graphQl(github, commented, sent).path("data");
        JsonNode renamed = Raw.graphQl(github, aliased, sent).path("data");

        assertThat(plain.has("rateLimit")).as("a comment selects nothing").isFalse();
        assertThat(renamed.path("budget").path("cost").asInt()).isEqualTo(1);
    }

    // Prevents a document with a comment or other white space before its operation from going
    // unnamed, and so unanswered, where GitHub reads it.
    @Test
    void theOperationIsNamedPastCommentsAndWhiteSpace() throws Exception {
        String document =
                "# the fields\n﻿,query\n\tProjectFields($org: String!, $number: Int!) {"
                        + " organization(login: $org) { projectV2(number: $number) { id } } }";

        JsonNode answer =
                Raw.graphQl(github, document, variables().put("org", "fake-org").put("number", 1));

        assertThat(answer.path("data").path("organization").path("projectV2").path("id").asText())
                .isEqualTo(board.projectId());
    }

    // Prevents a variable's default from being ignored when the variable is not sent, as GitHub
    // takes the default.
    @Test
    void aVariablesDefaultIsTakenWhenItIsNotSent() throws Exception {
        String document =
                "query ProjectFields($org: String! = \"fake-org\", $number: Int! = 1) {"
                        + " organization(login: $org) { projectV2(number: $number) { id } } }";

        JsonNode answer = Raw.graphQl(github, document, variables());

        assertThat(answer.path("data").path("organization").path("projectV2").path("id").asText())
                .isEqualTo(board.projectId());
    }

    // Prevents two fields under one alias from being answered as one, the later overwriting the
    // earlier, where GitHub refuses the document.
    @Test
    void anAliasOfTwoFieldsIsRefused() throws Exception {
        String document =
                "query IssueBoardByNumber($o: String!, $n: String!) {"
                        + " r0: repository(owner: $o, name: $n) { i0: issue(number: 1) { id } }"
                        + " r0: repository(owner: $o, name: \"other\") { i0: issue(number: 2) { id } }"
                        + " }";

        JsonNode answer =
                Raw.graphQl(github, document, variables().put("o", "fake-org").put("n", "one"));

        assertThat(answer.path("errors").path(0).path("message").asText()).contains("'r0'");
        assertThat(answer.has("data")).isFalse();
    }
}
