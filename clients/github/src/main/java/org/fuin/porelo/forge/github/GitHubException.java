package org.fuin.porelo.forge.github;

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
public final class GitHubException extends RuntimeException {

    /** How GitHub's message begins when an organization's SAML single sign-on refuses a token. */
    private static final String SINGLE_SIGN_ON_REQUIRED =
            "Resource protected by organization SAML enforcement";

    private final int status;
    private final Delivery delivery;
    private final @Nullable RateLimit rateLimit;
    private final boolean rateLimited;
    private final @Nullable String acceptedPermissions;
    private final boolean resourceLimited;
    private final @Nullable Duration rateLimitDelay;
    private final GitHubWords words;
    private final @Nullable ForgeAnswer answer;
    private boolean credentialRefused;
    private boolean write;
    private boolean mayHaveApplied;
    private boolean malformed;
    private boolean connectionLost;
    private boolean deadlineExpired;
    private @Nullable FailureKind own;

    GitHubException(int status, String message) {
        this(status, message, status == 0 ? Delivery.NOT_SENT : Delivery.ANSWERED, null, false);
    }

    GitHubException(
            int status,
            String message,
            Delivery delivery,
            @Nullable RateLimit rateLimit,
            boolean rateLimited) {
        this(status, message, delivery, rateLimit, rateLimited, null, false, null);
    }

    GitHubException(
            int status,
            String message,
            Delivery delivery,
            @Nullable RateLimit rateLimit,
            boolean rateLimited,
            @Nullable String acceptedPermissions,
            boolean resourceLimited,
            @Nullable Duration rateLimitDelay) {
        this(
                status,
                message,
                delivery,
                rateLimit,
                rateLimited,
                acceptedPermissions,
                resourceLimited,
                rateLimitDelay,
                GitHubWords.NONE);
    }

    GitHubException(
            int status,
            String message,
            Delivery delivery,
            @Nullable RateLimit rateLimit,
            boolean rateLimited,
            @Nullable String acceptedPermissions,
            boolean resourceLimited,
            @Nullable Duration rateLimitDelay,
            GitHubWords words) {
        this(
                status,
                message,
                delivery,
                rateLimit,
                rateLimited,
                acceptedPermissions,
                resourceLimited,
                rateLimitDelay,
                words,
                answer(status, words.message(), rateLimit),
                null);
    }

    /** Makes a failure in the client's own words, followed by what GitHub answered, if it did. */
    GitHubException(
            int status,
            String message,
            Delivery delivery,
            @Nullable RateLimit rateLimit,
            boolean rateLimited,
            @Nullable String acceptedPermissions,
            boolean resourceLimited,
            @Nullable Duration rateLimitDelay,
            GitHubWords words,
            @Nullable ForgeAnswer answer,
            @Nullable Throwable cause) {
        this(
                answer == null ? message : message + ": " + answer.rendered(),
                status,
                delivery,
                rateLimit,
                rateLimited,
                acceptedPermissions,
                resourceLimited,
                rateLimitDelay,
                words,
                answer,
                cause);
    }

    /** Makes a failure whose message is given whole. */
    private GitHubException(
            String message,
            int status,
            Delivery delivery,
            @Nullable RateLimit rateLimit,
            boolean rateLimited,
            @Nullable String acceptedPermissions,
            boolean resourceLimited,
            @Nullable Duration rateLimitDelay,
            GitHubWords words,
            @Nullable ForgeAnswer answer,
            @Nullable Throwable cause) {
        super(message, cause);
        if (rateLimited && rateLimitDelay == null) {
            throw new IllegalArgumentException(
                    "A rate limit needs the wait to use when its answer names none");
        }
        this.status = status;
        this.delivery = delivery;
        this.rateLimit = rateLimit;
        this.rateLimited = rateLimited;
        this.acceptedPermissions = acceptedPermissions;
        this.resourceLimited = resourceLimited;
        this.rateLimitDelay = rateLimitDelay;
        this.words = words;
        this.answer = answer;
    }

    private static @Nullable ForgeAnswer answer(
            int status, @Nullable String message, @Nullable RateLimit limit) {
        if (status == 0) return null;
        Duration wait = limit == null ? null : limit.told().delay(Instant.now());
        return new ForgeAnswer(status, null, message, wait);
    }

