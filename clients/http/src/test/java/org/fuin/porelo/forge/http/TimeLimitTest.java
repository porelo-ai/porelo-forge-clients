package org.fuin.porelo.forge.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.io.InputStream;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandler;
import java.net.http.HttpResponse.BodyHandlers;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Sends to a server on this machine that takes its time with an answer's body. */
@Timeout(30)
class TimeLimitTest {
    private static final Route ROUTE = new Route("forge", "GET", "/repos/{owner}");
    private static final Duration LIMIT = Duration.ofSeconds(1);
    private static final Duration NEVER = Duration.ofSeconds(20);
    private static final String HEAD = "HTTP/1.1 200 OK\r\nContent-Length: 100\r\n\r\nhalf";

    /** The same answer over HTTP/2: the upgrade, then settings, headers and a first part. */
    private static final String HTTP2 =
            "HTTP/1.1 101 Switching Protocols\r\nConnection: Upgrade\r\nUpgrade: h2c\r\n\r\n"
                    + "\0\0\0\4\0\0\0\0\0"
                    + "\0\0\5\1\4\0\0\0\1\10\3"
                    + "200"
                    + "\0\0\4\0\0\0\0\0\1half";

    private final HttpClient client = HttpClient.newHttpClient();

    // Prevents a forge that stalls after its headers from holding a call for ever.
    @Test
    void aBodyThatStallsEndsByTheRequestsTimeout() throws Exception {
        for (String answer : List.of(HEAD, HTTP2)) {
            for (HttpObserver observer : List.of(HttpObserver.NONE, new Recorder(Map.of()))) {
                try (LocalServer server = new LocalServer(answer, NEVER, "x")) {
                    assertCut(server, observer);
                }
            }
        }
    }

    // Prevents a forge that keeps sending a little from holding a call past its time.
    @Test
    void aBodyThatTricklesEndsByTheRequestsTimeout() throws Exception {
        for (HttpObserver observer : List.of(HttpObserver.NONE, new Recorder(Map.of()))) {
            try (LocalServer server =
                    new LocalServer(HEAD, Duration.ofMillis(100), "x".repeat(95))) {
                assertCut(server, observer);
            }
        }
    }

    @Test
    void theObserverIsToldTheTimeoutAndWhatCame() throws Exception {
        Recorder told = new Recorder(Map.of());
        try (LocalServer server = new LocalServer(HEAD, NEVER, "x")) {
            assertCut(server, told);
        }
        assertThat(told.calls)
                .as("the status, what came and the failure, each once")
                .endsWith(
                        "answered 200 {}",
                        "sent 0",
                        "ended 4",
                        "failed HttpTimeoutException",
                        "close");
    }

    // Prevents a program that passes an answer on as it comes from having a long one cut.
    @Test
    void aBodyReadAsAStreamMayTakeLongerThanTheTimeout() throws Exception {
        for (HttpObserver observer : List.of(HttpObserver.NONE, new Recorder(Map.of()))) {
            try (LocalServer server = new LocalServer(HEAD, Duration.ofMillis(20), "x".repeat(96));
                    var sent = send(server, observer, BodyHandlers.ofInputStream());
                    InputStream in = sent.response().body()) {
                assertThat(in.readAllBytes()).as("the whole body").hasSize(100);
            }
        }
    }

    @Test
    void aBodyWithinItsTimeAndARequestWithoutATimeoutAreReadWhole() throws Exception {
        try (LocalServer server = new LocalServer(HEAD, Duration.ofMillis(2), "x".repeat(96))) {
            try (var sent = send(server, HttpObserver.NONE, BodyHandlers.ofString())) {
                assertThat(sent.response().body()).as("within its time").hasSize(100);
            }
        }
        try (LocalServer server = new LocalServer(HEAD, Duration.ofMillis(15), "x".repeat(96));
                var sent =
                        new Http(client, HttpObserver.NONE)
                                .send(
                                        ROUTE,
                                        HttpRequest.newBuilder(server.address("/")),
                                        BodyHandlers.ofString())) {
            assertThat(sent.response().body()).as("without a timeout").hasSize(100);
        }
    }

    private void assertCut(LocalServer server, HttpObserver observer) {
        long started = System.nanoTime();
        Throwable failure = catchThrowable(() -> send(server, observer, BodyHandlers.ofString()));
        assertThat(failure)
                .as("a lost answer, never one that reads as never sent")
                .isInstanceOf(HttpTimeoutException.class)
                .isNotInstanceOf(HttpConnectTimeoutException.class);
        assertThat(Duration.ofNanos(System.nanoTime() - started))
                .as("the time it took")
                .isBetween(LIMIT.minusMillis(50), LIMIT.multipliedBy(5));
    }

    private <T> Sent<T> send(LocalServer server, HttpObserver observer, BodyHandler<T> body)
            throws Exception {
        return new Http(client, observer)
                .send(ROUTE, HttpRequest.newBuilder(server.address("/")).timeout(LIMIT), body);
    }
}
