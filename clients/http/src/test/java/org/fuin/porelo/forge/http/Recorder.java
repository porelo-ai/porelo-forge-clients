package org.fuin.porelo.forge.http;

import java.net.http.HttpHeaders;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;

/** Writes down everything an observer is told, one line a call. */
final class Recorder implements HttpObserver {
    final List<String> calls = Collections.synchronizedList(new ArrayList<>());

    /** Open once the first request's end is told, which another thread may do. */
    final CountDownLatch ended = new CountDownLatch(1);

    private final Map<String, String> headers;

    Recorder(Map<String, String> headers) {
        this.headers = headers;
    }

    @Override
    public Observed begin(Route route, String host, int port) {
        calls.add("begin " + route.method() + " " + route.template() + " " + host + " " + port);
        return new Observed() {
            @Override
            public Map<String, String> headers() {
                return headers;
            }

            @Override
            public void before(Before before) {
                calls.add("before " + before.attempt() + " " + before.reason());
            }

            @Override
            public void sent(long bytes) {
                calls.add("sent " + bytes);
            }

            @Override
            public void answered(int status, HttpHeaders headers) {
                calls.add("answered " + status + " " + headers.map());
            }

            @Override
            public void ended(long bytes) {
                calls.add("ended " + bytes);
                ended.countDown();
            }

            @Override
            public void failed(String errorType) {
                calls.add("failed " + errorType);
            }

            @Override
            public void detail(String key, String value) {
                calls.add("detail " + key + " " + value);
            }

            @Override
            public void detail(String key, long value) {
                calls.add("detail " + key + " " + value);
            }

            @Override
            public void close() {
                calls.add("close");
            }
        };
    }
}
