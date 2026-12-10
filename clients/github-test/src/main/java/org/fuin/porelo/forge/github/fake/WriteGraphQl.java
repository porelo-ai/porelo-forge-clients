package org.fuin.porelo.forge.github.fake;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.ToIntFunction;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.fuin.porelo.forge.github.fake.BoardWrites.Refused;
import org.jspecify.annotations.Nullable;

/**
 * Every GraphQL mutation the client sends: one document of parts, each a field aliased or not,
 * taking its input from a variable. The whole request is checked first, as GitHub checks it before
 * it applies any part: a variable missing or malformed, a selection the fake does not model or one
 * nested too deep refuses the request with errors and no data, the shape {@code
 * changeItemsNotValid} records. The parts are then applied in order, each on its own: a refused one
 * answers its error naming its alias, and the parts after it are still applied, as GitHub does.
 * Each saved part answers what its selection asks of the field's payload.
 */
final class WriteGraphQl implements Route {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern VARIABLE = Pattern.compile("\\$([A-Za-z_][A-Za-z0-9_]*)");
    private static final Pattern DEFINITION =
            Pattern.compile("\\$([A-Za-z_][A-Za-z0-9_]*)\\s*:\\s*([A-Za-z_][A-Za-z0-9_\\[\\]!]*)");

    /** The deepest selection read; a deeper one is refused rather than followed. */
    static final int MOST_DEPTH = 25;

    /** What a payload answers of an issue, as {@link GraphQlReads} reads one. */
    private static final ObjectNode ISSUE_READ = issueRead();

    /** What a payload answers of an item, as the page of items reads one, with its project. */
    private static final ObjectNode ITEM = item();

    /** What a payload answers of an issue: as a read has it, with its items on the board. */
    private static final ObjectNode ISSUE =
            ISSUE_READ.deepCopy().set("projectItems", connection(ITEM, false));

    private static ObjectNode issueRead() {
        ObjectNode issue =
                leaves(
                        "__typename",
                        "id",
                        "databaseId",
                        "number",
                        "title",
                        "body",
                        "state",
                        "stateReason",
                        "updatedAt",
                        "closedAt",
                        "authorAssociation",
                        "url");
        ObjectNode ref = leaves("id", "databaseId", "number");
        ref.set("repository", leaves("nameWithOwner"));
        issue.set("author", leaves("login"));
        issue.set("assignees", connection(leaves("login"), true));
        issue.set("repository", leaves("nameWithOwner"));
        issue.set("issueType", leaves("name"));
        issue.set("labels", connection(leaves("name"), true));
        ObjectNode parent = leaves("id", "number");
        parent.set("repository", leaves("nameWithOwner"));
        issue.set("parent", parent);
        issue.set("subIssues", connection(ref, true));
        issue.set("blockedBy", connection(ref.deepCopy(), true));
        issue.set(
                "issueFieldValues",
                connection(leaves("__typename", "name").set("field", leaves("name")), true));
        return issue;
    }

    private static ObjectNode item() {
        ObjectNode item = leaves("id", "isArchived", "updatedAt");
        item.set("content", ISSUE_READ);
        // One node holds every kind's fields, since the fragments of a union read as one.
        ObjectNode value = leaves("__typename", "optionId", "name", "text", "number", "updatedAt");
        value.set("field", leaves("id"));
        item.set("fieldValues", connection(value, true));
        item.set("project", leaves("id", "updatedAt"));
        return item;
    }

    /** A list GitHub pages: its nodes, its page and, where asked, its count. */
    private static ObjectNode connection(ObjectNode node, boolean total) {
        ObjectNode connection = total ? leaves("totalCount") : JSON.createObjectNode();
        connection.set("nodes", JSON.createArrayNode().add(node));
        connection.set("pageInfo", leaves("hasNextPage", "endCursor"));
        return connection;
    }

