package org.fuin.porelo.forge.github.fake;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * The REST reads of the board's issues, labels, comments and project items, each answered in the
 * shape GitHub's recorded answer to the same path has. Every 200 carries a strong entity tag of its
 * body, and a request that sends that tag back gets 304 without a body.
 */
final class RestReads {
    private static final JsonNodeFactory JSON = JsonNodeFactory.instance;
    private static final String WEB = "https://github.com/";
    private static final String REPO = "^/repos/([^/]+)/([^/]+)";
    private static final String ISSUE = REPO + "/issues/(\\d+)";
    private static final int DEFAULT_PAGE = 30;
    private static final int MOST_PAGE = 100;

    private RestReads() {}

    static List<Route> routes() {
        return List.of(
                new RestRoute("/repos/{owner}/{repo}/issues", REPO + "/issues$", RestReads::issues),
                new RestRoute(
                        "/repos/{owner}/{repo}/issues/{issue_number}",
                        ISSUE + "$",
                        RestReads::issue),
                new RestRoute(
                        "/repos/{owner}/{repo}/issues/{issue_number}/comments",
                        ISSUE + "/comments$",
                        RestReads::comments),
                new RestRoute(
                        "/repos/{owner}/{repo}/issues/{issue_number}/sub_issues",
                        ISSUE + "/sub_issues$",
                        read -> related(read, issue -> read.view.issues(issue.subIssues))),
                new RestRoute(
                        "/repos/{owner}/{repo}/issues/{issue_number}/parent",
                        ISSUE + "/parent$",
                        RestReads::parent),
                new RestRoute(
                        "/repos/{owner}/{repo}/issues/{issue_number}/dependencies/blocked_by",
                        ISSUE + "/dependencies/blocked_by$",
                        read -> related(read, issue -> read.view.issues(issue.blockedBy))),
                new RestRoute(
                        "/repos/{owner}/{repo}/issues/{issue_number}/dependencies/blocking",
                        ISSUE + "/dependencies/blocking$",
                        read -> related(read, read.view::blocking)),
                new RestRoute("/repos/{owner}/{repo}/labels", REPO + "/labels$", RestReads::labels),
                new RestRoute(
                        "/orgs/{org}/projectsV2/{number}/items",
                        "^/orgs/([^/]+)/projectsV2/(\\d+)/items$",
                        RestReads::projectItems));
    }

    // Reads

    private static Reply issues(Read read) {
        Board.Repo repo = read.repo();
        if (repo == null) return notFound("Not Found");
        String state = read.parameter("state", "open");
        if (!List.of("open", "closed", "all").contains(state)) return invalid("state");
        @Nullable Instant since;
        try {
            String sent = read.request.parameter("since");
            since = sent == null ? null : Instant.parse(sent);
        } catch (DateTimeParseException unreadable) {
            return invalid("since");
        }
        List<String> labels = new ArrayList<>();
        String sentLabels = read.request.parameter("labels");
        if (sentLabels != null && !sentLabels.isBlank())
            for (String name : sentLabels.split(",")) labels.add(name.trim());
        List<Board.Issue> selected = new ArrayList<>();
        for (Board.Issue issue : read.view.board.issues.values()) {
            if (issue.repo != repo) continue;
            if (state.equals("open") && !issue.open || state.equals("closed") && issue.open)
                continue;
            if (since != null && issue.updatedAt.isBefore(since)) continue;
            if (!hasLabels(issue, labels)) continue;
            selected.add(issue);
        }
        Comparator<Board.Issue> order =
                switch (read.parameter("sort", "created")) {
                    case "updated" -> Comparator.comparing((Board.Issue issue) -> issue.updatedAt);
                    case "comments" ->
                            Comparator.comparingInt((Board.Issue issue) -> issue.comments.size());
                    default -> Comparator.comparing((Board.Issue issue) -> issue.createdAt);
                };
        order = order.thenComparingInt(issue -> issue.number);
        if (!read.parameter("direction", "desc").equals("asc")) order = order.reversed();
        selected.sort(order);
        return read.page(selected, issue -> issue(read, issue, false, true));
    }