    /** A failure a caller's test makes, whose message stays as it is given. */
    private static GitHubException given(int status, String message) {
        return new GitHubException(
                message,
                status,
                Delivery.ANSWERED,
                null,
                false,
                null,
                false,
                null,
                GitHubWords.NONE,
                new ForgeAnswer(status, null, message, null),
                null);
    }

    /** A rate limit a caller's test makes, with the {@code Retry-After} given, null for none. */
    private static GitHubException limited(String message, @Nullable Duration retryAfter) {
        return new GitHubException(
                message,
                429,
                Delivery.ANSWERED,
                retryAfter == null ? null : new RateLimit(null, null, null, retryAfter),
                true,
                null,
                false,
                GitHubClient.DEFAULT_RATE_LIMIT_DELAY,
                GitHubWords.NONE,
                new ForgeAnswer(429, null, message, retryAfter),
                null);
    }

    /** A token that is blank or holds a character outside visible ASCII, refused before sending. */
    static GitHubException malformedToken() {
        GitHubException failure = new GitHubException(0, "Invalid access token");
        failure.credentialRefused = true;
        return failure;
    }

    /** A call the client refuses by a rule of its own, before anything is sent. */
    static GitHubException notSent(String message) {
        GitHubException failure = new GitHubException(0, message);
        failure.own = FailureKind.REFUSED;
        return failure;
    }

    /** An attachment GitHub's answer does not show. */
    static GitHubException attachmentNotShown(String message) {
        GitHubException failure = new GitHubException(200, message);
        failure.own = FailureKind.ATTACHMENT_NOT_SHOWN;
        return failure;
    }

    /** An answer that sends the client where it does not go. */
    static GitHubException misdirected(int status, String message) {
        GitHubException failure = new GitHubException(status, message);
        failure.own = FailureKind.REFUSED;
        return failure;
    }

    /** Records that GitHub's answer could not be read: malformed, too large or of another shape. */
    GitHubException malformed() {
        this.malformed = true;
        return this;
    }

    /** Records whether the connection was lost or never made, rather than timed out. */
    GitHubException onLostConnection(boolean lost) {
        this.connectionLost = lost;
        return this;
    }

    /** Records whether the call's deadline ended it. */
    GitHubException onExpiredDeadline(boolean expired) {
        this.deadlineExpired = expired;
        return this;
    }

    /** Says whether a read that failed so may be sent again, and no sooner than when. */
    Retry.Again again() {
        if (connectionLost) return Retry.Again.YES;
        if (status / 100 != 5 || malformed || rateLimited || resourceLimited) return Retry.Again.NO;
        Duration told = answer == null ? null : answer.retryAfter();
        return told == null ? Retry.Again.YES : Retry.Again.after(told);
    }

    /**
     * Makes the failure a client throws when GitHub answers with that status and message, so a
     * caller's test can answer as GitHub would; its {@link #kind()} is judged from them as the
     * client judges a real answer. It carries no rate-limit headers: {@link #of} makes a rate
     * limit.
     *
     * @param status an HTTP status between 400 and 599
     * @param message GitHub's message, as its answer gives it
     * @return the failure, delivered as an answer
     */
    public static GitHubException refused(int status, String message) {
        if (status < 400 || status > 599) {
            throw new IllegalArgumentException("A refusal's status lies between 400 and 599");
        }
        return given(status, message);
    }

    /**
     * Makes the failure a client throws when GitHub answers 403 with that message and an {@code
     * X-GitHub-SSO} header naming that page, so a caller's test can answer as GitHub would; a page
     * the client would not give, as {@link #singleSignOnUrl()} says, is refused.
     *
     * @param message GitHub's message, as its answer gives it
     * @param singleSignOnUrl the page that authorizes the token
     * @return the failure, delivered as an answer
     */
    public static GitHubException refusedForSingleSignOn(String message, String singleSignOnUrl) {
        String page = GitHubWords.singleSignOnPage(singleSignOnUrl, List.of());
        if (page == null) {
            throw new IllegalArgumentException(
                    "A single sign-on page is an https organization or enterprise sso page on"
                            + " github.com");
        }
        return new GitHubException(
                message,
                403,
                Delivery.ANSWERED,
                null,
                false,
                null,
                false,
                null,
                new GitHubWords(null, message, List.of(), page),
                ForgeAnswer.of(403, null, message, null, List.of(page)),
                null);
    }

