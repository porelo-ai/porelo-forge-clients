package org.fuin.porelo.forge.github;

import com.fasterxml.jackson.databind.JsonNode;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import org.fuin.porelo.forge.http.Http;
import org.fuin.porelo.forge.http.Retry;
import org.jspecify.annotations.Nullable;

/**
 * GitHub review thread queries and resolution mutations, and an organization project's board: its
 * fields, its items with their issues, and aliased mutations that save several parts at once.
 * Paging is by explicit cursor. Every caller value travels in the request's variables, never in its
 * text.
 *
 * <p>An instance is immutable: one may serve several threads at once, as long as the {@code
 * HttpClient} it was given can, which the JDK's can.
 */
public final class GitHubGraphQl implements GitHubThreads, GitHubProjects {
    /** Reads a page of threads and the first page of each thread's comments. */
    public static final String REVIEW_THREADS =
            """
            query ReviewThreads($owner: String!, $repo: String!, $number: Int!, $after: String) {
              repository(owner: $owner, name: $repo) {
                pullRequest(number: $number) {
                  reviewThreads(first: 100, after: $after) {
                    nodes {
                      id isResolved isOutdated path line diffSide startDiffSide
                      resolvedBy { login id databaseId }
                      comments(first: 100) {
                        nodes {
                          id databaseId body createdAt state
                          author { login ... on User { id databaseId } ... on Bot { id databaseId } }
                        }
                        pageInfo { hasNextPage endCursor }
                      }
                    }
                    pageInfo { hasNextPage endCursor }
                  }
                }
              }
            }
            """;

    /** Continues a thread's comments when its first page was incomplete. */
    public static final String THREAD_COMMENTS =
            """
            query ThreadComments($id: ID!, $after: String) {
              node(id: $id) {
                ... on PullRequestReviewThread {
                  comments(first: 100, after: $after) {
                    nodes {
                      id databaseId body createdAt state
                      author { login ... on User { id databaseId } ... on Bot { id databaseId } }
                    }
                    pageInfo { hasNextPage endCursor }
                  }
                }
              }
            }
            """;

    /** Reads one thread by its node ID, its state, its resolver and the first page of comments. */
    public static final String REVIEW_THREAD =
            """
            query ReviewThread($id: ID!) {
              node(id: $id) {
                ... on PullRequestReviewThread {
                  id isResolved isOutdated path line diffSide startDiffSide
                  resolvedBy { login id databaseId }
                  comments(first: 100) {
                    nodes {
                      id databaseId body createdAt state
                      author { login ... on User { id databaseId } ... on Bot { id databaseId } }
                    }
                    pageInfo { hasNextPage endCursor }
                  }
                }
              }
            }
            """;

    /** Resolves a review thread. */
    public static final String RESOLVE_REVIEW_THREAD =
            """
            mutation ResolveReviewThread($id: ID!) {
              resolveReviewThread(input: {threadId: $id}) { thread { id isResolved } }
            }
            """;

    /** Reopens a review thread. */
    public static final String UNRESOLVE_REVIEW_THREAD =
            """
            mutation UnresolveReviewThread($id: ID!) {
              unresolveReviewThread(input: {threadId: $id}) { thread { id isResolved } }
            }
            """;

    /** Reads whether a pull request is merged and the commit its merge made. */
    public static final String MERGE_COMMIT =
            """
            query MergeCommit($owner: String!, $repo: String!, $number: Int!) {
              repository(owner: $owner, name: $repo) {
                pullRequest(number: $number) { merged mergeCommit { oid } }
              }
            }
            """;

    private static final java.util.regex.Pattern COMMIT =
            java.util.regex.Pattern.compile("[0-9a-f]{40}|[0-9a-f]{64}");

    private final GitHubClient client;
    private final int sideBySide;

    /** Creates a lenient GraphQL reader using the supplied API base and transport. */
    public GitHubGraphQl(URI base, Http http) {
        this(base, http, Strictness.LENIENT);
    }

    /** Creates a GraphQL reader; automatic redirects are refused. */
    public GitHubGraphQl(URI base, Http http, Strictness strictness) {
        this(
                base,
                http,
                strictness,
                GitHubClient.DEFAULT_REQUEST_TIMEOUT,
                GitHubClient.DEFAULT_RATE_LIMIT_DELAY);
    }

    /**
     * Creates a GraphQL reader with its own time limits; automatic redirects are refused.
     *
     * @param requestTimeout the timeout each request carries, as the JDK applies it
     * @param rateLimitDelay how long to wait after a rate limit whose answer names no wait
     */
    public GitHubGraphQl(
            URI base,
            Http http,
            Strictness strictness,
            Duration requestTimeout,
            Duration rateLimitDelay) {
        this(
                new GitHubClient(
                        base, GitHubClient.WEB, http, strictness, requestTimeout, rateLimitDelay));
    }

    private GitHubGraphQl(GitHubClient client) {
        this(client, 1);
    }

    private GitHubGraphQl(GitHubClient client, int sideBySide) {
        this.client = client;
        this.sideBySide = sideBySide;
    }

    /** At most this many of {@link #changeIssues}' requests are in flight at once. */
    public static final int MAX_SIDE_BY_SIDE = 8;

    /**
     * Returns a copy whose {@link #changeIssues} sends up to this many requests at once, keeping
     * every other setting; 1, the default, sends them one after the other. A request still waits
     * for every earlier one that touches an issue, item or other node it touches, so changes of one
     * issue keep their order.
     *
     * <p>Changes in different requests are not ordered against each other unless they touch the
     * same node. A change of a project item ({@code Value}, {@code Position}) and a change of its
     * issue ({@code Close}, {@code Reopen}, {@code Labels}) touch different nodes, so either may
     * land first. A caller whose changes must land in order puts them within one request's reach or
     * into later calls.
     *
     * <p>With {@link #changeIssuesReadBack}, each part reads its item right after its own write,
     * while a request beside it may still change that item; so a caller lays the outcomes on its
     * copy by the time each item read back carries, such as its issue's {@code updatedAt}, not by
     * their place in the batch.
     *
     * <p>A listener set with {@link #withListener} may be called from several threads at once.
     *
     * @param requests 1 to {@value #MAX_SIDE_BY_SIDE}
     */
    public GitHubGraphQl withRequestsSideBySide(int requests) {
        if (requests < 1 || requests > MAX_SIDE_BY_SIDE)
            throw new IllegalArgumentException(
                    "Expected 1 to " + MAX_SIDE_BY_SIDE + " requests side by side");
        return new GitHubGraphQl(client, requests);
    }

    /**
     * Creates a lenient GraphQL client from the instance's web address, deriving its API base:
     * {@code https://api.github.com/} for github.com, {@code <root>api/} otherwise.
     */
    public static GitHubGraphQl forWeb(URI web, Http http) {
        URI root = GitHubClient.webRoot(web);
        return new GitHubGraphQl(
                new GitHubClient(GitHubClient.apiOf(root, "api/"), root, http, Strictness.LENIENT));
    }

    /** Returns a GraphQL client whose every request ends by the deadline. */
    @Override
    public GitHubGraphQl within(java.time.Instant deadline) {
        return new GitHubGraphQl(client.within(deadline), sideBySide);
    }

    /**
     * Returns a copy with this bound on successful JSON answers, keeping every other setting,
     * including the deadline.
     *
     * @param mostAnswerBytes the most bytes a successful JSON answer may have
     * @throws IllegalArgumentException if the bound is not positive or exceeds {@link
     *     GitHubClient#DEFAULT_MOST_ANSWER_BYTES}
     */
    @Override
    public GitHubGraphQl withMostAnswerBytes(int mostAnswerBytes) {
        return new GitHubGraphQl(client.withMostAnswerBytes(mostAnswerBytes), sideBySide);
    }

    /**
     * Returns a copy that tells the listener of every answer it reads, keeping every other setting,
     * as {@link GitHubClient#withListener} says. With {@link #withRequestsSideBySide}, one call
     * calls it from several threads at once.
     *
     * @param listener what is told of each answer, replacing any listener this client has
     */
    public GitHubGraphQl withListener(Consumer<Exchange> listener) {
        return new GitHubGraphQl(client.withListener(listener), sideBySide);
    }

    /**
     * Returns a copy that tries a query again as {@link GitHubClient#withRetry} says; a mutation is
     * sent once.
     */
    public GitHubGraphQl withRetry(Retry retry) {
        return new GitHubGraphQl(client.withRetry(retry), sideBySide);
    }

    /** Reads a page of threads; a null cursor requests the first page. */
    public ThreadsResponse reviewThreads(
            String token, String owner, String repo, int number, @Nullable String after) {
        if (number <= 0 || owner.isBlank() || repo.isBlank()) {
            throw new IllegalArgumentException(
                    "Expected an owner, repository and positive pull number");
        }
        Map<String, Object> variables = new LinkedHashMap<>();
        variables.put("owner", owner);
        variables.put("repo", repo);
        variables.put("number", number);
        if (after != null) variables.put("after", after);
        return client.graphQl(
                token,
                Map.of("query", REVIEW_THREADS, "variables", variables),
                ThreadsResponse.class);
    }

    /** Reads another page of comments for a thread. */
    public CommentsResponse threadComments(String token, String id, @Nullable String after) {
        requireId(id);
        Map<String, Object> variables = new LinkedHashMap<>();
        variables.put("id", id);
        if (after != null) variables.put("after", after);
        return client.graphQl(
                token,
                Map.of("query", THREAD_COMMENTS, "variables", variables),
                CommentsResponse.class);
    }

    /** Reads one thread identified by its GraphQL node ID; an unknown ID reads a null node. */
    public ThreadResponse reviewThread(String token, String id) {
        requireId(id);
        return client.graphQlNode(
                token,
                Map.of("query", REVIEW_THREAD, "variables", Map.of("id", id)),
                ThreadResponse.class);
    }

    /**
     * Reads the commit a pull request's merge made on its base branch: the merge commit, the
     * squashed commit or the commit a rebase moved the base to; null while it is not merged. A
     * missing repository or pull request fails as GitHub answers it.
     */
    public @Nullable String mergeCommit(String token, String owner, String repo, int number) {
        if (number <= 0 || owner.isBlank() || repo.isBlank()) {
            throw new IllegalArgumentException(
                    "Expected an owner, repository and positive pull number");
        }
        Map<String, Object> variables = new LinkedHashMap<>();
        variables.put("owner", owner);
        variables.put("repo", repo);
        variables.put("number", number);
        return query(
                token,
                Map.of("query", MERGE_COMMIT, "variables", variables),
                GitHubGraphQl::readMergeCommit);
    }

    private static @Nullable String readMergeCommit(JsonNode data) {
        JsonNode pull = data.path("repository").path("pullRequest");
        if (!pull.isObject() || !pull.path("merged").isBoolean()) {
            throw new UnreadableAnswer("repository.pullRequest");
        }
        JsonNode commit = pull.path("mergeCommit");
        // GitHub leaves the merge commit out or null before a merge; a commit there contradicts it.
        if (!pull.path("merged").booleanValue()) {
            if (!commit.isNull() && !commit.isMissingNode()) {
                throw new UnreadableAnswer("repository.pullRequest.mergeCommit");
            }
            return null;
        }
        String oid = commit.path("oid").asText("");
        if (!COMMIT.matcher(oid).matches()) {
            throw new UnreadableAnswer("repository.pullRequest.mergeCommit.oid");
        }
        return oid;
    }

    /** Resolves a thread identified by its GraphQL node ID. */
    public ResolveResponse resolveReviewThread(String token, String id) {
        requireId(id);
        return client.graphQl(
                token,
                Map.of("query", RESOLVE_REVIEW_THREAD, "variables", Map.of("id", id)),
                ResolveResponse.class);
    }

    /** Reopens a thread identified by its GraphQL node ID. */
    public UnresolveResponse unresolveReviewThread(String token, String id) {
        requireId(id);
        return client.graphQl(
                token,
                Map.of("query", UNRESOLVE_REVIEW_THREAD, "variables", Map.of("id", id)),
                UnresolveResponse.class);
    }

    /**
     * At most this many issues are made, or added to a project, in one mutation: as measured,
     * GitHub makes or adds them one after the other and ends a request at about 10 s with a 502,
     * having applied part of it; 5 issues took 3 to 4 s and 5 items 4.6 to 5.3 s, 10 items up to
     * 9.4 s and 10 issues up to 8 s, while 25 items and 50 of either answered 502.
     */
    public static final int MAX_BATCH = 5;

    /** At most this many options are set on a single-select field at once. */
    public static final int MAX_OPTIONS = 50;

    /**
     * At most this many field values go into one mutation: as measured, one of 50 answered 502
     * three times in a row and applied part of its values each time, while 10 passed.
     */
    public static final int MAX_FIELD_WRITES = 10;

