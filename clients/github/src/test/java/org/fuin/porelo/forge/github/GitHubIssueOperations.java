package org.fuin.porelo.forge.github;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.List;
import org.fuin.porelo.forge.github.GitHubGraphQl.FieldValue;
import org.fuin.porelo.forge.github.GitHubGraphQl.IssueClose;
import org.fuin.porelo.forge.github.GitHubGraphQl.IssueNumber;
import org.fuin.porelo.forge.github.GitHubGraphQl.NewComment;
import org.fuin.porelo.forge.github.GitHubGraphQl.NewIssue;
import org.fuin.porelo.forge.github.GitHubGraphQl.NewOption;
import org.fuin.porelo.forge.github.GitHubGraphQl.StateReason;
import org.fuin.porelo.forge.github.model.ChecksCreateRequest;
import org.fuin.porelo.forge.github.model.IssuesCreateLabelRequest;
import org.fuin.porelo.forge.github.model.IssuesCreateRequest;
import org.fuin.porelo.forge.github.model.IssuesUpdateLabelRequest;
import org.fuin.porelo.forge.github.model.IssuesUpdateRequest;
import org.fuin.porelo.forge.github.model.PullsCreateReplyForReviewCommentRequest;
import org.fuin.porelo.forge.github.model.ReposCreateDeployKeyRequest;
import org.fuin.porelo.forge.github.model.ReposCreateForkRequest;

/**
 * The issue and project calls recorded with the organization member's token alone, in the order the
 * recorder makes them; live capture and strict offline replay share it.
 */
