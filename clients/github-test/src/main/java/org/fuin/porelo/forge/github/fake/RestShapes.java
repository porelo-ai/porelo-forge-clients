package org.fuin.porelo.forge.github.fake;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Locale;

/**
 * The one REST rendering of an issue, a user, a label, an issue type, a comment and a repository,
 * which the reads and the writes both answer, so a read of an issue and a write's answer for it are
 * the same. Each follows GitHub's recordings of {@code issue}, {@code issues}, {@code createIssue},
 * {@code updateIssue}, {@code addBlockedBy}, {@code subIssues}, {@code labels}, {@code
 * createLabel}, {@code issueComments} and {@code createIssueComment}. Every API URL starts with the
 * base the request was sent to, as {@link #api(Request)} reads it from its {@code Host}.
 */
final class RestShapes {
    private static final JsonNodeFactory JSON = JsonNodeFactory.instance;
    static final String WEB = "https://github.com/";

    private RestShapes() {}

    /**
     * The API's base as a request names it, by its {@code Host}, so every URL the fake writes leads
     * back to it.
     */
    static String api(Request request) {
        String host = request.header("Host");
        return "http://" + (host == null ? "127.0.0.1" : host) + "/";
    }

    /** An issue's API URL. */
    static String issueUrl(String api, Board.Issue issue) {
        return api + "repos/" + issue.repo.fullName() + "/issues/" + issue.number;
    }

    /** A label's API URL, its name escaped as GitHub escapes it. */
    static String labelUrl(String api, Board.Repo repo, Board.Label label) {
        return api
                + "repos/"
                + repo.fullName()
                + "/labels/"
                + URLEncoder.encode(label.name, StandardCharsets.UTF_8).replace("+", "%20");
    }

