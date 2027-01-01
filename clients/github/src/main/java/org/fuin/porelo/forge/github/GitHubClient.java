package org.fuin.porelo.forge.github;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.ConnectException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient.Redirect;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.fuin.porelo.forge.common.ForgeAnswer;
import org.fuin.porelo.forge.common.ScrubbedFailure;
import org.fuin.porelo.forge.github.model.*;
import org.fuin.porelo.forge.http.Http;
import org.fuin.porelo.forge.http.Retry;
import org.fuin.porelo.forge.http.Route;
import org.fuin.porelo.forge.http.Sent;
import org.jspecify.annotations.Nullable;

/**
 * Synchronous GitHub API calls. The caller owns the transport and supplies a token per call.
 *
 * <p>An instance is immutable: one may serve several threads at once, as long as the {@code
 * HttpClient} it was given can, which the JDK's can.
 */
public final class GitHubClient implements GitHub {
    static final URI WEB = URI.create("https://github.com/");

    /** The keyword anywhere in a GraphQL document, which makes the whole document a write. */
    private static final Pattern MUTATION =
            Pattern.compile("(?<![A-Za-z0-9_])mutation(?![A-Za-z0-9_])");

    private static final Pattern NEXT_LINK =
            Pattern.compile("rel=\"?next\"?(\\s|;|,|$)", Pattern.CASE_INSENSITIVE);
    private static final Pattern LINK = Pattern.compile("<([^>]*)>([^,<]*)");

    /** Visible ASCII, with spaces only inside, as a weak tag such as {@code W/"abc"} allows. */
    private static final Pattern ENTITY_TAG =
            Pattern.compile("[\\x21-\\x7e]([\\x20-\\x7e]*[\\x21-\\x7e])?");

    private static final Pattern ACCEPTED_PERMISSIONS =
            Pattern.compile("[a-z_]+=[a-z_]+(\\s*[;,]\\s*[a-z_]+=[a-z_]+)*");

    /**
     * The timeout each request carries when the caller names none; it holds until the answer's body
     * is read.
     */
    public static final Duration DEFAULT_REQUEST_TIMEOUT = Duration.ofSeconds(60);

    /** How many request timeouts a request may take whose bytes have no small bound, as a log's. */
    private static final int LONG_REQUEST_TIMEOUTS = 5;

    /**
     * How long to wait after a rate limit whose answer names no wait, when the caller names none.
     */
    public static final Duration DEFAULT_RATE_LIMIT_DELAY = Duration.ofMinutes(1);

    private static final String JSON = "application/vnd.github+json";

    /** Asks for texts as GitHub shows them, beside or instead of their Markdown. */
    private static final String HTML = "application/vnd.github.html+json";

    /**
     * The only API whose attachments are known; a token never goes to its upload host for another.
     */
    private static final String API_OF_ATTACHMENTS = "https://api.github.com/";

    private static final String UPLOADS = "https://uploads.github.com/";
    private static final Pattern PAGE_STORE =
            Pattern.compile("https://objects\\.githubusercontent\\.com/[^#\\s]*");

    /** The default successful-answer bound, up to what one Java array holds. */
    public static final int DEFAULT_MOST_ANSWER_BYTES = BoundedBytes.MOST;

    private static final String API_VERSION = "2026-03-10";

    private final URI base;
    private final URI web;
    private final Http http;
    private final ObjectMapper json;
    private final Duration requestTimeout;
    private final Duration rateLimitDelay;
    private final int mostAnswerBytes;

    private final @Nullable Instant deadline;
    private final @Nullable Consumer<Exchange> listener;
    private final Retry retry;

    /** Creates a lenient reader with an API base such as {@code https://api.github.com/}. */
    public GitHubClient(URI base, Http http) {
        this(base, http, Strictness.LENIENT);
    }

    /**
     * Creates a reader for github.com's web pages beside the API; the supplied transport must never
     * follow redirects automatically.
     */
    public GitHubClient(URI base, Http http, Strictness strictness) {
        this(base, WEB, http, strictness);
    }

    /**
     * Creates a reader with the web base its key pages are read from, such as {@code
     * https://github.com/}; the supplied transport must never follow redirects automatically.
     */
    public GitHubClient(URI base, URI web, Http http, Strictness strictness) {
        this(base, web, http, strictness, DEFAULT_REQUEST_TIMEOUT, DEFAULT_RATE_LIMIT_DELAY);
    }

    /**
     * Creates a reader with its own time limits; the supplied transport must never follow redirects
     * automatically.
     *
     * @param requestTimeout the timeout each request carries, its answer's body included; a job log
     *     has five times as long
     * @param rateLimitDelay how long to wait after a rate limit whose answer names no wait
     */
    public GitHubClient(
            URI base,
            URI web,
            Http http,
            Strictness strictness,
            Duration requestTimeout,
            Duration rateLimitDelay) {
        this.requestTimeout = requirePositive(requestTimeout, "request timeout");
        this.rateLimitDelay = requirePositive(rateLimitDelay, "rate-limit delay");
        this.base = root(base, "API base");
        this.web = root(web, "web base");
        this.http = Objects.requireNonNull(http, "http");
        if (http.followRedirects() != Redirect.NEVER) {
            throw new IllegalArgumentException("The HTTP client must use Redirect.NEVER");
        }
        json = GitHubJson.mapper(strictness);
        deadline = null;
        mostAnswerBytes = DEFAULT_MOST_ANSWER_BYTES;
        listener = null;
        retry = Retry.STANDARD;
    }

    private GitHubClient(GitHubClient from, @Nullable Instant deadline, int mostAnswerBytes) {
        this(from, deadline, mostAnswerBytes, from.listener, from.retry);
    }

    private GitHubClient(
            GitHubClient from,
            @Nullable Instant deadline,
            int mostAnswerBytes,
            @Nullable Consumer<Exchange> listener,
            Retry retry) {
        base = from.base;
        web = from.web;
        http = from.http;
        json = from.json;
        requestTimeout = from.requestTimeout;
        rateLimitDelay = from.rateLimitDelay;
        this.deadline = deadline;
        this.mostAnswerBytes = mostAnswerBytes;
        this.listener = listener;
        this.retry = Objects.requireNonNull(retry, "retry");
    }

    /**
     * Returns a copy that tries a read again as this says, keeping every other setting; {@link
     * Retry#NONE} sends each request once. A read is tried again when its connection was lost or
     * never made or GitHub answered 5xx, within the deadline, each page of a list and each step of
     * a job log by itself. A write, a timeout, a rate limit and any other failure reach the caller
     * at once.
     *
     * @param retry how often and after what waits, {@link Retry#STANDARD} by default
     */
    public GitHubClient withRetry(Retry retry) {
        return new GitHubClient(this, deadline, mostAnswerBytes, listener, retry);
    }

    /**
     * Returns a copy that tells the listener of every answer it reads, REST and GraphQL, keeping
     * every other setting; {@link #within} and {@link #withMostAnswerBytes} keep the listener. The
     * listener is called on the calling thread once the answer is read, before the call returns or
     * fails, so it is called from several threads at once when the client serves several. An
     * exception it throws changes no call: it goes to the calling thread's uncaught exception
     * handler, so a read still returns its value, a saved write is not reported as failed and a
     * refusal keeps its own failure.
     *
     * @param listener what is told of each answer, replacing any listener this client has
     */
    public GitHubClient withListener(Consumer<Exchange> listener) {
        return new GitHubClient(
                this,
                deadline,
                mostAnswerBytes,
                Objects.requireNonNull(listener, "listener"),
                retry);
    }

    /** Tells the listener of an answer that failed the call while it was read. */
    private GitHubException told(
            GitHubException failure, String method, URI uri, int status, long bytes, long started) {
        answered(method, uri, status, bytes, started);
        return failure;
    }

    /**
     * Tells the listener of an answer, if one came; the listener's own failure goes to the calling
     * thread's uncaught exception handler, never to the call.
     */
    private void answered(String method, URI uri, int status, long bytes, long started) {
        answered(method, uri.getRawPath(), status, bytes, started);
    }

    private void answered(String method, String path, int status, long bytes, long started) {
        Consumer<Exchange> current = listener;
        if (current == null || status == 0) return;
        Exchange exchange =
                new Exchange(
                        method, path, status, bytes, Duration.ofNanos(System.nanoTime() - started));
        try {
            current.accept(exchange);
        } catch (RuntimeException listenerFailure) {
            Thread thread = Thread.currentThread();
            thread.getUncaughtExceptionHandler().uncaughtException(thread, listenerFailure);
        }
    }

    /** What every request is sent through. */
    Http http() {
        return http;
    }

    /** The deadline every request ends by, or null for none. */
    @Nullable Instant deadline() {
        return deadline;
    }

    /** How long to wait after a rate limit whose answer names no wait. */
    Duration rateLimitDelay() {
        return rateLimitDelay;
    }

    /**
     * Returns a client whose every request ends by the deadline, or by this client's own when that
     * is earlier: each request's timeout is cut to the time left, and a request once the deadline
     * passed is not sent.
     */
    @Override
    public GitHubClient within(Instant deadline) {
        Objects.requireNonNull(deadline, "deadline");
        return new GitHubClient(
                this,
                this.deadline != null && this.deadline.isBefore(deadline)
                        ? this.deadline
                        : deadline,
                mostAnswerBytes);
    }

    /**
     * Returns a copy with this bound on successful JSON answers, keeping every other setting,
     * including the deadline. Logs are unaffected.
     *
     * @param mostAnswerBytes the most bytes a successful JSON answer may have
     * @throws IllegalArgumentException if the bound is not positive or exceeds {@link
     *     #DEFAULT_MOST_ANSWER_BYTES}
     */
    @Override
    public GitHubClient withMostAnswerBytes(int mostAnswerBytes) {
        if (mostAnswerBytes <= 0 || mostAnswerBytes > DEFAULT_MOST_ANSWER_BYTES) {
            throw new IllegalArgumentException(
                    "The answer bound must be positive and at most " + DEFAULT_MOST_ANSWER_BYTES);
        }
        return new GitHubClient(this, deadline, mostAnswerBytes);
    }

    /** The timeout of the next request: the configured one, cut to the deadline's time left. */
    private TimeLimit timeout() {
        return timeout(requestTimeout);
    }

    /** The timeout of a request with no small bound on its bytes, cut to the deadline too. */
    private TimeLimit longTimeout() {
        return timeout(requestTimeout.multipliedBy(LONG_REQUEST_TIMEOUTS));
    }

    /** A request's timeout, whether the deadline cut it, and the nano time it was made at. */
    private record TimeLimit(Duration time, boolean cut, long since) {
        TimeLimit(Duration time, boolean cut) {
            this(time, cut, System.nanoTime());
        }

        /** Whether the deadline ended the request, not a shorter timeout of the transport. */
        boolean ranOutAtDeadline() {
            return cut && System.nanoTime() - since >= time.toNanos();
        }
    }

    private TimeLimit timeout(Duration whole) {
        if (deadline == null) {
            return new TimeLimit(whole, false);
        }
        Duration left = Duration.between(Instant.now(), deadline);
        if (left.isNegative() || left.isZero()) {
            throw new GitHubException(0, "GitHub request not sent: the call's deadline passed")
                    .onExpiredDeadline(true);
        }
        return left.compareTo(whole) < 0 ? new TimeLimit(left, true) : new TimeLimit(whole, false);
    }

    /**
     * Creates a lenient client from the instance's web address, such as {@code https://github.com/}
     * or a GitHub Enterprise Server's root, deriving the API base: {@code https://api.github.com/}
     * for github.com, {@code <root>api/v3/} otherwise. An address with credentials, a query or a
     * fragment is refused; the transport must never follow redirects automatically.
     */
    public static GitHubClient forWeb(URI web, Http http) {
        URI root = webRoot(web);
        return new GitHubClient(apiOf(root, "api/v3/"), root, http, Strictness.LENIENT);
    }

