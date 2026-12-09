package org.fuin.porelo.forge.github.fake;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.fuin.porelo.forge.github.fake.BoardWrites.Refused;
import org.jspecify.annotations.Nullable;

/**
 * Every GraphQL mutation the client sends: one document of parts, each a field aliased or not,
 * taking its input from a variable. The parts are applied in order, each on its own: a refused one
 * answers null with an error naming its alias, and the parts after it are still applied, as GitHub
 * does. Each saved part answers what its selection asks of the field's payload.
 */
final class WriteGraphQl implements Route {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern VARIABLE = Pattern.compile("\\$([A-Za-z_][A-Za-z0-9_]*)");

    static final Set<String> FIELDS =
            Set.of(
                    "updateProjectV2ItemFieldValue",
                    "clearProjectV2ItemFieldValue",
                    "updateIssue",
                    "addBlockedBy",
                    "removeBlockedBy",
                    "addSubIssue",
                    "removeSubIssue",
                    "replaceActorsForAssignable",
                    "updateIssueIssueType",
                    "reprioritizeSubIssue",
                    "updateProjectV2ItemPosition",
                    "closeIssue",
                    "reopenIssue",
                    "addProjectV2ItemById",
                    "deleteProjectV2Item",
                    "addComment",
                    "createIssue",
                    "updateProjectV2Field");

    @Override
    public @Nullable String kind(Request request) {
        String document = request.document();
        if (document == null || !document.stripLeading().startsWith("mutation")) return null;
        List<Part> parts = parse(document);
        if (parts == null || parts.isEmpty()) return null;
        // A mutation of a field the fake does not know is a gap, answered 501 naming it.
        for (Part part : parts) if (!FIELDS.contains(part.field())) return null;
        return "GraphQL mutation" + (request.operation() == null ? "" : " " + request.operation());
    }

    @Override
    public Reply answer(Request request, Board board) {
        List<Part> parts =
                Objects.requireNonNull(parse(Objects.requireNonNull(request.document())));
        JsonNode variables =
                request.variables() == null ? JSON.createObjectNode() : request.variables();
        ObjectNode envelope = JSON.createObjectNode();
        ObjectNode data = envelope.putObject("data");
        ArrayNode errors = JSON.createArrayNode();
        for (Part part : parts) {
            JsonNode input = variables.get(part.variable());
            // A part whose input did not come is one GitHub had not reached when it cut a request.
            if (input == null || !input.isObject()) continue;
            try {
                data.set(part.alias(), select(apply(part.field(), input, board), part.selection()));
            } catch (Refused refused) {
                data.putNull(part.alias());
                ObjectNode error = errors.addObject();
                error.put("type", refused.type());
                error.putArray("path").add(part.alias());
                ObjectNode location = error.putArray("locations").addObject();
                location.put("line", 1);
                location.put("column", part.column());
                error.put("message", refused.getMessage());
            }
        }
        if (!errors.isEmpty()) envelope.set("errors", errors);
        return Reply.json(200, envelope);
    }

    // Applying