enum GitHubIssueOperations {
    createIssue("POST", "/repos/{owner}/{repo}/issues"),
    issue("GET", "/repos/{owner}/{repo}/issues/{number}"),
    updateIssue("PATCH", "/repos/{owner}/{repo}/issues/{number}"),
    issues("GET", "/repos/{owner}/{repo}/issues"),
    issuesIfChanged("GET", "/repos/{owner}/{repo}/issues"),
    issuesNotModified("GET", "/repos/{owner}/{repo}/issues"),
    addSubIssue("POST", "/repos/{owner}/{repo}/issues/{number}/sub_issues"),
    // A sub-issue in another repository of the same owner, so the first can be moved after it.
    addCrossSubIssue("POST", "/repos/{owner}/{repo}/issues/{number}/sub_issues"),
    subIssues("GET", "/repos/{owner}/{repo}/issues/{number}/sub_issues"),
    parentIssue("GET", "/repos/{owner}/{repo}/issues/{other}/parent"),
    parentIssueNone("GET", "/repos/{owner}/{repo}/issues/{number}/parent"),
    reprioritizeSubIssue("PATCH", "/repos/{owner}/{repo}/issues/{number}/sub_issues/priority"),
    removeSubIssue("DELETE", "/repos/{owner}/{repo}/issues/{number}/sub_issue"),
    addBlockedBy("POST", "/repos/{owner}/{repo}/issues/{number}/dependencies/blocked_by"),
    addCrossBlockedBy("POST", "/repos/{owner}/{repo}/issues/{number}/dependencies/blocked_by"),
    blockedBy("GET", "/repos/{owner}/{repo}/issues/{number}/dependencies/blocked_by"),
    blocking("GET", "/repos/{owner}/{repo}/issues/{other}/dependencies/blocking"),
    removeBlockedBy(
            "DELETE", "/repos/{owner}/{repo}/issues/{number}/dependencies/blocked_by/{subIssueId}"),
    refusedPermissions("POST", "/repos/{owner}/{repo}/check-runs"),
    projectFields("POST", "/graphql"),
    setFieldOptions("POST", "/graphql"),
    addProjectItems("POST", "/graphql"),
    setFieldValues("POST", "/graphql"),
    setFieldValuesPartly("POST", "/graphql"),
    projectItems("POST", "/graphql"),
    // The same board filtered by its issues' repository; GitHub counts only the selected items.
    projectItemsByRepo("POST", "/graphql"),
    // The same board filtered by the day of each item's last change, the run's own day.
    projectItemsUpdatedSince("POST", "/graphql"),
    // A filter GitHub does not understand, which it answers with no items and no error.
    projectItemsUnknownFilter("POST", "/graphql"),
    // The same board with only what tells whether an item changed, sub-issues and blockers
    // included.
    projectItemStamps("POST", "/graphql"),
    // The same stamps without sub-issues and blockers, the times alone.
    projectItemStampsLean("POST", "/graphql"),
    // The kept board, which holds items older than the run's day, filtered to that day: its items,
    // then their stamps alone, so both answers to one filter stand side by side.
    keptItemsUpdatedSince("POST", "/graphql"),
    keptItemStampsUpdatedSince("POST", "/graphql"),
    // The same board with each item's values and its issue's id and repository alone.
    projectItemValues("POST", "/graphql"),
    projectItemsIfChanged("GET", "/orgs/{owner}/projectsV2/{projectNumber}/items"),
    projectItemsNotModified("GET", "/orgs/{owner}/projectsV2/{projectNumber}/items"),
    issueBoard("POST", "/graphql"),
    statusChanges("POST", "/graphql"),
    issueLabels("POST", "/graphql"),
    issueSubIssues("POST", "/graphql"),
    issueBlockedBy("POST", "/graphql"),
    itemValues("POST", "/graphql"),
    createIssues("POST", "/graphql"),
    closeIssues("POST", "/graphql"),
    reopenIssues("POST", "/graphql"),
    // The first repository's open issue ids, two a page, so the batch's issues, open again, leave
    // a next page; one operation is one exchange, so only the first page is recorded.
    openIssueIds("POST", "/graphql"),
    addComments("POST", "/graphql"),
    readIssueComments("POST", "/graphql"),
    // A known item and an unknown one, so the refused part is recorded beside the deleted one.
    deleteProjectItems("POST", "/graphql"),
    createLabel("POST", "/repos/{owner}/{repo}/labels"),
    labels("GET", "/repos/{owner}/{repo}/labels"),
    updateLabel("PATCH", "/repos/{owner}/{repo}/labels/{label}"),
    deleteLabel("DELETE", "/repos/{owner}/{repo}/labels/{label}"),
    issueFields("GET", "/orgs/{owner}/issue-fields"),
    profile("GET", "/users/{account}"),
    // The agents' token is fine-grained, so GitHub names no scopes for it.
    scopes("GET", "/user"),
    commits("GET", "/repos/{owner}/{repo}/commits"),
    addDeployKey("POST", "/repos/{owner}/{repo}/keys"),
    deployKeys("GET", "/repos/{owner}/{repo}/keys"),
    deleteDeployKey("DELETE", "/repos/{owner}/{repo}/keys/{deployKey}"),
    // Two pull requests opened in turn, listed with GitHub's own order, a page of two, so an
    // older open pull request of another account stays out.
    pullsDefaultOrder("GET", "/repos/{owner}/{repo}/pulls"),
    // Into the same organization under the run's own name, deleted again after the fork cases.
    fork("POST", "/repos/{owner}/{repo}/forks"),
    // The fresh fork's contents, read at once, while GitHub may still be copying them.
    forkContentsWhileCopying("GET", "/repos/{owner}/{fork}/commits"),
    // The same repository forked again into the organization under another name.
    forkAgain("POST", "/repos/{owner}/{repo}/forks"),
    // The repository's forks, newest first, a page of the two the run made.
    forks("GET", "/repos/{owner}/{repo}/forks"),
    // The same repository forked again under the first fork's name.
    forkAgainSameName("POST", "/repos/{owner}/{repo}/forks"),
    // Two a page: an empty repository of the run, named to sort first, then another of the test
    // organization, so a next page follows.
    userRepositories("GET", "/user/repos"),
    closePull("PATCH", "/repos/{owner}/{repo}/pulls/{pull}"),
    // Issues by number in both repositories, one off the board, with an unknown number, an
    // unknown repository and the closed pull request's number, each to read null in its place.
    issueBoardByNumber("POST", "/graphql"),
    // A thread over two lines that a later push changed: read, answered, resolved and read again.
    outdatedThreads("POST", "/graphql"),
    outdatedComments("GET", "/repos/{owner}/{repo}/pulls/{pull}/comments"),
    replyOutdated("POST", "/repos/{owner}/{repo}/pulls/{pull}/comments/{reviewComment}/replies"),
    outdatedCommentsReplied("GET", "/repos/{owner}/{repo}/pulls/{pull}/comments"),
    resolveOutdated("POST", "/graphql"),
    outdatedThreadResolved("POST", "/graphql");

