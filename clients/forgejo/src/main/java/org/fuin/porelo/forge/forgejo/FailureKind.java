package org.fuin.porelo.forge.forgejo;

/**
 * What a failed call means for its caller, judged by the client from Forgejo's answer, so a caller
 * never reads statuses, headers or Forgejo's words itself.
 */
public enum FailureKind {
    /** The token was refused, lacks a permission or scope, or is not a token at all. */
    CREDENTIAL_REFUSED,
    /** What was asked for does not exist, or the token may not see it. */
    NOT_FOUND,
    /** Forgejo limits the rate; {@code delay()} says how long to wait. */
    RATE_LIMITED,
    /**
     * A write was sent and its answer lost or unreadable: it may have been taken, so it is never
     * repeated.
     */
    WRITE_OUTCOME_UNKNOWN,
    /** Forgejo refused the request for another reason, which its message gives. */
    REFUSED,
    /**
     * Forgejo answered something the client could not read: malformed, too large or of another
     * shape.
     */
    MALFORMED,
    /** Forgejo could not be reached or failed itself. */
    UNAVAILABLE
}