    /**
     * Makes the failure a client throws for that kind, with its status, delivery and wait, so a
     * caller's test can answer as the client would.
     *
     * @param delay the wait of a rate limit, as its {@code Retry-After} names it; null for one that
     *     names none, whose {@link #delay()} is the client's default; ignored otherwise
     */
    public static GitHubException of(FailureKind kind, String message, @Nullable Duration delay) {
        GitHubException failure =
                switch (kind) {
                    case CREDENTIAL_REFUSED -> given(401, message);
                    case NOT_FOUND -> given(404, message);
                    case RATE_LIMITED -> limited(message, delay);
                    case WRITE_OUTCOME_UNKNOWN ->
                            new GitHubException(0, message, Delivery.SENT_UNANSWERED, null, false)
                                    .onWrite(true);
                    case REFUSED -> given(422, message);
                    case MALFORMED -> given(200, message).malformed();
                    case UNAVAILABLE -> given(503, message);
                    case ATTACHMENT_NOT_SHOWN -> {
                        GitHubException shown = given(200, message);
                        shown.own = FailureKind.ATTACHMENT_NOT_SHOWN;
                        yield shown;
                    }
                };
        return failure;
    }

    /**
     * Records that a GraphQL mutation answered data beside its errors, so it may have been applied
     * in part.
     */
    GitHubException mayHaveApplied() {
        this.mayHaveApplied = true;
        return this;
    }

    /** Records whether the failed call was a write, which its kind depends on. */
    GitHubException onWrite(boolean write) {
        this.write |= write;
        return this;
    }

    /**
     * Returns what the failure means for the caller. A query or mutation GitHub refuses in an
     * answer of 2xx is judged by its errors' words and types; a write that may have been taken - no
     * answer, an unreadable 2xx or a server error - is {@link FailureKind#WRITE_OUTCOME_UNKNOWN}
     * before anything else, as is a GraphQL mutation answered with data beside its errors.
     */
    public FailureKind kind() {
        if (own != null) {
            return own;
        }
        if (credentialRefused) {
            return FailureKind.CREDENTIAL_REFUSED;
        }
        if (mayHaveApplied) {
            return FailureKind.WRITE_OUTCOME_UNKNOWN;
        }
        boolean refusedInWords =
                delivery == Delivery.ANSWERED && status / 100 == 2 && words.message() != null;
        if (refusedInWords) {
            if (rateLimited) {
                return FailureKind.RATE_LIMITED;
            }
            if (permissionMissing() || typed("FORBIDDEN")) {
                return FailureKind.CREDENTIAL_REFUSED;
            }
            return typed("NOT_FOUND") ? FailureKind.NOT_FOUND : FailureKind.REFUSED;
        }
        if (write
                && (delivery == Delivery.SENT_UNANSWERED
                        || (delivery == Delivery.ANSWERED
                                && (status / 100 == 2 || status >= 500)))) {
            return FailureKind.WRITE_OUTCOME_UNKNOWN;
        }
        if (rateLimited) {
            return FailureKind.RATE_LIMITED;
        }
        if (status == 401 || (status == 403 && permissionMissing())) {
            return FailureKind.CREDENTIAL_REFUSED;
        }
        if (status == 404) {
            return FailureKind.NOT_FOUND;
        }
        if (malformed) {
            return FailureKind.MALFORMED;
        }
        if (status == 0 || status / 100 == 2 || status >= 500) {
            return FailureKind.UNAVAILABLE;
        }
        return FailureKind.REFUSED;
    }

    /**
     * Whether GitHub says the token cannot reach the resource: it lacks a permission, or the
     * organization wants it authorized for SAML. {@code X-Accepted-GitHub-Permissions} comes on
     * every answer, so only the words tell; a locked conversation or a blocked account says
     * neither.
     */
    private boolean permissionMissing() {
        String said = words.message() != null ? words.message() : getMessage();
        return singleSignOnRequired()
                || (said != null && said.startsWith("Resource not accessible by"));
    }

    /**
     * Returns whether GitHub refused because the organization enforces SAML single sign-on and the
     * token is not authorized for it, as its {@code X-GitHub-SSO} header names a page for or its
     * message says: the token may hold the permission, which cannot be told until it is authorized.
     * Its kind stays {@link FailureKind#CREDENTIAL_REFUSED}.
     */
    public boolean singleSignOnRequired() {
        if (words.singleSignOnUrl() != null) return true;
        String said = words.message() != null ? words.message() : getMessage();
        return said != null && said.startsWith(SINGLE_SIGN_ON_REQUIRED);
    }