    private static boolean hasLabels(Board.Issue issue, List<String> names) {
        if (names.isEmpty()) return true;
        List<String> carried = new ArrayList<>();
        for (Board.Label label : BoardView.labels(issue))
            carried.add(label.name.toLowerCase(Locale.ROOT));
        for (String name : names)
            if (!carried.contains(name.toLowerCase(Locale.ROOT))) return false;
        return true;
    }

    private static Reply issue(Read read) {
        Board.Issue issue = read.issue();
        if (issue == null) return notFound("Not Found");
        return Reply.json(200, issue(read, issue, false, true));
    }

    private static Reply comments(Read read) {
        Board.Issue issue = read.issue();
        if (issue == null) return notFound("Not Found");
        @Nullable Instant since;
        try {
            String sent = read.request.parameter("since");
            since = sent == null ? null : Instant.parse(sent);
        } catch (DateTimeParseException unreadable) {
            return invalid("since");
        }
        List<Board.Comment> selected = new ArrayList<>();
        // The board keeps no edits, so a comment changed last when it was made.
        for (Board.Comment comment : issue.comments)
            if (since == null || !comment.createdAt().isBefore(since)) selected.add(comment);
        return read.page(selected, comment -> comment(read, issue, comment));
    }

    private static Reply related(Read read, Function<Board.Issue, List<Board.Issue>> list) {
        Board.Issue issue = read.issue();
        if (issue == null) return notFound("Not Found");
        return read.page(list.apply(issue), related -> issue(read, related, true, false));
    }

    private static Reply parent(Read read) {
        Board.Issue issue = read.issue();
        if (issue == null) return notFound("Not Found");
        Board.Issue parent = read.view.issue(issue.parentId);
        if (parent == null) return notFound("No parent issue found");
        return Reply.json(200, issue(read, parent, true, false));
    }

    private static Reply labels(Read read) {
        Board.Repo repo = read.repo();
        if (repo == null) return notFound("Not Found");
        return read.page(new ArrayList<>(repo.labels.values()), label -> label(read, repo, label));
    }

    private static Reply projectItems(Read read) {
        Board board = read.view.board;
        if (!read.group(1).equalsIgnoreCase(board.org)
                || !read.group(2).equals(Integer.toString(board.projectNumber)))
            return notFound("Not Found");
        List<Board.Item> selection = GraphQlReads.selection(read.view, null);
        int perPage = read.perPage();
        String after = read.request.parameter("after");
        int start = BoardView.itemsBefore(selection, after);
        if (start < 0) return invalid("after");
        int end = Math.min(selection.size(), start + perPage);
        List<Long> fields = new ArrayList<>();
        List<String> sentFields = read.request.query().getOrDefault("fields", List.of());
        for (String sent : sentFields)
            for (String id : sent.split(",")) {
                if (id.isBlank()) continue;
                try {
                    fields.add(Long.parseLong(id.trim()));
                } catch (NumberFormatException notAField) {
                    return invalid("fields");
                }
            }
        ArrayNode body = JSON.arrayNode();
        for (Board.Item item : selection.subList(start, end))
            body.add(item(read, item, sentFields.isEmpty() ? null : fields));
        Map<String, String> headers = new LinkedHashMap<>();
        if (end < selection.size()) {
            StringBuilder next =
                    new StringBuilder(read.api())
                            .append("orgs/")
                            .append(board.org)
                            .append("/projectsV2/")
                            .append(board.projectNumber)
                            .append("/items?per_page=")
                            .append(perPage);
            if (!sentFields.isEmpty())
                next.append("&fields=").append(encode(String.join(",", sentFields)));
            next.append("&after=")
                    .append(encode(BoardView.itemCursor(selection.get(end - 1), end)));
            headers.put("Link", "<" + next + ">; rel=\"next\"");
        }
        return Reply.json(200, body, headers);
    }

    // Shapes

