package org.fuin.porelo.forge.github;

import com.fasterxml.jackson.databind.JsonNode;
import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.IntFunction;
import org.fuin.porelo.forge.github.GitHubGraphQl.BoardIssue;
import org.fuin.porelo.forge.github.GitHubGraphQl.CreatedIssue;
import org.fuin.porelo.forge.github.GitHubGraphQl.FieldOption;
import org.fuin.porelo.forge.github.GitHubGraphQl.FieldOptions;
import org.fuin.porelo.forge.github.GitHubGraphQl.FieldValue;
import org.fuin.porelo.forge.github.GitHubGraphQl.IssueBoard;
import org.fuin.porelo.forge.github.GitHubGraphQl.IssueComment;
import org.fuin.porelo.forge.github.GitHubGraphQl.IssueFieldOption;
import org.fuin.porelo.forge.github.GitHubGraphQl.IssueNumber;
import org.fuin.porelo.forge.github.GitHubGraphQl.IssueOnBoard;
import org.fuin.porelo.forge.github.GitHubGraphQl.IssueParent;
import org.fuin.porelo.forge.github.GitHubGraphQl.IssueRef;
import org.fuin.porelo.forge.github.GitHubGraphQl.IssueRefs;
import org.fuin.porelo.forge.github.GitHubGraphQl.ItemChange;
import org.fuin.porelo.forge.github.GitHubGraphQl.ItemLimits;
import org.fuin.porelo.forge.github.GitHubGraphQl.ItemStamp;
import org.fuin.porelo.forge.github.GitHubGraphQl.ItemStamps;
import org.fuin.porelo.forge.github.GitHubGraphQl.ItemValue;
import org.fuin.porelo.forge.github.GitHubGraphQl.ItemValues;
import org.fuin.porelo.forge.github.GitHubGraphQl.ListPage;
import org.fuin.porelo.forge.github.GitHubGraphQl.Look;
import org.fuin.porelo.forge.github.GitHubGraphQl.NewIssue;
import org.fuin.porelo.forge.github.GitHubGraphQl.NewOption;
import org.fuin.porelo.forge.github.GitHubGraphQl.OpenIssueIds;
import org.fuin.porelo.forge.github.GitHubGraphQl.PageInfo;
import org.fuin.porelo.forge.github.GitHubGraphQl.ProjectField;
import org.fuin.porelo.forge.github.GitHubGraphQl.ProjectFields;
import org.fuin.porelo.forge.github.GitHubGraphQl.ProjectItem;
import org.fuin.porelo.forge.github.GitHubGraphQl.ProjectItemValues;
import org.fuin.porelo.forge.github.GitHubGraphQl.ProjectItems;
import org.fuin.porelo.forge.github.GitHubGraphQl.StatusChange;
import org.fuin.porelo.forge.github.GitHubGraphQl.StatusChanges;
import org.fuin.porelo.forge.github.GitHubGraphQl.UnreadableAnswer;
import org.jspecify.annotations.Nullable;

/**
 * An organization project's board over GraphQL: the fixed documents, the variables a caller's
 * values travel in, and the reading of the answers into records. Unions are read by their {@code
 * __typename}; a variant not modelled is left out.
 */
final class ProjectBoard {
    private static final String COST = "rateLimit { cost remaining resetAt }";
    private static final String PAGE = "pageInfo { hasNextPage endCursor }";

    /** More than an organization can define, so one read holds an issue's every value. */
    private static final int MAX_FIELD_VALUES = 100;

    private static final String REF =
            "nodes { id databaseId number repository { nameWithOwner } } " + PAGE;

    /** GitHub assigns at most this many accounts to an issue. */
    private static final int MAX_ASSIGNEES = 10;

    private static final String LABEL_NODES = "nodes { name } " + PAGE;
    private static final String ISSUE =
            "id databaseId number title body state stateReason updatedAt closedAt"
                    + " author { login } authorAssociation"
                    + " assignees(first: "
                    + MAX_ASSIGNEES
                    + ") { totalCount nodes { login } }"
                    + " repository { nameWithOwner }"
                    + " issueType { name }"
                    + " labels(first: $labels) { totalCount "
                    + LABEL_NODES
                    + " }"
                    + " parent { id number repository { nameWithOwner } }"
                    + " subIssues(first: $subIssues) { totalCount "
                    + REF
                    + " }"
                    + " blockedBy(first: $blockedBy) { totalCount "
                    + REF
                    + " }"
                    + " issueFieldValues(first: "
                    + MAX_FIELD_VALUES
                    + ") { totalCount nodes { __typename"
                    + " ... on IssueFieldSingleSelectValue { name"
                    + " field { ... on IssueFieldSingleSelect { name } } } } }";

    /** A value's field and when the value was last set. */
    private static final String FIELD = "updatedAt field { ... on ProjectV2FieldCommon { id } }";

    private static final String VALUE_NODES =
            "nodes { __typename"
                    + " ... on ProjectV2ItemFieldSingleSelectValue { optionId name "
                    + FIELD
                    + " }"
                    + " ... on ProjectV2ItemFieldTextValue { text "
                    + FIELD
                    + " }"
                    + " ... on ProjectV2ItemFieldNumberValue { number "
                    + FIELD
                    + " } } "
                    + PAGE;
    private static final String VALUES =
            "fieldValues(first: $fieldValues) { totalCount " + VALUE_NODES + " }";

    /** The sizes of an issue's and an item's nested lists, as {@link ItemLimits} gives them. */
    private static final String LIMITS =
            "$labels: Int!, $subIssues: Int!, $blockedBy: Int!, $fieldValues: Int!";

    /** A page of a project's fields, as the read of its fields and the look both select it. */
    private static final String FIELD_NODES =
            "nodes { __typename"
                    + " ... on ProjectV2FieldCommon { id databaseId name dataType }"
                    + " ... on ProjectV2SingleSelectField { options { id name color description } } } "
                    + PAGE;

    static final String PROJECT_FIELDS =
            "query ProjectFields($org: String!, $number: Int!, $after: String) {"
                    + " organization(login: $org) { projectV2(number: $number) { id title updatedAt"
                    + " fields(first: 100, after: $after) { "
                    + FIELD_NODES
                    + " } } } "
                    + COST
                    + " }";

    /** An item as the page of a project's items selects it, and as a write reads it back. */
    static final String ITEM =
            "id isArchived updatedAt content { __typename ... on Issue { "
                    + ISSUE
                    + " } } "
                    + VALUES;

    static final String PROJECT_ITEMS =
            "query ProjectItems($org: String!, $number: Int!, $first: Int!, $after: String,"
                    + " $query: String, "
                    + LIMITS
                    + ") {"
                    + " organization(login: $org) { projectV2(number: $number) {"
                    + " items(first: $first, after: $after, query: $query) { totalCount nodes { "
                    + ITEM
                    + " } "
                    + PAGE
                    + " } } } "
                    + COST
                    + " }";

    static final String PROJECT_ITEM_VALUES =
            "query ProjectItemValues($org: String!, $number: Int!, $first: Int!, $after: String,"
                    + " $query: String, $fieldValues: Int!) {"
                    + " organization(login: $org) { projectV2(number: $number) {"
                    + " items(first: $first, after: $after, query: $query) { totalCount nodes {"
                    + " id isArchived updatedAt content { __typename ... on Issue { id"
                    + " repository { nameWithOwner } } } "
                    + VALUES
                    + " } "
                    + PAGE
                    + " } } } "
                    + COST
                    + " }";

    /** The most of an issue's sub-issues and blockers a stamp names. */
    static final int STAMP_RELATIONS = 100;

    static final String PROJECT_ITEM_STAMPS =
            "query ProjectItemStamps($org: String!, $number: Int!, $first: Int!, $after: String,"
                    + " $query: String, $relations: Int!, $withRelations: Boolean!) {"
                    + " organization(login: $org) { projectV2(number: $number) {"
                    + " items(first: $first, after: $after, query: $query) { totalCount nodes {"
                    + " id isArchived updatedAt content { __typename ... on Issue { id updatedAt"
                    + " subIssues(first: $relations) @include(if: $withRelations) { totalCount "
                    + REF
                    + " }"
                    + " blockedBy(first: $relations) @include(if: $withRelations) { totalCount "
                    + REF
                    + " } } } } "
                    + PAGE
                    + " } } } "
                    + COST
                    + " }";

