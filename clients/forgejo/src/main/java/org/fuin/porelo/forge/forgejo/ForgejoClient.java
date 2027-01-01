package org.fuin.porelo.forge.forgejo;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.ConnectException;
import java.net.URI;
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
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import org.fuin.porelo.forge.common.ForgeAnswer;
import org.fuin.porelo.forge.common.ScrubbedFailure;
import org.fuin.porelo.forge.forgejo.model.*;
import org.fuin.porelo.forge.http.Http;
import org.fuin.porelo.forge.http.Retry;
import org.fuin.porelo.forge.http.Route;
import org.fuin.porelo.forge.http.Sent;
import org.jspecify.annotations.Nullable;

/**
 * Synchronous Forgejo 17 API calls. The caller owns the transport and supplies a token per call.
 *
 * <p>An instance is immutable: one may serve several threads at once, as long as the client in the
 * {@link Http} it was given can, which the JDK's can.
 */
public final class ForgejoClient implements Forgejo {
    static final String REPOSITORY = "porelo.repository";
    private static final int MAX_PLAIN_KEYS_BYTES = 256 * 1024;
    private static final Pattern NEXT_LINK =
            Pattern.compile("rel=\"?next\"?(\\s|;|,|$)", Pattern.CASE_INSENSITIVE);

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

    /** The default successful-answer bound, up to what one Java array holds. */
    public static final int DEFAULT_MOST_ANSWER_BYTES = BoundedBytes.MOST;

    private final URI base;
    private final Http http;
    private final ObjectMapper json;
    private final Duration requestTimeout;
    private final Duration rateLimitDelay;
    private final int mostAnswerBytes;

    private final @Nullable Instant deadline;
    private final Retry retry;

    /** Creates a lenient reader with an API base such as {@code https://example.org/api/v1/}. */
    public ForgejoClient(URI base, Http http) {
        this(base, http, Strictness.LENIENT);
    }

    /** Creates a reader; the supplied transport must never follow redirects automatically. */
    public ForgejoClient(URI base, Http http, Strictness strictness) {
        this(base, http, strictness, DEFAULT_REQUEST_TIMEOUT, DEFAULT_RATE_LIMIT_DELAY);
    }

    /**
     * Creates a reader with its own time limits; the supplied transport must never follow redirects
     * automatically.
     *
     * @param requestTimeout the timeout each request carries, its answer's body included; a job log
     *     has five times as long
     * @param rateLimitDelay how long to wait after a rate limit whose answer names no wait
     */
    public ForgejoClient(
            URI base,
            Http http,
            Strictness strictness,
            Duration requestTimeout,
            Duration rateLimitDelay) {
        this.requestTimeout = requirePositive(requestTimeout, "request timeout");
        this.rateLimitDelay = requirePositive(rateLimitDelay, "rate-limit delay");
        validateUri(base);
        if (base.getRawQuery() != null || base.getRawFragment() != null) {
            throw new IllegalArgumentException("The API base must have no query or fragment");
        }
        this.base = canonical(base);
        this.http = Objects.requireNonNull(http);
        if (http.followRedirects() != Redirect.NEVER) {
            throw new IllegalArgumentException("The HTTP client must use Redirect.NEVER");
        }
        json = ForgejoJson.mapper(strictness);
        deadline = null;
        mostAnswerBytes = DEFAULT_MOST_ANSWER_BYTES;
        retry = Retry.STANDARD;
    }

    private ForgejoClient(
            ForgejoClient from, @Nullable Instant deadline, int mostAnswerBytes, Retry retry) {
        base = from.base;
        http = from.http;
        json = from.json;
        requestTimeout = from.requestTimeout;
        rateLimitDelay = from.rateLimitDelay;
        this.deadline = deadline;
        this.mostAnswerBytes = mostAnswerBytes;
        this.retry = Objects.requireNonNull(retry, "retry");
    }

    /**
     * Returns a copy that tries a read again as this says, keeping every other setting; {@link
     * Retry#NONE} sends each request once. A read is tried again when its connection was lost or
     * never made or Forgejo answered 5xx, within the deadline, each page of a list and each step of
     * a job log by itself. A write, a timeout, a rate limit and any other failure reach the caller
     * at once.
     *
     * @param retry how often and after what waits, {@link Retry#STANDARD} by default
     */
    public ForgejoClient withRetry(Retry retry) {
        return new ForgejoClient(this, deadline, mostAnswerBytes, retry);
    }

    /**
     * Returns a client whose every request ends by the deadline, or by this client's own when that
     * is earlier: each request's timeout is cut to the time left, and a request once the deadline
     * passed is not sent.
     */
    public ForgejoClient within(Instant deadline) {
        Objects.requireNonNull(deadline, "deadline");
        return new ForgejoClient(
                this,
                this.deadline != null && this.deadline.isBefore(deadline)
                        ? this.deadline
                        : deadline,
                mostAnswerBytes,
                retry);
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
    public ForgejoClient withMostAnswerBytes(int mostAnswerBytes) {
        if (mostAnswerBytes <= 0 || mostAnswerBytes > DEFAULT_MOST_ANSWER_BYTES) {
            throw new IllegalArgumentException(
                    "The answer bound must be positive and at most " + DEFAULT_MOST_ANSWER_BYTES);
        }
        return new ForgejoClient(this, deadline, mostAnswerBytes, retry);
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
            throw new ForgejoException(0, "Forgejo request not sent: the call's deadline passed")
                    .onExpiredDeadline(true);
        }
        return left.compareTo(whole) < 0 ? new TimeLimit(left, true) : new TimeLimit(whole, false);
    }

