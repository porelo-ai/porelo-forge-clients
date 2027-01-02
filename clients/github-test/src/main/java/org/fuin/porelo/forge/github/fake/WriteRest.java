package org.fuin.porelo.forge.github.fake;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.fuin.porelo.forge.github.fake.BoardWrites.Refused;
import org.jspecify.annotations.Nullable;

/**
 * The REST writes the client sends: an issue created, changed or closed, a label created, changed
 * or deleted, a comment added, and an issue's sub-issues and blockers added, removed or reordered.
 * Each answers as recorded: its status, a {@code Location} for one made, and a body of the shape
 * GitHub gave. GitHub answers a missing repository, issue or label 404 and a refused change 422.
 */
final class WriteRest {
    private static final ObjectMapper JSON = new ObjectMapper();

    private static final String REPO = "^/repos/([^/]+)/([^/]+)";
    private static final String ISSUE = REPO + "/issues/(\\d+)";

    private WriteRest() {}

    /** Answers a request whose path matched, from the matcher's groups. */
    @FunctionalInterface
    interface Handler {
        Reply answer(Matcher path, Request request, Board board);
    }

    /** A REST write of one method and path. */
    record Rest(String method, Pattern path, String kind, Handler handler) implements Route {
        @Override
        public @Nullable String kind(Request request) {
            return request.method().equals(method) && path.matcher(request.path()).matches()
                    ? kind
                    : null;
        }

        @Override
        public Reply answer(Request request, Board board) {
            Matcher matcher = path.matcher(request.path());
            if (!matcher.matches()) throw new IllegalStateException("Answered without a match");
            try {
                return handler.answer(matcher, request, board);
            } catch (Malformed malformed) {
                return FakeGitHub.problemsParsingJson();
            } catch (Refused refused) {
                ObjectNode message = JSON.createObjectNode();
                if (refused.notFound()) {
                    message.put("message", "Not Found");
                    return Reply.json(404, message);
                }
                message.put("message", "Validation Failed");
                message.putArray("errors").addObject().put("message", refused.getMessage());
                return Reply.json(422, message);
            }
        }
    }

    /** A body that is no JSON, which GitHub answers 400. */
    private static final class Malformed extends RuntimeException {
        Malformed() {
            super(null, null, false, false);
        }
    }

    /** GitHub's state reasons for a REST change of an issue. */
    private static final List<String> STATE_REASONS =
            List.of("completed", "not_planned", "reopened", "duplicate");

    static List<Route> all() {
        return List.of(
                rest("POST", REPO + "/issues$", "/issues", WriteRest::createIssue),
                rest("PATCH", ISSUE + "$", "/issues/{number}", WriteRest::updateIssue),
                rest("POST", REPO + "/labels$", "/labels", WriteRest::createLabel),
                rest("PATCH", REPO + "/labels/(.+)$", "/labels/{name}", WriteRest::updateLabel),
                rest("DELETE", REPO + "/labels/(.+)$", "/labels/{name}", WriteRest::deleteLabel),
                rest(
                        "POST",
                        ISSUE + "/comments$",
                        "/issues/{number}/comments",
                        WriteRest::addComment),
                rest(
                        "POST",
                        ISSUE + "/sub_issues$",
                        "/issues/{number}/sub_issues",
                        WriteRest::addSubIssue),
                rest(
                        "DELETE",
                        ISSUE + "/sub_issue$",
                        "/issues/{number}/sub_issue",
                        WriteRest::removeSubIssue),
                rest(
                        "PATCH",
                        ISSUE + "/sub_issues/priority$",
                        "/issues/{number}/sub_issues/priority",
                        WriteRest::reprioritizeSubIssue),
                rest(
                        "POST",
                        ISSUE + "/dependencies/blocked_by$",
                        "/issues/{number}/dependencies/blocked_by",
                        WriteRest::addBlockedBy),
                rest(
                        "DELETE",
                        ISSUE + "/dependencies/blocked_by/(\\d+)$",
                        "/issues/{number}/dependencies/blocked_by/{issue_id}",
                        WriteRest::removeBlockedBy));
    }

    private static Rest rest(String method, String path, String tail, Handler handler) {
        return new Rest(
                method, Pattern.compile(path), method + " /repos/{owner}/{repo}" + tail, handler);
    }

    // Issues

