package org.fuin.porelo.forge.github.fake;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

/** The time a program would have waited: requests sent at once overlap, a chain adds up. */
class CriticalPathTest {
    private static final Duration LATENCY = Duration.ofMillis(1000);

    // Each request is charged 1 s and the fake waits half of it. Requests share a start only when
    // each arrives before the others' answers end, so the wait leaves a loaded machine 500 ms to
    // send them, while a chain of three stays near 1.5 s.
    private static final double WAIT_FACTOR = 0.5;

    private static CostModel cost() {
        return new CostModel(Map.of(), LATENCY, Long.MAX_VALUE / 2, WAIT_FACTOR);
    }

    private static Board board() {
        return new Board(
                "fake-org", 1, Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC));
    }

    private static HttpRequest get(URI base, int index) {
        return HttpRequest.newBuilder(base.resolve("nothing/" + index)).GET().build();
    }

    // Prevents requests sent at once from being judged as if sent one after the other: four at
    // once take one request's time, not four.
    @Test
    void requestsSentAtOnceTakeTheLongestOnesTime() throws Exception {
        try (var github = FakeGitHub.start(board(), cost());
                var http = HttpClient.newHttpClient()) {
            List<CompletableFuture<HttpResponse<Void>>> sent =
                    IntStream.range(0, 4)
                            .mapToObj(
                                    i ->
                                            http.sendAsync(
                                                    get(github.base(), i),
                                                    HttpResponse.BodyHandlers.discarding()))
                            .toList();
            CompletableFuture.allOf(sent.toArray(CompletableFuture[]::new)).join();

            assertThat(github.charged()).isEqualTo(LATENCY.multipliedBy(4));
            assertThat(github.elapsed())
                    .as("four requests side by side end with the slowest of them")
                    .isEqualTo(LATENCY);
            assertThat(github.served())
                    .allSatisfy(one -> assertThat(one.start()).isEqualTo(Duration.ZERO))
                    .allSatisfy(one -> assertThat(one.end()).isEqualTo(LATENCY));
        }
    }

    // Prevents a chain, where each request waits for the answer before it, from being judged as
    // overlapping: its time is the sum.
    @Test
    void requestsSentOneAfterTheOtherAddUp() throws Exception {
        try (var github = FakeGitHub.start(board(), cost());
                var http = HttpClient.newHttpClient()) {
            for (int i = 0; i < 3; i++)
                http.send(get(github.base(), i), HttpResponse.BodyHandlers.discarding());

            assertThat(github.elapsed()).isEqualTo(LATENCY.multipliedBy(3));
            assertThat(github.served())
                    .extracting(Served::start)
                    .containsExactly(Duration.ZERO, LATENCY, LATENCY.multipliedBy(2));
        }
    }

    // Prevents a chain that fans out from being charged as either extreme: one request, then
    // three at once, then one, takes three requests' time.
    @Test
    void aChainThatFansOutTakesItsLongestPath() throws Exception {
        try (var github = FakeGitHub.start(board(), cost());
                var http = HttpClient.newHttpClient()) {
            http.send(get(github.base(), 0), HttpResponse.BodyHandlers.discarding());
            CompletableFuture.allOf(
                            IntStream.range(1, 4)
                                    .mapToObj(
                                            i ->
                                                    http.sendAsync(
                                                            get(github.base(), i),
                                                            HttpResponse.BodyHandlers.discarding()))
                                    .toArray(CompletableFuture[]::new))
                    .join();
            http.send(get(github.base(), 4), HttpResponse.BodyHandlers.discarding());

            assertThat(github.charged()).isEqualTo(LATENCY.multipliedBy(5));
            assertThat(github.elapsed()).isEqualTo(LATENCY.multipliedBy(3));
        }
    }

    // Prevents one test case's requests from shifting the next one's times.
    @Test
    void clearingTheRecordStartsTheTimeAgain() throws Exception {
        try (var github = FakeGitHub.start(board(), cost());
                var http = HttpClient.newHttpClient()) {
            http.send(get(github.base(), 0), HttpResponse.BodyHandlers.discarding());
            github.clearServed();
            http.send(get(github.base(), 1), HttpResponse.BodyHandlers.discarding());

            assertThat(github.served().getFirst().start()).isEqualTo(Duration.ZERO);
            assertThat(github.elapsed()).isEqualTo(LATENCY);
        }
    }
}
