package org.fuin.porelo.forge.github.fake;

/** A failure the fake answers in place of a request's own answer, as GitHub or the line would. */
public enum Fault {
    /** A primary rate limit: 403 with no request left and the reset ahead. */
    RATE_LIMIT,
    /** A secondary rate limit: 403 with a {@code Retry-After}. */
    SECONDARY_RATE_LIMIT,
    /**
     * A secondary rate limit of writes alone, naming no wait: a REST write is refused with 403, a
     * GraphQL mutation with 200 and {@code RATE_LIMITED}, neither with a {@code Retry-After}. A
     * read is answered as ever and does not use the fault up.
     */
    SECONDARY_WRITE_LIMIT,
    /** A GraphQL answer of 200 whose only error is GitHub's {@code RATE_LIMITED}. */
    GRAPHQL_RATE_LIMIT,
    /** GitHub's 502 after its cut at about 10 s; a write has then applied part of itself. */
    BAD_GATEWAY,
    /** The connection closes before any answer, as a broken line does. */
    CUT,
    /** GitHub's GraphQL answer of 200 ending a query for the resources it used. */
    RESOURCE_LIMITS
}