    /** The API base of a web root: github.com's own host, or a path below an Enterprise root. */
    static URI apiOf(URI root, String enterprisePath) {
        if (!isGitHubs(root, "github.com") || !root.getRawPath().equals("/")) {
            return root.resolve(enterprisePath);
        }
        return URI.create("https://api.github.com/");
    }

    /**
     * Whether a canonical address is that host of github.com, which answers over https on its
     * default port alone; any other scheme or port of it is refused.
     */
    private static boolean isGitHubs(URI address, String host) {
        if (!address.getHost().equals(host)) return false;
        if (!address.getScheme().equals("https") || address.getPort() != -1) {
            throw new IllegalArgumentException(
                    host + " is reached only over https on its default port");
        }
        return true;
    }

    /** Checks a web address and gives it in its canonical spelling. */
    static URI webRoot(URI web) {
        String scheme = web.getScheme();
        if (!web.isAbsolute()
                || !("https".equalsIgnoreCase(scheme) || "http".equalsIgnoreCase(scheme))
                || web.getHost() == null
                || web.getRawUserInfo() != null
                || web.getRawQuery() != null
                || web.getRawFragment() != null) {
            throw new IllegalArgumentException(
                    "The web address must be http(s) with a host and no credentials, query or"
                            + " fragment");
        }
        return canonical(web);
    }

    /**
     * Creates a lenient client from an API address, {@code https://api.github.com/} or an
     * Enterprise Server's {@code <root>api/v3/}, deriving the web root from it; any other address,
     * or one with credentials, a query or a fragment, is refused.
     */
    public static GitHubClient forApi(URI api, Http http) {
        URI base = webRoot(api);
        URI web;
        if (isGitHubs(base, "api.github.com") && base.getRawPath().equals("/")) {
            web = WEB;
        } else if (base.getRawPath().endsWith("/api/v3/")) {
            web = base.resolve("../../");
        } else {
            throw new IllegalArgumentException(
                    "A GitHub API address is https://api.github.com/ or <root>api/v3/");
        }
        return new GitHubClient(base, web, http, Strictness.LENIENT);
    }

    @Override
    public URI webRoot() {
        return web;
    }

    @Override
    public URI deviceCodeEndpoint() {
        return web.resolve("login/device/code");
    }

    @Override
    public URI accessTokenEndpoint() {
        return web.resolve("login/oauth/access_token");
    }

    @Override
    public JobLog jobLogs(String token, String owner, String repo, long jobId, int tailBytes) {
        if (tailBytes < 0) {
            throw new IllegalArgumentException("The tail must not be negative");
        }
        return jobLogs(token, owner, repo, jobId).last(tailBytes);
    }

    private static Duration requirePositive(Duration duration, String name) {
        if (duration.isNegative() || duration.isZero()) {
            throw new IllegalArgumentException("The " + name + " must be positive");
        }
        return duration;
    }

    /** Lists one page of pull requests in the requested state. */
    @Override
    public Page<PullRequestSimple> pulls(
            String token, String owner, String repo, String state, int page, int perPage) {
        return page(
                token,
                Asked.ofRepo(GitHubRoutes.PULLS_LIST, owner, repo)
                        .query("state=" + segment(state) + paging(page, perPage)),
                PullRequestSimple.class);
    }

    /**
     * Reads the pull requests in a state whose head is a branch, named {@code owner:branch} as
     * GitHub names a head of another fork.
     */
    public Page<PullRequestSimple> pullsOfHead(
            String token,
            String owner,
            String repo,
            String head,
            String state,
            int page,
            int perPage) {
        return page(
                token,
                Asked.ofRepo(GitHubRoutes.PULLS_LIST, owner, repo)
                        .query(
                                "state="
                                        + segment(state)
                                        + "&head="
                                        + segment(head)
                                        + paging(page, perPage)),
                PullRequestSimple.class);
    }

    /** Creates a pull request. */
    public PullRequest createPull(
            String token, String owner, String repo, PullsCreateRequest body) {
        Objects.requireNonNull(body, "body");
        return call(
                token,
                Asked.ofRepo(GitHubRoutes.PULLS_CREATE, owner, repo),
                body,
                json.constructType(PullRequest.class));
    }

    /** Reads a pull request. */
    public PullRequest pull(String token, String owner, String repo, long number) {
        return call(
                token,
                Asked.ofRepo(GitHubRoutes.PULLS_GET, owner, repo, number(number)),
                null,
                json.constructType(PullRequest.class));
    }

    /**
     * Lists one page of a pull request's commits. GitHub's description says the list stops at 250
     * commits, so a caller that needs more reads the branch's commits instead.
     */
    public Page<Commit> pullCommits(
            String token, String owner, String repo, long number, int page, int perPage) {
        return page(
                token,
                Asked.ofRepo(GitHubRoutes.PULLS_LIST_COMMITS, owner, repo, number(number))
                        .query(pageQuery(page, perPage)),
                Commit.class);
    }

    /** Lists one page of reviews. */
    public Page<PullRequestReview> reviews(
            String token, String owner, String repo, long number, int page, int perPage) {
        return page(
                token,
                Asked.ofRepo(GitHubRoutes.PULLS_LIST_REVIEWS, owner, repo, number(number))
                        .query(pageQuery(page, perPage)),
                PullRequestReview.class);
    }

    /** Creates a review, optionally with inline comments. */
    public PullRequestReview createReview(
            String token, String owner, String repo, long number, PullsCreateReviewRequest body) {
        Objects.requireNonNull(body, "body");
        return call(
                token,
                Asked.ofRepo(GitHubRoutes.PULLS_CREATE_REVIEW, owner, repo, number(number)),
                body,
                json.constructType(PullRequestReview.class));
    }

    /** Lists one page of inline review comments. */
    public Page<PullRequestReviewComment> reviewComments(
            String token, String owner, String repo, long number, int page, int perPage) {
        return page(
                token,
                Asked.ofRepo(GitHubRoutes.PULLS_LIST_REVIEW_COMMENTS, owner, repo, number(number))
                        .query(pageQuery(page, perPage)),
                PullRequestReviewComment.class);
    }

    /** Creates an inline comment; its body may contain a GitHub suggestion. */
    public PullRequestReviewComment createReviewComment(
            String token,
            String owner,
            String repo,
            long number,
            PullsCreateReviewCommentRequest body) {
        Objects.requireNonNull(body, "body");
        return call(
                token,
                Asked.ofRepo(GitHubRoutes.PULLS_CREATE_REVIEW_COMMENT, owner, repo, number(number)),
                body,
                json.constructType(PullRequestReviewComment.class));
    }

    /** Replies to an inline review comment. */
    public PullRequestReviewComment replyReviewComment(
            String token,
            String owner,
            String repo,
            long number,
            long commentId,
            PullsCreateReplyForReviewCommentRequest body) {
        Objects.requireNonNull(body, "body");
        return call(
                token,
                Asked.ofRepo(
                        GitHubRoutes.PULLS_CREATE_REPLY_FOR_REVIEW_COMMENT,
                        owner,
                        repo,
                        number(number),
                        number(commentId)),
                body,
                json.constructType(PullRequestReviewComment.class));
    }

    /** Changes the text of an inline review comment. */
    public PullRequestReviewComment updateReviewComment(
            String token,
            String owner,
            String repo,
            long commentId,
            PullsUpdateReviewCommentRequest body) {
        Objects.requireNonNull(body, "body");
        return call(
                token,
                Asked.ofRepo(
                        GitHubRoutes.PULLS_UPDATE_REVIEW_COMMENT, owner, repo, number(commentId)),
                body,
                json.constructType(PullRequestReviewComment.class));
    }

    /** Deletes an inline review comment. */
    public void deleteReviewComment(String token, String owner, String repo, long commentId) {
        delete(
                token,
                Asked.ofRepo(
                        GitHubRoutes.PULLS_DELETE_REVIEW_COMMENT, owner, repo, number(commentId)));
    }

    /** Lists one page of the inline comments of one review. */
    public Page<ReviewComment> reviewCommentsOf(
            String token,
            String owner,
            String repo,
            long number,
            long reviewId,
            int page,
            int perPage) {
        return page(
                token,
                Asked.ofRepo(
                                GitHubRoutes.PULLS_LIST_COMMENTS_FOR_REVIEW,
                                owner,
                                repo,
                                number(number),
                                number(reviewId))
                        .query(pageQuery(page, perPage)),
                ReviewComment.class);
    }

    /**
     * Lists one page of a pull request's general comments, those GitHub keeps on its issue; with a
     * time, only those changed at or after it.
     */
    @Override
    public Page<IssueComment> issueComments(
            String token,
            String owner,
            String repo,
            long number,
            @Nullable Instant since,
            int page,
            int perPage) {
        return page(
                token,
                Asked.ofRepo(GitHubRoutes.ISSUES_LIST_COMMENTS, owner, repo, number(number))
                        .query(
                                (since == null ? "" : "since=" + segment(since.toString()) + "&")
                                        + pageQuery(page, perPage)),
                IssueComment.class);
    }

    /** Writes a general comment on a pull request. */
    @Override
    public IssueComment createIssueComment(
            String token, String owner, String repo, long number, IssuesUpdateCommentRequest body) {
        Objects.requireNonNull(body, "body");
        return call(
                token,
                Asked.ofRepo(GitHubRoutes.ISSUES_CREATE_COMMENT, owner, repo, number(number)),
                body,
                json.constructType(IssueComment.class));
    }

    /** Changes the text of a general comment. */
    public IssueComment updateIssueComment(
            String token,
            String owner,
            String repo,
            long commentId,
            IssuesUpdateCommentRequest body) {
        Objects.requireNonNull(body, "body");
        return call(
                token,
                Asked.ofRepo(GitHubRoutes.ISSUES_UPDATE_COMMENT, owner, repo, number(commentId)),
                body,
                json.constructType(IssueComment.class));
    }

    /** Deletes a general comment. */
    public void deleteIssueComment(String token, String owner, String repo, long commentId) {
        delete(
                token,
                Asked.ofRepo(GitHubRoutes.ISSUES_DELETE_COMMENT, owner, repo, number(commentId)));
    }

    /**
     * Compares two commits; its merge base is the old side of a pull request's diff. Only the first
     * commit and file are asked for, since the answer lists both and the merge base needs neither.
     */
    public CommitComparison compare(
            String token, String owner, String repo, String base, String head) {
        return call(
                token,
                Asked.ofRepo(
                                GitHubRoutes.REPOS_COMPARE_COMMITS,
                                owner,
                                repo,
                                segment(base) + "..." + segment(head))
                        .query("page=1&per_page=1"),
                null,
                json.constructType(CommitComparison.class));
    }

    /** Lists one page of check runs for a commit reference. */
    public Page<CheckRun> checkRuns(
            String token, String owner, String repo, String ref, int page, int perPage) {
        Answered<ChecksListForRef200Response> answer =
                exchange(
                        Objects.requireNonNull(token, "token"),
                        Asked.ofRepo(GitHubRoutes.CHECKS_LIST_FOR_REF, owner, repo, segments(ref))
                                .query(pageQuery(page, perPage)),
                        null,
                        json.constructType(ChecksListForRef200Response.class));
        return envelopePage(
                answer.value().checkRuns(), answer.value().totalCount(), answer, page, perPage);
    }

    /** Creates a check run using a GitHub App installation token. */
    public CheckRun createCheckRun(
            String token, String owner, String repo, ChecksCreateRequest body) {
        Objects.requireNonNull(body, "body");
        return call(
                token,
                Asked.ofRepo(GitHubRoutes.CHECKS_CREATE, owner, repo),
                body,
                json.constructType(CheckRun.class));
    }

    /** Updates a check run using a GitHub App installation token. */
    public CheckRun updateCheckRun(
            String token, String owner, String repo, long checkRunId, ChecksUpdateRequest body) {
        Objects.requireNonNull(body, "body");
        return call(
                token,
                Asked.ofRepo(GitHubRoutes.CHECKS_UPDATE, owner, repo, number(checkRunId)),
                body,
                json.constructType(CheckRun.class));
    }

