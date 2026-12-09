package org.fuin.porelo.forge.github.fake;

import org.jspecify.annotations.Nullable;

/**
 * Answers the requests of one kind from the board. A route is asked only while the board's lock is
 * held, so it reads and changes the board freely.
 */
public interface Route {
    /**
     * Names the request's kind when this route answers it, such as {@code GraphQL ProjectItems} or
     * {@code GET /repos/{owner}/{repo}/issues}; null when it does not. The kind keys the cost model
     * and the request record.
     */
    @Nullable String kind(Request request);

    /** Answers a request whose kind this route named. */
    Reply answer(Request request, Board board);
}
