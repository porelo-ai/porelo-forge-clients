package org.fuin.porelo.forge.forgejo;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.fuin.porelo.forge.forgejo.model.*;

/** The single inventory exercised live, captured, and replayed. */
enum ForgejoOperations {
    createHook("POST"),
    createPull("POST"),
    createReview("POST"),
    createReviewComment("POST"),
    // Three open pull requests, created in turn and the oldest updated last: Forgejo's own order.
    pulls("GET"),
    // The same list newest created first, as a caller asks it.
    pullsNewest("GET"),
    pullOfBranches("GET"),
    pull("GET"),
    pullCommits("GET"),
    // Asks more than Forgejo's maximum of a pull request holding more than it.
    pullCommitsAboveMaximum("GET"),
    reviews("GET"),
    reviewComments("GET"),
    deleteReviewComment("DELETE"),
    createIssueComment("POST"),
    editIssueComment("PATCH"),
    issueComments("GET"),
    deleteIssueComment("DELETE"),
    dismissReview("POST"),
    undismissReview("POST"),
    createStatus("POST"),
    statuses("GET"),
    statusesFirstPage("GET"),
    statusesLastPage("GET"),
    runs("GET"),
    jobs("GET"),
    jobLogs("GET"),
    branch("GET"),
    hooks("GET"),
    user("GET"),
    version("GET"),
    organizations("GET"),
    userKeys("GET"),
    plainKeys("GET"),
    addKey("POST"),
    ownKeys("GET"),
    deleteKey("DELETE"),
    organizationPermissions("GET"),
    createRepository("POST"),
    repository("GET"),
    permission("GET"),
    createLabel("POST"),
    labels("GET"),
    updateLabel("PATCH"),
    deleteLabel("DELETE"),
    profile("GET"),
    organization("GET"),
    orgRepositories("GET"),
    commits("GET"),
    addDeployKey("POST"),
    deployKeys("GET"),
    deleteDeployKey("DELETE"),
    fork("POST"),
    // The repository's forks, the one just made among them.
    forks("GET"),
    // What the reviewer reaches: its own, as a collaborator who may write or only read, and through
    // a team.
    userRepositories("GET"),
    userRepositoriesFirstPage("GET"),
    // Last, as every operation before reads or reviews the open pull request.
    closePull("PATCH");

    static final String CREATED_REPO = "created-repo";
    final String method;
    private static final ObjectMapper JSON = ForgejoJson.mapper(Strictness.STRICT);

    ForgejoOperations(String method) {
        this.method = method;
    }