    /** Lists one page of Actions runs for a commit. */
    public Page<WorkflowRun> runs(
            String token, String owner, String repo, String sha, int page, int perPage) {
        Answered<ActionsListWorkflowRunsForRepo200Response> answer =
                exchange(
                        Objects.requireNonNull(token, "token"),
                        Asked.ofRepo(GitHubRoutes.ACTIONS_LIST_WORKFLOW_RUNS_FOR_REPO, owner, repo)
                                .query("head_sha=" + segment(sha) + paging(page, perPage)),
                        null,
                        json.constructType(ActionsListWorkflowRunsForRepo200Response.class));
        return envelopePage(
                answer.value().workflowRuns(), answer.value().totalCount(), answer, page, perPage);
    }

    /** Lists one page of jobs in an Actions run. */
    public Page<Job> jobs(
            String token, String owner, String repo, long runId, int page, int perPage) {
        Answered<ActionsListJobsForWorkflowRun200Response> answer =
                exchange(
                        Objects.requireNonNull(token, "token"),
                        Asked.ofRepo(
                                        GitHubRoutes.ACTIONS_LIST_JOBS_FOR_WORKFLOW_RUN,
                                        owner,
                                        repo,
                                        number(runId))
                                .query(pageQuery(page, perPage)),
                        null,
                        json.constructType(ActionsListJobsForWorkflowRun200Response.class));
        return envelopePage(
                answer.value().jobs(), answer.value().totalCount(), answer, page, perPage);
    }

    /** Reads a git reference such as {@code heads/main}, encoding each of its segments. */
    public GitRef ref(String token, String owner, String repo, String ref) {
        return call(
                token,
                Asked.ofRepo(GitHubRoutes.GIT_GET_REF, owner, repo, segments(ref)),
                null,
                json.constructType(GitRef.class));
    }

    /** Reads the authenticated public or private account, as selected by GitHub. */
    @Override
    public UsersGetAuthenticated200Response user(String token) {
        return call(
                token,
                Asked.of(GitHubRoutes.USERS_GET_AUTHENTICATED),
                null,
                json.constructType(UsersGetAuthenticated200Response.class));
    }

    /** Reads the authenticated account's membership in an organization. */
    @Override
    public OrgMembership membership(String token, String org) {
        return call(
                token,
                Asked.of(GitHubRoutes.ORGS_GET_MEMBERSHIP_FOR_AUTHENTICATED_USER, segment(org)),
                null,
                json.constructType(OrgMembership.class));
    }

    /** Reads an account's membership in an organization: an owner is an active {@code admin}. */
    @Override
    public OrgMembership orgMembership(String token, String org, String login) {
        return call(
                token,
                Asked.of(GitHubRoutes.ORGS_GET_MEMBERSHIP_FOR_USER, segment(org), segment(login)),
                null,
                json.constructType(OrgMembership.class));
    }

    /**
     * Reads the scopes a classic token holds, from {@code X-OAuth-Scopes} on its {@code GET /user};
     * empty when GitHub names none, as for a fine-grained token or an App's, which hold permissions
     * instead.
     */
    @Override
    public Optional<List<String>> scopes(String token) {
        Answered<JsonNode> answer =
                exchange(
                        Objects.requireNonNull(token, "token"),
                        Asked.of(GitHubRoutes.USERS_GET_AUTHENTICATED),
                        null,
                        json.constructType(JsonNode.class));
        return answer.headers()
                .firstValue("x-oauth-scopes")
                .map(
                        scopes ->
                                Arrays.stream(scopes.split(","))
                                        .map(String::strip)
                                        .filter(scope -> !scope.isEmpty())
                                        .toList());
    }

    /** Reads an account's public profile, without a token. */
    @Override
    public UsersGetAuthenticated200Response profile(String login) {
        Answered<UsersGetAuthenticated200Response> answer =
                exchange(
                        null,
                        Asked.of(GitHubRoutes.USERS_GET_BY_USERNAME, segment(login)),
                        null,
                        json.constructType(UsersGetAuthenticated200Response.class));
        return answer.value();
    }

    /** Reads what the instance publishes about itself, its ssh host keys among it, token-free. */
    @Override
    public ApiOverview meta() {
        Answered<ApiOverview> answer =
                exchange(
                        null,
                        Asked.of(GitHubRoutes.META_GET),
                        null,
                        json.constructType(ApiOverview.class));
        return answer.value();
    }

    /** Lists one page of an account's public SSH authentication keys, without a token. */
    @Override
    public Page<KeySimple> userKeys(String login, int page, int perPage) {
        return publicPage(
                Asked.of(GitHubRoutes.USERS_LIST_PUBLIC_KEYS_FOR_USER, segment(login))
                        .query(pageQuery(page, perPage)),
                KeySimple.class);
    }

    /** Lists one page of an account's public SSH signing keys, without a token. */
    @Override
    public Page<SshSigningKey> signingKeys(String login, int page, int perPage) {
        return publicPage(
                Asked.of(GitHubRoutes.USERS_LIST_SSH_SIGNING_KEYS_FOR_USER, segment(login))
                        .query(pageQuery(page, perPage)),
                SshSigningKey.class);
    }

    /**
     * Reads an account's public SSH authentication keys without a token, as the lines of GitHub's
     * page {@code <login>.keys} beside the API, which leaves out the keys' titles. A missing login
     * is a {@link GitHubException} with status 404; no failure reads as an empty list.
     */
    @Override
    public List<String> plainKeys(String login) {
        return read(() -> plainKeysOnce(login));
    }

    private List<String> plainKeysOnce(String login) {
        Asked asked = Asked.of(GitHubRoutes.KEY_PAGE, segment(login));
        URI uri = web.resolve(asked.path());
        GitHubKeyPage page = new GitHubKeyPage(rateLimitDelay);
        byte[] bytes;
        TimeLimit limit = timeout();
        long started = System.nanoTime();
        try (Sent<byte[]> sent =
                http.send(
                        asked.route(),
                        HttpRequest.newBuilder(uri)
                                .timeout(limit.time())
                                .header("Accept", "text/plain")
                                .GET(),
                        page)) {
            bytes = sent.response().body();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw interrupted(ex, List.of());
        } catch (IOException | IllegalArgumentException ex) {
            // A transport may fail the exchange once the page stops reading; its verdict stands.
            GitHubException verdict = page.verdict;
            throw told(
                    verdict != null ? verdict : failed(ex, List.of(), limit),
                    "GET",
                    uri,
                    page.status(),
                    page.read(),
                    started);
        }
        GitHubException verdict = page.verdict;
        if (verdict != null) {
            throw told(verdict, "GET", uri, page.status(), page.read(), started);
        }
        answered("GET", uri, page.status(), page.read(), started);
        return new String(bytes, StandardCharsets.UTF_8)
                .lines()
                .map(String::strip)
                .filter(line -> !line.isEmpty())
                .toList();
    }

    /** Lists one page of the authenticated account's own SSH authentication keys. */
    public Page<Key> ownKeys(String token, int page, int perPage) {
        return page(
                token,
                Asked.of(GitHubRoutes.USERS_LIST_PUBLIC_SSH_KEYS_FOR_AUTHENTICATED_USER)
                        .query(pageQuery(page, perPage)),
                Key.class);
    }

    /**
     * Adds an SSH authentication key to the authenticated account; a key GitHub already has is
     * refused with its status, and the caller finds it in {@link #ownKeys}.
     */
    public Key addKey(String token, UsersCreatePublicSshKeyForAuthenticatedUserRequest body) {
        Objects.requireNonNull(body, "body");
        return call(
                token,
                Asked.of(GitHubRoutes.USERS_CREATE_PUBLIC_SSH_KEY_FOR_AUTHENTICATED_USER),
                body,
                json.constructType(Key.class));
    }

    /** Deletes one of the authenticated account's own SSH authentication keys. */
    public void deleteKey(String token, long keyId) {
        delete(
                token,
                Asked.of(
                        GitHubRoutes.USERS_DELETE_PUBLIC_SSH_KEY_FOR_AUTHENTICATED_USER,
                        number(keyId)));
    }

    /** Lists one page of a repository's labels, each with its name, color and description. */
    @Override
    public Page<Label> labels(String token, String owner, String repo, int page, int perPage) {
        return page(
                token,
                Asked.ofRepo(GitHubRoutes.ISSUES_LIST_LABELS_FOR_REPO, owner, repo)
                        .query(pageQuery(page, perPage)),
                Label.class);
    }

    /**
     * Creates a repository label; its color is six hexadecimal digits without a leading {@code #}.
     */
    @Override
    public Label createLabel(
            String token, String owner, String repo, IssuesCreateLabelRequest label) {
        Objects.requireNonNull(label, "label");
        return call(
                token,
                Asked.ofRepo(GitHubRoutes.ISSUES_CREATE_LABEL, owner, repo),
                label,
                json.constructType(Label.class));
    }

    /**
     * Deletes a repository label by its name, sent as one path segment whatever it holds, such as a
     * slash.
     */
    @Override
    public void deleteLabel(String token, String owner, String repo, String name) {
        delete(token, Asked.ofRepo(GitHubRoutes.ISSUES_DELETE_LABEL, owner, repo, segment(name)));
    }

    /**
     * Changes a repository label named by its current name, sent as one path segment: {@code
     * newName}, color and description, a part left null not sent. An issue carrying the label
     * carries it under its new name, as measured.
     */
    @Override
    public Label updateLabel(
            String token, String owner, String repo, String name, IssuesUpdateLabelRequest label) {
        Objects.requireNonNull(label, "label");
        return call(
                token,
                Asked.ofRepo(GitHubRoutes.ISSUES_UPDATE_LABEL, owner, repo, segment(name)),
                label,
                json.constructType(Label.class));
    }

    /**
     * Lists an organization's issue fields, each with its id, name, data type and, for a select
     * field, its options; GitHub answers them all at once, unpaged.
     */
    @Override
    public List<IssueField> issueFields(String token, String org) {
        Page<IssueField> fields =
                page(
                        token,
                        Asked.of(GitHubRoutes.ORGS_LIST_ISSUE_FIELDS, segment(org)),
                        IssueField.class);
        // Read unpaged, so a next page would be fields silently left out.
        if (fields.more()) {
            throw new IllegalStateException("GitHub paged the issue fields, read here unpaged");
        }
        return fields.items();
    }

    /** Lists one page of the authenticated account's own SSH signing keys. */
    public Page<SshSigningKey> ownSigningKeys(String token, int page, int perPage) {
        return page(
                token,
                Asked.of(GitHubRoutes.USERS_LIST_SSH_SIGNING_KEYS_FOR_AUTHENTICATED_USER)
                        .query(pageQuery(page, perPage)),
                SshSigningKey.class);
    }

    /**
     * Adds an SSH signing key to the authenticated account; a key GitHub already has is refused
     * with its status, and the caller finds it in {@link #ownSigningKeys}.
     */
    public SshSigningKey addSigningKey(
            String token, UsersCreateSshSigningKeyForAuthenticatedUserRequest body) {
        Objects.requireNonNull(body, "body");
        return call(
                token,
                Asked.of(GitHubRoutes.USERS_CREATE_SSH_SIGNING_KEY_FOR_AUTHENTICATED_USER),
                body,
                json.constructType(SshSigningKey.class));
    }

    /** Deletes one of the authenticated account's own SSH signing keys. */
    public void deleteSigningKey(String token, long keyId) {
        delete(
                token,
                Asked.of(
                        GitHubRoutes.USERS_DELETE_SSH_SIGNING_KEY_FOR_AUTHENTICATED_USER,
                        number(keyId)));
    }