    /**
     * An issue as REST answers it. An issue read or written for itself, as {@code issue}, {@code
     * issues}, {@code createIssue} and {@code updateIssue} record it, carries {@code closed_by}; an
     * issue answered as related to another, a sub-issue, parent, blocker or project item's content,
     * and the answers of the sub-issue and blocker writes, as {@code subIssues}, {@code
     * parentIssue}, {@code blocking}, {@code addBlockedBy} and {@code addSubIssue} record them,
     * carries its {@code repository} instead.
     */
    static ObjectNode issue(BoardView view, String api, Board.Issue issue, boolean related) {
        String url = issueUrl(api, issue);
        ObjectNode node = JSON.objectNode();
        node.put("url", url);
        node.put("repository_url", api + "repos/" + issue.repo.fullName());
        node.put("labels_url", url + "/labels{/name}");
        node.put("comments_url", url + "/comments");
        node.put("events_url", url + "/events");
        node.put("html_url", WEB + issue.repo.fullName() + "/issues/" + issue.number);
        node.put("id", issue.databaseId);
        node.put("node_id", issue.id);
        node.put("number", issue.number);
        node.put("title", issue.title);
        // No recording holds an issue without its author; GitHub's ghost account is not modelled.
        if (issue.author == null) node.putNull("user");
        else node.set("user", user(api, issue.author, "User"));
        ArrayNode labels = node.putArray("labels");
        for (Board.Label label : BoardView.labels(issue)) labels.add(label(api, issue.repo, label));
        node.put("state", issue.open ? "open" : "closed");
        node.put("locked", false);
        // The recordings hold assignees alone, no single assignee beside them.
        ArrayNode assignees = node.putArray("assignees");
        for (String login : issue.assignees) assignees.add(user(api, login, "User"));
        node.putNull("milestone");
        node.put("comments", issue.comments.size());
        node.put("created_at", BoardView.time(issue.createdAt));
        node.put("updated_at", BoardView.time(issue.updatedAt));
        // No recording holds a REST issue reopened; the board keeps when it was last closed, and
        // so does this answer.
        if (issue.closedAt == null) node.putNull("closed_at");
        else node.put("closed_at", BoardView.time(issue.closedAt));
        node.put("author_association", issue.authorAssociation);
        ArrayNode fieldValues = node.putArray("issue_field_values");
        for (Board.IssueFieldValue value : issue.fieldValues.values()) {
            Board.IssueField field = view.board.issueField(value.fieldId());
            if (field != null) fieldValues.add(issueFieldValue(field, value));
        }
        if (issue.issueType == null) node.putNull("type");
        else node.set("type", issueType(issue.issueType, issue.createdAt));
        // Every issue recorded, read or written, carries this status, and only Backlog.
        ObjectNode status = node.putObject("status");
        status.put("id", 2);
        status.put("name", "Backlog");
        status.put("category", "backlog");
        node.putNull("active_lock_reason");
        List<Board.Issue> subs = view.issues(issue.subIssues);
        int completed = 0;
        for (Board.Issue sub : subs) if (!sub.open) completed++;
        ObjectNode summary = node.putObject("sub_issues_summary");
        summary.put("total", subs.size());
        summary.put("completed", completed);
        // Every recording answers 0 here; none shows how GitHub rounds a share in between, so the
        // whole percent is cut, as integer division does.
        summary.put("percent_completed", subs.isEmpty() ? 0 : completed * 100 / subs.size());
        Board.Issue parent = view.issue(issue.parentId);
        if (parent != null) node.put("parent_issue_url", issueUrl(api, parent));
        // No recording holds a closed blocker; blocked_by counts the open ones, total_blocked_by
        // all of them, as their names say.
        List<Board.Issue> blockers = view.issues(issue.blockedBy);
        List<Board.Issue> blocked = view.blocking(issue);
        ObjectNode dependencies = node.putObject("issue_dependencies_summary");
        dependencies.put("blocked_by", blockers.stream().filter(other -> other.open).count());
        dependencies.put("total_blocked_by", blockers.size());
        dependencies.put("blocking", blocked.stream().filter(other -> other.open).count());
        dependencies.put("total_blocking", blocked.size());
        if (related) node.set("repository", repository(view, api, issue.repo));
        node.put("body", issue.body);
        if (!related) {
            // No recording holds a closed issue's closed_by; the board keeps no closer, so its
            // author stands for it.
            if (issue.open || issue.author == null) node.putNull("closed_by");
            else node.set("closed_by", user(api, issue.author, "User"));
        }
        node.set("reactions", reactions(url));
        node.put("timeline_url", url + "/timeline");
        node.putNull("performed_via_github_app");
        if (issue.stateReason == null) node.putNull("state_reason");
        else node.put("state_reason", issue.stateReason.toLowerCase(Locale.ROOT));
        node.putNull("pinned_comment");
        return node;
    }

    /**
     * An issue type as {@code issue} records it, with its colour and times. Its id is the one the
     * fake's GraphQL takes for it, {@link BoardWrites#issueTypeId}, as GitHub's REST {@code
     * node_id} is the GraphQL id; no recording decides the rest, so the type's times are its
     * issue's.
     */
    static ObjectNode issueType(String name, Instant at) {
        ObjectNode type = JSON.objectNode();
        long id = BoardWrites.ISSUE_TYPES.indexOf(name) + 1L;
        type.put("id", id);
        type.put("node_id", BoardWrites.issueTypeId(name));
        type.put("name", name);
        type.put("description", "Issues of the kind " + name);
        type.put(
                "color",
                switch (name) {
                    case "Bug" -> "red";
                    case "Feature" -> "blue";
                    case "Story" -> "green";
                    default -> "yellow";
                });
        type.put("created_at", BoardView.time(at));
        type.put("updated_at", BoardView.time(at));
        type.put("is_enabled", true);
        return type;
    }

    /**
     * An issue's value of an organization's issue field, as {@code updateIssue} records it: a
     * select value names its option's id as its value and the option beside it; another value is
     * its text or number, which no recording shows.
     */
    static ObjectNode issueFieldValue(Board.IssueField field, Board.IssueFieldValue value) {
        ObjectNode node = JSON.objectNode();
        node.put("issue_field_id", field.id);
        node.put("node_id", value.nodeId());
        node.put("data_type", field.dataType);
        node.put("issue_field_name", field.name);
        Board.IssueFieldOption option = value.option();
        if (option != null) {
            node.put("value", option.id());
            ObjectNode chosen = node.putObject("single_select_option");
            chosen.put("id", option.id());
            chosen.put("name", option.name());
            chosen.put("color", option.color());
        } else if (value.number() != null) {
            node.put("value", value.number());
        } else {
            node.put("value", value.text());
        }
        return node;
    }

