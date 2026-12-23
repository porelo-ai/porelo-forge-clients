package org.fuin.porelo.forge.http;

import java.net.http.HttpHeaders;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Supplier;

/**
 * Stands between a request and its observer: keeps the order {@link Observed} promises, lets in one
 * call at a time, cuts the answer's headers, and keeps what the observer throws from the request.
 */
final class Guarded implements Observed {
    private static final String TRACE_PARENT = "traceparent";
    private static final String TRACE_STATE = "tracestate";

    /** The headers an observer may set: any other, such as a token, is the caller's alone. */
    static final Set<String> TRACE = names(TRACE_PARENT, TRACE_STATE);

    private final Observed observed;
    private boolean told;
    private boolean answered;
    private boolean sent;
    private boolean ended;
    private boolean failed;
    private boolean closed;

    private Guarded(Observed observed) {
        this.observed = observed;
    }

    /** Begins an observation, which observes nothing when the observer fails to begin one. */
    static Observed begin(HttpObserver observer, Route route, String host, int port) {
        if (observer == HttpObserver.NONE) return Unobserved.INSTANCE;
        Observed begun =
                ask(() -> new Guarded(observer.begin(route, host, port)), Unobserved.INSTANCE);
        if (Http.BEFORE.isBound()) begun.before(Http.BEFORE.get());
        return begun;
    }

    @Override
    public synchronized Map<String, String> headers() {
        return closed ? Map.of() : ask(() -> trace(observed.headers()), Map.of());
    }

    @Override
    public synchronized void before(Before before) {
        if (told || over()) return;
        told = true;
        tell(() -> observed.before(before));
    }

    @Override
    public synchronized void sent(long bytes) {
        if (sent || over()) return;
        sent = true;
        tell(() -> observed.sent(bytes));
    }

    @Override
    public synchronized void answered(int status, HttpHeaders headers) {
        if (answered || over()) return;
        answered = true;
        tell(() -> observed.answered(status, RateLimit.only(headers)));
    }

    @Override
    public synchronized void ended(long bytes) {
        if (over()) return;
        ended = true;
        tell(() -> observed.ended(bytes));
    }

    @Override
    public synchronized void failed(String errorType) {
        if (failed || closed) return;
        failed = true;
        tell(() -> observed.failed(errorType));
    }

    @Override
    public synchronized void detail(String key, String value) {
        if (!closed) tell(() -> observed.detail(key, value));
    }

    @Override
    public synchronized void detail(String key, long value) {
        if (!closed) tell(() -> observed.detail(key, value));
    }

    @Override
    public synchronized void close() {
        if (closed) return;
        closed = true;
        tell(observed::close);
    }

    /** Keeps the trace alone; a state without its parent means nothing. */
    private static Map<String, String> trace(Map<String, String> given) {
        Map<String, String> trace = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        given.forEach(
                (name, value) -> {
                    if (TRACE.contains(name)) trace.put(name, value);
                });
        return trace.containsKey(TRACE_PARENT) ? Map.copyOf(trace) : Map.of();
    }

    private static Set<String> names(String... names) {
        Set<String> all = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        all.addAll(List.of(names));
        return Collections.unmodifiableSet(all);
    }

    private boolean over() {
        return ended || failed || closed;
    }

    /** Tells the observer, and reports its failure instead of throwing it. */
    static void tell(Runnable call) {
        ask(
                () -> {
                    call.run();
                    return true;
                },
                false);
    }

    /** Asks the observer, and on any failure of it reports that and answers with the other. */
    static <R> R ask(Supplier<? extends R> question, R otherwise) {
        try {
            return question.get();
        } catch (Throwable failure) {
            report(failure);
            return otherwise;
        }
    }

    /** Hands an observer's failure to the thread's handler, whose own failure is ignored. */
    private static void report(Throwable failure) {
        Thread thread = Thread.currentThread();
        try {
            thread.getUncaughtExceptionHandler().uncaughtException(thread, failure);
        } catch (Throwable ignored) {
            // As the JVM does: nobody is left to tell, and the request goes on.
        }
    }
}
