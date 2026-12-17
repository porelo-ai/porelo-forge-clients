package org.fuin.porelo.forge.github.fake;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.BiConsumer;
import org.jspecify.annotations.Nullable;

/**
 * The GraphQL queries of the board, each by its operation name, answered in the shape GitHub's
 * recorded answer to the same document has. Each read spends its cost as {@link GraphQlCost}
 * reckons it from the document and, where the document selects {@code rateLimit}, answers it.
 */
final class GraphQlReads {
    private static final JsonNodeFactory JSON = JsonNodeFactory.instance;
    private static final int MOST_ITEMS = 100;
    private static final int LIST_PAGE = 100;
    private static final int MOST_ASSIGNEES = 10;
    private static final int STAMP_RELATIONS = 100;

    List<Route> routes() {
        return List.of(
                new GraphQlRoute("ProjectFields", this::projectFields),
                new GraphQlRoute("ProjectItems", this::projectItems),
                new GraphQlRoute("ProjectItemStamps", this::projectItemStamps),
                new GraphQlRoute("ProjectItemValues", this::projectItemValues),
                new GraphQlRoute("IssueBoard", this::issueBoard),
                new GraphQlRoute("IssueBoardByNumber", this::issueBoardByNumber),
                new GraphQlRoute(
                        "IssueLabels",
                        answer ->
                                issueList(
                                        answer,
                                        "labels",
                                        issue -> BoardView.labels(issue),
                                        (node, label) -> node.put("name", label.name))),
                new GraphQlRoute(
                        "IssueSubIssues",
                        answer ->
                                issueList(
                                        answer,
                                        "subIssues",
                                        issue -> answer.view.issues(issue.subIssues),
                                        GraphQlReads::ref)),
                new GraphQlRoute(
                        "IssueBlockedBy",
                        answer ->
                                issueList(
                                        answer,
                                        "blockedBy",
                                        issue -> answer.view.issues(issue.blockedBy),
                                        GraphQlReads::ref)),
                new GraphQlRoute("ItemValues", this::itemValues),
                new GraphQlRoute("IssueComments", this::issueComments),
                new GraphQlRoute("OlderIssueComments", this::olderIssueComments),
                new GraphQlRoute("StatusChanges", this::statusChanges),
                new GraphQlRoute("Look", this::look),
                new GraphQlRoute("OpenIssueIds", this::openIssueIds));
    }

    // Operations

    private void projectFields(Answer answer) {
        ObjectNode project = project(answer);
        if (project == null) return;
        Board board = answer.view.board;
        project.put("id", board.projectId);
        project.put("title", board.projectTitle);
        project.put("updatedAt", BoardView.time(board.projectUpdatedAt));
        fields(project, answer.optional("after"), answer);
    }

    /** A page of the project's fields, as the read of its fields and the look answer it. */
    private static void fields(ObjectNode project, @Nullable String after, Answer answer) {
        listPage(
                project.putObject("fields"),
                answer.view.board.fields,
                LIST_PAGE,
                after,
                false,
                answer,
                GraphQlReads::field);
    }

    private void projectItems(Answer answer) {
        ObjectNode project = project(answer);
        if (project == null) return;
        Limits limits = Limits.of(answer);
        itemPage(project, answer, (node, item) -> item(node, item, limits, answer));
    }

    /** An item as the page of items answers it. */
    private static void item(ObjectNode node, Board.Item item, Limits limits, Answer answer) {
        node.put("id", item.id);
        node.put("isArchived", item.archived);
        node.put("updatedAt", BoardView.time(item.updatedAt));
        content(node, item, answer, (content, issue) -> issue(content, issue, limits, answer));
        values(node.putObject("fieldValues"), item, limits.fieldValues, null, true, answer);
    }

    // What a write reads back

    /**
     * An item as the page of items answers it, with its project, for a write's payload; the nested
     * lists as long as a read's variables of the same names ask.
     */
    static ObjectNode writtenItem(Board board, Board.Item item, JsonNode variables) {
        Answer answer = new Answer(new BoardView(board), variables);
        ObjectNode node = JSON.objectNode();
        item(node, item, Limits.of(answer), answer);
        project(node, board);
        return node;
    }

    /**
     * An issue as a read answers it, with its item on the board's project, for a write's payload;
     * the nested lists as long as a read's variables of the same names ask.
     */
    static ObjectNode writtenIssue(Board board, Board.Issue issue, JsonNode variables) {
        Answer answer = new Answer(new BoardView(board), variables);
        Limits limits = Limits.of(answer);
        ObjectNode node = JSON.objectNode();
        node.put("__typename", "Issue");
        issue(node, issue, limits, answer);
        node.put("url", "https://github.com/" + issue.repo.fullName() + "/issues/" + issue.number);
        ObjectNode projectItems = node.putObject("projectItems");
        ArrayNode nodes = projectItems.putArray("nodes");
        Board.Item item = answer.view.itemOf(issue.id);
        if (item != null) {
            ObjectNode onBoard = nodes.addObject();
            item(onBoard, item, limits, answer);
            project(onBoard, board);
        }
        ObjectNode page = projectItems.putObject("pageInfo");
        page.put("hasNextPage", false);
        if (item != null) page.put("endCursor", BoardView.place(1));
        else page.putNull("endCursor");
        return node;
    }

