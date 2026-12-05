package org.fuin.porelo.forge.forgejo;

import java.net.URI;
import java.time.Instant;
import java.util.List;
import org.fuin.porelo.forge.forgejo.model.ActionRun;
import org.fuin.porelo.forge.forgejo.model.ActionRunJob;
import org.fuin.porelo.forge.forgejo.model.Branch;
import org.fuin.porelo.forge.forgejo.model.CreatePullRequestOption;
import org.fuin.porelo.forge.forgejo.model.CreatePullReviewOptions;
import org.fuin.porelo.forge.forgejo.model.PullRequest;
import org.fuin.porelo.forge.forgejo.model.PullReview;
import org.fuin.porelo.forge.forgejo.model.PullReviewComment;
import org.fuin.porelo.forge.forgejo.model.Repository;
import org.fuin.porelo.forge.forgejo.model.User;

/**
 * The Forgejo calls a caller makes for reviews and builds, as {@link ForgejoClient} makes them. A
 * caller depends on this interface and mocks it in its tests, so it never sees Forgejo's wire
 * format; every call fails with a {@link ForgejoException} whose {@link ForgejoException#kind()}
 * says what the failure means. Owner, repository and branch names that are blank or a dot segment
 * are refused before anything is sent.
 */
public interface Forgejo {

    /** Returns this instance's web root, such as {@code https://example.org/forgejo/}. */
    URI webRoot();

    /** Returns the endpoint a person signs in at, by authorization code with PKCE. */
    URI authorizeEndpoint();

    /** Returns the endpoint that exchanges an authorization code for an access token. */
    URI accessTokenEndpoint();

    /**
     * Returns the same calls, each ending by the deadline: a request's timeout is cut to the time
     * left, and none is sent once it passed, so one budget covers several calls.
     */
    Forgejo within(Instant deadline);

    /** Reads a repository, with its default branch. */
    Repository repository(String token, String owner, String repo);

    /** Reads the authenticated account. */
    User user(String token);

    /** Lists one page of pull requests in the requested state. */
    Page<PullRequest> pulls(
            String token, String owner, String repo, String state, int page, int limit);

    /** Reads a pull request. */
    PullRequest pull(String token, String owner, String repo, long index);

    /** Creates a pull request. */
    PullRequest createPull(String token, String owner, String repo, CreatePullRequestOption body);

    /** Lists one page of reviews. */
    Page<PullReview> reviews(
            String token, String owner, String repo, long index, int page, int limit);

    /** Reads the comments of a review. */
    List<PullReviewComment> reviewComments(
            String token, String owner, String repo, long index, long id);

    /** Creates a review with its optional inline comments. */
    PullReview createReview(
            String token, String owner, String repo, long index, CreatePullReviewOptions body);

    /** Reads a branch; a missing branch is {@link FailureKind#NOT_FOUND}. */
    Branch branch(String token, String owner, String repo, String branch);

    /** Lists one page of Actions runs for a commit. */
    Page<ActionRun> runs(String token, String owner, String repo, String sha, int page, int limit);

    /** Lists a commit's Actions runs up to a most, saying whether none was left unread. */
    default Listing<ActionRun> runsUpTo(
            String token, String owner, String repo, String sha, int most) {
        return Listing.read(most, (page, size) -> runs(token, owner, repo, sha, page, size));
    }

    /** Reads all jobs of an Actions run, which Forgejo answers in one list. */
    List<ActionRunJob> jobs(String token, String owner, String repo, long runId);

    /** Reads a job log's last bytes, at most as many as asked. */
    JobLog jobLogs(String token, String owner, String repo, long jobId, int tailBytes);
}