    /** Lists one page of a repository's deploy keys. */
    @Override
    public Page<DeployKey> deployKeys(
            String token, String owner, String repo, int page, int perPage) {
        return page(
                token,
                Asked.ofRepo(GitHubRoutes.REPOS_LIST_DEPLOY_KEYS, owner, repo)
                        .query(pageQuery(page, perPage)),
                DeployKey.class);
    }

    /**
     * Adds a deploy key to a repository. GitHub lets it read and write unless the body sets {@code
     * read_only} to true, and a key that writes acts with an administrator's rights: set it for a
     * key that only reads.
     */
    @Override
    public DeployKey addDeployKey(
            String token, String owner, String repo, ReposCreateDeployKeyRequest body) {
        Objects.requireNonNull(body, "body");
        return call(
                token,
                Asked.ofRepo(GitHubRoutes.REPOS_CREATE_DEPLOY_KEY, owner, repo),
                body,
                json.constructType(DeployKey.class));
    }

    /** Deletes a repository's deploy key by its id. */
    @Override
    public void deleteDeployKey(String token, String owner, String repo, long id) {
        delete(token, Asked.ofRepo(GitHubRoutes.REPOS_DELETE_DEPLOY_KEY, owner, repo, number(id)));
    }

    /**
     * Lists one page of a repository's commits on its default branch, newest first; one per page
     * proves a token reaches the repository's code.
     */
    @Override
    public Page<Commit> commits(String token, String owner, String repo, int page, int perPage) {
        return page(
                token,
                Asked.ofRepo(GitHubRoutes.REPOS_LIST_COMMITS, owner, repo)
                        .query(pageQuery(page, perPage)),
                Commit.class);
    }

    /**
     * Lists one page of a repository's direct forks, newest first as GitHub orders them, each with
     * its owner and name; the asked repository is their parent.
     */
    @Override
    public Page<MinimalRepository> forks(
            String token, String owner, String repo, int page, int perPage) {
        return page(
                token,
                Asked.ofRepo(GitHubRoutes.REPOS_LIST_FORKS, owner, repo)
                        .query(pageQuery(page, perPage)),
                MinimalRepository.class);
    }

    /**
     * Forks a repository into the authenticated account, or into the organization the body names;
     * within the repository's own organization the body must name the fork anew. GitHub answers 202
     * with the fork at once and copies its content afterwards.
     */
    @Override
    public FullRepository fork(
            String token, String owner, String repo, ReposCreateForkRequest body) {
        Objects.requireNonNull(body, "body");
        return call(
                token,
                Asked.ofRepo(GitHubRoutes.REPOS_CREATE_FORK, owner, repo),
                body,
                json.constructType(FullRepository.class));
    }

    /** Closes a pull request without merging it, and answers it as it then stands. */
    @Override
    public PullRequest closePull(String token, String owner, String repo, long number) {
        return call(
                token,
                Asked.ofRepo(GitHubRoutes.PULLS_UPDATE, owner, repo, number(number)),
                // The state alone, so no field left null can reach GitHub as a change.
                Map.of("state", "closed"),
                json.constructType(PullRequest.class));
    }

    /**
     * Lists one page of the repositories a token reaches: its account's own, those it collaborates
     * on and its organizations'. Permissions are null when GitHub sends none; the default branch is
     * named for an empty repository too.
     */
    @Override
    public Page<Repository> userRepositories(String token, int page, int perPage) {
        return page(
                token,
                Asked.of(GitHubRoutes.REPOS_LIST_FOR_AUTHENTICATED_USER)
                        .query(
                                "affiliation=owner,collaborator,organization_member&"
                                        + pageQuery(page, perPage)),
                Repository.class);
    }

    /**
     * Lists one page of the repositories a GitHub App installation token reaches; one per page
     * proves the installation reaches any.
     */
    @Override
    public Page<AppsListReposAccessibleToInstallation200ResponseRepositoriesInner>
            installationRepositories(String installationToken, int page, int perPage) {
        Answered<AppsListReposAccessibleToInstallation200Response> answer =
                exchange(
                        Objects.requireNonNull(installationToken, "installationToken"),
                        Asked.of(GitHubRoutes.APPS_LIST_REPOS_ACCESSIBLE_TO_INSTALLATION)
                                .query(pageQuery(page, perPage)),
                        null,
                        json.constructType(AppsListReposAccessibleToInstallation200Response.class));
        return envelopePage(
                answer.value().repositories(), answer.value().totalCount(), answer, page, perPage);
    }

    @Override
    public Attachment uploadAttachment(
            String token,
            long repositoryId,
            String name,
            AttachmentType type,
            InputStream bytes,
            long length) {
        requireAttachments();
        requireToken(token);
        if (!type.fits(name) || name.chars().anyMatch(Character::isISOControl)) {
            throw GitHubException.notSent(
                    "The name does not fit a file of type "
                            + type
                            + "; GitHub takes attachments of the types "
                            + AttachmentType.taken());
        }
        if (length <= 0) throw GitHubException.notSent("GitHub takes no empty attachment");
        Asked asked =
                Asked.of(GitHubRoutes.ATTACHMENT_UPLOAD)
                        .query(
                                "content_type="
                                        + segment(type.contentType())
                                        + "&name="
                                        + segment(name)
                                        + "&repository_id="
                                        + number(repositoryId));
        URI uri = URI.create(UPLOADS).resolve(asked.path());
        OwnedStream file = new OwnedStream(bytes);
        TimeLimit limit = longTimeout();
        HttpRequest.Builder request =
                HttpRequest.newBuilder(uri)
                        .timeout(limit.time())
                        .header("Accept", JSON)
                        .header("X-GitHub-Api-Version", API_VERSION)
                        .header("Authorization", "Bearer " + token)
                        .header("Content-Type", "application/octet-stream")
                        .POST(
                                HttpRequest.BodyPublishers.fromPublisher(
                                        HttpRequest.BodyPublishers.ofInputStream(file::once),
                                        length));
        try (Sent<String> sent =
                send(
                        asked,
                        uri,
                        request,
                        BoundedAnswer.json(rateLimitDelay, mostAnswerBytes),
                        limit,
                        () -> List.of(token))) {
            check(sent.response(), List.of(token));
            return Attachment.of(uploaded(sent.response()), name, type);
        } catch (GitHubException failure) {
            file.end();
            Throwable broken = file.broken();
            if (broken != null) throw callers(broken);
            throw failure.onWrite(true);
        } finally {
            file.end();
        }
    }

    private URI uploaded(HttpResponse<String> response) {
        try {
            URI url = new URI(json.readTree(response.body()).path("url").asText());
            if (AttachmentLink.of(url).filter(link -> !link.onPage()).isPresent()) return url;
        } catch (JsonProcessingException | URISyntaxException unreadable) {
            // The failure below says it.
        }
        throw new GitHubException(
                        response.statusCode(), "GitHub's answer names no address of the attachment")
                .malformed();
    }

    @Override
    public DownloadedAttachment downloadAttachment(
            String token,
            String owner,
            String repo,
            long issueNumber,
            URI link,
            OutputStream into) {
        requireAttachments();
        AttachmentLink wanted =
                AttachmentLink.of(link)
                        .orElseThrow(
                                () ->
                                        GitHubException.notSent(
                                                "Not the address of an attachment on GitHub"));
        if (wanted.onPage()) {
            if (repository(token, owner, repo)._private()) {
                throw GitHubException.notSent(
                        "GitHub gives a file attached on its page in a private repository only to a"
                                + " signed-in browser, never to a token");
            }
            return downloadFromPage(wanted, into);
        }
        URI signed =
                wanted.signedIn(shownIssue(token, owner, repo, issueNumber))
                        .orElseThrow(
                                () ->
                                        GitHubException.attachmentNotShown(
                                                "GitHub does not show the attachment in the"
                                                        + " issue"));
        return download(signed, into);
    }

    /** Reads an issue's text as GitHub shows it, empty when it has none. */
    private String shownIssue(String token, String owner, String repo, long issueNumber) {
        return read(() -> shownIssueOnce(token, owner, repo, issueNumber));
    }

    private String shownIssueOnce(String token, String owner, String repo, long issueNumber) {
        Asked asked = Asked.ofRepo(GitHubRoutes.ISSUES_GET, owner, repo, number(issueNumber));
        List<String> credentials = List.of(token);
        BoundedAnswer answer = BoundedAnswer.json(rateLimitDelay, mostAnswerBytes);
        URI uri = base.resolve(asked.path());
        try (Sent<String> sent =
                send(token, asked, uri, null, true, answer, null, timeout(), HTML)) {
            HttpResponse<String> response = sent.response();
            check(response, credentials);
            try {
                Issue issue =
                        GitHubJson.read(
                                json,
                                response.body(),
                                json.constructType(Issue.class),
                                credentials);
                return Objects.requireNonNullElse(issue.bodyHtml(), "");
            } catch (GitHubException undecodable) {
                asked.tellUnread(sent);
                throw answered(
                                response.statusCode(),
                                undecodable,
                                RateLimit.read(response.headers(), Instant.now()),
                                GitHubWords.requestId(response.headers(), credentials))
                        .malformed();
            }
        }
    }

    /** Downloads a file attached on GitHub's page of a public repository, without a token. */
    DownloadedAttachment downloadFromPage(AttachmentLink file, OutputStream into) {
        BoundedAnswer answer = BoundedAnswer.json(rateLimitDelay, mostAnswerBytes);
        Asked asked = new Asked(GitHubRoutes.ATTACHMENT_ON_PAGE, "", null, null, null);
        URI uri = URI.create(file.address().toASCIIString());
        TimeLimit limit = timeout();
        HttpRequest.Builder request = HttpRequest.newBuilder(uri).timeout(limit.time()).GET();
        String location;
        try (Sent<String> sent = send(asked, uri, request, answer, limit, List::of)) {
            HttpResponse<String> response = sent.response();
            List<String> locations = response.headers().allValues("Location");
            if (response.statusCode() >= 400) check(response, List.of());
            if (response.statusCode() != 302
                    || locations.size() != 1
                    || !PAGE_STORE.matcher(locations.getFirst()).matches()) {
                throw GitHubException.misdirected(
                        response.statusCode(), "GitHub sent the download elsewhere than its store");
            }
            location = locations.getFirst();
        }
        try {
            return download(new URI(location), into);
        } catch (URISyntaxException unreadable) {
            throw GitHubException.misdirected(
                    302, "GitHub's redirect of the download is no address");
        }
    }

    /**
     * Downloads from a signed address, whose query is the right to it: no token goes there, and
     * neither the listener nor a failure is told the address.
     */
    private DownloadedAttachment download(URI signed, OutputStream into) {
        Route route = GitHubRoutes.ATTACHMENT_STORE;
        AttachmentSink sink = new AttachmentSink(into, rateLimitDelay);
        GitHubException failure = null;
        TimeLimit limit = longTimeout();
        long started = System.nanoTime();
        try (Sent<Long> sent =
                http.send(
                        route, HttpRequest.newBuilder(signed).timeout(limit.time()).GET(), sink)) {
            failure = sink.verdict();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            failure = interrupted(ex, signedAddress(signed));
        } catch (IOException | IllegalArgumentException ex) {
            GitHubException verdict = sink.verdict();
            failure = verdict != null ? verdict : failed(ex, signedAddress(signed), limit);
        } finally {
            sink.end();
        }
        answered(route.method(), route.template(), sink.status(), sink.written(), started);
        Throwable broken = sink.broken();
        if (broken != null) throw callers(broken);
        if (failure != null) throw failure;
        return new DownloadedAttachment(
                mediaType(sink.headers().firstValue("Content-Type").orElse("")), sink.written());
    }

    private static String mediaType(String contentType) {
        String type = contentType.split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
        return type.isEmpty() ? "application/octet-stream" : type;
    }

    /** What the caller's own stream threw, as the caller is given it. */
    private static RuntimeException callers(Throwable broken) {
        if (broken instanceof Error error) throw error;
        return new UncheckedIOException(
                "The caller's stream failed",
                broken instanceof IOException io ? io : new IOException(broken));
    }