    /**
     * At most this many changes of any kind go into one {@link #changeItems} mutation: as measured,
     * GitHub applies them one after the other and ends a request at about 10 s with a 502, having
     * applied part of it; a field value or a text takes about 0.6 s, a 60000-character one about 1
     * s, a new link up to 0.5 s, so 8 values took 4.6 s and 12 took 7.6 s, while 20 values and 16
     * texts answered 502.
     */
    public static final int MAX_ITEM_CHANGES = 8;

    /**
     * The most a request's changes may weigh, in tenths of a second GitHub takes for them: a close,
     * a reopen or an item added weighs 10, a comment 8 and every other change 6, as measured, so a
     * request ends well before GitHub's cut at about 10 s.
     */
    public static final int MAX_REQUEST_WEIGHT = 50;

    /** A text this long takes GitHub about a second, as measured with 60000 characters. */
    private static final int LONG_TEXT = 10_000;

    private static int length(ItemChange.Text text) {
        return (text.title() != null ? text.title().length() : 0)
                + (text.body() != null ? text.body().length() : 0);
    }

    /** What the changes weigh together, as {@link #MAX_REQUEST_WEIGHT} counts it. */
    static int weight(List<ItemChange> changes) {
        int weight = 0;
        for (ItemChange change : changes) {
            weight +=
                    switch (change) {
                        case ItemChange.Close close -> 10;
                        case ItemChange.Reopen reopen -> 10;
                        case ItemChange.AddToBoard add -> 10;
                        case ItemChange.Comment comment -> 8;
                        case ItemChange.Text text -> length(text) > LONG_TEXT ? 10 : 6;
                        case ItemChange.Value value -> 6;
                        case ItemChange.AddBlocker add -> 6;
                        case ItemChange.RemoveBlocker remove -> 6;
                        case ItemChange.AddSub add -> 6;
                        case ItemChange.RemoveSub remove -> 6;
                        case ItemChange.Assignees assignees -> 6;
                        case ItemChange.Labels labels -> 6;
                        case ItemChange.IssueType type -> 6;
                        case ItemChange.SubOrder order -> 6;
                        case ItemChange.Position position -> 6;
                    };
        }
        return weight;
    }

    /**
     * What the changes weigh when each part reads its item back: {@value #READ_BACK_WEIGHT} more
     * for each part that reads one. As measured, a value, a close, labels and a sub-issue that
     * weigh 2.8 s together took GitHub 3.2 to 4.4 s with their read-backs, 0.1 to 0.4 s more a
     * part; the upper end keeps a request short of GitHub's cut.
     */
    static int weight(List<ItemChange> changes, boolean readBack) {
        int weight = weight(changes);
        if (readBack)
            for (ItemChange change : changes)
                if (ProjectBoard.readsBack(change)) weight += READ_BACK_WEIGHT;
        return weight;
    }

    /** What reading a part's item back adds to its weight, in tenths of a second as measured. */
    static final int READ_BACK_WEIGHT = 4;

    /** At most this many issues are read by id in one query. */
    public static final int MAX_ISSUES = 100;

    /**
     * At most this many issues are closed, or reopened, in one mutation: as measured, GitHub takes
     * about a second for each, one after the other, and ends a request at about 10 s with a 502,
     * having applied part of it; 5 took about 5 s, 10 up to 10 s, 25 and 50 always answered 502.
     */
    public static final int MAX_CLOSES = 5;

    /**
     * At most this many comments are added in one mutation: as measured, 5 took 3 to 4 s, while 25
     * and 50 answered 502 after about 10 s.
     */
    public static final int MAX_COMMENTS = 5;

    /** At most this many issues' comments are read in one query; as measured, 100 took 2 s. */
    public static final int MAX_COMMENT_READS = 100;

    /**
     * Reads an organization project's id, title, last change and a page of its fields, each
     * single-select field with its options.
     *
     * @param after the cursor of the page of fields to read, null for the first
     */
    @Override
    public ProjectFields projectFields(
            String token, String org, int projectNumber, @Nullable String after) {
        ProjectBoard.requireId(org, "an organization");
        positive(projectNumber);
        return query(
                token,
                ProjectBoard.request(
                        ProjectBoard.PROJECT_FIELDS,
                        ProjectBoard.variables(
                                "org", org, "number", projectNumber, "after", after)),
                ProjectBoard::projectFields);
    }

    /** At most this many project items are read in one page. */
    public static final int MAX_ITEMS = 100;

    /**
     * How many of an issue's labels, sub-issues and blockers and of an item's field values a read
     * of the board takes; each list says whether more follow, and the rest is read by its cursor.
     *
     * @param labels 1 to 100
     * @param subIssues 1 to 100
     * @param blockedBy 1 to 100
     * @param fieldValues 1 to 100
     */
    public record ItemLimits(int labels, int subIssues, int blockedBy, int fieldValues) {
        /** The sizes a read takes when its caller names none. */
        public static final ItemLimits DEFAULT = new ItemLimits(100, 100, 100, 50);

        /** Requires each size within GitHub's bounds. */
        public ItemLimits {
            for (int size : new int[] {labels, subIssues, blockedBy, fieldValues}) {
                if (size < 1 || size > 100)
                    throw new IllegalArgumentException("Expected a list size of 1 to 100");
            }
        }
    }

    /**
     * Reads a page of {@value #MAX_ITEMS} of an organization project's items, each with its issue
     * and its field values; an item that is a draft or a pull request has no issue.
     *
     * @param after the cursor of the page to read, null for the first
     */
    @Override
    public ProjectItems projectItems(
            String token, String org, int projectNumber, @Nullable String after) {
        return projectItems(token, org, projectNumber, after, MAX_ITEMS);
    }

    /**
     * Reads a page of an organization project's items, as {@link #projectItems(String, String, int,
     * String)} does, of the size given. A page GitHub ends for the resources it used fails with
     * {@link GitHubException#resourceLimited()}, and a smaller one may pass.
     *
     * @param after the cursor of the page to read, null for the first
     * @param first how many items the page holds, 1 to {@value #MAX_ITEMS}
     */
    @Override
    public ProjectItems projectItems(
            String token, String org, int projectNumber, @Nullable String after, int first) {
        return projectItems(token, org, projectNumber, after, first, ItemLimits.DEFAULT);
    }

    /**
     * Reads a page of an organization project's items, as {@link #projectItems(String, String, int,
     * String, int)} does, with each issue's and item's nested lists at the sizes given; a smaller
     * size costs GitHub less, and every list says whether more follow.
     *
     * @param after the cursor of the page to read, null for the first
     * @param first how many items the page holds, 1 to {@value #MAX_ITEMS}
     * @param limits how many of each nested list the page takes
     */
    @Override
    public ProjectItems projectItems(
            String token,
            String org,
            int projectNumber,
            @Nullable String after,
            int first,
            ItemLimits limits) {
        return projectItems(token, org, projectNumber, after, first, limits, null);
    }

    /**
     * Reads a page of an organization project's items with only what tells whether one changed:
     * each item's id, whether GitHub archived it and when it changed, and for an issue its id, when
     * it changed and, when asked, its first {@value ProjectBoard#STAMP_RELATIONS} sub-issues and
     * blockers, whose counts say whether a list was cut. Without them the read costs a point a page
     * less and answers far less. A page GitHub ends for the resources it used fails with {@link
     * GitHubException#resourceLimited()}, and a smaller one may pass.
     *
     * @param after the cursor of the page to read, null for the first
     * @param first how many items the page holds, 1 to {@value GitHubGraphQl#MAX_ITEMS}
     * @param query GitHub's item filter, passed unchanged, as {@link #projectItems(String, String,
     *     int, String, int, String)} takes it; null for every item
     * @param relations whether to read each issue's sub-issues and blockers; without them both are
     *     null on every stamp
     */
    @Override
    public ItemStamps projectItemStamps(
            String token,
            String org,
            int projectNumber,
            @Nullable String after,
            int first,
            @Nullable String query,
            boolean relations) {
        ProjectBoard.requireId(org, "an organization");
        positive(projectNumber);
        if (first < 1 || first > MAX_ITEMS)
            throw new IllegalArgumentException("Expected a page of 1 to " + MAX_ITEMS + " items");
        return query(
                token,
                ProjectBoard.request(
                        ProjectBoard.PROJECT_ITEM_STAMPS,
                        ProjectBoard.variables(
                                "org",
                                org,
                                "number",
                                projectNumber,
                                "first",
                                first,
                                "after",
                                after,
                                "query",
                                query,
                                "relations",
                                ProjectBoard.STAMP_RELATIONS,
                                "withRelations",
                                relations)),
                data -> ProjectBoard.itemStamps(data, relations));
    }

    /**
     * Reads a page of an organization project's items with their field values alone: each item's
     * id, whether GitHub archived it and when it changed, and for an issue its id and repository,
     * none of the issue's own content. A project GitHub does not know fails the read as {@link
     * #projectItems(String, String, int, String, int, ItemLimits, String)} does, and a page GitHub
     * ends for the resources it used fails with {@link GitHubException#resourceLimited()}, and a
     * smaller one may pass.
     *
     * @param after the cursor of the page to read, null for the first
     * @param first how many items the page holds, 1 to {@value #MAX_ITEMS}
     * @param fieldValues how many field values each item takes, 1 to 100
     * @param query GitHub's item filter, passed unchanged, as {@link #projectItems(String, String,
     *     int, String, int, String)} takes it; null for every item
     */
    @Override
    public ProjectItemValues projectItemValues(
            String token,
            String org,
            int projectNumber,
            @Nullable String after,
            int first,
            int fieldValues,
            @Nullable String query) {
        ProjectBoard.requireId(org, "an organization");
        positive(projectNumber);
        if (first < 1 || first > MAX_ITEMS)
            throw new IllegalArgumentException("Expected a page of 1 to " + MAX_ITEMS + " items");
        if (fieldValues < 1 || fieldValues > 100)
            throw new IllegalArgumentException("Expected a list size of 1 to 100");
        return query(
                token,
                ProjectBoard.request(
                        ProjectBoard.PROJECT_ITEM_VALUES,
                        ProjectBoard.variables(
                                "org",
                                org,
                                "number",
                                projectNumber,
                                "first",
                                first,
                                "after",
                                after,
                                "query",
                                query,
                                "fieldValues",
                                fieldValues)),
                ProjectBoard::projectItemValues);
    }

    /** At most this many of a repository's open issue ids are read in one page. */
    public static final int MAX_OPEN_ISSUE_IDS = 100;

    /**
     * Reads a page of a repository's open issue node ids alone, in GitHub's order of the issues'
     * creation, with how many issues are open. A repository GitHub does not know or the token
     * cannot see fails the read.
     *
     * @param repository the repository, {@code owner/name}
     * @param after the cursor of the page to read, null for the first
     * @param first how many ids the page holds, 1 to {@value #MAX_OPEN_ISSUE_IDS}
     */
    @Override
    public OpenIssueIds openIssueIds(
            String token, String repository, @Nullable String after, int first) {
        if (first < 1 || first > MAX_OPEN_ISSUE_IDS)
            throw new IllegalArgumentException(
                    "Expected a page of 1 to " + MAX_OPEN_ISSUE_IDS + " ids");
        return query(
                token,
                ProjectBoard.openIssueIds(repository, after, first),
                ProjectBoard::openIssueIds);
    }

    /**
     * Reads a page of those of an organization project's items that GitHub's filter selects, as
     * {@link #projectItems(String, String, int, String, int)} does; the total counts only the
     * selected items, and each filter has its own cursors.
     *
     * @param after the cursor of the page to read, null for the first
     * @param first how many items the page holds, 1 to {@value #MAX_ITEMS}
     * @param query GitHub's item filter, passed unchanged, such as {@code repo:<owner>/<name>} or
     *     {@code updated:>=<YYYY-MM-DD>}; null for every item. GitHub refuses no filter: one it
     *     does not understand, or one naming an unknown repository, answers no items and no error
     */
    @Override
    public ProjectItems projectItems(
            String token,
            String org,
            int projectNumber,
            @Nullable String after,
            int first,
            @Nullable String query) {
        return projectItems(token, org, projectNumber, after, first, ItemLimits.DEFAULT, query);
    }

    /**
     * Reads a page of those of an organization project's items that GitHub's filter selects, with
     * each issue's and item's nested lists at the sizes given, as {@link #projectItems(String,
     * String, int, String, int, ItemLimits)} and {@link #projectItems(String, String, int, String,
     * int, String)} do.
     *
     * @param after the cursor of the page to read, null for the first
     * @param first how many items the page holds, 1 to {@value #MAX_ITEMS}
     * @param limits how many of each nested list the page takes
     * @param query GitHub's item filter, passed unchanged, such as {@code repo:<owner>/<name>} or
     *     {@code updated:>=<YYYY-MM-DD>}; null for every item. GitHub refuses no filter: one it
     *     does not understand, or one naming an unknown repository, answers no items and no error
     */
    @Override
    public ProjectItems projectItems(
            String token,
            String org,
            int projectNumber,
            @Nullable String after,
            int first,
            ItemLimits limits,
            @Nullable String query) {
        Objects.requireNonNull(limits, "limits");
        ProjectBoard.requireId(org, "an organization");
        positive(projectNumber);
        if (first < 1 || first > MAX_ITEMS)
            throw new IllegalArgumentException("Expected a page of 1 to " + MAX_ITEMS + " items");
        return query(
                token,
                ProjectBoard.request(
                        ProjectBoard.PROJECT_ITEMS,
                        ProjectBoard.withLimits(
                                ProjectBoard.variables(
                                        "org",
                                        org,
                                        "number",
                                        projectNumber,
                                        "first",
                                        first,
                                        "after",
                                        after,
                                        "query",
                                        query),
                                limits)),
                ProjectBoard::projectItems);
    }