    private static ObjectNode issue(
            Read read, Board.Issue issue, boolean withRepository, boolean withClosedBy) {
        String repoUrl = read.api() + "repos/" + issue.repo.fullName();
        String url = repoUrl + "/issues/" + issue.number;
        ObjectNode node = JSON.objectNode();
        node.put("url", url);
        node.put("repository_url", repoUrl);
        node.put("labels_url", url + "/labels{/name}");
        node.put("comments_url", url + "/comments");
        node.put("events_url", url + "/events");
        node.put("html_url", WEB + issue.repo.fullName() + "/issues/" + issue.number);
        node.put("id", issue.databaseId);
        node.put("node_id", issue.id);
        node.put("number", issue.number);
        node.put("title", issue.title);
        if (issue.author == null) node.putNull("user");
        else node.set("user", user(read, issue.author, "User"));
        ArrayNode labels = node.putArray("labels");
        for (Board.Label label : BoardView.labels(issue))
            labels.add(label(read, issue.repo, label));
        node.put("state", issue.open ? "open" : "closed");
        node.put("locked", false);
        ArrayNode assignees = node.putArray("assignees");
        for (String login : issue.assignees) assignees.add(user(read, login, "User"));
        node.putNull("milestone");
        node.put("comments", issue.comments.size());
        node.put("created_at", BoardView.time(issue.createdAt));
        node.put("updated_at", BoardView.time(issue.updatedAt));
        if (issue.closedAt == null) node.putNull("closed_at");
        else node.put("closed_at", BoardView.time(issue.closedAt));
        node.put("author_association", issue.authorAssociation);
        node.putArray("issue_field_values");
        if (issue.issueType == null) node.putNull("type");
        else node.set("type", issueType(issue.issueType, issue.createdAt));
        // GitHub's issue status is not part of the board.
        node.putNull("status");
        node.putNull("active_lock_reason");
        List<Board.Issue> subs = read.view.issues(issue.subIssues);
        int completed = 0;
        for (Board.Issue sub : subs) if (!sub.open) completed++;
        ObjectNode summary = node.putObject("sub_issues_summary");
        summary.put("total", subs.size());
        summary.put("completed", completed);
        summary.put("percent_completed", subs.isEmpty() ? 0 : completed * 100 / subs.size());
        Board.Issue parent = read.view.issue(issue.parentId);
        if (parent != null)
            node.put(
                    "parent_issue_url",
                    read.api() + "repos/" + parent.repo.fullName() + "/issues/" + parent.number);
        List<Board.Issue> blockers = read.view.issues(issue.blockedBy);
        List<Board.Issue> blocked = read.view.blocking(issue);
        ObjectNode dependencies = node.putObject("issue_dependencies_summary");
        dependencies.put("blocked_by", blockers.stream().filter(other -> other.open).count());
        dependencies.put("total_blocked_by", blockers.size());
        dependencies.put("blocking", blocked.stream().filter(other -> other.open).count());
        dependencies.put("total_blocking", blocked.size());
        if (withRepository) node.set("repository", repository(read, issue.repo));
        node.put("body", issue.body);
        if (withClosedBy) {
            if (issue.open || issue.author == null) node.putNull("closed_by");
            else node.set("closed_by", user(read, issue.author, "User"));
        }
        node.set("reactions", reactions(url));
        node.put("timeline_url", url + "/timeline");
        node.putNull("performed_via_github_app");
        if (issue.stateReason == null) node.putNull("state_reason");
        else node.put("state_reason", issue.stateReason.toLowerCase(Locale.ROOT));
        node.putNull("pinned_comment");
        return node;
    }

    private static ObjectNode issueType(String name, Instant at) {
        ObjectNode type = JSON.objectNode();
        long id = Math.floorMod(name.hashCode(), 1_000_000) + 1L;
        type.put("id", id);
        type.put("node_id", Board.nodeId("IT", id));
        type.put("name", name);
        type.put("description", "Issues of the kind " + name);
        type.put(
                "color",
                switch (name) {
                    case "Bug" -> "red";
                    case "Feature" -> "blue";
                    default -> "yellow";
                });
        type.put("created_at", BoardView.time(at));
        type.put("updated_at", BoardView.time(at));
        type.put("is_enabled", true);
        return type;
    }