    private void requireAttachments() {
        if (!base.toString().equals(API_OF_ATTACHMENTS)) {
            throw GitHubException.notSent("Attachments are known on github.com alone");
        }
    }

    /** Reads a repository. */
    public FullRepository repository(String token, String owner, String repo) {
        return call(
                token,
                Asked.ofRepo(GitHubRoutes.REPOS_GET, owner, repo),
                null,
                json.constructType(FullRepository.class));
    }

    /** Creates a repository in an organization. */
    @Override
    public FullRepository createRepository(String token, String org, ReposCreateInOrgRequest body) {
        Objects.requireNonNull(body, "body");
        return call(
                token,
                Asked.of(GitHubRoutes.REPOS_CREATE_IN_ORG, segment(org)),
                body,
                json.constructType(FullRepository.class));
    }

    /**
     * Reads a commit's combined status, with one page of its statuses, the newest of each context.
     */
    public CombinedCommitStatus status(
            String token, String owner, String repo, String ref, int page, int perPage) {
        return call(
                token,
                Asked.ofRepo(
                                GitHubRoutes.REPOS_GET_COMBINED_STATUS_FOR_REF,
                                owner,
                                repo,
                                segments(ref))
                        .query(pageQuery(page, perPage)),
                null,
                json.constructType(CombinedCommitStatus.class));
    }

    /** Reads a collaborator's repository permission. */
    public RepositoryCollaboratorPermission permission(
            String token, String owner, String repo, String username) {
        return call(
                token,
                Asked.ofRepo(
                        GitHubRoutes.REPOS_GET_COLLABORATOR_PERMISSION_LEVEL,
                        owner,
                        repo,
                        segment(username)),
                null,
                json.constructType(RepositoryCollaboratorPermission.class));
    }

    /**
     * Reads a page of a repository's issues, sorted by their last update, newest first. GitHub
     * lists pull requests here too; a caller tells them by {@code pullRequest}.
     *
     * @param state {@code open}, {@code closed} or {@code all}; null reads GitHub's default, open
     * @param labels label names an issue must all carry; null or empty asks for none, and a name
     *     may not be blank or hold a comma, which GitHub would split
     * @param since only issues updated at or after this moment; null asks for all
     */
    @Override
    public Page<Issue> issues(
            String token,
            String owner,
            String repo,
            @Nullable String state,
            @Nullable List<String> labels,
            @Nullable Instant since,
            int page,
            int perPage) {
        return page(
                token, issuesAsked(owner, repo, state, labels, since, page, perPage), Issue.class);
    }

    /**
     * Reads a page of a repository's issues as {@link #issues} does, sent with the entity tag of
     * the caller's last read, so GitHub answers 304 when nothing changed.
     *
     * @param etag the tag the last answer carried, or null for a first read
     */
    @Override
    public Conditional<Page<Issue>> issuesIfChanged(
            String token,
            String owner,
            String repo,
            @Nullable String state,
            @Nullable List<String> labels,
            @Nullable Instant since,
            int page,
            int perPage,
            @Nullable String etag) {
        return conditional(
                token,
                issuesAsked(owner, repo, state, labels, since, page, perPage),
                listType(Issue.class),
                etag,
                (List<Issue> items, HttpHeaders headers) -> new Page<>(items, nextLink(headers)));
    }

    /** Asks for the issue list, sorted by the last update, newest first. */
    private static Asked issuesAsked(
            String owner,
            String repo,
            @Nullable String state,
            @Nullable List<String> labels,
            @Nullable Instant since,
            int page,
            int perPage) {
        StringBuilder query = new StringBuilder();
        if (state != null) {
            query.append("state=").append(segment(state)).append('&');
        }
        if (labels != null && !labels.isEmpty()) {
            query.append("labels=").append(labelNames(labels)).append('&');
        }
        if (since != null) {
            query.append("since=").append(segment(since.toString())).append('&');
        }
        query.append("sort=updated&direction=desc&").append(pageQuery(page, perPage));
        return Asked.ofRepo(GitHubRoutes.ISSUES_LIST_FOR_REPO, owner, repo).query(query.toString());
    }

    /** GitHub splits the list at commas, so a name holding one would become two filters. */
    private static String labelNames(List<String> labels) {
        List<String> encoded = new ArrayList<>();
        for (String label : labels) {
            if (label.isBlank() || label.contains(",")) {
                throw new IllegalArgumentException(
                        "A label name must not be blank or hold a comma");
            }
            encoded.add(segment(label));
        }
        return String.join(",", encoded);
    }

    /** Reads one issue by its number. */
    @Override
    public Issue issue(String token, String owner, String repo, long issueNumber) {
        return call(
                token,
                Asked.ofRepo(GitHubRoutes.ISSUES_GET, owner, repo, number(issueNumber)),
                null,
                json.constructType(Issue.class));
    }

    /**
     * Creates an issue. GitHub drops labels in silence for an account without push access to the
     * repository.
     */
    @Override
    public Issue createIssue(String token, String owner, String repo, IssuesCreateRequest body) {
        Objects.requireNonNull(body, "body");
        return call(
                token,
                Asked.ofRepo(GitHubRoutes.ISSUES_CREATE, owner, repo),
                body,
                json.constructType(Issue.class));
    }

    /**
     * Changes an issue; a field left null stays as it is. Closing takes {@code state} {@code
     * closed} with {@code stateReason} {@code completed} or {@code not_planned}.
     */
    @Override
    public IssuesUpdate200Response updateIssue(
            String token, String owner, String repo, long issueNumber, IssuesUpdateRequest body) {
        Objects.requireNonNull(body, "body");
        return call(
                token,
                Asked.ofRepo(GitHubRoutes.ISSUES_UPDATE, owner, repo, number(issueNumber)),
                body,
                json.constructType(IssuesUpdate200Response.class));
    }

    /**
     * Reads an issue's parent. GitHub answers 404 for an issue without one, as for a missing issue;
     * an issue's {@code parentIssueUrl} says beforehand whether it has one.
     */
    @Override
    public Issue parentIssue(String token, String owner, String repo, long issueNumber) {
        return call(
                token,
                Asked.ofRepo(GitHubRoutes.ISSUES_GET_PARENT, owner, repo, number(issueNumber)),
                null,
                json.constructType(Issue.class));
    }

    /** Reads a page of an issue's sub-issues, in their order. */
    @Override
    public Page<Issue> subIssues(
            String token, String owner, String repo, long issueNumber, int page, int perPage) {
        return page(
                token,
                Asked.ofRepo(GitHubRoutes.ISSUES_LIST_SUB_ISSUES, owner, repo, number(issueNumber))
                        .query(pageQuery(page, perPage)),
                Issue.class);
    }

    /**
     * Makes an issue of the same owner, named by its {@code id}, not its number, a sub-issue of
     * this one.
     *
     * @param replaceParent whether to move it from a parent it already has, which GitHub refuses
     *     otherwise
     * @return the parent issue
     */
    @Override
    public Issue addSubIssue(
            String token,
            String owner,
            String repo,
            long issueNumber,
            long subIssueId,
            boolean replaceParent) {
        return call(
                token,
                Asked.ofRepo(GitHubRoutes.ISSUES_ADD_SUB_ISSUE, owner, repo, number(issueNumber)),
                new IssuesAddSubIssueRequest(positive(subIssueId), replaceParent),
                json.constructType(Issue.class));
    }

    /**
     * Removes a sub-issue, named by its {@code id}, from this issue.
     *
     * @return the parent issue
     */
    @Override
    public Issue removeSubIssue(
            String token, String owner, String repo, long issueNumber, long subIssueId) {
        // GitHub's path names no sub-issue, so the delete carries it in its body.
        return call(
                token,
                Asked.ofRepo(
                        GitHubRoutes.ISSUES_REMOVE_SUB_ISSUE, owner, repo, number(issueNumber)),
                new IssuesRemoveSubIssueRequest(positive(subIssueId)),
                json.constructType(Issue.class));
    }

    /**
     * Moves a sub-issue, named by its {@code id}, after or before another sub-issue of this issue;
     * exactly one of {@code afterId} and {@code beforeId} is given.
     *
     * @return the parent issue
     */
    @Override
    public Issue reprioritizeSubIssue(
            String token,
            String owner,
            String repo,
            long issueNumber,
            long subIssueId,
            @Nullable Long afterId,
            @Nullable Long beforeId) {
        if ((afterId == null) == (beforeId == null)) {
            throw new IllegalArgumentException("Expected exactly one of afterId and beforeId");
        }
        return call(
                token,
                Asked.ofRepo(
                        GitHubRoutes.ISSUES_REPRIORITIZE_SUB_ISSUE,
                        owner,
                        repo,
                        number(issueNumber)),
                new IssuesReprioritizeSubIssueRequest(
                        positive(subIssueId),
                        afterId == null ? null : positive(afterId),
                        beforeId == null ? null : positive(beforeId)),
                json.constructType(Issue.class));
    }

    /** Reads a page of the issues this issue is blocked by. */
    @Override
    public Page<Issue> blockedBy(
            String token, String owner, String repo, long issueNumber, int page, int perPage) {
        return page(
                token,
                Asked.ofRepo(
                                GitHubRoutes.ISSUES_LIST_DEPENDENCIES_BLOCKED_BY,
                                owner,
                                repo,
                                number(issueNumber))
                        .query(pageQuery(page, perPage)),
                Issue.class);
    }

    /**
     * Marks this issue as blocked by another, named by its {@code id}, not its number.
     *
     * @return this issue, the one now blocked, as GitHub answers it
     */
    @Override
    public Issue addBlockedBy(
            String token, String owner, String repo, long issueNumber, long blockingIssueId) {
        return call(
                token,
                Asked.ofRepo(
                        GitHubRoutes.ISSUES_ADD_BLOCKED_BY_DEPENDENCY,
                        owner,
                        repo,
                        number(issueNumber)),
                new IssuesAddBlockedByDependencyRequest(positive(blockingIssueId)),
                json.constructType(Issue.class));
    }

    /**
     * Removes the issue named by its {@code id} from those this issue is blocked by.
     *
     * @return this issue, the one no longer blocked by it, as GitHub answers it
     */
    @Override
    public Issue removeBlockedBy(
            String token, String owner, String repo, long issueNumber, long blockingIssueId) {
        return call(
                token,
                Asked.ofRepo(
                        GitHubRoutes.ISSUES_REMOVE_DEPENDENCY_BLOCKED_BY,
                        owner,
                        repo,
                        number(issueNumber),
                        number(blockingIssueId)),
                null,
                json.constructType(Issue.class));
    }

    /** Reads a page of the issues this issue blocks. */
    public Page<Issue> blocking(
            String token, String owner, String repo, long issueNumber, int page, int perPage) {
        return page(
                token,
                Asked.ofRepo(
                                GitHubRoutes.ISSUES_LIST_DEPENDENCIES_BLOCKING,
                                owner,
                                repo,
                                number(issueNumber))
                        .query(pageQuery(page, perPage)),
                Issue.class);
    }

    /**
     * Reads a page of an organization project's items, sent with the entity tag of the caller's
     * last read, so GitHub answers 304 when nothing changed. A caller polls the first page to learn
     * whether the project changed; the board itself is read through GraphQL.
     *
     * @param after the cursor of the page to read, null for the first
     * @param etag the tag the last answer carried, or null for a first read
     */
    @Override
    public Conditional<CursorPage<ProjectItemSummary>> projectItemsIfChanged(
            String token,
            String org,
            int projectNumber,
            @Nullable String after,
            int perPage,
            @Nullable String etag) {
        return projectItemsIfChanged(token, org, projectNumber, after, perPage, List.of(), etag);
    }

    /** At most this many fields are named in one read of a project's items. */
    public static final int MAX_FIELDS = 50;

