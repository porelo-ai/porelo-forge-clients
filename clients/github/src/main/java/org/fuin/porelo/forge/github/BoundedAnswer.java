package org.fuin.porelo.forge.github;

import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import org.jspecify.annotations.Nullable;

/**
 * Reads one request's answer: a successful one up to the caller's bound; a log to its end keeping
 * its tail; an error up to its bound. Past a bound the reading stops and {@link #exceeded} names
 * the bound the answer exceeded, since a transport may hide a stopped body behind its own failure.
 */
final class BoundedAnswer implements HttpResponse.BodyHandler<String> {
    static final int ERROR_BYTES = 64 * 1024;
    static final int LOG_TAIL_BYTES = 1024 * 1024;

    private final boolean log;
    private final Duration rateLimitDelay;
    private final int mostAnswerBytes;
    private volatile @Nullable BoundedBytes bytes;
    private volatile @Nullable GitHubException exceeded;
    private volatile int status;

    private BoundedAnswer(boolean log, Duration rateLimitDelay, int mostAnswerBytes) {
        this.log = log;
        this.rateLimitDelay = rateLimitDelay;
        this.mostAnswerBytes = mostAnswerBytes;
    }

    /** Reads an ordinary answer. */
    static BoundedAnswer json(Duration rateLimitDelay, int mostAnswerBytes) {
        return new BoundedAnswer(false, rateLimitDelay, mostAnswerBytes);
    }

    /** Reads a job log, of which a successful answer keeps its tail. */
    static BoundedAnswer log(Duration rateLimitDelay) {
        return new BoundedAnswer(true, rateLimitDelay, BoundedBytes.MOST);
    }

    /** Returns the failure of an answer past its bound, or null when it was within. */
    @Nullable GitHubException exceeded() {
        return exceeded;
    }

    /** Returns the status of the answer read, or 0 while none came. */
    int status() {
        return status;
    }

    /** Returns how many bytes of the answer's body were read. */
    long read() {
        BoundedBytes current = bytes;
        return current == null ? 0 : current.read();
    }

    /** Returns whether a log was longer than what was kept. */
    boolean cut() {
        BoundedBytes current = bytes;
        return current != null && current.cut();
    }

    @Override
    public HttpResponse.BodySubscriber<String> apply(HttpResponse.ResponseInfo info) {
        // A transport that retries may call again; only this answer's verdict counts.
        exceeded = null;
        status = info.statusCode();
        boolean success = info.statusCode() >= 200 && info.statusCode() < 300;
        int bound = success ? mostAnswerBytes : ERROR_BYTES;
        Runnable overflow =
                () ->
                        exceeded =
                                GitHubClient.refusal(
                                        info.statusCode(),
                                        "GitHub answer exceeds " + bound + " bytes",
                                        info.headers(),
                                        rateLimitDelay);
        BoundedBytes current =
                success && log
                        ? BoundedBytes.tail(LOG_TAIL_BYTES)
                        : BoundedBytes.whole(bound, overflow);
        bytes = current;
        return HttpResponse.BodySubscribers.mapping(
                current, read -> new String(read, StandardCharsets.UTF_8));
    }
}
