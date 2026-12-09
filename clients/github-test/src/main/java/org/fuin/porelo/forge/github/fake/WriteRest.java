package org.fuin.porelo.forge.github.fake;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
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
    static final String API = "https://api.github.com/";
    static final String WEB = "https://github.com/";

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
        List<String> labelIds = makeLabels(board, repo, labels(repo, body.path("labels")));
        Board.Issue issue =
                BoardWrites.createIssue(
                        board,
                        repo,
                        body.path("title").asText(""),
                        textOrNull(body, "body"),
                        labelIds,
                        parent);
        if (body.has("assignees")) issue.assignees.addAll(logins(body.path("assignees")));
        issue.issueType = type;
        return Reply.json(201, issue(board, issue), Map.of("Location", issueApi(issue)));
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

        List<String> labelIds = labels == null ? null : makeLabels(board, repo, labels);
        BoardWrites.updateIssue(board, issue, title, textOrNull(body, "body"), labelIds);
        if (body.has("assignees")) {
            issue.assignees.clear();
            issue.assignees.addAll(logins(body.path("assignees")));
        }
        if (typed) issue.issueType = type;
        if ("closed".equals(state)) {
            BoardWrites.close(board, issue, reason == null ? "completed" : reason);
        } else if ("open".equals(state)) {
            BoardWrites.reopen(board, issue);
        }
        return Reply.json(200, issue(board, issue));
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

    private static List<String> logins(JsonNode assignees) {
        List<String> logins = new ArrayList<>();
        for (JsonNode login : assignees) logins.add(login.asText());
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
        return Reply.json(201, label(repo, label), Map.of("Location", labelApi(repo, label)));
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
        return Reply.json(200, label(repo, label));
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
        String url = API + "repos/" + repo.fullName() + "/issues/comments/" + comment.databaseId();
        return Reply.json(201, comment(issue, comment, url), Map.of("Location", url));
    }

    // Sub-issues and blockers: each answers the issue of the path, as recorded.

    private static Reply addSubIssue(Matcher path, Request request, Board board) {
        Board.Repo repo = repo(board, path);
        Board.Issue parent = issue(board, repo, path.group(3));
        JsonNode body = body(request);
        Board.Issue sub = BoardWrites.issueByDatabaseId(board, body.path("sub_issue_id").asLong());
        BoardWrites.addSub(board, parent, sub, body.path("replace_parent").asBoolean(false));
        return Reply.json(201, issue(board, parent), Map.of("Location", issueApi(parent)));
    }

    private static Reply removeSubIssue(Matcher path, Request request, Board board) {
        Board.Repo repo = repo(board, path);
        Board.Issue parent = issue(board, repo, path.group(3));
        Board.Issue sub =
                BoardWrites.issueByDatabaseId(board, body(request).path("sub_issue_id").asLong());
        BoardWrites.removeSub(parent, sub);
        return Reply.json(200, issue(board, parent));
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
        return Reply.json(200, issue(board, parent));
    }

    private static Reply addBlockedBy(Matcher path, Request request, Board board) {
        Board.Repo repo = repo(board, path);
        Board.Issue issue = issue(board, repo, path.group(3));
        Board.Issue blocker =
                BoardWrites.issueByDatabaseId(board, body(request).path("issue_id").asLong());
        BoardWrites.addBlocker(issue, blocker);
        return Reply.json(201, issue(board, issue), Map.of("Location", issueApi(issue)));
    }

    private static Reply removeBlockedBy(Matcher path, Request request, Board board) {
        Board.Repo repo = repo(board, path);
        Board.Issue issue = issue(board, repo, path.group(3));
        Board.Issue blocker = BoardWrites.issueByDatabaseId(board, number(path.group(4)));
        BoardWrites.removeBlocker(issue, blocker);
        return Reply.json(200, issue(board, issue));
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

    // Answers, in the shape GitHub gave in createIssue, updateIssue, createLabel and
    // createIssueComment

    private static String issueApi(Board.Issue issue) {
        return API + "repos/" + issue.repo.fullName() + "/issues/" + issue.number;
    }

    private static String labelApi(Board.Repo repo, Board.Label label) {
        return API
                + "repos/"
                + repo.fullName()
                + "/labels/"
                + URLEncoder.encode(label.name, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static String time(Instant instant) {
        return BoardView.time(instant);
    }

    /** An issue as REST answers it. */
    static ObjectNode issue(Board board, Board.Issue issue) {
        String api = issueApi(issue);
        ObjectNode node = JSON.createObjectNode();
        node.put("url", api);
        node.put("repository_url", API + "repos/" + issue.repo.fullName());
        node.put("labels_url", api + "/labels{/name}");
        node.put("comments_url", api + "/comments");
        node.put("events_url", api + "/events");
        node.put("html_url", WEB + issue.repo.fullName() + "/issues/" + issue.number);
        node.put("id", issue.databaseId);
        node.put("node_id", issue.id);
        node.put("number", issue.number);
        node.put("title", issue.title);
        node.set("user", user(issue.author == null ? "ghost" : issue.author));
        ArrayNode labels = node.putArray("labels");
        for (String id : issue.labels) {
            for (Board.Label label : issue.repo.labels.values())
                if (label.id.equals(id)) labels.add(label(issue.repo, label));
        }
        node.put("state", issue.open ? "open" : "closed");
        node.put("locked", false);
        if (issue.assignees.isEmpty()) node.putNull("assignee");
        else node.set("assignee", user(issue.assignees.getFirst()));
        ArrayNode assignees = node.putArray("assignees");
        for (String login : issue.assignees) assignees.add(user(login));
        node.putNull("milestone");
        node.put("comments", issue.comments.size());
        node.put("created_at", time(issue.createdAt));
        node.put("updated_at", time(issue.updatedAt));
        if (issue.closedAt == null || issue.open) node.putNull("closed_at");
        else node.put("closed_at", time(issue.closedAt));
        node.put("author_association", issue.authorAssociation);
        node.putArray("issue_field_values");
        if (issue.issueType == null) node.putNull("type");
        else {
            ObjectNode type = node.putObject("type");
            int index = BoardWrites.ISSUE_TYPES.indexOf(issue.issueType);
            type.put("id", index + 1);
            type.put("node_id", Board.nodeId("IT", index + 1));
            type.put("name", issue.issueType);
            type.put("description", issue.issueType);
            type.put("is_enabled", true);
        }
        // GitHub sent this on every issue recorded, and only Backlog.
        ObjectNode status = node.putObject("status");
        status.put("id", 2);
        status.put("name", "Backlog");
        status.put("category", "backlog");
        node.putNull("active_lock_reason");
        int completed = 0;
        for (String id : issue.subIssues) {
            Board.Issue sub = board.issues.get(id);
            if (sub != null && !sub.open) completed++;
        }
        ObjectNode subs = node.putObject("sub_issues_summary");
        subs.put("total", issue.subIssues.size());
        subs.put("completed", completed);
        subs.put(
                "percent_completed",
                issue.subIssues.isEmpty() ? 0 : completed * 100 / issue.subIssues.size());
        int blocking = 0;
        for (Board.Issue other : board.issues.values())
            if (other.blockedBy.contains(issue.id)) blocking++;
        ObjectNode dependencies = node.putObject("issue_dependencies_summary");
        dependencies.put("blocked_by", issue.blockedBy.size());
        dependencies.put("total_blocked_by", issue.blockedBy.size());
        dependencies.put("blocking", blocking);
        dependencies.put("total_blocking", blocking);
        if (issue.parentId != null) {
            Board.Issue parent = board.issues.get(issue.parentId);
            if (parent != null) node.put("parent_issue_url", issueApi(parent));
        }
        node.put("body", issue.body);
        node.putNull("closed_by");
        node.set("reactions", reactions(api + "/reactions"));
        node.put("timeline_url", api + "/timeline");
        node.putNull("performed_via_github_app");
        if (issue.stateReason == null) node.putNull("state_reason");
        else node.put("state_reason", issue.stateReason.toLowerCase(Locale.ROOT));
        node.putNull("pinned_comment");
        return node;
    }

    static ObjectNode label(Board.Repo repo, Board.Label label) {
        ObjectNode node = JSON.createObjectNode();
        node.put("id", label.databaseId);
        node.put("node_id", label.id);
        node.put("url", labelApi(repo, label));
        node.put("name", label.name);
        node.put("color", label.color);
        node.put("default", false);
        node.put("description", label.description);
        node.putNull("archived_at");
        node.putNull("archived_by");
        return node;
    }

    private static ObjectNode comment(Board.Issue issue, Board.Comment comment, String url) {
        ObjectNode node = JSON.createObjectNode();
        node.put("url", url);
        node.put(
                "html_url",
                WEB
                        + issue.repo.fullName()
                        + "/issues/"
                        + issue.number
                        + "#issuecomment-"
                        + comment.databaseId());
        node.put("issue_url", issueApi(issue));
        node.put("id", comment.databaseId());
        node.put("node_id", comment.id());
        node.set("user", user(comment.author()));
        node.put("created_at", time(comment.createdAt()));
        node.put("updated_at", time(comment.createdAt()));
        node.put("author_association", "MEMBER");
        node.put("body", comment.body());
        node.set("reactions", reactions(url + "/reactions"));
        node.putNull("performed_via_github_app");
        node.putNull("minimized");
        node.putNull("pin");
        return node;
    }

    static ObjectNode user(String login) {
        String users = API + "users/" + login;
        long id = (login.hashCode() & 0x7fffffffL) + 1;
        ObjectNode node = JSON.createObjectNode();
        node.put("login", login);
        node.put("id", id);
        node.put("node_id", Board.nodeId("U", id));
        node.put("avatar_url", "https://avatars.githubusercontent.com/u/" + id);
        node.put("gravatar_id", "");
        node.put("url", users);
        node.put("html_url", WEB + login);
        node.put("followers_url", users + "/followers");
        node.put("following_url", users + "/following{/other_user}");
        node.put("gists_url", users + "/gists{/gist_id}");
        node.put("starred_url", users + "/starred{/owner}{/repo}");
        node.put("subscriptions_url", users + "/subscriptions");
        node.put("organizations_url", users + "/orgs");
        node.put("repos_url", users + "/repos");
        node.put("events_url", users + "/events{/privacy}");
        node.put("received_events_url", users + "/received_events");
        node.put("type", "User");
        node.put("user_view_type", "public");
        node.put("site_admin", false);
        return node;
    }

    private static ObjectNode reactions(String url) {
        ObjectNode node = JSON.createObjectNode();
        node.put("url", url);
        node.put("total_count", 0);
        for (String kind :
                List.of("+1", "-1", "laugh", "hooray", "confused", "heart", "rocket", "eyes"))
            node.put(kind, 0);
        return node;
    }
}