    private static ObjectNode label(Read read, Board.Repo repo, Board.Label label) {
        ObjectNode node = JSON.objectNode();
        node.put("id", label.databaseId);
        node.put("node_id", label.id);
        node.put(
                "url",
                read.api()
                        + "repos/"
                        + repo.fullName()
                        + "/labels/"
                        + encode(label.name).replace("+", "%20"));
        node.put("name", label.name);
        node.put("color", label.color);
        node.put("default", false);
        if (label.description == null) node.putNull("description");
        else node.put("description", label.description);
        node.putNull("archived_at");
        node.putNull("archived_by");
        return node;
    }

    private static ObjectNode comment(Read read, Board.Issue issue, Board.Comment comment) {
        String repoUrl = read.api() + "repos/" + issue.repo.fullName();
        String url = repoUrl + "/issues/comments/" + comment.databaseId();
        ObjectNode node = JSON.objectNode();
        node.put("url", url);
        node.put(
                "html_url",
                WEB
                        + issue.repo.fullName()
                        + "/issues/"
                        + issue.number
                        + "#issuecomment-"
                        + comment.databaseId());
        node.put("issue_url", repoUrl + "/issues/" + issue.number);
        node.put("id", comment.databaseId());
        node.put("node_id", comment.id());
        node.set("user", user(read, comment.author(), "User"));
        node.put("created_at", BoardView.time(comment.createdAt()));
        node.put("updated_at", BoardView.time(comment.createdAt()));
        node.put("body", comment.body());
        node.put("author_association", "MEMBER");
        node.set("reactions", reactions(url));
        node.putNull("performed_via_github_app");
        node.putNull("minimized");
        return node;
    }

    private static ObjectNode item(Read read, Board.Item item, @Nullable List<Long> fields) {
        Board board = read.view.board;
        String projectUrl = read.api() + "orgs/" + board.org + "/projectsV2/" + board.projectNumber;
        Board.Issue issue = read.view.issue(item.contentId);
        ObjectNode node = JSON.objectNode();
        node.put("id", item.databaseId);
        node.put("node_id", item.id);
        node.put("project_url", projectUrl);
        node.put("content_type", issue != null ? "Issue" : "DraftIssue");
        String creator = issue != null && issue.author != null ? issue.author : "user-01";
        Instant created = issue != null ? issue.createdAt : item.updatedAt;
        if (issue != null) {
            node.set("content", issue(read, issue, true, false));
        } else {
            ObjectNode draft = node.putObject("content");
            draft.put("id", item.databaseId);
            draft.put("node_id", Board.nodeId("DI", item.databaseId));
            draft.put("title", "Draft " + item.databaseId);
            draft.putNull("body");
            draft.set("user", user(read, creator, "User"));
            draft.put("created_at", BoardView.time(created));
            draft.put("updated_at", BoardView.time(item.updatedAt));
        }
        node.set("creator", user(read, creator, "User"));
        node.put("created_at", BoardView.time(created));
        node.put("updated_at", BoardView.time(item.updatedAt));
        if (item.archived) node.put("archived_at", BoardView.time(item.updatedAt));
        else node.putNull("archived_at");
        node.put("item_url", projectUrl + "/items/" + item.databaseId);
        if (fields != null) {
            ArrayNode values = node.putArray("fields");
            for (long id : fields) {
                Board.Field field = null;
                for (Board.Field candidate : board.fields)
                    if (candidate.databaseId == id) field = candidate;
                if (field != null) values.add(fieldValue(read, field, item.values.get(field.id)));
            }
        }
        return node;
    }

    private static ObjectNode fieldValue(
            Read read, Board.Field field, Board.@Nullable Value value) {
        ObjectNode node = JSON.objectNode();
        node.put("id", field.databaseId);
        node.put("name", field.name);
        node.put("data_type", field.dataType.toLowerCase(Locale.ROOT));
        if (value == null) {
            node.putNull("value");
        } else if (value.optionId() != null) {
            ObjectNode option = node.putObject("value");
            option.put("id", value.optionId());
            Board.Option chosen = null;
            for (Board.Option candidate : field.options)
                if (candidate.id().equals(value.optionId())) chosen = candidate;
            String name = chosen == null ? "" : chosen.name();
            option.set("name", rendered(name));
            option.set("description", rendered(chosen == null ? "" : chosen.description()));
            option.put("color", chosen == null ? "GRAY" : chosen.color());
        } else if (value.text() != null) {
            node.set("value", rendered(value.text()));
        } else if (value.number() != null) {
            node.put("value", value.number());
        } else {
            node.putNull("value");
        }
        return node;
    }

