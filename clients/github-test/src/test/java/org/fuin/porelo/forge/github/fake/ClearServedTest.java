package org.fuin.porelo.forge.github.fake;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/** Clearing the record starts the count of charged time anew, whatever is still in flight. */
class ClearServedTest {
    // Prevents a request in flight across a clear from moving the new record's start to its own
    // end, so the next test case's first request would seem to wait for the one before.
    @Test
    void aRequestInFlightAcrossAClearLeavesTheNewRecordAlone() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Route held =
                new Route() {
                    @Override
                    public @Nullable String kind(Request request) {
                        return request.path().equals("/held") ? "GET held" : "GET quick";
                    }

                    @Override
                    public Reply answer(Request request, Board board) {
                        if (request.path().equals("/held")) {
                            entered.countDown();
                            try {
                                release.await(10, TimeUnit.SECONDS);
                            } catch (InterruptedException interrupted) {
                                Thread.currentThread().interrupt();
                            }
                        }
                        return Reply.json(200, Raw.JSON.createObjectNode());
                    }
                };
        try (var github =
                FakeGitHub.start(HandBuiltBoard.make(), CostModel.measured(), List.of(held))) {
            Raw.send(github, "GET", "quick", "");
            var inFlight =
                    HttpClient.newHttpClient()
                            .sendAsync(
                                    HttpRequest.newBuilder(github.base().resolve("held")).build(),
                                    HttpResponse.BodyHandlers.ofString());
            assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();

            github.clearServed();
            release.countDown();
            inFlight.get(10, TimeUnit.SECONDS);
            Raw.send(github, "GET", "quick", "");

            assertThat(github.served())
                    .as("the new record holds only the request sent after the clear")
                    .singleElement()
                    .satisfies(
                            served -> {
                                assertThat(served.kind()).isEqualTo("GET quick");
                                assertThat(served.start()).isEqualTo(Duration.ZERO);
                            });
        }
    }
}
