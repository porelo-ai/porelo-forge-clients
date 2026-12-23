package org.fuin.porelo.forge.github;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.fuin.porelo.forge.github.model.Key;
import org.fuin.porelo.forge.github.replay.ReplayHttpClient;
import org.fuin.porelo.forge.http.Http;
import org.fuin.porelo.forge.http.HttpObserver;
import org.junit.jupiter.api.Test;

/** What one client shared between threads answers each of them. */
class GitHubSharedClientTest {
    private static final URI BASE = URI.create("https://example.org/");
    private static final int CALLS = 64;

    // Prevents a client shared between an adapter's threads from mixing their answers.
    @Test
    void oneClientServesSeveralThreadsAsItServesOne() throws Exception {
        var http =
                new ReplayHttpClient()
                        .otherwise(
                                request -> {
                                    String query = request.uri().getRawQuery();
                                    String page =
                                            query.substring(
                                                    query.indexOf("page=") + 5, query.indexOf('&'));
                                    return new ReplayHttpClient.Answer(
                                            200,
                                            Map.of("content-type", List.of("application/json")),
                                            "[{\"id\":"
                                                    + page
                                                    + ",\"key\":\"ssh-ed25519 AAAA"
                                                    + page
                                                    + "\",\"url\":\"https://example.org/user/keys/"
                                                    + page
                                                    + "\",\"title\":\"key "
                                                    + page
                                                    + "\",\"created_at\":\"2026-10-31T13:38:28Z\","
                                                    + "\"verified\":true,\"read_only\":false}]");
                                });
        var client = new GitHubClient(BASE, new Http(http, HttpObserver.NONE));
        List<Key> oneAfterAnother = new ArrayList<>();
        for (int page = 1; page <= CALLS; page++) oneAfterAnother.add(keyOf(client, page));

        var start = new CountDownLatch(1);
        List<Future<Key>> calls = new ArrayList<>();
        try (var threads = Executors.newFixedThreadPool(16)) {
            for (int page = 1; page <= CALLS; page++) {
                int asked = page;
                Callable<Key> call =
                        () -> {
                            start.await();
                            return keyOf(client, asked);
                        };
                calls.add(threads.submit(call));
            }
            start.countDown();
            List<Key> atOnce = new ArrayList<>();
            for (var call : calls) atOnce.add(call.get(30, TimeUnit.SECONDS));

            assertThat(atOnce)
                    .as("each thread gets its own call's whole answer")
                    .isEqualTo(oneAfterAnother);
        }
    }

    private static Key keyOf(GitHubClient client, int page) {
        return client.ownKeys("synthetic-access-token", page, 1).items().getFirst();
    }
}
