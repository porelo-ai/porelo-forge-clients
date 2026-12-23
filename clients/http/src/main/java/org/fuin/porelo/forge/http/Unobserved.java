package org.fuin.porelo.forge.http;

import java.net.http.HttpHeaders;
import java.util.Map;

/** Is told of a request nobody observes. */
final class Unobserved implements Observed {
    static final Unobserved INSTANCE = new Unobserved();

    private Unobserved() {}

    @Override
    public Map<String, String> headers() {
        return Map.of();
    }

    @Override
    public void before(Before before) {}

    @Override
    public void sent(long bytes) {}

    @Override
    public void answered(int status, HttpHeaders headers) {}

    @Override
    public void ended(long bytes) {}

    @Override
    public void failed(String errorType) {}

    @Override
    public void detail(String key, String value) {}

    @Override
    public void detail(String key, long value) {}

    @Override
    public void close() {}
}
