package org.fuin.porelo.forge.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** Sends to a server on this machine and reads what the observer was told and what was sent. */
class HttpTest {
    private static final Route ROUTE = new Route("forge", "GET", "/repos/{owner}");
    private static final Route POST = new Route("forge", "POST", "/repos/{owner}");
    private static final String TRACE = "00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01";
    private static final Map<String, String> TRACED = Map.of("traceparent", TRACE);
    private static final Before SECOND =
            new Before(2, Duration.ZERO, Duration.ofSeconds(3), "rate limit");

    private final HttpClient client = HttpClient.newHttpClient();

    @Test
    void theObserverIsToldTheRequestInOrderAndNothingOfItsValues() throws Exception {
        Recorder told = new Recorder(TRACED);
        try (LocalServer server =
                new LocalServer(
                        LocalServer.ok(
                                "planted-answer",
                                "X-RateLimit-Remaining: 41",
                                "X-RateLimit-Limit: planted-limit",
                                "Retry-After: 7",
                                "Location: https://planted-location/"))) {
            HttpRequest.Builder request =
                    HttpRequest.newBuilder(server.address("/repos/planted-owner?q=planted-query"))
                            .header("Authorization", "Bearer planted-token")
                            .POST(BodyPublishers.ofString("planted-body"));
            Http http = new Http(client, told);

            ScopedValue.where(Http.BEFORE, SECOND)
                    .call(
                            () -> {
                                try (var sent = http.send(POST, request, BodyHandlers.ofString())) {
                                    assertThat(sent.response().body())
                                            .as("the body reaches the caller")
                                            .isEqualTo("planted-answer");
                                    sent.detail("cost", 3);
                                    sent.detail("operation", "Look");
                                }
                                return null;
                            });

            assertThat(told.calls)
                    .as("every call, in the promised order")
                    .containsExactly(
                            "begin POST /repos/{owner} 127.0.0.1 " + server.port(),
                            "before 2 rate limit",
                            "answered 200 {retry-after=[7], x-ratelimit-remaining=[41]}",
                            "sent 12",
                            "ended 14",
                            "detail cost 3",
                            "detail operation Look",
                            "close");
            assertThat(String.join("\n", told.calls))
                    .as("nothing planted in the address, the headers or a body")
                    .doesNotContain("planted");
        }
    }

    @Test
    void theAddressWithoutAPortIsToldWithItsSchemesPort() {
        Recorder told = new Recorder(Map.of());
        HttpClient failing = new FailingClient(new IOException("planted"));

        catchThrowable(
                () ->
                        new Http(failing, told)
                                .send(
                                        ROUTE,
                                        HttpRequest.newBuilder(URI.create("https://forge.test/x")),
                                        BodyHandlers.ofString()));

        assertThat(told.calls)
                .as("a request without an answer: a failure and no status")
                .containsExactly(
                        "begin GET /repos/{owner} forge.test 443",
                        "sent 0",
                        "failed IOException",
                        "close");
    }

    @Test
    void anIpv6HostIsToldAsAnAddress() {
        Recorder told = new Recorder(Map.of());
        catchThrowable(
                () ->
                        new Http(new FailingClient(new IOException()), told)
                                .send(
                                        ROUTE,
                                        HttpRequest.newBuilder(URI.create("http://[::1]:8080/")),
                                        BodyHandlers.discarding()));
        assertThat(told.calls.getFirst())
                .as("a name with brackets would match no other part's")
                .isEqualTo("begin GET /repos/{owner} ::1 8080");
    }