    static final String OPEN_ISSUE_IDS =
            "query OpenIssueIds($owner: String!, $name: String!, $first: Int!, $after: String) {"
                    + " repository(owner: $owner, name: $name) {"
                    + " issues(states: OPEN, first: $first, after: $after) { totalCount nodes { id } "
                    + PAGE
                    + " } } "
                    + COST
                    + " }";

    /** An issue with its items in its first projects, each with its field values. */
    private static final String BOARD_ISSUE =
            ISSUE
                    + " projectItems(first: 50) { nodes { id isArchived project { id } "
                    + VALUES
                    + " } "
                    + PAGE
                    + " }";

    static final String ISSUE_BOARD =
            "query IssueBoard($ids: [ID!]!, "
                    + LIMITS
                    + ") { nodes(ids: $ids) { __typename ... on Issue { "
                    + BOARD_ISSUE
                    + " } } "
                    + COST
                    + " }";

    private static final String REST =
            "query %s($id: ID!, $after: String) { node(id: $id) { ... on %s {"
                    + " %s(first: 100, after: $after) { %s } } } "
                    + COST
                    + " }";
    static final String ISSUE_LABELS =
            REST.formatted("IssueLabels", "Issue", "labels", LABEL_NODES);
    static final String ISSUE_SUB_ISSUES =
            REST.formatted("IssueSubIssues", "Issue", "subIssues", REF);
    static final String ISSUE_BLOCKED_BY =
            REST.formatted("IssueBlockedBy", "Issue", "blockedBy", REF);
    static final String ITEM_VALUES =
            REST.formatted("ItemValues", "ProjectV2Item", "fieldValues", VALUE_NODES);

    static final String STATUS_CHANGES =
            "query StatusChanges($id: ID!, $after: String) { node(id: $id) { ... on Issue {"
                    + " timelineItems(first: 100, after: $after, itemTypes: [PROJECT_V2_ITEM_STATUS_CHANGED_EVENT])"
                    + " { nodes { __typename ... on ProjectV2ItemStatusChangedEvent {"
                    + " createdAt previousStatus status actor { __typename login } project { id } } } "
                    + PAGE
                    + " } } } "
                    + COST
                    + " }";

    private static final String COMMENTS =
            " { nodes { id body createdAt author { login } }"
                    + " pageInfo { hasPreviousPage startCursor } }";

    static final String ISSUE_COMMENTS =
            "query IssueComments($ids: [ID!]!) { nodes(ids: $ids) { __typename ... on Issue { id"
                    + " comments(last: 100)"
                    + COMMENTS
                    + " } } "
                    + COST
                    + " }";

    static final String OLDER_ISSUE_COMMENTS =
            "query OlderIssueComments($id: ID!, $before: String) { node(id: $id) { ... on Issue {"
                    + " comments(last: 100, before: $before)"
                    + COMMENTS
                    + " } } "
                    + COST
                    + " }";

    static final String SET_FIELD_OPTIONS =
            "mutation SetFieldOptions($input: UpdateProjectV2FieldInput!) {"
                    + " updateProjectV2Field(input: $input) { projectV2Field {"
                    + " ... on ProjectV2SingleSelectField { options { id name color description } } } } }";

    private ProjectBoard() {}

    // Variables

    static Map<String, Object> variables(@Nullable Object... pairs) {
        Map<String, Object> variables = new LinkedHashMap<>();
        for (int index = 0; index < pairs.length; index += 2) {
            Object value = pairs[index + 1];
            if (value != null) variables.put((String) pairs[index], value);
        }
        return variables;
    }

    /** Adds the nested lists' sizes to a query's variables. */
    static Map<String, Object> withLimits(Map<String, Object> variables, ItemLimits limits) {
        Map<String, Object> all = new LinkedHashMap<>(variables);
        all.put("labels", limits.labels());
        all.put("subIssues", limits.subIssues());
        all.put("blockedBy", limits.blockedBy());
        all.put("fieldValues", limits.fieldValues());
        return all;
    }

    static Map<String, Object> request(String query, Map<String, Object> variables) {
        return Map.of("query", query, "variables", variables);
    }

    /**
     * An aliased mutation: one field per part, aliased {@code a<i>}, each taking its input from the
     * variable {@code $v<i>}; only the index enters the document.
     */
    static Map<String, Object> batch(
            String name,
            String inputType,
            List<Map<String, Object>> inputs,
            IntFunction<String> field) {
        StringBuilder header = new StringBuilder("mutation ").append(name).append('(');
        StringBuilder body = new StringBuilder();
        Map<String, Object> variables = new LinkedHashMap<>();
        for (int index = 0; index < inputs.size(); index++) {
            header.append(index == 0 ? "" : ", ")
                    .append("$v")
                    .append(index)
                    .append(": ")
                    .append(inputType)
                    .append('!');
            body.append(" a").append(index).append(": ").append(field.apply(index));
            variables.put("v" + index, inputs.get(index));
        }
        return request(header.append(") {").append(body).append(" }").toString(), variables);
    }

    /**
     * Issues by repository and number in one query: each distinct repository aliased {@code r<i>}
     * with its owner in {@code $o<i>} and name in {@code $n<i>}, inside it each issue aliased
     * {@code i<k>} by its place in the list asked, its number in {@code $x<k>}; only the indexes
     * enter the document. The issue's selection is one fragment, so the document grows by a line
     * per issue.
     */
    static Map<String, Object> issueBoardByNumber(List<IssueNumber> issues, ItemLimits limits) {
        StringBuilder header = new StringBuilder("query IssueBoardByNumber(");
        StringBuilder body = new StringBuilder();
        Map<String, Object> variables = new LinkedHashMap<>();
        List<List<String>> repositories = repositories(issues);
        for (int repository = 0; repository < repositories.size(); repository++) {
            List<String> key = repositories.get(repository);
            header.append("$o").append(repository).append(": String!, ");
            header.append("$n").append(repository).append(": String!, ");
            variables.put("o" + repository, key.get(0));
            variables.put("n" + repository, key.get(1));
            body.append(" r")
                    .append(repository)
                    .append(": repository(owner: $o")
                    .append(repository)
                    .append(", name: $n")
                    .append(repository)
                    .append(") {");
            for (int index = 0; index < issues.size(); index++) {
                if (!repositoryKey(issues.get(index)).equals(key)) continue;
                header.append("$x").append(index).append(": Int!, ");
                variables.put("x" + index, issues.get(index).number());
                body.append(" i")
                        .append(index)
                        .append(": issue(number: $x")
                        .append(index)
                        .append(") { __typename ...BoardIssueFields }");
            }
            body.append(" }");
        }
        String query =
                header.append(LIMITS)
                        .append(") {")
                        .append(body)
                        .append(' ')
                        .append(COST)
                        .append(" } fragment BoardIssueFields on Issue { ")
                        .append(BOARD_ISSUE)
                        .append(" }")
                        .toString();
        return request(query, withLimits(variables, limits));
    }

    /** Each distinct repository as owner and name, in the order first asked. */
    private static List<List<String>> repositories(List<IssueNumber> issues) {
        List<List<String>> repositories = new ArrayList<>();
        for (IssueNumber issue : issues) {
            List<String> key = repositoryKey(issue);
            if (!repositories.contains(key)) repositories.add(key);
        }
        return repositories;
    }

    private static List<String> repositoryKey(IssueNumber issue) {
        return List.of(issue.owner(), issue.repository());
    }

    // The look

    /**
     * The count of open issues and the change of the newest issue of any state, the selection under
     * each repository.
     */
    private static final String OPEN_ISSUES =
            " { issues(states: OPEN) { totalCount }"
                    + " newest: issues(orderBy: {field: UPDATED_AT, direction: DESC},"
                    + " first: 1) { nodes { updatedAt } } }";

    /** The most of a project's fields a look reads; it never pages them. */
    static final int LOOK_FIELDS = 100;

    private static final java.util.regex.Pattern LOOK_ALIAS =
            java.util.regex.Pattern.compile("r(0|[1-9]\\d{0,8})");