    /** The first of the lines commented on, which the later push changes. */
    static final int COMMENTED_FROM = 2;

    /** The last of the lines commented on. */
    static final int COMMENTED_TO = 3;

    /** Small enough that the first repository's open issues read as more than one page. */
    static final int OPEN_IDS_PAGE = 2;

    /** A repository the test organization does not hold. */
    static final String ABSENT_REPO = "forge-clients-absent";

    /** A number no issue of the fixture repository reaches. */
    static final int ABSENT_NUMBER = 999_999;

    /** The options the recorder sets on its single-select field, in this order. */
    static final List<NewOption> OPTIONS =
            List.of(
                    new NewOption("Story", "BLUE", "A story"),
                    new NewOption("Bug", "RED", "A bug"),
                    new NewOption("Task", "GRAY", ""));

    /** An item filter GitHub does not understand. */
    static final String UNKNOWN_FILTER = "nosuchfield:x";

    /** An item id GitHub does not know, for the part of a batch it refuses. */
    static final String UNKNOWN_ITEM = "PVTI_lADOAAAAAM4AAAAAzgAAAAA";

    final String method;
    private final String template;
    private static final ObjectMapper JSON = GitHubJson.mapper(Strictness.STRICT);

    GitHubIssueOperations(String method, String template) {
        this.method = method;
        this.template = template;
    }

    /** Calls the client; a refusal the recording holds on purpose is returned, not thrown. */
    Object invoke(
            GitHubClient client, GitHubGraphQl graphql, String token, Context c, JsonNode body)
            throws Exception {
        try {
            return call(client, graphql, token, c, body);
        } catch (GitHubException refused) {
            if (this == parentIssueNone || this == refusedPermissions) return refused;
            throw refused;
        }
    }