    private static ObjectNode rendered(String text) {
        ObjectNode node = JSON.objectNode();
        node.put("raw", text);
        node.put("html", text);
        return node;
    }

    private static ObjectNode reactions(String url) {
        ObjectNode node = JSON.objectNode();
        node.put("url", url + "/reactions");
        node.put("total_count", 0);
        for (String kind :
                List.of("+1", "-1", "laugh", "hooray", "confused", "heart", "rocket", "eyes"))
            node.put(kind, 0);
        return node;
    }

    private static ObjectNode user(Read read, String login, String type) {
        String url = read.api() + "users/" + login;
        long id = Math.floorMod(login.toLowerCase(Locale.ROOT).hashCode(), 100_000_000) + 1L;
        ObjectNode node = JSON.objectNode();
        node.put("login", login);
        node.put("id", id);
        node.put("node_id", Board.nodeId(type.equals("User") ? "U" : "O", id));
        node.put("avatar_url", "https://avatars.githubusercontent.com/u/" + id + "?v=4");
        node.put("gravatar_id", "");
        node.put("url", url);
        node.put("html_url", WEB + login);
        node.put("followers_url", url + "/followers");
        node.put("following_url", url + "/following{/other_user}");
        node.put("gists_url", url + "/gists{/gist_id}");
        node.put("starred_url", url + "/starred{/owner}{/repo}");
        node.put("subscriptions_url", url + "/subscriptions");
        node.put("organizations_url", url + "/orgs");
        node.put("repos_url", url + "/repos");
        node.put("events_url", url + "/events{/privacy}");
        node.put("received_events_url", url + "/received_events");
        node.put("type", type);
        node.put("user_view_type", "public");
        node.put("site_admin", false);
        return node;
    }

    private static ObjectNode repository(Read read, Board.Repo repo) {
        String url = read.api() + "repos/" + repo.fullName();
        String web = WEB + repo.fullName();
        int open = 0;
        for (Board.Issue issue : read.view.board.issues.values())
            if (issue.repo == repo && issue.open) open++;
        ObjectNode node = JSON.objectNode();
        node.put("id", repo.databaseId);
        node.put("node_id", repo.id);
        node.put("name", repo.name);
        node.put("full_name", repo.fullName());
        node.put("private", true);
        node.set("owner", user(read, repo.owner, "Organization"));
        node.put("html_url", web);
        node.put("description", repo.name);
        node.put("fork", false);
        node.put("url", url);
        String[][] links = {
            {"forks_url", "/forks"},
            {"keys_url", "/keys{/key_id}"},
            {"collaborators_url", "/collaborators{/collaborator}"},
            {"teams_url", "/teams"},
            {"hooks_url", "/hooks"},
            {"issue_events_url", "/issues/events{/number}"},
            {"events_url", "/events"},
            {"assignees_url", "/assignees{/user}"},
            {"branches_url", "/branches{/branch}"},
            {"tags_url", "/tags"},
            {"blobs_url", "/git/blobs{/sha}"},
            {"git_tags_url", "/git/tags{/sha}"},
            {"git_refs_url", "/git/refs{/sha}"},
            {"trees_url", "/git/trees{/sha}"},
            {"statuses_url", "/statuses/{sha}"},
            {"languages_url", "/languages"},
            {"stargazers_url", "/stargazers"},
            {"contributors_url", "/contributors"},
            {"subscribers_url", "/subscribers"},
            {"subscription_url", "/subscription"},
            {"commits_url", "/commits{/sha}"},
            {"git_commits_url", "/git/commits{/sha}"},
            {"comments_url", "/comments{/number}"},
            {"issue_comment_url", "/issues/comments{/number}"},
            {"contents_url", "/contents/{+path}"},
            {"compare_url", "/compare/{base}...{head}"},
            {"merges_url", "/merges"},
            {"archive_url", "/{archive_format}{/ref}"},
            {"downloads_url", "/downloads"},
            {"issues_url", "/issues{/number}"},
            {"pulls_url", "/pulls{/number}"},
            {"milestones_url", "/milestones{/number}"},
            {"notifications_url", "/notifications{?since,all,participating}"},
            {"labels_url", "/labels{/name}"},
            {"releases_url", "/releases{/id}"},
            {"deployments_url", "/deployments"}
        };
        for (String[] link : links) node.put(link[0], url + link[1]);
        String at = BoardView.time(read.view.board.projectUpdatedAt);
        node.put("created_at", at);
        node.put("updated_at", at);
        node.put("pushed_at", at);
        node.put("git_url", "git://github.com/" + repo.fullName() + ".git");
        node.put("ssh_url", "git@github.com:" + repo.fullName() + ".git");
        node.put("clone_url", web + ".git");
        node.put("svn_url", web);
        node.putNull("homepage");
        node.put("size", 3);
        node.put("stargazers_count", 0);
        node.put("watchers_count", 0);
        node.putNull("language");
        node.put("has_issues", true);
        node.put("has_projects", true);
        node.put("has_wiki", false);
        node.put("has_pages", false);
        node.put("has_discussions", false);
        node.put("forks_count", 0);
        node.putNull("mirror_url");
        node.put("archived", false);
        node.put("disabled", false);
        node.put("open_issues_count", open);
        node.putNull("license");
        node.put("allow_forking", true);
        node.put("is_template", false);
        node.put("web_commit_signoff_required", false);
        node.put("has_pull_requests", true);
        node.put("pull_request_creation_policy", "all");
        node.putArray("topics");
        node.put("visibility", "private");
        node.put("forks", 0);
        node.put("open_issues", open);
        node.put("watchers", 0);
        node.put("default_branch", "main");
        ObjectNode permissions = node.putObject("permissions");
        for (String permission : List.of("admin", "maintain", "push", "triage", "pull"))
            permissions.put(permission, true);
        return node;
    }