    /**
     * Reads a page of an organization project's items as {@link #projectItemsIfChanged(String,
     * String, int, String, int, String)} does, with the values of the fields named. A change of any
     * of those values, of an item's issue or of the items themselves changes the tag; named, the
     * fields also keep an unchanged project's tag stable from read to read.
     *
     * @param fieldIds the fields' numeric ids, {@link GitHubGraphQl.ProjectField#databaseId()}, at
     *     most {@value #MAX_FIELDS}; empty names none
     * @param etag the tag the last answer carried, or null for a first read
     */
    @Override
    public Conditional<CursorPage<ProjectItemSummary>> projectItemsIfChanged(
            String token,
            String org,
            int projectNumber,
            @Nullable String after,
            int perPage,
            List<Long> fieldIds,
            @Nullable String etag) {
        if (fieldIds.size() > MAX_FIELDS)
            throw new IllegalArgumentException("Expected at most " + MAX_FIELDS + " field ids");
        StringBuilder fields = new StringBuilder();
        for (long id : fieldIds)
            fields.append(fields.isEmpty() ? "&fields=" : ",").append(positive(id));
        return conditional(
                token,
                Asked.of(
                                GitHubRoutes.PROJECTS_LIST_ITEMS_FOR_ORG,
                                segment(org),
                                number(projectNumber))
                        .query(
                                "per_page="
                                        + positive(perPage)
                                        + fields
                                        + (after == null ? "" : "&after=" + segment(after)))
                        .onBoard(org + "/" + projectNumber),
                json.constructType(JsonNode.class),
                etag,
                (JsonNode items, HttpHeaders headers) ->
                        new CursorPage<>(projectItems(items), nextCursor(headers, after)));
    }

    /**
     * Reads with the caller's entity tag; a 304 is no failure but an answer without a body, which
     * keeps the tag the caller sent when GitHub names none.
     */
    private <T, R> Conditional<R> conditional(
            String token,
            Asked asked,
            JavaType type,
            @Nullable String etag,
            BiFunction<T, HttpHeaders, R> value) {
        Objects.requireNonNull(token, "token");
        HttpResponse<String> response =
                read(
                        () -> {
                            HttpResponse<String> once = answer(token, asked, null, etag);
                            if (once.statusCode() >= 500) check(once, List.of(token));
                            return once;
                        });
        HttpHeaders headers = response.headers();
        RateLimit limit = RateLimit.read(headers, Instant.now());
        // A tag that could not be sent back is not kept, so the caller's next read can be sent.
        String answeredTag =
                headers.firstValue("etag")
                        .filter(tag -> ENTITY_TAG.matcher(tag).matches())
                        .orElse(null);
        if (response.statusCode() == 304) {
            String kept = answeredTag != null ? answeredTag : etag;
            if (kept == null) {
                // GitHub answers 304 only to a tag, so a 304 to a first read is not an answer.
                throw refusal(
                        304,
                        "GitHub answered 304 to a read without a tag",
                        headers,
                        rateLimitDelay);
            }
            return new Conditional<>(null, kept, false, limit, date(headers));
        }
        List<String> credentials = List.of(token);
        check(response, credentials);
        T read;
        try {
            read = GitHubJson.read(json, response.body(), type, credentials);
            return new Conditional<>(
                    value.apply(read, headers), answeredTag, true, limit, date(headers));
        } catch (GitHubException undecodable) {
            // A failure that already names GitHub's status is GitHub's own and passes unchanged.
            if (undecodable.status() != 0) throw undecodable;
            throw answered(
                    response.statusCode(),
                    undecodable,
                    limit,
                    GitHubWords.requestId(headers, credentials));
        }
    }

    /** GitHub's time of an answer, null when its {@code Date} header is missing or unreadable. */
    static @Nullable Instant date(HttpHeaders headers) {
        return headers.firstValue("date")
                .map(
                        text -> {
                            try {
                                return DateTimeFormatter.RFC_1123_DATE_TIME.parse(
                                        text.trim(), Instant::from);
                            } catch (DateTimeParseException unreadable) {
                                return null;
                            }
                        })
                .orElse(null);
    }

    /**
     * Reads project items by hand rather than into the generated model, which describes their
     * {@code content} and {@code fields} only as objects; a missing part fails the whole page.
     */
    private static List<ProjectItemSummary> projectItems(JsonNode items) {
        if (!items.isArray()) throw unreadableItems("A project's items are not a list");
        List<ProjectItemSummary> read = new ArrayList<>();
        try {
            for (JsonNode item : items) read.add(ProjectItemSummary.read(item));
        } catch (ProjectItemSummary.Unreadable | ArithmeticException unreadable) {
            throw unreadableItems(Objects.requireNonNull(unreadable.getMessage()));
        }
        return read;
    }

    private static GitHubException unreadableItems(String message) {
        return undecodable(message);
    }

    /** An answer that cannot be decoded, its status given where the answer is at hand. */
    private static GitHubException undecodable(String message) {
        return new GitHubException(0, message, Delivery.ANSWERED, null, false);
    }

    /** The next page's cursor; one that names the page just read would read it forever. */
    private static @Nullable String nextCursor(HttpHeaders headers, @Nullable String sent) {
        String next = afterCursor(headers);
        if (next != null && next.equals(sent)) {
            throw undecodable("GitHub's next link names the page just read");
        }
        return next;
    }

    /** The {@code after} parameter of the next link, or null when no next link follows. */
    private static @Nullable String afterCursor(HttpHeaders headers) {
        for (String value : headers.allValues("link")) {
            Matcher link = LINK.matcher(value);
            while (link.find()) {
                if (NEXT_LINK.matcher(link.group(2)).find()) {
                    return cursorOf(link.group(1));
                }
            }
        }
        return null;
    }

    /** A next link without a readable cursor would read the same page again, so it fails. */
    private static String cursorOf(String next) {
        try {
            String query = URI.create(next).getRawQuery();
            if (query != null) {
                for (String parameter : query.split("&")) {
                    if (parameter.startsWith("after=")) {
                        String after =
                                URLDecoder.decode(
                                        parameter.substring("after=".length()),
                                        StandardCharsets.UTF_8);
                        if (!after.isBlank()) {
                            return after;
                        }
                    }
                }
            }
        } catch (IllegalArgumentException unreadable) {
            // The failure below says so without quoting any part of the link.
        }
        throw undecodable("GitHub's next link names no readable cursor");
    }

    <T> T graphQl(String token, Object body, Class<T> type) {
        return graphQl(token, body, type, false);
    }

    /**
     * Reads one node by its ID: an ID GitHub does not know, answered with a null node and a {@code
     * NOT_FOUND} error on it, and one of another kind, answered with an empty node, read as a null
     * node.
     */
    <T> T graphQlNode(String token, Object body, Class<T> type) {
        return graphQl(token, body, type, true);
    }

    private <T> T graphQl(String token, Object body, Class<T> type, boolean node) {
        GraphQlAnswer answer = graphQlAnswer(token, body);
        JsonNode envelope = answer.envelope();
        if (node && envelope.path("data") instanceof ObjectNode data) {
            JsonNode found = data.path("node");
            if (found.isObject() && found.isEmpty()) data.putNull("node");
            if (found.isNull()
                    && envelope instanceof ObjectNode object
                    && object.path("errors")
                            instanceof com.fasterxml.jackson.databind.node.ArrayNode list) {
                list.removeIf(
                        error ->
                                error.path("type").asText().equals("NOT_FOUND")
                                        && error.path("path").size() == 1
                                        && error.path("path").path(0).asText().equals("node"));
            }
        }
        answer.failOnErrors();
        if (envelope instanceof ObjectNode object) object.remove("errors");
        try {
            return GitHubJson.convert(
                    json, envelope, json.constructType(type), answer.credentials());
        } catch (GitHubException undecodable) {
            throw answered(answer.status(), undecodable, answer.rateLimit(), answer.requestId())
                    .malformed()
                    .onWrite(answer.write());
        }
    }

    /**
     * Sends a GraphQL request and returns its envelope as GitHub answered it, errors included, with
     * the answer's headers and the credentials its messages are scrubbed of.
     */
    GraphQlAnswer graphQlAnswer(String token, Object body) {
        Objects.requireNonNull(body, "body");
        Answered<JsonNode> answer =
                exchange(
                        Objects.requireNonNull(token, "token"),
                        Asked.graphQl(body),
                        body,
                        json.constructType(JsonNode.class));
        JsonNode envelope = answer.value();
        JsonNode errors = envelope.path("errors");
        // An empty or null list of errors is the absence of errors.
        if (envelope instanceof ObjectNode object
                && (errors.isNull() || (errors.isArray() && errors.isEmpty()))) {
            object.remove("errors");
        }
        List<String> credentials = credentials(token, body);
        return new GraphQlAnswer(
                answer.status(),
                envelope,
                RateLimit.read(answer.headers(), Instant.now()),
                GitHubWords.requestId(answer.headers(), credentials),
                credentials,
                rateLimitDelay,
                writes("POST", body),
                date(answer.headers()));
    }

    /**
     * A GraphQL answer: its envelope, what its headers said of the rate limit, its request id, the
     * credentials any message from it is scrubbed of, and GitHub's time of it, null when its {@code
     * Date} header is missing or unreadable.
     */
    record GraphQlAnswer(
            int status,
            JsonNode envelope,
            @Nullable RateLimit rateLimit,
            @Nullable String requestId,
            List<String> credentials,
            Duration rateLimitDelay,
            boolean write,
            @Nullable Instant answeredAt) {
        /** Keeps the credentials from changing. */
        GraphQlAnswer {
            credentials = List.copyOf(credentials);
        }

        /** GitHub's message, scrubbed of every credential the request carried. */
        String scrubbed(JsonNode error) {
            JsonNode message = error.path("message");
            return GitHubJson.safe(
                    message.isTextual() ? message.asText() : "GraphQL request failed", credentials);
        }

        /** Whether any error, not only the first, says GitHub's rate limit was reached. */
        boolean rateLimited() {
            for (JsonNode error : envelope.path("errors")) {
                if (limits(error)) return true;
            }
            return false;
        }

        /**
         * Whether an error says a later try may pass: GitHub's rate limit, or its limit on content
         * made per minute, which it names by type and message alone.
         */
        static boolean limits(JsonNode error) {
            String type = error.path("type").asText();
            return type.equals("RATE_LIMITED")
                    || type.equals("UNPROCESSABLE")
                            && error.path("message").asText().equals("was submitted too quickly");
        }

        /** Fails with the rate limit's error, else the first, when the answer has any. */
        void failOnErrors() {
            // An error removed after reading, such as a known NOT_FOUND, leaves an empty list.
            if (envelope.path("errors").isEmpty()) return;
            JsonNode named = envelope.path("errors").path(0);
            if (rateLimited()) {
                for (JsonNode error : envelope.path("errors")) {
                    if (limits(error)) named = error;
                }
            }
            throw failure(named);
        }

        /**
         * Whether any error says GitHub ended the query for the resources it used, which GitHub
         * names by its message alone.
         */
        boolean resourceLimited() {
            for (JsonNode error : envelope.path("errors")) {
                if (error.path("message")
                        .asText()
                        .startsWith("Resource limits for this query exceeded")) return true;
            }
            return false;
        }

        /**
         * A failure of the whole call in GitHub's words, the named error's and every other's, a
         * rate or resource limit when any error says so.
         */
        GitHubException failure(JsonNode named) {
            JsonNode type = named.path("type");
            JsonNode code = type.isTextual() ? type : named.path("extensions").path("code");
            JsonNode message = named.path("message");
            return failure(
                    "GraphQL request failed",
                    GitHubWords.graphQl(requestId, named, envelope.path("errors"), credentials),
                    answer(
                            code.isTextual() ? code.asText() : null,
                            message.isTextual() ? message.asText() : null));
        }

        /**
         * A failure of the whole call in the client's own words, a limit when any error says so.
         */
        GitHubException failure(String message) {
            return failure(
                    message, new GitHubWords(requestId, null, List.of()), answer(null, null));
        }

        private ForgeAnswer answer(@Nullable String code, @Nullable String message) {
            Duration wait = rateLimit == null ? null : rateLimit.told().delay(Instant.now());
            return ForgeAnswer.of(status, code, message, wait, credentials);
        }

        private GitHubException failure(String message, GitHubWords words, ForgeAnswer answer) {
            var failure = failureOnly(message, words, answer);
            return write && (answeredData() || endedUnnamed()) ? failure.mayHaveApplied() : failure;
        }

        /**
         * The codes GraphQL's validation gives a document before anything of it runs; another code,
         * such as a timeout, says nothing of whether it ran.
         */
        private static final java.util.Set<String> DOCUMENT_FAULTS =
                java.util.Set.of(
                        "argumentLiteralsIncompatible",
                        "argumentNotAccepted",
                        "missingRequiredArguments",
                        "missingRequiredInputObjectAttribute",
                        "undefinedField",
                        "undefinedType",
                        "variableMismatch",
                        "variableNotDefined",
                        "variableNotUsed");

        /**
         * Whether a request with no data may have run: no error positively says GitHub refused it
         * before it ran, by a type, a path, a place in the document or a code in {@code
         * extensions}. GitHub's "Something went wrong while executing your query" names none of
         * them, and a mutation so ended may have run in part. A variable of invalid value and a
         * document that does not parse name their place in the document, and nothing of them ran.
         * Details in {@code extensions} without a code or a place say nothing of whether it ran, so
         * they read as possibly applied; so does a code that is no fault of the document, such as a
         * timeout, and so does any one error that names nothing, whatever the others name.
         */
        private boolean endedUnnamed() {
            JsonNode data = envelope.path("data");
            if (!data.isMissingNode() && !data.isNull()) return false;
            JsonNode errors = envelope.path("errors");
            if (!errors.isArray() || errors.isEmpty()) return false;
            for (JsonNode error : errors) {
                boolean named =
                        error.path("type").isTextual()
                                || error.path("path").isArray() && !error.path("path").isEmpty()
                                || error.path("locations").isArray()
                                        && !error.path("locations").isEmpty()
                                || DOCUMENT_FAULTS.contains(
                                        error.path("extensions").path("code").asText());
                if (!named) return true;
            }
            return false;
        }

        /** Whether the answer's data is an object holding any field that is not null. */
        private boolean answeredData() {
            if (!envelope.path("data").isObject()) return false;
            for (JsonNode field : envelope.path("data")) {
                if (!field.isNull() && !field.isMissingNode()) return true;
            }
            return false;
        }

        private GitHubException failureOnly(String message, GitHubWords words, ForgeAnswer answer) {
            return new GitHubException(
                    status,
                    message,
                    Delivery.ANSWERED,
                    rateLimit,
                    rateLimited(),
                    null,
                    resourceLimited(),
                    rateLimitDelay,
                    words,
                    answer,
                    null);
        }
    }