    /**
     * Creates a lenient client from the instance's web address, such as {@code
     * https://example.org/forgejo/}, whose API base is {@code <root>api/v1/}. An address with
     * credentials, a query or a fragment is refused; the transport must never follow redirects
     * automatically.
     */
    public static ForgejoClient forWeb(URI web, Http http) {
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
        URI root = canonical(web);
        return new ForgejoClient(root.resolve("api/v1/"), http);
    }

    /**
     * Creates a lenient client from an API address, {@code <root>api/v1/}; any other address, or
     * one with credentials, a query or a fragment, is refused.
     */
    public static ForgejoClient forApi(URI api, Http http) {
        if (!api.toASCIIString().replaceAll("/+$", "").endsWith("/api/v1")) {
            throw new IllegalArgumentException("A Forgejo API address is <root>api/v1/");
        }
        return new ForgejoClient(api, http);
    }

    @Override
    public URI webRoot() {
        if (!base.getRawPath().endsWith("/api/v1/")) {
            throw new IllegalStateException(
                    "The API base must end in /api/v1/ to find the web root");
        }
        return base.resolve("../../");
    }

    @Override
    public URI authorizeEndpoint() {
        return webRoot().resolve("login/oauth/authorize");
    }

    @Override
    public URI accessTokenEndpoint() {
        return webRoot().resolve("login/oauth/access_token");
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

    /**
     * Lists one page of pull requests in the requested state, in the order {@code sort} names
     * ({@code newest} lists the newest created first), or in Forgejo's own order when it is null.
     */
    public Page<PullRequest> pulls(
            String token,
            String owner,
            String repo,
            String state,
            @Nullable String sort,
            int page,
            int limit) {
        return page(
                token,
                inRepository(ForgejoRoutes.PULLS, owner, repo)
                        .query(
                                "state="
                                        + segment(state)
                                        + (sort == null ? "" : "&sort=" + segment(sort))
                                        + paging(page, limit)),
                PullRequest.class,
                page,
                limit);
    }

    /** Creates a pull request. */
    public PullRequest createPull(
            String token, String owner, String repo, CreatePullRequestOption body) {
        Objects.requireNonNull(body, "body");
        return call(
                token,
                inRepository(ForgejoRoutes.CREATE_PULL, owner, repo),
                body,
                json.constructType(PullRequest.class));
    }

    /** Reads a pull request. */
    public PullRequest pull(String token, String owner, String repo, long index) {
        return call(
                token,
                inRepository(ForgejoRoutes.PULL, owner, repo, id(index)),
                null,
                json.constructType(PullRequest.class));
    }

    /**
     * Lists one page of a pull request's commits with their signature verdicts and without their
     * files. Forgejo answers at most its configured maximum per page, 50 by default, whatever the
     * limit asks; the page's {@code more} and {@code total} still tell the rest.
     */
    public Page<Commit> pullCommits(
            String token, String owner, String repo, long index, int page, int limit) {
        return page(
                token,
                inRepository(ForgejoRoutes.PULL_COMMITS, owner, repo, id(index))
                        .query("verification=true&files=false" + paging(page, limit)),
                Commit.class,
                page,
                limit);
    }

    /** Lists one page of reviews. */
    public Page<PullReview> reviews(
            String token, String owner, String repo, long index, int page, int limit) {
        return page(
                token,
                inRepository(ForgejoRoutes.REVIEWS, owner, repo, id(index))
                        .query(pageQuery(page, limit)),
                PullReview.class,
                page,
                limit);
    }

    /** Creates a review with its optional inline comments. */
    public PullReview createReview(
            String token, String owner, String repo, long index, CreatePullReviewOptions body) {
        Objects.requireNonNull(body, "body");
        return call(
                token,
                inRepository(ForgejoRoutes.CREATE_REVIEW, owner, repo, id(index)),
                body,
                json.constructType(PullReview.class));
    }

    /** Reads the comments of a review. */
    public List<PullReviewComment> reviewComments(
            String token, String owner, String repo, long index, long id) {
        return call(
                token,
                inRepository(ForgejoRoutes.REVIEW_COMMENTS, owner, repo, id(index), id(id)),
                null,
                listType(PullReviewComment.class));
    }

    /** Dismisses a review verdict; repository administration permission is required. */
    public PullReview dismissReview(
            String token,
            String owner,
            String repo,
            long index,
            long id,
            DismissPullReviewOptions body) {
        Objects.requireNonNull(body, "body");
        return call(
                token,
                inRepository(ForgejoRoutes.DISMISS_REVIEW, owner, repo, id(index), id(id)),
                body,
                json.constructType(PullReview.class));
    }

    /** Restores a dismissed review verdict. */
    public PullReview undismissReview(
            String token, String owner, String repo, long index, long id) {
        return call(
                token,
                inRepository(ForgejoRoutes.UNDISMISS_REVIEW, owner, repo, id(index), id(id)),
                null,
                json.constructType(PullReview.class));
    }

    /**
     * Reads the open pull request from a head branch into a base branch; a pair with none is a
     * {@link ForgejoException} with status 404.
     */
    public PullRequest pullOfBranches(
            String token, String owner, String repo, String base, String head) {
        return call(
                token,
                inRepository(
                        ForgejoRoutes.PULL_OF_BRANCHES, owner, repo, segment(base), segment(head)),
                null,
                json.constructType(PullRequest.class));
    }

    /**
     * Adds a comment to a review; Forgejo takes one on a submitted review too, even another
     * account's.
     */
    public PullReviewComment createReviewComment(
            String token,
            String owner,
            String repo,
            long index,
            long reviewId,
            CreatePullReviewComment body) {
        Objects.requireNonNull(body, "body");
        return call(
                token,
                inRepository(
                        ForgejoRoutes.CREATE_REVIEW_COMMENT, owner, repo, id(index), id(reviewId)),
                body,
                json.constructType(PullReviewComment.class));
    }

    /** Deletes a review's comment. */
    public void deleteReviewComment(
            String token, String owner, String repo, long index, long reviewId, long id) {
        delete(
                token,
                inRepository(
                        ForgejoRoutes.DELETE_REVIEW_COMMENT,
                        owner,
                        repo,
                        id(index),
                        id(reviewId),
                        id(id)));
    }

    /**
     * Reads a pull request's general comments, all in one answer, since Forgejo pages none; only
     * those updated since the given time when it is given.
     */
    @Override
    public List<Comment> issueComments(
            String token, String owner, String repo, long index, @Nullable Instant since) {
        Asked comments = inRepository(ForgejoRoutes.ISSUE_COMMENTS, owner, repo, id(index));
        return call(
                token,
                since == null ? comments : comments.query("since=" + segment(since.toString())),
                null,
                listType(Comment.class));
    }

    /** Writes a general comment on a pull request. */
    @Override
    public Comment createIssueComment(
            String token, String owner, String repo, long index, CreateIssueCommentOption body) {
        Objects.requireNonNull(body, "body");
        return call(
                token,
                inRepository(ForgejoRoutes.CREATE_ISSUE_COMMENT, owner, repo, id(index)),
                body,
                json.constructType(Comment.class));
    }

    /** Edits a general comment, or a review comment by its id, which has no edit of its own. */
    public Comment editIssueComment(
            String token, String owner, String repo, long id, EditIssueCommentOption body) {
        Objects.requireNonNull(body, "body");
        return call(
                token,
                inRepository(ForgejoRoutes.EDIT_ISSUE_COMMENT, owner, repo, id(id)),
                body,
                json.constructType(Comment.class));
    }

    /**
     * Deletes a general comment. Forgejo answers a review comment's id with success and keeps the
     * comment; {@link #deleteReviewComment} deletes that.
     */
    public void deleteIssueComment(String token, String owner, String repo, long id) {
        delete(token, inRepository(ForgejoRoutes.DELETE_ISSUE_COMMENT, owner, repo, id(id)));
    }

    /** Reads the server's version, such as {@code 17.0.1}. */
    @Override
    public ServerVersion version(String token) {
        return call(
                token, asked(ForgejoRoutes.VERSION), null, json.constructType(ServerVersion.class));
    }

    /** Lists one page of commit statuses. */
    public Page<CommitStatus> statuses(
            String token, String owner, String repo, String sha, int page, int limit) {
        return page(
                token,
                inRepository(ForgejoRoutes.STATUSES, owner, repo, segment(sha))
                        .query(pageQuery(page, limit)),
                CommitStatus.class,
                page,
                limit);
    }

    /** Creates a commit status. */
    public CommitStatus createStatus(
            String token, String owner, String repo, String sha, CreateStatusOption body) {
        Objects.requireNonNull(body, "body");
        return call(
                token,
                inRepository(ForgejoRoutes.CREATE_STATUS, owner, repo, segment(sha)),
                body,
                json.constructType(CommitStatus.class));
    }

    /** Lists one page of Actions runs for a commit. */
    public Page<ActionRun> runs(
            String token, String owner, String repo, String sha, int page, int limit) {
        Answered<ListActionRunResponse> answer =
                exchange(
                        token,
                        inRepository(ForgejoRoutes.RUNS, owner, repo)
                                .query("head_sha=" + segment(sha) + paging(page, limit)),
                        null,
                        json.constructType(ListActionRunResponse.class));
        List<ActionRun> runs = answer.value().workflowRuns();
        Long total = answer.value().totalCount();
        List<ActionRun> items = runs == null ? List.of() : runs;
        // A run list's own count is a paging signal as much as a header is.
        boolean more =
                total == null
                        ? more(answer.headers(), page, limit, items.size())
                        : signalledMore(answer.headers(), page, limit)
                                || (long) page * limit < total;
        return new Page<>(items, more, total);
    }

    /** Reads the jobs of an Actions run; Forgejo returns a JSON array. */
    public List<ActionRunJob> jobs(String token, String owner, String repo, long runId) {
        return call(
                token,
                inRepository(ForgejoRoutes.JOBS, owner, repo, id(runId)),
                null,
                listType(ActionRunJob.class));
    }

    /**
     * Reads a branch, encoding each of its name's slash-separated parts as one path segment, as
     * Forgejo routes a name such as {@code porelo/t}; an empty or dot part is refused.
     */
    public Branch branch(String token, String owner, String repo, String branch) {
        return call(
                token,
                inRepository(ForgejoRoutes.BRANCH, owner, repo, segments(branch)),
                null,
                json.constructType(Branch.class));
    }

    /** Lists one page of repository webhooks. */
    public Page<Hook> hooks(String token, String owner, String repo, int page, int limit) {
        return page(
                token,
                inRepository(ForgejoRoutes.HOOKS, owner, repo).query(pageQuery(page, limit)),
                Hook.class,
                page,
                limit);
    }

    /** Creates a repository webhook. */
    public Hook createHook(String token, String owner, String repo, CreateHookOption body) {
        Objects.requireNonNull(body, "body");
        return call(
                token,
                inRepository(ForgejoRoutes.CREATE_HOOK, owner, repo),
                body,
                json.constructType(Hook.class));
    }

    /** Reads the authenticated account. */
    public User user(String token) {
        return call(token, asked(ForgejoRoutes.USER), null, json.constructType(User.class));
    }

    /** Lists one page of the authenticated account’s organizations. */
    public Page<Organization> organizations(String token, int page, int limit) {
        return page(
                token,
                asked(ForgejoRoutes.ORGANIZATIONS).query(pageQuery(page, limit)),
                Organization.class,
                page,
                limit);
    }

    /** Lists one page of an account's public SSH keys; Forgejo asks for a token for it too. */
    @Override
    public Page<PublicKey> userKeys(String token, String login, int page, int limit) {
        return page(
                token,
                asked(ForgejoRoutes.USER_KEYS, segment(login)).query(pageQuery(page, limit)),
                PublicKey.class,
                page,
                limit);
    }

    /**
     * Reads an account's public SSH keys without a token, as the lines of Forgejo's page {@code
     * <login>.keys} beside the API, which leaves out the keys' comments. A missing login is a
     * {@link ForgejoException} with status 404; no failure reads as an empty list.
     */
    @Override
    public List<String> plainKeys(String login) {
        return read(() -> plainKeysOnce(login));
    }

    private List<String> plainKeysOnce(String login) {
        Asked asked = asked(ForgejoRoutes.PLAIN_KEYS, segment(login));
        // The page lies at the web root, two levels above the API.
        URI uri = webRoot().resolve(asked.path());
        KeyPage page = new KeyPage();
        TimeLimit limit = timeout();
        byte[] bytes;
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
            ForgejoException verdict = page.verdict;
            throw verdict != null ? verdict : failed(ex, List.of(), limit);
        }
        ForgejoException verdict = page.verdict;
        if (verdict != null) {
            throw verdict;
        }
        return new String(bytes, StandardCharsets.UTF_8)
                .lines()
                .map(String::strip)
                .filter(line -> !line.isEmpty())
                .toList();
    }