    // Answers

    private static Reply notFound(String message) {
        ObjectNode body = JSON.objectNode();
        body.put("message", message);
        body.put("documentation_url", "https://docs.github.com/rest");
        body.put("status", "404");
        return Reply.json(404, body);
    }

    private static Reply invalid(String parameter) {
        ObjectNode body = JSON.objectNode();
        body.put("message", "Validation Failed");
        ObjectNode error = body.putArray("errors").addObject();
        error.put("field", parameter);
        error.put("code", "invalid");
        body.put("documentation_url", "https://docs.github.com/rest");
        body.put("status", "422");
        return Reply.json(422, body);
    }

    /**
     * A 200 with its strong entity tag, as GitHub's recorded tags are, or 304 with the tag and no
     * body when the request sent that tag back: as it is, in its weak form, in a list, or as {@code
     * *}. The tag is taken of the body with the API's base, which follows the request's {@code
     * Host}, left out, so the same page has the same tag under any host.
     */
    static Reply tagged(Request request, Reply reply) {
        if (reply.status() != 200) return reply;
        String body = new String(reply.body(), StandardCharsets.UTF_8);
        String tag =
                "\""
                        + sha256(body.replace(api(request), "/").getBytes(StandardCharsets.UTF_8))
                        + "\"";
        if (matches(request.header("If-None-Match"), tag))
            return Reply.empty(304, Map.of("ETag", tag));
        Map<String, String> headers = new LinkedHashMap<>(reply.headers());
        headers.put("ETag", tag);
        return new Reply(200, headers, reply.body());
    }

    /** Whether an {@code If-None-Match} names the tag, compared weakly as HTTP compares it. */
    private static boolean matches(@Nullable String sent, String tag) {
        if (sent == null) return false;
        for (String one : sent.split(",")) {
            String candidate = one.strip();
            if (candidate.equals("*")) return true;
            if (candidate.startsWith("W/")) candidate = candidate.substring(2);
            if (candidate.equals(tag)) return true;
        }
        return false;
    }

    /** The API's base as a request names it, by its {@code Host}. */
    private static String api(Request request) {
        String host = request.header("Host");
        return "http://" + (host == null ? "127.0.0.1" : host) + "/";
    }