    /**
     * Each mutation's payload as the fake models it: a selection asking for more is a gap, refused
     * naming the field, never answered null.
     */
    static final Map<String, ObjectNode> PAYLOADS =
            Map.ofEntries(
                    Map.entry("updateProjectV2ItemFieldValue", payload("projectV2Item", ITEM)),
                    Map.entry("clearProjectV2ItemFieldValue", payload("projectV2Item", ITEM)),
                    Map.entry("updateIssue", payload("issue", ISSUE)),
                    Map.entry("addBlockedBy", payload("issue", ISSUE, "blockingIssue", ISSUE)),
                    Map.entry("removeBlockedBy", payload("issue", ISSUE, "blockingIssue", ISSUE)),
                    Map.entry("addSubIssue", payload("issue", ISSUE, "subIssue", ISSUE)),
                    Map.entry("removeSubIssue", payload("issue", ISSUE, "subIssue", ISSUE)),
                    Map.entry("replaceActorsForAssignable", payload("assignable", ISSUE)),
                    Map.entry("updateIssueIssueType", payload("issue", ISSUE)),
                    Map.entry("reprioritizeSubIssue", payload("issue", ISSUE, "subIssue", ISSUE)),
                    Map.entry("updateProjectV2ItemPosition", payload()),
                    Map.entry("closeIssue", payload("issue", ISSUE)),
                    Map.entry("reopenIssue", payload("issue", ISSUE)),
                    Map.entry("addProjectV2ItemById", payload("item", ITEM)),
                    Map.entry("deleteProjectV2Item", payload("deletedItemId", NullNode.instance)),
                    Map.entry(
                            "addComment",
                            payload(
                                    "commentEdge",
                                    object("node", leaves("id", "body")),
                                    "subject",
                                    leaves("id"))),
                    Map.entry("createIssue", payload("issue", ISSUE)),
                    Map.entry(
                            "updateProjectV2Field",
                            payload(
                                    "projectV2Field",
                                    leaves("__typename", "id", "name")
                                            .set(
                                                    "options",
                                                    JSON.createArrayNode()
                                                            .add(
                                                                    leaves(
                                                                            "id",
                                                                            "name",
                                                                            "color",
                                                                            "description"))))));

    @Override
    public @Nullable String kind(Request request) {
        String document = request.document();
        if (document == null || !document.stripLeading().startsWith("mutation")) return null;
        Document parsed = parse(document);
        if (parsed == null) return null;
        String kind =
                "GraphQL mutation" + (request.operation() == null ? "" : " " + request.operation());
        if (parsed.refusal() != null) return kind;
        if (parsed.parts().isEmpty()) return null;
        // A mutation of a field the fake does not know is a gap, answered 501 naming it.
        for (Part part : parsed.parts()) if (!PAYLOADS.containsKey(part.field())) return null;
        return kind;
    }

    @Override
    public Reply answer(Request request, Board board) {
        return run(request, board, List::size).reply();
    }

    /**
     * What a mutation ran: its answer, and the fields of the parts GitHub worked on, in order, none
     * when it refused the request whole.
     */
    record Ran(Reply reply, List<String> parts) {}