    private static boolean isPlainText(String contentType) {
        int semicolon = contentType.indexOf(';');
        return (semicolon < 0 ? contentType : contentType.substring(0, semicolon))
                .strip()
                .equalsIgnoreCase("text/plain");
    }

    /**
     * Reads a key page: a refused answer is not read at all, and a plain text one only up to one
     * byte past its bound. Its verdict says why it stopped.
     */
    private final class KeyPage implements HttpResponse.BodyHandler<byte[]> {
        volatile @Nullable ForgejoException verdict;

        @Override
        public HttpResponse.BodySubscriber<byte[]> apply(HttpResponse.ResponseInfo info) {
            if (info.statusCode() != 200) {
                verdict =
                        new ForgejoException(
                                info.statusCode(),
                                "Forgejo key page request failed",
                                Delivery.ANSWERED,
                                rateLimit(info.headers()),
                                rateLimitDelay);
                return BoundedBytes.refusing();
            }
            if (!isPlainText(info.headers().firstValue("Content-Type").orElse(""))) {
                verdict = new ForgejoException(200, "Forgejo key page is not plain text");
                return BoundedBytes.refusing();
            }
            // A transport that retries may call again; only this answer's verdict counts.
            verdict = null;
            return BoundedBytes.whole(
                    MAX_PLAIN_KEYS_BYTES,
                    () ->
                            verdict =
                                    new ForgejoException(
                                            200, "Forgejo key page exceeds its bound"));
        }
    }