    private Object call(
            GitHubClient client, GitHubGraphQl graphql, String token, Context c, JsonNode body)
            throws Exception {
        Instant since = Instant.parse(c.since());
        return switch (this) {
            case createIssue ->
                    client.createIssue(
                            token,
                            c.owner(),
                            c.repo(),
                            JSON.treeToValue(body, IssuesCreateRequest.class));
            case issue -> client.issue(token, c.owner(), c.repo(), c.number());
            case updateIssue ->
                    client.updateIssue(
                            token,
                            c.owner(),
                            c.repo(),
                            c.number(),
                            JSON.treeToValue(body, IssuesUpdateRequest.class));
            case issues -> client.issues(token, c.owner(), c.repo(), "open", null, since, 1, 50);
            case issuesIfChanged ->
                    client.issuesIfChanged(
                            token, c.owner(), c.repo(), "open", null, since, 1, 50, null);
            case issuesNotModified ->
                    client.issuesIfChanged(
                            token, c.owner(), c.repo(), "open", null, since, 1, 50, c.etag());
            case addSubIssue ->
                    client.addSubIssue(
                            token, c.owner(), c.repo(), c.number(), c.subIssueId(), false);
            case addCrossSubIssue ->
                    client.addSubIssue(
                            token, c.owner(), c.repo(), c.number(), c.thirdIssueId(), false);
            case subIssues -> client.subIssues(token, c.owner(), c.repo(), c.number(), 1, 50);
            case parentIssue -> client.parentIssue(token, c.owner(), c.repo(), c.other());
            case parentIssueNone -> client.parentIssue(token, c.owner(), c.repo(), c.number());
            case reprioritizeSubIssue ->
                    client.reprioritizeSubIssue(
                            token,
                            c.owner(),
                            c.repo(),
                            c.number(),
                            c.subIssueId(),
                            c.thirdIssueId(),
                            null);
            case removeSubIssue ->
                    client.removeSubIssue(token, c.owner(), c.repo(), c.number(), c.thirdIssueId());
            case addBlockedBy ->
                    client.addBlockedBy(token, c.owner(), c.repo(), c.number(), c.subIssueId());
            case addCrossBlockedBy ->
                    client.addBlockedBy(token, c.owner(), c.repo(), c.number(), c.thirdIssueId());
            case blockedBy -> client.blockedBy(token, c.owner(), c.repo(), c.number(), 1, 50);
            case blocking -> client.blocking(token, c.owner(), c.repo(), c.other(), 1, 50);
            case removeBlockedBy ->
                    client.removeBlockedBy(token, c.owner(), c.repo(), c.number(), c.subIssueId());
            case refusedPermissions ->
                    client.createCheckRun(
                            token,
                            c.owner(),
                            c.repo(),
                            JSON.treeToValue(body, ChecksCreateRequest.class));
            case projectFields -> graphql.projectFields(token, c.owner(), c.projectNumber(), null);
            case setFieldOptions -> graphql.setFieldOptions(token, c.fieldId(), OPTIONS);
            case addProjectItems -> graphql.addProjectItems(token, c.projectId(), c.issueIds());
            case deleteProjectItems ->
                    graphql.deleteProjectItems(
                            token, c.projectId(), List.of(c.itemIds().get(0), UNKNOWN_ITEM));
            case setFieldValues -> graphql.setFieldValues(token, c.projectId(), values(c));
            case setFieldValuesPartly ->
                    graphql.setFieldValues(
                            token,
                            c.projectId(),
                            List.of(
                                    FieldValue.text(c.itemIds().get(0), c.textFieldId(), "partly"),
                                    FieldValue.text(UNKNOWN_ITEM, c.textFieldId(), "refused"),
                                    FieldValue.number(c.itemIds().get(1), c.numberFieldId(), 7)));
            case projectItems -> graphql.projectItems(token, c.owner(), c.projectNumber(), null);
            case projectItemsByRepo ->
                    graphql.projectItems(
                            token,
                            c.owner(),
                            c.projectNumber(),
                            null,
                            100,
                            "repo:" + c.owner() + "/" + c.repo());
            case projectItemsUpdatedSince, keptItemsUpdatedSince ->
                    graphql.projectItems(
                            token, c.owner(), c.projectNumber(), null, 100, updatedSince(since));
            case keptItemStampsUpdatedSince ->
                    graphql.projectItemStamps(
                            token,
                            c.owner(),
                            c.projectNumber(),
                            null,
                            100,
                            updatedSince(since),
                            false);
            case projectItemStamps ->
                    graphql.projectItemStamps(
                            token, c.owner(), c.projectNumber(), null, 100, null, true);
            case projectItemStampsLean ->
                    graphql.projectItemStamps(
                            token, c.owner(), c.projectNumber(), null, 100, null, false);
            case projectItemValues ->
                    graphql.projectItemValues(
                            token, c.owner(), c.projectNumber(), null, 100, 50, null);
            case projectItemsUnknownFilter ->
                    graphql.projectItems(
                            token, c.owner(), c.projectNumber(), null, 100, UNKNOWN_FILTER);
            case projectItemsIfChanged ->
                    client.projectItemsIfChanged(
                            token,
                            c.owner(),
                            c.projectNumber(),
                            null,
                            50,
                            c.fieldDatabaseIds(),
                            null);
            case projectItemsNotModified ->
                    client.projectItemsIfChanged(
                            token,
                            c.owner(),
                            c.projectNumber(),
                            null,
                            50,
                            c.fieldDatabaseIds(),
                            c.itemsEtag());
            case issueBoardByNumber ->
                    graphql.issueBoardByNumber(
                            token,
                            List.of(
                                    new IssueNumber(c.owner(), c.repo(), (int) c.number()),
                                    new IssueNumber(
                                            c.owner(), c.otherRepo(), (int) c.thirdNumber()),
                                    new IssueNumber(c.owner(), c.repo(), (int) c.other()),
                                    new IssueNumber(c.owner(), c.repo(), ABSENT_NUMBER),
                                    new IssueNumber(c.owner(), ABSENT_REPO, 1),
                                    new IssueNumber(c.owner(), c.repo(), (int) c.pull())),
                            c.projectId());
            case issueBoard ->
                    graphql.issueBoard(
                            token,
                            List.of(c.issueIds().get(0), c.issueIds().get(1), c.unknownIssueId()),
                            c.projectId());
            case statusChanges -> graphql.statusChanges(token, c.issueIds().get(0), null);
            case issueLabels -> graphql.issueLabels(token, c.issueIds().get(0), null);
            case issueSubIssues -> graphql.issueSubIssues(token, c.issueIds().get(0), null);
            case issueBlockedBy -> graphql.issueBlockedBy(token, c.issueIds().get(0), null);
            case itemValues -> graphql.itemValues(token, c.itemIds().get(0), null);
            case createIssues ->
                    graphql.createIssues(
                            token,
                            List.of(
                                    new NewIssue(
                                            c.repositoryId(),
                                            c.prefix() + "-batch-a",
                                            "First of a batch",
                                            null,
                                            List.of()),
                                    new NewIssue(
                                            c.repositoryId(),
                                            c.prefix() + "-batch-b",
                                            null,
                                            c.issueIds().get(0),
                                            List.of())));
            case closeIssues ->
                    graphql.closeIssues(
                            token,
                            List.of(
                                    new IssueClose(c.issueIds().get(0), StateReason.COMPLETED),
                                    new IssueClose(c.issueIds().get(1), StateReason.NOT_PLANNED)));
            case reopenIssues -> graphql.reopenIssues(token, c.issueIds());
            case openIssueIds ->
                    graphql.openIssueIds(token, c.owner() + "/" + c.repo(), null, OPEN_IDS_PAGE);
            case addComments ->
                    graphql.addComments(
                            token,
                            List.of(
                                    new NewComment(c.issueIds().get(0), "First of a batch"),
                                    new NewComment(c.issueIds().get(1), "Second of a batch")));
            case readIssueComments ->
                    graphql.issueComments(
                            token,
                            List.of(c.issueIds().get(0), c.unknownIssueId(), c.issueIds().get(1)));
            case createLabel ->
                    client.createLabel(
                            token,
                            c.owner(),
                            c.repo(),
                            JSON.treeToValue(body, IssuesCreateLabelRequest.class));
            case labels -> client.labels(token, c.owner(), c.repo(), 1, 100);
            case updateLabel ->
                    client.updateLabel(
                            token,
                            c.owner(),
                            c.repo(),
                            c.label(),
                            JSON.treeToValue(body, IssuesUpdateLabelRequest.class));
            case issueFields -> client.issueFields(token, c.owner());
            case profile -> client.profile(c.account());
            case scopes -> client.scopes(token);
            case commits -> client.commits(token, c.owner(), c.repo(), 1, 1);
            case addDeployKey ->
                    client.addDeployKey(
                            token,
                            c.owner(),
                            c.repo(),
                            JSON.treeToValue(body, ReposCreateDeployKeyRequest.class));
            case deployKeys -> client.deployKeys(token, c.owner(), c.repo(), 1, 100);
            case deleteDeployKey -> {
                client.deleteDeployKey(token, c.owner(), c.repo(), c.deployKey());
                yield c.deployKey();
            }
            case pullsDefaultOrder -> client.pulls(token, c.owner(), c.repo(), "open", 1, 2);
            case forkContentsWhileCopying -> {
                // Any answer is the observation: a copied list, an empty one or a refusal.
                try {
                    yield client.commits(token, c.owner(), c.fork(), 1, 1);
                } catch (GitHubException refused) {
                    yield refused;
                }
            }
            case forks -> client.forks(token, c.owner(), c.repo(), 1, 2);
            case forkAgain, forkAgainSameName -> {
                // A refusal is the observation as much as a fork is.
                try {
                    yield client.fork(
                            token,
                            c.owner(),
                            c.repo(),
                            JSON.treeToValue(body, ReposCreateForkRequest.class));
                } catch (GitHubException refused) {
                    yield refused;
                }
            }
            case fork ->
                    client.fork(
                            token,
                            c.owner(),
                            c.repo(),
                            JSON.treeToValue(body, ReposCreateForkRequest.class));
            case userRepositories -> client.userRepositories(token, 1, 2);
            case closePull -> client.closePull(token, c.owner(), c.repo(), c.pull());
            case outdatedThreads ->
                    graphql.reviewThreads(token, c.owner(), c.repo(), (int) c.pull(), null);
            case outdatedComments, outdatedCommentsReplied ->
                    client.reviewComments(token, c.owner(), c.repo(), c.pull(), 1, 50);
            case replyOutdated ->
                    client.replyReviewComment(
                            token,
                            c.owner(),
                            c.repo(),
                            c.pull(),
                            c.reviewComment(),
                            JSON.treeToValue(body, PullsCreateReplyForReviewCommentRequest.class));
            case resolveOutdated -> graphql.resolveReviewThread(token, c.reviewThread());
            case outdatedThreadResolved -> graphql.reviewThread(token, c.reviewThread());
            case deleteLabel -> {
                client.deleteLabel(token, c.owner(), c.repo(), c.label());
                yield c.label();
            }
        };
    }