    private static Reply createIssue(Matcher path, Request request, Board board) {
        Board.Repo repo = repo(board, path);
        JsonNode body = body(request);
        Board.Issue parent =
                body.path("parent_issue_id").canConvertToLong()
                        ? BoardWrites.issueByDatabaseId(
                                board, body.path("parent_issue_id").asLong())
                        : null;
        String type = textOrNull(body, "type");
        if (type != null && !BoardWrites.ISSUE_TYPES.contains(type))
            throw new Refused("VALIDATION", "Unknown issue type " + type);
        // Checked before labels are made, so a refused issue leaves no label behind.
        if (body.path("title").asText("").isBlank())
            throw new Refused("VALIDATION", "title is blank");
        List<Board.IssueFieldValue> fieldValues =
                body.has("issue_field_values")
                        ? fieldValues(board, body.path("issue_field_values"))
                        : null;
        List<String> assignees = logins(body.path("assignees"));
        List<String> labelIds = makeLabels(board, repo, labels(repo, body.path("labels")));
        Board.Issue issue =
                BoardWrites.createIssue(
                        board,
                        repo,
                        body.path("title").asText(""),
                        textOrNull(body, "body"),
                        labelIds,
                        parent);
        issue.assignees.addAll(assignees);
        issue.issueType = type;
        if (fieldValues != null) BoardWrites.issueFieldValues(board, issue, fieldValues);
        return Reply.json(201, own(request, board, issue), location(request, issue));
    }

    private static Reply updateIssue(Matcher path, Request request, Board board) {
        Board.Repo repo = repo(board, path);
        Board.Issue issue = issue(board, repo, path.group(3));
        JsonNode body = body(request);
        // Every part is checked before any is applied, so a refused change leaves the issue, and
        // the labels it names, as they were.
        String title = textOrNull(body, "title");
        if (title != null && title.isBlank()) throw new Refused("VALIDATION", "title is blank");
        String state = textOrNull(body, "state");
        if (state != null && !state.equals("open") && !state.equals("closed"))
            throw new Refused("VALIDATION", "Unknown state " + state);
        String reason = textOrNull(body, "state_reason");
        if (body.has("state_reason") && !body.path("state_reason").isNull()) {
            if (reason == null || !STATE_REASONS.contains(reason))
                throw new Refused("VALIDATION", "Unknown state reason " + reason);
            // The board closes an issue as completed, not planned or a duplicate only.
            if ("closed".equals(state) && reason.equals("reopened"))
                throw new Refused("VALIDATION", "An issue is not closed as reopened");
        }
        boolean typed = body.has("type");
        String type = textOrNull(body, "type");
        if (type != null && !BoardWrites.ISSUE_TYPES.contains(type))
            throw new Refused("VALIDATION", "Unknown issue type " + type);
        Labels labels = body.has("labels") ? labels(repo, body.path("labels")) : null;
        List<String> assignees = body.has("assignees") ? logins(body.path("assignees")) : null;
        List<Board.IssueFieldValue> fieldValues =
                body.has("issue_field_values")
                        ? fieldValues(board, body.path("issue_field_values"))
                        : null;

        List<String> labelIds = labels == null ? null : makeLabels(board, repo, labels);
        BoardWrites.updateIssue(board, issue, title, textOrNull(body, "body"), labelIds);
        if (assignees != null) {
            issue.assignees.clear();
            issue.assignees.addAll(assignees);
        }
        if (typed) issue.issueType = type;
        if ("closed".equals(state)) {
            BoardWrites.close(board, issue, reason == null ? "completed" : reason);
        } else if ("open".equals(state)) {
            BoardWrites.reopen(board, issue);
        }
        if (fieldValues != null) BoardWrites.issueFieldValues(board, issue, fieldValues);
        return Reply.json(200, own(request, board, issue));
    }

    /**
     * The issue field values an issue's create or update sends, each checked against the
     * organization's fields: a select field takes one of its options by name, a date field a day, a
     * text field a text and a number field a number. An unknown field or option, or a value of the
     * wrong kind, refuses the whole request, as GitHub refuses an invalid value. A field sent twice
     * keeps its last value.
     */
    private static List<Board.IssueFieldValue> fieldValues(Board board, JsonNode sent) {
        if (!sent.isArray()) throw new Refused("VALIDATION", "issue_field_values is not a list");
        Map<Long, Board.IssueFieldValue> values = new java.util.LinkedHashMap<>();
        for (JsonNode one : sent) {
            JsonNode id = one.path("field_id");
            Board.IssueField field = id.canConvertToLong() ? board.issueField(id.asLong()) : null;
            if (field == null)
                throw new Refused("VALIDATION", "Unknown issue field " + one.path("field_id"));
            JsonNode value = one.path("value");
            Board.IssueFieldOption option = null;
            String text = null;
            Double number = null;
            switch (field.dataType) {
                case "single_select" -> {
                    option = value.isTextual() ? field.option(value.asText()) : null;
                    if (option == null)
                        throw new Refused(
                                "VALIDATION",
                                "Unknown option " + value + " of the field " + field.name);
                }
                case "date" -> {
                    if (!value.isTextual() || !isDay(value.asText()))
                        throw new Refused(
                                "VALIDATION", "The field " + field.name + " takes a date");
                    text = value.asText();
                }
                case "text" -> {
                    if (!value.isTextual())
                        throw new Refused(
                                "VALIDATION", "The field " + field.name + " takes a text");
                    text = value.asText();
                }
                case "number" -> {
                    if (!value.isNumber())
                        throw new Refused(
                                "VALIDATION", "The field " + field.name + " takes a number");
                    number = value.asDouble();
                }
                default ->
                        throw new Refused(
                                "VALIDATION",
                                "The fake models no value of a " + field.dataType + " field");
            }
            values.put(
                    field.id,
                    // Its node id is given when it is applied, so a refused request takes none.
                    new Board.IssueFieldValue("", field.id, option, text, number));
        }
        return new ArrayList<>(values.values());
    }

