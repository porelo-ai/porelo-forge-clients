package org.fuin.porelo.forge.github;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Collection;
import java.util.concurrent.Callable;
import org.fuin.porelo.forge.github.model.*;
import org.fuin.porelo.forge.http.Http;
import org.fuin.porelo.forge.http.HttpObserver;
import org.fuin.porelo.forge.http.Retry;

/** Validates that fixtures exercise useful API data rather than empty envelopes. */
final class GitHubScenario {
    private final GitHubFixture fixture;
    private final RecordingHttpClient transport;
    private final GitHubClient client;
    private final GitHubGraphQl graphql;
    private final com.fasterxml.jackson.databind.ObjectMapper json =
            GitHubJson.mapper(Strictness.STRICT);
    private String username = "pending";
    private String thread = "pending";
    private static final String EARLIER_COMMENT = "Fixture comment before the time read since";
    private String since = "pending";
    private long number;
    private long comment;
    private long reply;
    private long issueComment;
    static final String PENDING_COMMENT = "Fixture pending comment";
    private long review;
    private long pendingReview;
    private long check;
    private long run;
    private long job;
    private long key;
    private long signingKey;

    GitHubScenario(GitHubFixture fixture, java.net.http.HttpClient http) {
        this.fixture = fixture;
        transport = new RecordingHttpClient(http);
        client =
                new GitHubClient(
                                GitHubFixture.BASE,
                                GitHubFixture.WEB,
                                new Http(transport, HttpObserver.NONE),
                                Strictness.LENIENT)
                        .withRetry(Retry.NONE);
        graphql =
                new GitHubGraphQl(GitHubFixture.BASE, new Http(transport, HttpObserver.NONE))
                        .withRetry(Retry.NONE);
    }

    /** What the operations so far have made, for the next one to address. */
    private GitHubOperations.Context context() throws Exception {
        return new GitHubOperations.Context(
                GitHubFixture.OWNER,
                GitHubFixture.REPO,
                fixture.sha(),
                number,
                comment,
                check,
                run,
                job,
                username,
                "heads/" + fixture.prefix,
                thread,
                reply,
                issueComment,
                review,
                since,
                "main",
                fixture.keyAccount(),
                key,
                signingKey,
                fixture.merged());
    }

    /**
     * Writes a comment, then waits into the next whole second and returns it, so reading since then
     * must leave the earlier comment out.
     */
    private String afterAnEarlierComment() throws Exception {
        fixture.api(
                "POST",
                GitHubFixture.ROOT + "/issues/" + number + "/comments",
                java.util.Map.of("body", EARLIER_COMMENT));
        var next =
                java.time.Instant.now()
                        .plusSeconds(1)
                        .truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        Thread.sleep(
                Math.max(0, java.time.Duration.between(java.time.Instant.now(), next).toMillis())
                        + 50);
        return next.toString();
    }