    /** Lists one page of the authenticated account's own SSH keys. */
    public Page<PublicKey> ownKeys(String token, int page, int limit) {
        return page(
                token,
                asked(ForgejoRoutes.OWN_KEYS).query(pageQuery(page, limit)),
                PublicKey.class,
                page,
                limit);
    }

    /** Lists one page of a repository's labels, each with its id, name, color and description. */
    public Page<Label> labels(String token, String owner, String repo, int page, int limit) {
        return page(
                token,
                inRepository(ForgejoRoutes.LABELS, owner, repo).query(pageQuery(page, limit)),
                Label.class,
                page,
                limit);
    }

    /**
     * Creates a repository label; its color is sent as six hexadecimal digits with a leading {@code
     * #}, and Forgejo answers it without.
     */
    public Label createLabel(String token, String owner, String repo, CreateLabelOption label) {
        Objects.requireNonNull(label, "label");
        return call(
                token,
                inRepository(ForgejoRoutes.CREATE_LABEL, owner, repo),
                label,
                json.constructType(Label.class));
    }

    /** Deletes a repository label by its id, which Forgejo names it by, not by its name. */
    public void deleteLabel(String token, String owner, String repo, long id) {
        delete(token, inRepository(ForgejoRoutes.DELETE_LABEL, owner, repo, id(id)));
    }