    private static void project(ObjectNode item, Board board) {
        ObjectNode project = item.putObject("project");
        project.put("id", board.projectId);
        project.put("updatedAt", BoardView.time(board.projectUpdatedAt));
    }

    private void projectItemStamps(Answer answer) {
        ObjectNode project = project(answer);
        if (project == null) return;
        int relations = answer.number("relations", STAMP_RELATIONS);
        // GitHub answers an issue's lists only where the document selects them.
        boolean subIssues = answer.selects("subIssues");
        boolean blockedBy = answer.selects("blockedBy");
        itemPage(
                project,
                answer,
                (node, item) -> {
                    node.put("id", item.id);
                    node.put("isArchived", item.archived);
                    node.put("updatedAt", BoardView.time(item.updatedAt));
                    content(
                            node,
                            item,
                            answer,
                            (content, issue) -> {
                                content.put("id", issue.id);
                                content.put("updatedAt", BoardView.time(issue.updatedAt));
                                if (subIssues)
                                    refs(content, "subIssues", issue.subIssues, relations, answer);
                                if (blockedBy)
                                    refs(content, "blockedBy", issue.blockedBy, relations, answer);
                            });
                });
    }

    private void projectItemValues(Answer answer) {
        ObjectNode project = project(answer);
        if (project == null) return;
        int fieldValues = Limits.of(answer).fieldValues;
        itemPage(
                project,
                answer,
                (node, item) -> {
                    node.put("id", item.id);
                    node.put("isArchived", item.archived);
                    node.put("updatedAt", BoardView.time(item.updatedAt));
                    content(
                            node,
                            item,
                            answer,
                            (content, issue) -> {
                                content.put("id", issue.id);
                                content.putObject("repository")
                                        .put("nameWithOwner", issue.repo.fullName());
                            });
                    values(node.putObject("fieldValues"), item, fieldValues, null, true, answer);
                });
    }

    private void issueBoard(Answer answer) {
        Limits limits = Limits.of(answer);
        ArrayNode nodes = answer.data.putArray("nodes");
        int index = 0;
        for (JsonNode id : answer.variables.path("ids")) {
            Board.Issue issue = answer.view.issue(id.asText());
            if (issue != null) {
                boardIssue(nodes.addObject(), issue, limits, answer);
            } else if (answer.view.item(id.asText()) != null) {
                // A node of another kind answers only what the document asks of every node.
                nodes.addObject().put("__typename", "ProjectV2Item");
            } else {
                nodes.addNull();
                answer.notFound(
                        "Could not resolve to a node with the global id of '" + id.asText() + "'.",
                        "nodes",
                        index);
            }
            index++;
        }
    }

    /**
     * Issues by repository and number, as the document's structure names them: each {@code
     * repository(owner:, name:)} under its alias, each {@code issue(number:)} inside it under its
     * alias, the arguments given as variables or literals in any order. An alias of another field
     * refuses the whole document naming it, as GitHub refuses a document it cannot run.
     */
    private void issueBoardByNumber(Answer answer) {
        Limits limits = Limits.of(answer);
        List<GraphQlDocument.Field> top = answer.parsed().selection();
        for (GraphQlDocument.Field field : top) {
            if (field.name().equals("rateLimit")) continue;
            if (!field.name().equals("repository")) throw cannotRead(field, "IssueBoardByNumber");
            for (GraphQlDocument.Field inner : field.selection())
                if (!inner.name().equals("issue") || !inner.arguments().containsKey("number"))
                    throw cannotRead(inner, "IssueBoardByNumber");
            if (!field.arguments().containsKey("owner") || !field.arguments().containsKey("name"))
                throw cannotRead(field, "IssueBoardByNumber");
        }
        for (GraphQlDocument.Field field : top) {
            if (field.name().equals("rateLimit")) continue;
            String owner = argument(field, "owner", answer).asText();
            String name = argument(field, "name", answer).asText();
            Board.Repo repo = answer.view.board.repo(owner, name);
            if (repo == null) {
                answer.data.putNull(field.alias());
                answer.notFound(
                        "Could not resolve to a Repository with the name '"
                                + owner
                                + "/"
                                + name
                                + "'.",
                        field.alias());
                continue;
            }
            ObjectNode repository = answer.data.putObject(field.alias());
            for (GraphQlDocument.Field inner : field.selection()) {
                long number = argument(inner, "number", answer).asLong();
                Board.Issue issue = answer.view.issue(repo, number);
                if (issue == null) {
                    repository.putNull(inner.alias());
                    answer.notFound(
                            "Could not resolve to an Issue with the number of " + number + ".",
                            field.alias(),
                            inner.alias());
                } else {
                    boardIssue(repository.putObject(inner.alias()), issue, limits, answer);
                }
            }
        }
    }

    /** An argument's value, checked present before, taken from the variables where it names one. */
    private static JsonNode argument(GraphQlDocument.Field field, String name, Answer answer) {
        GraphQlDocument.Value value = field.arguments().get(name);
        if (value == null) throw cannotRead(field, "this document");
        return value.resolve(answer.variables);
    }

    private static GraphQlDocument.Unreadable cannotRead(
            GraphQlDocument.Field field, String operation) {
        return new GraphQlDocument.Unreadable(
                "The fake GitHub cannot read the alias '"
                        + field.alias()
                        + "' of the field '"
                        + field.name()
                        + "' in "
                        + operation);
    }