    private static String sha256(byte[] body) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body));
        } catch (NoSuchAlgorithmException missing) {
            throw new IllegalStateException("Every JDK has SHA-256", missing);
        }
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    /** One REST read: its request, its path's parts and the board's lookups. */
    private record Read(Request request, BoardView view, Matcher path) {
        String group(int group) {
            String value = path.group(group);
            return value == null ? "" : value;
        }

        String parameter(String name, String fallback) {
            String value = request.parameter(name);
            return value == null || value.isBlank() ? fallback : value;
        }

        String api() {
            return RestReads.api(request);
        }

        Board.@Nullable Repo repo() {
            return view.board.repo(group(1), group(2));
        }

        Board.@Nullable Issue issue() {
            Board.Repo repo = repo();
            if (repo == null) return null;
            try {
                return view.issue(repo, Long.parseLong(group(3)));
            } catch (NumberFormatException tooLarge) {
                // A number too large for any issue names none.
                return null;
            }
        }

        int perPage() {
            try {
                return Math.clamp(
                        Integer.parseInt(parameter("per_page", Integer.toString(DEFAULT_PAGE))),
                        1,
                        MOST_PAGE);
            } catch (NumberFormatException unreadable) {
                return DEFAULT_PAGE;
            }
        }

        /**
         * A page of a list by {@code page} and {@code per_page}, with GitHub's {@code Link} header
         * naming the previous, next, last and first pages that exist, by the repository's id.
         */
        <T> Reply page(List<T> all, Function<T, JsonNode> write) {
            int perPage = perPage();
            int page;
            try {
                page = Math.max(1, Integer.parseInt(parameter("page", "1")));
            } catch (NumberFormatException unreadable) {
                page = 1;
            }
            int last = Math.max(1, (all.size() + perPage - 1) / perPage);
            ArrayNode body = JSON.arrayNode();
            long start = (long) (page - 1) * perPage;
            for (long index = start; index < Math.min(all.size(), start + perPage); index++)
                body.add(write.apply(all.get((int) index)));
            List<String> links = new ArrayList<>();
            if (page > 1) links.add(link(Math.min(page - 1, last), "prev"));
            if (page < last) {
                links.add(link(page + 1, "next"));
                links.add(link(last, "last"));
            }
            if (page > 1) links.add(link(1, "first"));
            Map<String, String> headers = new LinkedHashMap<>();
            if (!links.isEmpty()) headers.put("Link", String.join(", ", links));
            return Reply.json(200, body, headers);
        }

        private String link(int page, String relation) {
            Board.Repo repo = repo();
            String path = request.path();
            if (repo != null) path = path.replaceFirst(REPO, "/repositories/" + repo.databaseId);
            StringBuilder link = new StringBuilder("<").append(api()).append(path.substring(1));
            char separator = '?';
            for (Map.Entry<String, List<String>> parameter :
                    new TreeMap<>(request.query()).entrySet()) {
                if (parameter.getKey().equals("page")) continue;
                for (String value : parameter.getValue()) {
                    link.append(separator)
                            .append(encode(parameter.getKey()))
                            .append('=')
                            .append(encode(value));
                    separator = '&';
                }
            }
            return link.append(separator)
                    .append("page=")
                    .append(page)
                    .append(">; rel=\"")
                    .append(relation)
                    .append('"')
                    .toString();
        }
    }

    @FunctionalInterface
    private interface Handler {
        Reply answer(Read read);
    }

    /** Answers the GET requests of one path template. */
    private record RestRoute(String template, Pattern pattern, Handler handler) implements Route {
        RestRoute(String template, String pattern, Handler handler) {
            this(template, Pattern.compile(pattern), handler);
        }

        @Override
        public @Nullable String kind(Request request) {
            return !request.graphQl()
                            && request.method().equals("GET")
                            && pattern.matcher(request.path()).matches()
                    ? "GET " + template
                    : null;
        }

        @Override
        public Reply answer(Request request, Board board) {
            Matcher path = pattern.matcher(request.path());
            if (!path.matches()) throw new IllegalStateException("Asked for another path");
            return tagged(request, handler.answer(new Read(request, new BoardView(board), path)));
        }
    }
}