    /**
     * Changes a repository label named by its id: name, color (six hexadecimal digits with a
     * leading {@code #}) and description. A part left null is sent as null; a description so left
     * stayed as it was, and a pull request carrying the label carried it under its new name, as
     * recorded against Forgejo 17.
     */
    public Label updateLabel(
            String token, String owner, String repo, long id, EditLabelOption label) {
        Objects.requireNonNull(label, "label");
        return call(
                token,
                inRepository(ForgejoRoutes.EDIT_LABEL, owner, repo, id(id)),
                label,
                json.constructType(Label.class));
    }

    /** Adds an SSH key to the authenticated account; a key Forgejo already has is refused. */
    public PublicKey addKey(String token, CreateKeyOption body) {
        Objects.requireNonNull(body, "body");
        return call(token, asked(ForgejoRoutes.ADD_KEY), body, json.constructType(PublicKey.class));
    }

    /** Deletes one of the authenticated account's own SSH keys. */
    public void deleteKey(String token, long id) {
        delete(token, asked(ForgejoRoutes.DELETE_KEY, id(id)));
    }

    /**
     * Reads an account's permissions in an organization. Forgejo 17 leaves out {@code is_owner} for
     * anyone but an owner, so {@code isOwner()} is null then.
     */
    public OrganizationPermissions organizationPermissions(String token, String login, String org) {
        return call(
                token,
                asked(ForgejoRoutes.ORGANIZATION_PERMISSIONS, segment(login), segment(org)),
                null,
                json.constructType(OrganizationPermissions.class));
    }

    /** Creates a repository in an organization. */
    @Override
    public Repository createRepository(String token, String org, CreateRepoOption body) {
        Objects.requireNonNull(body, "body");
        return call(
                token,
                asked(ForgejoRoutes.CREATE_REPOSITORY, segment(org)),
                body,
                json.constructType(Repository.class));
    }

    /** Reads an account's public profile; Forgejo asks for a token for it too. */
    @Override
    public User profile(String token, String login) {
        return call(
                token,
                asked(ForgejoRoutes.PROFILE, segment(login)),
                null,
                json.constructType(User.class));
    }

    /** Reads an organization. */
    @Override
    public Organization organization(String token, String org) {
        return call(
                token,
                asked(ForgejoRoutes.ORGANIZATION, segment(org)),
                null,
                json.constructType(Organization.class));
    }

    /**
     * Lists one page of an organization's repositories, each with its name and original address.
     */
    @Override
    public Page<Repository> orgRepositories(String token, String org, int page, int limit) {
        return page(
                token,
                asked(ForgejoRoutes.ORG_REPOSITORIES, segment(org)).query(pageQuery(page, limit)),
                Repository.class,
                page,
                limit);
    }

    /**
     * Lists one page of the repositories a token reaches: its account's own, those it collaborates
     * on and those a team gives it. Whether one is private or empty, its permissions and its
     * default branch are null when Forgejo sends none; an empty one may name a default branch.
     */
    @Override
    public Page<Repository> userRepositories(String token, int page, int limit) {
        return page(
                token,
                asked(ForgejoRoutes.USER_REPOSITORIES).query(pageQuery(page, limit)),
                Repository.class,
                page,
                limit);
    }

    /** Lists one page of a repository's deploy keys. */
    @Override
    public Page<DeployKey> deployKeys(
            String token, String owner, String repo, int page, int limit) {
        return page(
                token,
                inRepository(ForgejoRoutes.DEPLOY_KEYS, owner, repo).query(pageQuery(page, limit)),
                DeployKey.class,
                page,
                limit);
    }

    /** Adds a deploy key to a repository, read-only when the body says so. */
    @Override
    public DeployKey addDeployKey(String token, String owner, String repo, CreateKeyOption body) {
        Objects.requireNonNull(body, "body");
        return call(
                token,
                inRepository(ForgejoRoutes.ADD_DEPLOY_KEY, owner, repo),
                body,
                json.constructType(DeployKey.class));
    }

    /** Deletes a repository's deploy key by its id. */
    @Override
    public void deleteDeployKey(String token, String owner, String repo, long id) {
        delete(token, inRepository(ForgejoRoutes.DELETE_DEPLOY_KEY, owner, repo, id(id)));
    }

    /**
     * Lists one page of a repository's commits on its default branch, newest first, without their
     * files and signature verdicts; a limit of one proves a token reaches the repository's code.
     */
    @Override
    public Page<Commit> commits(String token, String owner, String repo, int page, int limit) {
        return page(
                token,
                inRepository(ForgejoRoutes.COMMITS, owner, repo)
                        .query("stat=false&verification=false&files=false" + paging(page, limit)),
                Commit.class,
                page,
                limit);
    }

