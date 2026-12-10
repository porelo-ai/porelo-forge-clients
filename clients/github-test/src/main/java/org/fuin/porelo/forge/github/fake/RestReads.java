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
 * The REST reads of the board's issues, labels, comments, project items and organization issue
 * fields, each answered in the shape GitHub's recorded answer to the same path has. Every 200
 * carries a strong entity tag of its body, and a request that sends that tag back gets 304 without
 * a body.
 */
final class RestReads {
    private static final JsonNodeFactory JSON = JsonNodeFactory.instance;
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
                        "/orgs/{org}/issue-fields",
                        "^/orgs/([^/]+)/issue-fields$",
                        RestReads::issueFields),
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
        return read.page(selected, issue -> issue(read, issue, false));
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
        return Reply.json(200, issue(read, issue, false));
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
        return read.page(
                selected, comment -> RestShapes.comment(read.api(), issue, comment, false));
    }

    private static Reply related(Read read, Function<Board.Issue, List<Board.Issue>> list) {
        Board.Issue issue = read.issue();
        if (issue == null) return notFound("Not Found");
        return read.page(list.apply(issue), related -> issue(read, related, true));
    }

    private static Reply parent(Read read) {
        Board.Issue issue = read.issue();
        if (issue == null) return notFound("Not Found");
        Board.Issue parent = read.view.issue(issue.parentId);
        if (parent == null) return notFound("No parent issue found");
        return Reply.json(200, issue(read, parent, true));
    }

    private static Reply labels(Read read) {
        Board.Repo repo = read.repo();
        if (repo == null) return notFound("Not Found");
        return read.page(
                new ArrayList<>(repo.labels.values()),
                label -> RestShapes.label(read.api(), repo, label));
    }

    /** The organization's issue fields, all at once and unpaged, as GitHub answers them. */
    private static Reply issueFields(Read read) {
        Board board = read.view.board;
        if (!read.group(1).equalsIgnoreCase(board.org)) return notFound("Not Found");
        ArrayNode body = JSON.arrayNode();
        for (Board.IssueField field : board.issueFields)
            body.add(RestShapes.issueField(field, board.createdAt));
        return Reply.json(200, body);
    }

    private static Reply projectItems(Read read) {
        Board board = read.view.board;
        if (!read.group(1).equalsIgnoreCase(board.org)
                || !read.group(2).equals(Integer.toString(board.projectNumber)))
            return notFound("Not Found");
        List<Board.Item> selection = GraphQlReads.selection(read.view, null);
        int perPage = read.perPage();
        String after = read.request.parameter("after");
        int start = BoardView.itemsBefore(board, selection, after);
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

    private static ObjectNode issue(Read read, Board.Issue issue, boolean related) {
        return RestShapes.issue(read.view, read.api(), issue, related);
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
            node.set("content", issue(read, issue, true));
        } else {
            ObjectNode draft = node.putObject("content");
            draft.put("id", item.databaseId);
            draft.put("node_id", Board.nodeId("DI", item.databaseId));
            draft.put("title", "Draft " + item.databaseId);
            draft.putNull("body");
            draft.set("user", RestShapes.user(read.api(), creator, "User"));
            draft.put("created_at", BoardView.time(created));
            draft.put("updated_at", BoardView.time(item.updatedAt));
        }
        node.set("creator", RestShapes.user(read.api(), creator, "User"));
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
                        + sha256(
                                body.replace(RestShapes.api(request), "/")
                                        .getBytes(StandardCharsets.UTF_8))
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
            return RestShapes.api(request);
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