    /**
     * Refuses too many repositories or ids, a repository not {@code owner/name}, a blank id, or one
     * given twice; either list may be empty.
     */
    static void requireLook(List<String> repositories, List<String> issueIds) {
        if (repositories.size() > GitHubGraphQl.MAX_LOOK_REPOSITORIES)
            throw new IllegalArgumentException(
                    "Expected at most " + GitHubGraphQl.MAX_LOOK_REPOSITORIES + " repositories");
        Set<String> seen = new HashSet<>();
        for (String repository : repositories) {
            ownerAndName(repository);
            if (!seen.add(repository))
                throw new IllegalArgumentException("The same repository twice");
        }
        if (!issueIds.isEmpty()) requireIds(issueIds, GitHubGraphQl.MAX_ISSUES, "issue id");
    }

    private static String[] ownerAndName(@Nullable String repository) {
        String[] parts = repository == null ? new String[0] : repository.split("/", -1);
        if (parts.length != 2 || parts[0].isBlank() || parts[1].isBlank())
            throw new IllegalArgumentException("Expected a repository as owner/name");
        return parts;
    }

    /** A page of a repository's open issue ids; the owner and name travel in variables. */
    static Map<String, Object> openIssueIds(String repository, @Nullable String after, int first) {
        String[] key = ownerAndName(repository);
        return request(
                OPEN_ISSUE_IDS,
                variables("owner", key[0], "name", key[1], "first", first, "after", after));
    }

    /** Whether a step of an error's path is the alias of one of the repositories asked. */
    static boolean lookAlias(JsonNode step, int asked) {
        if (!step.isTextual()) return false;
        var alias = LOOK_ALIAS.matcher(step.asText());
        return alias.matches() && Integer.parseInt(alias.group(1)) < asked;
    }

    /**
     * The look in one query: the project by its id with its first page of fields, each repository
     * aliased {@code r<i>} with its owner in {@code $o<i>} and name in {@code $n<i>}, and the
     * issues by their ids; only the indexes enter the document, and a part with nothing to ask is
     * left out.
     */
    static Map<String, Object> look(
            String projectId, List<String> repositories, List<String> issueIds) {
        StringBuilder header = new StringBuilder("query Look($project: ID!");
        StringBuilder body =
                new StringBuilder(
                        " node(id: $project) { ... on ProjectV2 { updatedAt items { totalCount }"
                                + " fields(first: "
                                + LOOK_FIELDS
                                + ") { "
                                + FIELD_NODES
                                + " } } }");
        Map<String, Object> variables = new LinkedHashMap<>();
        variables.put("project", projectId);
        for (int index = 0; index < repositories.size(); index++) {
            String[] key = ownerAndName(repositories.get(index));
            header.append(", $o").append(index).append(": String!");
            header.append(", $n").append(index).append(": String!");
            variables.put("o" + index, key[0]);
            variables.put("n" + index, key[1]);
            body.append(" r")
                    .append(index)
                    .append(": repository(owner: $o")
                    .append(index)
                    .append(", name: $n")
                    .append(index)
                    .append(")")
                    .append(OPEN_ISSUES);
        }
        if (!issueIds.isEmpty()) {
            header.append(", $issues: [ID!]!");
            variables.put("issues", issueIds);
            body.append(" nodes(ids: $issues) { ... on Issue { id updatedAt state } }");
        }
        return request(
                header.append(") {").append(body).append(' ').append(COST).append(" }").toString(),
                variables);
    }

    /**
     * The look's answer: a repository answered null, or an id of no issue or one GitHub does not
     * know, is left out; the project answered null, or any place missing, fails.
     */
    static Look look(
            JsonNode data,
            List<String> repositories,
            List<String> issueIds,
            @Nullable Instant answeredAt) {
        JsonNode project = data.path("node");
        if (!project.isObject()) throw new UnreadableAnswer("node");
        Map<String, GitHubGraphQl.RepositoryMark> marks = new LinkedHashMap<>();
        for (int index = 0; index < repositories.size(); index++) {
            String alias = "r" + index;
            if (!data.has(alias)) throw new UnreadableAnswer(alias);
            JsonNode repository = data.get(alias);
            if (repository.isNull()) continue;
            List<JsonNode> newest = nodes(repository.path("newest"), alias + ".newest");
            if (newest.size() > 1) throw new UnreadableAnswer(alias + ".newest.nodes");
            marks.put(
                    repositories.get(index),
                    new GitHubGraphQl.RepositoryMark(
                            newest.isEmpty() ? null : instant(newest.getFirst(), "updatedAt"),
                            count(repository.path("issues"))));
        }
        Map<String, GitHubGraphQl.IssueMark> issues = new LinkedHashMap<>();
        if (!issueIds.isEmpty()) {
            JsonNode nodes = data.path("nodes");
            if (!nodes.isArray() || nodes.size() != issueIds.size())
                throw new UnreadableAnswer("nodes");
            for (int index = 0; index < issueIds.size(); index++) {
                JsonNode node = nodes.get(index);
                // Null is an unknown id, and an empty node one of another kind.
                if (node.isNull() || node.isObject() && node.isEmpty()) continue;
                if (!node.isObject()) throw new UnreadableAnswer("nodes");
                if (!issueIds.get(index).equals(text(node, "id")))
                    throw new UnreadableAnswer("nodes.id");
                String state = text(node, "state");
                if (!state.equals("OPEN") && !state.equals("CLOSED"))
                    throw new UnreadableAnswer("nodes.state");
                issues.put(
                        issueIds.get(index),
                        new GitHubGraphQl.IssueMark(
                                instant(node, "updatedAt"), state.equals("OPEN")));
            }
        }
        JsonNode fields = project.path("fields");
        return new Look(
                instant(project, "updatedAt"),
                count(project.path("items")),
                fields(fields),
                pageInfo(fields).hasNextPage(),
                marks,
                issues,
                cost(data),
                answeredAt);
    }

    /**
     * One part of a mutation whose parts differ in kind: its input's type, field, what it asks of
     * the answer, its input, and how its saved value is read from the part's answer.
     */
    record Part(
            String inputType,
            String field,
            String selection,
            Map<String, Object> input,
            Function<JsonNode, String> saved) {
        /** A part whose answer names the issue it wrote, which must be the one sent. */
        static Part ofIssue(String inputType, String field, Map<String, Object> input, String id) {
            return new Part(
                    inputType, field, "issue { id }", input, part -> sentId(part, "issue", id));
        }

        /** A part whose answer names nothing to check, saved as the id it was sent for. */
        static Part ofSent(String inputType, String field, Map<String, Object> input, String id) {
            return new Part(inputType, field, "clientMutationId", input, part -> id);
        }
    }

    /** As the other, for parts that each name their own mutation and input type. */
    static Map<String, Object> batch(String name, List<Part> parts) {
        return batch(name, parts, null);
    }

    /**
     * As {@link #batch(String, List)}, declaring the nested lists' sizes too when the parts read
     * items back with {@link #ITEM}.
     */
    static Map<String, Object> batch(String name, List<Part> parts, @Nullable ItemLimits limits) {
        StringBuilder header = new StringBuilder("mutation ").append(name).append('(');
        StringBuilder body = new StringBuilder();
        Map<String, Object> variables = new LinkedHashMap<>();
        for (int index = 0; index < parts.size(); index++) {
            Part part = parts.get(index);
            header.append(index == 0 ? "" : ", ")
                    .append("$v")
                    .append(index)
                    .append(": ")
                    .append(part.inputType())
                    .append('!');
            body.append(" a")
                    .append(index)
                    .append(": ")
                    .append(part.field())
                    .append("(input: $v")
                    .append(index)
                    .append(") { ")
                    .append(part.selection())
                    .append(" }");
            variables.put("v" + index, part.input());
        }
        if (limits != null) {
            header.append(", ").append(LIMITS);
            variables = withLimits(variables, limits);
        }
        return request(header.append(") {").append(body).append(" }").toString(), variables);
    }

    // Reading back

    /** The most of an issue's projects a write reads back, to find its item on the project. */
    static final int READ_BACK_PROJECTS = 20;

    /** An item read back, with its project's time of last change. */
    private static final String READ_BACK_ITEM = ITEM + " project { updatedAt }";

