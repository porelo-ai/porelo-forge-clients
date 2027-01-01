package org.fuin.porelo.forge.forgejo;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.fuin.porelo.forge.common.ForgeAnswer;
import org.fuin.porelo.forge.http.Retry;
import org.jspecify.annotations.Nullable;

/**
 * A sanitized API, transport or payload failure, without request headers or raw response bodies.
 * The cause of a transport failure or an interrupt is a cleaned copy that names the original's
 * class.
 */
public final class ForgejoException extends RuntimeException {
    private static final int TOO_MANY_REQUESTS = 429;
    private final int status;
    private final Delivery delivery;
    private final @Nullable RateLimit rateLimit;
    private final @Nullable Duration rateLimitDelay;
    private final @Nullable String forgeMessage;
    private final List<String> forgeDetails;
    private final @Nullable ForgeAnswer answer;
    private boolean credentialRefused;
    private boolean write;
    private boolean malformed;
    private boolean connectionLost;
    private boolean deadlineExpired;

    ForgejoException(int status, String message) {
        this(status, message, status == 0 ? Delivery.NOT_SENT : Delivery.ANSWERED, null);
    }

    ForgejoException(int status, String message, Delivery delivery, @Nullable RateLimit rateLimit) {
        this(status, message, delivery, rateLimit, null);
    }

    ForgejoException(
            int status,
            String message,
            Delivery delivery,
            @Nullable RateLimit rateLimit,
            @Nullable Duration rateLimitDelay) {
        this(
                status,
                message,
                delivery,
                rateLimit,
                rateLimitDelay,
                null,
                List.of(),
                answer(status, rateLimit),
                null);
    }

    /** Makes a failure in the client's own words, followed by what Forgejo answered, if it did. */
    ForgejoException(
            int status,
            String message,
            Delivery delivery,
            @Nullable RateLimit rateLimit,
            @Nullable Duration rateLimitDelay,
            @Nullable String forgeMessage,
            List<String> forgeDetails,
            @Nullable ForgeAnswer answer,
            @Nullable Throwable cause) {
        this(
                answer == null ? message : message + ": " + answer.rendered(),
                status,
                delivery,
                rateLimit,
                rateLimitDelay,
                forgeMessage,
                forgeDetails,
                answer,
                cause);
    }

    /** Makes a failure whose message is given whole. */
    private ForgejoException(
            String message,
            int status,
            Delivery delivery,
            @Nullable RateLimit rateLimit,
            @Nullable Duration rateLimitDelay,
            @Nullable String forgeMessage,
            List<String> forgeDetails,
            @Nullable ForgeAnswer answer,
            @Nullable Throwable cause) {
        super(message, cause);
        if (status == TOO_MANY_REQUESTS && rateLimitDelay == null) {
            throw new IllegalArgumentException(
                    "A rate limit needs the wait to use when its answer names none");
        }
        this.rateLimitDelay = rateLimitDelay;
        this.status = status;
        this.delivery = delivery;
        this.rateLimit = rateLimit;
        this.forgeMessage = forgeMessage;
        this.forgeDetails = List.copyOf(forgeDetails);
        this.answer = answer;
    }

    private static @Nullable ForgeAnswer answer(int status, @Nullable RateLimit limit) {
        if (status == 0) return null;
        Duration wait = limit == null ? null : limit.told().delay(Instant.now());
        return new ForgeAnswer(status, null, null, wait);
    }

    /** A failure a caller's test makes, whose message stays as it is given. */
    private static ForgejoException given(int status, String message, @Nullable Duration wait) {
        return new ForgejoException(
                message,
                status,
                Delivery.ANSWERED,
                null,
                wait,
                null,
                List.of(),
                new ForgeAnswer(status, null, message, wait),
                null);
    }

    /** A token that is blank or holds a character outside visible ASCII, refused before sending. */
    static ForgejoException malformedToken() {
        ForgejoException failure = new ForgejoException(0, "Invalid access token");
        failure.credentialRefused = true;
        return failure;
    }

    /**
     * Records that Forgejo's answer could not be read: malformed, too large or of another shape.
     */
    ForgejoException malformed() {
        this.malformed = true;
        return this;
    }

    /** Records whether the connection was lost or never made, rather than timed out. */
    ForgejoException onLostConnection(boolean lost) {
        this.connectionLost = lost;
        return this;
    }

    /** Records whether the call's deadline ended it. */
    ForgejoException onExpiredDeadline(boolean expired) {
        this.deadlineExpired = expired;
        return this;
    }

    /** Says whether a read that failed so may be sent again, and no sooner than when. */
    Retry.Again again() {
        if (connectionLost) return Retry.Again.YES;
        if (status / 100 != 5 || malformed) return Retry.Again.NO;
        Duration told = answer == null ? null : answer.retryAfter();
        return told == null ? Retry.Again.YES : Retry.Again.after(told);
    }