    /**
     * Returns the page that authorizes the token for the organization's SAML single sign-on, as
     * GitHub's {@code X-GitHub-SSO} header names it on a refusal it worded, or null; only an https
     * URL of an organization's or enterprise's {@code /sso} page on {@code github.com} is given. A
     * GraphQL answer of 2xx and an answer too long to read give none. The page carries a one-time
     * authorization request: a caller shows it to the person whose token it is and never logs it,
     * and the client puts it in no message.
     */
    public @Nullable String singleSignOnUrl() {
        return words.singleSignOnUrl();
    }

    /** Whether any GraphQL error is of that type. */
    private boolean typed(String type) {
        return words.errorTypes().contains(type);
    }

    /**
     * Returns each GraphQL error's {@code type} in GitHub's order, such as {@code FORBIDDEN} or
     * {@code NOT_FOUND}, keeping only a type that is a plain word of capitals and underscores. It
     * is GraphQL's alone: empty for a REST failure, for the client's own and for a GraphQL error
     * without a type. An error without a plain type adds no entry, so the list does not line up
     * with {@link #forgeDetails()} by place.
     */
    public List<String> forgeErrorTypes() {
        return words.errorTypes();
    }

    /**
     * Returns the answer's {@code X-GitHub-Request-Id}, which GitHub's support can trace, or null
     * when no answer came or it named none that is a plain token.
     */
    public @Nullable String requestId() {
        return words.requestId();
    }

    /**
     * Returns GitHub's own message, cleaned as {@link ForgeAnswer} says, or null when GitHub's
     * answer gave none.
     */
    public @Nullable String forgeMessage() {
        return words.message();
    }

    /**
     * Returns each error detail GitHub gave, in its order and cleaned as {@link ForgeAnswer} says:
     * a REST entry's message, else its resource, field and code; a GraphQL error's message with its
     * type and path. Empty when it gave none.
     */
    public List<String> forgeDetails() {
        return words.details();
    }

    /**
     * Returns whether GitHub ended a GraphQL query because it used too many resources while it ran;
     * the same query over a smaller page may pass.
     */
    public boolean resourceLimited() {
        return resourceLimited;
    }

    /**
     * Returns what GitHub answered, which {@link #getMessage()} ends with, or null when no answer
     * came. It never holds the single sign-on page.
     */
    public @Nullable ForgeAnswer answer() {
        return answer;
    }

    /**
     * Returns the HTTP status GitHub answered with, also for an answer whose body cannot be
     * decoded, or zero when no answer came: a request not sent, a transport failure or a bad
     * argument.
     */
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

    /** Returns whether the failed request may have reached GitHub. */
    public Delivery delivery() {
        return delivery;
    }

    /** Returns what the answer says of a rate limit, or null when it says nothing. */
    public @Nullable RateLimit rateLimit() {
        return rateLimit;
    }

    /** Returns whether this is a rate limit rather than a refusal. */
    public boolean rateLimited() {
        return rateLimited;
    }

    /**
     * Returns the permissions GitHub would have accepted for the refused request, as its {@code
     * X-Accepted-GitHub-Permissions} header names them, such as {@code issues=write}, or null when
     * the answer named none.
     */
    public @Nullable String acceptedPermissions() {
        return acceptedPermissions;
    }

    /**
     * Returns how long to wait before trying again, or null when this is no rate limit: the wait
     * GitHub named, else the client's default; {@link #namedDelay()} tells them apart.
     */
    public @Nullable Duration delay() {
        return delay(Instant.now());
    }

    /**
     * Returns the wait GitHub named for a rate limit: its {@code Retry-After}, else the time until
     * the reset when no request is left or the answer does not say how many are; zero for a time
     * already past. Null when GitHub named none, so the caller chooses its own pause, and when this
     * is no rate limit.
     */
    public @Nullable Duration namedDelay() {
        return namedDelay(Instant.now());
    }

    @Nullable Duration namedDelay(Instant now) {
        return rateLimited ? RateLimit.named(rateLimit, now) : null;
    }

    @Nullable Duration delay(Instant now) {
        return rateLimited && rateLimitDelay != null
                ? RateLimit.delay(rateLimit, now, rateLimitDelay)
                : null;
    }
}