    @Test
    void theObserversTraceReplacesTheRequestsAndNothingElseChanges() throws Exception {
        String with = sentWith(new Recorder(TRACED), old());
        assertThat(headersOf(with))
                .as("the observer's trace once, no old state, every other header as it was")
                .containsExactlyInAnyOrderElementsOf(
                        headersOf(
                                sentWith(
                                        HttpObserver.NONE,
                                        request -> request.header("traceparent", TRACE))));
        assertThat(headersOf(sentWith(new Recorder(Map.of()), old())))
                .as("without a trace from the observer the request's own stays")
                .contains("traceparent: old", "tracestate: old=1");
        assertThat(
                        headersOf(
                                sentWith(
                                        new Recorder(
                                                Map.of("traceparent", TRACE, "tracestate", "a=1")),
                                        old())))
                .as("both of the observer's, each once")
                .contains("traceparent: " + TRACE, "tracestate: a=1")
                .doesNotContain("traceparent: old", "tracestate: old=1");
        assertThat(headersOf(sentWith(new Recorder(Map.of("tracestate", "a=1")), old())))
                .as("a state without its parent replaces nothing")
                .contains("traceparent: old", "tracestate: old=1");
    }

    @Test
    void anObserversOtherHeaderNeverReplacesTheCallers() throws Exception {
        String sent =
                sentWith(
                        new Recorder(Map.of("authorization", "observer", "traceparent", TRACE)),
                        request -> request.header("Authorization", "caller"));
        assertThat(headersOf(sent))
                .as("a token is the caller's alone")
                .contains("authorization: caller", "traceparent: " + TRACE)
                .doesNotContain("authorization: observer");
        assertThat(
                        headersOf(
                                sentWith(
                                        new Recorder(Map.of("cookie", "a", "TraceParent", TRACE)),
                                        request -> {})))
                .as("only the trace is an observer's to add")
                .contains("traceparent: " + TRACE)
                .noneMatch(line -> line.startsWith("cookie"));
    }

    @Test
    void aBodyKeepsItsFramingWhenItIsCounted() throws Exception {
        for (HttpRequest.BodyPublisher body :
                List.of(
                        BodyPublishers.noBody(),
                        BodyPublishers.ofString("abc"),
                        BodyPublishers.ofInputStream(
                                () -> new ByteArrayInputStream(new byte[] {'a', 'b'})))) {
            assertThat(headersOf(sentWith(new Recorder(Map.of()), r -> r.POST(body))))
                    .as("the length or chunk headers of a body of %d bytes", body.contentLength())
                    .containsExactlyInAnyOrderElementsOf(
                            headersOf(sentWith(HttpObserver.NONE, r -> r.POST(body))));
        }
    }

    @Test
    void aBodyOfUnknownLengthIsCountedAsItStreams() throws Exception {
        Recorder told = new Recorder(Map.of());
        sentWith(
                told,
                request ->
                        request.POST(
                                BodyPublishers.ofInputStream(
                                        () -> new ByteArrayInputStream(new byte[70_000]))));
        assertThat(told.calls).as("the bytes sent").contains("sent 70000");
    }

    @Test
    void aBodyThatBreaksOffGivesItsStatusItsBytesAndAFailure() throws Exception {
        Recorder told = new Recorder(Map.of());
        try (LocalServer server =
                new LocalServer("HTTP/1.1 200 OK\r\nContent-Length: 100\r\n\r\nhalf")) {
            assertThatThrownBy(
                            () ->
                                    new Http(client, told)
                                            .send(
                                                    ROUTE,
                                                    HttpRequest.newBuilder(server.address("/")),
                                                    BodyHandlers.ofString()))
                    .as("the caller's failure")
                    .isInstanceOf(IOException.class);
        }
        assertThat(told.calls)
                .as("the status, what came and the failure, each once")
                .endsWith("answered 200 {}", "sent 0", "ended 4", "failed IOException", "close");
    }