    /**
     * Reads a job log, following at most five redirects and stripping authentication off origin. A
     * log is read to its end, however long, keeping its last 1 MiB, since a build reads a log's
     * tail. Each of its requests has five times the client's request timeout.
     */
    public JobLog jobLogs(String token, String owner, String repo, long jobId) {
        Objects.requireNonNull(token, "token");
        Asked asked =
                Asked.ofRepo(
                        GitHubRoutes.ACTIONS_DOWNLOAD_JOB_LOGS_FOR_WORKFLOW_RUN,
                        owner,
                        repo,
                        number(jobId));
        URI uri = base.resolve(asked.path());
        boolean authenticate = true;
        for (int redirects = 0; redirects <= 5; redirects++) {
            Asked step = asked;
            URI at = uri;
            boolean withToken = authenticate;
            LogAnswer answer = read(() -> logOnce(token, step, at, withToken));
            HttpResponse<String> response = answer.response();
            if (List.of(301, 302, 303, 307, 308).contains(response.statusCode())) {
                if (redirects == 5) {
                    throw new GitHubException(response.statusCode(), "Too many log redirects");
                }
                String location =
                        response.headers()
                                .firstValue("Location")
                                .orElseThrow(
                                        () ->
                                                new GitHubException(
                                                        response.statusCode(),
                                                        "Log redirect has no Location"));
                try {
                    URI previous = uri;
                    uri = uri.resolve(location);
                    validateUri(uri);
                    // A server that echoes the token into a foreign address, raw or
                    // percent-encoded, would leak it there.
                    if (!sameOrigin(base, uri)
                            && (uri.toASCIIString().contains(token)
                                    || uri.toString().contains(token)
                                    || (uri.getQuery() != null && uri.getQuery().contains(token))
                                    || (uri.getPath() != null && uri.getPath().contains(token)))) {
                        throw new IllegalArgumentException();
                    }
                    if (uri.getRawFragment() != null
                            || (previous.getScheme().equalsIgnoreCase("https")
                                    && !uri.getScheme().equalsIgnoreCase("https"))) {
                        throw new IllegalArgumentException();
                    }
                    authenticate = authenticate && sameOrigin(base, uri);
                    if (!inApi(uri)) asked = Asked.LOG_STORE;
                } catch (IllegalArgumentException ex) {
                    throw new GitHubException(response.statusCode(), "Invalid log redirect URI");
                }
            } else {
                check(response, lent(token, null, uri));
                return new JobLog(response.body(), answer.cut());
            }
        }
        throw new GitHubException(0, "Too many log redirects");
    }

    private record LogAnswer(HttpResponse<String> response, boolean cut) {}

    private LogAnswer logOnce(String token, Asked asked, URI uri, boolean authenticate) {
        BoundedAnswer answer = BoundedAnswer.log(rateLimitDelay);
        try (Sent<String> sent =
                send(token, asked, uri, null, authenticate, answer, null, longTimeout(), JSON)) {
            HttpResponse<String> response = sent.response();
            if (response.statusCode() >= 500) check(response, lent(token, null, uri));
            return new LogAnswer(response, answer.cut());
        }
    }

    private <T> T call(String token, Asked asked, @Nullable Object body, JavaType type) {
        Answered<T> answer = exchange(Objects.requireNonNull(token, "token"), asked, body, type);
        return answer.value();
    }

    private <T> Page<T> page(String token, Asked asked, Class<T> element) {
        return listed(Objects.requireNonNull(token, "token"), asked, element);
    }

    private <T> Page<T> publicPage(Asked asked, Class<T> element) {
        return listed(null, asked, element);
    }

    private <T> Page<T> listed(@Nullable String token, Asked asked, Class<T> element) {
        Answered<List<T>> answer = exchange(token, asked, null, listType(element));
        return new Page<>(answer.value(), nextLink(answer.headers()));
    }

    /** An envelope also counts the whole list, so a page says whether more follow either way. */
    private static <T> Page<T> envelopePage(
            @Nullable List<T> items,
            @Nullable Number total,
            Answered<?> answer,
            int page,
            int perPage) {
        return new Page<>(
                items == null ? List.of() : items,
                nextLink(answer.headers())
                        || (total != null && (long) page * perPage < total.longValue()));
    }

    /** GitHub links a next page when there is one; a full page without the link is the last. */
    private static boolean nextLink(HttpHeaders headers) {
        for (String value : headers.allValues("link")) {
            if (NEXT_LINK.matcher(value).find()) {
                return true;
            }
        }
        return false;
    }

    /** Calls the API; a null token sends none. A failure says whether the call was a write. */
    private <T> Answered<T> exchange(
            @Nullable String token, Asked asked, @Nullable Object body, JavaType type) {
        boolean write = writes(asked.route().method(), body);
        try {
            return write
                    ? exchangeOnce(token, asked, body, type)
                    : read(() -> exchangeOnce(token, asked, body, type));
        } catch (GitHubException failure) {
            throw failure.onWrite(write);
        }
    }

    /** Runs one read with its answer and its check, again as the retry says. */
    private <T extends @Nullable Object> T read(ScopedValue.CallableOp<T, RuntimeException> once) {
        Duration left = deadline == null ? null : Duration.between(Instant.now(), deadline);
        return retry.call(
                left,
                failure ->
                        failure instanceof GitHubException refused
                                ? refused.again()
                                : Retry.Again.NO,
                once);
    }

    /**
     * Whether a call may change something at GitHub: every method but GET and HEAD, except a
     * GraphQL query, which only reads.
     */
    static boolean writes(String method, @Nullable Object body) {
        if (method.equals("GET") || method.equals("HEAD")) {
            return false;
        }
        return !(body instanceof java.util.Map<?, ?> map
                && map.get("query") instanceof String query
                && !MUTATION.matcher(query).find());
    }

    private <T> Answered<T> exchangeOnce(
            @Nullable String token, Asked asked, @Nullable Object body, JavaType type) {
        List<String> credentials = credentials(token, body);
        try (Sent<String> sent = sent(token, asked, body, null)) {
            HttpResponse<String> response = sent.response();
            check(response, credentials);
            try {
                T value = GitHubJson.read(json, response.body(), type, credentials);
                if (value instanceof JsonNode envelope) asked.tellGraphQl(sent, envelope);
                return new Answered<>(value, response.statusCode(), response.headers());
            } catch (GitHubException undecodable) {
                asked.tellUnread(sent);
                throw answered(
                                response.statusCode(),
                                undecodable,
                                RateLimit.read(response.headers(), Instant.now()),
                                GitHubWords.requestId(response.headers(), credentials))
                        .malformed();
            }
        }
    }

    /** Sends a request to the API and reads its answer whole. */
    private HttpResponse<String> answer(
            @Nullable String token,
            Asked asked,
            @Nullable Object body,
            @Nullable String ifNoneMatch) {
        try (Sent<String> sent = sent(token, asked, body, ifNoneMatch)) {
            return sent.response();
        }
    }

    private Sent<String> sent(
            @Nullable String token,
            Asked asked,
            @Nullable Object body,
            @Nullable String ifNoneMatch) {
        return send(
                token,
                asked,
                base.resolve(asked.path()),
                body,
                true,
                BoundedAnswer.json(rateLimitDelay, mostAnswerBytes),
                ifNoneMatch,
                timeout(),
                JSON);
    }

    /** The token and every credential the body carries, the longest first, to scrub messages of. */
    private List<String> credentials(@Nullable String token, @Nullable Object body) {
        List<String> credentials = new ArrayList<>();
        if (token != null) {
            credentials.add(token);
        }
        if (body != null) {
            collectCredentials(json.valueToTree(body), credentials);
        }
        // Elsewhere a member of this name is no credential.
        if (body instanceof ReposCreateDeployKeyRequest deployKey) credentials.add(deployKey.key());
        credentials.sort(java.util.Comparator.comparingInt(String::length).reversed());
        return credentials;
    }

    /** Every value a transport's failure is cleaned of: a signed address is a right by itself. */
    private List<String> lent(@Nullable String token, @Nullable Object body, URI uri) {
        List<String> lent = credentials(token, body);
        if (!sameOrigin(base, uri) || uri.getRawQuery() != null) lent.addAll(signedAddress(uri));
        return lent;
    }

    /** A signed address, and its query alone, which a transport may name without the rest. */
    private static List<String> signedAddress(URI uri) {
        String query = uri.getRawQuery();
        return query == null ? List.of(uri.toString()) : List.of(uri.toString(), query);
    }

    /** An answer GitHub gave that cannot be decoded, which is no failure to send the request. */
    private static GitHubException answered(
            int status,
            GitHubException undecodable,
            @Nullable RateLimit limit,
            @Nullable String requestId) {
        return new GitHubException(
                status,
                "GitHub's answer cannot be decoded: " + undecodable.getMessage(),
                Delivery.ANSWERED,
                limit,
                false,
                null,
                false,
                null,
                new GitHubWords(requestId, null, List.of()));
    }

    private void delete(String token, Asked asked) {
        Objects.requireNonNull(token, "token");
        try {
            check(answer(token, asked, null, null), List.of(token));
        } catch (GitHubException failure) {
            throw failure.onWrite(true);
        }
    }