    /** An issue read back: its items in its first projects, each with its project. */
    private static final String READ_BACK_ISSUE =
            "id projectItems(first: "
                    + READ_BACK_PROJECTS
                    + ") { nodes { "
                    + ITEM
                    + " project { id updatedAt } } }";

    /**
     * What a saved part read back: whether GitHub answered its payload, the item it found, null
     * when the part reads none back or its issue is on no item of the project among the issue's
     * first {@value #READ_BACK_PROJECTS} projects, and that project's {@code updatedAt}; or why its
     * answer could not be read, null when it was.
     */
    record ReadBack(
            boolean answered,
            @Nullable ProjectItem item,
            @Nullable Instant projectUpdatedAt,
            @Nullable String unreadable) {
        ReadBack(boolean answered, @Nullable ProjectItem item, @Nullable Instant projectUpdatedAt) {
            this(answered, item, projectUpdatedAt, null);
        }

        /** A part whose answer could not be read, in words that hold no value of it. */
        static ReadBack unreadable(String why) {
            return new ReadBack(true, null, null, why);
        }
    }

    /**
     * A part that reads back what it wrote: its {@link Part}, whose selection asks for the item,
     * and how its answer reads, after the part's own check of the id it names.
     */
    record ReadBackPart(Part part, Function<JsonNode, ReadBack> read) {}

    /**
     * A change as {@link #part(String, ItemChange)} writes it, its selection asking for the item it
     * changed: a value's item, an issue's item on the project, the sub-issue's for a sub-issue
     * added or removed, the blocked issue's for a blocker, the parent's for a sub-issue's place,
     * the new item for one added. A comment and an item's place read nothing back: a comment is on
     * no item, and the payload of a place names no item whose field this client knows.
     */
    static ReadBackPart readBackPart(String projectId, ItemChange change) {
        Part written = part(projectId, change);
        return switch (change) {
            case ItemChange.Value value ->
                    itemReadBack(
                            written, "projectV2Item { " + READ_BACK_ITEM + " }", "projectV2Item");
            case ItemChange.AddToBoard add ->
                    itemReadBack(written, "item { " + READ_BACK_ITEM + " }", "item");
            case ItemChange.AddSub add -> subIssueReadBack(written, add.subId(), projectId);
            case ItemChange.RemoveSub remove ->
                    subIssueReadBack(written, remove.subId(), projectId);
            case ItemChange.Assignees assignees ->
                    issueReadBack(
                            written,
                            "assignable { ... on Issue { " + READ_BACK_ISSUE + " } }",
                            "assignable",
                            projectId);
            case ItemChange.Position position -> nothingBack(written);
            case ItemChange.Comment comment -> nothingBack(written);
            case ItemChange.Text text -> issueBack(written, projectId);
            case ItemChange.AddBlocker add -> issueBack(written, projectId);
            case ItemChange.RemoveBlocker remove -> issueBack(written, projectId);
            case ItemChange.Labels labels -> issueBack(written, projectId);
            case ItemChange.IssueType type -> issueBack(written, projectId);
            case ItemChange.SubOrder order -> issueBack(written, projectId);
            case ItemChange.Close close -> issueBack(written, projectId);
            case ItemChange.Reopen reopen -> issueBack(written, projectId);
        };
    }

    /** A part whose payload names its issue as {@code issue}, reading back the issue's item. */
    private static ReadBackPart issueBack(Part written, String projectId) {
        return issueReadBack(written, "issue { " + READ_BACK_ISSUE + " }", "issue", projectId);
    }

    /** Whether a change's part reads an item back, and so weighs more. */
    static boolean readsBack(ItemChange change) {
        return !(change instanceof ItemChange.Position || change instanceof ItemChange.Comment);
    }

    private static ReadBackPart nothingBack(Part written) {
        return new ReadBackPart(
                written,
                answer -> {
                    written.saved().apply(answer);
                    return new ReadBack(true, null, null);
                });
    }

    private static ReadBackPart itemReadBack(Part written, String selection, String payload) {
        Part part = withSelection(written, selection);
        return new ReadBackPart(
                part,
                answer -> {
                    JsonNode item = answer.path(payload);
                    if (!item.isObject()) return new ReadBack(false, null, null);
                    part.saved().apply(answer);
                    return new ReadBack(
                            true, projectItem(item), instant(item.path("project"), "updatedAt"));
                });
    }

    private static ReadBackPart issueReadBack(
            Part written, String selection, String payload, String projectId) {
        Part part = withSelection(written, selection);
        return new ReadBackPart(
                part,
                answer -> {
                    JsonNode issue = answer.path(payload);
                    if (!issue.isObject()) return new ReadBack(false, null, null);
                    part.saved().apply(answer);
                    for (JsonNode item : nodes(issue.path("projectItems"), "projectItems")) {
                        JsonNode project = item.path("project");
                        if (projectId.equals(text(project, "id")))
                            return new ReadBack(
                                    true, projectItem(item), instant(project, "updatedAt"));
                    }
                    return new ReadBack(true, null, null);
                });
    }

    /**
     * As {@link #issueReadBack}, reading the sub-issue's item, so the sub-issue answered must be
     * the one the change named, as the parent issue must.
     */
    private static ReadBackPart subIssueReadBack(Part written, String subId, String projectId) {
        ReadBackPart back =
                issueReadBack(
                        written,
                        "issue { id } subIssue { " + READ_BACK_ISSUE + " }",
                        "subIssue",
                        projectId);
        return new ReadBackPart(
                back.part(),
                answer -> {
                    if (answer.path("subIssue").isObject()) sentId(answer, "subIssue", subId);
                    return back.read().apply(answer);
                });
    }

    private static Part withSelection(Part written, String selection) {
        return new Part(
                written.inputType(), written.field(), selection, written.input(), written.saved());
    }

    // Clearing takes another mutation and input type than setting.
    static Part valuePart(String projectId, FieldValue value) {
        return new Part(
                value.clears()
                        ? "ClearProjectV2ItemFieldValueInput"
                        : "UpdateProjectV2ItemFieldValueInput",
                value.clears() ? "clearProjectV2ItemFieldValue" : "updateProjectV2ItemFieldValue",
                "projectV2Item { id }",
                fieldValueInput(projectId, value),
                part -> sentId(part, "projectV2Item", value.itemId()));
    }