    @Test
    void anAnswerReadAsAStreamEndsWithItsReader() throws Exception {
        String body = "x".repeat(2_000_000);
        Recorder told = new Recorder(Map.of());
        try (LocalServer server = new LocalServer(LocalServer.ok(body))) {
            Http http = new Http(client, told);
            try (var sent =
                            http.send(
                                    ROUTE,
                                    HttpRequest.newBuilder(server.address("/")),
                                    BodyHandlers.ofInputStream());
                    InputStream in = sent.response().body()) {
                assertThat(in.read()).as("the first byte").isEqualTo('x');
                assertThat(told.calls)
                        .as("not over while most of it is unread")
                        .noneMatch(call -> call.startsWith("ended"));
                assertThat(in.readAllBytes()).as("the rest").hasSize(1_999_999);
            }
            assertThat(told.calls).as("all of it").endsWith("sent 0", "ended 2000000", "close");

            Recorder stopped = new Recorder(Map.of());
            try (var sent =
                    new Http(client, stopped)
                            .send(
                                    ROUTE,
                                    HttpRequest.newBuilder(server.address("/")),
                                    BodyHandlers.ofInputStream())) {
                sent.response().body().close();
                // Closed before the client subscribes it, the end is told by the client's thread.
                assertThat(stopped.ended.await(20, TimeUnit.SECONDS)).as("the end told").isTrue();
                assertThat(stopped.calls)
                        .as("its time ends with the reading, not with a later close")
                        .anyMatch(call -> call.startsWith("ended"))
                        .doesNotContain("close");
            }
            assertThat(stopped.calls)
                    .as("a reader that stops early ends it too, once, and is no failure")
                    .filteredOn(call -> !call.startsWith("ended"))
                    .containsExactly(
                            "begin GET /repos/{owner} 127.0.0.1 " + server.port(),
                            "answered 200 {}",
                            "sent 0",
                            "close");
        }
    }

    @Test
    void anAnswerClosedUnreadEndsWithWhatCame() throws Exception {
        Recorder told = new Recorder(Map.of());
        try (LocalServer server = new LocalServer(LocalServer.ok("x".repeat(2_000_000)))) {
            var sent =
                    new Http(client, told)
                            .send(
                                    ROUTE,
                                    HttpRequest.newBuilder(server.address("/")),
                                    BodyHandlers.ofInputStream());
            sent.close();
            sent.response().body().close();
        }
        assertThat(told.calls)
                .as("an observation left open would never be written")
                .filteredOn(call -> call.startsWith("ended") || call.equals("close"))
                .hasSize(2)
                .last()
                .isEqualTo("close");
    }

    @Test
    void anAnswerStoppedBeforeItsEndIsOverOnce() throws Exception {
        Recorder told = new Recorder(Map.of());
        try (LocalServer server = new LocalServer(LocalServer.ok("abc"))) {
            Throwable failure =
                    catchThrowable(
                            () ->
                                    new Http(client, told)
                                            .send(
                                                    ROUTE,
                                                    HttpRequest.newBuilder(server.address("/")),
                                                    info -> new Refusing())
                                            .close());
            assertThat(told.calls)
                    .as("a reader that refuses the body, the call ending with %s", failure)
                    .filteredOn(call -> call.startsWith("ended"))
                    .containsExactly("ended 0");
            assertThat(told.calls.getLast()).as("closed last").isEqualTo("close");
        }
    }

    @Test
    void aReadersOwnStopIsNoFailureThoughTheTransportSaysSo() throws Exception {
        Recorder told = new Recorder(Map.of());
        HttpClient failingOnStop =
                new FailingClient(new IOException()) {
                    @Override
                    public <T> HttpResponse<T> send(
                            HttpRequest request, HttpResponse.BodyHandler<T> handler) {
                        var reader = handler.apply(answered200());
                        reader.onSubscribe(
                                new Flow.Subscription() {
                                    @Override
                                    public void request(long n) {}

                                    @Override
                                    public void cancel() {
                                        reader.onError(new IOException("cancelled"));
                                    }
                                });
                        return null;
                    }
                };

        new Http(failingOnStop, told)
                .send(
                        ROUTE,
                        HttpRequest.newBuilder(URI.create("http://a.test/")),
                        info -> new Refusing())
                .close();

        assertThat(told.calls)
                .as("an error nobody had would be counted")
                .endsWith("answered 200 {}", "sent 0", "ended 0", "close");
    }