    private static ObjectNode apply(String field, JsonNode input, Board board) {
        ObjectNode payload = JSON.createObjectNode();
        switch (field) {
            case "updateProjectV2ItemFieldValue" -> {
                BoardWrites.project(board, text(input, "projectId"));
                JsonNode value = input.path("value");
                Board.Item item =
                        BoardWrites.setValue(
                                board,
                                text(input, "itemId"),
                                text(input, "fieldId"),
                                optional(value, "singleSelectOptionId"),
                                optional(value, "text"),
                                value.path("number").isNumber()
                                        ? value.path("number").asDouble()
                                        : null);
                payload.putObject("projectV2Item").put("id", item.id);
                payload.putNull("clientMutationId");
            }
            case "clearProjectV2ItemFieldValue" -> {
                BoardWrites.project(board, text(input, "projectId"));
                Board.Item item =
                        BoardWrites.clearValue(
                                board, text(input, "itemId"), text(input, "fieldId"));
                payload.putObject("projectV2Item").put("id", item.id);
                payload.putNull("clientMutationId");
            }
            case "updateIssue" -> {
                Board.Issue issue = BoardWrites.issue(board, text(input, "id"));
                BoardWrites.updateIssue(
                        board,
                        issue,
                        optional(input, "title"),
                        optional(input, "body"),
                        input.has("labelIds") ? texts(input.path("labelIds")) : null);
                payload.set("issue", issue(issue));
            }
            case "addBlockedBy", "removeBlockedBy" -> {
                Board.Issue issue = BoardWrites.issue(board, text(input, "issueId"));
                Board.Issue blocker = BoardWrites.issue(board, text(input, "blockingIssueId"));
                if (field.equals("addBlockedBy")) BoardWrites.addBlocker(issue, blocker);
                else BoardWrites.removeBlocker(issue, blocker);
                payload.set("issue", issue(issue));
                payload.set("blockingIssue", issue(blocker));
            }
            case "addSubIssue", "removeSubIssue" -> {
                Board.Issue parent = BoardWrites.issue(board, text(input, "issueId"));
                Board.Issue sub = BoardWrites.issue(board, text(input, "subIssueId"));
                if (field.equals("addSubIssue"))
                    BoardWrites.addSub(
                            board, parent, sub, input.path("replaceParent").asBoolean(false));
                else BoardWrites.removeSub(parent, sub);
                payload.set("issue", issue(parent));
                payload.set("subIssue", issue(sub));
            }
            case "replaceActorsForAssignable" -> {
                Board.Issue issue = BoardWrites.issue(board, text(input, "assignableId"));
                BoardWrites.assign(board, issue, texts(input.path("actorLogins")));
                payload.set("assignable", issue(issue));
            }
            case "updateIssueIssueType" -> {
                Board.Issue issue = BoardWrites.issue(board, text(input, "issueId"));
                BoardWrites.type(board, issue, optional(input, "issueTypeId"));
                payload.set("issue", issue(issue));
            }
            case "reprioritizeSubIssue" -> {
                Board.Issue parent = BoardWrites.issue(board, text(input, "issueId"));
                String subId = text(input, "subIssueId");
                BoardWrites.reorderSub(
                        parent, subId, optional(input, "afterId"), optional(input, "beforeId"));
                payload.set("issue", issue(parent));
                payload.set("subIssue", issue(BoardWrites.issue(board, subId)));
            }
            case "updateProjectV2ItemPosition" -> {
                BoardWrites.project(board, text(input, "projectId"));
                BoardWrites.position(board, text(input, "itemId"), optional(input, "afterId"));
                payload.putNull("clientMutationId");
            }
            case "closeIssue" -> {
                Board.Issue issue = BoardWrites.issue(board, text(input, "issueId"));
                String reason = optional(input, "stateReason");
                BoardWrites.close(board, issue, reason == null ? "COMPLETED" : reason);
                payload.set("issue", issue(issue));
            }
            case "reopenIssue" -> {
                Board.Issue issue = BoardWrites.issue(board, text(input, "issueId"));
                BoardWrites.reopen(board, issue);
                payload.set("issue", issue(issue));
            }
            case "addProjectV2ItemById" -> {
                BoardWrites.project(board, text(input, "projectId"));
                Board.Item item = BoardWrites.addItem(board, text(input, "contentId"));
                payload.putObject("item").put("id", item.id);
            }
            case "deleteProjectV2Item" -> {
                BoardWrites.project(board, text(input, "projectId"));
                String itemId = text(input, "itemId");
                BoardWrites.deleteItem(board, itemId);
                payload.put("deletedItemId", itemId);
            }
            case "addComment" -> {
                Board.Issue issue = BoardWrites.issue(board, text(input, "subjectId"));
                Board.Comment comment = BoardWrites.comment(board, issue, text(input, "body"));
                ObjectNode node = payload.putObject("commentEdge").putObject("node");
                node.put("id", comment.id());
                node.put("body", comment.body());
                payload.putObject("subject").put("id", issue.id);
            }
            case "createIssue" -> {
                Board.Repo repo = BoardWrites.repoById(board, text(input, "repositoryId"));
                String parentId = optional(input, "parentIssueId");
                Board.Issue parent = parentId == null ? null : BoardWrites.issue(board, parentId);
                Board.Issue issue =
                        BoardWrites.createIssue(
                                board,
                                repo,
                                text(input, "title"),
                                optional(input, "body"),
                                texts(input.path("labelIds")),
                                parent);
                payload.set("issue", issue(issue));
            }
            case "updateProjectV2Field" -> {
                List<Board.Option> options = new ArrayList<>();
                for (JsonNode option : input.path("singleSelectOptions"))
                    options.add(
                            new Board.Option(
                                    "",
                                    text(option, "name"),
                                    text(option, "color"),
                                    option.path("description").asText("")));
                Board.Field changed =
                        BoardWrites.setOptions(board, text(input, "fieldId"), options);
                ObjectNode node = payload.putObject("projectV2Field");
                node.put("__typename", "ProjectV2SingleSelectField");
                node.put("id", changed.id);
                node.put("name", changed.name);
                ArrayNode list = node.putArray("options");
                for (Board.Option option : changed.options) {
                    ObjectNode one = list.addObject();
                    one.put("id", option.id());
                    one.put("name", option.name());
                    one.put("color", option.color());
                    one.put("description", option.description());
                }
            }
            default -> throw new IllegalStateException("No mutation " + field);
        }
        return payload;
    }