    java.util.List<Capture> run() throws Exception {
        username = fixture.api("GET", "user", null).path("login").asText();
        if (!username.matches("[A-Za-z0-9-]{1,39}"))
            throw new IllegalStateException("Test user has no login");
        java.util.List<Capture> captures = new java.util.ArrayList<>();
        for (var operation : GitHubOperations.values()) {
            if (operation == GitHubOperations.runs) {
                run = fixture.dispatch(fixture.prefix);
                var jobs =
                        fixture.api(
                                        "GET",
                                        GitHubFixture.ROOT + "/actions/runs/" + run + "/jobs",
                                        null)
                                .path("jobs");
                job = jobs.path(0).path("id").asLong();
                if (job <= 0) throw new IllegalStateException("Dispatched workflow has no job");
            }
            if (operation == GitHubOperations.createIssueComment) since = afterAnEarlierComment();
            if (operation == GitHubOperations.reviewComments) pendingReview = startPendingReview();
            if (operation == GitHubOperations.deleteIssueComment) deletePendingReview();
            var body = body(operation);
            var context = context();
            String token =
                    switch (operation) {
                        case createReview, createReviewComment, updateReviewComment ->
                                fixture.reviewerToken();
                        case createCheckRun, updateCheckRun, checkRuns, installationRepositories ->
                                fixture.appToken();
                        case ownKeys,
                                addKey,
                                deleteKey,
                                ownSigningKeys,
                                addSigningKey,
                                deleteSigningKey,
                                // The reviewer's account token: no right on the repository, so
                                // GitHub does not show it the run's thread.
                                resolveReviewThreadRefused ->
                                fixture.keysToken();
                        default -> fixture.userToken();
                    };
            GitHubFixture.Requested resource =
                    switch (operation) {
                        case createRepository -> GitHubFixture.Requested.REPOSITORY;
                        case addKey -> GitHubFixture.Requested.KEYS;
                        case addSigningKey -> GitHubFixture.Requested.SIGNING_KEYS;
                        default -> null;
                    };
            Callable<Object> call = () -> operation.invoke(client, graphql, token, context, body);
            Object result =
                    resource == null ? fixture.guarded(call) : fixture.requesting(resource, call);
            requireUsefulResult(operation, result);
            if (operation == GitHubOperations.mergeCommit)
                assertThat(((GitHubOperations.MergeRead) result).commit())
                        .as("the merge commit read is the one the merge made")
                        .isEqualTo(fixture.mergedCommit());
            switch (result) {
                case PullRequest pull when operation == GitHubOperations.createPull ->
                        number = pull.number();
                case PullRequestReviewComment created
                        when operation == GitHubOperations.createReviewComment -> {
                    comment = created.id();
                    // GitHub files a single comment under a review of its own.
                    review = java.util.Objects.requireNonNull(created.pullRequestReviewId());
                }
                case PullRequestReviewComment created
                        when operation == GitHubOperations.replyReviewComment ->
                        reply = created.id();
                case Page<?> comments when operation == GitHubOperations.reviewComments ->
                        assertThat(comments.items())
                                .extracting(
                                        value ->
                                                ((PullRequestReviewComment) value)
                                                        .pullRequestReviewId())
                                .as("the REST list leaves out a review not yet submitted")
                                .doesNotContain(pendingReview);
                case IssueComment created when operation == GitHubOperations.createIssueComment ->
                        issueComment = created.id();
                case CheckRun created when operation == GitHubOperations.createCheckRun ->
                        check = created.id();
                case Key created when operation == GitHubOperations.addKey -> key = created.id();
                case SshSigningKey created when operation == GitHubOperations.addSigningKey ->
                        signingKey = created.id();
                case GitHubGraphQl.ThreadsResponse threads ->
                        thread =
                                threads.data()
                                        .repository()
                                        .pullRequest()
                                        .reviewThreads()
                                        .nodes()
                                        .getFirst()
                                        .id();
                default -> {}
            }
            var exchanges = transport.take();
            if (exchanges.isEmpty())
                throw new IllegalStateException("Operation exchanged no response: " + operation);
            var recording = exchanges.getLast().deepCopy();
            recording.set("request_uri", exchanges.getFirst().path("request_uri"));
            recording.set("exchanges", json.valueToTree(exchanges));
            recording.set("context", json.valueToTree(context));
            // Captured inputs and replay inputs share exactly the same schema.
            if (operation.path(context).equals("/graphql")) {
                var request =
                        json.readTree(GitHubRecordingTest.requestBody(transport.lastRequest()));
                recording.set("request_body", request);
            } else recording.set("request_body", body);
            captures.add(new Capture(operation.name(), recording));
        }
        return java.util.List.copyOf(captures);
    }

    /**
     * Starts a review without an event by the account that reads the threads, so GitHub holds its
     * one comment pending while the review comments and threads are read.
     */
    private long startPendingReview() throws Exception {
        long id =
                fixture.api(
                                "POST",
                                GitHubFixture.ROOT + "/pulls/" + number + "/reviews",
                                java.util.Map.of(
                                        "commit_id",
                                        fixture.sha(),
                                        "comments",
                                        java.util.List.of(
                                                java.util.Map.of(
                                                        "path",
                                                        fixture.prefix + ".txt",
                                                        "line",
                                                        1,
                                                        "side",
                                                        "RIGHT",
                                                        "body",
                                                        PENDING_COMMENT))))
                        .path("id")
                        .asLong();
        if (id <= 0) throw new IllegalStateException("GitHub started no pending review");
        return id;
    }

    /** Deletes the pending review, which closing the pull request would leave behind. */
    private void deletePendingReview() throws Exception {
        fixture.api(
                "DELETE",
                GitHubFixture.ROOT + "/pulls/" + number + "/reviews/" + pendingReview,
                null);
    }