    Object invoke(ForgejoClient client, String token, Context c, JsonNode body) throws Exception {
        return switch (this) {
            case createPull ->
                    client.createPull(
                            token,
                            c.owner(),
                            c.repo(),
                            JSON.treeToValue(body, CreatePullRequestOption.class));
            case createReview ->
                    client.createReview(
                            token,
                            c.owner(),
                            c.repo(),
                            c.index(),
                            JSON.treeToValue(body, CreatePullReviewOptions.class));
            case createHook ->
                    client.createHook(
                            token,
                            c.owner(),
                            c.repo(),
                            JSON.treeToValue(body, CreateHookOption.class));
            case createStatus ->
                    client.createStatus(
                            token,
                            c.owner(),
                            c.repo(),
                            c.sha(),
                            JSON.treeToValue(body, CreateStatusOption.class));
            case dismissReview ->
                    client.dismissReview(
                            token,
                            c.owner(),
                            c.repo(),
                            c.index(),
                            c.review(),
                            JSON.treeToValue(body, DismissPullReviewOptions.class));
            case undismissReview ->
                    client.undismissReview(token, c.owner(), c.repo(), c.index(), c.review());
            case createReviewComment ->
                    client.createReviewComment(
                            token,
                            c.owner(),
                            c.repo(),
                            c.index(),
                            c.review(),
                            JSON.treeToValue(body, CreatePullReviewComment.class));
            case deleteReviewComment -> {
                client.deleteReviewComment(
                        token, c.owner(), c.repo(), c.index(), c.review(), c.comment());
                yield Boolean.TRUE;
            }
            case createIssueComment ->
                    client.createIssueComment(
                            token,
                            c.owner(),
                            c.repo(),
                            c.index(),
                            JSON.treeToValue(body, CreateIssueCommentOption.class));
            case editIssueComment ->
                    client.editIssueComment(
                            token,
                            c.owner(),
                            c.repo(),
                            c.issueComment(),
                            JSON.treeToValue(body, EditIssueCommentOption.class));
            case issueComments ->
                    client.issueComments(
                            token,
                            c.owner(),
                            c.repo(),
                            c.index(),
                            java.time.Instant.parse(c.since()));
            case deleteIssueComment -> {
                client.deleteIssueComment(token, c.owner(), c.repo(), c.issueComment());
                yield Boolean.TRUE;
            }
            case pullOfBranches ->
                    client.pullOfBranches(token, c.owner(), c.repo(), "main", "feature");
            case version -> client.version(token);
            case pulls -> client.pulls(token, c.owner(), c.repo(), "open", null, 1, 50);
            case pullsNewest -> client.pulls(token, c.owner(), c.repo(), "open", "newest", 1, 50);
            case pull -> client.pull(token, c.owner(), c.repo(), c.index());
            case pullCommits -> client.pullCommits(token, c.owner(), c.repo(), c.index(), 1, 50);
            case pullCommitsAboveMaximum ->
                    client.pullCommits(token, c.owner(), c.repo(), c.longIndex(), 1, 100);
            case reviews -> client.reviews(token, c.owner(), c.repo(), c.index(), 1, 50);
            case reviewComments ->
                    client.reviewComments(token, c.owner(), c.repo(), c.index(), c.review());
            case statuses -> client.statuses(token, c.owner(), c.repo(), c.sha(), 1, 50);
            case statusesFirstPage -> client.statuses(token, c.owner(), c.repo(), c.sha(), 1, 1);
            case statusesLastPage -> client.statuses(token, c.owner(), c.repo(), c.sha(), 2, 1);
            case runs -> client.runs(token, c.owner(), c.repo(), c.actionsSha(), 1, 50);
            case jobs -> client.jobs(token, c.owner(), c.repo(), c.run());
            case jobLogs -> client.jobLogs(token, c.owner(), c.repo(), c.job());
            case branch -> client.branch(token, c.owner(), c.repo(), "feature");
            case hooks -> client.hooks(token, c.owner(), c.repo(), 1, 50);
            case user -> client.user(token);
            case organizations -> client.organizations(token, 1, 50);
            case userKeys -> client.userKeys(token, ForgejoContainer.REVIEWER, 1, 50);
            case plainKeys -> client.plainKeys(ForgejoContainer.REVIEWER);
            case addKey -> client.addKey(token, JSON.treeToValue(body, CreateKeyOption.class));
            case ownKeys -> client.ownKeys(token, 1, 50);
            case deleteKey -> {
                client.deleteKey(token, c.key());
                yield Boolean.TRUE;
            }
            case organizationPermissions ->
                    client.organizationPermissions(token, ForgejoContainer.ADMIN, c.owner());
            case createRepository ->
                    client.createRepository(
                            token, c.owner(), JSON.treeToValue(body, CreateRepoOption.class));
            case repository -> client.repository(token, c.owner(), CREATED_REPO);
            case permission ->
                    client.permission(token, c.owner(), c.repo(), ForgejoContainer.REVIEWER);
            case createLabel ->
                    client.createLabel(
                            token,
                            c.owner(),
                            c.repo(),
                            JSON.treeToValue(body, CreateLabelOption.class));
            case labels -> client.labels(token, c.owner(), c.repo(), 1, 50);
            case updateLabel ->
                    client.updateLabel(
                            token,
                            c.owner(),
                            c.repo(),
                            c.label(),
                            JSON.treeToValue(body, EditLabelOption.class));
            case deleteLabel -> {
                client.deleteLabel(token, c.owner(), c.repo(), c.label());
                yield Boolean.TRUE;
            }
            case profile -> client.profile(token, ForgejoContainer.REVIEWER);
            case organization -> client.organization(token, c.owner());
            case orgRepositories -> client.orgRepositories(token, c.owner(), 1, 50);
            case commits -> client.commits(token, c.owner(), c.repo(), 1, 50);
            case addDeployKey ->
                    client.addDeployKey(
                            token,
                            c.owner(),
                            c.repo(),
                            JSON.treeToValue(body, CreateKeyOption.class));
            case deployKeys -> client.deployKeys(token, c.owner(), c.repo(), 1, 50);
            case deleteDeployKey -> {
                client.deleteDeployKey(token, c.owner(), c.repo(), c.deployKey());
                yield Boolean.TRUE;
            }
            case fork ->
                    client.fork(
                            token,
                            c.owner(),
                            c.repo(),
                            JSON.treeToValue(body, CreateForkOption.class));
            case forks -> client.forks(token, c.owner(), c.repo(), 1, 50);
            case userRepositories -> client.userRepositories(token, 1, 50);
            case userRepositoriesFirstPage -> client.userRepositories(token, 1, 2);
            case closePull -> client.closePull(token, c.owner(), c.repo(), c.index());
        };
    }

