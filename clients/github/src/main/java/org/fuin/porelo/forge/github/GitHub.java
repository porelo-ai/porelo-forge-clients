package org.fuin.porelo.forge.github;

import java.net.URI;
import java.time.Instant;
import org.fuin.porelo.forge.github.model.CommitComparison;
import org.fuin.porelo.forge.github.model.FullRepository;
import org.fuin.porelo.forge.github.model.GitRef;
import org.fuin.porelo.forge.github.model.Job;
import org.fuin.porelo.forge.github.model.PullRequest;
import org.fuin.porelo.forge.github.model.PullRequestReview;
import org.fuin.porelo.forge.github.model.PullRequestReviewComment;
import org.fuin.porelo.forge.github.model.PullRequestSimple;
import org.fuin.porelo.forge.github.model.PullsCreateReplyForReviewCommentRequest;
import org.fuin.porelo.forge.github.model.PullsCreateRequest;
import org.fuin.porelo.forge.github.model.PullsCreateReviewCommentRequest;
import org.fuin.porelo.forge.github.model.UsersGetAuthenticated200Response;
import org.fuin.porelo.forge.github.model.WorkflowRun;

/**
 * The GitHub REST calls a caller makes for reviews and builds, as {@link GitHubClient} makes them.
 * A caller depends on this interface and mocks it in its tests, so it never sees GitHub's wire
 * format; every call fails with a {@link GitHubException} whose {@link GitHubException#kind()} says
 * what the failure means. Owner, repository and branch names that are blank or a dot segment are
 * refused before anything is sent.
 */
public interface GitHub {

    /** Returns this instance's web root, such as {@code https://github.com/}. */
    URI webRoot();

    /** Returns the device flow's endpoint that hands out a device and user code. */
    URI deviceCodeEndpoint();

    /** Returns the endpoint that exchanges a device code for an access token. */
    URI accessTokenEndpoint();

    /**
     * Returns the same calls, each ending by the deadline: a request's timeout is cut to the time
     * left, and none is sent once it passed, so one budget covers several calls.
     */
    GitHub within(Instant deadline);

    /** Reads a repository, with its default branch. */
    FullRepository repository(String token, String owner, String repo);

    /** Creates a pull request. */
    PullRequest createPull(String token, String owner, String repo, PullsCreateRequest body);

    /** Reads the authenticated public or private account, as selected by GitHub. */
    UsersGetAuthenticated200Response user(String token);

    /** Reads a pull request. */
    PullRequest pull(String token, String owner, String repo, long number);

    /**
     * Reads the pull requests in a state whose head is a branch, named {@code owner:branch} as
     * GitHub names a head of another fork.
     */
    Page<PullRequestSimple> pullsOfHead(
            String token,
            String owner,
            String repo,
            String head,
            String state,
            int page,
            int perPage);

    /** Lists one page of reviews. */
    Page<PullRequestReview> reviews(
            String token, String owner, String repo, long number, int page, int perPage);

    /** Lists one page of inline review comments. */
    Page<PullRequestReviewComment> reviewComments(
            String token, String owner, String repo, long number, int page, int perPage);

    /** Creates an inline comment; its body may contain a GitHub suggestion. */
    PullRequestReviewComment createReviewComment(
            String token,
            String owner,
            String repo,
            long number,
            PullsCreateReviewCommentRequest body);

    /** Replies to an inline review comment. */
    PullRequestReviewComment replyReviewComment(
            String token,
            String owner,
            String repo,
            long number,
            long commentId,
            PullsCreateReplyForReviewCommentRequest body);

    /** Compares two commits; its merge base is the old side of a pull request's diff. */
    CommitComparison compare(String token, String owner, String repo, String base, String head);

    /**
     * Reads a git reference such as {@code heads/main}; a missing branch is {@link
     * FailureKind#NOT_FOUND}.
     */
    GitRef ref(String token, String owner, String repo, String ref);

    /** Lists one page of Actions runs for a commit. */
    Page<WorkflowRun> runs(
            String token, String owner, String repo, String sha, int page, int perPage);

    /** Lists a commit's Actions runs up to a most, saying whether none was left unread. */
    default Listing<WorkflowRun> runsUpTo(
            String token, String owner, String repo, String sha, int most) {
        return Listing.read(most, (page, size) -> runs(token, owner, repo, sha, page, size));
    }

    /** Lists one page of jobs in an Actions run. */
    Page<Job> jobs(String token, String owner, String repo, long runId, int page, int perPage);

    /** Lists an Actions run's jobs up to a most, saying whether none was left unread. */
    default Listing<Job> jobsUpTo(String token, String owner, String repo, long runId, int most) {
        return Listing.read(most, (page, size) -> jobs(token, owner, repo, runId, page, size));
    }

    /**
     * Reads a job log's last bytes, at most as many as asked; the log's own host is sent no
     * credential.
     */
    JobLog jobLogs(String token, String owner, String repo, long jobId, int tailBytes);
}
