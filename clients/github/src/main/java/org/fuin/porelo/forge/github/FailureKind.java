package org.fuin.porelo.forge.github;

/**
 * What a failed call means for its caller, judged by the client from GitHub's answer, so a caller
 * never reads statuses, headers or GitHub's words itself.
 */
public enum FailureKind {
    /** The token was refused, lacks a permission or scope, or is not a token at all. */
    CREDENTIAL_REFUSED,
    /** What was asked for does not exist, or the token may not see it. */
    NOT_FOUND,
    /** GitHub limits the rate; {@code delay()} says how long to wait. */
    RATE_LIMITED,
    /**
     * A write was sent and its answer lost or unreadable: it may have been taken, so it is never
     * repeated.
     */
    WRITE_OUTCOME_UNKNOWN,
    /** GitHub refused the request for another reason, which its message gives. */
    REFUSED,
    /**
     * GitHub answered something the client could not read: malformed, too large or of another
     * shape.
     */
    MALFORMED,
    /** GitHub could not be reached or failed itself. */
    UNAVAILABLE,
    /**
     * GitHub does not show the attachment in the issue it was asked of: the text does not hold it
     * as a picture or a player, or was written so lately that GitHub's read lags behind.
     */
    ATTACHMENT_NOT_SHOWN
}