    /**
     * An organization's issue field as {@code issueFields} records it, a select field with its
     * options. No recording decides its times; they are the board's, as its repositories' are.
     */
    static ObjectNode issueField(Board.IssueField field, Instant at) {
        ObjectNode node = JSON.objectNode();
        node.put("id", field.id);
        node.put("node_id", field.nodeId);
        node.put("name", field.name);
        if (field.description == null) node.putNull("description");
        else node.put("description", field.description);
        node.put("data_type", field.dataType);
        node.put("created_at", BoardView.time(at));
        node.put("updated_at", BoardView.time(at));
        node.put("visibility", "organization_members_only");
        if (field.dataType.endsWith("_select")) {
            ArrayNode options = node.putArray("options");
            for (Board.IssueFieldOption option : field.options) {
                ObjectNode written = options.addObject();
                written.put("id", option.id());
                written.put("name", option.name());
                if (option.description() == null) written.putNull("description");
                else written.put("description", option.description());
                written.put("color", option.color());
                written.put("priority", option.priority());
                written.put("created_at", BoardView.time(at));
                written.put("updated_at", BoardView.time(at));
            }
        }
        return node;
    }

    /** A label as {@code labels} and {@code createLabel} record it. */
    static ObjectNode label(String api, Board.Repo repo, Board.Label label) {
        ObjectNode node = JSON.objectNode();
        node.put("id", label.databaseId);
        node.put("node_id", label.id);
        node.put("url", labelUrl(api, repo, label));
        node.put("name", label.name);
        node.put("color", label.color);
        node.put("default", false);
        if (label.description == null) node.putNull("description");
        else node.put("description", label.description);
        node.putNull("archived_at");
        node.putNull("archived_by");
        return node;
    }

    /** A comment's API URL. */
    static String commentUrl(String api, Board.Issue issue, Board.Comment comment) {
        return api + "repos/" + issue.repo.fullName() + "/issues/comments/" + comment.databaseId();
    }

    /**
     * A comment as {@code issueComments} records it; one just made, as {@code createIssueComment}
     * records it, also carries {@code pin}.
     */
    static ObjectNode comment(String api, Board.Issue issue, Board.Comment comment, boolean made) {
        String url = commentUrl(api, issue, comment);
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
        node.put("issue_url", issueUrl(api, issue));
        node.put("id", comment.databaseId());
        node.put("node_id", comment.id());
        node.set("user", user(api, comment.author(), "User"));
        // The board keeps no edits, so a comment changed last when it was made.
        node.put("created_at", BoardView.time(comment.createdAt()));
        node.put("updated_at", BoardView.time(comment.createdAt()));
        node.put("body", comment.body());
        node.put("author_association", "MEMBER");
        node.set("reactions", reactions(url));
        node.putNull("performed_via_github_app");
        node.putNull("minimized");
        if (made) node.putNull("pin");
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

    /**
     * An account, a {@code User} or an {@code Organization}. Its id is drawn from its login, the
     * same for every answer; the recordings' ids are replaced, so none decides it.
     */
    static ObjectNode user(String api, String login, String type) {
        String url = api + "users/" + login;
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

    /** A repository as a related issue carries it. */
    static ObjectNode repository(BoardView view, String api, Board.Repo repo) {
        String url = api + "repos/" + repo.fullName();
        String web = WEB + repo.fullName();
        int open = 0;
        for (Board.Issue issue : view.board.issues.values())
            if (issue.repo == repo && issue.open) open++;
        ObjectNode node = JSON.objectNode();
        node.put("id", repo.databaseId);
        node.put("node_id", repo.id);
        node.put("name", repo.name);
        node.put("full_name", repo.fullName());
        node.put("private", true);
        node.set("owner", user(api, repo.owner, "Organization"));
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
        String at = BoardView.time(view.board.createdAt);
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
}