    /**
     * Makes the failure a client throws when Forgejo answers with that status and message, so a
     * caller's test can answer as Forgejo would; its {@link #kind()} is judged from them as the
     * client judges a real answer. It carries no rate-limit headers: {@link #of} makes a rate
     * limit.
     *
     * @param status an HTTP status between 400 and 599
     * @param message Forgejo's message, as its answer gives it
     * @return the failure, delivered as an answer
     */
    public static ForgejoException refused(int status, String message) {
        if (status < 400 || status > 599) {
            throw new IllegalArgumentException("A refusal's status lies between 400 and 599");
        }
        return given(status, message, null);
    }

    /**
     * Makes the failure a client throws for that kind, with its status, delivery and wait, so a
     * caller's test can answer as the client would.
     *
     * @param delay the wait of a rate limit; null takes the client's default, ignored otherwise
     */
    public static ForgejoException of(FailureKind kind, String message, @Nullable Duration delay) {
        return switch (kind) {
            case CREDENTIAL_REFUSED -> given(401, message, null);
            case NOT_FOUND -> given(404, message, null);
            case RATE_LIMITED ->
                    given(
                            TOO_MANY_REQUESTS,
                            message,
                            delay != null ? delay : ForgejoClient.DEFAULT_RATE_LIMIT_DELAY);
            case WRITE_OUTCOME_UNKNOWN ->
                    new ForgejoException(0, message, Delivery.SENT_UNANSWERED, null).onWrite(true);
            case REFUSED -> given(422, message, null);
            case MALFORMED -> given(200, message, null).malformed();
            case UNAVAILABLE -> given(503, message, null);
        };
    }

    /** Records whether the failed call was a write, which its kind depends on. */
    ForgejoException onWrite(boolean write) {
        this.write |= write;
        return this;
    }

    /**
     * Returns what the failure means for the caller. A write that may have been taken - no answer,
     * or any answer but a refusal of 4xx - is {@link FailureKind#WRITE_OUTCOME_UNKNOWN}.
     */
    public FailureKind kind() {
        if (credentialRefused || status == 401 || (status == 403 && scopeMissing())) {
            return FailureKind.CREDENTIAL_REFUSED;
        }
        if (status == 404) {
            return FailureKind.NOT_FOUND;
        }
        if (rateLimited()) {
            return FailureKind.RATE_LIMITED;
        }
        if (write
                && delivery != Delivery.NOT_SENT
                && (delivery == Delivery.SENT_UNANSWERED || status / 100 != 4)) {
            return FailureKind.WRITE_OUTCOME_UNKNOWN;
        }
        if (malformed) {
            return FailureKind.MALFORMED;
        }
        if (status / 100 == 4) {
            return FailureKind.REFUSED;
        }
        return FailureKind.UNAVAILABLE;
    }

    /** Whether a 403 refuses the token itself, as Forgejo words a missing scope. */
    private boolean scopeMissing() {
        String said = forgeMessage != null ? forgeMessage : getMessage();
        return said != null
                && said.startsWith("token does not have at least one of required scope");
    }

    /**
     * Returns the id Forgejo gave the request, which is always null: Forgejo sends no request id
     * header on its answers.
     */
    public @Nullable String requestId() {
        return null;
    }

    /**
     * Returns Forgejo's own message, cleaned as {@link ForgeAnswer} says, or null when Forgejo's
     * answer gave none.
     */
    public @Nullable String forgeMessage() {
        return forgeMessage;
    }

    /**
     * Returns each entry of Forgejo's {@code errors} list in its order, cleaned as {@link
     * ForgeAnswer} says, or an empty list when it gave none.
     */
    public List<String> forgeDetails() {
        return forgeDetails;
    }

    /**
     * Returns what Forgejo answered, which {@link #getMessage()} ends with, or null when no answer
     * came.
     */
    public @Nullable ForgeAnswer answer() {
        return answer;
    }

    /** Returns the HTTP status, or zero for a transport, validation, payload or webhook failure. */
    public int status() {
        return status;
    }

    /**
     * Returns whether the deadline given to {@code within} ended the call: a request was not sent
     * since it had passed, or its timeout was cut to it and ran out. It is false for any other
     * failure, a request's own timeout and a lost connection among them. The kind stays {@link
     * FailureKind#UNAVAILABLE}, or {@link FailureKind#WRITE_OUTCOME_UNKNOWN} for a write that was
     * sent.
     */
    public boolean deadlineExpired() {
        return deadlineExpired;
    }

    /** Returns whether the failed request may have reached Forgejo. */
    public Delivery delivery() {
        return delivery;
    }

    /** Returns what the answer says of a rate limit, or null when it says nothing. */
    public @Nullable RateLimit rateLimit() {
        return rateLimit;
    }

    /** Returns whether this is a rate limit rather than a refusal: only a 429 is one on Forgejo. */
    public boolean rateLimited() {
        return status == TOO_MANY_REQUESTS;
    }

    /** Returns how long to wait before trying again, or null when this is no rate limit. */
    public @Nullable Duration delay() {
        return delay(Instant.now());
    }

    @Nullable Duration delay(Instant now) {
        return rateLimited() && rateLimitDelay != null
                ? RateLimit.delay(rateLimit, now, rateLimitDelay)
                : null;
    }
}