    static Part part(String projectId, ItemChange change) {
        return switch (change) {
            case ItemChange.Value value -> valuePart(projectId, value.value());
            case ItemChange.Text text -> {
                Map<String, Object> input = new LinkedHashMap<>();
                input.put("id", text.issueId());
                if (text.title() != null) input.put("title", text.title());
                if (text.body() != null) input.put("body", text.body());
                yield Part.ofIssue("UpdateIssueInput", "updateIssue", input, text.issueId());
            }
            case ItemChange.AddBlocker add ->
                    Part.ofIssue(
                            "AddBlockedByInput",
                            "addBlockedBy",
                            Map.of("issueId", add.issueId(), "blockingIssueId", add.blockerId()),
                            add.issueId());
            case ItemChange.RemoveBlocker remove ->
                    Part.ofIssue(
                            "RemoveBlockedByInput",
                            "removeBlockedBy",
                            Map.of(
                                    "issueId",
                                    remove.issueId(),
                                    "blockingIssueId",
                                    remove.blockerId()),
                            remove.issueId());
            case ItemChange.AddSub add ->
                    Part.ofIssue(
                            "AddSubIssueInput",
                            "addSubIssue",
                            Map.of(
                                    "issueId",
                                    add.issueId(),
                                    "subIssueId",
                                    add.subId(),
                                    "replaceParent",
                                    add.replaceParent()),
                            add.issueId());
            case ItemChange.RemoveSub remove ->
                    Part.ofIssue(
                            "RemoveSubIssueInput",
                            "removeSubIssue",
                            Map.of("issueId", remove.issueId(), "subIssueId", remove.subId()),
                            remove.issueId());
            case ItemChange.Assignees assignees ->
                    new Part(
                            "ReplaceActorsForAssignableInput",
                            "replaceActorsForAssignable",
                            "assignable { ... on Issue { id } }",
                            Map.of(
                                    "assignableId",
                                    assignees.issueId(),
                                    "actorLogins",
                                    assignees.logins()),
                            part -> sentId(part, "assignable", assignees.issueId()));
            case ItemChange.Labels labels ->
                    Part.ofIssue(
                            "UpdateIssueInput",
                            "updateIssue",
                            Map.of("id", labels.issueId(), "labelIds", labels.labelIds()),
                            labels.issueId());
            case ItemChange.IssueType type -> {
                Map<String, Object> input = new LinkedHashMap<>();
                input.put("issueId", type.issueId());
                input.put("issueTypeId", orNull(type.typeId()));
                yield Part.ofIssue(
                        "UpdateIssueIssueTypeInput", "updateIssueIssueType", input, type.issueId());
            }
            case ItemChange.SubOrder order -> {
                Map<String, Object> input = new LinkedHashMap<>();
                input.put("issueId", order.parentId());
                input.put("subIssueId", order.subId());
                if (order.afterId() != null) input.put("afterId", order.afterId());
                if (order.beforeId() != null) input.put("beforeId", order.beforeId());
                yield Part.ofIssue(
                        "ReprioritizeSubIssueInput",
                        "reprioritizeSubIssue",
                        input,
                        order.parentId());
            }
            case ItemChange.Position position -> {
                Map<String, Object> input = new LinkedHashMap<>();
                input.put("projectId", projectId);
                input.put("itemId", position.itemId());
                input.put("afterId", orNull(position.afterItemId()));
                yield Part.ofSent(
                        "UpdateProjectV2ItemPositionInput",
                        "updateProjectV2ItemPosition",
                        input,
                        position.itemId());
            }
            case ItemChange.Close close ->
                    Part.ofIssue(
                            "CloseIssueInput",
                            "closeIssue",
                            Map.of(
                                    "issueId",
                                    close.issueId(),
                                    "stateReason",
                                    close.reason().name()),
                            close.issueId());
            case ItemChange.Reopen reopen ->
                    Part.ofIssue(
                            "ReopenIssueInput",
                            "reopenIssue",
                            Map.of("issueId", reopen.issueId()),
                            reopen.issueId());
            case ItemChange.AddToBoard add ->
                    new Part(
                            "AddProjectV2ItemByIdInput",
                            "addProjectV2ItemById",
                            "item { id }",
                            Map.of("projectId", projectId, "contentId", add.contentId()),
                            part -> itemId(part, "item"));
            case ItemChange.Comment comment ->
                    new Part(
                            "AddCommentInput",
                            "addComment",
                            "commentEdge { node { id } }",
                            Map.of("subjectId", comment.subjectId(), "body", comment.body()),
                            part -> itemId(part.path("commentEdge"), "node"));
        };
    }

    // The client's JSON leaves null values out; a JSON null that clears or puts first is sent as
    // one.
    private static Object orNull(@Nullable String id) {
        return id != null ? id : com.fasterxml.jackson.databind.node.NullNode.getInstance();
    }

    /**
     * What a change writes, so that no two changes of one call write it: its kind, then the ids of
     * it, the item's or issue's first; null for a comment, of which each is a new one.
     */
    static @Nullable List<String> target(ItemChange change) {
        return switch (change) {
            case ItemChange.Value value ->
                    List.of("value", value.value().itemId(), value.value().fieldId());
            case ItemChange.Text text -> List.of("text", text.issueId());
            case ItemChange.AddBlocker add -> List.of("blocker", add.issueId(), add.blockerId());
            case ItemChange.RemoveBlocker remove ->
                    List.of("blocker", remove.issueId(), remove.blockerId());
            case ItemChange.AddSub add -> List.of("sub", add.issueId(), add.subId());
            case ItemChange.RemoveSub remove -> List.of("sub", remove.issueId(), remove.subId());
            case ItemChange.Assignees assignees -> List.of("assignees", assignees.issueId());
            case ItemChange.Labels labels -> List.of("labels", labels.issueId());
            case ItemChange.IssueType type -> List.of("type", type.issueId());
            case ItemChange.SubOrder order -> List.of("order", order.parentId(), order.subId());
            case ItemChange.Position position -> List.of("position", position.itemId());
            case ItemChange.Close close -> List.of("state", close.issueId());
            case ItemChange.Reopen reopen -> List.of("state", reopen.issueId());
            case ItemChange.AddToBoard add -> List.of("board", add.contentId());
            case ItemChange.Comment comment -> null;
        };
    }

    static Map<String, Object> fieldValueInput(String projectId, FieldValue value) {
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("projectId", projectId);
        input.put("itemId", value.itemId());
        input.put("fieldId", value.fieldId());
        if (!value.clears()) {
            Map<String, Object> set = new LinkedHashMap<>();
            if (value.optionId() != null) set.put("singleSelectOptionId", value.optionId());
            if (value.text() != null) set.put("text", value.text());
            if (value.number() != null) set.put("number", value.number());
            input.put("value", set);
        }
        return input;
    }

    static Map<String, Object> issueInput(NewIssue issue) {
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("repositoryId", issue.repositoryId());
        input.put("title", issue.title());
        if (issue.body() != null) input.put("body", issue.body());
        if (issue.parentIssueId() != null) input.put("parentIssueId", issue.parentIssueId());
        if (!issue.labelIds().isEmpty()) input.put("labelIds", issue.labelIds());
        return input;
    }

    static Map<String, Object> optionsInput(String fieldId, List<NewOption> options) {
        List<Map<String, Object>> list = new ArrayList<>();
        for (NewOption option : options) {
            list.add(
                    Map.of(
                            "name", option.name(),
                            "color", option.color(),
                            "description", option.description()));
        }
        return Map.of("input", Map.of("fieldId", fieldId, "singleSelectOptions", list));
    }

    // Bounds

    /** Refuses an empty list, too many parts, a blank id or one given twice, before sending. */
    static void requireIds(List<String> ids, int max, String what) {
        requireSize(ids, max, what);
        Set<String> seen = new HashSet<>();
        for (String id : ids) {
            if (id == null || id.isBlank()) throw new IllegalArgumentException("A blank " + what);
            if (!seen.add(id)) throw new IllegalArgumentException("The same " + what + " twice");
        }
    }

    static void requireIssues(List<IssueNumber> issues, int max) {
        requireSize(issues, max, "issue");
        Set<IssueNumber> seen = new HashSet<>();
        for (IssueNumber issue : issues) {
            if (issue == null) throw new IllegalArgumentException("A missing issue");
            if (!seen.add(issue)) throw new IllegalArgumentException("The same issue twice");
        }
    }

    static void requireSize(List<?> parts, int max, String what) {
        if (parts.isEmpty() || parts.size() > max) {
            throw new IllegalArgumentException("Expected 1 to " + max + " of " + what);
        }
    }

    static void requireValue(FieldValue value) {
        requireId(value.itemId(), "an item id");
        requireId(value.fieldId(), "a field id");
        if (value.optionId() != null) requireId(value.optionId(), "an option id");
        if (value.number() != null && !Double.isFinite(value.number()))
            throw new IllegalArgumentException("Expected a finite number");
    }

    static void requireChange(ItemChange change) {
        switch (change) {
            case ItemChange.Value value -> requireValue(value.value());
            case ItemChange.Text text -> {
                if (text.title() != null) requireId(text.title(), "a title");
            }
            case ItemChange.Assignees assignees ->
                    // GitHub's logins ignore case.
                    requireDistinct(
                            assignees.logins().stream()
                                    .map(login -> login.toLowerCase(java.util.Locale.ROOT))
                                    .toList(),
                            "login");
            case ItemChange.Labels labels -> requireDistinct(labels.labelIds(), "label id");
            case ItemChange.IssueType type -> {
                if (type.typeId() != null) requireId(type.typeId(), "a type id");
            }
            case ItemChange.SubOrder order -> {
                String neighbour = order.afterId() != null ? order.afterId() : order.beforeId();
                requireId(neighbour, "an issue id");
                if (order.subId().equals(neighbour))
                    throw new IllegalArgumentException("A sub-issue placed beside itself");
            }
            case ItemChange.Position position -> {
                if (position.afterItemId() != null) {
                    requireId(position.afterItemId(), "an item id");
                    if (position.itemId().equals(position.afterItemId()))
                        throw new IllegalArgumentException("An item placed after itself");
                }
            }
            case ItemChange.Comment comment -> {
                requireId(comment.subjectId(), "a subject id");
                requireId(comment.body(), "a comment body");
            }
            // Their ids are checked as the change's target below.
            case ItemChange.AddBlocker add -> {}
            case ItemChange.RemoveBlocker remove -> {}
            case ItemChange.AddSub add -> {}
            case ItemChange.RemoveSub remove -> {}
            case ItemChange.Close close -> {}
            case ItemChange.Reopen reopen -> {}
            case ItemChange.AddToBoard add -> {}
        }
        List<String> target = target(change);
        if (target != null)
            for (String id : target.subList(1, target.size())) requireId(id, "an id");
    }

