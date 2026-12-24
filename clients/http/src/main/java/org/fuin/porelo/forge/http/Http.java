package org.fuin.porelo.forge.http;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Map;
import java.util.Objects;

/**
 * Sends requests through the JDK's client and tells an observer of each. The observer gets the
 * route, the host and port, the status, the counts and the rate limit; never an address, a query,
 * an argument, a body or any other header.
 *
 * <p>An instance is immutable: one may serve several threads at once, as long as the {@code
 * HttpClient} it was given can, which the JDK's can.
 */
public final class Http {
    /**
     * What the caller knows of its next call; every request sent while it is bound gets it. It does
     * not pass to another thread by itself, but does with {@link #carried}.
     */
    public static final ScopedValue<Before> BEFORE = ScopedValue.newInstance();

    private final HttpClient client;
    private final HttpObserver observer;

    /** Creates a sender; {@link HttpObserver#NONE} leaves every request as it is. */
    public Http(HttpClient client, HttpObserver observer) {
        this.client = Objects.requireNonNull(client, "client");
        this.observer = Objects.requireNonNull(observer, "observer");
    }

    /** Returns whether the client given follows redirects, which a caller may have to refuse. */
    public HttpClient.Redirect followRedirects() {
        return client.followRedirects();
    }

    /**
     * Sends a request and waits for its answer. The trace the observer gives replaces one the
     * request already has; without one the request's own headers stay as they are. The caller's
     * builder is not changed.
     *
     * <p>The request's timeout holds for the answer's body too, unless the reader hands the body
     * out as a stream: past it the request ends with an {@link java.net.http.HttpTimeoutException}.
     * A request without a timeout may take any time. The limit is the forge's: a reader that itself
     * waits while it is given bytes holds the request on.
     *
     * @param route what the request asks for, as the observer is told it
     * @param request the request with its full address
     * @param body reads the answer's body
     * @return the answer, to be closed once its body is read
     * @throws IOException as the client throws it, the same object
     * @throws InterruptedException as the client throws it, the same object
     */
    public <T> Sent<T> send(
            Route route, HttpRequest.Builder request, HttpResponse.BodyHandler<T> body)
            throws IOException, InterruptedException {
        Objects.requireNonNull(route, "route");
        HttpRequest asked = request.build();
        if (observer == HttpObserver.NONE) {
            return new Sent<>(
                    client.send(asked, limited(asked, body)), Unobserved.INSTANCE, () -> {});
        }
        Observed observed = observe(observer, route, host(asked.uri()), port(asked.uri()));
        Exchanged exchanged = new Exchanged(observed);
        try {
            HttpResponse<T> response =
                    client.send(
                            traced(counted(asked, exchanged), observed.headers()),
                            limited(asked, exchanged.counting(body)));
            return new Sent<>(response, observed, exchanged::over);
        } catch (Throwable failure) {
            exchanged.failed(failure);
            observed.close();
            throw failure;
        }
    }

    /**
     * Observes a request the caller sends by itself, such as with another program. The caller sends
     * {@link Observed#headers}, tells what happens in the order {@link Observed} names and closes
     * it. What is bound to {@link #BEFORE} is already told, the answer's headers are cut as for
     * {@link #send}, and what the observer throws never reaches the caller.
     *
     * @param port the port, or -1 when there is none
     */
    public static Observed observe(HttpObserver observer, Route route, String host, int port) {
        Objects.requireNonNull(route, "route");
        Objects.requireNonNull(host, "host");
        return Guarded.begin(observer, route, host, port);
    }

    /**
     * Returns the work to be run once on another thread, with this thread's trace and what is bound
     * to {@link #BEFORE} here.
     */
    public Runnable carried(Runnable work) {
        Objects.requireNonNull(work, "work");
        if (observer == HttpObserver.NONE) return work;
        Once once = new Once(work);
        Runnable traced =
                Guarded.<Runnable>ask(
                        () -> Objects.requireNonNull(observer.carried(once), "carried"), once);
        Runnable whole =
                () -> {
                    Guarded.tell(traced);
                    once.finish();
                };
        if (!BEFORE.isBound()) return whole;
        Before before = BEFORE.get();
        return () -> ScopedValue.where(BEFORE, before).run(whole);
    }

    /** Starts the request's timeout, if it has one, for the answer's body too. */
    private static <T> HttpResponse.BodyHandler<T> limited(
            HttpRequest request, HttpResponse.BodyHandler<T> body) {
        return request.timeout()
                .<HttpResponse.BodyHandler<T>>map(limit -> new TimeLimit(limit).holding(body))
                .orElse(body);
    }

    private static HttpRequest counted(HttpRequest request, Exchanged exchanged) {
        HttpRequest.BodyPublisher body = request.bodyPublisher().orElse(null);
        if (body == null || body.contentLength() == 0) return request;
        return HttpRequest.newBuilder(request, (name, value) -> true)
                .method(request.method(), exchanged.counting(body))
                .build();
    }

    /** Replaces the request's trace by the observer's, or leaves it when that cannot be sent. */
    private static HttpRequest traced(HttpRequest request, Map<String, String> trace) {
        if (trace.isEmpty()) return request;
        return Guarded.ask(
                () -> {
                    HttpRequest.Builder copy =
                            HttpRequest.newBuilder(
                                    request, (name, value) -> !Guarded.TRACE.contains(name));
                    trace.forEach(copy::setHeader);
                    return copy.build();
                },
                request);
    }

    /** The host as an address: an IPv6 one stands in brackets only inside a URI. */
    private static String host(URI address) {
        String host = address.getHost();
        return host.startsWith("[") ? host.substring(1, host.length() - 1) : host;
    }

    private static int port(URI address) {
        if (address.getPort() != -1) return address.getPort();
        return "https".equalsIgnoreCase(address.getScheme()) ? 443 : 80;
    }
}