    /** What a payload may answer of an issue. */
    private static ObjectNode issue(Board.Issue issue) {
        ObjectNode node = JSON.createObjectNode();
        node.put("__typename", "Issue");
        node.put("id", issue.id);
        node.put("databaseId", issue.databaseId);
        node.put("number", issue.number);
        node.put("title", issue.title);
        node.put("body", issue.body);
        node.put("state", issue.open ? "OPEN" : "CLOSED");
        node.put("stateReason", issue.stateReason);
        node.put("updatedAt", issue.updatedAt.toString());
        node.put("url", "https://github.com/" + issue.repo.fullName() + "/issues/" + issue.number);
        return node;
    }

    private static String text(JsonNode node, String name) {
        JsonNode value = node.path(name);
        if (!value.isTextual()) throw new IllegalArgumentException("Expected the input's " + name);
        return value.asText();
    }

    private static @Nullable String optional(JsonNode node, String name) {
        JsonNode value = node.path(name);
        return value.isTextual() ? value.asText() : null;
    }

    private static List<String> texts(JsonNode array) {
        List<String> texts = new ArrayList<>();
        for (JsonNode value : array) texts.add(value.asText());
        return texts;
    }

    // The document

    /** A selected field with the fields selected of it; inline fragments are merged in. */
    record Selected(String name, List<Selected> children) {}

    /**
     * One part of a mutation: its alias, or its field's name when it has none, the field, the
     * variable its input comes from, its selection and its column in the document.
     */
    record Part(
            String alias, String field, String variable, List<Selected> selection, int column) {}

    /** The answer a selection asks of a payload; a field the payload lacks answers null. */
    static ObjectNode select(JsonNode payload, List<Selected> selection) {
        ObjectNode out = JSON.createObjectNode();
        for (Selected selected : selection) {
            JsonNode value = payload.get(selected.name());
            if (value == null || value.isNull()) out.putNull(selected.name());
            else if (selected.children().isEmpty()) out.set(selected.name(), value);
            else if (value.isArray()) {
                ArrayNode list = out.putArray(selected.name());
                for (JsonNode element : value) list.add(select(element, selected.children()));
            } else out.set(selected.name(), select(value, selected.children()));
        }
        return out;
    }

    /** The parts of a mutation document, or null when it cannot be read. */
    static @Nullable List<Part> parse(String document) {
        try {
            return new Parser(document).document();
        } catch (IllegalArgumentException | IndexOutOfBoundsException unreadable) {
            return null;
        }
    }

    /** Reads the little of GraphQL the client's mutations hold. */
    private static final class Parser {
        private final String text;
        private int at;

        Parser(String text) {
            this.text = text;
        }

        List<Part> document() {
            space();
            if (!name().equals("mutation")) throw new IllegalArgumentException("mutation");
            space();
            if (Character.isLetter(peek()) || peek() == '_') name();
            space();
            if (peek() == '(') balanced('(', ')');
            space();
            expect('{');
            List<Part> parts = new ArrayList<>();
            while (true) {
                space();
                if (peek() == '}') {
                    at++;
                    break;
                }
                int column = at + 1;
                String alias = name();
                String field = alias;
                space();
                if (peek() == ':') {
                    at++;
                    space();
                    field = name();
                    space();
                }
                String arguments = balanced('(', ')');
                Matcher variable = VARIABLE.matcher(arguments);
                if (!variable.find()) throw new IllegalArgumentException("input");
                space();
                List<Selected> selection = peek() == '{' ? selection() : List.of();
                parts.add(new Part(alias, field, variable.group(1), selection, column));
            }
            return parts;
        }

        private List<Selected> selection() {
            expect('{');
            List<Selected> selected = new ArrayList<>();
            while (true) {
                space();
                if (peek() == '}') {
                    at++;
                    return selected;
                }
                if (text.startsWith("...", at)) {
                    at += 3;
                    space();
                    if (!name().equals("on")) throw new IllegalArgumentException("on");
                    space();
                    name();
                    space();
                    selected.addAll(selection());
                    continue;
                }
                String name = name();
                space();
                if (peek() == ':') {
                    at++;
                    space();
                    name = name();
                    space();
                }
                if (peek() == '(') balanced('(', ')');
                space();
                selected.add(new Selected(name, peek() == '{' ? selection() : List.of()));
            }
        }

        private String balanced(char open, char close) {
            expect(open);
            int start = at;
            int depth = 1;
            while (depth > 0) {
                char c = text.charAt(at++);
                if (c == open) depth++;
                else if (c == close) depth--;
            }
            return text.substring(start, at - 1);
        }

        private String name() {
            int start = at;
            while (at < text.length()
                    && (Character.isLetterOrDigit(text.charAt(at)) || text.charAt(at) == '_')) at++;
            if (start == at) throw new IllegalArgumentException("name at " + at);
            return text.substring(start, at);
        }

        private void space() {
            while (at < text.length()
                    && (Character.isWhitespace(text.charAt(at)) || text.charAt(at) == ',')) at++;
        }

        private char peek() {
            return text.charAt(at);
        }

        private void expect(char c) {
            if (peek() != c) throw new IllegalArgumentException("expected " + c + " at " + at);
            at++;
        }
    }
}
