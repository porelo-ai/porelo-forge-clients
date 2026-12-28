package org.fuin.porelo.forge.forgejo;

import java.net.URI;
import java.time.Instant;
import java.util.List;
import org.fuin.porelo.forge.forgejo.model.ActionRun;
import org.fuin.porelo.forge.forgejo.model.ActionRunJob;
import org.fuin.porelo.forge.forgejo.model.Branch;
import org.fuin.porelo.forge.forgejo.model.Comment;
import org.fuin.porelo.forge.forgejo.model.Commit;
import org.fuin.porelo.forge.forgejo.model.CreateForkOption;
import org.fuin.porelo.forge.forgejo.model.CreateIssueCommentOption;
import org.fuin.porelo.forge.forgejo.model.CreateKeyOption;
import org.fuin.porelo.forge.forgejo.model.CreatePullRequestOption;
import org.fuin.porelo.forge.forgejo.model.CreatePullReviewOptions;
import org.fuin.porelo.forge.forgejo.model.CreateRepoOption;
import org.fuin.porelo.forge.forgejo.model.DeployKey;
import org.fuin.porelo.forge.forgejo.model.Organization;
import org.fuin.porelo.forge.forgejo.model.OrganizationPermissions;
import org.fuin.porelo.forge.forgejo.model.PublicKey;
import org.fuin.porelo.forge.forgejo.model.PullRequest;
import org.fuin.porelo.forge.forgejo.model.PullReview;
import org.fuin.porelo.forge.forgejo.model.PullReviewComment;
import org.fuin.porelo.forge.forgejo.model.Repository;
import org.fuin.porelo.forge.forgejo.model.ServerVersion;
import org.fuin.porelo.forge.forgejo.model.User;
import org.jspecify.annotations.Nullable;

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

    /**
     * Returns a copy with this bound on successful JSON answers, keeping every other setting,
     * including the deadline. Logs are unaffected.
     *
     * @param mostAnswerBytes the most bytes a successful JSON answer may have
     * @throws IllegalArgumentException if the bound is not positive or exceeds {@link
     *     ForgejoClient#DEFAULT_MOST_ANSWER_BYTES}
     */
    Forgejo withMostAnswerBytes(int mostAnswerBytes);

    /**
     * Reads the server's version, such as {@code 17.0.1+gitea-1.22.0}, for a caller whose request
     * an older Forgejo accepts and only partly keeps.
     */
    ServerVersion version(String token);

    /** Creates a repository in an organization. */
    Repository createRepository(String token, String org, CreateRepoOption body);

    /** Reads a repository, with its default branch. */
    Repository repository(String token, String owner, String repo);

    /** Reads the authenticated account. */
    User user(String token);

    /** Reads an account's public profile; Forgejo asks for a token for it too. */
    User profile(String token, String login);

    /** Lists one page of an account's public SSH keys; Forgejo asks for a token for it too. */
    Page<PublicKey> userKeys(String token, String login, int page, int limit);

    /**
     * Reads an account's public SSH keys without a token, as the lines of the page {@code
     * <login>.keys} beside the API; a missing login is {@link FailureKind#NOT_FOUND}.
     */
    List<String> plainKeys(String login);

    /** Reads an organization. */
    Organization organization(String token, String org);

    /**
     * Reads an account's permissions in an organization; {@code isOwner()} is null for anyone but
     * an owner.
     */
    OrganizationPermissions organizationPermissions(String token, String login, String org);

    /**
     * Lists one page of pull requests in the requested state, in the order {@code sort} names
     * ({@code newest} lists the newest created first), or in Forgejo's own order when it is null.
     */
    Page<PullRequest> pulls(
            String token,
            String owner,
            String repo,
            String state,
            @Nullable String sort,
            int page,
            int limit);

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

    /**
     * Lists one page of an organization's repositories, each with its name and original address.
     */
    Page<Repository> orgRepositories(String token, String org, int page, int limit);

    /**
     * Lists one page of the repositories a token reaches: its account's own, those it collaborates
     * on and those a team gives it. Whether one is private or empty, its permissions and its
     * default branch are null when Forgejo sends none; an empty one may name a default branch.
     */
    Page<Repository> userRepositories(String token, int page, int limit);

    /** Lists one page of a repository's deploy keys. */
    Page<DeployKey> deployKeys(String token, String owner, String repo, int page, int limit);

    /** Adds a deploy key to a repository, read-only when the body says so. */
    DeployKey addDeployKey(String token, String owner, String repo, CreateKeyOption body);

    /** Deletes a repository's deploy key by its id. */
    void deleteDeployKey(String token, String owner, String repo, long id);

    /**
     * Lists one page of a repository's commits on its default branch, newest first; a limit of one
     * proves a token reaches the repository's code.
     */
    Page<Commit> commits(String token, String owner, String repo, int page, int limit);

    /** Lists one page of a repository's direct forks, each with its owner, name and parent. */
    Page<Repository> forks(String token, String owner, String repo, int page, int limit);

    /**
     * Forks a repository into the authenticated account, or into the organization the body names.
     */
    Repository fork(String token, String owner, String repo, CreateForkOption body);

    /**
     * Reads a pull request's general comments, all in one answer, since Forgejo pages none; only
     * those updated since the given time when it is given.
     */
    List<Comment> issueComments(
            String token, String owner, String repo, long index, @Nullable Instant since);

    /**
     * Writes a plain comment on a pull request, by its index, and answers it. A comment whose
     * answer was lost after sending is {@link FailureKind#WRITE_OUTCOME_UNKNOWN}: it may stand, so
     * a caller looks for it in {@link #issueComments} before writing it again.
     */
    Comment createIssueComment(
            String token, String owner, String repo, long index, CreateIssueCommentOption body);

    /** Closes a pull request without merging it, and answers it as it then stands. */
    PullRequest closePull(String token, String owner, String repo, long index);
}