    /**
     * Reads issues by their node ids, each with its item and field values in the given project. An
     * id GitHub does not know, or one of no issue, reads as null in its place.
     *
     * @param issueIds one to {@value #MAX_ISSUES} distinct issue node ids
     */
    @Override
    public IssueBoard issueBoard(String token, List<String> issueIds, String projectId) {
        ProjectBoard.requireIds(issueIds, MAX_ISSUES, "issue id");
        ProjectBoard.requireId(projectId, "a project id");
        var answer =
                client.graphQlAnswer(
                        token,
                        ProjectBoard.request(
                                ProjectBoard.ISSUE_BOARD,
                                ProjectBoard.withLimits(
                                        ProjectBoard.variables("ids", issueIds),
                                        ItemLimits.DEFAULT)));
        dropUnknownNodes(answer);
        answer.failOnErrors();
        return read(answer, data -> ProjectBoard.issueBoard(data, issueIds.size(), projectId));
    }

    /**
     * Reads issues by repository and number in one query, each with its item and field values in
     * the given project, as {@link #issueBoard} reads them by id. A repository or number GitHub
     * does not know or the token cannot see, or the number of a pull request, reads as null in its
     * place.
     *
     * @param issues one to {@value #MAX_ISSUES} distinct issues
     */
    @Override
    public IssueBoard issueBoardByNumber(String token, List<IssueNumber> issues, String projectId) {
        ProjectBoard.requireIssues(issues, MAX_ISSUES);
        ProjectBoard.requireId(projectId, "a project id");
        var answer =
                client.graphQlAnswer(
                        token, ProjectBoard.issueBoardByNumber(issues, ItemLimits.DEFAULT));
        dropUnknownPlaces(answer);
        answer.failOnErrors();
        return read(answer, data -> ProjectBoard.issueBoardByNumber(data, issues, projectId));
    }

    /**
     * An unknown repository or number reads null in its place, with an error GitHub raises for that
     * place alone; an error for a place that holds a value stays and fails the read.
     */
    private static void dropUnknownPlaces(GitHubClient.GraphQlAnswer answer) {
        JsonNode data = answer.envelope().path("data");
        if (answer.envelope().path("errors")
                instanceof com.fasterxml.jackson.databind.node.ArrayNode errors) {
            errors.removeIf(
                    error ->
                            error.path("type").asText().equals("NOT_FOUND")
                                    && nullAt(data, error.path("path")));
        }
    }

    /** Whether a path of one or two aliases leads to a null GitHub answered there. */
    private static boolean nullAt(JsonNode data, JsonNode path) {
        if (!path.isArray() || path.isEmpty() || path.size() > 2) return false;
        JsonNode place = data;
        for (JsonNode step : path) {
            if (!step.isTextual() || !place.isObject() || !place.has(step.asText())) return false;
            place = place.get(step.asText());
        }
        return place.isNull();
    }

    /**
     * An unknown id reads null in its place, with an error GitHub raises for that place alone; an
     * error for a place that holds a node stays and fails the read.
     */
    private static void dropUnknownNodes(GitHubClient.GraphQlAnswer answer) {
        JsonNode nodes = answer.envelope().path("data").path("nodes");
        if (answer.envelope().path("errors")
                instanceof com.fasterxml.jackson.databind.node.ArrayNode errors) {
            errors.removeIf(
                    error ->
                            error.path("type").asText().equals("NOT_FOUND")
                                    && error.path("path").size() == 2
                                    && error.path("path").path(0).asText().equals("nodes")
                                    && error.path("path").path(1).isInt()
                                    && nodes.path(error.path("path").path(1).asInt()).isNull());
        }
    }

    // The look

    /**
     * At most this many repositories in one look: each is two aliased connections in one document,
     * and GitHub's limit on a document's nodes and complexity grows with every alias, so the look
     * stays far below it.
     */
    public static final int MAX_LOOK_REPOSITORIES = 50;

    /**
     * Reads in one query whether anything a poll watches has changed: the project's last change,
     * item count and first {@value ProjectBoard#LOOK_FIELDS} fields with their options, each
     * repository's count of open issues and when its newest issue of any state changed, and each
     * issue's last change and state; a look never pages the fields. A repository GitHub does not
     * know or the token cannot see is absent from the answer, and so is an id of no issue or one
     * GitHub does not know; any other error fails the read.
     *
     * @param projectId the project's node id
     * @param repositories 0 to {@value #MAX_LOOK_REPOSITORIES} distinct repositories, each {@code
     *     owner/name}
     * @param issueIds 0 to {@value #MAX_ISSUES} distinct issue node ids
     */
    @Override
    public Look look(
            String token, String projectId, List<String> repositories, List<String> issueIds) {
        ProjectBoard.requireId(projectId, "a project id");
        ProjectBoard.requireLook(repositories, issueIds);
        var answer =
                client.graphQlAnswer(token, ProjectBoard.look(projectId, repositories, issueIds));
        dropUnknownRepositories(answer, repositories.size());
        dropUnknownNodes(answer);
        answer.failOnErrors();
        return read(
                answer,
                data -> ProjectBoard.look(data, repositories, issueIds, answer.answeredAt()));
    }

    /**
     * An unknown repository reads null at its alias {@code r<i>}, with a {@code NOT_FOUND} GitHub
     * raises for that alias alone; any other error, the project's own included, stays.
     */
    private static void dropUnknownRepositories(GitHubClient.GraphQlAnswer answer, int asked) {
        JsonNode data = answer.envelope().path("data");
        if (answer.envelope().path("errors")
                instanceof com.fasterxml.jackson.databind.node.ArrayNode errors) {
            errors.removeIf(
                    error ->
                            error.path("type").asText().equals("NOT_FOUND")
                                    && error.path("path").size() == 1
                                    && ProjectBoard.lookAlias(error.path("path").path(0), asked)
                                    && data.path(error.path("path").path(0).asText()).isNull()
                                    && data.has(error.path("path").path(0).asText()));
        }
    }

    /**
     * What a poll's one query reads.
     *
     * @param projectUpdatedAt when the project last changed
     * @param itemCount GitHub's count of the project's items
     * @param fields the project's first {@value ProjectBoard#LOOK_FIELDS} fields, each
     *     single-select field with its options, as {@link #projectFields(String, String, int,
     *     String)} reads them
     * @param moreFields whether the project has more fields than the look read
     * @param repositories each repository GitHub knows, keyed {@code owner/name} as asked
     * @param issues each issue GitHub knows, keyed by its node id
     * @param cost what the query cost
     * @param answeredAt GitHub's time of the answer, from its {@code Date} header, to the second;
     *     null when the header is missing or unreadable. A poll compares a mark with it rather than
     *     with its own clock, which may run ahead of GitHub's.
     */
    public record Look(
            Instant projectUpdatedAt,
            int itemCount,
            List<ProjectField> fields,
            boolean moreFields,
            Map<String, RepositoryMark> repositories,
            Map<String, IssueMark> issues,
            GraphQlCost cost,
            @Nullable Instant answeredAt) {
        /** Requires every part, and keeps the maps from changing. */
        public Look {
            Objects.requireNonNull(projectUpdatedAt, "projectUpdatedAt");
            if (itemCount < 0) throw new IllegalArgumentException("Expected a count of 0 or more");
            fields = List.copyOf(fields);
            repositories =
                    java.util.Collections.unmodifiableMap(
                            new java.util.LinkedHashMap<>(repositories));
            issues = java.util.Collections.unmodifiableMap(new java.util.LinkedHashMap<>(issues));
            Objects.requireNonNull(cost, "cost");
        }
    }

    /**
     * A repository's issues, as a look reads them.
     *
     * @param newestUpdated when the issue of any state, open or closed, that changed last changed,
     *     null when the repository has no issue
     * @param openCount how many issues are open
     */
    public record RepositoryMark(@Nullable Instant newestUpdated, int openCount) {
        /** Requires a count of 0 or more. */
        public RepositoryMark {
            if (openCount < 0) throw new IllegalArgumentException("Expected a count of 0 or more");
        }
    }

    /**
     * An issue, as a look reads it.
     *
     * @param updatedAt when it last changed
     * @param open whether it is open
     */
    public record IssueMark(Instant updatedAt, boolean open) {
        /** Requires the time. */
        public IssueMark {
            Objects.requireNonNull(updatedAt, "updatedAt");
        }
    }

    /**
     * Adds issues to a project in one mutation; each saved part is the new item's id.
     *
     * @param contentIds one to {@value #MAX_BATCH} distinct issue node ids
     */
    @Override
    public Batch<String> addProjectItems(String token, String projectId, List<String> contentIds) {
        ProjectBoard.requireIds(contentIds, MAX_BATCH, "issue id");
        ProjectBoard.requireId(projectId, "a project id");
        List<Map<String, Object>> inputs = new java.util.ArrayList<>();
        for (String id : contentIds) inputs.add(Map.of("projectId", projectId, "contentId", id));
        return batch(
                token,
                ProjectBoard.batch(
                        "AddProjectItems",
                        "AddProjectV2ItemByIdInput",
                        inputs,
                        index -> "addProjectV2ItemById(input: $v" + index + ") { item { id } }"),
                inputs.size(),
                part -> ProjectBoard.itemId(part, "item"));
    }

    /**
     * Takes items off a project in one mutation; each item's issue stays in its repository. Each
     * saved part is the deleted item's id, which must be the one sent in that place.
     *
     * @param itemIds one to {@value #MAX_BATCH} distinct project item node ids
     */
    @Override
    public Batch<String> deleteProjectItems(String token, String projectId, List<String> itemIds) {
        ProjectBoard.requireIds(itemIds, MAX_BATCH, "item id");
        ProjectBoard.requireId(projectId, "a project id");
        List<Map<String, Object>> inputs = new java.util.ArrayList<>();
        for (String id : itemIds) inputs.add(Map.of("projectId", projectId, "itemId", id));
        return batch(
                token,
                ProjectBoard.batch(
                        "DeleteProjectItems",
                        "DeleteProjectV2ItemInput",
                        inputs,
                        index -> "deleteProjectV2Item(input: $v" + index + ") { deletedItemId }"),
                inputs.size(),
                (index, part) -> ProjectBoard.deletedItemId(part, itemIds.get(index)));
    }

    /**
     * Sets or clears several field values of a project's items in one mutation; each saved part is
     * the item's id.
     *
     * @param values one to {@value #MAX_FIELD_WRITES}, no two for the same item and field
     */
    @Override
    public Batch<String> setFieldValues(String token, String projectId, List<FieldValue> values) {
        ProjectBoard.requireSize(values, MAX_FIELD_WRITES, "field values");
        ProjectBoard.requireId(projectId, "a project id");
        java.util.Set<String> targets = new java.util.HashSet<>();
        List<ProjectBoard.Part> parts = new java.util.ArrayList<>();
        for (FieldValue value : values) {
            ProjectBoard.requireValue(value);
            if (!targets.add(value.itemId() + "\n" + value.fieldId())) {
                throw new IllegalArgumentException("Two values for one item and field");
            }
            parts.add(ProjectBoard.valuePart(projectId, value));
        }
        return batch(
                token,
                ProjectBoard.batch("SetFieldValues", parts),
                parts.size(),
                (index, part) -> parts.get(index).saved().apply(part));
    }

    /**
     * Writes changes of any kind in one mutation, as {@link GitHubProjects#changeItems} says.
     *
     * @param changes one to {@value #MAX_ITEM_CHANGES}, weighing at most {@value
     *     #MAX_REQUEST_WEIGHT}, no two of one target
     */
    @Override
    public Batch<String> changeItems(String token, String projectId, List<ItemChange> changes) {
        return changeItemsRequest(token, projectId, changes).get();
    }

    /**
     * Checks the changes and writes their mutation, and answers what sends it: a refusal here
     * leaves nothing on the wire.
     */
    private java.util.function.Supplier<Batch<String>> changeItemsRequest(
            String token, String projectId, List<ItemChange> changes) {
        List<ItemChange> sent = List.copyOf(changes);
        ProjectBoard.requireSize(sent, MAX_ITEM_CHANGES, "changes");
        if (weight(sent) > MAX_REQUEST_WEIGHT)
            throw new IllegalArgumentException("The changes weigh more than one request holds");
        ProjectBoard.requireId(projectId, "a project id");
        java.util.Set<List<String>> targets = new java.util.HashSet<>();
        List<ProjectBoard.Part> parts = new java.util.ArrayList<>();
        for (ItemChange change : sent) {
            ProjectBoard.requireChange(change);
            List<String> target = ProjectBoard.target(change);
            if (target != null && !targets.add(target))
                throw new IllegalArgumentException("Two changes of one target");
            parts.add(ProjectBoard.part(projectId, change));
        }
        Map<String, Object> request = ProjectBoard.batch("ChangeItems", parts);
        return () ->
                batch(
                        token,
                        request,
                        parts.size(),
                        (index, part) -> parts.get(index).saved().apply(part));
    }