    private <T> void issueList(
            Answer answer,
            String name,
            java.util.function.Function<Board.Issue, List<T>> list,
            BiConsumer<ObjectNode, T> write) {
        String id = answer.optional("id");
        Board.Issue issue = answer.view.issue(id);
        ObjectNode node = node(answer, id, issue != null);
        if (node == null || issue == null) return;
        listPage(
                node.putObject(name),
                list.apply(issue),
                LIST_PAGE,
                answer.optional("after"),
                false,
                answer,
                write);
    }

    private void itemValues(Answer answer) {
        String id = answer.optional("id");
        Board.Item item = answer.view.item(id);
        ObjectNode node = node(answer, id, item != null);
        if (node == null || item == null) return;
        values(
                node.putObject("fieldValues"),
                item,
                LIST_PAGE,
                answer.optional("after"),
                false,
                answer);
    }

    private void issueComments(Answer answer) {
        ArrayNode nodes = answer.data.putArray("nodes");
        int index = 0;
        for (JsonNode id : answer.variables.path("ids")) {
            Board.Issue issue = answer.view.issue(id.asText());
            if (issue != null) {
                ObjectNode node = nodes.addObject();
                node.put("__typename", "Issue");
                node.put("id", issue.id);
                comments(node.putObject("comments"), issue.comments, null, answer);
            } else if (answer.view.item(id.asText()) != null) {
                nodes.addObject().put("__typename", "ProjectV2Item");
            } else {
                nodes.addNull();
                answer.notFound(
                        "Could not resolve to a node with the global id of '" + id.asText() + "'.",
                        "nodes",
                        index);
            }
            index++;
        }
    }

    private void olderIssueComments(Answer answer) {
        String id = answer.optional("id");
        Board.Issue issue = answer.view.issue(id);
        ObjectNode node = node(answer, id, issue != null);
        if (node == null || issue == null) return;
        comments(node.putObject("comments"), issue.comments, answer.optional("before"), answer);
    }

    // The board keeps no moves of an item's status, so every timeline is empty.
    private void statusChanges(Answer answer) {
        String id = answer.optional("id");
        Board.Issue issue = answer.view.issue(id);
        ObjectNode node = node(answer, id, issue != null);
        if (node == null || issue == null) return;
        ObjectNode timeline = node.putObject("timelineItems");
        timeline.putArray("nodes");
        ObjectNode page = timeline.putObject("pageInfo");
        page.put("hasNextPage", false);
        page.putNull("endCursor");
    }

    // The look

    /**
     * A poll's look, read by the document's structure: the project's last change and item count and
     * its first page of fields under {@code node(id:)}, each {@code repository(owner:, name:)}
     * under its alias with its count of open issues, on the board or off it, and the newest of its
     * issues of any state by {@code updatedAt}, and each issue of {@code nodes(ids:)} with its
     * change and state. A field of another kind refuses the whole document, as GitHub refuses a
     * document it cannot run.
     */
    private void look(Answer answer) {
        List<GraphQlDocument.Field> top = answer.parsed().selection();
        for (GraphQlDocument.Field field : top) {
            boolean known =
                    switch (field.name()) {
                        case "rateLimit" -> true;
                        case "node" -> field.arguments().containsKey("id");
                        case "nodes" -> field.arguments().containsKey("ids");
                        case "repository" ->
                                field.arguments().containsKey("owner")
                                        && field.arguments().containsKey("name");
                        default -> false;
                    };
            if (!known) throw cannotRead(field, "Look");
        }
        for (GraphQlDocument.Field field : top) {
            switch (field.name()) {
                case "node" -> lookProject(answer, field);
                case "repository" -> lookRepository(answer, field);
                case "nodes" -> lookIssues(answer, field);
                default -> {
                    // rateLimit is answered with the cost.
                }
            }
        }
    }

    private static void lookProject(Answer answer, GraphQlDocument.Field field) {
        Board board = answer.view.board;
        JsonNode id = argument(field, "id", answer);
        String projectId = id.isTextual() ? id.asText() : null;
        if (board.projectId.equals(projectId)) {
            ObjectNode project = answer.data.putObject(field.alias());
            project.put("updatedAt", BoardView.time(board.projectUpdatedAt));
            // As many as a page of items counts in its total.
            project.putObject("items").put("totalCount", selection(answer.view, null).size());
            // The look never pages its fields.
            fields(project, null, answer);
        } else if (answer.view.issue(projectId) != null || answer.view.item(projectId) != null) {
            answer.data.putObject(field.alias());
        } else {
            answer.data.putNull(field.alias());
            answer.notFound(
                    "Could not resolve to a node with the global id of '" + projectId + "'.",
                    field.alias());
        }
    }

    private static void lookRepository(Answer answer, GraphQlDocument.Field field) {
        Board board = answer.view.board;
        String owner = argument(field, "owner", answer).asText();
        String name = argument(field, "name", answer).asText();
        Board.Repo repo = board.repo(owner, name);
        if (repo == null) {
            answer.data.putNull(field.alias());
            answer.notFound(
                    "Could not resolve to a Repository with the name '" + owner + "/" + name + "'.",
                    field.alias());
            return;
        }
        int open = 0;
        Board.Issue newest = null;
        for (Board.Issue issue : board.issues.values()) {
            if (issue.repo != repo) continue;
            if (issue.open) open++;
            if (newest == null || issue.updatedAt.isAfter(newest.updatedAt)) newest = issue;
        }
        ObjectNode repository = answer.data.putObject(field.alias());
        repository.putObject("issues").put("totalCount", open);
        ArrayNode nodes = repository.putObject("newest").putArray("nodes");
        if (newest != null) nodes.addObject().put("updatedAt", BoardView.time(newest.updatedAt));
    }