    /**
     * One value of each kind, and a clear: an option and a text on the first item, a number on the
     * second.
     */
    static List<FieldValue> values(Context c) {
        return List.of(
                FieldValue.option(c.itemIds().get(0), c.statusFieldId(), c.statusOptionId()),
                FieldValue.text(c.itemIds().get(0), c.textFieldId(), "OLD-1"),
                FieldValue.number(c.itemIds().get(1), c.numberFieldId(), 3),
                FieldValue.clear(c.itemIds().get(1), c.textFieldId()));
    }

    /** The filter for the items changed on that instant's day or later, by GitHub's day in UTC. */
    static String updatedSince(Instant since) {
        return "updated:>=" + since.atZone(java.time.ZoneOffset.UTC).toLocalDate();
    }

    String path(Context c) {
        return template.replace("{owner}", c.owner())
                .replace("{repo}", c.repo())
                .replace("{number}", Long.toString(c.number()))
                .replace("{other}", Long.toString(c.other()))
                .replace("{subIssueId}", Long.toString(c.subIssueId()))
                .replace("{projectNumber}", Integer.toString(c.projectNumber()))
                .replace("{label}", segment(c.label()))
                .replace("{account}", c.account())
                .replace("{deployKey}", Long.toString(c.deployKey()))
                .replace("{pull}", Long.toString(c.pull()))
                .replace("{reviewComment}", Long.toString(c.reviewComment()))
                .replace("{fork}", c.fork());
    }