    /** Lists one page of a repository's direct forks, each with its owner, name and parent. */
    @Override
    public Page<Repository> forks(String token, String owner, String repo, int page, int limit) {
        return page(
                token,
                inRepository(ForgejoRoutes.FORKS, owner, repo).query(pageQuery(page, limit)),
                Repository.class,
                page,
                limit);
    }

    /**
     * Forks a repository into the authenticated account, or into the organization the body names;
     * Forgejo answers the fork at once.
     */
    @Override
    public Repository fork(String token, String owner, String repo, CreateForkOption body) {
        Objects.requireNonNull(body, "body");
        return call(
                token,
                inRepository(ForgejoRoutes.FORK, owner, repo),
                body,
                json.constructType(Repository.class));
    }

    /** Closes a pull request without merging it, and answers it as it then stands. */
    @Override
    public PullRequest closePull(String token, String owner, String repo, long index) {
        return call(
                token,
                inRepository(ForgejoRoutes.EDIT_PULL, owner, repo, id(index)),
                // The state alone, so no field left null can reach Forgejo as a change.
                Map.of("state", "closed"),
                json.constructType(PullRequest.class));
    }

    /** Reads a repository. */
    public Repository repository(String token, String owner, String repo) {
        return call(
                token,
                inRepository(ForgejoRoutes.REPOSITORY, owner, repo),
                null,
                json.constructType(Repository.class));
    }

    /** Reads a collaborator’s repository permission. */
    public RepoCollaboratorPermission permission(
            String token, String owner, String repo, String collaborator) {
        return call(
                token,
                inRepository(ForgejoRoutes.PERMISSION, owner, repo, segment(collaborator)),
                null,
                json.constructType(RepoCollaboratorPermission.class));
    }