    private static void lookIssues(Answer answer, GraphQlDocument.Field field) {
        ArrayNode nodes = answer.data.putArray(field.alias());
        int index = 0;
        for (JsonNode id : argument(field, "ids", answer)) {
            Board.Issue issue = answer.view.issue(id.asText());
            if (issue != null) {
                ObjectNode node = nodes.addObject();
                node.put("id", issue.id);
                node.put("updatedAt", BoardView.time(issue.updatedAt));
                node.put("state", issue.open ? "OPEN" : "CLOSED");
            } else if (answer.view.item(id.asText()) != null) {
                // A fragment that does not apply answers an empty node.
                nodes.addObject();
            } else {
                nodes.addNull();
                answer.notFound(
                        "Could not resolve to a node with the global id of '" + id.asText() + "'",
                        field.alias(),
                        index);
            }
            index++;
        }
    }

    // A repository's open issue ids

    /**
     * A page of a repository's open issues' ids, on the board or off it, in the order they were
     * created, as GitHub's issues connection orders them by default; an unknown repository answers
     * null with GitHub's error.
     */
    private void openIssueIds(Answer answer) {
        Board board = answer.view.board;
        String owner = answer.optional("owner");
        String name = answer.optional("name");
        Board.Repo repo = owner == null || name == null ? null : board.repo(owner, name);
        if (repo == null) {
            answer.data.putNull("repository");
            answer.notFound(
                    "Could not resolve to a Repository with the name '" + owner + "/" + name + "'.",
                    "repository");
            return;
        }
        List<Board.Issue> open = new ArrayList<>();
        for (Board.Issue issue : board.issues.values())
            if (issue.repo == repo && issue.open) open.add(issue);
        open.sort(java.util.Comparator.comparing(issue -> issue.createdAt));
        listPage(
                answer.data.putObject("repository").putObject("issues"),
                open,
                answer.number("first", LIST_PAGE),
                answer.optional("after"),
                true,
                answer,
                (node, issue) -> node.put("id", issue.id));
    }

    // Parts

    /** The project the variables name, or null with GitHub's error when there is none. */
    private static @Nullable ObjectNode project(Answer answer) {
        Board board = answer.view.board;
        String org = answer.optional("org");
        if (org == null || !org.equalsIgnoreCase(board.org)) {
            answer.data.putNull("organization");
            answer.notFound(
                    "Could not resolve to an Organization with the login of '" + org + "'.",
                    "organization");
            return null;
        }
        ObjectNode organization = answer.data.putObject("organization");
        int number = answer.number("number", 0);
        if (number != board.projectNumber) {
            organization.putNull("projectV2");
            answer.notFound(
                    "Could not resolve to a ProjectV2 with the number " + number + ".",
                    "organization",
                    "projectV2");
            return null;
        }
        return organization.putObject("projectV2");
    }

    /**
     * The node a query of one id reads: an object for a node of the kind asked, an empty object for
     * a node of another kind, as GitHub answers a fragment that does not apply, and null with
     * GitHub's error for an id it does not know.
     */
    private static @Nullable ObjectNode node(Answer answer, @Nullable String id, boolean ofKind) {
        if (ofKind) return answer.data.putObject("node");
        if (answer.view.issue(id) != null || answer.view.item(id) != null) {
            answer.data.putObject("node");
            return null;
        }
        answer.data.putNull("node");
        answer.notFound("Could not resolve to a node with the global id of '" + id + "'.", "node");
        return null;
    }

    /** The items a filter selects, archived ones left out as GitHub leaves them out. */
    static List<Board.Item> selection(BoardView view, @Nullable String query) {
        List<Board.Item> selected = new ArrayList<>();
        List<Filter> filters = Filter.parse(query);
        if (filters == null) return selected;
        for (Board.Item item : view.board.items) {
            if (item.archived) continue;
            boolean all = true;
            for (Filter filter : filters) all &= filter.selects(view, item);
            if (all) selected.add(item);
        }
        return selected;
    }

    private static void itemPage(
            ObjectNode project, Answer answer, BiConsumer<ObjectNode, Board.Item> write) {
        int asked = answer.number("first", MOST_ITEMS);
        if (asked > MOST_ITEMS) {
            // GitHub's words for a page above its limit are not recorded; these name the limit.
            project.putNull("items");
            ObjectNode error = answer.errors.addObject();
            error.putArray("path").add("organization").add("projectV2").add("items");
            error.put(
                    "message",
                    "Requesting "
                            + asked
                            + " records on the `items` connection exceeds the `first` limit of "
                            + MOST_ITEMS
                            + " records.");
            return;
        }
        ObjectNode items = project.putObject("items");
        List<Board.Item> selection = selection(answer.view, answer.optional("query"));
        int first = Math.max(1, asked);
        int start = BoardView.itemsBefore(answer.view.board, selection, answer.optional("after"));
        if (start < 0) {
            answer.error("`after` does not name a cursor of this list");
            start = selection.size();
        }
        int end = Math.min(selection.size(), start + first);
        items.put("totalCount", selection.size());
        ArrayNode nodes = items.putArray("nodes");
        for (int index = start; index < end; index++) {
            write.accept(nodes.addObject(), selection.get(index));
        }
        ObjectNode page = items.putObject("pageInfo");
        page.put("hasNextPage", end < selection.size());
        if (end > start) page.put("endCursor", BoardView.itemCursor(selection.get(end - 1), end));
        else page.putNull("endCursor");
    }