    private static boolean isDay(String text) {
        try {
            java.time.LocalDate.parse(text);
            return true;
        } catch (java.time.format.DateTimeParseException notADay) {
            return false;
        }
    }

    /** Labels sent by name: those the repository has, and the names it lacks, in order. */
    private record Labels(List<String> names) {}

    private static Labels labels(Board.Repo repo, JsonNode names) {
        List<String> all = new ArrayList<>();
        for (JsonNode name : names) {
            String text = name.isObject() ? name.path("name").asText() : name.asText();
            if (text.isBlank()) throw new Refused("VALIDATION", "A label's name is blank");
            all.add(text);
        }
        return new Labels(all);
    }

    /**
     * The ids of labels sent by name; a name the repository lacks is made, as GitHub makes it for
     * an account that may push. Called only once the whole change is checked.
     */
    private static List<String> makeLabels(Board board, Board.Repo repo, Labels labels) {
        List<String> ids = new ArrayList<>();
        for (String text : labels.names()) {
            Board.Label label = BoardWrites.labelByName(repo, text);
            if (label == null) label = BoardWrites.createLabel(board, repo, text, null, null);
            if (!ids.contains(label.id)) ids.add(label.id);
        }
        return ids;
    }

    /**
     * The logins of assignees sent as plain logins or as objects with a {@code login}. An entry
     * without one is refused, which is assumed: GitHub's answer to it is not recorded.
     */
    private static List<String> logins(JsonNode assignees) {
        List<String> logins = new ArrayList<>();
        for (JsonNode entry : assignees) {
            JsonNode login = entry.isObject() ? entry.path("login") : entry;
            if (!login.isTextual() || login.asText().isBlank())
                throw new Refused("VALIDATION", "An assignee has no login");
            logins.add(login.asText());
        }
        return logins;
    }

    // Labels

    private static Reply createLabel(Matcher path, Request request, Board board) {
        Board.Repo repo = repo(board, path);
        JsonNode body = body(request);
        Board.Label label =
                BoardWrites.createLabel(
                        board,
                        repo,
                        body.path("name").asText(""),
                        textOrNull(body, "color"),
                        textOrNull(body, "description"));
        String api = RestShapes.api(request);
        return Reply.json(
                201,
                RestShapes.label(api, repo, label),
                Map.of("Location", RestShapes.labelUrl(api, repo, label)));
    }

    private static Reply updateLabel(Matcher path, Request request, Board board) {
        Board.Repo repo = repo(board, path);
        Board.Label label = label(repo, path.group(3));
        JsonNode body = body(request);
        BoardWrites.updateLabel(
                repo,
                label,
                textOrNull(body, "new_name"),
                textOrNull(body, "color"),
                textOrNull(body, "description"));
        return Reply.json(200, RestShapes.label(RestShapes.api(request), repo, label));
    }

    private static Reply deleteLabel(Matcher path, Request request, Board board) {
        Board.Repo repo = repo(board, path);
        BoardWrites.deleteLabel(board, repo, label(repo, path.group(3)));
        return Reply.empty(204, Map.of());
    }

    // Comments

    private static Reply addComment(Matcher path, Request request, Board board) {
        Board.Repo repo = repo(board, path);
        Board.Issue issue = issue(board, repo, path.group(3));
        String text = body(request).path("body").asText("");
        if (text.isBlank()) throw new Refused("VALIDATION", "body is blank");
        Board.Comment comment = BoardWrites.comment(board, issue, text);
        String api = RestShapes.api(request);
        return Reply.json(
                201,
                RestShapes.comment(api, issue, comment, true),
                Map.of("Location", RestShapes.commentUrl(api, issue, comment)));
    }

    // Sub-issues and blockers: each answers the issue of the path, as recorded.