    /**
     * Answers a mutation, applying only as many of its parts as {@code fit} gives for their fields:
     * when that is fewer than all, GitHub reached its cut while it worked, so those parts stand and
     * the answer is its 502. A request refused whole is refused before any cut, as GitHub checks it
     * first.
     */
    Ran run(Request request, Board board, ToIntFunction<List<String>> fit) {
        Document document =
                Objects.requireNonNull(parse(Objects.requireNonNull(request.document())));
        ArrayNode errors = JSON.createArrayNode();
        String refusal = document.refusal();
        if (refusal != null) {
            errors.addObject().put("message", refusal);
            return new Ran(refused(errors), List.of());
        }
        JsonNode sent = request.variables();
        JsonNode variables = sent == null ? JSON.createObjectNode() : sent;
        List<Write> writes = new ArrayList<>();
        for (Part part : document.parts()) {
            String unmodelled =
                    unmodelled(part.selection(), PAYLOADS.get(part.field()), part.field());
            if (unmodelled != null)
                errors.addObject()
                        .put(
                                "message",
                                "The fake GitHub does not model the field '"
                                        + unmodelled
                                        + "' a selection asks for");
            Definition definition = document.variables().get(part.variable());
            if (definition == null) {
                errors.addObject()
                        .put(
                                "message",
                                "Variable $"
                                        + part.variable()
                                        + " is used by "
                                        + part.alias()
                                        + " but not declared");
                continue;
            }
            JsonNode input = variables.get(part.variable());
            try {
                if (input == null || input.isNull())
                    throw new Invalid("(Expected value to not be null)");
                if (!input.isObject()) throw new Invalid("(Expected an input object)");
                writes.add(prepare(part.field(), input, variables));
            } catch (Invalid invalid) {
                // The words for a variable GitHub cannot take are not recorded.
                ObjectNode error = errors.addObject();
                error.put(
                        "message",
                        "Variable $"
                                + part.variable()
                                + " of type "
                                + definition.type()
                                + " was provided invalid value "
                                + invalid.getMessage());
                ObjectNode location = error.putArray("locations").addObject();
                location.put("line", 1);
                location.put("column", definition.column());
            }
        }
        if (!errors.isEmpty()) return new Ran(refused(errors), List.of());
        List<String> fields = document.parts().stream().map(Part::field).toList();
        int fitting = fit.applyAsInt(fields);
        if (fitting < writes.size()) {
            for (Write write : writes.subList(0, Math.max(0, fitting))) {
                try {
                    write.apply(board);
                } catch (Refused refused) {
                    // A 502 answers no part, so a part refused before the cut leaves no trace.
                }
            }
            return new Ran(FakeGitHub.badGateway(), fields);
        }
        ObjectNode envelope = JSON.createObjectNode();
        ObjectNode data = envelope.putObject("data");
        for (int index = 0; index < writes.size(); index++) {
            Part part = document.parts().get(index);
            try {
                data.set(part.alias(), select(writes.get(index).apply(board), part.selection()));
            } catch (Refused refused) {
                // As recorded in changeItemsBlankTitle, a part GitHub found unprocessable answers
                // its payload with each field asked null; any other refusal answers null.
                if (refused.type().equals("UNPROCESSABLE"))
                    data.set(part.alias(), nulls(part.selection()));
                else data.putNull(part.alias());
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
        return new Ran(Reply.json(200, envelope), fields);
    }

    private static Reply refused(ArrayNode errors) {
        ObjectNode envelope = JSON.createObjectNode();
        envelope.set("errors", errors);
        return Reply.json(200, envelope);
    }

    /**
     * The first part of a mutation alone, declaring the one variable it takes, as GitHub had
     * applied it when it cut the request; null when the document holds no part.
     */
    static @Nullable String firstPart(String document) {
        Document parsed = parse(document);
        if (parsed == null || parsed.refusal() != null || parsed.parts().isEmpty()) return null;
        Part first = parsed.parts().getFirst();
        Definition definition = parsed.variables().get(first.variable());
        String declared =
                definition == null ? "" : "($" + first.variable() + ": " + definition.type() + ")";
        return "mutation"
                + declared
                + " { "
                + document.substring(first.start(), first.end())
                + " }";
    }

    // Applying

    /** A part's write, its input read whole, waiting for the board. */
    @FunctionalInterface
    private interface Write {
        ObjectNode apply(Board board);
    }

    /** An input GitHub would not take, in words that follow the variable's name and type. */
    private static final class Invalid extends RuntimeException {
        Invalid(String message) {
            super(message, null, false, false);
        }
    }

    /**
     * Reads a part's input whole, so a malformed one is found before any part is applied; the
     * request's variables size the lists of what the part's payload reads back.
     */
    private static Write prepare(String field, JsonNode input, JsonNode variables) {
        return switch (field) {
            case "updateProjectV2ItemFieldValue" -> {
                String projectId = text(input, "projectId");
                String itemId = text(input, "itemId");
                String fieldId = text(input, "fieldId");
                JsonNode value = input.path("value");
                if (!value.isObject()) throw new Invalid("for value (Expected an input object)");
                String optionId = optional(value, "singleSelectOptionId");
                String text = optional(value, "text");
                Double number =
                        value.path("number").isNumber() ? value.path("number").asDouble() : null;
                yield board -> {
                    BoardWrites.project(board, projectId);
                    Board.Item item =
                            BoardWrites.setValue(board, itemId, fieldId, optionId, text, number);
                    ObjectNode payload = JSON.createObjectNode();
                    payload.set("projectV2Item", GraphQlReads.writtenItem(board, item, variables));
                    payload.putNull("clientMutationId");
                    return payload;
                };
            }
            case "clearProjectV2ItemFieldValue" -> {
                String projectId = text(input, "projectId");
                String itemId = text(input, "itemId");
                String fieldId = text(input, "fieldId");
                yield board -> {
                    BoardWrites.project(board, projectId);
                    Board.Item item = BoardWrites.clearValue(board, itemId, fieldId);
                    ObjectNode payload = JSON.createObjectNode();
                    payload.set("projectV2Item", GraphQlReads.writtenItem(board, item, variables));
                    payload.putNull("clientMutationId");
                    return payload;
                };
            }
            case "updateIssue" -> {
                String id = text(input, "id");
                String title = optional(input, "title");
                String body = optional(input, "body");
                List<String> labelIds = optionalTexts(input, "labelIds");
                yield board -> {
                    Board.Issue issue = BoardWrites.issue(board, id);
                    BoardWrites.updateIssue(board, issue, title, body, labelIds);
                    return issuePayload(board, "issue", issue, variables);
                };
            }
            case "addBlockedBy", "removeBlockedBy" -> {
                String issueId = text(input, "issueId");
                String blockerId = text(input, "blockingIssueId");
                boolean add = field.equals("addBlockedBy");
                yield board -> {
                    Board.Issue issue = BoardWrites.issue(board, issueId);
                    Board.Issue blocker = BoardWrites.issue(board, blockerId);
                    if (add) BoardWrites.addBlocker(issue, blocker);
                    else BoardWrites.removeBlocker(issue, blocker);
                    ObjectNode payload = issuePayload(board, "issue", issue, variables);
                    payload.set("blockingIssue", issue(board, blocker, variables));
                    return payload;
                };
            }
            case "addSubIssue", "removeSubIssue" -> {
                String parentId = text(input, "issueId");
                String subId = text(input, "subIssueId");
                boolean replaceParent = input.path("replaceParent").asBoolean(false);
                boolean add = field.equals("addSubIssue");
                yield board -> {
                    Board.Issue parent = BoardWrites.issue(board, parentId);
                    Board.Issue sub = BoardWrites.issue(board, subId);
                    if (add) BoardWrites.addSub(board, parent, sub, replaceParent);
                    else BoardWrites.removeSub(parent, sub);
                    ObjectNode payload = issuePayload(board, "issue", parent, variables);
                    payload.set("subIssue", issue(board, sub, variables));
                    return payload;
                };
            }
            case "replaceActorsForAssignable" -> {
                String id = text(input, "assignableId");
                List<String> logins = texts(input, "actorLogins");
                yield board -> {
                    Board.Issue issue = BoardWrites.issue(board, id);
                    BoardWrites.assign(board, issue, logins);
                    return issuePayload(board, "assignable", issue, variables);
                };
            }
            case "updateIssueIssueType" -> {
                String id = text(input, "issueId");
                String typeId = optional(input, "issueTypeId");
                yield board -> {
                    Board.Issue issue = BoardWrites.issue(board, id);
                    BoardWrites.type(board, issue, typeId);
                    return issuePayload(board, "issue", issue, variables);
                };
            }
            case "reprioritizeSubIssue" -> {
                String parentId = text(input, "issueId");
                String subId = text(input, "subIssueId");
                String afterId = optional(input, "afterId");
                String beforeId = optional(input, "beforeId");
                yield board -> {
                    Board.Issue parent = BoardWrites.issue(board, parentId);
                    BoardWrites.reorderSub(parent, subId, afterId, beforeId);
                    ObjectNode payload = issuePayload(board, "issue", parent, variables);
                    payload.set(
                            "subIssue", issue(board, BoardWrites.issue(board, subId), variables));
                    return payload;
                };
            }
            case "updateProjectV2ItemPosition" -> {
                String projectId = text(input, "projectId");
                String itemId = text(input, "itemId");
                String afterId = optional(input, "afterId");
                yield board -> {
                    BoardWrites.project(board, projectId);
                    BoardWrites.position(board, itemId, afterId);
                    ObjectNode payload = JSON.createObjectNode();
                    payload.putNull("clientMutationId");
                    return payload;
                };
            }
            case "closeIssue" -> {
                String id = text(input, "issueId");
                String reason = optional(input, "stateReason");
                yield board -> {
                    Board.Issue issue = BoardWrites.issue(board, id);
                    BoardWrites.close(board, issue, reason == null ? "COMPLETED" : reason);
                    return issuePayload(board, "issue", issue, variables);
                };
            }
            case "reopenIssue" -> {
                String id = text(input, "issueId");
                yield board -> {
                    Board.Issue issue = BoardWrites.issue(board, id);
                    BoardWrites.reopen(board, issue);
                    return issuePayload(board, "issue", issue, variables);
                };
            }
            case "addProjectV2ItemById" -> {
                String projectId = text(input, "projectId");
                String contentId = text(input, "contentId");
                yield board -> {
                    BoardWrites.project(board, projectId);
                    Board.Item item = BoardWrites.addItem(board, contentId);
                    ObjectNode payload = JSON.createObjectNode();
                    payload.set("item", GraphQlReads.writtenItem(board, item, variables));
                    return payload;
                };
            }
            case "deleteProjectV2Item" -> {
                String projectId = text(input, "projectId");
                String itemId = text(input, "itemId");
                yield board -> {
                    BoardWrites.project(board, projectId);
                    BoardWrites.deleteItem(board, itemId);
                    ObjectNode payload = JSON.createObjectNode();
                    payload.put("deletedItemId", itemId);
                    return payload;
                };
            }
            case "addComment" -> {
                String subjectId = text(input, "subjectId");
                String body = text(input, "body");
                yield board -> {
                    Board.Issue issue = BoardWrites.issue(board, subjectId);
                    Board.Comment comment = BoardWrites.comment(board, issue, body);
                    ObjectNode payload = JSON.createObjectNode();
                    ObjectNode node = payload.putObject("commentEdge").putObject("node");
                    node.put("id", comment.id());
                    node.put("body", comment.body());
                    payload.putObject("subject").put("id", issue.id);
                    return payload;
                };
            }
            case "createIssue" -> {
                String repositoryId = text(input, "repositoryId");
                String title = text(input, "title");
                String body = optional(input, "body");
                List<String> labelIds = optionalTexts(input, "labelIds");
                String parentId = optional(input, "parentIssueId");
                yield board -> {
                    Board.Repo repo = BoardWrites.repoById(board, repositoryId);
                    Board.Issue parent =
                            parentId == null ? null : BoardWrites.issue(board, parentId);
                    Board.Issue issue =
                            BoardWrites.createIssue(
                                    board,
                                    repo,
                                    title,
                                    body,
                                    labelIds == null ? List.of() : labelIds,
                                    parent);
                    return issuePayload(board, "issue", issue, variables);
                };
            }
            case "updateProjectV2Field" -> {
                String fieldId = text(input, "fieldId");
                JsonNode sent = input.path("singleSelectOptions");
                if (!sent.isMissingNode() && !sent.isNull() && !sent.isArray())
                    throw new Invalid("for singleSelectOptions (Expected a list)");
                List<Board.Option> options = new ArrayList<>();
                for (JsonNode option : sent) {
                    String description = optional(option, "description");
                    options.add(
                            new Board.Option(
                                    "",
                                    text(option, "name"),
                                    text(option, "color"),
                                    description == null ? "" : description));
                }
                yield board -> {
                    Board.Field changed = BoardWrites.setOptions(board, fieldId, options);
                    ObjectNode payload = JSON.createObjectNode();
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
                    return payload;
                };
            }
            default -> throw new IllegalStateException("No mutation " + field);
        };
    }

    private static ObjectNode issuePayload(
            Board board, String name, Board.Issue issue, JsonNode variables) {
        ObjectNode payload = JSON.createObjectNode();
        payload.set(name, issue(board, issue, variables));
        return payload;
    }

    /** What a payload may answer of an issue: what a read answers, and its item on the board. */
    private static ObjectNode issue(Board board, Board.Issue issue, JsonNode variables) {
        return GraphQlReads.writtenIssue(board, issue, variables);
    }

    private static String text(JsonNode node, String name) {
        JsonNode value = node.path(name);
        if (value.isMissingNode() || value.isNull())
            throw new Invalid("for " + name + " (Expected value to not be null)");
        if (!value.isTextual()) throw new Invalid("for " + name + " (Expected a string)");
        return value.asText();
    }

    private static @Nullable String optional(JsonNode node, String name) {
        JsonNode value = node.path(name);
        if (value.isMissingNode() || value.isNull()) return null;
        if (!value.isTextual()) throw new Invalid("for " + name + " (Expected a string)");
        return value.asText();
    }

    private static @Nullable List<String> optionalTexts(JsonNode node, String name) {
        JsonNode array = node.path(name);
        if (array.isMissingNode() || array.isNull()) return null;
        if (!array.isArray()) throw new Invalid("for " + name + " (Expected a list)");
        List<String> texts = new ArrayList<>();
        for (JsonNode value : array) {
            if (!value.isTextual()) throw new Invalid("for " + name + " (Expected strings)");
            texts.add(value.asText());
        }
        return texts;
    }

    private static List<String> texts(JsonNode node, String name) {
        List<String> texts = optionalTexts(node, name);
        if (texts == null) throw new Invalid("for " + name + " (Expected value to not be null)");
        return texts;
    }

    // Payloads modelled

    private static ObjectNode leaves(String... names) {
        ObjectNode node = JSON.createObjectNode();
        for (String name : names) node.putNull(name);
        return node;
    }

    private static ObjectNode object(String name, JsonNode child) {
        ObjectNode node = JSON.createObjectNode();
        node.set(name, child);
        return node;
    }

    /** A payload of the fields given, each beside GitHub's {@code clientMutationId}. */
    private static ObjectNode payload(Object... fields) {
        ObjectNode node = leaves("clientMutationId");
        for (int index = 0; index < fields.length; index += 2)
            node.set((String) fields[index], (JsonNode) fields[index + 1]);
        return node;
    }

    /** The first field a selection asks that the model lacks, by its path, or null. */
    private static @Nullable String unmodelled(
            List<Selected> selection, @Nullable JsonNode model, String path) {
        if (model == null) return path;
        for (Selected selected : selection) {
            String at = path + "." + selected.name();
            JsonNode child = model.get(selected.name());
            if (child == null) return at;
            if (selected.children().isEmpty()) continue;
            if (child.isArray()) child = child.get(0);
            if (child == null || !child.isObject()) return at;
            String deeper = unmodelled(selected.children(), child, at);
            if (deeper != null) return deeper;
        }
        return null;
    }

    // The document

    /**
     * A selected field under its alias, or its name when it has none, with its selection, and the
     * type of the fragment it was asked in, if any.
     */
    record Selected(String alias, String name, List<Selected> children, @Nullable String on) {}

    /**
     * One part of a mutation: its alias, or its field's name when it has none, the field, the
     * variable its input comes from, its selection, its column in the document, and where its text
     * starts and ends.
     */
    record Part(
            String alias,
            String field,
            String variable,
            List<Selected> selection,
            int column,
            int start,
            int end) {}

    /** A variable the document declares: its type and its column. */
    record Definition(String type, int column) {}

    /**
     * A mutation document read: its variables and its parts, or why it is refused whole, such as a
     * selection nested too deep.
     */
    record Document(
            Map<String, Definition> variables, List<Part> parts, @Nullable String refusal) {}

    /** The answer a selection asks of a payload, each field under its alias. */
    static ObjectNode select(JsonNode payload, List<Selected> selection) {
        ObjectNode out = JSON.createObjectNode();
        for (Selected selected : selection) {
            JsonNode value = payload.get(selected.name());
            // A field asked in a fragment of another type is no field of this node: GitHub leaves
            // it out, as a number value answers no option's name.
            if (value == null
                    && selected.on() != null
                    && payload.path("__typename").isTextual()
                    && !payload.path("__typename").asText().equals(selected.on())) continue;
            if (value == null || value.isNull()) out.putNull(selected.alias());
            else if (selected.children().isEmpty()) out.set(selected.alias(), value);
            else if (value.isArray()) {
                ArrayNode list = out.putArray(selected.alias());
                for (JsonNode element : value) list.add(select(element, selected.children()));
            } else out.set(selected.alias(), select(value, selected.children()));
        }
        return out;
    }

    /** A payload with each field a selection asks null. */
    private static ObjectNode nulls(List<Selected> selection) {
        ObjectNode out = JSON.createObjectNode();
        for (Selected selected : selection) out.putNull(selected.alias());
        return out;
    }

    /** A mutation document read, or null when it cannot be read. */
    static @Nullable Document parse(String document) {
        try {
            return new Parser(document).document();
        } catch (TooDeep deep) {
            return new Document(
                    Map.of(),
                    List.of(),
                    "A selection is nested deeper than the " + MOST_DEPTH + " levels read");
        } catch (IllegalArgumentException | IndexOutOfBoundsException unreadable) {
            return null;
        }
    }

    /** A selection deeper than {@link #MOST_DEPTH}. */
    private static final class TooDeep extends RuntimeException {
        TooDeep() {
            super(null, null, false, false);
        }
    }

    /** Reads the little of GraphQL the client's mutations hold. */
    private static final class Parser {
        private final String text;
        private int at;

        Parser(String text) {
            this.text = text;
        }

        Document document() {
            space();
            if (!name().equals("mutation")) throw new IllegalArgumentException("mutation");
            space();
            if (Character.isLetter(peek()) || peek() == '_') name();
            space();
            Map<String, Definition> variables = new LinkedHashMap<>();
            if (peek() == '(') {
                int open = at;
                Matcher defined = DEFINITION.matcher(balanced('(', ')'));
                while (defined.find())
                    variables.put(
                            defined.group(1),
                            new Definition(defined.group(2), open + 2 + defined.start()));
            }
            space();
            expect('{');
            List<Part> parts = new ArrayList<>();
            while (true) {
                space();
                if (peek() == '}') {
                    at++;
                    break;
                }
                int start = at;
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
                List<Selected> selection = peek() == '{' ? selection(1) : List.of();
                parts.add(
                        new Part(alias, field, variable.group(1), selection, start + 1, start, at));
            }
            return new Document(variables, parts, null);
        }

        private List<Selected> selection(int depth) {
            return selection(depth, null);
        }

        private List<Selected> selection(int depth, @Nullable String on) {
            if (depth > MOST_DEPTH) throw new TooDeep();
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
                    String type = name();
                    space();
                    selected.addAll(selection(depth + 1, type));
                    continue;
                }
                String alias = name();
                String name = alias;
                space();
                if (peek() == ':') {
                    at++;
                    space();
                    name = name();
                    space();
                }
                if (peek() == '(') balanced('(', ')');
                space();
                selected.add(
                        new Selected(
                                alias, name, peek() == '{' ? selection(depth + 1) : List.of(), on));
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