    private static void requireDistinct(List<String> ids, String what) {
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (String id : ids) {
            requireId(id, "a " + what);
            if (!seen.add(id)) throw new IllegalArgumentException("The same " + what + " twice");
        }
    }

    static void requireId(@Nullable String id, String what) {
        if (id == null || id.isBlank()) throw new IllegalArgumentException("Expected " + what);
    }

    // Reading

    static ProjectFields projectFields(JsonNode data) {
        JsonNode project = data.path("organization").path("projectV2");
        if (!project.isObject()) throw new UnreadableAnswer("organization.projectV2");
        JsonNode fields = project.path("fields");
        return new ProjectFields(
                text(project, "id"),
                text(project, "title"),
                instant(project, "updatedAt"),
                fields(fields),
                pageInfo(fields),
                cost(data));
    }

    /**
     * A page of fields as {@link #FIELD_NODES} selects it; a field of no common kind is left out.
     */
    private static List<ProjectField> fields(JsonNode fields) {
        List<ProjectField> read = new ArrayList<>();
        for (JsonNode node : nodes(fields, "fields")) {
            if (!node.has("id")) continue;
            List<FieldOption> options = new ArrayList<>();
            if (node.has("options"))
                for (JsonNode option : list(node.path("options"), "options"))
                    options.add(option(option));
            read.add(
                    new ProjectField(
                            text(node, "id"),
                            text(node, "name"),
                            text(node, "dataType"),
                            options,
                            number(node, "databaseId")));
        }
        return read;
    }

    /** A page of a repository's open issue ids; a repository answered null fails. */
    static OpenIssueIds openIssueIds(JsonNode data) {
        JsonNode issues = data.path("repository").path("issues");
        if (!issues.isObject()) throw new UnreadableAnswer("repository.issues");
        List<String> ids = new ArrayList<>();
        for (JsonNode node : nodes(issues, "issues")) ids.add(text(node, "id"));
        return new OpenIssueIds(ids, count(issues), pageInfo(issues), cost(data));
    }

    /**
     * A page of stamps; an issue's sub-issues and blockers read when they were asked, and are null
     * when not.
     */
    static ItemStamps itemStamps(JsonNode data, boolean relations) {
        JsonNode items = data.path("organization").path("projectV2").path("items");
        if (!items.isObject()) throw new UnreadableAnswer("organization.projectV2.items");
        List<ItemStamp> read = new ArrayList<>();
        for (JsonNode node : nodes(items, "items")) {
            JsonNode content = node.path("content");
            boolean issue = content.path("__typename").asText().equals("Issue");
            read.add(
                    new ItemStamp(
                            text(node, "id"),
                            flag(node, "isArchived"),
                            instant(node, "updatedAt"),
                            issue ? text(content, "id") : null,
                            issue ? instant(content, "updatedAt") : null,
                            issue && relations ? counted(content.path("subIssues")) : null,
                            issue && relations ? counted(content.path("blockedBy")) : null));
        }
        return new ItemStamps(read, pageInfo(items), cost(data), count(items));
    }

    /** A page of items with their values; an item of no issue names no issue and no repository. */
    static ProjectItemValues projectItemValues(JsonNode data) {
        JsonNode items = data.path("organization").path("projectV2").path("items");
        if (!items.isObject()) throw new UnreadableAnswer("organization.projectV2.items");
        List<ItemValues> read = new ArrayList<>();
        for (JsonNode node : nodes(items, "items")) {
            JsonNode content = node.path("content");
            boolean issue = content.path("__typename").asText().equals("Issue");
            read.add(
                    new ItemValues(
                            text(node, "id"),
                            flag(node, "isArchived"),
                            instant(node, "updatedAt"),
                            issue ? text(content, "id") : null,
                            issue ? text(content.path("repository"), "nameWithOwner") : null,
                            values(node),
                            pageInfo(node.path("fieldValues"))));
        }
        return new ProjectItemValues(read, pageInfo(items), cost(data), count(items));
    }

    static ProjectItems projectItems(JsonNode data) {
        JsonNode items = data.path("organization").path("projectV2").path("items");
        if (!items.isObject()) throw new UnreadableAnswer("organization.projectV2.items");
        List<ProjectItem> read = new ArrayList<>();
        for (JsonNode node : nodes(items, "items")) read.add(projectItem(node));
        return new ProjectItems(read, pageInfo(items), cost(data), count(items));
    }

    /** An item as {@link #ITEM} selects it. */
    static ProjectItem projectItem(JsonNode node) {
        JsonNode content = node.path("content");
        BoardIssue issue =
                content.path("__typename").asText().equals("Issue") ? issue(content) : null;
        return new ProjectItem(
                text(node, "id"),
                flag(node, "isArchived"),
                instant(node, "updatedAt"),
                issue,
                values(node),
                pageInfo(node.path("fieldValues")),
                count(node.path("fieldValues")));
    }

    /** Each id's issue in its place; an id of no issue, or one GitHub does not know, reads null. */
    static IssueBoard issueBoard(JsonNode data, int asked, String projectId) {
        JsonNode nodes = data.path("nodes");
        if (!nodes.isArray() || nodes.size() != asked) throw new UnreadableAnswer("nodes");
        List<@Nullable IssueOnBoard> read = new ArrayList<>();
        for (JsonNode node : nodes) read.add(onBoard(node, projectId));
        return new IssueBoard(read, cost(data));
    }

    /**
     * Each reference's issue in its place, from the aliases {@link #issueBoardByNumber(List,
     * ItemLimits)} asked; an unknown repository or number, or one of no issue, reads null.
     */
    static IssueBoard issueBoardByNumber(JsonNode data, List<IssueNumber> asked, String projectId) {
        List<List<String>> repositories = repositories(asked);
        List<@Nullable IssueOnBoard> read = new ArrayList<>();
        for (int index = 0; index < asked.size(); index++) {
            String alias = "r" + repositories.indexOf(repositoryKey(asked.get(index)));
            if (!data.has(alias)) throw new UnreadableAnswer(alias);
            JsonNode repository = data.get(alias);
            if (repository.isNull()) {
                read.add(null);
                continue;
            }
            if (!repository.has("i" + index)) throw new UnreadableAnswer(alias + ".i" + index);
            read.add(onBoard(repository.get("i" + index), projectId));
        }
        return new IssueBoard(read, cost(data));
    }

    /** The issue a node holds with its item in the project; null when it holds no issue. */
    private static @Nullable IssueOnBoard onBoard(JsonNode node, String projectId) {
        if (!node.path("__typename").asText().equals("Issue")) return null;
        String itemId = null;
        boolean archived = false;
        List<ItemValue> values = List.of();
        PageInfo valuesPage = new PageInfo(false, null);
        int valueCount = 0;
        JsonNode projectItems = node.path("projectItems");
        for (JsonNode item : nodes(projectItems, "projectItems")) {
            if (projectId.equals(text(item.path("project"), "id"))) {
                itemId = text(item, "id");
                archived = flag(item, "isArchived");
                values = values(item);
                valuesPage = pageInfo(item.path("fieldValues"));
                valueCount = count(item.path("fieldValues"));
            }
        }
        // Past its first projects the issue may still have an item here; it is not off the board.
        if (itemId == null && pageInfo(projectItems).hasNextPage())
            throw new UnreadableAnswer("projectItems past the first page");
        return new IssueOnBoard(issue(node), itemId, values, valuesPage, valueCount, archived);
    }