    private static Reply addSubIssue(Matcher path, Request request, Board board) {
        Board.Repo repo = repo(board, path);
        Board.Issue parent = issue(board, repo, path.group(3));
        JsonNode body = body(request);
        Board.Issue sub = BoardWrites.issueByDatabaseId(board, body.path("sub_issue_id").asLong());
        BoardWrites.addSub(board, parent, sub, body.path("replace_parent").asBoolean(false));
        return Reply.json(201, linked(request, board, parent), location(request, parent));
    }

    private static Reply removeSubIssue(Matcher path, Request request, Board board) {
        Board.Repo repo = repo(board, path);
        Board.Issue parent = issue(board, repo, path.group(3));
        Board.Issue sub =
                BoardWrites.issueByDatabaseId(board, body(request).path("sub_issue_id").asLong());
        BoardWrites.removeSub(parent, sub);
        return Reply.json(200, linked(request, board, parent));
    }

    private static Reply reprioritizeSubIssue(Matcher path, Request request, Board board) {
        Board.Repo repo = repo(board, path);
        Board.Issue parent = issue(board, repo, path.group(3));
        JsonNode body = body(request);
        Board.Issue sub = BoardWrites.issueByDatabaseId(board, body.path("sub_issue_id").asLong());
        String after =
                body.path("after_id").canConvertToLong()
                        ? BoardWrites.issueByDatabaseId(board, body.path("after_id").asLong()).id
                        : null;
        String before =
                body.path("before_id").canConvertToLong()
                        ? BoardWrites.issueByDatabaseId(board, body.path("before_id").asLong()).id
                        : null;
        BoardWrites.reorderSub(parent, sub.id, after, before);
        return Reply.json(200, linked(request, board, parent));
    }

    private static Reply addBlockedBy(Matcher path, Request request, Board board) {
        Board.Repo repo = repo(board, path);
        Board.Issue issue = issue(board, repo, path.group(3));
        Board.Issue blocker =
                BoardWrites.issueByDatabaseId(board, body(request).path("issue_id").asLong());
        BoardWrites.addBlocker(issue, blocker);
        return Reply.json(201, linked(request, board, issue), location(request, issue));
    }

    private static Reply removeBlockedBy(Matcher path, Request request, Board board) {
        Board.Repo repo = repo(board, path);
        Board.Issue issue = issue(board, repo, path.group(3));
        Board.Issue blocker = BoardWrites.issueByDatabaseId(board, number(path.group(4)));
        BoardWrites.removeBlocker(issue, blocker);
        return Reply.json(200, linked(request, board, issue));
    }

    // Lookups

    private static Board.Repo repo(Board board, Matcher path) {
        Board.Repo repo = board.repo(path.group(1), path.group(2));
        if (repo == null) throw new Refused("NOT_FOUND", "Not Found");
        return repo;
    }

    private static Board.Issue issue(Board board, Board.Repo repo, String number) {
        return BoardWrites.issueByNumber(repo, board, number(number));
    }

    /** A number of a path; one too large for any issue names none, as GitHub answers it. */
    private static long number(String digits) {
        try {
            return Long.parseLong(digits);
        } catch (NumberFormatException tooLarge) {
            throw new Refused("NOT_FOUND", "Not Found");
        }
    }

    private static Board.Label label(Board.Repo repo, String name) {
        Board.Label label = BoardWrites.labelByName(repo, name);
        if (label == null) throw new Refused("NOT_FOUND", "Not Found");
        return label;
    }

    private static JsonNode body(Request request) {
        if (request.body().length == 0) return JSON.createObjectNode();
        try {
            JsonNode body = JSON.readTree(request.body());
            return body == null ? JSON.createObjectNode() : body;
        } catch (IOException unreadable) {
            throw new Malformed();
        }
    }

    private static @Nullable String textOrNull(JsonNode node, String name) {
        JsonNode value = node.path(name);
        return value.isTextual() ? value.asText() : null;
    }

    // Answers, rendered as the reads render them

    /** An issue answered for itself, as createIssue and updateIssue record it. */
    private static ObjectNode own(Request request, Board board, Board.Issue issue) {
        return RestShapes.issue(new BoardView(board), RestShapes.api(request), issue, false);
    }

    /**
     * The issue of the path, answered as related, with its repository and without closed_by, as
     * addBlockedBy, addSubIssue, removeSubIssue and reprioritizeSubIssue record it.
     */
    private static ObjectNode linked(Request request, Board board, Board.Issue issue) {
        return RestShapes.issue(new BoardView(board), RestShapes.api(request), issue, true);
    }

    private static Map<String, String> location(Request request, Board.Issue issue) {
        return Map.of("Location", RestShapes.issueUrl(RestShapes.api(request), issue));
    }
}