    private static void content(
            ObjectNode node,
            Board.Item item,
            Answer answer,
            BiConsumer<ObjectNode, Board.Issue> write) {
        if (item.contentId == null) {
            node.putObject("content").put("__typename", "DraftIssue");
            return;
        }
        Board.Issue issue = answer.view.issue(item.contentId);
        if (issue == null) {
            node.putNull("content");
            return;
        }
        ObjectNode content = node.putObject("content");
        content.put("__typename", "Issue");
        write.accept(content, issue);
    }

    /** An issue with its item in the board's project, as an issue read by id or number has it. */
    private static void boardIssue(
            ObjectNode node, Board.Issue issue, Limits limits, Answer answer) {
        node.put("__typename", "Issue");
        issue(node, issue, limits, answer);
        ObjectNode projectItems = node.putObject("projectItems");
        ArrayNode nodes = projectItems.putArray("nodes");
        Board.Item item = answer.view.itemOf(issue.id);
        if (item != null) {
            ObjectNode onBoard = nodes.addObject();
            onBoard.put("id", item.id);
            onBoard.put("isArchived", item.archived);
            onBoard.putObject("project").put("id", answer.view.board.projectId);
            values(onBoard.putObject("fieldValues"), item, limits.fieldValues, null, true, answer);
        }
        ObjectNode page = projectItems.putObject("pageInfo");
        page.put("hasNextPage", false);
        if (item != null) page.put("endCursor", BoardView.place(1));
        else page.putNull("endCursor");
    }

    private static void issue(ObjectNode node, Board.Issue issue, Limits limits, Answer answer) {
        node.put("id", issue.id);
        node.put("databaseId", issue.databaseId);
        node.put("number", issue.number);
        node.put("title", issue.title);
        node.put("body", issue.body);
        node.put("state", issue.open ? "OPEN" : "CLOSED");
        if (issue.stateReason == null) node.putNull("stateReason");
        else node.put("stateReason", issue.stateReason.toUpperCase(Locale.ROOT));
        node.put("updatedAt", BoardView.time(issue.updatedAt));
        if (issue.closedAt == null) node.putNull("closedAt");
        else node.put("closedAt", BoardView.time(issue.closedAt));
        if (issue.author == null) node.putNull("author");
        else node.putObject("author").put("login", issue.author);
        node.put("authorAssociation", issue.authorAssociation);
        ObjectNode assignees = node.putObject("assignees");
        assignees.put("totalCount", issue.assignees.size());
        ArrayNode logins = assignees.putArray("nodes");
        for (String login :
                issue.assignees.subList(0, Math.min(MOST_ASSIGNEES, issue.assignees.size()))) {
            logins.addObject().put("login", login);
        }
        node.putObject("repository").put("nameWithOwner", issue.repo.fullName());
        if (issue.issueType == null) node.putNull("issueType");
        else node.putObject("issueType").put("name", issue.issueType);
        listPage(
                node.putObject("labels"),
                BoardView.labels(issue),
                limits.labels,
                null,
                true,
                answer,
                (label, of) -> label.put("name", of.name));
        Board.Issue parent = answer.view.issue(issue.parentId);
        if (parent == null) {
            node.putNull("parent");
        } else {
            ObjectNode written = node.putObject("parent");
            written.put("id", parent.id);
            written.put("number", parent.number);
            written.putObject("repository").put("nameWithOwner", parent.repo.fullName());
        }
        refs(node, "subIssues", issue.subIssues, limits.subIssues, answer);
        refs(node, "blockedBy", issue.blockedBy, limits.blockedBy, answer);
        issueFieldValues(node.putObject("issueFieldValues"), issue, answer);
    }

    /**
     * An issue's organization issue field values, as the client selects them: a select value as
     * {@code IssueFieldSingleSelectValue} with its option's and its field's names, a date, text or
     * number value by its type name alone, all at once, as the client asks for more than any
     * organization holds.
     */
    private static void issueFieldValues(ObjectNode connection, Board.Issue issue, Answer answer) {
        connection.put("totalCount", issue.fieldValues.size());
        ArrayNode nodes = connection.putArray("nodes");
        for (Board.IssueFieldValue value : issue.fieldValues.values()) {
            Board.IssueField field = answer.view.board.issueField(value.fieldId());
            if (field == null) continue;
            ObjectNode node = nodes.addObject();
            Board.IssueFieldOption option = value.option();
            if (option != null) {
                node.put("__typename", "IssueFieldSingleSelectValue");
                node.put("name", option.name());
                node.putObject("field").put("name", field.name);
            } else {
                node.put(
                        "__typename",
                        switch (field.dataType) {
                            case "date" -> "IssueFieldDateValue";
                            case "number" -> "IssueFieldNumberValue";
                            default -> "IssueFieldTextValue";
                        });
            }
        }
    }