    /**
     * Reads a job log, following at most five redirects and stripping authentication off origin. A
     * log is read to its end, however long, keeping its last 1 MiB, since a build reads a log's
     * tail. Each of its requests has five times the client's request timeout.
     */
    public JobLog jobLogs(String token, String owner, String repo, long jobId) {
        Asked asked = inRepository(ForgejoRoutes.JOB_LOGS, owner, repo, id(jobId));
        URI uri = base.resolve(asked.path());
        boolean inApi = true;
        boolean authenticate = true;
        for (int redirects = 0; redirects <= 5; redirects++) {
            Route route = inApi ? asked.route() : ForgejoRoutes.LOG_STORE;
            String repository = inApi ? asked.repository() : null;
            URI at = uri;
            boolean withToken = authenticate;
            LogAnswer answer = read(() -> logOnce(token, route, repository, at, withToken));
            HttpResponse<String> response = answer.response();
            if (List.of(301, 302, 303, 307, 308).contains(response.statusCode())) {
                if (redirects == 5) {
                    throw new ForgejoException(response.statusCode(), "Too many log redirects");
                }
                String location =
                        response.headers()
                                .firstValue("Location")
                                .orElseThrow(
                                        () ->
                                                new ForgejoException(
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
                    inApi = inApi(uri);
                } catch (IllegalArgumentException ex) {
                    throw new ForgejoException(response.statusCode(), "Invalid log redirect URI");
                }
            } else {
                check(response, lent(token, null, uri));
                return new JobLog(response.body(), answer.cut());
            }
        }
        throw new ForgejoException(0, "Too many log redirects");
    }

    private record LogAnswer(HttpResponse<String> response, boolean cut) {}

    private LogAnswer logOnce(
            String token, Route route, @Nullable String repository, URI uri, boolean authenticate) {
        BoundedAnswer answer = BoundedAnswer.log(rateLimitDelay);
        HttpResponse<String> response =
                send(token, route, repository, uri, null, authenticate, answer, longTimeout());
        if (response.statusCode() >= 500) check(response, lent(token, null, uri));
        return new LogAnswer(response, answer.cut());
    }

    private <T> T call(String token, Asked asked, @Nullable Object body, JavaType type) {
        Answered<T> answer = exchange(token, asked, body, type);
        return answer.value();
    }

    private <T> Page<T> page(String token, Asked asked, Class<T> element, int page, int limit) {
        return paged(exchange(token, asked, null, listType(element)), page, limit);
    }

    private static <T> Page<T> paged(Answered<List<T>> answer, int page, int limit) {
        return new Page<>(
                answer.value(),
                more(answer.headers(), page, limit, answer.value().size()),
                total(answer.headers()));
    }

    /**
     * Decides by Forgejo's paging headers when it sends any; without them a full page may have
     * more, so a caller reads on until a short or empty page rather than take a list cut short for
     * whole.
     */
    private static boolean more(HttpHeaders headers, int page, int limit, int items) {
        boolean signalled =
                headers.firstValue("x-hasmore").isPresent()
                        || !headers.allValues("link").isEmpty()
                        || total(headers) != null;
        return signalled ? signalledMore(headers, page, limit) : items >= limit;
    }

    /**
     * Forgejo says when more follows, links a next page when there is one and counts the whole
     * list. The count alone reckons with the limit asked, which a limit above Forgejo's maximum
     * makes too large.
     */
    private static boolean signalledMore(HttpHeaders headers, int page, int limit) {
        if (headers.firstValue("x-hasmore").orElse("").strip().equals("true")) {
            return true;
        }
        for (String value : headers.allValues("link")) {
            if (NEXT_LINK.matcher(value).find()) {
                return true;
            }
        }
        Long total = total(headers);
        return total != null && (long) page * limit < total;
    }

    private static @Nullable Long total(HttpHeaders headers) {
        String total = headers.firstValue("x-total-count").orElse("").strip();
        return total.matches("[0-9]{1,18}") ? Long.valueOf(total) : null;
    }

    /** Calls the API; a failure says whether the call was a write. */
    private <T> Answered<T> exchange(
            String token, Asked asked, @Nullable Object body, JavaType type) {
        String method = asked.route().method();
        boolean write = !method.equals("GET") && !method.equals("HEAD");
        try {
            return write
                    ? exchangeOnce(token, asked, body, type)
                    : read(() -> exchangeOnce(token, asked, body, type));
        } catch (ForgejoException failure) {
            throw failure.onWrite(write);
        }
    }

    /** Runs one read with its answer and its check, again as the retry says. */
    private <T extends @Nullable Object> T read(ScopedValue.CallableOp<T, RuntimeException> once) {
        Duration left = deadline == null ? null : Duration.between(Instant.now(), deadline);
        return retry.call(
                left,
                failure ->
                        failure instanceof ForgejoException refused
                                ? refused.again()
                                : Retry.Again.NO,
                once);
    }

    private <T> Answered<T> exchangeOnce(
            String token, Asked asked, @Nullable Object body, JavaType type) {
        HttpResponse<String> response =
                send(
                        token,
                        asked.route(),
                        asked.repository(),
                        base.resolve(asked.path()),
                        body,
                        true,
                        BoundedAnswer.json(rateLimitDelay, mostAnswerBytes),
                        timeout());
        List<String> credentials = credentials(token, body);
        check(response, credentials);
        try {
            T value = ForgejoJson.read(json, response.body(), type, credentials);
            return new Answered<>(value, response.headers());
        } catch (ForgejoException undecodable) {
            throw new ForgejoException(
                            undecodable.status(),
                            Objects.requireNonNull(undecodable.getMessage()),
                            Delivery.ANSWERED,
                            null,
                            null,
                            null,
                            List.of(),
                            new ForgeAnswer(response.statusCode(), null, null, null),
                            null)
                    .malformed();
        }
    }

    private HttpResponse<String> send(
            String token,
            Route route,
            @Nullable String repository,
            URI uri,
            @Nullable Object body,
            boolean authenticate,
            BoundedAnswer answer,
            TimeLimit limit) {
        if (token.isBlank() || token.chars().anyMatch(c -> c < 33 || c > 126)) {
            throw ForgejoException.malformedToken();
        }
        HttpResponse<String> response;
        try {
            HttpRequest.Builder request =
                    HttpRequest.newBuilder(uri)
                            .timeout(limit.time())
                            .header("Accept", "application/json");
            if (authenticate && sameOrigin(base, uri)) {
                request.header("Authorization", "token " + token);
            }
            if (body != null) {
                request.header("Content-Type", "application/json");
                request.method(
                        route.method(),
                        HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
            } else {
                request.method(route.method(), HttpRequest.BodyPublishers.noBody());
            }
            try (Sent<String> sent = http.send(route, request, answer)) {
                tellRepository(sent, route, repository);
                response = sent.response();
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw interrupted(ex, lent(token, body, uri));
        } catch (JsonProcessingException unwritable) {
            throw new ForgejoException(
                    0, "Forgejo request could not be written", Delivery.NOT_SENT, null);
        } catch (IOException | IllegalArgumentException ex) {
            // A transport may fail the exchange once the answer stops reading; its verdict stands.
            ForgejoException exceeded = answer.exceeded();
            throw exceeded != null
                    ? exceeded.malformed()
                    : failed(ex, lent(token, body, uri), limit);
        }
        ForgejoException exceeded = answer.exceeded();
        if (exceeded != null) {
            throw exceeded.malformed();
        }
        return response;
    }

    /** The token and every credential the body carries, to clean texts of. */
    private List<String> credentials(String token, @Nullable Object body) {
        List<String> credentials = new ArrayList<>();
        credentials.add(token);
        if (body != null) {
            collectCredentials(json.valueToTree(body), credentials);
        }
        // Elsewhere a member of this name is no credential.
        if (body instanceof CreateKeyOption deployKey) credentials.add(deployKey.key());
        return credentials;
    }

    /** Every value a transport's failure is cleaned of: a signed address is a right by itself. */
    private List<String> lent(String token, @Nullable Object body, URI uri) {
        List<String> lent = credentials(token, body);
        if (!sameOrigin(base, uri) || uri.getRawQuery() != null) {
            lent.add(uri.toString());
            if (uri.getRawQuery() != null) lent.add(uri.getRawQuery());
        }
        return lent;
    }

    private static ForgejoException interrupted(InterruptedException ex, List<String> lent) {
        return unanswered("Forgejo request interrupted", Delivery.SENT_UNANSWERED, ex, lent);
    }

    private static ForgejoException unanswered(
            String message, Delivery delivery, Exception cause, List<String> lent) {
        return new ForgejoException(
                0,
                message,
                delivery,
                null,
                null,
                null,
                List.of(),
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
    private ForgejoException failed(Exception ex, List<String> lent, @Nullable TimeLimit limit) {
        // Judged before the copy, which is no ConnectException.
        boolean notSent = ex instanceof IllegalArgumentException || neverConnected(ex);
        boolean expired = limit != null && timedOut(ex) && limit.ranOutAtDeadline();
        return unanswered(
                        expired
                                ? "Forgejo request failed: the call's deadline passed"
                                : "Forgejo request failed",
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

    /** Reads what an answer says of a rate limit. */
    static @Nullable RateLimit rateLimit(HttpHeaders headers) {
        return RateLimit.read(headers, Instant.now());
    }

    private record Answered<T>(T value, HttpHeaders headers) {}

    private void check(HttpResponse<String> response, List<String> credentials) {
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            String forgeMessage = null;
            List<String> forgeDetails = new ArrayList<>();
            try {
                var value = json.readTree(response.body());
                if (value != null
                        && value.path("message").isTextual()
                        && !value.path("message").asText().isBlank()) {
                    forgeMessage = ForgejoJson.safe(value.path("message").asText(), credentials);
                }
                if (value != null) {
                    for (JsonNode error : value.path("errors")) {
                        JsonNode text = error.isTextual() ? error : error.path("message");
                        if (text.isTextual()) {
                            forgeDetails.add(ForgejoJson.safe(text.asText(), credentials));
                        }
                    }
                }
            } catch (JsonProcessingException ex) {
                // The answer names a page and gives another text's first line.
            }
            throw new ForgejoException(
                    response.statusCode(),
                    "Forgejo request failed",
                    Delivery.ANSWERED,
                    rateLimit(response.headers()),
                    rateLimitDelay,
                    forgeMessage,
                    forgeDetails,
                    ForgeAnswer.read(
                            response.statusCode(),
                            response.headers(),
                            response.body(),
                            Instant.now(),
                            credentials),
                    null);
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

    private void delete(String token, Asked asked) {
        try {
            HttpResponse<String> response =
                    send(
                            token,
                            asked.route(),
                            asked.repository(),
                            base.resolve(asked.path()),
                            null,
                            true,
                            BoundedAnswer.json(rateLimitDelay, mostAnswerBytes),
                            timeout());
            check(response, List.of(token));
        } catch (ForgejoException failure) {
            throw failure.onWrite(true);
        }
    }

    private JavaType listType(Class<?> element) {
        return json.getTypeFactory().constructCollectionType(List.class, element);
    }

    /** Asks for something outside any repository; the arguments are already encoded. */
    private static Asked asked(Route route, String... encoded) {
        // Without its leading slash the path resolves below the base's own path.
        return new Asked(route, route.path(encoded).substring(1), null);
    }

    /** Asks for something in a repository; the arguments after it are already encoded. */
    private static Asked inRepository(Route route, String owner, String repo, String... encoded) {
        String[] all = new String[encoded.length + 2];
        all[0] = segment(owner);
        all[1] = segment(repo);
        System.arraycopy(encoded, 0, all, 2, encoded.length);
        return new Asked(route, route.path(all).substring(1), owner + "/" + repo);
    }

    /**
     * Names the repository only once Forgejo answered for it: a name it does not know may be
     * anything a caller made up. Forgejo sends a log's reader on only for a repository it knows.
     */
    private static void tellRepository(Sent<?> sent, Route route, @Nullable String repository) {
        if (repository == null) return;
        int status = sent.response().statusCode();
        boolean known =
                (status >= 200 && status < 300)
                        || status == 304
                        || (status == 302 && route.equals(ForgejoRoutes.JOB_LOGS));
        sent.detail(REPOSITORY, known ? repository : "unknown");
    }

    /** Returns whether an address a redirect names lies in this API. */
    private boolean inApi(URI uri) {
        return sameOrigin(base, uri)
                && uri.normalize().getRawPath().startsWith(base.normalize().getRawPath());
    }

    private static String paging(int page, int limit) {
        return "&" + pageQuery(page, limit);
    }

    private static String pageQuery(int page, int limit) {
        return "page=" + positive(page) + "&limit=" + positive(limit);
    }

    private static String id(long value) {
        return Long.toString(positive(value));
    }

    private static long positive(long value) {
        if (value <= 0) {
            throw new IllegalArgumentException("An identifier, page or limit must be positive");
        }
        return value;
    }

    /** Encodes each segment of a slash-separated name; empty and dot segments are refused. */
    private static String segments(String value) {
        List<String> encoded = new ArrayList<>();
        for (String part : value.split("/", -1)) {
            encoded.add(segment(part));
        }
        return String.join("/", encoded);
    }

    private static String segment(String value) {
        if (value.isBlank() || value.equals(".") || value.equals("..")) {
            throw new IllegalArgumentException(
                    "An API path or query value must not be blank or a dot segment");
        }
        return URLEncoder.encode(value, StandardCharsets.UTF_8)
                .replace("+", "%20")
                .replace(".", "%2E");
    }

    private static void validateUri(URI uri) {
        if (!("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))
                || uri.getHost() == null
                || uri.getRawUserInfo() != null) {
            throw new IllegalArgumentException(
                    "Expected an HTTP URI with a host and no user information");
        }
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