    /**
     * Writes any number of changes, as {@link GitHubProjects#changeIssues} says.
     *
     * @param changes one or more, no two of one target
     */
    @Override
    public Batch<String> changeIssues(String token, String projectId, List<ItemChange> changes) {
        return send(
                token,
                projectId,
                changes,
                false,
                request -> changeItemsRequest(token, projectId, request));
    }

    /**
     * Writes any number of changes as {@link #changeIssues} does, each part reading back the item
     * it changed, so a caller lays every result on its copy of the board without a read of its own.
     * A saved part's value is the item as {@link #projectItems} reads it: a value's or a new
     * item's, an issue's item on the project for a change of an issue, the sub-issue's for a
     * sub-issue added or removed, the blocked issue's for a blocker, the parent's for a sub-issue's
     * place. A part saved reads null when it reads nothing back, a comment or an item's place, or
     * when its issue has no item on the project among its first {@value
     * ProjectBoard#READ_BACK_PROJECTS} projects. A part GitHub answered without its payload, or
     * with its payload and an error inside it, reads {@code UNKNOWN}, as does a part whose payload
     * cannot be read, its error naming the field; the other parts keep what they read back and the
     * next request is sent. Each part that reads back weighs what reading it back was measured to
     * take, so a request holds fewer.
     *
     * @param changes one or more, no two of one target
     */
    @Override
    public Written changeIssuesReadBack(String token, String projectId, List<ItemChange> changes) {
        Batch<ProjectBoard.ReadBack> read =
                send(
                        token,
                        projectId,
                        changes,
                        true,
                        request -> changeItemsReadBack(token, projectId, request));
        List<Batch.Outcome<ProjectItem>> outcomes = new java.util.ArrayList<>();
        Instant latest = null;
        for (Batch.Outcome<ProjectBoard.ReadBack> outcome : read.outcomes()) {
            ProjectBoard.ReadBack back = outcome.value();
            if (!outcome.saved() || back == null) {
                outcomes.add(
                        new Batch.Outcome<>(
                                null, Objects.requireNonNull(outcome.error()), outcome.kind()));
            } else if (back.unreadable() != null) {
                outcomes.add(Batch.Outcome.unknown(back.unreadable()));
            } else if (!back.answered()) {
                outcomes.add(
                        Batch.Outcome.unknown("GitHub answered the part without what it wrote"));
            } else {
                ProjectItem item = back.item();
                outcomes.add(item != null ? Batch.Outcome.of(item) : Batch.Outcome.savedWithout());
                Instant at = back.projectUpdatedAt();
                if (at != null && (latest == null || at.isAfter(latest))) latest = at;
            }
        }
        return new Written(new Batch<>(outcomes, read.rateLimit(), read.rateLimitDelay()), latest);
    }

    /**
     * What {@link #changeIssuesReadBack} wrote.
     *
     * @param batch one outcome per change, in order; a saved one holds the item it read back, or
     *     null where it reads none
     * @param projectUpdatedAt the latest {@code updatedAt} of the project any saved part answered,
     *     or null when none answered one
     */
    public record Written(Batch<ProjectItem> batch, @Nullable Instant projectUpdatedAt) {
        /** Requires the batch. */
        public Written {
            Objects.requireNonNull(batch, "batch");
        }
    }

    /**
     * What sends one mutation of up to {@value #MAX_ITEM_CHANGES} changes, each reading its item
     * back; a refusal while it is written leaves nothing on the wire.
     */
    private java.util.function.Supplier<Batch<ProjectBoard.ReadBack>> changeItemsReadBack(
            String token, String projectId, List<ItemChange> changes) {
        if (weight(changes, true) > MAX_REQUEST_WEIGHT)
            throw new IllegalArgumentException("The changes weigh more than one request holds");
        List<ProjectBoard.ReadBackPart> parts = new java.util.ArrayList<>();
        for (ItemChange change : changes) parts.add(ProjectBoard.readBackPart(projectId, change));
        Map<String, Object> request =
                ProjectBoard.batch(
                        "ChangeItems",
                        parts.stream().map(ProjectBoard.ReadBackPart::part).toList(),
                        ItemLimits.DEFAULT);
        return () ->
                batch(
                        token,
                        request,
                        parts.size(),
                        (index, part) -> readBack(parts.get(index), part));
    }

    /** Reads one part; what cannot be read costs that part alone, never the others beside it. */
    private static ProjectBoard.ReadBack readBack(ProjectBoard.ReadBackPart part, JsonNode answer) {
        try {
            return part.read().apply(answer);
        } catch (UnreadableAnswer
                | NullPointerException
                | IllegalArgumentException
                | ArithmeticException unreadable) {
            return ProjectBoard.ReadBack.unreadable(unreadableAnswer(unreadable));
        }
    }

    /**
     * Checks every change, splits them into requests and sends them, one after the other or side by
     * side, each written by the function given and sent by what it answers.
     */
    <T> Batch<T> send(
            String token,
            String projectId,
            List<ItemChange> changes,
            boolean readBack,
            java.util.function.Function<List<ItemChange>, java.util.function.Supplier<Batch<T>>>
                    write) {
        List<ItemChange> sent = List.copyOf(changes);
        if (sent.isEmpty()) throw new IllegalArgumentException("Expected a change");
        ProjectBoard.requireId(token, "a token");
        ProjectBoard.requireId(projectId, "a project id");
        java.util.Set<List<String>> targets = new java.util.HashSet<>();
        for (ItemChange change : sent) {
            ProjectBoard.requireChange(change);
            List<String> target = ProjectBoard.target(change);
            if (target != null && !targets.add(target))
                throw new IllegalArgumentException("Two changes of one target");
        }
        List<List<ItemChange>> requests = requests(sent, readBack);
        Sending<T> sending = new Sending<>(requests, write, List.of(token));
        if (sideBySide == 1 || requests.size() == 1) {
            for (int index = 0; index < requests.size(); index++) sending.send(index);
        } else {
            sending.sideBySide(sideBySide);
        }
        return sending.batch();
    }

    /**
     * One call's requests and what came of each: sent one after the other or side by side, each not
     * sent once an earlier one stopped the call.
     */
    private final class Sending<T> {
        private final List<List<ItemChange>> requests;
        private final java.util.function.Function<
                        List<ItemChange>, java.util.function.Supplier<Batch<T>>>
                write;
        private final List<@Nullable List<Batch.Outcome<T>>> outcomes;
        private @Nullable RateLimit rateLimit;
        private @Nullable Duration retryAfter;
        private final List<String> credentials;
        private @Nullable String stopped;

        Sending(
                List<List<ItemChange>> requests,
                java.util.function.Function<List<ItemChange>, java.util.function.Supplier<Batch<T>>>
                        write,
                List<String> credentials) {
            this.requests = requests;
            this.write = write;
            this.credentials = List.copyOf(credentials);
            this.outcomes = new java.util.ArrayList<>();
            for (int index = 0; index < requests.size(); index++) outcomes.add(null);
        }

        /** Sends one request unless the call stopped, and reads what came of it. */
        void send(int index) {
            List<ItemChange> request = requests.get(index);
            String reason;
            synchronized (this) {
                Instant deadline = client.deadline();
                if (stopped == null
                        && deadline != null
                        && Instant.now().plus(REQUEST_TIME).isAfter(deadline)) {
                    stopped = "Too little time left for another request";
                }
                reason = stopped;
            }
            if (reason != null) {
                set(index, notSent(request.size(), reason), null, null);
                return;
            }
            java.util.function.Supplier<Batch<T>> sender;
            try {
                sender = write.apply(request);
            } catch (RuntimeException refused) {
                // Refused while it was written, the request never went on the wire.
                set(
                        index,
                        notSent(
                                request.size(),
                                GitHubJson.safe(
                                        "The request was refused before it was sent: "
                                                + (refused.getMessage() != null
                                                        ? refused.getMessage()
                                                        : refused.getClass().getSimpleName()),
                                        credentials)),
                        null,
                        "An earlier request was not sent");
                return;
            }
            try {
                Batch<T> batch = sender.get();
                set(
                        index,
                        batch.outcomes(),
                        batch.rateLimit(),
                        batch.rateLimited() ? "An earlier request met GitHub's rate limit" : null);
            } catch (GitHubException failure) {
                String message =
                        GitHubJson.safe(
                                failure.getMessage() != null ? failure.getMessage() : "failed",
                                credentials);
                Batch.Kind kind = kind(failure);
                List<Batch.Outcome<T>> failed = new java.util.ArrayList<>();
                for (int part = 0; part < request.size(); part++)
                    failed.add(new Batch.Outcome<>(null, message, kind));
                String stop = null;
                if (kind != Batch.Kind.REFUSED) stop = "An earlier request did not complete";
                if (failure.kind() == FailureKind.CREDENTIAL_REFUSED)
                    stop = "GitHub refused the token";
                set(index, failed, failure.rateLimit(), stop);
            } catch (RuntimeException failure) {
                // A failure outside GitHub's answer, such as in the HTTP client, may come after
                // the request left, so its parts are unknown; the others keep what they saved.
                set(
                        index,
                        unknown(
                                request.size(),
                                GitHubJson.safe(
                                        "A request failed outside GitHub's answer: " + failure,
                                        credentials)),
                        null,
                        "An earlier request did not complete");
            }
        }

        private synchronized void set(
                int index,
                List<Batch.Outcome<T>> outcome,
                @Nullable RateLimit limit,
                @Nullable String stop) {
            outcomes.set(index, outcome);
            rateLimit = lower(rateLimit, limit);
            if (limit != null) retryAfter = longer(retryAfter, limit.retryAfter());
            if (stop != null && stopped == null) stopped = stop;
        }

        private static @Nullable Duration longer(@Nullable Duration one, @Nullable Duration other) {
            if (one == null || other == null) return one == null ? other : one;
            return one.compareTo(other) >= 0 ? one : other;
        }

        /**
         * The limit that leaves fewer requests, and on a tie the one whose window resets later:
         * requests side by side complete in any order, and the last to complete may not be the last
         * GitHub counted.
         */
        private static @Nullable RateLimit lower(
                @Nullable RateLimit kept, @Nullable RateLimit next) {
            if (next == null) return kept;
            if (kept == null) return next;
            Long keptLeft = kept.remaining();
            Long nextLeft = next.remaining();
            if (nextLeft == null) return keptLeft == null ? next : kept;
            if (keptLeft == null || nextLeft < keptLeft) return next;
            if (nextLeft > keptLeft) return kept;
            Instant keptReset = kept.reset();
            Instant nextReset = next.reset();
            if (keptReset == null) return next;
            return nextReset != null && nextReset.isAfter(keptReset) ? next : kept;
        }

        /**
         * Sends the requests side by side, at most so many at once, each after every earlier one
         * that touches a node it touches. An interrupt stops the call: what is in flight reads as
         * unknown, the rest as not sent.
         */
        void sideBySide(int most) {
            List<java.util.Set<String>> touched = new java.util.ArrayList<>();
            for (List<ItemChange> request : requests) touched.add(touched(request));
            var permits = new java.util.concurrent.Semaphore(most);
            List<java.util.concurrent.CompletableFuture<Void>> done = new java.util.ArrayList<>();
            try (var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
                for (int index = 0; index < requests.size(); index++) {
                    List<java.util.concurrent.CompletableFuture<Void>> before =
                            new java.util.ArrayList<>();
                    for (int earlier = 0; earlier < index; earlier++)
                        if (!java.util.Collections.disjoint(
                                touched.get(earlier), touched.get(index)))
                            before.add(done.get(earlier));
                    int at = index;
                    done.add(
                            java.util.concurrent.CompletableFuture.allOf(
                                            before.toArray(
                                                    java.util.concurrent.CompletableFuture[]::new))
                                    .thenRunAsync(
                                            // On another thread the caller's trace would be lost.
                                            client.http()
                                                    .carried(
                                                            () -> {
                                                                permits.acquireUninterruptibly();
                                                                try {
                                                                    send(at);
                                                                } finally {
                                                                    permits.release();
                                                                }
                                                            }),
                                            executor));
                }
                try {
                    java.util.concurrent.CompletableFuture.allOf(
                                    done.toArray(java.util.concurrent.CompletableFuture[]::new))
                            .get();
                } catch (InterruptedException interrupted) {
                    synchronized (this) {
                        if (stopped == null) stopped = "The call was interrupted";
                    }
                    executor.shutdownNow();
                    Thread.currentThread().interrupt();
                } catch (java.util.concurrent.ExecutionException failed) {
                    throw new IllegalStateException(
                            "A request failed outside GitHub's answer", failed.getCause());
                }
            }
        }

