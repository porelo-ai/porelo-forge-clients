package org.fuin.porelo.forge.http;

import java.net.http.HttpResponse;

/**
 * An answered request. Its caller closes it once it has read the body and told what it knows of it.
 * Closed while the body is still being read as a stream, the observation ends with the bytes that
 * came so far; the stream itself stays the caller's to close.
 *
 * @param <T> the body's type
 */
public final class Sent<T> implements AutoCloseable {
    private final HttpResponse<T> response;
    private final Observed observed;
    private final Runnable over;

    Sent(HttpResponse<T> response, Observed observed, Runnable over) {
        this.response = response;
        this.observed = observed;
        this.over = over;
    }

    /** Returns the answer. */
    public HttpResponse<T> response() {
        return response;
    }

    /** Tells the observer what only the caller knows; never a secret, an argument or a body. */
    public void detail(String key, String value) {
        observed.detail(key, value);
    }

    /** Tells the observer a number only the caller knows. */
    public void detail(String key, long value) {
        observed.detail(key, value);
    }

    @Override
    public void close() {
        over.run();
        observed.close();
    }
}
