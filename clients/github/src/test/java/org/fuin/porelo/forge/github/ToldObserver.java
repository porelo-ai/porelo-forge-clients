package org.fuin.porelo.forge.github;

import java.net.http.HttpHeaders;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.forge.http.Before;
import org.fuin.porelo.forge.http.HttpObserver;
import org.fuin.porelo.forge.http.Observed;
import org.fuin.porelo.forge.http.Route;

/**
 * Writes down all it is told, one line a request, and hands each request the trace bound to {@link
 * #TRACE}, which passes to another thread only when it is carried there.
 */
final class ToldObserver implements HttpObserver {
    static final ScopedValue<String> TRACE = ScopedValue.newInstance();

    final List<String> requests = Collections.synchronizedList(new ArrayList<>());
    final List<String> keys = Collections.synchronizedList(new ArrayList<>());

    @Override
    public Runnable carried(Runnable work) {
        if (!TRACE.isBound()) return work;
        String current = TRACE.get();
        return () -> ScopedValue.where(TRACE, current).run(work);
    }

    @Override
    public Observed begin(Route route, String host, int port) {
        StringBuilder line =
                new StringBuilder(
                        route.method() + " " + route.template() + " " + host + ":" + port);
        return new Observed() {
            @Override
            public Map<String, String> headers() {
                return TRACE.isBound() ? Map.of("traceparent", TRACE.get()) : Map.of();
            }

            @Override
            public void before(Before before) {
                line.append(" try=").append(before.attempt());
            }

            @Override
            public void sent(long bytes) {}

            @Override
            public void answered(int status, HttpHeaders headers) {
                line.append(' ').append(status);
                if (!headers.map().isEmpty()) line.append(' ').append(headers.map());
            }

            @Override
            public void ended(long bytes) {
                line.append(" bytes=").append(bytes);
            }

            @Override
            public void failed(String errorType) {
                line.append(" failed=").append(errorType);
            }

            @Override
            public void detail(String key, String value) {
                keys.add(key);
                line.append(' ').append(key).append('=').append(value);
            }

            @Override
            public void detail(String key, long value) {
                detail(key, String.valueOf(value));
            }

            @Override
            public void close() {
                requests.add(line.toString());
            }
        };
    }
}