        synchronized Batch<T> batch() {
            List<Batch.Outcome<T>> all = new java.util.ArrayList<>();
            for (int index = 0; index < requests.size(); index++) {
                List<Batch.Outcome<T>> outcome = outcomes.get(index);
                // Only an interrupt leaves a request without an outcome: it was sent, or it was
                // about to be, and whether GitHub saved it is not known.
                all.addAll(
                        outcome != null
                                ? outcome
                                : unknown(requests.get(index).size(), "The call was interrupted"));
            }
            return new Batch<>(all, limit(Instant.now()), client.rateLimitDelay());
        }

        /**
         * The lowest limit with the longest {@code Retry-After} of any answer, since the lowest may
         * belong to a request GitHub took beside the one it refused. Where the lowest limit's reset
         * is a longer wait than another answer's {@code Retry-After}, it stands alone.
         */
        private @Nullable RateLimit limit(Instant now) {
            RateLimit lowest = rateLimit;
            if (lowest == null || Objects.equals(lowest.retryAfter(), retryAfter)) return lowest;
            Duration untilReset =
                    RateLimit.named(
                            new RateLimit(lowest.limit(), lowest.remaining(), lowest.reset(), null),
                            now);
            return new RateLimit(
                    lowest.limit(),
                    lowest.remaining(),
                    lowest.reset(),
                    Objects.equals(longer(retryAfter, untilReset), retryAfter) ? retryAfter : null);
        }
    }

    private static <T> List<Batch.Outcome<T>> notSent(int count, String reason) {
        List<Batch.Outcome<T>> outcomes = new java.util.ArrayList<>();
        for (int index = 0; index < count; index++) outcomes.add(Batch.Outcome.notSent(reason));
        return outcomes;
    }

    private static <T> List<Batch.Outcome<T>> unknown(int count, String reason) {
        List<Batch.Outcome<T>> outcomes = new java.util.ArrayList<>();
        for (int index = 0; index < count; index++)
            outcomes.add(new Batch.Outcome<>(null, reason, Batch.Kind.UNKNOWN));
        return outcomes;
    }

    /** Every node a request's changes name: two requests that share none may go side by side. */
    static java.util.Set<String> touched(List<ItemChange> request) {
        java.util.Set<String> nodes = new java.util.HashSet<>();
        for (ItemChange change : request) {
            switch (change) {
                case ItemChange.Value value -> nodes.add(value.value().itemId());
                case ItemChange.Text text -> nodes.add(text.issueId());
                case ItemChange.AddBlocker add -> {
                    nodes.add(add.issueId());
                    nodes.add(add.blockerId());
                }
                case ItemChange.RemoveBlocker remove -> {
                    nodes.add(remove.issueId());
                    nodes.add(remove.blockerId());
                }
                case ItemChange.AddSub add -> {
                    nodes.add(add.issueId());
                    nodes.add(add.subId());
                }
                case ItemChange.RemoveSub remove -> {
                    nodes.add(remove.issueId());
                    nodes.add(remove.subId());
                }
                case ItemChange.Assignees assignees -> nodes.add(assignees.issueId());
                case ItemChange.Labels labels -> nodes.add(labels.issueId());
                case ItemChange.IssueType type -> nodes.add(type.issueId());
                case ItemChange.SubOrder order -> {
                    nodes.add(order.parentId());
                    nodes.add(order.subId());
                    if (order.afterId() != null) nodes.add(order.afterId());
                    if (order.beforeId() != null) nodes.add(order.beforeId());
                }
                // A place on the board is relative to the others, so every move waits for the
                // moves before it.
                case ItemChange.Position position -> nodes.add("position");
                case ItemChange.Close close -> nodes.add(close.issueId());
                case ItemChange.Reopen reopen -> nodes.add(reopen.issueId());
                case ItemChange.AddToBoard add -> nodes.add(add.contentId());
                case ItemChange.Comment comment -> nodes.add(comment.subjectId());
            }
        }
        return nodes;
    }

    /** GitHub cuts a request at about 10 s, so one is not started with less time than that. */
    static final java.time.Duration REQUEST_TIME = java.time.Duration.ofSeconds(10);

    /** The changes in requests of at most {@value #MAX_ITEM_CHANGES} and their weight's bound. */
    static List<List<ItemChange>> requests(List<ItemChange> changes) {
        return requests(changes, false);
    }

    /**
     * As {@link #requests(List)}, weighing each part that reads its item back as {@link
     * #weight(List, boolean)} does.
     */
    static List<List<ItemChange>> requests(List<ItemChange> changes, boolean readBack) {
        List<List<ItemChange>> requests = new java.util.ArrayList<>();
        List<ItemChange> request = new java.util.ArrayList<>();
        for (ItemChange change : changes) {
            List<ItemChange> grown = new java.util.ArrayList<>(request);
            grown.add(change);
            if (!request.isEmpty()
                    && (grown.size() > MAX_ITEM_CHANGES
                            || weight(grown, readBack) > MAX_REQUEST_WEIGHT)) {
                requests.add(List.copyOf(request));
                request = new java.util.ArrayList<>(List.of(change));
            } else {
                request = grown;
            }
        }
        requests.add(List.copyOf(request));
        return requests;
    }

    /** What a whole request's failure makes of its parts. */
    private static Batch.Kind kind(GitHubException failure) {
        if (failure.delivery() == Delivery.NOT_SENT) return Batch.Kind.NOT_SENT;
        return switch (failure.kind()) {
            case RATE_LIMITED -> Batch.Kind.RATE_LIMITED;
            case CREDENTIAL_REFUSED, NOT_FOUND, REFUSED -> Batch.Kind.REFUSED;
            case WRITE_OUTCOME_UNKNOWN, MALFORMED, UNAVAILABLE, ATTACHMENT_NOT_SHOWN ->
                    Batch.Kind.UNKNOWN;
        };
    }

    /**
     * Replaces a single-select field's options with the given ones, in their order. GitHub gives
     * every option a new id, one whose name stays included, so a caller takes the ids from the
     * answer.
     *
     * @param options one to {@value #MAX_OPTIONS}, no name twice
     */
    @Override
    public FieldOptions setFieldOptions(String token, String fieldId, List<NewOption> options) {
        ProjectBoard.requireId(fieldId, "a field id");
        ProjectBoard.requireSize(options, MAX_OPTIONS, "options");
        java.util.Set<String> names = new java.util.HashSet<>();
        for (NewOption option : options) {
            ProjectBoard.requireId(option.name(), "an option name");
            ProjectBoard.requireId(option.color(), "an option color");
            if (!names.add(option.name()))
                throw new IllegalArgumentException("The same option name twice");
        }
        var answer =
                client.graphQlAnswer(
                        token,
                        ProjectBoard.request(
                                ProjectBoard.SET_FIELD_OPTIONS,
                                ProjectBoard.optionsInput(fieldId, options)));
        answer.failOnErrors();
        return read(answer, data -> ProjectBoard.fieldOptions(data, answer.rateLimit()));
    }

    /**
     * Reads a page of 100 of an issue's moves on a project's own {@code Status} field, oldest
     * first. A change of any other single-select field appears in no timeline.
     *
     * @param after the cursor of the page to read, null for the first
     */
    @Override
    public StatusChanges statusChanges(String token, String issueId, @Nullable String after) {
        ProjectBoard.requireId(issueId, "an issue id");
        return query(
                token,
                ProjectBoard.request(
                        ProjectBoard.STATUS_CHANGES,
                        ProjectBoard.variables("id", issueId, "after", after)),
                ProjectBoard::statusChanges);
    }

    /**
     * Reads the rest of an issue's labels, 100 a page, from the cursor its last page gave.
     *
     * @param issueId the issue's node id
     * @param after the cursor, as a {@code labelsPage} or the last page names it
     */
    @Override
    public ListPage<String> issueLabels(String token, String issueId, @Nullable String after) {
        return rest(
                token,
                ProjectBoard.ISSUE_LABELS,
                issueId,
                "an issue id",
                after,
                ProjectBoard::labels);
    }

    /**
     * Reads the rest of an issue's sub-issues, 100 a page, from the cursor its last page gave.
     *
     * @param issueId the issue's node id
     * @param after the cursor, as the issue's {@code subIssues} or the last page names it
     */
    @Override
    public ListPage<IssueRef> issueSubIssues(String token, String issueId, @Nullable String after) {
        return rest(
                token,
                ProjectBoard.ISSUE_SUB_ISSUES,
                issueId,
                "an issue id",
                after,
                data -> ProjectBoard.refs(data, "subIssues"));
    }

    /**
     * Reads the rest of the issues an issue is blocked by, 100 a page, from the cursor its last
     * page gave.
     *
     * @param issueId the issue's node id
     * @param after the cursor, as the issue's {@code blockedBy} or the last page names it
     */
    @Override
    public ListPage<IssueRef> issueBlockedBy(String token, String issueId, @Nullable String after) {
        return rest(
                token,
                ProjectBoard.ISSUE_BLOCKED_BY,
                issueId,
                "an issue id",
                after,
                data -> ProjectBoard.refs(data, "blockedBy"));
    }

    /**
     * Reads the rest of a project item's single-select, text and number values, 100 a page, from
     * the cursor its last page gave.
     *
     * @param itemId the item's node id
     * @param after the cursor, as a {@code valuesPage} or the last page names it
     */
    @Override
    public ListPage<ItemValue> itemValues(String token, String itemId, @Nullable String after) {
        return rest(
                token,
                ProjectBoard.ITEM_VALUES,
                itemId,
                "an item id",
                after,
                ProjectBoard::itemValues);
    }

    private <T> ListPage<T> rest(
            String token,
            String query,
            String id,
            String what,
            @Nullable String after,
            java.util.function.Function<JsonNode, ListPage<T>> read) {
        ProjectBoard.requireId(id, what);
        return query(
                token,
                ProjectBoard.request(query, ProjectBoard.variables("id", id, "after", after)),
                read);
    }

    /**
     * Creates several issues, in repositories of one owner, in one mutation.
     *
     * @param issues one to {@value #MAX_BATCH}
     */
    @Override
    public Batch<CreatedIssue> createIssues(String token, List<NewIssue> issues) {
        ProjectBoard.requireSize(issues, MAX_BATCH, "issues");
        List<Map<String, Object>> inputs = new java.util.ArrayList<>();
        for (NewIssue issue : issues) {
            ProjectBoard.requireId(issue.repositoryId(), "a repository id");
            ProjectBoard.requireId(issue.title(), "a title");
            if (issue.parentIssueId() != null)
                ProjectBoard.requireId(issue.parentIssueId(), "a parent issue id");
            if (!issue.labelIds().isEmpty())
                ProjectBoard.requireIds(issue.labelIds(), MAX_ISSUES, "label id");
            inputs.add(ProjectBoard.issueInput(issue));
        }
        return batch(
                token,
                ProjectBoard.batch(
                        "CreateIssues",
                        "CreateIssueInput",
                        inputs,
                        index ->
                                "createIssue(input: $v"
                                        + index
                                        + ") { issue { id databaseId number url } }"),
                inputs.size(),
                ProjectBoard::createdIssue);
    }

    /**
     * Closes several issues in one mutation, each with its reason; each saved part is the issue's
     * node id.
     *
     * @param closes one to {@value #MAX_CLOSES}, no issue twice
     */
    @Override
    public Batch<String> closeIssues(String token, List<IssueClose> closes) {
        ProjectBoard.requireIds(
                closes.stream().map(IssueClose::issueId).toList(), MAX_CLOSES, "issue id");
        List<Map<String, Object>> inputs = new java.util.ArrayList<>();
        for (IssueClose close : closes)
            inputs.add(Map.of("issueId", close.issueId(), "stateReason", close.reason().name()));
        return batch(
                token,
                ProjectBoard.batch(
                        "CloseIssues",
                        "CloseIssueInput",
                        inputs,
                        index -> "closeIssue(input: $v" + index + ") { issue { id } }"),
                inputs.size(),
                (index, part) -> ProjectBoard.issueId(part, closes.get(index).issueId()));
    }

    /**
     * Reopens several issues in one mutation; each saved part is the issue's node id.
     *
     * @param issueIds one to {@value #MAX_CLOSES} distinct issue node ids
     */
    @Override
    public Batch<String> reopenIssues(String token, List<String> issueIds) {
        ProjectBoard.requireIds(issueIds, MAX_CLOSES, "issue id");
        List<Map<String, Object>> inputs = new java.util.ArrayList<>();
        for (String id : issueIds) inputs.add(Map.of("issueId", id));
        return batch(
                token,
                ProjectBoard.batch(
                        "ReopenIssues",
                        "ReopenIssueInput",
                        inputs,
                        index -> "reopenIssue(input: $v" + index + ") { issue { id } }"),
                inputs.size(),
                (index, part) -> ProjectBoard.issueId(part, issueIds.get(index)));
    }