    private static void refs(
            ObjectNode node, String name, List<String> ids, int first, Answer answer) {
        listPage(
                node.putObject(name),
                answer.view.issues(ids),
                first,
                null,
                true,
                answer,
                GraphQlReads::ref);
    }

    private static void ref(ObjectNode node, Board.Issue issue) {
        node.put("id", issue.id);
        node.put("databaseId", issue.databaseId);
        node.put("number", issue.number);
        node.putObject("repository").put("nameWithOwner", issue.repo.fullName());
    }

    private static void values(
            ObjectNode connection,
            Board.Item item,
            int first,
            @Nullable String after,
            boolean total,
            Answer answer) {
        listPage(
                connection,
                answer.view.values(item),
                first,
                after,
                total,
                answer,
                (node, value) -> value(node, value.getKey(), value.getValue(), answer.view));
    }

    private static void value(
            ObjectNode node, Board.Field field, Board.Value value, BoardView view) {
        if (value.optionId() != null) {
            node.put("__typename", "ProjectV2ItemFieldSingleSelectValue");
            node.put("optionId", value.optionId());
            String name = view.optionName(field.id, value.optionId());
            node.put("name", name == null ? "" : name);
        } else if (value.text() != null) {
            node.put("__typename", "ProjectV2ItemFieldTextValue");
            node.put("text", value.text());
        } else if (value.number() != null) {
            node.put("__typename", "ProjectV2ItemFieldNumberValue");
            node.put("number", value.number());
        } else {
            node.put("__typename", "ProjectV2ItemFieldTextValue");
            node.put("text", "");
        }
        node.put("updatedAt", BoardView.time(value.updatedAt()));
        node.putObject("field").put("id", field.id);
    }

    private static void field(ObjectNode node, Board.Field field) {
        boolean select = field.dataType.equals("SINGLE_SELECT");
        node.put("__typename", select ? "ProjectV2SingleSelectField" : "ProjectV2Field");
        node.put("id", field.id);
        node.put("databaseId", field.databaseId);
        node.put("name", field.name);
        node.put("dataType", field.dataType);
        if (select) {
            ArrayNode options = node.putArray("options");
            for (Board.Option option : field.options) {
                ObjectNode written = options.addObject();
                written.put("id", option.id());
                written.put("name", option.name());
                written.put("color", option.color());
                written.put("description", option.description());
            }
        }
    }

    /** The newest comments before a cursor, oldest first, as {@code comments(last: 100)} reads. */
    private static void comments(
            ObjectNode connection,
            List<Board.Comment> all,
            @Nullable String before,
            Answer answer) {
        int end = all.size();
        if (before != null) {
            int place = BoardView.place(before);
            if (place < 1) answer.error("`before` does not name a cursor of this list");
            end = Math.clamp(place - 1L, 0, all.size());
        }
        int start = Math.max(0, end - LIST_PAGE);
        ArrayNode nodes = connection.putArray("nodes");
        for (Board.Comment comment : all.subList(start, end)) {
            ObjectNode node = nodes.addObject();
            node.put("id", comment.id());
            node.put("body", comment.body());
            node.put("createdAt", BoardView.time(comment.createdAt()));
            node.putObject("author").put("login", comment.author());
        }
        ObjectNode page = connection.putObject("pageInfo");
        page.put("hasPreviousPage", start > 0);
        if (end > start) page.put("startCursor", BoardView.place(start + 1));
        else page.putNull("startCursor");
    }

    /** A page of a list GitHub pages by place, with its total when the document asks for it. */
    private static <T> void listPage(
            ObjectNode connection,
            List<T> all,
            int first,
            @Nullable String after,
            boolean total,
            Answer answer,
            BiConsumer<ObjectNode, T> write) {
        int start = BoardView.place(after);
        if (start < 0) {
            answer.error("`after` does not name a cursor of this list");
            start = all.size();
        }
        start = Math.min(start, all.size());
        int end = Math.min(all.size(), start + Math.max(1, first));
        if (total) connection.put("totalCount", all.size());
        ArrayNode nodes = connection.putArray("nodes");
        for (int index = start; index < end; index++) {
            write.accept(nodes.addObject(), all.get(index));
        }
        ObjectNode page = connection.putObject("pageInfo");
        page.put("hasNextPage", end < all.size());
        if (end > start) page.put("endCursor", BoardView.place(end));
        else page.putNull("endCursor");
    }

    /**
     * The answer, its cost spent from the GraphQL budget whether the document asks for it or not,
     * as GitHub spends it; a document that selects {@code rateLimit} reads what is left under the
     * field's alias, as the headers say it.
     */
    private static Reply finish(Answer answer, Board board) {
        GraphQlDocument.Parsed parsed = answer.parsed();
        int cost = GraphQlCost.of(parsed, answer.variables);
        RateBudget.Snapshot left = board.budget().spend(true, cost);
        for (GraphQlDocument.Field field : parsed.selection()) {
            if (!field.name().equals("rateLimit")) continue;
            ObjectNode limit = answer.data.putObject(field.alias());
            limit.put("cost", cost);
            limit.put("remaining", left.remaining());
            limit.put("resetAt", BoardView.time(left.reset()));
        }
        ObjectNode envelope = JSON.objectNode();
        envelope.set("data", answer.data);
        if (!answer.errors.isEmpty()) envelope.set("errors", answer.errors);
        return Reply.json(200, envelope);
    }

