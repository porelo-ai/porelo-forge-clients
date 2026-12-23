package org.fuin.porelo.forge.http;

import java.net.http.HttpHeaders;
import java.util.Map;

/**
 * One request as its observer follows it. The calls come one at a time, from any thread, in this
 * order, each at most once but {@link #headers} and {@link #detail}:
 *
 * <ol>
 *   <li>{@link #before}, when the caller bound one, then {@link #headers};
 *   <li>{@link #answered}, when an answer came;
 *   <li>{@link #sent};
 *   <li>{@link #ended}, when an answer came, also for a body that broke off;
 *   <li>{@link #failed}, when the request failed, after {@code ended} if an answer came;
 *   <li>{@link #close}, always and last.
 * </ol>
 *
 * The request's time ends at the first of {@code ended} and {@code failed}, not at {@code close}: a
 * detail read from the body still follows. An observation made by {@link Http#observe} gets the
 * calls its caller makes, where {@code sent} may come before {@code answered}; one after the
 * request is over is left out.
 */
public interface Observed extends AutoCloseable {
    /**
     * Returns the headers to send, the trace context: {@code traceparent} and, if there is one,
     * {@code tracestate}. Empty for none; any other header is left out.
     */
    Map<String, String> headers();

    /** Tells what the caller knew of the request before it was sent. */
    void before(Before before);

    /** Tells how many bytes of the request's body were read to be sent, 0 for no body. */
    void sent(long bytes);

    /**
     * Tells of the answer's status and headers.
     *
     * @param headers only {@code x-ratelimit-limit}, {@code x-ratelimit-remaining}, {@code
     *     x-ratelimit-reset} and {@code retry-after}, each only when it is a number or a date; see
     *     {@link RateLimit#read}
     */
    void answered(int status, HttpHeaders headers);

    /** Tells that the answer's body is over, whole or not, and how many bytes of it came. */
    void ended(long bytes);

    /**
     * Tells that the request failed.
     *
     * @param errorType the simple name of the failure's type, never its message
     */
    void failed(String errorType);

    /** Adds what only the caller knows, such as the name of an operation. */
    void detail(String key, String value);

    /** Adds a number only the caller knows, such as what a query cost. */
    void detail(String key, long value);

    @Override
    void close();
}
