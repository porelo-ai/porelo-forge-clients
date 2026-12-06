package org.fuin.porelo.forge.github;

import java.time.Instant;
import org.jspecify.annotations.Nullable;

/**
 * The GitHub GraphQL calls a caller makes for review threads and merges, as {@link GitHubGraphQl}
 * makes them. A caller depends on this interface and mocks it in its tests, so it never sees
 * GitHub's wire format; every call fails with a {@link GitHubException}.
 */
public interface GitHubThreads {

    /** Returns the same calls, each ending by the deadline, so one budget covers several calls. */
    GitHubThreads within(Instant deadline);

    /**
     * Returns a copy with this bound on successful JSON answers, keeping every other setting,
     * including the deadline.
     *
     * @param mostAnswerBytes the most bytes a successful JSON answer may have
     * @throws IllegalArgumentException if the bound is not positive or exceeds {@link
     *     GitHubClient#DEFAULT_MOST_ANSWER_BYTES}
     */
    GitHubThreads withMostAnswerBytes(int mostAnswerBytes);

    /**
     * Reads a page of a pull request's review threads; a null cursor requests the first page. The
     * answer's page info, and each thread's comments' page info, say whether more follow.
     */
    GitHubGraphQl.ThreadsResponse reviewThreads(
            String token, String owner, String repo, int number, @Nullable String after);

    /** Reads another page of comments for a thread. */
    GitHubGraphQl.CommentsResponse threadComments(String token, String id, @Nullable String after);

    /** Resolves a thread identified by its GraphQL node ID. */
    GitHubGraphQl.ResolveResponse resolveReviewThread(String token, String id);

    /** Reopens a thread identified by its GraphQL node ID. */
    GitHubGraphQl.UnresolveResponse unresolveReviewThread(String token, String id);

    /**
     * Reads the commit a pull request's merge made on its base branch; null while it is not merged.
     */
    @Nullable String mergeCommit(String token, String owner, String repo, int number);
}