    private com.fasterxml.jackson.databind.JsonNode body(GitHubOperations operation)
            throws Exception {
        return json.valueToTree(
                switch (operation) {
                    case createPull ->
                            java.util.Map.of(
                                    "head",
                                    fixture.prefix,
                                    "base",
                                    "main",
                                    "title",
                                    fixture.prefix);
                    case createReview ->
                            java.util.Map.of(
                                    "event",
                                    "APPROVE",
                                    "body",
                                    "Approved fixture",
                                    "commit_id",
                                    fixture.sha());
                    case createReviewComment ->
                            java.util.Map.of(
                                    "body",
                                    "```suggestion\nfixture-complete\n```",
                                    "commit_id",
                                    fixture.sha(),
                                    "path",
                                    fixture.prefix + ".txt",
                                    "line",
                                    1,
                                    "side",
                                    "RIGHT");
                    case replyReviewComment -> java.util.Map.of("body", "Fixture reply");
                    case updateReviewComment ->
                            java.util.Map.of(
                                    "body", "```suggestion\nfixture-complete\n```\nEdited");
                    case createIssueComment -> java.util.Map.of("body", "Fixture comment");
                    case updateIssueComment -> java.util.Map.of("body", "Fixture comment, edited");
                    case createCheckRun ->
                            java.util.Map.of(
                                    "name",
                                    fixture.prefix,
                                    "head_sha",
                                    fixture.sha(),
                                    "external_id",
                                    fixture.prefix);
                    case updateCheckRun ->
                            java.util.Map.of("status", "completed", "conclusion", "success");
                    case addKey, addSigningKey ->
                            java.util.Map.of(
                                    "title", fixture.prefix, "key", GitHubFixture.newPublicKey());
                    case createRepository ->
                            java.util.Map.of(
                                    "name",
                                    fixture.prefix,
                                    "private",
                                    true,
                                    "description",
                                    "Fixture repository");
                    default -> null;
                });
    }

    record Capture(String operation, com.fasterxml.jackson.databind.node.ObjectNode recording) {}

    private static void requireStates(java.util.List<GitHubGraphQl.Comment> comments) {
        assertThat(comments)
                .extracting(GitHubGraphQl.Comment::state)
                .as("each comment is pending or submitted")
                .allMatch(state -> state.equals("PENDING") || state.equals("SUBMITTED"));
    }