    /** The sizes of the nested lists a read asks for, as the client's variables name them. */
    private record Limits(int labels, int subIssues, int blockedBy, int fieldValues) {
        static Limits of(Answer answer) {
            return new Limits(
                    answer.number("labels", 100),
                    answer.number("subIssues", 100),
                    answer.number("blockedBy", 100),
                    answer.number("fieldValues", 50));
        }
    }

    /**
     * One term of a project's item filter: {@code repo:} with one or more {@code <owner>/<name>}
     * split by commas, ignoring case, selecting the items of any of them, or {@code -repo:} with
     * the same, selecting the items of none of them; or {@code updated:} with {@code >=}, {@code
     * >}, {@code <=}, {@code <} or nothing before a day. The terms of a filter all hold for an item
     * it selects.
     */
    private record Filter(
            List<String> repositories, boolean not, @Nullable LocalDate day, String compare) {
        /** The terms of a filter; null when one is not understood, which selects no item. */
        static @Nullable List<Filter> parse(@Nullable String query) {
            List<Filter> filters = new ArrayList<>();
            if (query == null || query.isBlank()) return filters;
            for (String term : query.trim().split("\\s+")) {
                String lower = term.toLowerCase(Locale.ROOT);
                boolean not = lower.startsWith("-repo:");
                if (not || lower.startsWith("repo:")) {
                    String names = term.substring(term.indexOf(':') + 1);
                    List<String> repositories = List.of(names.split(",", -1));
                    if (repositories.contains("")) return null;
                    filters.add(new Filter(repositories, not, null, ""));
                } else if (lower.startsWith("updated:")) {
                    String rest = term.substring("updated:".length());
                    String compare = rest.replaceFirst("^(>=|<=|>|<)?.*$", "$1");
                    try {
                        filters.add(
                                new Filter(
                                        List.of(),
                                        false,
                                        LocalDate.parse(rest.substring(compare.length())),
                                        compare));
                    } catch (DateTimeParseException unreadable) {
                        return null;
                    }
                } else {
                    return null;
                }
            }
            return filters;
        }

        boolean selects(BoardView view, Board.Item item) {
            if (!repositories.isEmpty()) {
                Board.Issue issue = view.issue(item.contentId);
                boolean of = false;
                if (issue != null)
                    for (String repository : repositories)
                        of |= issue.repo.fullName().equalsIgnoreCase(repository);
                return of != not;
            }
            if (day == null) return true;
            // GitHub's filter goes by the item's own time, which a comment on its issue leaves.
            LocalDate changed = LocalDate.ofInstant(item.updatedAt, ZoneOffset.UTC);
            return switch (compare) {
                case ">=" -> !changed.isBefore(day);
                case ">" -> changed.isAfter(day);
                case "<=" -> !changed.isAfter(day);
                case "<" -> changed.isBefore(day);
                default -> changed.isEqual(day);
            };
        }
    }

    /** What one request asks and what its answer holds so far. */
    private static final class Answer {
        final BoardView view;
        final JsonNode variables;
        private final GraphQlDocument.@Nullable Parsed parsed;
        // The document's text, where an error names the place of the field it refuses.
        private final String document;
        final ObjectNode data = JSON.objectNode();
        final ArrayNode errors = JSON.arrayNode();

        /** A read of the request's document, which refuses a document GraphQL cannot read. */
        Answer(BoardView view, Request request) {
            this.view = view;
            String text = request.document();
            this.document = text == null ? "" : text;
            this.parsed = GraphQlDocument.read(document);
            this.variables = parsed.variables(request.variables());
        }

        /** What a write's payload renders, with the write's variables. */
        Answer(BoardView view, JsonNode variables) {
            this.view = view;
            this.variables = variables;
            this.parsed = null;
            this.document = "";
        }

        GraphQlDocument.Parsed parsed() {
            if (parsed == null)
                throw new IllegalStateException("A write's payload has no document");
            return parsed;
        }

        @Nullable String optional(String name) {
            JsonNode value = variables.path(name);
            return value.isTextual() ? value.asText() : null;
        }

        /**
         * Whether the document selects a field of this name anywhere, under conditions that hold
         * with the variables sent.
         */
        boolean selects(String name) {
            GraphQlDocument.Parsed read = parsed();
            if (selects(read.selection(), name)) return true;
            for (List<GraphQlDocument.Field> fragment : read.fragments().values())
                if (selects(fragment, name)) return true;
            return false;
        }

        private boolean selects(List<GraphQlDocument.Field> fields, String name) {
            for (GraphQlDocument.Field field : fields) {
                if (!field.included(variables)) continue;
                if (field.name().equals(name) || selects(field.selection(), name)) return true;
            }
            return false;
        }

        int number(String name, int fallback) {
            JsonNode value = variables.path(name);
            return value.canConvertToInt() ? value.asInt() : fallback;
        }

        private static final java.util.regex.Pattern INLINE_FRAGMENT =
                java.util.regex.Pattern.compile("\\.\\.\\.\\s*on\\s+[A-Za-z0-9_]+\\s*$");

        void notFound(String message, Object... path) {
            ObjectNode error = errors.addObject();
            error.put("type", "NOT_FOUND");
            ArrayNode steps = error.putArray("path");
            for (Object step : path) {
                if (step instanceof Integer index) steps.add(index);
                else steps.add(step.toString());
            }
            int at = place(path);
            ObjectNode location = error.putArray("locations").addObject();
            location.put(
                    "line",
                    1 + (int) document.substring(0, at).chars().filter(c -> c == '\n').count());
            location.put("column", at - document.lastIndexOf('\n', at - 1));
            error.put("message", message);
        }