    /**
     * Each known issue's newest comments, by its id in the order asked; an unknown id, or one of no
     * issue, is left out. A page's {@code PageInfo} says whether older comments follow.
     */
    static Map<String, ListPage<IssueComment>> issueComments(JsonNode data, List<String> asked) {
        JsonNode nodes = data.path("nodes");
        if (!nodes.isArray() || nodes.size() != asked.size()) throw new UnreadableAnswer("nodes");
        GraphQlCost cost = cost(data);
        Map<String, ListPage<IssueComment>> read = new LinkedHashMap<>();
        for (int index = 0; index < asked.size(); index++) {
            JsonNode node = nodes.get(index);
            // Only null stands for an unknown id; a place without its type is a broken answer.
            if (node.isNull()) continue;
            if (!node.isObject()) throw new UnreadableAnswer("nodes");
            if (!text(node, "__typename").equals("Issue")) continue;
            if (!asked.get(index).equals(text(node, "id"))) throw new UnreadableAnswer("nodes.id");
            read.put(asked.get(index), comments(node.path("comments"), cost));
        }
        return read;
    }

    /**
     * An issue's comments before a cursor; a page that names a cursor already followed fails the
     * read, so cursors that do not move, or move in a cycle, never loop.
     */
    static ListPage<IssueComment> olderComments(JsonNode data, Set<String> followed) {
        var page = comments(connection(data, "comments"), cost(data));
        if (page.pageInfo().hasNextPage() && followed.contains(page.pageInfo().endCursor()))
            throw new UnreadableAnswer("comments.pageInfo.startCursor");
        return page;
    }

    private static ListPage<IssueComment> comments(JsonNode connection, GraphQlCost cost) {
        List<IssueComment> comments = new ArrayList<>();
        for (JsonNode comment : nodes(connection, "comments")) {
            comments.add(
                    new IssueComment(
                            text(comment, "id"),
                            text(comment, "body"),
                            instant(comment, "createdAt"),
                            author(comment)));
        }
        JsonNode page = connection.path("pageInfo");
        boolean older = flag(page, "hasPreviousPage");
        String cursor = optional(page, "startCursor");
        if (older && (cursor == null || cursor.isBlank()))
            throw new UnreadableAnswer("pageInfo.startCursor");
        return new ListPage<>(comments, new PageInfo(older, cursor), cost);
    }

    /** A comment's author's login: null only for a deleted account, which GitHub answers null. */
    private static @Nullable String author(JsonNode comment) {
        JsonNode author = comment.path("author");
        if (author.isNull()) return null;
        if (!author.isObject()) throw new UnreadableAnswer("author");
        return text(author, "login");
    }

    /** The rest of an issue's labels from a cursor. */
    static ListPage<String> labels(JsonNode data) {
        JsonNode labels = connection(data, "labels");
        List<String> names = new ArrayList<>();
        for (JsonNode label : nodes(labels, "labels")) names.add(text(label, "name"));
        return new ListPage<>(names, pageInfo(labels), cost(data));
    }

    /** The rest of an issue's sub-issues or blockers from a cursor. */
    static ListPage<IssueRef> refs(JsonNode data, String name) {
        JsonNode connection = connection(data, name);
        return new ListPage<>(refNodes(connection), pageInfo(connection), cost(data));
    }

    /** The rest of an item's field values from a cursor. */
    static ListPage<ItemValue> itemValues(JsonNode data) {
        JsonNode node = data.path("node");
        return new ListPage<>(values(node), pageInfo(connection(data, "fieldValues")), cost(data));
    }

    /** A node's connection; a node of another kind, or none, has none and fails the read. */
    private static JsonNode connection(JsonNode data, String name) {
        JsonNode connection = data.path("node").path(name);
        if (!connection.isObject()) throw new UnreadableAnswer("node." + name);
        return connection;
    }

    static StatusChanges statusChanges(JsonNode data) {
        JsonNode timeline = data.path("node").path("timelineItems");
        if (!timeline.isObject()) throw new UnreadableAnswer("node.timelineItems");
        List<StatusChange> read = new ArrayList<>();
        for (JsonNode node : nodes(timeline, "timelineItems")) {
            if (!node.path("__typename").asText().equals("ProjectV2ItemStatusChangedEvent"))
                continue;
            read.add(
                    new StatusChange(
                            instant(node, "createdAt"),
                            optional(node, "previousStatus"),
                            optional(node, "status"),
                            optional(node.path("actor"), "login"),
                            optional(node.path("project"), "id")));
        }
        return new StatusChanges(read, pageInfo(timeline), cost(data));
    }

    static FieldOptions fieldOptions(JsonNode data, @Nullable RateLimit rateLimit) {
        JsonNode options = data.path("updateProjectV2Field").path("projectV2Field").path("options");
        if (!options.isArray())
            throw new UnreadableAnswer("updateProjectV2Field.projectV2Field.options");
        List<FieldOption> read = new ArrayList<>();
        for (JsonNode option : options) read.add(option(option));
        return new FieldOptions(read, rateLimit);
    }

    static String itemId(JsonNode part, String payload) {
        return text(part.path(payload), "id");
    }

    /** A part's issue id, which must be the issue sent in that place. */
    static String issueId(JsonNode part, String sent) {
        return sentId(part, "issue", sent);
    }

    /** A delete's answered item id, which must be the item sent in that place. */
    static String deletedItemId(JsonNode part, String sent) {
        String id = text(part, "deletedItemId");
        if (!id.equals(sent)) throw new UnreadableAnswer("deletedItemId");
        return id;
    }

    /** A part's id, which must be the one sent in that place. */
    static String sentId(JsonNode part, String payload, String sent) {
        String id = itemId(part, payload);
        if (!id.equals(sent)) throw new UnreadableAnswer(payload + ".id");
        return id;
    }

    static CreatedIssue createdIssue(JsonNode part) {
        JsonNode issue = part.path("issue");
        return new CreatedIssue(
                text(issue, "id"),
                number(issue, "databaseId"),
                Math.toIntExact(number(issue, "number")),
                URI.create(text(issue, "url")));
    }

    /**
     * Reads an aliased mutation's answer: per part, in order, its value or the message GitHub gave
     * for it. An error naming no part sent, or a part with neither, fails the whole call.
     */
    static <T> Batch<T> batch(
            GitHubClient.GraphQlAnswer answer, int parts, Function<JsonNode, T> read) {
        return batch(answer, parts, (index, part) -> read.apply(part));
    }

    /**
     * As {@link #batch(GitHubClient.GraphQlAnswer, int, Function)}, reading a part by its place.
     */
    static <T> Batch<T> batch(
            GitHubClient.GraphQlAnswer answer,
            int parts,
            java.util.function.BiFunction<Integer, JsonNode, T> read) {
        JsonNode envelope = answer.envelope();
        JsonNode data = envelope.path("data");
        Map<Integer, Batch.Outcome<T>> refused = new LinkedHashMap<>();
        for (JsonNode error : envelope.path("errors")) {
            String alias = error.path("path").path(0).asText();
            Integer index = aliasIndex(alias, parts);
            // A rate limit on the whole request names no part, so it fails the call.
            if (index == null) throw answer.failure(error);
            String message = answer.scrubbed(error);
            Batch.Outcome<T> first = refused.get(index);
            // An error inside a payload GitHub answered came after the part's write ran: what it
            // read back is not whole, so whether it saved what the caller meant is not known.
            if (first != null && first.kind() == Batch.Kind.UNKNOWN) continue;
            if (error.path("path").size() > 1 && data.path(alias).isObject()) {
                refused.put(index, Batch.Outcome.unknown(message));
                continue;
            }
            boolean limited = GitHubClient.GraphQlAnswer.limits(error);
            // A part's first error stands, unless a later one says it may pass when tried again.
            if (first != null && (first.rateLimited() || !limited)) continue;
            refused.put(
                    index,
                    limited ? Batch.Outcome.rateLimited(message) : Batch.Outcome.refused(message));
        }
        List<Batch.Outcome<T>> outcomes = new ArrayList<>();
        for (int index = 0; index < parts; index++) {
            JsonNode part = data.path("a" + index);
            Batch.Outcome<T> error = refused.get(index);
            if (error != null) {
                outcomes.add(error);
            } else if (part.isObject()) {
                outcomes.add(Batch.Outcome.of(read.apply(index, part)));
            } else {
                throw answer.failure("GitHub answered no part " + index + " of the batch");
            }
        }
        return new Batch<>(outcomes, answer.rateLimit(), answer.rateLimitDelay());
    }