    /** A label's name as one path segment, as GitHub's documentation asks it encoded. */
    private static String segment(String name) {
        return java.net.URLEncoder.encode(name, java.nio.charset.StandardCharsets.UTF_8)
                .replace("+", "%20")
                .replace(".", "%2E");
    }

    /**
     * What the recorder made and the replay addresses: the repository's two issues by number and
     * id, the other repository's issue by id, the project, its fields and items.
     */
    record Context(
            String owner,
            String repo,
            String prefix,
            long number,
            long other,
            long subIssueId,
            long thirdIssueId,
            String otherRepo,
            long thirdNumber,
            String since,
            String etag,
            String itemsEtag,
            int projectNumber,
            String projectId,
            String repositoryId,
            List<String> issueIds,
            String unknownIssueId,
            List<String> itemIds,
            String fieldId,
            String statusFieldId,
            String statusOptionId,
            String textFieldId,
            String numberFieldId,
            List<Long> fieldDatabaseIds,
            String label,
            // Not named login, which the recording's scrubber takes for an account object.
            String account,
            long deployKey,
            long pull,
            // The first fork's name, which the later fork cases ask again.
            String fork,
            // The outdated thread, its first comment and the commit that comment was made on.
            String reviewThread,
            long reviewComment,
            String reviewedCommit) {
        /** Keeps the lists from changing. */
        Context {
            issueIds = List.copyOf(issueIds);
            itemIds = List.copyOf(itemIds);
            fieldDatabaseIds = List.copyOf(fieldDatabaseIds);
        }

        /** The same run on another board, with that board's items. */
        Context onBoard(int boardNumber, String boardId, List<String> boardItems) {
            return new Context(
                    owner,
                    repo,
                    prefix,
                    number,
                    other,
                    subIssueId,
                    thirdIssueId,
                    otherRepo,
                    thirdNumber,
                    since,
                    etag,
                    itemsEtag,
                    boardNumber,
                    boardId,
                    repositoryId,
                    issueIds,
                    unknownIssueId,
                    boardItems,
                    fieldId,
                    statusFieldId,
                    statusOptionId,
                    textFieldId,
                    numberFieldId,
                    fieldDatabaseIds,
                    label,
                    account,
                    deployKey,
                    pull,
                    fork,
                    reviewThread,
                    reviewComment,
                    reviewedCommit);
        }
    }
}