    /**
     * Adds several comments in one mutation, on issues or pull requests; each saved part is the new
     * comment's node id. A comment sent again is a second comment, so a caller retrying after a
     * failed call reads the comments first.
     *
     * @param comments one to {@value #MAX_COMMENTS}
     */
    @Override
    public Batch<String> addComments(String token, List<NewComment> comments) {
        ProjectBoard.requireSize(comments, MAX_COMMENTS, "comments");
        List<Map<String, Object>> inputs = new java.util.ArrayList<>();
        for (NewComment comment : comments) {
            ProjectBoard.requireId(comment.subjectId(), "a subject id");
            ProjectBoard.requireId(comment.body(), "a comment body");
            inputs.add(Map.of("subjectId", comment.subjectId(), "body", comment.body()));
        }
        return batch(
                token,
                ProjectBoard.batch(
                        "AddComments",
                        "AddCommentInput",
                        inputs,
                        index ->
                                "addComment(input: $v"
                                        + index
                                        + ") { commentEdge { node { id } } }"),
                inputs.size(),
                part -> ProjectBoard.itemId(part.path("commentEdge"), "node"));
    }

    /**
     * Reads issues' comments by their node ids: the newest 100 of each in one query, then each
     * issue's older ones, 100 a request, until none is left. An id GitHub does not know, or one of
     * no issue, is left out.
     *
     * @param issueIds one to {@value #MAX_COMMENT_READS} distinct issue node ids
     * @return each issue's whole comments, oldest first, in the order of the ids
     */
    @Override
    public Map<String, List<IssueComment>> issueComments(String token, List<String> issueIds) {
        ProjectBoard.requireIds(issueIds, MAX_COMMENT_READS, "issue id");
        var answer =
                client.graphQlAnswer(
                        token,
                        ProjectBoard.request(
                                ProjectBoard.ISSUE_COMMENTS,
                                ProjectBoard.variables("ids", issueIds)));
        dropUnknownNodes(answer);
        answer.failOnErrors();
        Map<String, ListPage<IssueComment>> newest =
                read(answer, data -> ProjectBoard.issueComments(data, issueIds));
        Map<String, List<IssueComment>> all = new LinkedHashMap<>();
        for (var issue : newest.entrySet()) {
            var page = issue.getValue();
            List<IssueComment> comments = new java.util.ArrayList<>(page.nodes());
            java.util.Set<String> followed = new java.util.HashSet<>();
            while (page.pageInfo().hasNextPage()) {
                String before = Objects.requireNonNull(page.pageInfo().endCursor(), "cursor");
                followed.add(before);
                page = olderComments(token, issue.getKey(), before, followed);
                comments.addAll(0, page.nodes());
            }
            all.put(issue.getKey(), List.copyOf(comments));
        }
        return java.util.Collections.unmodifiableMap(all);
    }

    private ListPage<IssueComment> olderComments(
            String token, String issueId, String before, java.util.Set<String> followed) {
        return query(
                token,
                ProjectBoard.request(
                        ProjectBoard.OLDER_ISSUE_COMMENTS,
                        ProjectBoard.variables("id", issueId, "before", before)),
                data -> ProjectBoard.olderComments(data, followed));
    }

    private <T> T query(
            String token,
            Map<String, Object> request,
            java.util.function.Function<JsonNode, T> reader) {
        var answer = client.graphQlAnswer(token, request);
        answer.failOnErrors();
        return read(answer, reader);
    }

    private static <T> T read(
            GitHubClient.GraphQlAnswer answer, java.util.function.Function<JsonNode, T> reader) {
        try {
            return reader.apply(answer.envelope().path("data"));
        } catch (UnreadableAnswer
                | NullPointerException
                | IllegalArgumentException
                | ArithmeticException unreadable) {
            throw new GitHubException(
                            answer.status(),
                            unreadableAnswer(unreadable),
                            Delivery.ANSWERED,
                            answer.rateLimit(),
                            false,
                            null,
                            false,
                            null,
                            new GitHubWords(answer.requestId(), null, List.of()))
                    .malformed()
                    .onWrite(answer.write());
        }
    }

    /** Says that an answer could not be read, with the field where it is known, never a value. */
    private static String unreadableAnswer(RuntimeException unreadable) {
        return "GitHub's GraphQL answer could not be read"
                + (unreadable instanceof UnreadableAnswer missing
                        ? ": " + missing.getMessage()
                        : "");
    }

    private <T> Batch<T> batch(
            String token,
            Map<String, Object> request,
            int parts,
            java.util.function.Function<JsonNode, T> reader) {
        var answer = client.graphQlAnswer(token, request);
        return read(answer, data -> ProjectBoard.batch(answer, parts, reader));
    }

    private <T> Batch<T> batch(
            String token,
            Map<String, Object> request,
            int parts,
            java.util.function.BiFunction<Integer, JsonNode, T> reader) {
        var answer = client.graphQlAnswer(token, request);
        return read(answer, data -> ProjectBoard.batch(answer, parts, reader));
    }

    private static int positive(int value) {
        if (value <= 0) throw new IllegalArgumentException("Expected a positive number");
        return value;
    }

    /** A part of a GraphQL answer that is missing or of another kind; names only the field. */
    static final class UnreadableAnswer extends RuntimeException {
        UnreadableAnswer(String field) {
            super(field, null, false, false);
        }
    }

    private static void requireId(String id) {
        if (id.isBlank()) throw new IllegalArgumentException("Expected a thread node ID");
    }

    /** Cursor state of a GitHub connection. */
    public record PageInfo(Boolean hasNextPage, @Nullable String endCursor) {
        /** Requires pagination state. */
        public PageInfo {
            Objects.requireNonNull(hasNextPage, "hasNextPage");
        }
    }

    /**
     * An account as GitHub names it; a user's or a bot's stable IDs are given, those of another
     * kind of account, or of a deleted one, are not.
     */
    public record Account(String login, @Nullable String id, @Nullable Long databaseId) {
        /** Requires the login. */
        public Account {
            Objects.requireNonNull(login, "login");
        }
    }

    /**
     * A review comment's node ID, REST identity, Markdown body, time, author and state; the author
     * of a deleted account is null. The state is {@code PENDING} for a comment of the reading
     * account's own review not yet submitted, which GitHub's REST list of review comments leaves
     * out, else {@code SUBMITTED}.
     */
    public record Comment(
            String id,
            @Nullable Long databaseId,
            String body,
            OffsetDateTime createdAt,
            @Nullable Account author,
            String state) {
        /**
         * Requires the comment's identity, text, time and state; some REST identities may be
         * unavailable.
         */
        public Comment {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(body, "body");
            Objects.requireNonNull(createdAt, "createdAt");
            Objects.requireNonNull(state, "state");
        }
    }

    /** One page of a thread's comments. */
    public record Comments(List<Comment> nodes, PageInfo pageInfo) {
        /** Copies the non-null comment collection. */
        public Comments {
            nodes = List.copyOf(nodes);
            Objects.requireNonNull(pageInfo, "pageInfo");
        }
    }

    /**
     * Thread state, source location and side of the diff, {@code LEFT} or {@code RIGHT} in GitHub's
     * terms; outdated threads may lack a current line, a single line has no start side, and an
     * unresolved thread, or one whose resolver is gone, has no resolver.
     */
    public record ReviewThread(
            String id,
            Boolean isResolved,
            Boolean isOutdated,
            String path,
            @Nullable Integer line,
            String diffSide,
            @Nullable String startDiffSide,
            @Nullable Account resolvedBy,
            Comments comments) {
        /** Requires the selected thread fields. */
        public ReviewThread {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(isResolved, "isResolved");
            Objects.requireNonNull(isOutdated, "isOutdated");
            Objects.requireNonNull(path, "path");
            Objects.requireNonNull(diffSide, "diffSide");
            Objects.requireNonNull(comments, "comments");
        }
    }

    /** One page of review threads. */
    public record Threads(List<ReviewThread> nodes, PageInfo pageInfo) {
        /** Copies the non-null thread collection. */
        public Threads {
            nodes = List.copyOf(nodes);
            Objects.requireNonNull(pageInfo, "pageInfo");
        }
    }

    /** The selected pull request connection. */
    public record PullRequest(Threads reviewThreads) {
        /** Requires the connection. */
        public PullRequest {
            Objects.requireNonNull(reviewThreads, "reviewThreads");
        }
    }

    /** Repository selection; an absent pull request is represented by null. */
    public record Repository(@Nullable PullRequest pullRequest) {}

    /** Query data; a repository hidden from the token may be null. */
    public record ThreadsData(@Nullable Repository repository) {}

    /** The GraphQL review thread envelope. */
    public record ThreadsResponse(ThreadsData data) {
        /** Requires query data. */
        public ThreadsResponse {
            Objects.requireNonNull(data, "data");
        }
    }

    /** A selected thread node, or null when absent. */
    public record CommentsData(@Nullable CommentsNode node) {}

    /** The thread's comment connection. */
    public record CommentsNode(Comments comments) {
        /** Requires comments. */
        public CommentsNode {
            Objects.requireNonNull(comments, "comments");
        }
    }

    /** The comment pagination envelope. */
    public record CommentsResponse(CommentsData data) {
        /** Requires query data. */
        public CommentsResponse {
            Objects.requireNonNull(data, "data");
        }
    }

    /** A selected thread, or null when no thread has the ID. */
    public record ThreadData(@Nullable ReviewThread node) {}

    /** The single thread envelope. */
    public record ThreadResponse(ThreadData data) {
        /** Requires query data. */
        public ThreadResponse {
            Objects.requireNonNull(data, "data");
        }
    }

    /** Thread state after a mutation. */
    public record ThreadState(String id, Boolean isResolved) {
        /** Requires identity and state. */
        public ThreadState {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(isResolved, "isResolved");
        }
    }

    /** Mutation payload. */
    public record ThreadPayload(ThreadState thread) {
        /** Requires the changed thread. */
        public ThreadPayload {
            Objects.requireNonNull(thread, "thread");
        }
    }

    /** Resolve mutation data. */
    public record ResolveData(ThreadPayload resolveReviewThread) {
        /** Requires the mutation payload. */
        public ResolveData {
            Objects.requireNonNull(resolveReviewThread, "resolveReviewThread");
        }
    }

    /** Resolve mutation envelope. */
    public record ResolveResponse(ResolveData data) {
        /** Requires mutation data. */
        public ResolveResponse {
            Objects.requireNonNull(data, "data");
        }
    }

    /** Unresolve mutation data. */
    public record UnresolveData(ThreadPayload unresolveReviewThread) {
        /** Requires the mutation payload. */
        public UnresolveData {
            Objects.requireNonNull(unresolveReviewThread, "unresolveReviewThread");
        }
    }

    /** Unresolve mutation envelope. */
    public record UnresolveResponse(UnresolveData data) {
        /** Requires mutation data. */
        public UnresolveResponse {
            Objects.requireNonNull(data, "data");
        }
    }

    /**
     * A single-select field's option.
     *
     * @param id the option's id, which a value names
     * @param name its name
     * @param color its color, such as {@code GRAY}
     * @param description its description
     */
    public record FieldOption(
            String id, String name, @Nullable String color, @Nullable String description) {
        /** Requires the id and name. */
        public FieldOption {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(name, "name");
        }
    }

    /**
     * A project's field.
     *
     * @param id the field's id
     * @param name its name
     * @param dataType GitHub's kind of field, such as {@code SINGLE_SELECT}, {@code TEXT} or {@code
     *     NUMBER}
     * @param options a single-select field's options, empty for any other
     * @param databaseId its numeric id, which REST's item list takes to name the fields it returns
     */
    public record ProjectField(
            String id, String name, String dataType, List<FieldOption> options, long databaseId) {
        /** Requires every part. */
        public ProjectField {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(dataType, "dataType");
            options = List.copyOf(options);
            if (databaseId < 1) throw new IllegalArgumentException("Expected a positive field id");
        }
    }

    /**
     * An organization project and a page of its fields.
     *
     * @param id the project's node id
     * @param title its title
     * @param updatedAt its last change, a field value's included
     * @param fields this page of its fields
     * @param pageInfo the cursor of the next page of fields
     * @param cost what the query cost
     */
    public record ProjectFields(
            String id,
            String title,
            Instant updatedAt,
            List<ProjectField> fields,
            PageInfo pageInfo,
            GraphQlCost cost) {
        /** Requires every part. */
        public ProjectFields {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(title, "title");
            Objects.requireNonNull(updatedAt, "updatedAt");
            fields = List.copyOf(fields);
            Objects.requireNonNull(pageInfo, "pageInfo");
            Objects.requireNonNull(cost, "cost");
        }
    }