    private Sent<String> send(
            @Nullable String token,
            Asked asked,
            URI uri,
            @Nullable Object body,
            boolean authenticate,
            BoundedAnswer answer,
            @Nullable String ifNoneMatch,
            TimeLimit limit,
            String accept) {
        if (token != null) requireToken(token);
        // A tag holding a line break would add a header of its own to the request.
        if (ifNoneMatch != null && !ENTITY_TAG.matcher(ifNoneMatch).matches()) {
            throw new IllegalArgumentException("Invalid entity tag");
        }
        Supplier<List<String>> lent = () -> lent(token, body, uri);
        String method = asked.route().method();
        HttpRequest.Builder request;
        try {
            request =
                    HttpRequest.newBuilder(uri)
                            .timeout(limit.time())
                            .header("Accept", accept)
                            .header("X-GitHub-Api-Version", API_VERSION);
            if (token != null && authenticate && sameOrigin(base, uri)) {
                request.header("Authorization", "Bearer " + token);
            }
            if (ifNoneMatch != null) {
                request.header("If-None-Match", ifNoneMatch);
            }
            if (body != null) {
                request.header("Content-Type", "application/json");
                request.method(
                        method, HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
            } else {
                request.method(method, HttpRequest.BodyPublishers.noBody());
            }
        } catch (JsonProcessingException unwritable) {
            throw new GitHubException(
                    0, "GitHub request could not be written", Delivery.NOT_SENT, null, false);
        } catch (IllegalArgumentException ex) {
            throw failed(ex, lent.get(), limit);
        }
        return send(asked, uri, request, answer, limit, lent);
    }

    /** Sends a request as it is built and tells the listener of its answer. */
    private Sent<String> send(
            Asked asked,
            URI uri,
            HttpRequest.Builder request,
            BoundedAnswer answer,
            TimeLimit limit,
            Supplier<List<String>> lent) {
        String method = asked.route().method();
        Sent<String> sent;
        long started = System.nanoTime();
        try {
            sent = http.send(asked.route(), request, answer);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw interrupted(ex, lent.get());
        } catch (IOException | IllegalArgumentException ex) {
            // A transport may fail the exchange once the answer stops reading; its verdict stands.
            GitHubException exceeded = answer.exceeded();
            throw told(
                    exceeded != null ? exceeded.malformed() : failed(ex, lent.get(), limit),
                    method,
                    uri,
                    answer.status(),
                    answer.read(),
                    started);
        }
        GitHubException exceeded = answer.exceeded();
        asked.tell(sent, answer.status());
        if (exceeded != null) {
            if (answer.status() == 200) asked.tellUnread(sent);
            sent.close();
            throw told(exceeded.malformed(), method, uri, answer.status(), answer.read(), started);
        }
        try {
            answered(method, uri, answer.status(), answer.read(), started);
        } catch (Error listenerFailure) {
            sent.close();
            throw listenerFailure;
        }
        return sent;
    }

    private static void requireToken(String token) {
        if (token.isBlank() || token.chars().anyMatch(c -> c < 33 || c > 126)) {
            throw GitHubException.malformedToken();
        }
    }

    private static GitHubException interrupted(InterruptedException ex, List<String> lent) {
        return unanswered("GitHub request interrupted", Delivery.SENT_UNANSWERED, ex, lent);
    }

    private static GitHubException unanswered(
            String message, Delivery delivery, Exception cause, List<String> lent) {
        return new GitHubException(
                0,
                message,
                delivery,
                null,
                false,
                null,
                false,
                null,
                GitHubWords.NONE,
                null,
                ScrubbedFailure.of(cause, lent));
    }

    /**
     * The JDK does not say whether bytes left before a failure, so anything after the connection
     * opened counts as sent. The message stays fixed: what the transport said stands in the cause,
     * a copy without the values lent to the call.
     *
     * @param limit the request's timeout, or null for a request that could not be built
     */
    private GitHubException failed(Exception ex, List<String> lent, @Nullable TimeLimit limit) {
        // Judged before the copy, which is no ConnectException.
        boolean notSent = ex instanceof IllegalArgumentException || neverConnected(ex);
        boolean expired = limit != null && timedOut(ex) && limit.ranOutAtDeadline();
        return unanswered(
                        expired
                                ? "GitHub request failed: the call's deadline passed"
                                : "GitHub request failed",
                        notSent ? Delivery.NOT_SENT : Delivery.SENT_UNANSWERED,
                        ex,
                        lent)
                .onLostConnection(ex instanceof IOException && !timedOut(ex))
                .onExpiredDeadline(expired);
    }

    private static boolean neverConnected(Throwable failure) {
        return causedBy(
                failure,
                t -> t instanceof ConnectException || t instanceof HttpConnectTimeoutException);
    }

    private static boolean timedOut(Throwable failure) {
        return causedBy(
                failure,
                t -> t instanceof HttpTimeoutException || t instanceof InterruptedIOException);
    }

    private static boolean causedBy(Throwable failure, Predicate<Throwable> wanted) {
        // Each once, since a chain of causes may close a circle.
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Throwable t = failure; t != null && seen.add(t); t = t.getCause()) {
            if (wanted.test(t)) return true;
        }
        return false;
    }

    /** Makes the failure of a refused answer, telling a rate limit from a refusal. */
    static GitHubException refusal(
            int status, String message, HttpHeaders headers, Duration rateLimitDelay) {
        // GitHub's tokens hold an underscore, which no request id may, so none is scrubbed here.
        return refusal(
                message,
                message,
                headers,
                rateLimitDelay,
                GitHubWords.requestIdOf(headers, List.of()),
                ForgeAnswer.read(status, headers, "", Instant.now(), List.of()));
    }

    /**
     * Makes the failure of a refused answer that carries GitHub's own words.
     *
     * @param said GitHub's message uncut, by which a rate limit is told, or the client's own
     */
    private static GitHubException refusal(
            String message,
            String said,
            HttpHeaders headers,
            Duration rateLimitDelay,
            GitHubWords words,
            ForgeAnswer answer) {
        RateLimit limit = RateLimit.read(headers, Instant.now());
        return new GitHubException(
                answer.status(),
                message,
                Delivery.ANSWERED,
                limit,
                isRateLimit(answer.status(), said, limit),
                acceptedPermissions(headers),
                false,
                rateLimitDelay,
                words,
                answer,
                null);
    }

    /**
     * GitHub's own rule: a 429, or a 403 with no requests remaining, a wait asked or a message
     * naming a rate limit. Any other 403 is a refusal.
     */
    private static boolean isRateLimit(int status, String message, @Nullable RateLimit limit) {
        if (status == 429) {
            return true;
        }
        if (status != 403) {
            return false;
        }
        return (limit != null
                        && (Long.valueOf(0).equals(limit.remaining())
                                || limit.retryAfter() != null))
                || message.toLowerCase(Locale.ROOT).contains("rate limit");
    }

    /**
     * GitHub's header, kept only when it is a plain list such as {@code issues=write; pulls=read}.
     */
    private static @Nullable String acceptedPermissions(HttpHeaders headers) {
        return headers.firstValue("x-accepted-github-permissions")
                .map(String::strip)
                .filter(value -> !value.isEmpty() && ACCEPTED_PERMISSIONS.matcher(value).matches())
                .orElse(null);
    }

    private record Answered<T>(T value, int status, HttpHeaders headers) {}

    private void check(HttpResponse<String> response, List<String> credentials) {
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            JsonNode value = null;
            try {
                value = json.readTree(response.body());
            } catch (JsonProcessingException ex) {
                // The answer names a page and gives another text's first line.
            }
            GitHubWords words = GitHubWords.rest(response.headers(), value, credentials);
            String message = "GitHub request failed";
            throw refusal(
                    message,
                    words.message() != null && value != null
                            ? value.path("message").asText()
                            : message,
                    response.headers(),
                    rateLimitDelay,
                    words,
                    ForgeAnswer.read(
                            response.statusCode(),
                            response.headers(),
                            response.body(),
                            Instant.now(),
                            GitHubWords.withPage(words.singleSignOnUrl(), credentials)));
        }
    }

    private static void collectCredentials(JsonNode value, List<String> credentials) {
        if (value.isObject()) {
            for (var field : value.properties()) {
                if (field.getValue().isTextual()
                        && Set.of(
                                        "secret",
                                        "token",
                                        "password",
                                        "authorization",
                                        "authorization_header")
                                .contains(field.getKey().toLowerCase(Locale.ROOT))) {
                    credentials.add(field.getValue().asText());
                } else {
                    collectCredentials(field.getValue(), credentials);
                }
            }
        } else if (value.isArray()) {
            for (JsonNode element : value) {
                collectCredentials(element, credentials);
            }
        }
    }

    private JavaType listType(Class<?> element) {
        return json.getTypeFactory().constructCollectionType(List.class, element);
    }

    private static String paging(int page, int limit) {
        return "&" + pageQuery(page, limit);
    }

    private static String pageQuery(int page, int limit) {
        return "page=" + positive(page) + "&per_page=" + positive(limit);
    }

    private static String number(long value) {
        return String.valueOf(positive(value));
    }

    private static long positive(long value) {
        if (value <= 0) {
            throw new IllegalArgumentException("An identifier, page or limit must be positive");
        }
        return value;
    }

    static String segment(String value) {
        if (value.isBlank() || value.equals(".") || value.equals("..")) {
            throw new IllegalArgumentException(
                    "An API path or query value must not be blank or a dot segment");
        }
        return URLEncoder.encode(value, StandardCharsets.UTF_8)
                .replace("+", "%20")
                .replace(".", "%2E");
    }

    /** Encodes each segment of a multi-segment reference; empty and dot segments are refused. */
    private static String segments(String value) {
        List<String> encoded = new ArrayList<>();
        for (String part : value.split("/", -1)) {
            encoded.add(segment(part));
        }
        return String.join("/", encoded);
    }

    private static URI root(URI uri, String name) {
        validateUri(uri);
        if (uri.getRawQuery() != null || uri.getRawFragment() != null) {
            throw new IllegalArgumentException("The " + name + " must have no query or fragment");
        }
        return canonical(uri);
    }

    private static void validateUri(URI uri) {
        if (!("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))
                || uri.getHost() == null
                || uri.getRawUserInfo() != null) {
            throw new IllegalArgumentException(
                    "Expected an HTTP URI with a host and no user information");
        }
    }

    /** Whether a redirect stays in this API, as one of a renamed repository does. */
    private boolean inApi(URI uri) {
        return sameOrigin(base, uri)
                && uri.normalize().getRawPath().startsWith(base.normalize().getRawPath());
    }

    private static boolean sameOrigin(URI left, URI right) {
        return left.getScheme().equalsIgnoreCase(right.getScheme())
                && host(left).equals(host(right))
                && port(left) == port(right);
    }

    /** The host in lower case, without the dot that ends a fully qualified name. */
    private static String host(URI uri) {
        String host = uri.getHost().toLowerCase(Locale.ROOT);
        return host.endsWith(".") ? host.substring(0, host.length() - 1) : host;
    }

    /**
     * A checked address in the one spelling every address of its server is compared and built with:
     * its host as {@link #host} gives it, no port its scheme implies, and one slash at its end.
     */
    private static URI canonical(URI uri) {
        String scheme = uri.getScheme().toLowerCase(Locale.ROOT);
        int port = port(uri);
        boolean implied = port == (scheme.equals("https") ? 443 : 80);
        String path = URI.create(uri.toASCIIString()).getRawPath().replaceAll("/+$", "");
        return URI.create(scheme + "://" + host(uri) + (implied ? "" : ":" + port) + path + "/");
    }

    private static int port(URI uri) {
        return uri.getPort() == -1
                ? (uri.getScheme().equalsIgnoreCase("https") ? 443 : 80)
                : uri.getPort();
    }
}