    String path(Context c) {
        String repo = "/api/v1/repos/" + c.owner() + "/" + c.repo();
        String pull = repo + "/pulls/" + c.index();
        return switch (this) {
            case createPull, pulls, pullsNewest -> repo + "/pulls";
            case pullOfBranches -> repo + "/pulls/main/feature";
            case createReviewComment -> pull + "/reviews/" + c.review() + "/comments";
            case deleteReviewComment ->
                    pull + "/reviews/" + c.review() + "/comments/" + c.comment();
            case createIssueComment, issueComments -> repo + "/issues/" + c.index() + "/comments";
            case editIssueComment, deleteIssueComment ->
                    repo + "/issues/comments/" + c.issueComment();
            case version -> "/api/v1/version";
            case pull -> pull;
            case pullCommits -> pull + "/commits";
            case pullCommitsAboveMaximum -> repo + "/pulls/" + c.longIndex() + "/commits";
            case createReview, reviews -> pull + "/reviews";
            case reviewComments -> pull + "/reviews/" + c.review() + "/comments";
            case dismissReview -> pull + "/reviews/" + c.review() + "/dismissals";
            case undismissReview -> pull + "/reviews/" + c.review() + "/undismissals";
            case createStatus, statuses, statusesFirstPage, statusesLastPage ->
                    repo + "/statuses/" + c.sha();
            case runs -> repo + "/actions/runs";
            case jobs -> repo + "/actions/runs/" + c.run() + "/jobs";
            case jobLogs -> repo + "/actions/jobs/" + c.job() + "/logs";
            case branch -> repo + "/branches/feature";
            case createHook, hooks -> repo + "/hooks";
            case user -> "/api/v1/user";
            case organizations -> "/api/v1/user/orgs";
            case userKeys -> "/api/v1/users/" + ForgejoContainer.REVIEWER + "/keys";
            case plainKeys -> "/" + ForgejoContainer.REVIEWER + ".keys";
            case addKey, ownKeys -> "/api/v1/user/keys";
            case deleteKey -> "/api/v1/user/keys/" + c.key();
            case organizationPermissions ->
                    "/api/v1/users/"
                            + ForgejoContainer.ADMIN
                            + "/orgs/"
                            + c.owner()
                            + "/permissions";
            case createRepository -> "/api/v1/orgs/" + c.owner() + "/repos";
            case repository -> "/api/v1/repos/" + c.owner() + "/" + CREATED_REPO;
            case permission -> repo + "/collaborators/" + ForgejoContainer.REVIEWER + "/permission";
            case createLabel, labels -> repo + "/labels";
            case updateLabel, deleteLabel -> repo + "/labels/" + c.label();
            case profile -> "/api/v1/users/" + ForgejoContainer.REVIEWER;
            case organization -> "/api/v1/orgs/" + c.owner();
            case orgRepositories -> "/api/v1/orgs/" + c.owner() + "/repos";
            case commits -> repo + "/commits";
            case addDeployKey, deployKeys -> repo + "/keys";
            case deleteDeployKey -> repo + "/keys/" + c.deployKey();
            case fork, forks -> repo + "/forks";
            case userRepositories, userRepositoriesFirstPage -> "/api/v1/user/repos";
            case closePull -> pull;
        };
    }

    record Context(
            String owner,
            String repo,
            String sha,
            String actionsSha,
            long index,
            long review,
            long run,
            long job,
            long key,
            long comment,
            long issueComment,
            String since,
            long longIndex,
            long label,
            long deployKey) {}
}