    @Test
    void theClientsFailureReachesTheCallerAsTheSameObject() {
        for (Throwable thrown :
                List.of(
                        new ConnectException("planted"),
                        new InterruptedException("planted"),
                        new IllegalArgumentException("planted"))) {
            Recorder told = new Recorder(Map.of());
            assertThat(
                            catchThrowable(
                                    () ->
                                            new Http(new FailingClient(thrown), told)
                                                    .send(
                                                            ROUTE,
                                                            HttpRequest.newBuilder(
                                                                    URI.create("http://a.test/")),
                                                            BodyHandlers.ofString())))
                    .as("never wrapped, since callers judge by the type")
                    .isSameAs(thrown);
            assertThat(told.calls)
                    .as("the type's name alone")
                    .endsWith("failed " + thrown.getClass().getSimpleName(), "close")
                    .noneMatch(call -> call.contains("planted"));
        }
    }

    @Test
    void anObserverThatThrowsChangesNeitherAnswerNorFailure() throws Exception {
        AtomicInteger reported = new AtomicInteger();
        List<Object> results = new ArrayList<>();
        Thread thread =
                Thread.ofPlatform()
                        .unstarted(
                                () -> {
                                    for (HttpObserver observer :
                                            List.of(new Throwing(true), new Throwing(false))) {
                                        results.add(result(observer));
                                    }
                                });
        thread.setUncaughtExceptionHandler(
                (at, failure) -> {
                    reported.incrementAndGet();
                    throw new IllegalStateException("a handler may fail too");
                });
        thread.start();
        thread.join();

        assertThat(results).as("the answers").containsExactly("abc", "abc");
        assertThat(reported.get()).as("the observer's failures are handed on").isPositive();
        IOException thrown = new IOException("the call's own");
        assertThat(
                        catchThrowable(
                                () ->
                                        new Http(new FailingClient(thrown), new Throwing(false))
                                                .send(
                                                        ROUTE,
                                                        HttpRequest.newBuilder(
                                                                URI.create("http://a.test/")),
                                                        BodyHandlers.ofString())))
                .as("the failure")
                .isSameAs(thrown);
    }

    @Test
    void aHeaderThatCannotBeSentIsLeftOut() throws Exception {
        assertThat(headersOf(sentWith(new Recorder(Map.of("traceparent", "a\r\nb: c")), old())))
                .as("a line break would add a header; the request goes as it was")
                .contains("traceparent: old")
                .noneMatch(line -> line.startsWith("b:"));
    }

    @Test
    void withNoObserverTheRequestAndItsReaderAreTheCallersOwn() throws Exception {
        AtomicReference<Object> reader = new AtomicReference<>();
        AtomicReference<HttpRequest> asked = new AtomicReference<>();
        HttpClient seeing =
                new FailingClient(new IOException()) {
                    @Override
                    public <T> HttpResponse<T> send(
                            HttpRequest request, HttpResponse.BodyHandler<T> handler)
                            throws IOException {
                        asked.set(request);
                        reader.set(handler);
                        throw new IOException();
                    }
                };
        HttpResponse.BodyHandler<String> own = BodyHandlers.ofString();
        HttpRequest.BodyPublisher body = BodyPublishers.ofString("abc");
        Http http = new Http(seeing, HttpObserver.NONE);

        catchThrowable(
                () ->
                        http.send(
                                POST,
                                HttpRequest.newBuilder(URI.create("http://a.test/")).POST(body),
                                own));

        assertThat(reader.get()).as("the reader").isSameAs(own);
        assertThat(asked.get().bodyPublisher().orElseThrow()).as("the body").isSameAs(body);
        assertThat(asked.get().headers().map()).as("no header added").isEmpty();
        Runnable work = () -> {};
        assertThat(http.carried(work)).as("the work").isSameAs(work);
    }