    /**
     * An issue named by its repository and number.
     *
     * @param owner the repository's owner, an account or organization login
     * @param repository the repository's name
     * @param number the issue's number in it, 1 or more
     */
    public record IssueNumber(String owner, String repository, int number) {
        /** Requires an owner and a repository that are not blank, and a number of 1 or more. */
        public IssueNumber {
            if (owner == null || owner.isBlank())
                throw new IllegalArgumentException("Expected an owner");
            if (repository == null || repository.isBlank())
                throw new IllegalArgumentException("Expected a repository");
            if (number < 1) throw new IllegalArgumentException("Expected a number of 1 or more");
        }
    }

    /**
     * Another issue an issue names, as a sub-issue or a blocking one.
     *
     * @param id its node id
     * @param databaseId its {@code id} in REST, which REST's sub-issue and dependency calls take
     * @param number its number in its repository
     * @param repository its repository, {@code owner/name}
     */
    public record IssueRef(String id, long databaseId, int number, String repository) {
        /** Requires every part. */
        public IssueRef {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(repository, "repository");
        }
    }

    /**
     * An issue's parent, named so that a caller needs no read of its own to know it.
     *
     * @param id its node id
     * @param number its number in its repository
     * @param repository its repository, {@code owner/name}, which may differ from its sub-issue's
     */
    public record IssueParent(String id, int number, String repository) {
        /** Requires every part, and a number of 1 or more. */
        public IssueParent {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(repository, "repository");
            if (number < 1) throw new IllegalArgumentException("Expected a number of 1 or more");
        }
    }

    /**
     * The first page of issues an issue names.
     *
     * @param nodes the issues
     * @param pageInfo whether more follow
     * @param totalCount how many issues GitHub counts in the whole list, beside the ones {@code
     *     nodes} shows, so a caller can see when GitHub leaves an issue out of them
     */
    public record IssueRefs(List<IssueRef> nodes, PageInfo pageInfo, int totalCount) {
        /** Requires every part, and a count of at least the issues shown. */
        public IssueRefs {
            nodes = List.copyOf(nodes);
            Objects.requireNonNull(pageInfo, "pageInfo");
            if (totalCount < nodes.size()) {
                throw new IllegalArgumentException("Expected a count of at least the issues shown");
            }
        }
    }

    /**
     * A page of the rest of an issue's or an item's list.
     *
     * @param nodes this page's entries
     * @param pageInfo whether more follow, and from where
     * @param cost what the query cost
     */
    public record ListPage<T>(List<T> nodes, PageInfo pageInfo, GraphQlCost cost) {
        /** Requires every part. */
        public ListPage {
            nodes = List.copyOf(nodes);
            Objects.requireNonNull(pageInfo, "pageInfo");
            Objects.requireNonNull(cost, "cost");
        }
    }

    /**
     * An issue as the board shows it.
     *
     * @param id its node id
     * @param databaseId its {@code id} in REST
     * @param number its number in its repository
     * @param title its title
     * @param body its text
     * @param state {@code OPEN} or {@code CLOSED}
     * @param stateReason why it is in its state, such as {@code COMPLETED} or {@code NOT_PLANNED}
     * @param updatedAt its last change
     * @param repository its repository, {@code owner/name}
     * @param labels the names of its first labels, as many as the read asked for
     * @param parent its parent, or null when it has none
     * @param subIssues its first sub-issues, as many as the read asked for
     * @param blockedBy the first issues it is blocked by, as many as the read asked for
     * @param labelsPage whether more labels follow, and from where
     * @param issueType the name of its issue type, such as {@code Story}, or null when it has none
     * @param closedAt when it was last closed, or null while it has never been
     * @param fieldOptions its single-select issue-field values, in GitHub's order; values of other
     *     kinds are left out
     * @param labelCount how many labels GitHub counts on it, beside the ones {@code labels} shows,
     *     so a label added past the first page changes what is read
     * @param assignees its assignees' logins, all of them
     * @param author its author's login, null for a deleted account
     * @param authorAssociation its author's standing in the repository, such as {@code MEMBER} or
     *     {@code NONE}, as GitHub names it
     */
    public record BoardIssue(
            String id,
            long databaseId,
            int number,
            String title,
            @Nullable String body,
            String state,
            @Nullable String stateReason,
            Instant updatedAt,
            String repository,
            List<String> labels,
            @Nullable IssueParent parent,
            IssueRefs subIssues,
            IssueRefs blockedBy,
            PageInfo labelsPage,
            @Nullable String issueType,
            @Nullable Instant closedAt,
            List<IssueFieldOption> fieldOptions,
            int labelCount,
            List<String> assignees,
            @Nullable String author,
            String authorAssociation) {
        /** Requires every part GitHub always sends, and a count of 0 or more. */
        public BoardIssue {
            assignees = List.copyOf(assignees);
            Objects.requireNonNull(authorAssociation, "authorAssociation");
            Objects.requireNonNull(labelsPage, "labelsPage");
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(title, "title");
            Objects.requireNonNull(state, "state");
            Objects.requireNonNull(updatedAt, "updatedAt");
            Objects.requireNonNull(repository, "repository");
            labels = List.copyOf(labels);
            Objects.requireNonNull(subIssues, "subIssues");
            Objects.requireNonNull(blockedBy, "blockedBy");
            fieldOptions = List.copyOf(fieldOptions);
            if (labelCount < 0) throw new IllegalArgumentException("Expected a count of 0 or more");
        }
    }

    /**
     * One single-select issue-field value of an issue.
     *
     * @param field the field's name, such as {@code Priority}
     * @param option the chosen option's name, such as {@code High}
     */
    public record IssueFieldOption(String field, String option) {
        /** Requires both names. */
        public IssueFieldOption {
            Objects.requireNonNull(field, "field");
            Objects.requireNonNull(option, "option");
        }
    }

    /**
     * One field value of a project item; which of option, text and number is set follows the
     * field's kind.
     *
     * @param fieldId the field's id
     * @param optionId a single-select value's option id
     * @param name a single-select value's option name
     * @param text a text value
     * @param number a number value
     * @param updatedAt when the value was last set, GitHub's {@code updatedAt} on it, or null when
     *     GitHub gives none
     */
    public record ItemValue(
            String fieldId,
            @Nullable String optionId,
            @Nullable String name,
            @Nullable String text,
            @Nullable Double number,
            @Nullable Instant updatedAt) {
        /** Requires the field. */
        public ItemValue {
            Objects.requireNonNull(fieldId, "fieldId");
        }
    }

    /**
     * A project's item.
     *
     * @param id the item's id, which a field value names
     * @param archived whether GitHub archived it, so it no longer shows on the board; GitHub's item
     *     list leaves an archived item out, so every item it lists reads false
     * @param updatedAt when the item itself last changed, apart from its issue's time
     * @param issue its issue, or null for a draft or a pull request
     * @param values its first single-select, text and number field values, as many as the read
     *     asked for
     * @param valuesPage whether more values follow, and from where
     * @param valueCount how many field values GitHub counts on it, of every kind, the ones {@code
     *     values} leaves out among them, so a value added past the first page changes what is read
     */
    public record ProjectItem(
            String id,
            boolean archived,
            Instant updatedAt,
            @Nullable BoardIssue issue,
            List<ItemValue> values,
            PageInfo valuesPage,
            int valueCount) {
        /** Requires every part, and a count of 0 or more. */
        public ProjectItem {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(updatedAt, "updatedAt");
            Objects.requireNonNull(valuesPage, "valuesPage");
            values = List.copyOf(values);
            if (valueCount < 0) throw new IllegalArgumentException("Expected a count of 0 or more");
        }
    }

    /**
     * What tells whether a project's item changed. GitHub's item list leaves an archived item out,
     * filtered or not, so a walk finds an archived item only as missing, as it finds a removed one;
     * an issue's own items, as {@link #issueBoard} reads them, tell the two apart.
     *
     * @param id the item's id
     * @param archived whether GitHub archived it, false as GitHub's item list answers it
     * @param updatedAt when the item last changed
     * @param issueId its issue's node id, or null for a draft or a pull request
     * @param issueUpdatedAt when its issue last changed, or null without an issue
     * @param subIssues its issue's first sub-issues, or null without an issue or when the read did
     *     not ask for them
     * @param blockedBy the first issues its issue is blocked by, or null without an issue or when
     *     the read did not ask for them
     */
    public record ItemStamp(
            String id,
            boolean archived,
            Instant updatedAt,
            @Nullable String issueId,
            @Nullable Instant issueUpdatedAt,
            @Nullable IssueRefs subIssues,
            @Nullable IssueRefs blockedBy) {
        /**
         * Requires the item's parts, its issue's id and time both present or both absent, and its
         * sub-issues and blockers both absent or both present, and present only with an issue.
         */
        public ItemStamp {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(updatedAt, "updatedAt");
            boolean issue = issueId != null;
            boolean relations = subIssues != null;
            if ((issueUpdatedAt != null) != issue
                    || (blockedBy != null) != relations
                    || relations && !issue)
                throw new IllegalArgumentException("Expected an issue's parts together");
        }
    }

    /**
     * A page of a project's item stamps.
     *
     * @param items the stamps
     * @param pageInfo the cursor of the next page
     * @param cost what the query cost
     * @param totalCount how many items the whole project holds, or its filter selects, on every
     *     page
     */
    public record ItemStamps(
            List<ItemStamp> items, PageInfo pageInfo, GraphQlCost cost, int totalCount) {
        /** Requires every part. */
        public ItemStamps {
            items = List.copyOf(items);
            Objects.requireNonNull(pageInfo, "pageInfo");
            Objects.requireNonNull(cost, "cost");
            if (totalCount < 0) throw new IllegalArgumentException("Expected a count of 0 or more");
        }
    }

    /**
     * A project's item with its field values alone, none of its issue's content.
     *
     * @param id the item's id
     * @param archived whether GitHub archived it, false as GitHub's item list answers it
     * @param updatedAt when the item last changed
     * @param issueId its issue's node id, or null for a draft or a pull request
     * @param repository its issue's repository, {@code owner/name}, or null without an issue
     * @param values its first single-select, text and number field values, as many as the read
     *     asked for
     * @param valuesPage whether more values follow, and from where
     */
    public record ItemValues(
            String id,
            boolean archived,
            Instant updatedAt,
            @Nullable String issueId,
            @Nullable String repository,
            List<ItemValue> values,
            PageInfo valuesPage) {
        /** Requires the item's parts, and its issue's id and repository both present or absent. */
        public ItemValues {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(updatedAt, "updatedAt");
            Objects.requireNonNull(valuesPage, "valuesPage");
            values = List.copyOf(values);
            if ((issueId == null) != (repository == null))
                throw new IllegalArgumentException(
                        "Expected an issue's id and repository both present or both absent");
        }
    }

    /**
     * A page of a project's items with their field values alone.
     *
     * @param items the items
     * @param pageInfo the cursor of the next page
     * @param cost what the query cost
     * @param totalCount how many items the whole project holds, or its filter selects, on every
     *     page
     */
    public record ProjectItemValues(
            List<ItemValues> items, PageInfo pageInfo, GraphQlCost cost, int totalCount) {
        /** Requires every part. */
        public ProjectItemValues {
            items = List.copyOf(items);
            Objects.requireNonNull(pageInfo, "pageInfo");
            Objects.requireNonNull(cost, "cost");
            if (totalCount < 0) throw new IllegalArgumentException("Expected a count of 0 or more");
        }
    }

    /**
     * A page of a repository's open issue ids.
     *
     * @param ids the open issues' node ids, in GitHub's order of their creation
     * @param totalCount how many issues of the repository are open, on every page
     * @param pageInfo the cursor of the next page
     * @param cost what the query cost
     */
    public record OpenIssueIds(
            List<String> ids, int totalCount, PageInfo pageInfo, GraphQlCost cost) {
        /** Requires every part, and a count at least as large as the page. */
        public OpenIssueIds {
            ids = List.copyOf(ids);
            if (totalCount < ids.size())
                throw new IllegalArgumentException("Expected a count of at least the page's ids");
            Objects.requireNonNull(pageInfo, "pageInfo");
            Objects.requireNonNull(cost, "cost");
        }
    }

    /**
     * A page of a project's items.
     *
     * @param items the items
     * @param pageInfo the cursor of the next page
     * @param cost what the query cost
     * @param totalCount how many items the whole project holds, or its filter selects, on every
     *     page
     */
    public record ProjectItems(
            List<ProjectItem> items, PageInfo pageInfo, GraphQlCost cost, int totalCount) {
        /** Requires every part. */
        public ProjectItems {
            items = List.copyOf(items);
            Objects.requireNonNull(pageInfo, "pageInfo");
            Objects.requireNonNull(cost, "cost");
            if (totalCount < 0) throw new IllegalArgumentException("Expected a count of 0 or more");
        }
    }