    private static @Nullable Integer aliasIndex(String alias, int parts) {
        if (!alias.matches("a(0|[1-9][0-9]{0,2})")) return null;
        int index = Integer.parseInt(alias.substring(1));
        return index < parts ? index : null;
    }

    private static BoardIssue issue(JsonNode node) {
        List<String> labels = new ArrayList<>();
        for (JsonNode label : nodes(node.path("labels"), "labels")) labels.add(text(label, "name"));
        JsonNode parent = node.path("parent");
        JsonNode type = node.path("issueType");
        return new BoardIssue(
                text(node, "id"),
                number(node, "databaseId"),
                Math.toIntExact(number(node, "number")),
                text(node, "title"),
                optional(node, "body"),
                text(node, "state"),
                optional(node, "stateReason"),
                instant(node, "updatedAt"),
                text(node.path("repository"), "nameWithOwner"),
                labels,
                parent.isObject() ? parent(parent) : null,
                counted(node.path("subIssues")),
                counted(node.path("blockedBy")),
                pageInfo(node.path("labels")),
                type.isObject() ? text(type, "name") : null,
                optionalInstant(node, "closedAt"),
                fieldOptions(node.path("issueFieldValues")),
                count(node.path("labels")),
                assignees(node.path("assignees")),
                node.path("author").isObject() ? text(node.path("author"), "login") : null,
                text(node, "authorAssociation"));
    }

    private static IssueParent parent(JsonNode parent) {
        return new IssueParent(
                text(parent, "id"),
                Math.toIntExact(number(parent, "number")),
                text(parent.path("repository"), "nameWithOwner"));
    }

    /** An issue's assignees' logins; GitHub allows no more than fit in one read. */
    private static List<String> assignees(JsonNode connection) {
        List<String> logins = new ArrayList<>();
        for (JsonNode assignee : nodes(connection, "assignees"))
            logins.add(text(assignee, "login"));
        if (logins.size() != count(connection)) throw new UnreadableAnswer("assignees.totalCount");
        return logins;
    }

    /** How many entries GitHub counts in a list, past the page it shows too. */
    private static int count(JsonNode connection) {
        return Math.toIntExact(number(connection, "totalCount"));
    }

    /** An issue's first page of a list, with every entry GitHub counts in it. */
    private static IssueRefs counted(JsonNode connection) {
        return new IssueRefs(refNodes(connection), pageInfo(connection), count(connection));
    }

    private static List<IssueRef> refNodes(JsonNode connection) {
        if (!connection.isObject()) throw new UnreadableAnswer("an issue's connection");
        List<IssueRef> refs = new ArrayList<>();
        for (JsonNode node : nodes(connection, "an issue's connection")) {
            refs.add(
                    new IssueRef(
                            text(node, "id"),
                            number(node, "databaseId"),
                            Math.toIntExact(number(node, "number")),
                            text(node.path("repository"), "nameWithOwner")));
        }
        return refs;
    }

    private static List<ItemValue> values(JsonNode item) {
        List<ItemValue> values = new ArrayList<>();
        for (JsonNode value : nodes(item.path("fieldValues"), "fieldValues")) {
            String kind = value.path("__typename").asText();
            switch (kind) {
                case "ProjectV2ItemFieldSingleSelectValue" ->
                        values.add(
                                new ItemValue(
                                        fieldOf(value),
                                        text(value, "optionId"),
                                        text(value, "name"),
                                        null,
                                        null,
                                        optionalInstant(value, "updatedAt")));
                case "ProjectV2ItemFieldTextValue" ->
                        values.add(
                                new ItemValue(
                                        fieldOf(value),
                                        null,
                                        null,
                                        text(value, "text"),
                                        null,
                                        optionalInstant(value, "updatedAt")));
                case "ProjectV2ItemFieldNumberValue" ->
                        values.add(
                                new ItemValue(
                                        fieldOf(value),
                                        null,
                                        null,
                                        null,
                                        decimal(value, "number"),
                                        optionalInstant(value, "updatedAt")));
                default -> {
                    // A kind of value the board does not read, such as a date or a repository.
                }
            }
        }
        return values;
    }

    private static FieldOption option(JsonNode option) {
        return new FieldOption(
                text(option, "id"),
                text(option, "name"),
                optional(option, "color"),
                optional(option, "description"));
    }

    private static PageInfo pageInfo(JsonNode connection) {
        JsonNode page = connection.path("pageInfo");
        if (!page.path("hasNextPage").isBoolean()) throw new UnreadableAnswer("pageInfo");
        return new PageInfo(page.path("hasNextPage").asBoolean(), optional(page, "endCursor"));
    }

    private static GraphQlCost cost(JsonNode data) {
        JsonNode limit = data.path("rateLimit");
        if (!limit.path("cost").isInt() || !limit.path("remaining").isInt()) {
            throw new UnreadableAnswer("rateLimit");
        }
        return new GraphQlCost(
                limit.path("cost").asInt(),
                limit.path("remaining").asInt(),
                instant(limit, "resetAt"));
    }

    private static String text(JsonNode node, String name) {
        JsonNode value = node.path(name);
        if (!value.isTextual()) throw new UnreadableAnswer(name);
        return value.asText();
    }

    private static @Nullable String optional(JsonNode node, String name) {
        JsonNode value = node.path(name);
        if (value.isMissingNode() || value.isNull()) return null;
        if (!value.isTextual()) throw new UnreadableAnswer(name);
        return value.asText();
    }

    private static long number(JsonNode node, String name) {
        JsonNode value = node.path(name);
        if (!value.canConvertToLong()) throw new UnreadableAnswer(name);
        return value.asLong();
    }

    private static Instant instant(JsonNode node, String name) {
        try {
            return Instant.parse(text(node, name));
        } catch (java.time.format.DateTimeParseException unreadable) {
            throw new UnreadableAnswer(name);
        }
    }

    /** An issue's single-select values; one read holds them all, or the read fails. */
    private static List<IssueFieldOption> fieldOptions(JsonNode connection) {
        List<JsonNode> values = nodes(connection, "issueFieldValues");
        if (number(connection, "totalCount") != values.size()) {
            throw new UnreadableAnswer("issueFieldValues.totalCount");
        }
        List<IssueFieldOption> options = new ArrayList<>();
        for (JsonNode value : values) {
            if ("IssueFieldSingleSelectValue".equals(value.path("__typename").asText())) {
                options.add(
                        new IssueFieldOption(
                                text(value.path("field"), "name"), text(value, "name")));
            }
        }
        return options;
    }

    private static @Nullable Instant optionalInstant(JsonNode node, String name) {
        // Asked for always, so a missing field is a broken answer, never an issue left open.
        if (node.path(name).isMissingNode()) throw new UnreadableAnswer(name);
        return optional(node, name) == null ? null : instant(node, name);
    }

    /** A connection's {@code nodes}, each an object; a connection or list missing fails. */
    private static List<JsonNode> nodes(JsonNode connection, String what) {
        if (!connection.isObject()) throw new UnreadableAnswer(what);
        return list(connection.path("nodes"), what + ".nodes");
    }

    private static List<JsonNode> list(JsonNode array, String what) {
        if (!array.isArray()) throw new UnreadableAnswer(what);
        List<JsonNode> elements = new ArrayList<>();
        for (JsonNode element : array) {
            if (!element.isObject()) throw new UnreadableAnswer(what);
            elements.add(element);
        }
        return elements;
    }

    private static boolean flag(JsonNode node, String name) {
        JsonNode value = node.path(name);
        if (!value.isBoolean()) throw new UnreadableAnswer(name);
        return value.asBoolean();
    }

    private static String fieldOf(JsonNode value) {
        return text(value.path("field"), "id");
    }

    private static double decimal(JsonNode node, String name) {
        JsonNode value = node.path(name);
        if (!value.isNumber() || !Double.isFinite(value.asDouble()))
            throw new UnreadableAnswer(name);
        return value.asDouble();
    }
}