    static void requireUsefulResult(GitHubOperations operation, Object result) {
        assertThat(result).as("%s must return a payload", operation).isNotNull();
        if (operation == GitHubOperations.issueComments)
            assertThat(((Page<?>) result).items())
                    .extracting(value -> ((IssueComment) value).body())
                    .as("reading since a time leaves out the comment before it")
                    .doesNotContain(EARLIER_COMMENT);
        if (operation == GitHubOperations.pullCommits) {
            var commits = ((Page<?>) result).items().stream().map(Commit.class::cast).toList();
            assertThat(commits)
                    .as("the fixture's commits include one by an account")
                    .anyMatch(commit -> commit.author() != null);
            assertThat(commits)
                    .as("the fixture's commits include one by no account")
                    .anyMatch(commit -> commit.author() == null);
        }
        if (operation == GitHubOperations.installationRepositories)
            assertThat(((Page<?>) result).more())
                    .as("one repository of a total of one, no further page")
                    .isFalse();
        if (operation == GitHubOperations.installationRepositories)
            assertThat(((Page<?>) result).items())
                    .as("a page of one names one repository the installation reaches")
                    .singleElement()
                    .extracting(
                            repository ->
                                    ((AppsListReposAccessibleToInstallation200ResponseRepositoriesInner)
                                                    repository)
                                            .fullName())
                    .asString()
                    .isNotBlank();
        if (operation == GitHubOperations.reviewCommentsFirstPage)
            assertThat(((Page<?>) result).more())
                    .as("a page with a next link says a further page follows")
                    .isTrue();
        if (operation == GitHubOperations.reviewCommentsLastPage)
            assertThat(((Page<?>) result).more())
                    .as("a full last page says nothing follows")
                    .isFalse();
        switch (result) {
            case GitHubException refused
                    when operation == GitHubOperations.resolveReviewThreadRefused -> {
                assertThat(refused.delivery())
                        .as("GitHub answered the refused resolve")
                        .isEqualTo(Delivery.ANSWERED);
                assertThat(refused.forgeErrorTypes())
                        .as("the refusal names its error's type")
                        .isNotEmpty();
            }
            case GitHubGraphQl.ResolveResponse resolved
                    when operation == GitHubOperations.resolveReviewThreadRefused ->
                    throw new AssertionError(
                            "GitHub resolved the thread for a token without rights");
            case Page<?> page ->
                    assertThat(page.items())
                            .as("%s must return a seeded item", operation)
                            .isNotEmpty();
            case Collection<?> values ->
                    assertThat(values).as("%s must return a seeded item", operation).isNotEmpty();
            case GitHubGraphQl.ThreadsResponse response -> {
                assertThat(response.data().repository())
                        .as("the review repository is visible")
                        .isNotNull();
                var pull = response.data().repository().pullRequest();
                assertThat(pull).as("the fixture pull request exists").isNotNull();
                assertThat(pull.reviewThreads().nodes())
                        .as("the fixture has review threads")
                        .isNotEmpty();
                for (var thread : pull.reviewThreads().nodes()) {
                    assertThat(thread.comments().nodes())
                            .as("each fixture thread has comments")
                            .isNotEmpty();
                    requireStates(thread.comments().nodes());
                }
            }
            case GitHubGraphQl.ThreadResponse response -> {
                var thread = response.data().node();
                assertThat(thread).as("the thread is read by its id").isNotNull();
                assertThat(thread.isResolved()).as("the thread was resolved before").isTrue();
                assertThat(thread.resolvedBy() != null && thread.resolvedBy().databaseId() != null)
                        .as("a resolved thread names its resolver's stable id")
                        .isTrue();
                assertThat(
                                thread.comments().nodes().stream()
                                        .allMatch(
                                                comment ->
                                                        comment.author() != null
                                                                && comment.author().databaseId()
                                                                        != null))
                        .as("each comment names its author's stable id")
                        .isTrue();
                requireStates(thread.comments().nodes());
            }
            case CombinedCommitStatus status ->
                    assertThat(status.statuses())
                            .as("the combined status holds a status")
                            .isNotEmpty();
            case CommitComparison comparison ->
                    assertThat(comparison.mergeBaseCommit().sha())
                            .as("the comparison names its merge base")
                            .matches("[a-f0-9]{40,64}");
            case GitHubOperations.Deleted deleted -> {}
            case GitHubOperations.MergeRead read when operation == GitHubOperations.mergeCommit ->
                    assertThat(read.commit())
                            .as("a merged pull request names its merge commit")
                            .matches("[a-f0-9]{40,64}");
            case GitHubOperations.MergeRead read ->
                    assertThat(read.commit())
                            .as("an open pull request has no merge commit")
                            .isNull();
            case GitHubGraphQl.CommentsResponse response -> {
                assertThat(response.data().node()).as("the comment thread is visible").isNotNull();
                assertThat(response.data().node().comments().nodes())
                        .as("the thread has comments")
                        .isNotEmpty();
                requireStates(response.data().node().comments().nodes());
            }
            case GitHubGraphQl.ResolveResponse response ->
                    assertThat(response.data().resolveReviewThread().thread().isResolved())
                            .as("resolve changes the thread state")
                            .isTrue();
            case GitHubGraphQl.UnresolveResponse response ->
                    assertThat(response.data().unresolveReviewThread().thread().isResolved())
                            .as("unresolve changes the thread state")
                            .isFalse();
            // Only a yes or no is asserted, so a failure prints no log line.
            case JobLog logs ->
                    assertThat(logs.text().contains("fixture-complete"))
                            .as("the job executed its expected step")
                            .isTrue();
            case GitRef ref ->
                    assertThat(ref._object().sha())
                            .as("the ref identifies a commit")
                            .matches("[a-f0-9]{40,64}");
            case OrgMembership membership ->
                    assertThat(membership.organization().id())
                            .as("membership identifies its organization")
                            .isPositive();
            case RepositoryCollaboratorPermission permission ->
                    assertThat(permission.permission()).as("permission is readable").isNotBlank();
            default ->
                    assertThat(
                                    GitHubJson.mapper(Strictness.STRICT)
                                            .valueToTree(result)
                                            .path("id")
                                            .asLong())
                            .as("%s returns a resource identity", operation)
                            .isPositive();
        }
    }
}