    /**
     * An issue read by id, with its place in one project.
     *
     * @param issue the issue
     * @param itemId its item in the project, or null when it is not in it
     * @param values its first field values in the project, as many as the read asked for
     * @param valuesPage whether more values follow, and from where; none when it is not in it
     * @param valueCount how many field values GitHub counts on its item, of every kind, the ones
     *     {@code values} leaves out among them; 0 when it is not in the project
     * @param archived whether its item in the project is archived; false when it is not in it
     */
    public record IssueOnBoard(
            BoardIssue issue,
            @Nullable String itemId,
            List<ItemValue> values,
            PageInfo valuesPage,
            int valueCount,
            boolean archived) {
        /** Requires every part, and a count of 0 or more. */
        public IssueOnBoard {
            Objects.requireNonNull(issue, "issue");
            Objects.requireNonNull(valuesPage, "valuesPage");
            values = List.copyOf(values);
            if (valueCount < 0) throw new IllegalArgumentException("Expected a count of 0 or more");
        }
    }

    /**
     * Issues read by id, in the order asked.
     *
     * @param issues one per id asked, null where GitHub knows no issue by it
     * @param cost what the query cost
     */
    public record IssueBoard(List<@Nullable IssueOnBoard> issues, GraphQlCost cost) {
        /** Keeps the issues from changing; a null stays in its place. */
        public IssueBoard {
            issues = java.util.Collections.unmodifiableList(new java.util.ArrayList<>(issues));
            Objects.requireNonNull(cost, "cost");
        }
    }

    /**
     * A field value to set or clear on a project's item; at most one of option, text and number is
     * given, and none clears the value.
     *
     * @param itemId the item's id
     * @param fieldId the field's id
     * @param optionId the option of a single-select field
     * @param text the text of a text field
     * @param number the number of a number field
     */
    public record FieldValue(
            String itemId,
            String fieldId,
            @Nullable String optionId,
            @Nullable String text,
            @Nullable Double number) {
        /** Requires the item and field and at most one value. */
        public FieldValue {
            Objects.requireNonNull(itemId, "itemId");
            Objects.requireNonNull(fieldId, "fieldId");
            int given =
                    (optionId != null ? 1 : 0) + (text != null ? 1 : 0) + (number != null ? 1 : 0);
            if (given > 1) throw new IllegalArgumentException("A field value is of one kind");
        }

        /** Sets a single-select field to an option. */
        public static FieldValue option(String itemId, String fieldId, String optionId) {
            return new FieldValue(itemId, fieldId, Objects.requireNonNull(optionId), null, null);
        }

        /** Sets a text field. */
        public static FieldValue text(String itemId, String fieldId, String text) {
            return new FieldValue(itemId, fieldId, null, Objects.requireNonNull(text), null);
        }

        /** Sets a number field. */
        public static FieldValue number(String itemId, String fieldId, double number) {
            return new FieldValue(itemId, fieldId, null, null, number);
        }

        /** Clears a field. */
        public static FieldValue clear(String itemId, String fieldId) {
            return new FieldValue(itemId, fieldId, null, null, null);
        }

        /** Returns whether this clears the field. */
        public boolean clears() {
            return optionId == null && text == null && number == null;
        }
    }

    /**
     * One change {@link #changeItems} writes: a field value, an issue's text, assignees, labels,
     * type or state, a link, a sub-issue's or an item's place, an item added or a comment.
     */
    public sealed interface ItemChange {
        /** Sets or clears a field value of a project's item. */
        record Value(FieldValue value) implements ItemChange {
            /** Requires the value. */
            public Value {
                Objects.requireNonNull(value, "value");
            }
        }

        /**
         * Sets an issue's title, body or both.
         *
         * @param issueId the issue's node id
         * @param title its new title, sent as given and not blank, or null to leave it
         * @param body its new text, empty to clear it, or null to leave it
         */
        record Text(String issueId, @Nullable String title, @Nullable String body)
                implements ItemChange {
            /** Requires the issue and a title or a body. */
            public Text {
                Objects.requireNonNull(issueId, "issueId");
                if (title == null && body == null)
                    throw new IllegalArgumentException("Expected a title or a body");
            }
        }

        /** Makes an issue blocked by another, both by node id. */
        record AddBlocker(String issueId, String blockerId) implements ItemChange {
            /** Requires both issues. */
            public AddBlocker {
                Objects.requireNonNull(issueId, "issueId");
                Objects.requireNonNull(blockerId, "blockerId");
            }
        }

        /** Makes an issue no longer blocked by another, both by node id. */
        record RemoveBlocker(String issueId, String blockerId) implements ItemChange {
            /** Requires both issues. */
            public RemoveBlocker {
                Objects.requireNonNull(issueId, "issueId");
                Objects.requireNonNull(blockerId, "blockerId");
            }
        }

        /**
         * Makes an issue a sub-issue of another.
         *
         * @param issueId the parent's node id
         * @param subId the sub-issue's node id
         * @param replaceParent whether it moves here from another parent; GitHub otherwise refuses
         *     one that has a parent
         */
        record AddSub(String issueId, String subId, boolean replaceParent) implements ItemChange {
            /** Requires both issues. */
            public AddSub {
                Objects.requireNonNull(issueId, "issueId");
                Objects.requireNonNull(subId, "subId");
            }
        }

        /** Takes a sub-issue from its parent, {@code issueId}, both by node id. */
        record RemoveSub(String issueId, String subId) implements ItemChange {
            /** Requires both issues. */
            public RemoveSub {
                Objects.requireNonNull(issueId, "issueId");
                Objects.requireNonNull(subId, "subId");
            }
        }

        /**
         * Sets the whole set of an issue's assignees, by login; an empty list clears it.
         *
         * @param issueId the issue's node id
         * @param logins the accounts' logins, no login twice
         */
        record Assignees(String issueId, List<String> logins) implements ItemChange {
            /** Requires the issue and keeps the logins from changing. */
            public Assignees {
                Objects.requireNonNull(issueId, "issueId");
                logins = List.copyOf(logins);
            }
        }

        /**
         * Sets the whole set of an issue's labels, by the labels' node ids, since GitHub takes
         * labels by id alone; an empty list clears it.
         *
         * @param issueId the issue's node id
         * @param labelIds the labels' node ids, no label twice
         */
        record Labels(String issueId, List<String> labelIds) implements ItemChange {
            /** Requires the issue and keeps the labels from changing. */
            public Labels {
                Objects.requireNonNull(issueId, "issueId");
                labelIds = List.copyOf(labelIds);
            }
        }

        /**
         * Sets an issue's type.
         *
         * @param issueId the issue's node id
         * @param typeId the type's node id, or null to clear it
         */
        record IssueType(String issueId, @Nullable String typeId) implements ItemChange {
            /** Requires the issue. */
            public IssueType {
                Objects.requireNonNull(issueId, "issueId");
            }
        }

        /**
         * Puts a sub-issue after or before another sub-issue of the same parent.
         *
         * @param parentId the parent's node id
         * @param subId the sub-issue's node id
         * @param afterId the sub-issue it is to follow, or null when {@code beforeId} names one
         * @param beforeId the sub-issue it is to precede, or null when {@code afterId} names one
         */
        record SubOrder(
                String parentId, String subId, @Nullable String afterId, @Nullable String beforeId)
                implements ItemChange {
            /** Requires both issues and exactly one neighbour. */
            public SubOrder {
                Objects.requireNonNull(parentId, "parentId");
                Objects.requireNonNull(subId, "subId");
                if ((afterId == null) == (beforeId == null))
                    throw new IllegalArgumentException("Expected an issue to follow or precede");
            }
        }

        /**
         * Puts a project item after another in the board's order.
         *
         * @param itemId the item's node id
         * @param afterItemId the item it is to follow, or null to put it first
         */
        record Position(String itemId, @Nullable String afterItemId) implements ItemChange {
            /** Requires the item. */
            public Position {
                Objects.requireNonNull(itemId, "itemId");
            }
        }

        /** Closes an issue, by node id, with its reason. */
        record Close(String issueId, StateReason reason) implements ItemChange {
            /** Requires both. */
            public Close {
                Objects.requireNonNull(issueId, "issueId");
                Objects.requireNonNull(reason, "reason");
            }
        }

        /** Reopens an issue, by node id. */
        record Reopen(String issueId) implements ItemChange {
            /** Requires the issue. */
            public Reopen {
                Objects.requireNonNull(issueId, "issueId");
            }
        }

        /**
         * Puts an issue or pull request on the project, by its node id; its saved part is the
         * item's id, the one the project already had for it if any, as measured, so a value for the
         * item takes a later call.
         */
        record AddToBoard(String contentId) implements ItemChange {
            /** Requires the content. */
            public AddToBoard {
                Objects.requireNonNull(contentId, "contentId");
            }
        }

        /**
         * Adds a comment to an issue or pull request; its saved part is the new comment's id. A
         * comment sent again is a second comment.
         */
        record Comment(String subjectId, String body) implements ItemChange {
            /** Requires both. */
            public Comment {
                Objects.requireNonNull(subjectId, "subjectId");
                Objects.requireNonNull(body, "body");
            }
        }
    }

    /**
     * An option a single-select field is to have; GitHub requires all three parts.
     *
     * @param name its name
     * @param color its color, one of GitHub's: {@code GRAY}, {@code BLUE}, {@code GREEN}, {@code
     *     YELLOW}, {@code ORANGE}, {@code RED}, {@code PINK} or {@code PURPLE}
     * @param description its description, empty for none
     */
    public record NewOption(String name, String color, String description) {
        /** Requires every part. */
        public NewOption {
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(color, "color");
            Objects.requireNonNull(description, "description");
        }
    }

    /**
     * A single-select field's options after they were replaced.
     *
     * @param options the options with their new ids, in their order
     * @param rateLimit what the answer's headers said of the rate limit
     */
    public record FieldOptions(List<FieldOption> options, @Nullable RateLimit rateLimit) {
        /** Keeps the options from changing. */
        public FieldOptions {
            options = List.copyOf(options);
        }
    }

    /**
     * One move of an issue on a project's own {@code Status} field.
     *
     * @param createdAt when it moved
     * @param previousStatus the status before, null when it had none
     * @param status the status after, null when it was cleared
     * @param actor the login of who moved it, null when GitHub names nobody
     * @param projectId the project's node id, null when GitHub no longer shows it
     */
    public record StatusChange(
            Instant createdAt,
            @Nullable String previousStatus,
            @Nullable String status,
            @Nullable String actor,
            @Nullable String projectId) {
        /** Requires the time. */
        public StatusChange {
            Objects.requireNonNull(createdAt, "createdAt");
        }
    }

    /**
     * A page of an issue's status moves.
     *
     * @param changes the moves, oldest first
     * @param pageInfo the cursor of the next page
     * @param cost what the query cost
     */
    public record StatusChanges(List<StatusChange> changes, PageInfo pageInfo, GraphQlCost cost) {
        /** Requires every part. */
        public StatusChanges {
            changes = List.copyOf(changes);
            Objects.requireNonNull(pageInfo, "pageInfo");
            Objects.requireNonNull(cost, "cost");
        }
    }

    /**
     * An issue to create.
     *
     * @param repositoryId the repository's node id
     * @param title its title
     * @param body its text, null for none
     * @param parentIssueId the node id of the issue to make it a sub-issue of, null for none
     * @param labelIds the node ids of its labels
     */
    public record NewIssue(
            String repositoryId,
            String title,
            @Nullable String body,
            @Nullable String parentIssueId,
            List<String> labelIds) {
        /** Requires the repository and title. */
        public NewIssue {
            Objects.requireNonNull(repositoryId, "repositoryId");
            Objects.requireNonNull(title, "title");
            labelIds = List.copyOf(labelIds);
        }
    }

    /**
     * An issue GitHub created.
     *
     * @param id its node id
     * @param databaseId its {@code id} in REST
     * @param number its number in its repository
     * @param url its page
     */
    public record CreatedIssue(String id, long databaseId, int number, URI url) {
        /** Requires every part. */
        public CreatedIssue {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(url, "url");
        }
    }

    /** Why an issue is closed. */
    public enum StateReason {
        /** The work is done. */
        COMPLETED,
        /** The work will not be done. */
        NOT_PLANNED
    }

    /**
     * An issue to close.
     *
     * @param issueId the issue's node id
     * @param reason why it is closed
     */
    public record IssueClose(String issueId, StateReason reason) {
        /** Requires both. */
        public IssueClose {
            Objects.requireNonNull(issueId, "issueId");
            Objects.requireNonNull(reason, "reason");
        }
    }

    /**
     * A comment to add.
     *
     * @param subjectId the node id of the issue or pull request it is added to
     * @param body its Markdown text
     */
    public record NewComment(String subjectId, String body) {
        /** Requires both. */
        public NewComment {
            Objects.requireNonNull(subjectId, "subjectId");
            Objects.requireNonNull(body, "body");
        }
    }

    /**
     * A comment on an issue.
     *
     * @param id its node id
     * @param body its Markdown text
     * @param createdAt when it was made
     * @param author its author's login, null for a deleted account
     */
    public record IssueComment(String id, String body, Instant createdAt, @Nullable String author) {
        /** Requires all but the author. */
        public IssueComment {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(body, "body");
            Objects.requireNonNull(createdAt, "createdAt");
        }
    }
}