    @Test
    void workCarriedToAnotherThreadHasTheTraceAndWhatTheCallerKnows() throws Exception {
        ScopedValue<String> trace = ScopedValue.newInstance();
        List<String> seen = java.util.Collections.synchronizedList(new ArrayList<>());
        HttpObserver observer =
                new HttpObserver() {
                    @Override
                    public Observed begin(Route route, String host, int port) {
                        return Unobserved.INSTANCE;
                    }

                    @Override
                    public Runnable carried(Runnable work) {
                        String current = trace.get();
                        return () -> ScopedValue.where(trace, current).run(work);
                    }
                };
        Http http = new Http(client, observer);
        Runnable work =
                () ->
                        seen.add(
                                trace.orElse("none")
                                        + " "
                                        + (Http.BEFORE.isBound()
                                                ? Http.BEFORE.get().attempt()
                                                : "none"));
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            ScopedValue.where(trace, "t1")
                    .where(Http.BEFORE, SECOND)
                    .run(
                            () -> {
                                for (int i = 0; i < 8; i++) executor.execute(http.carried(work));
                            });
            ScopedValue.where(trace, "t2").run(() -> executor.execute(http.carried(work)));
        }
        assertThat(seen)
                .as("each its caller's, and none where none was bound")
                .hasSize(9)
                .containsOnly("t1 2", "t2 none")
                .containsOnlyOnce("t2 none");
    }

    @Test
    void workRunsOnceWhateverTheObserverDoesWithIt() {
        List<HttpObserver> observers =
                List.of(
                        carrying(work -> null),
                        carrying(
                                work -> {
                                    throw new IllegalStateException();
                                }),
                        carrying(work -> () -> {}),
                        carrying(
                                work ->
                                        () -> {
                                            throw new IllegalStateException();
                                        }),
                        carrying(
                                work ->
                                        () -> {
                                            work.run();
                                            work.run();
                                            throw new IllegalStateException();
                                        }));
        for (HttpObserver observer : observers) {
            AtomicInteger runs = new AtomicInteger();
            quietly(() -> new Http(client, observer).carried(runs::incrementAndGet).run());
            assertThat(runs.get()).as("a write is neither lost nor sent twice").isEqualTo(1);

            IllegalStateException own = new IllegalStateException("the work's own");
            AtomicReference<Throwable> thrown = new AtomicReference<>();
            quietly(
                    () ->
                            thrown.set(
                                    catchThrowable(
                                            () ->
                                                    new Http(client, observer)
                                                            .carried(
                                                                    () -> {
                                                                        throw own;
                                                                    })
                                                            .run())));
            assertThat(thrown.get()).as("the work's failure is its caller's").isSameAs(own);
        }
    }

    @Test
    void aRequestSentByAnotherProgramIsToldTheSameWay() {
        Recorder told = new Recorder(TRACED);
        ScopedValue.where(Http.BEFORE, SECOND)
                .run(
                        () -> {
                            try (Observed observed = Http.observe(told, ROUTE, "forge.test", -1)) {
                                assertThat(observed.headers()).as("to send").isEqualTo(TRACED);
                                observed.answered(
                                        429,
                                        HttpHeaders.of(
                                                Map.of(
                                                        "Retry-After", List.of("9"),
                                                        "Set-Cookie", List.of("planted")),
                                                (name, value) -> true));
                                observed.sent(5);
                                observed.ended(6);
                                observed.ended(7);
                                observed.answered(200, HttpHeaders.of(Map.of(), (n, v) -> true));
                            }
                        });
        assertThat(told.calls)
                .as("the same calls, cut and in order, with no port invented")
                .containsExactly(
                        "begin GET /repos/{owner} forge.test -1",
                        "before 2 rate limit",
                        "answered 429 {Retry-After=[9]}",
                        "sent 5",
                        "ended 6",
                        "close");
        try (Observed observed = Http.observe(new Throwing(false), ROUTE, "forge.test", -1)) {
            quietly(() -> assertThat(observed.headers()).as("none to send").isEmpty());
        }
    }

    private static HttpResponse.ResponseInfo answered200() {
        return new HttpResponse.ResponseInfo() {
            @Override
            public int statusCode() {
                return 200;
            }

            @Override
            public HttpHeaders headers() {
                return HttpHeaders.of(Map.of(), (name, value) -> true);
            }

            @Override
            public HttpClient.Version version() {
                return HttpClient.Version.HTTP_1_1;
            }
        };
    }

    private String result(HttpObserver observer) {
        try (LocalServer server = new LocalServer(LocalServer.ok("abc"));
                var sent =
                        new Http(client, observer)
                                .send(
                                        ROUTE,
                                        HttpRequest.newBuilder(server.address("/")),
                                        BodyHandlers.ofString())) {
            sent.detail("a", 1);
            return sent.response().body();
        } catch (IOException | InterruptedException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private String sentWith(
            HttpObserver observer, java.util.function.Consumer<HttpRequest.Builder> change)
            throws Exception {
        try (LocalServer server = new LocalServer(LocalServer.ok(""))) {
            HttpRequest.Builder request =
                    HttpRequest.newBuilder(server.address("/"))
                            .version(HttpClient.Version.HTTP_1_1)
                            .timeout(Duration.ofSeconds(20))
                            .header("Accept", "a/b");
            change.accept(request);
            new Http(client, observer).send(ROUTE, request, BodyHandlers.discarding()).close();
            return server.requests.getFirst();
        }
    }

    private static java.util.function.Consumer<HttpRequest.Builder> old() {
        return request -> request.header("TraceParent", "old").header("tracestate", "old=1");
    }

    /** The headers as sent, their names in lower case, without the test's own address. */
    private static List<String> headersOf(String request) {
        return request.substring(0, request.indexOf("\r\n\r\n"))
                .lines()
                .skip(1)
                .map(
                        line -> {
                            int colon = line.indexOf(':');
                            return line.substring(0, colon).toLowerCase(java.util.Locale.ROOT)
                                    + line.substring(colon);
                        })
                .filter(line -> !line.startsWith("host:"))
                .toList();
    }

    private static HttpObserver carrying(java.util.function.UnaryOperator<Runnable> wrap) {
        return new HttpObserver() {
            @Override
            public Observed begin(Route route, String host, int port) {
                return Unobserved.INSTANCE;
            }

            @Override
            public Runnable carried(Runnable work) {
                return wrap.apply(work);
            }
        };
    }

    /** Runs on a thread that keeps the observer's failures out of the test's output. */
    private static void quietly(Runnable work) {
        AtomicReference<Throwable> failed = new AtomicReference<>();
        Thread thread =
                Thread.ofPlatform()
                        .unstarted(
                                () -> {
                                    try {
                                        work.run();
                                    } catch (Throwable failure) {
                                        failed.set(failure);
                                    }
                                });
        thread.setUncaughtExceptionHandler((at, failure) -> {});
        thread.start();
        try {
            thread.join();
        } catch (InterruptedException ex) {
            throw new IllegalStateException(ex);
        }
        if (failed.get() instanceof Error error) throw error;
        if (failed.get() instanceof RuntimeException failure) throw failure;
    }

    /** Fails at its start, or at every call after it. */
    private record Throwing(boolean atBegin) implements HttpObserver {
        @Override
        public Observed begin(Route route, String host, int port) {
            if (atBegin) throw new IllegalStateException("begin");
            return (Observed)
                    java.lang.reflect.Proxy.newProxyInstance(
                            Observed.class.getClassLoader(),
                            new Class<?>[] {Observed.class},
                            (proxy, method, arguments) -> {
                                throw new LinkageError(method.getName());
                            });
        }
    }

    /** Reads nothing of the body, as a client does with an answer it refuses. */
    private static final class Refusing implements HttpResponse.BodySubscriber<String> {
        private final java.util.concurrent.CompletableFuture<String> body =
                new java.util.concurrent.CompletableFuture<>();

        @Override
        public java.util.concurrent.CompletionStage<String> getBody() {
            return body;
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            body.complete("");
            subscription.cancel();
        }

        @Override
        public void onNext(List<java.nio.ByteBuffer> item) {}

        @Override
        public void onError(Throwable failure) {}

        @Override
        public void onComplete() {}
    }
}