        /**
         * Where GitHub places a refusal: the offset in the document of the field the path ends in,
         * found by its alias or name, or 0 when the document does not name it so.
         */
        /**
         * Where the field the path names starts: each named step is looked for among the fields
         * directly in the selection of the step before, as GitHub places an error; the start of the
         * document when a step is not found.
         */
        private int place(Object... path) {
            int from = document.indexOf('{');
            if (from < 0) return 0;
            int found = 0;
            for (Object step : path) {
                if (!(step instanceof String name)) continue;
                int at = field(name, from + 1);
                if (at < 0) return found;
                found = at;
                int open = selection(at);
                if (open < 0) return found;
                from = open;
            }
            return found;
        }

        /** Where the selection of the field starting at this place opens, or -1 for a leaf. */
        private int selection(int field) {
            int parens = 0;
            boolean quoted = false;
            for (int index = field; index < document.length(); index++) {
                char c = document.charAt(index);
                if (quoted) {
                    if (c == '\\') index++;
                    else if (c == '"') quoted = false;
                } else if (c == '"') quoted = true;
                else if (c == '(') parens++;
                else if (c == ')') parens--;
                else if (parens == 0 && c == '{') return index;
                else if (parens == 0 && c == '}') return -1;
            }
            return -1;
        }

        /**
         * Where the field or alias of this name starts directly in the selection that opens just
         * before {@code from}, inline fragments seen through, or -1.
         */
        private int field(String name, int from) {
            java.util.Deque<Boolean> fragments = new java.util.ArrayDeque<>();
            int parens = 0;
            boolean quoted = false;
            for (int index = from; index < document.length(); index++) {
                char c = document.charAt(index);
                if (quoted) {
                    if (c == '\\') index++;
                    else if (c == '"') quoted = false;
                    continue;
                }
                if (c == '"') quoted = true;
                else if (c == '(') parens++;
                else if (c == ')') parens--;
                else if (parens > 0) continue;
                else if (c == '{')
                    fragments.push(INLINE_FRAGMENT.matcher(document.substring(from, index)).find());
                else if (c == '}') {
                    if (fragments.isEmpty()) return -1;
                    fragments.pop();
                } else if (!fragments.contains(false)
                        && document.startsWith(name, index)
                        && (index == 0 || !namePart(document.charAt(index - 1)))) {
                    int after = index + name.length();
                    if (after < document.length() && namePart(document.charAt(after))) continue;
                    while (after < document.length()
                            && Character.isWhitespace(document.charAt(after))) after++;
                    if (after < document.length() && ":({".indexOf(document.charAt(after)) >= 0)
                        return index;
                }
            }
            return -1;
        }

        private static boolean namePart(char c) {
            return Character.isLetterOrDigit(c) || c == '_' || c == '$';
        }

        void error(String message) {
            errors.addObject().put("message", message);
        }
    }

    /**
     * GitHub's refusal of a selection that answers two different fields, or one field with
     * different arguments, under one name, or null when there is none. GitHub's words for it are
     * not recorded; these follow GraphQL's rule of fields that cannot be merged.
     */
    static @Nullable String conflict(List<GraphQlDocument.Field> selection) {
        java.util.Map<String, GraphQlDocument.Field> named = new java.util.HashMap<>();
        for (GraphQlDocument.Field field : selection) {
            String inner = conflict(field.selection());
            if (inner != null) return inner;
            if (field.name().equals("...")) continue;
            GraphQlDocument.Field before = named.putIfAbsent(field.alias(), field);
            if (before == null) continue;
            if (!before.name().equals(field.name()))
                return "Field '"
                        + field.alias()
                        + "' has a field conflict: "
                        + before.name()
                        + " or "
                        + field.name()
                        + "?";
            if (!before.arguments().equals(field.arguments()))
                return "Field '" + field.alias() + "' has an argument conflict";
        }
        return null;
    }

    @FunctionalInterface
    private interface Operation {
        void answer(Answer answer);
    }

    /** Answers the GraphQL requests of one operation name. */
    private final class GraphQlRoute implements Route {
        private final String operation;
        private final Operation answer;

        GraphQlRoute(String operation, Operation answer) {
            this.operation = operation;
            this.answer = answer;
        }

        @Override
        public @Nullable String kind(Request request) {
            return request.graphQl() && operation.equals(request.operation())
                    ? "GraphQL " + operation
                    : null;
        }

        @Override
        public Reply answer(Request request, Board board) {
            Answer read;
            try {
                read = new Answer(new BoardView(board), request);
                String conflict = conflict(read.parsed().selection());
                if (conflict != null) throw new GraphQlDocument.Unreadable(conflict);
                answer.answer(read);
            } catch (GraphQlDocument.Unreadable unreadable) {
                // A document refused whole answers its error alone, with no data, and costs a
                // point as any query does.
                board.budget().spend(true, 1);
                ObjectNode envelope = JSON.objectNode();
                envelope.putArray("errors").addObject().put("message", unreadable.getMessage());
                return Reply.json(200, envelope);
            }
            return finish(read, board);
        }

        @Override
        public boolean spendsItself() {
            return true;
        }
    }
}
