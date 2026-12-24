package org.fuin.porelo.forge.github;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.fuin.porelo.forge.github.model.ApiOverview;
import org.fuin.porelo.forge.github.model.AppsListReposAccessibleToInstallation200ResponseRepositoriesInner;
import org.fuin.porelo.forge.github.model.Commit;
import org.fuin.porelo.forge.github.model.CommitComparison;
import org.fuin.porelo.forge.github.model.DeployKey;
import org.fuin.porelo.forge.github.model.FullRepository;
import org.fuin.porelo.forge.github.model.GitRef;
import org.fuin.porelo.forge.github.model.Issue;
import org.fuin.porelo.forge.github.model.IssueComment;
import org.fuin.porelo.forge.github.model.IssueField;
import org.fuin.porelo.forge.github.model.IssuesCreateLabelRequest;
import org.fuin.porelo.forge.github.model.IssuesCreateRequest;
import org.fuin.porelo.forge.github.model.IssuesUpdate200Response;
import org.fuin.porelo.forge.github.model.IssuesUpdateCommentRequest;
import org.fuin.porelo.forge.github.model.IssuesUpdateLabelRequest;
import org.fuin.porelo.forge.github.model.IssuesUpdateRequest;
import org.fuin.porelo.forge.github.model.Job;
import org.fuin.porelo.forge.github.model.KeySimple;
import org.fuin.porelo.forge.github.model.Label;
import org.fuin.porelo.forge.github.model.MinimalRepository;
import org.fuin.porelo.forge.github.model.OrgMembership;
import org.fuin.porelo.forge.github.model.PullRequest;
import org.fuin.porelo.forge.github.model.PullRequestReview;
import org.fuin.porelo.forge.github.model.PullRequestReviewComment;
import org.fuin.porelo.forge.github.model.PullRequestSimple;
import org.fuin.porelo.forge.github.model.PullsCreateReplyForReviewCommentRequest;
import org.fuin.porelo.forge.github.model.PullsCreateRequest;
import org.fuin.porelo.forge.github.model.PullsCreateReviewCommentRequest;
import org.fuin.porelo.forge.github.model.ReposCreateDeployKeyRequest;
import org.fuin.porelo.forge.github.model.ReposCreateForkRequest;
import org.fuin.porelo.forge.github.model.ReposCreateInOrgRequest;
import org.fuin.porelo.forge.github.model.Repository;
import org.fuin.porelo.forge.github.model.SshSigningKey;
import org.fuin.porelo.forge.github.model.UsersGetAuthenticated200Response;
import org.fuin.porelo.forge.github.model.WorkflowRun;
import org.jspecify.annotations.Nullable;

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

    /**
     * Returns a copy with this bound on successful JSON answers, keeping every other setting,
     * including the deadline. Logs are unaffected.
     *
     * @param mostAnswerBytes the most bytes a successful JSON answer may have
     * @throws IllegalArgumentException if the bound is not positive or exceeds {@link
     *     GitHubClient#DEFAULT_MOST_ANSWER_BYTES}
     */
    GitHub withMostAnswerBytes(int mostAnswerBytes);

    /** Reads a repository, with its default branch. */
    FullRepository repository(String token, String owner, String repo);

    /** Creates a pull request. */
    PullRequest createPull(String token, String owner, String repo, PullsCreateRequest body);

    /** Reads the authenticated public or private account, as selected by GitHub. */
    UsersGetAuthenticated200Response user(String token);

    /** Reads a pull request. */
    PullRequest pull(String token, String owner, String repo, long number);

    /** Lists one page of a repository's pull requests of every head, in the requested state. */
    Page<PullRequestSimple> pulls(
            String token, String owner, String repo, String state, int page, int perPage);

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

    /** Creates a repository in an organization. */
    FullRepository createRepository(String token, String org, ReposCreateInOrgRequest body);

    /**
     * Reads the scopes a classic token holds; empty when GitHub names none, as for a fine-grained
     * token or an App's, which hold permissions instead.
     */
    Optional<List<String>> scopes(String token);

    /** Reads an account's public profile, without a token. */
    UsersGetAuthenticated200Response profile(String login);

    /**
     * Reads what the instance publishes about itself, without a token: its {@code sshKeys}, the
     * lines of its ssh host keys, and their {@code sshKeyFingerprints} among it. Either is null
     * where the instance names none.
     */
    ApiOverview meta();

    /** Reads the authenticated account's membership in an organization. */
    OrgMembership membership(String token, String org);

    /** Reads an account's membership in an organization: an owner is an active {@code admin}. */
    OrgMembership orgMembership(String token, String org, String login);

    /** Lists one page of an account's public SSH authentication keys, without a token. */
    Page<KeySimple> userKeys(String login, int page, int perPage);

    /**
     * Reads an account's public SSH authentication keys without a token, as the lines of the page
     * {@code <login>.keys} on the web host, which no API rate limit counts; a missing login is
     * {@link FailureKind#NOT_FOUND}.
     */
    List<String> plainKeys(String login);

    /** Lists one page of an account's public SSH signing keys, without a token. */
    Page<SshSigningKey> signingKeys(String login, int page, int perPage);

    /** Lists one page of a repository's deploy keys. */
    Page<DeployKey> deployKeys(String token, String owner, String repo, int page, int perPage);

    /**
     * Adds a deploy key to a repository. GitHub lets it read and write unless the body sets {@code
     * read_only} to true, and a key that writes acts with an administrator's rights: set it for a
     * key that only reads.
     */
    DeployKey addDeployKey(
            String token, String owner, String repo, ReposCreateDeployKeyRequest body);

    /** Deletes a repository's deploy key by its id. */
    void deleteDeployKey(String token, String owner, String repo, long id);

    /**
     * Lists one page of a repository's commits on its default branch, newest first; one per page
     * proves a token reaches the repository's code.
     */
    Page<Commit> commits(String token, String owner, String repo, int page, int perPage);

    /**
     * Forks a repository into the authenticated account, or into the organization the body names;
     * within the repository's own organization the body must name the fork anew. GitHub answers 202
     * with the fork at once and copies its content afterwards.
     */
    FullRepository fork(String token, String owner, String repo, ReposCreateForkRequest body);

    /**
     * Lists one page of a repository's direct forks, newest first as GitHub orders them, each with
     * its owner and name; the asked repository is their parent.
     */
    Page<MinimalRepository> forks(String token, String owner, String repo, int page, int perPage);

    /**
     * Lists one page of a pull request's general comments, those GitHub keeps on its issue; with a
     * time, only those changed at or after it.
     */
    Page<IssueComment> issueComments(
            String token,
            String owner,
            String repo,
            long number,
            @Nullable Instant since,
            int page,
            int perPage);

    /**
     * Writes a plain comment on a pull request, by its number, and answers it. A comment whose
     * answer was lost after sending is {@link FailureKind#WRITE_OUTCOME_UNKNOWN}: it may stand, so
     * a caller looks for it in {@link #issueComments} before writing it again.
     */
    IssueComment createIssueComment(
            String token, String owner, String repo, long number, IssuesUpdateCommentRequest body);

    /** Closes a pull request without merging it, and answers it as it then stands. */
    PullRequest closePull(String token, String owner, String repo, long number);

    /**
     * Lists one page of the repositories a token reaches: its account's own, those it collaborates
     * on and its organizations'. Permissions are null when GitHub sends none; the default branch is
     * named for an empty repository too.
     */
    Page<Repository> userRepositories(String token, int page, int perPage);

    /**
     * Lists one page of the repositories a GitHub App installation token reaches; one per page
     * proves the installation reaches any.
     */
    Page<AppsListReposAccessibleToInstallation200ResponseRepositoriesInner>
            installationRepositories(String installationToken, int page, int perPage);

    /** Lists one page of a repository's labels, each with its name, color and description. */
    Page<Label> labels(String token, String owner, String repo, int page, int perPage);

    /**
     * Creates a repository label; its color is six hexadecimal digits without a leading {@code #}.
     */
    Label createLabel(String token, String owner, String repo, IssuesCreateLabelRequest label);

    /**
     * Deletes a repository label by its name, sent as one path segment whatever it holds, such as a
     * slash.
     */
    void deleteLabel(String token, String owner, String repo, String name);

    /**
     * Changes a repository label named by its current name, sent as one path segment: {@code
     * newName}, color and description, a part left null not sent. An issue carrying the label
     * carries it under its new name, as measured.
     */
    Label updateLabel(
            String token, String owner, String repo, String name, IssuesUpdateLabelRequest label);

    /**
     * Lists an organization's issue fields, each with its id, name, data type and, for a select
     * field, its options; GitHub answers them all at once, unpaged.
     */
    List<IssueField> issueFields(String token, String org);

    /**
     * Reads a page of a repository's issues, sorted by their last update, newest first. GitHub
     * lists pull requests here too; a caller tells them by {@code pullRequest}.
     *
     * @param state {@code open}, {@code closed} or {@code all}; null reads GitHub's default, open
     * @param labels label names an issue must all carry; null or empty asks for none, and a name
     *     may not be blank or hold a comma, which GitHub would split
     * @param since only issues updated at or after this moment; null asks for all
     */
    Page<Issue> issues(
            String token,
            String owner,
            String repo,
            @Nullable String state,
            @Nullable List<String> labels,
            @Nullable Instant since,
            int page,
            int perPage);

    /**
     * Reads a page of a repository's issues as {@link #issues} does, sent with the entity tag of
     * the caller's last read, so GitHub answers 304 when nothing changed.
     *
     * @param etag the tag the last answer carried, or null for a first read
     */
    Conditional<Page<Issue>> issuesIfChanged(
            String token,
            String owner,
            String repo,
            @Nullable String state,
            @Nullable List<String> labels,
            @Nullable Instant since,
            int page,
            int perPage,
            @Nullable String etag);

    /** Reads one issue by its number. */
    Issue issue(String token, String owner, String repo, long issueNumber);

    /**
     * Creates an issue. GitHub drops labels in silence for an account without push access to the
     * repository.
     */
    Issue createIssue(String token, String owner, String repo, IssuesCreateRequest body);

    /**
     * Changes an issue; a field left null stays as it is. Closing takes {@code state} {@code
     * closed} with {@code stateReason} {@code completed} or {@code not_planned}.
     */
    IssuesUpdate200Response updateIssue(
            String token, String owner, String repo, long issueNumber, IssuesUpdateRequest body);

    /**
     * Reads an issue's parent. GitHub answers 404 for an issue without one, as for a missing issue;
     * an issue's {@code parentIssueUrl} says beforehand whether it has one.
     */
    Issue parentIssue(String token, String owner, String repo, long issueNumber);

    /** Reads a page of an issue's sub-issues, in their order. */
    Page<Issue> subIssues(
            String token, String owner, String repo, long issueNumber, int page, int perPage);

    /**
     * Makes an issue of the same owner, named by its {@code id}, not its number, a sub-issue of
     * this one.
     *
     * @param replaceParent whether to move it from a parent it already has, which GitHub refuses
     *     otherwise
     * @return the parent issue
     */
    Issue addSubIssue(
            String token,
            String owner,
            String repo,
            long issueNumber,
            long subIssueId,
            boolean replaceParent);

    /**
     * Removes a sub-issue, named by its {@code id}, from this issue.
     *
     * @return the parent issue
     */
    Issue removeSubIssue(
            String token, String owner, String repo, long issueNumber, long subIssueId);

    /**
     * Moves a sub-issue, named by its {@code id}, after or before another sub-issue of this issue;
     * exactly one of {@code afterId} and {@code beforeId} is given.
     *
     * @return the parent issue
     */
    Issue reprioritizeSubIssue(
            String token,
            String owner,
            String repo,
            long issueNumber,
            long subIssueId,
            @Nullable Long afterId,
            @Nullable Long beforeId);

    /** Reads a page of the issues this issue is blocked by. */
    Page<Issue> blockedBy(
            String token, String owner, String repo, long issueNumber, int page, int perPage);

    /**
     * Marks this issue as blocked by another, named by its {@code id}, not its number.
     *
     * @return this issue, the one now blocked, as GitHub answers it
     */
    Issue addBlockedBy(
            String token, String owner, String repo, long issueNumber, long blockingIssueId);

    /**
     * Removes the issue named by its {@code id} from those this issue is blocked by.
     *
     * @return this issue, the one no longer blocked by it, as GitHub answers it
     */
    Issue removeBlockedBy(
            String token, String owner, String repo, long issueNumber, long blockingIssueId);

    /**
     * Reads a page of an organization project's items, sent with the entity tag of the caller's
     * last read, so GitHub answers 304 when nothing changed. A caller polls the first page to learn
     * whether the project changed; the board itself is read through GraphQL.
     *
     * @param after the cursor of the page to read, null for the first
     * @param etag the tag the last answer carried, or null for a first read
     */
    Conditional<CursorPage<ProjectItemSummary>> projectItemsIfChanged(
            String token,
            String org,
            int projectNumber,
            @Nullable String after,
            int perPage,
            @Nullable String etag);

    /**
     * Reads a page of an organization project's items as {@link #projectItemsIfChanged(String,
     * String, int, String, int, String)} does, with the values of the fields named. A change of any
     * of those values, of an item's issue or of the items themselves changes the tag; named, the
     * fields also keep an unchanged project's tag stable from read to read.
     *
     * @param fieldIds the fields' numeric ids, {@link GitHubGraphQl.ProjectField#databaseId()}, at
     *     most {@value GitHubClient#MAX_FIELDS}; empty names none
     * @param etag the tag the last answer carried, or null for a first read
     */
    Conditional<CursorPage<ProjectItemSummary>> projectItemsIfChanged(
            String token,
            String org,
            int projectNumber,
            @Nullable String after,
            int perPage,
            List<Long> fieldIds,
            @Nullable String etag);

    /**
     * Uploads a file, which belongs to no issue until a text links it. GitHub takes the types of
     * {@link AttachmentType} alone and refuses a file too large itself. This works on github.com;
     * for any other host the call is refused before anything is sent. A lost answer is {@link
     * FailureKind#WRITE_OUTCOME_UNKNOWN}; no call deletes an uploaded file.
     *
     * @param repositoryId the numeric id of the repository whose readers may see the file
     * @param name the file's name, whose ending has to fit the type
     * @param bytes the file, which stays the caller's to close; what it throws comes back as the
     *     cause of an {@link java.io.UncheckedIOException}, an {@link Error} as it is
     * @param length how many bytes the stream holds; the call fails when it holds more or fewer
     */
    Attachment uploadAttachment(
            String token,
            long repositoryId,
            String name,
            AttachmentType type,
            InputStream bytes,
            long length);

    /**
     * Downloads an attachment an issue's text links. An uploaded one is found where GitHub shows it
     * in the issue as a picture or a player, else the call fails as {@link
     * FailureKind#ATTACHMENT_NOT_SHOWN}; GitHub's read may lag up to a minute behind a change of
     * the text. A file attached on GitHub's page comes from a public repository alone, since GitHub
     * gives it to no token; for a private one the call is refused. This works on github.com; for
     * any other host the call is refused before anything is sent.
     *
     * @param link one of the forms of {@link AttachmentLink}
     * @param into takes the bytes as they come and stays the caller's to close; after a failure it
     *     may hold a part of the file. What it throws stops the download and comes back as the
     *     cause of an {@link java.io.UncheckedIOException}, an {@link Error} as it is.
     */
    DownloadedAttachment downloadAttachment(
            String token, String owner, String repo, long issueNumber, URI link, OutputStream into);
}
