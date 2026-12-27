package org.fuin.porelo.forge.github.fake;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeType;
import java.io.IOException;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/**
 * Sends every request GitHub's recordings hold to the fake, on a board that holds what the request
 * names, and compares the structure of the fake's answer with GitHub's: the same keys at every
 * level, the same JSON types, an array by its first element, an error by its keys, its {@code type}
 * and the form of its {@code path}.
 */
class RecordingStructureTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    /** The client module's recordings, read where they are written, so a new one counts at once. */
    static final Path RECORDINGS =
            Path.of("../github/src/test/resources/org/fuin/porelo/forge/github/recordings");

    /** An item id GitHub does not know, as the issue recorder sends it. */
    private static final String UNKNOWN_ITEM = "PVTI_lADOAAAAAM4AAAAAzgAAAAA";

    /**
     * The recordings whose call no route of the fake answers: pull requests, reviews, checks,
     * builds, keys, accounts, repositories, forks and what GitHub says of itself, which a board
     * does not model. A route added for one of them fails this test until it leaves the list and
     * its answer is compared.
     */
    static final Set<String> NOT_SERVED =
            Set.of(
                    "absent-branch",
                    "account-github",
                    "account-refused-github",
                    "action-required",
                    "addDeployKey",
                    "addKey",
                    "addSigningKey",
                    "cancelled",
                    "checkRuns",
                    "closePull",
                    "comments-cut-off",
                    "comments-held-bidi",
                    "comments-held-zero-width",
                    "comments-lines",
                    "comments-outside-profile",
                    "comments-pending",
                    "commits",
                    "compare",
                    "createCheckRun",
                    "createPull",
                    "createRepository",
                    "createReview",
                    "createReviewComment",
                    "credential-refused",
                    "deleteDeployKey",
                    "deleteIssueComment",
                    "deleteKey",
                    "deleteReviewComment",
                    "deleteSigningKey",
                    "deployKeys",
                    "downloadPageAttachment",
                    "failed",
                    "failed-tests",
                    "fork",
                    "forkAgain",
                    "forkAgainSameName",
                    "forkContentsWhileCopying",
                    "forks",
                    "head",
                    "installationRepositories",
                    "jobLogs",
                    "jobs",
                    "keys",
                    "log-tail",
                    "logs-all",
                    "logs-failure",
                    "logs-none",
                    "many-jobs",
                    "many-runs",
                    "membership",
                    "mergeCommit",
                    "mergeCommitOpen",
                    "meta",
                    "no-build",
                    "no-repository",
                    "orgMembership",
                    "outdatedComments",
                    "outdatedCommentsReplied",
                    "outdatedThreadResolved",
                    "outdatedThreads",
                    "ownKeys",
                    "ownSigningKeys",
                    "passed",
                    "permission",
                    "plainKeys",
                    "post-line",
                    "post-lost-answer",
                    "post-mention",
                    "primary-rate-limited",
                    "profile",
                    "pull",
                    "pull-request-open-github",
                    "pull-request-opened-github",
                    "pull-request-refused-github",
                    "pullCommits",
                    "pulls",
                    "pullsDefaultOrder",
                    "pullsOfHead",
                    "queued",
                    "rate-limited",
                    "ref",
                    "refusedPermissions",
                    "replyOutdated",
                    "replyReviewComment",
                    "repository",
                    "resolve-already-resolved",
                    "resolve-lost-answer",
                    "resolve-open",
                    "resolve-unknown-complete",
                    "resolve-unknown-partial",
                    "resolveOutdated",
                    "resolveReviewThread",
                    "resolveReviewThreadRefused",
                    "reviewComments",
                    "reviewCommentsFirstPage",
                    "reviewCommentsLastPage",
                    "reviewCommentsOf",
                    "reviewThread",
                    "reviewThreads",
                    "reviews",
                    "running",
                    "runs",
                    "scopes",
                    "shared-logs",
                    "signingKeys",
                    "status",
                    "threadComments",
                    "token-error",
                    "token-redirect",
                    "token-refused",
                    "triggers",
                    "unreachable",
                    "unresolveReviewThread",
                    "updateCheckRun",
                    "updateIssueComment",
                    "updateReviewComment",
                    "uploadAttachment",
                    "user",
                    "userRepositories");

    /**
     * Differences that come and go from one recording to the next, each by recording and JSON path,
     * with its reason: they may occur, and need not.
     */
    static final Map<String, String> ACCEPTED_AT_TIMES =
            Map.ofEntries(
                    Map.entry(
                            "issues $[0].type: recorded object, fake null",
                            "the state, not the shape: the run's two new issues were changed within"
                                    + " seconds of each other and GitHub lists either first; one is"
                                    + " typed, the board's first issue is not"),
                    Map.entry(
                            "issuesIfChanged $[0].type: recorded object, fake null",
                            "the state, not the shape: as issues"),
                    Map.entry(
                            "issues $[0].issue_field_values: empty in the fake only",
                            "the state, not the shape: the typed one of the two new issues also holds"
                                    + " Priority, and GitHub lists either first"),
                    Map.entry(
                            "issuesIfChanged $[0].issue_field_values: empty in the fake only",
                            "the state, not the shape: as issues"));

    /**
     * Differences the fake keeps on purpose, each by recording and JSON path, with its reason.
     * Nothing else may differ.
     */
    static final Map<String, String> ACCEPTED =
            Map.ofEntries(
                    Map.entry(
                            "downloadAttachment $.body_html: missing in the fake",
                            "the stand-in serves no attachments, so it shows no text as HTML"),
                    Map.entry(
                            "downloadAttachment $.body: not in the recording",
                            "as body_html: the stand-in answers with the Markdown"),
                    Map.entry(
                            "issueBoardByNumber $.data.r0.i0.stateReason: recorded string, fake null",
                            "the state, not the shape: GitHub's issue was closed and reopened before this"
                                    + " read, the board's never was; a reopened issue reads REOPENED there"),
                    Map.entry(
                            "issueBoardByNumber $.data.r0.i2.stateReason: recorded string, fake null",
                            "the state, not the shape: as the first issue, closed and reopened before"),
                    Map.entry(
                            "issueBoardByNumber $.data.r1.i1.parent: recorded null, fake object",
                            "the state, not the shape: the other repository's issue had left its parent"
                                    + " before this read, on the board it is a sub-issue for the reads"
                                    + " of sub-issues"),
                    Map.entry(
                            "issues $[0].parent_issue_url: not in the recording",
                            "the state, not the shape: GitHub sends parent_issue_url only for a sub-issue,"
                                    + " as subIssues.json shows, and the issues were listed before one was"
                                    + " made a sub-issue"),
                    Map.entry(
                            "issuesIfChanged $[0].parent_issue_url: not in the recording",
                            "the state, not the shape: as issues"),
                    Map.entry(
                            "changeIssuesReadBack $.data.a0.projectV2Item.content.stateReason: recorded string, fake null",
                            "the state, not the shape: GitHub's issue was closed and reopened before this read, the board's never was"),
                    Map.entry(
                            "changeIssuesReadBack $.data.a0.projectV2Item.content.parent: recorded object, fake null",
                            "the state, not the shape: GitHub's item was a sub-issue from earlier steps, the board's is not"),
                    Map.entry(
                            "changeIssuesReadBack $.data.a1.issue.projectItems.nodes[0].content.blockedBy.nodes: empty in the fake only",
                            "the state, not the shape: the issue GitHub closed had blockers from earlier steps, the board's has none"),
                    Map.entry(
                            "changeIssuesReadBack $.data.a1.issue.projectItems.nodes[0].content.issueType: recorded object, fake null",
                            "the state, not the shape: GitHub's issue was typed in an earlier step, the board's is not"),
                    Map.entry(
                            "changeIssuesReadBack $.data.a1.issue.projectItems.nodes[0].content.subIssues.nodes: empty in the fake only",
                            "the state, not the shape: the issue GitHub closed had sub-issues from earlier steps, the board's has none"),
                    Map.entry(
                            "changeIssuesReadBack $.data.a2.issue.projectItems.nodes[0].content.parent: recorded object, fake null",
                            "the state, not the shape: as the first part's parent"),
                    Map.entry(
                            "changeIssuesReadBack $.data.a2.issue.projectItems.nodes[0].content.stateReason: recorded string, fake null",
                            "the state, not the shape: GitHub's issue was closed and reopened before this read, the board's never was"),
                    Map.entry(
                            "issueBoardByNumber $.data.r0.i2.closedAt: recorded string, fake null",
                            "the state, not the shape: GitHub's issue was closed before, so it keeps the time, the board's never was"),
                    Map.entry(
                            "issueBoardByNumber $.data.r1.i1.projectItems.nodes: empty in the fake only",
                            "the state, not the shape: the other repository's issue was put on GitHub's board by its parent's automation, the board's is not on it"));

    /**
     * Lists empty on one side only, by the field's last name and the side that is empty, with the
     * reason; each must still occur, so none stays listed past its reason. Nothing else may be.
     */
    static final Map<String, String> EMPTY_ON_ONE_SIDE =
            Map.of(
                    "labels: empty in the recording only",
                    "the state, not the shape: the recorded issues carry no label, the board's do;"
                            + " labels' shape is compared where a recording holds some",
                    "labels.nodes: empty in the recording only",
                    "the state, not the shape: as labels",
                    "issueFieldValues.nodes: empty in the fake only",
                    "the state, not the shape: changeIssuesReadBack's issues are made from their"
                            + " ids alone, without the Priority GitHub's first issue was made with;"
                            + " the values' shape is compared where the board's issue holds one",
                    "projectItems.nodes: empty in the recording only",
                    "the state, not the shape: the recorded issue was off the board, the board's is"
                            + " on it",
                    "timelineItems.nodes: empty in the fake only",
                    "the state, not the shape: the board's item has no status change before this"
                            + " read, GitHub's had one");

    private static @org.jspecify.annotations.Nullable String emptyOnOneSide(String difference) {
        for (String accepted : EMPTY_ON_ONE_SIDE.keySet())
            if (difference.endsWith("." + accepted)) return accepted;
        return null;
    }

    /**
     * The verb of each recorded REST write, as the client module's recorders send it; a recording
     * holds its target and body but not its verb, and every other REST call is a GET.
     */
    static final Map<String, String> WRITES =
            Map.ofEntries(
                    Map.entry("createIssue", "POST"),
                    Map.entry("uploadAttachment", "POST"),
                    Map.entry("updateIssue", "PATCH"),
                    Map.entry("addSubIssue", "POST"),
                    Map.entry("addCrossSubIssue", "POST"),
                    Map.entry("reprioritizeSubIssue", "PATCH"),
                    Map.entry("removeSubIssue", "DELETE"),
                    Map.entry("addBlockedBy", "POST"),
                    Map.entry("addCrossBlockedBy", "POST"),
                    Map.entry("removeBlockedBy", "DELETE"),
                    Map.entry("refusedPermissions", "POST"),
                    Map.entry("createLabel", "POST"),
                    Map.entry("updateLabel", "PATCH"),
                    Map.entry("deleteLabel", "DELETE"),
                    Map.entry("addDeployKey", "POST"),
                    Map.entry("deleteDeployKey", "DELETE"),
                    Map.entry("fork", "POST"),
                    Map.entry("forkAgain", "POST"),
                    Map.entry("forkAgainSameName", "POST"),
                    Map.entry("closePull", "PATCH"),
                    Map.entry("createPull", "POST"),
                    Map.entry("createReview", "POST"),
                    Map.entry("createReviewComment", "POST"),
                    Map.entry("replyOutdated", "POST"),
                    Map.entry("updateReviewComment", "PATCH"),
                    Map.entry("createIssueComment", "POST"),
                    Map.entry("updateIssueComment", "PATCH"),
                    Map.entry("createCheckRun", "POST"),
                    Map.entry("updateCheckRun", "PATCH"),
                    Map.entry("addKey", "POST"),
                    Map.entry("addSigningKey", "POST"),
                    Map.entry("createRepository", "POST"),
                    Map.entry("deleteIssueComment", "DELETE"),
                    Map.entry("deleteReviewComment", "DELETE"),
                    Map.entry("deleteKey", "DELETE"),
                    Map.entry("deleteSigningKey", "DELETE"));

    /**
     * The recordings that hold GitHub's answer but not the request it answered, so there is nothing
     * to send: the board writes of several kinds in one mutation, recorded by hand.
     */
    static final Set<String> WITHOUT_REQUEST =
            Set.of(
                    "changeItemsBlankTitle",
                    "changeItemsBlockers",
                    "changeItemsBoardKinds",
                    "changeItemsIssueKinds",
                    "changeItemsKindsRefused",
                    "changeItemsNotValid",
                    "changeItemsSubs",
                    "changeItemsSubsRemoved",
                    "changeItemsTextsAndValues");

    /** The recordings another test compares, since one request alone does not show them. */
    static final Set<String> COMPARED_ELSEWHERE =
            Set.of(
                    // A sequence of reads, a removal and an add; ItemPageTagsTest replays it.
                    "projectItemsPageTags",
                    // A cursor read before and after its item was removed; ItemPageTagsTest too.
                    "projectItemsCursorGone");

    // Prevents the fake from answering a recorded call with other keys, other JSON types or
    // another error shape than GitHub, and a new route from going uncompared.
    @Test
    void everyServedRecordingHasGitHubsStructure() throws Exception {
        assertThat(RECORDINGS).as("the client module's recordings").isDirectory();
        List<String> differences = new ArrayList<>();
        Set<String> unserved = new TreeSet<>();
        Set<String> compared = new TreeSet<>();
        List<Path> files;
        try (Stream<Path> listed = Files.list(RECORDINGS)) {
            files = listed.filter(p -> p.toString().endsWith(".json")).sorted().toList();
        }
        for (Path file : files) {
            String name = file.getFileName().toString().replaceFirst("\\.json$", "");
            if (COMPARED_ELSEWHERE.contains(name)) continue;
            JsonNode recording = JSON.readTree(file.toFile());
            if (WITHOUT_REQUEST.contains(name)) {
                assertThat(recording.has("request_body") || recording.has("exchanges"))
                        .as("%s holds no request", name)
                        .isFalse();
                continue;
            }
            Exchange sent = exchange(name, recording);
            Board board = RecordedBoard.of(recording, sent);
            try (FakeGitHub github = FakeGitHub.start(board, CostModel.measured())) {
                HttpResponse<String> answer = send(github, board, recording, sent);
                if (answer.statusCode() == 501) {
                    unserved.add(name);
                    continue;
                }
                compared.add(name);
                differences.addAll(compare(name, sent, answer));
            }
        }
        assertThat(differences)
                .as("every accepted difference still occurs, so none stays listed past its reason")
                .containsAll(ACCEPTED.keySet());
        differences.removeIf(
                difference ->
                        ACCEPTED.containsKey(difference)
                                || ACCEPTED_AT_TIMES.containsKey(difference));
        Set<String> emptiesSeen = new TreeSet<>();
        differences.removeIf(
                difference -> {
                    String accepted = emptyOnOneSide(difference);
                    if (accepted == null) return false;
                    emptiesSeen.add(accepted);
                    return true;
                });
        assertThat(emptiesSeen)
                .as("every list accepted as empty on one side still is somewhere")
                .isEqualTo(new TreeSet<>(EMPTY_ON_ONE_SIDE.keySet()));
        assertThat(unserved)
                .as("the recordings the fake does not serve, as listed; compared were %s", compared)
                .isEqualTo(new TreeSet<>(NOT_SERVED));
        assertThat(differences).as("the fake's answers differ from GitHub's").isEmpty();
    }

    /** What a recording sent and what GitHub answered. */
    record Exchange(
            String name,
            String method,
            String uri,
            @Nullable JsonNode body,
            int status,
            String answer) {}

    /** The recording's first request: its verb, target and body, and GitHub's answer to it. */
    static Exchange exchange(String name, JsonNode recording) {
        JsonNode first = recording;
        if (!recording.has("request_uri") && recording.path("exchanges").isArray())
            first = recording.path("exchanges").path(0);
        String uri = first.path("request_uri").asText();
        String method = first.path("method").asText("");
        if (method.isEmpty()) {
            method = uri.equals("/graphql") ? "POST" : WRITES.getOrDefault(name, "GET");
        }
        JsonNode body = recording.path("request_body");
        if (BUILT_BODIES.contains(name)) body = builtBody(name, recording.path("context"));
        return new Exchange(
                name,
                method,
                uri,
                body.isObject() && !body.isEmpty() ? body : null,
                first.path("status").asInt(),
                first.path("body").asText(""));
    }

    /**
     * The REST writes whose body the client builds itself from ids, which the issue recorder keeps
     * out of the recording; {@link #builtBody} makes it again from the recording's context.
     */
    static final Set<String> BUILT_BODIES =
            Set.of(
                    "addSubIssue",
                    "addCrossSubIssue",
                    "reprioritizeSubIssue",
                    "removeSubIssue",
                    "addBlockedBy",
                    "addCrossBlockedBy");

    /** The body the client sends for one of {@link #BUILT_BODIES}, as its recorder called it. */
    static JsonNode builtBody(String name, JsonNode c) {
        long sub = c.path("subIssueId").asLong();
        long third = c.path("thirdIssueId").asLong();
        var body = JSON.createObjectNode();
        switch (name) {
            case "addSubIssue" -> body.put("sub_issue_id", sub).put("replace_parent", false);
            case "addCrossSubIssue" -> body.put("sub_issue_id", third).put("replace_parent", false);
            case "reprioritizeSubIssue" -> body.put("sub_issue_id", sub).put("after_id", third);
            case "removeSubIssue" -> body.put("sub_issue_id", third);
            case "addBlockedBy" -> body.put("issue_id", sub);
            case "addCrossBlockedBy" -> body.put("issue_id", third);
            default -> throw new IllegalArgumentException(name);
        }
        return body;
    }

    private static final HttpClient HTTP =
            HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();

    /**
     * Sends the request with the board's project id in place of the recorded one; a recorded 304 is
     * asked for with the tag the fake itself answered first.
     */
    static HttpResponse<String> send(
            FakeGitHub github, Board board, JsonNode recording, Exchange sent)
            throws IOException, InterruptedException {
        String body = sent.body() == null ? "" : sent.body().toString();
        for (String project : RecordedBoard.projectIds(recording, sent))
            body = body.replace(project, board.projectId());
        HttpResponse<String> answer = send(github, sent.method(), sent.uri(), body, null);
        if (sent.status() == 304 && answer.statusCode() == 200)
            answer =
                    send(
                            github,
                            sent.method(),
                            sent.uri(),
                            body,
                            answer.headers().firstValue("ETag").orElse(null));
        return answer;
    }

    static HttpResponse<String> send(
            FakeGitHub github, String method, String uri, String body, @Nullable String tag)
            throws IOException, InterruptedException {
        URI target = github.base().resolve(uri.startsWith("/") ? uri.substring(1) : uri);
        HttpRequest.Builder request =
                HttpRequest.newBuilder(target)
                        .header("Authorization", "Bearer synthetic-access-token")
                        .header("Content-Type", "application/json");
        if (tag != null) request.header("If-None-Match", tag);
        if (body.isEmpty()) request.method(method, HttpRequest.BodyPublishers.noBody());
        else request.method(method, HttpRequest.BodyPublishers.ofString(body));
        return HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    /** Every difference of the fake's answer from the recorded one, as {@code name path: what}. */
    static List<String> compare(String name, Exchange sent, HttpResponse<String> answer)
            throws IOException {
        List<String> differences = new ArrayList<>();
        if (answer.statusCode() != sent.status()) {
            differences.add(
                    name
                            + " status: recorded "
                            + sent.status()
                            + ", fake "
                            + answer.statusCode()
                            + " "
                            + abbreviated(answer.body()));
            return differences;
        }
        if (sent.answer().isBlank() && answer.body().isBlank()) return differences;
        if (sent.answer().isBlank() || answer.body().isBlank()) {
            differences.add(
                    name
                            + " body: recorded "
                            + (sent.answer().isBlank() ? "none" : "one")
                            + ", fake "
                            + (answer.body().isBlank() ? "none" : "one"));
            return differences;
        }
        structure(
                name, "$", JSON.readTree(sent.answer()), JSON.readTree(answer.body()), differences);
        return differences;
    }

    private static String abbreviated(String body) {
        return body.length() > 300 ? body.substring(0, 300) + "..." : body;
    }

    /** The JSON type of a node, numbers of any kind as one. */
    static String type(JsonNode node) {
        JsonNodeType type = node.getNodeType();
        return switch (type) {
            case NUMBER -> "number";
            case STRING -> "string";
            case BOOLEAN -> "boolean";
            case NULL, MISSING -> "null";
            case OBJECT, POJO -> "object";
            case ARRAY -> "array";
            case BINARY -> "binary";
        };
    }

    /**
     * Compares two answers' structure: types, keys both ways, an array by its first element, and
     * {@code errors} by each error's keys, {@code type} and {@code path} form. An array of GraphQL
     * union members compares its first element of each {@code __typename} both hold, since the
     * board's values come in another order than the recording's. A connection's {@code pageInfo}
     * cursors are compared only when both connections are empty or both are not: GitHub answers a
     * null cursor for an empty connection alone, so a board holding more or less shows no shape.
     */
    static void structure(
            String name, String path, JsonNode recorded, JsonNode fake, List<String> differences) {
        if (!type(recorded).equals(type(fake))) {
            differences.add(
                    name + " " + path + ": recorded " + type(recorded) + ", fake " + type(fake));
            return;
        }
        if (recorded.isObject()) {
            Set<String> keys = new LinkedHashSet<>();
            recorded.fieldNames().forEachRemaining(keys::add);
            fake.fieldNames().forEachRemaining(keys::add);
            boolean emptiness =
                    recorded.path("nodes").isArray()
                            && fake.path("nodes").isArray()
                            && recorded.path("nodes").isEmpty() != fake.path("nodes").isEmpty();
            for (String key : keys) {
                if (emptiness && key.equals("pageInfo")) {
                    cursorless(
                            name,
                            path + ".pageInfo",
                            recorded.get(key),
                            fake.get(key),
                            differences);
                    continue;
                }
                if (!recorded.has(key))
                    differences.add(name + " " + path + "." + key + ": not in the recording");
                else if (!fake.has(key))
                    differences.add(name + " " + path + "." + key + ": missing in the fake");
                else if (key.equals("errors") && recorded.path(key).isArray())
                    errors(name, path + ".errors", recorded.path(key), fake.path(key), differences);
                else
                    structure(
                            name, path + "." + key, recorded.get(key), fake.get(key), differences);
            }
        } else if (recorded.isArray() && recorded.isEmpty() != fake.isEmpty()) {
            // One side's list empty hides every field the other holds.
            differences.add(
                    name
                            + " "
                            + path
                            + ": empty "
                            + (recorded.isEmpty() ? "in the recording" : "in the fake")
                            + " only");
        } else if (recorded.isArray() && !recorded.isEmpty()) {
            if (!recorded.get(0).has("__typename")) {
                structure(name, path + "[0]", recorded.get(0), fake.get(0), differences);
                return;
            }
            Set<String> compared = new LinkedHashSet<>();
            for (JsonNode one : recorded) {
                String kind = one.path("__typename").asText();
                if (!compared.add(kind)) continue;
                for (JsonNode other : fake)
                    if (other.path("__typename").asText().equals(kind)) {
                        structure(name, path + "[" + kind + "]", one, other, differences);
                        break;
                    }
            }
        }
    }

    /** Compares a page's information by its keys, and the types of all but its cursors. */
    private static void cursorless(
            String name, String path, JsonNode recorded, JsonNode fake, List<String> differences) {
        Set<String> keys = new TreeSet<>();
        recorded.fieldNames().forEachRemaining(keys::add);
        Set<String> fakeKeys = new TreeSet<>();
        fake.fieldNames().forEachRemaining(fakeKeys::add);
        if (!keys.equals(fakeKeys))
            differences.add(name + " " + path + ": keys recorded " + keys + ", fake " + fakeKeys);
        for (String key : keys)
            if (!key.endsWith("Cursor") && fake.has(key))
                structure(name, path + "." + key, recorded.get(key), fake.get(key), differences);
    }

    /**
     * Compares two error lists: the same count, and each error's keys, {@code type} and the JSON
     * types of its {@code path}, both lists in the order of their paths, so a refusal of another
     * kind or place shows; the order GitHub lists a request's errors in is no shape a caller reads.
     */
    static void errors(
            String name, String path, JsonNode recorded, JsonNode fake, List<String> differences) {
        if (recorded.size() != fake.size()) {
            differences.add(
                    name
                            + " "
                            + path
                            + ": recorded "
                            + recorded.size()
                            + " errors, fake "
                            + fake.size()
                            + " "
                            + abbreviated(fake.toString()));
            return;
        }
        List<JsonNode> ones = byPath(recorded);
        List<JsonNode> others = byPath(fake);
        for (int index = 0; index < ones.size(); index++) {
            String at = path + "[" + index + "]";
            JsonNode one = ones.get(index);
            JsonNode other = others.get(index);
            Set<String> keys = new TreeSet<>();
            one.fieldNames().forEachRemaining(keys::add);
            Set<String> fakeKeys = new TreeSet<>();
            other.fieldNames().forEachRemaining(fakeKeys::add);
            if (!keys.equals(fakeKeys))
                differences.add(name + " " + at + ": keys recorded " + keys + ", fake " + fakeKeys);
            if (!one.path("type").equals(other.path("type")))
                differences.add(
                        name
                                + " "
                                + at
                                + ".type: recorded "
                                + one.path("type")
                                + ", fake "
                                + other.path("type"));
            // The fake is sent the recorded document, so its errors name the same places in it.
            if (!one.path("locations").equals(other.path("locations")))
                differences.add(
                        name
                                + " "
                                + at
                                + ".locations: recorded "
                                + one.path("locations")
                                + ", fake "
                                + other.path("locations"));
            if (!one.path("path").equals(other.path("path")))
                differences.add(
                        name
                                + " "
                                + at
                                + ".path: recorded "
                                + one.path("path")
                                + ", fake "
                                + other.path("path"));
        }
    }

    private static List<JsonNode> byPath(JsonNode errors) {
        List<JsonNode> sorted = new ArrayList<>();
        errors.forEach(sorted::add);
        sorted.sort(java.util.Comparator.comparing(error -> error.path("path").toString()));
        return sorted;
    }

    private static List<String> pathForm(JsonNode path) {
        List<String> form = new ArrayList<>();
        if (!path.isArray()) form.add(type(path));
        else for (JsonNode step : path) form.add(type(step));
        return form;
    }

    /** A board that holds what a recording's request names, built from its context. */
    static final class RecordedBoard {
        private static final Pattern REPO_PATH = Pattern.compile("^/repos/([^/?]+)/([^/?]+)");
        private static final Pattern ISSUE_PATH =
                Pattern.compile("^/repos/([^/?]+)/([^/?]+)/issues/(\\d+)");
        private static final Pattern LABEL_PATH =
                Pattern.compile("^/repos/([^/?]+)/([^/?]+)/labels/([^/?]+)");
        private static final Pattern PROJECT_ID = Pattern.compile("\"(PVT_[A-Za-z0-9_-]+)\"");

        private RecordedBoard() {}

        /** The project the issue recorder made, with its fields, as GitHub answered them. */
        private static JsonNode project() throws IOException {
            JsonNode recording = JSON.readTree(RECORDINGS.resolve("projectFields.json").toFile());
            return JSON.readTree(recording.path("body").asText())
                    .path("data")
                    .path("organization")
                    .path("projectV2");
        }

        /** Every project id the request names, which the board's own id takes the place of. */
        static Set<String> projectIds(JsonNode recording, Exchange sent) {
            Set<String> ids = new LinkedHashSet<>();
            String project = recording.path("context").path("projectId").asText("");
            if (!project.isEmpty()) ids.add(project);
            if (sent.body() != null) {
                Matcher found = PROJECT_ID.matcher(sent.body().toString());
                while (found.find()) ids.add(found.group(1));
            }
            return ids;
        }

        static Board of(JsonNode recording, Exchange sent) throws IOException {
            JsonNode c = recording.path("context");
            JsonNode project = project();
            String owner = c.path("owner").asText("fixture-org");
            int number = c.path("projectNumber").asInt(0);
            if (number <= 0) number = 1;
            Instant at = Instant.parse("2026-12-01T00:00:00Z");
            try {
                at = Instant.parse(c.path("since").asText("")).plusSeconds(300);
            } catch (java.time.format.DateTimeParseException none) {
                // A recording made before the run's issues has no time of its own.
            }
            Board board = new Board(owner, number, Clock.fixed(at, ZoneOffset.UTC));
            int projectNumber = number;
            board.change(b -> seed(b, c, project, owner, projectNumber, sent));
            return board;
        }

        private static void seed(
                Board b, JsonNode c, JsonNode project, String owner, int number, Exchange sent) {
            for (JsonNode node : project.path("fields").path("nodes")) {
                Board.Field field =
                        new Board.Field(
                                node.path("id").asText(),
                                node.path("databaseId").asLong(),
                                node.path("name").asText(),
                                node.path("dataType").asText());
                for (JsonNode option : node.path("options"))
                    field.options.add(
                            new Board.Option(
                                    option.path("id").asText(),
                                    option.path("name").asText(),
                                    option.path("color").asText(),
                                    option.path("description").asText()));
                b.fields.add(field);
            }
            issueFields(b);
            Board.Repo repo =
                    repo(
                            b,
                            c.path("repositoryId").asText(""),
                            owner,
                            c.path("repo").asText("fixture-repo"));
            Board.Repo other = repo(b, "", owner, c.path("otherRepo").asText("fixture-other-repo"));
            long labelId = b.next();
            Board.Label label =
                    new Board.Label(
                            Board.nodeId("LA", labelId),
                            labelId,
                            c.path("label").asText("fixture-label"),
                            "0e8a16",
                            "Fixture label");
            // A label is made by its recording, so it is not there before.
            if (!sent.name().equals("createLabel")) repo.labels.put(label.id, label);
            JsonNode issueIds = c.path("issueIds");
            Board.Issue a =
                    issue(b, repo, issueIds.path(0).asText(""), 0, c.path("number").asInt(1));
            Board.Issue second =
                    issue(
                            b,
                            repo,
                            issueIds.path(1).asText(""),
                            c.path("subIssueId").asLong(0),
                            c.path("other").asInt(2));
            Board.Issue third =
                    issue(
                            b,
                            other,
                            "",
                            c.path("thirdIssueId").asLong(0),
                            c.path("thirdNumber").asInt(1));
            // Each write meets the board as its recorder left it before the write: the first
            // issue with both others as sub-issues and blockers, less what the write adds.
            if (!sent.name().equals("addSubIssue")) {
                a.subIssues.add(second.id);
                second.parentId = a.id;
            }
            if (!sent.name().equals("addSubIssue") && !sent.name().equals("addCrossSubIssue")) {
                a.subIssues.add(third.id);
                third.parentId = a.id;
            }
            if (!sent.name().equals("addBlockedBy")) a.blockedBy.add(second.id);
            if (!sent.name().equals("addBlockedBy") && !sent.name().equals("addCrossBlockedBy"))
                a.blockedBy.add(third.id);
            if (repo.labels.containsKey(label.id)) a.labels.add(label.id);
            a.issueType = "Task";
            // The recorder made the first issue with Priority High, as createIssue records it.
            Board.IssueField priority = b.issueFields.getFirst();
            a.fieldValues.put(
                    priority.id,
                    new Board.IssueFieldValue(
                            Board.nodeId("IFSSV", b.next()),
                            priority.id,
                            priority.option("High"),
                            null,
                            null));
            for (Board.Issue issue : List.of(a, second, third)) {
                long commentId = b.next();
                issue.comments.add(
                        new Board.Comment(
                                Board.nodeId("IC", commentId),
                                commentId,
                                "fixture-user",
                                "A comment",
                                b.now()));
            }
            JsonNode itemIds = c.path("itemIds");
            item(b, itemIds.path(0).asText(""), a);
            item(b, itemIds.path(1).asText(""), second);
            // What the request names beyond the context: issues by number, labels by name, ids.
            Matcher issuePath = ISSUE_PATH.matcher(sent.uri());
            if (issuePath.find()) {
                Board.Repo named = repo(b, "", issuePath.group(1), issuePath.group(2));
                int asked = Integer.parseInt(issuePath.group(3));
                if (byNumber(b, named, asked) == null && asked < 900_000)
                    issue(b, named, "", 0, asked);
            } else {
                Matcher repoPath = REPO_PATH.matcher(sent.uri());
                if (repoPath.find()) repo(b, "", repoPath.group(1), repoPath.group(2));
            }
            Matcher labelPath = LABEL_PATH.matcher(sent.uri());
            if (labelPath.find()) {
                Board.Repo named = repo(b, "", labelPath.group(1), labelPath.group(2));
                String name = URLDecoder.decode(labelPath.group(3), StandardCharsets.UTF_8);
                if (named.labels.values().stream().noneMatch(l -> l.name.equals(name))) {
                    long id = b.next();
                    named.labels.put(
                            Board.nodeId("LA", id),
                            new Board.Label(Board.nodeId("LA", id), id, name, "0e8a16", null));
                }
            }
            if (sent.body() != null) {
                String unknownIssue = c.path("unknownIssueId").asText("");
                ids(sent.body().path("variables"), b, repo, unknownIssue);
            }
            // The read-back's issues were on the board when it was recorded, as its payloads show.
            if (sent.name().equals("changeIssuesReadBack"))
                for (Board.Issue issue : List.copyOf(b.issues.values()))
                    if (b.items.stream().noneMatch(item -> issue.id.equals(item.contentId)))
                        item(b, "", issue);
        }

        /**
         * The organization's issue fields as {@code issueFields} records them, with GitHub's ids,
         * which the recorded writes send.
         */
        private static void issueFields(Board b) {
            JsonNode fields;
            try {
                JsonNode recording = JSON.readTree(RECORDINGS.resolve("issueFields.json").toFile());
                fields = JSON.readTree(recording.path("body").asText());
            } catch (IOException unreadable) {
                throw new java.io.UncheckedIOException(unreadable);
            }
            b.issueFields.clear();
            for (JsonNode node : fields) {
                Board.IssueField field =
                        new Board.IssueField(
                                node.path("id").asLong(),
                                node.path("name").asText(),
                                node.path("description").asText(null),
                                node.path("data_type").asText());
                for (JsonNode option : node.path("options"))
                    field.options.add(
                            new Board.IssueFieldOption(
                                    option.path("id").asLong(),
                                    option.path("name").asText(),
                                    option.path("description").isNull()
                                            ? null
                                            : option.path("description").asText(),
                                    option.path("color").asText(),
                                    option.path("priority").asInt()));
                b.issueFields.add(field);
            }
        }

        /** Makes on the board every issue, item, label and field a request's variables name. */
        private static void ids(JsonNode node, Board b, Board.Repo repo, String unknownIssue) {
            if (node.isObject()) node.forEach(value -> ids(value, b, repo, unknownIssue));
            else if (node.isArray()) node.forEach(value -> ids(value, b, repo, unknownIssue));
            else if (node.isTextual()) {
                String id = node.asText();
                if (id.startsWith("I_") && !id.equals(unknownIssue) && !b.issues.containsKey(id))
                    issue(b, repo, id, 0, repo.lastNumber + 1);
                else if (id.startsWith("PVTI_")
                        && !id.equals(UNKNOWN_ITEM)
                        && b.items.stream().noneMatch(item -> item.id.equals(id)))
                    item(b, id, issue(b, repo, "", 0, repo.lastNumber + 1));
                else if (id.startsWith("LA_") && !repo.labels.containsKey(id)) {
                    long databaseId = b.next();
                    repo.labels.put(
                            id,
                            new Board.Label(id, databaseId, "label-" + databaseId, "0e8a16", null));
                } else if ((id.startsWith("PVTF_") || id.startsWith("PVTSSF_"))
                        && b.fields.stream().noneMatch(field -> field.id.equals(id)))
                    b.fields.add(
                            new Board.Field(
                                    id,
                                    b.next(),
                                    "Field " + b.fields.size(),
                                    id.startsWith("PVTSSF_") ? "SINGLE_SELECT" : "TEXT"));
            }
        }

        private static Board.Repo repo(Board b, String id, String owner, String name) {
            Board.Repo known = b.repo(owner, name);
            if (known != null) return known;
            long databaseId = b.next();
            Board.Repo repo =
                    new Board.Repo(
                            id.isEmpty() ? Board.nodeId("R", databaseId) : id,
                            databaseId,
                            owner,
                            name);
            b.repos.put(repo.id, repo);
            return repo;
        }

        private static Board.@Nullable Issue byNumber(Board b, Board.Repo repo, int number) {
            for (Board.Issue issue : b.issues.values())
                if (issue.repo == repo && issue.number == number) return issue;
            return null;
        }

        private static Board.Issue issue(
                Board b, Board.Repo repo, String id, long databaseId, int number) {
            long dbId = databaseId > 0 ? databaseId : b.next();
            Board.Issue issue =
                    new Board.Issue(
                            id.isEmpty() ? Board.nodeId("I", dbId) : id,
                            dbId,
                            number,
                            repo,
                            "Issue " + number,
                            "Body " + number,
                            b.now());
            issue.author = "fixture-user";
            repo.lastNumber = Math.max(repo.lastNumber, number);
            b.issues.put(issue.id, issue);
            return issue;
        }

        /** Puts an issue on the board with a value in every field it can hold one in. */
        private static void item(Board b, String id, Board.Issue issue) {
            long databaseId = b.next();
            Board.Item item =
                    new Board.Item(
                            id.isEmpty() ? Board.nodeId("PVTI", databaseId) : id,
                            databaseId,
                            issue.id,
                            b.now());
            for (Board.Field field : b.fields) {
                Board.Value value =
                        switch (field.dataType) {
                            case "SINGLE_SELECT" ->
                                    field.options.isEmpty()
                                            ? null
                                            : new Board.Value(
                                                    field.options.getFirst().id(),
                                                    null,
                                                    null,
                                                    b.now());
                            case "TEXT" -> new Board.Value(null, "A text", null, b.now());
                            case "NUMBER" -> new Board.Value(null, null, 3.0, b.now());
                            default -> null;
                        };
                if (value != null) item.values.put(field.id, value);
            }
            b.items.add(item);
        }
    }

    // Prevents the structure comparison from passing answers that differ in a key, a type or an
    // error's shape.
    @Test
    void theComparisonFindsEachKindOfDifference() throws Exception {
        List<String> found = new ArrayList<>();
        structure(
                "same",
                "$",
                JSON.readTree("{\"a\":[{\"b\":1}],\"c\":null}"),
                JSON.readTree("{\"a\":[{\"b\":2},{\"x\":1}],\"c\":null}"),
                found);
        assertThat(found).as("values and later elements are not compared").isEmpty();
        structure(
                "keys",
                "$",
                JSON.readTree("{\"a\":{\"b\":1}}"),
                JSON.readTree("{\"a\":{\"c\":1}}"),
                found);
        structure("types", "$", JSON.readTree("{\"a\":\"1\"}"), JSON.readTree("{\"a\":1}"), found);
        structure(
                "errors",
                "$",
                JSON.readTree("{\"errors\":[{\"type\":\"NOT_FOUND\",\"path\":[\"a0\"]}]}"),
                JSON.readTree("{\"errors\":[{\"type\":\"VALIDATION\",\"path\":[\"a0\",1]}]}"),
                found);
        assertThat(found)
                .as("each kind of difference, by recording and path")
                .containsExactly(
                        "keys $.a.b: missing in the fake",
                        "keys $.a.c: not in the recording",
                        "types $.a: recorded string, fake number",
                        "errors $.errors[0].type: recorded \"NOT_FOUND\", fake \"VALIDATION\"",
                        "errors $.errors[0].path: recorded [\"a0\"], fake [\"a0\",1]");
    }

    /** The differences by recording, for a report. */
    static Map<String, List<String>> byRecording(List<String> differences) {
        Map<String, List<String>> grouped = new TreeMap<>();
        for (String difference : differences)
            grouped.computeIfAbsent(difference.split(" ", 2)[0], key -> new ArrayList<>())
                    .add(difference);
        return grouped;
    }
}
