package org.fuin.porelo.forge.github;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.forge.github.replay.ReplayHttpClient;
import org.fuin.porelo.forge.http.Http;
import org.fuin.porelo.forge.http.HttpObserver;
import org.fuin.porelo.forge.http.Retry;
import org.junit.jupiter.api.Test;

/** What a client's listener is told of each answer it reads. */
class GitHubListenerTest {
    private static final URI BASE = GitHubRecordingTest.BASE;
    private static final String TOKEN = GitHubRecordingTest.TOKEN;

    private final List<Exchange> told = new ArrayList<>();

    private static int bytes(String body) {
        return body.getBytes(StandardCharsets.UTF_8).length;
    }

    // Prevents a caller's per-call count from missing an answer or miscounting its bytes: a read,
    // a 304 and a refusal are each told with their method, path, status and body bytes.
    @Test
    void everyAnswerIsToldWithItsBytes() {
        String keys =
                "[{\"id\":1,\"key\":\"€\",\"url\":\"https://example.org/key/1\",\"title\":\"k\","
                        + "\"created_at\":\"2026-01-01T00:00:00Z\",\"verified\":true,"
                        + "\"read_only\":false}]";
        String refused = "{\"message\":\"Not Found\"}";
        var http =
                new ReplayHttpClient()
                        .answer(200, Map.of(), keys)
                        .answer(304, Map.of("etag", List.of("W/\"t\"")), "")
                        .answer(404, Map.of(), refused);
        var client =
                new GitHubClient(BASE, new Http(http, HttpObserver.NONE))
                        .withRetry(Retry.NONE)
                        .withListener(told::add);

        client.ownKeys(TOKEN, 1, 1);
        client.issuesIfChanged(TOKEN, "o", "r", null, null, null, 1, 10, "W/\"t\"");
        assertThatExceptionOfType(GitHubException.class)
                .isThrownBy(() -> client.ownKeys(TOKEN, 1, 1));

        assertThat(told)
                .extracting(Exchange::method, Exchange::path, Exchange::status, Exchange::bytes)
                .as("a read, a 304 and a refusal, each with the bytes of its body")
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple(
                                "GET", "/user/keys", 200, (long) bytes(keys)),
                        org.assertj.core.groups.Tuple.tuple("GET", "/repos/o/r/issues", 304, 0L),
                        org.assertj.core.groups.Tuple.tuple(
                                "GET", "/user/keys", 404, (long) bytes(refused)));
        assertThat(bytes(keys)).as("bytes, not characters").isGreaterThan(keys.length());
        assertThat(told)
                .extracting(Exchange::time)
                .as("each answer's time")
                .allSatisfy(time -> assertThat(time).isGreaterThanOrEqualTo(Duration.ZERO));
    }

    // Prevents GraphQL reads, which go through the same client, from being left uncounted.
    @Test
    void aGraphQlAnswerIsTold() {
        String body = "{\"data\":{\"viewer\":{\"login\":\"someone\"}}}";
        var http = new ReplayHttpClient().answer(200, Map.of(), body);
        var graphQl =
                new GitHubGraphQl(BASE, new Http(http, HttpObserver.NONE))
                        .withRetry(Retry.NONE)
                        .withListener(told::add);

        graphQl.reviewThreads(TOKEN, "o", "r", 1, null);

        assertThat(told)
                .extracting(Exchange::method, Exchange::path, Exchange::status, Exchange::bytes)
                .as("the GraphQL answer")
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple(
                                "POST", "/graphql", 200, (long) bytes(body)));
    }

    // Prevents a GraphQL answer that carries errors, which fails the call after it was read, from
    // being left uncounted.
    @Test
    void aGraphQlAnswerWithErrorsIsTold() {
        String body = "{\"errors\":[{\"message\":\"refused\"}]}";
        var http = new ReplayHttpClient().answer(200, Map.of(), body);
        var graphQl =
                new GitHubGraphQl(BASE, new Http(http, HttpObserver.NONE))
                        .withRetry(Retry.NONE)
                        .withListener(told::add);

        assertThatExceptionOfType(GitHubException.class)
                .isThrownBy(() -> graphQl.reviewThreads(TOKEN, "o", "r", 1, null));

        assertThat(told)
                .extracting(Exchange::method, Exchange::path, Exchange::status, Exchange::bytes)
                .as("the GraphQL answer with its errors")
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple(
                                "POST", "/graphql", 200, (long) bytes(body)));
    }

    // Prevents an answer past its bound from being told as empty, or not at all.
    @Test
    void anAnswerPastItsBoundIsToldWithWhatWasRead() {
        var http = new ChunkedTransport(200, Map.of(), " []");
        var client =
                new GitHubClient(BASE, new Http(http, HttpObserver.NONE))
                        .withRetry(Retry.NONE)
                        .withMostAnswerBytes(2)
                        .withListener(told::add);

        assertThatExceptionOfType(GitHubException.class)
                .isThrownBy(() -> client.ownKeys(TOKEN, 1, 1));

        assertThat(told).as("one answer").hasSize(1);
        assertThat(told.getFirst().bytes()).as("one byte past the bound was read").isEqualTo(3);
    }

    // Prevents a copy made for a deadline or a bound from losing the listener, and a client made
    // without one from telling anything.
    @Test
    void copiesKeepTheListener() {
        var http = new ReplayHttpClient();
        for (int i = 0; i < 3; i++) http.answer(200, Map.of(), "[]");
        var plain = new GitHubClient(BASE, new Http(http, HttpObserver.NONE)).withRetry(Retry.NONE);
        var listened = plain.withListener(told::add);

        plain.ownKeys(TOKEN, 1, 1);
        listened.within(Instant.MAX).ownKeys(TOKEN, 1, 1);
        listened.withMostAnswerBytes(10).ownKeys(TOKEN, 1, 1);

        assertThat(told).as("both copies tell, the plain client does not").hasSize(2);
    }

    // Prevents a request that got no answer from being counted as one.
    @Test
    void aRequestWithoutAnswerIsNotTold() {
        var http = new ReplayHttpClient().answer(0, Map.of(), "");
        var client =
                new GitHubClient(BASE, new Http(http, HttpObserver.NONE))
                        .withRetry(Retry.NONE)
                        .withListener(told::add);

        assertThatExceptionOfType(GitHubException.class)
                .isThrownBy(() -> client.ownKeys(TOKEN, 1, 1))
                .satisfies(
                        ex ->
                                assertThat(ex.delivery())
                                        .as("sent and never answered")
                                        .isEqualTo(Delivery.SENT_UNANSWERED));

        assertThat(told).as("nothing told").isEmpty();
    }

    // Prevents a listener's own failure from changing what a call did: a read that succeeded
    // returns its value, a write that GitHub saved is not reported as failed and retried, a
    // refusal keeps its GitHubException, and the failure still reaches the thread's handler.
    @Test
    void aListenerFailureChangesNoCall() {
        var failing = new IllegalStateException("listener");
        var handled = new ArrayList<Throwable>();
        Thread thread = Thread.currentThread();
        Thread.UncaughtExceptionHandler before = thread.getUncaughtExceptionHandler();
        thread.setUncaughtExceptionHandler((t, ex) -> handled.add(ex));
        try {
            var http =
                    new ReplayHttpClient()
                            .answer(200, Map.of(), "[]")
                            .answer(204, Map.of(), "")
                            .answer(404, Map.of(), "{\"message\":\"Not Found\"}");
            var client =
                    new GitHubClient(BASE, new Http(http, HttpObserver.NONE))
                            .withRetry(Retry.NONE)
                            .withListener(
                                    exchange -> {
                                        throw failing;
                                    });

            assertThat(client.ownKeys(TOKEN, 1, 1).items()).as("the read's value").isEmpty();
            client.deleteKey(TOKEN, 1);
            assertThatExceptionOfType(GitHubException.class)
                    .as("a refusal keeps its own failure")
                    .isThrownBy(() -> client.ownKeys(TOKEN, 1, 1))
                    .satisfies(ex -> assertThat(ex.status()).isEqualTo(404));

            var bounded =
                    new GitHubClient(
                                    BASE,
                                    new Http(
                                            new ChunkedTransport(200, Map.of(), " []"),
                                            HttpObserver.NONE))
                            .withRetry(Retry.NONE)
                            .withMostAnswerBytes(2)
                            .withListener(
                                    exchange -> {
                                        throw failing;
                                    });
            assertThatExceptionOfType(GitHubException.class)
                    .as("an answer past its bound keeps its own failure")
                    .isThrownBy(() -> bounded.ownKeys(TOKEN, 1, 1))
                    .withMessage("GitHub answer exceeds 2 bytes: HTTP 200");
        } finally {
            thread.setUncaughtExceptionHandler(before);
        }
        assertThat(handled)
                .as("each of the listener's failures reaches the thread's handler")
                .containsExactly(failing, failing, failing, failing);
    }

    // Prevents a refused key page from being left uncounted.
    @Test
    void aRefusedKeyPageIsTold() {
        String refused = "Not Found";
        var http =
                new ReplayHttpClient()
                        .answer(404, Map.of("Content-Type", List.of("text/plain")), refused);
        var client =
                new GitHubClient(
                                BASE,
                                GitHubClient.WEB,
                                new Http(http, HttpObserver.NONE),
                                Strictness.LENIENT)
                        .withRetry(Retry.NONE)
                        .withListener(told::add);

        assertThatExceptionOfType(GitHubException.class)
                .isThrownBy(() -> client.plainKeys("someone"));

        assertThat(told)
                .extracting(Exchange::method, Exchange::path, Exchange::status)
                .containsExactly(org.assertj.core.groups.Tuple.tuple("GET", "/someone.keys", 404));
    }

    // Prevents GraphQL copies made for a deadline or a bound from losing the listener.
    @Test
    void graphQlCopiesKeepTheListener() {
        String body = "{\"data\":{\"repository\":null}}";
        var http = new ReplayHttpClient();
        for (int i = 0; i < 2; i++) http.answer(200, Map.of(), body);
        var listened =
                new GitHubGraphQl(BASE, new Http(http, HttpObserver.NONE))
                        .withRetry(Retry.NONE)
                        .withListener(told::add);

        listened.within(Instant.MAX).reviewThreads(TOKEN, "o", "r", 1, null);
        listened.withMostAnswerBytes(1000).reviewThreads(TOKEN, "o", "r", 1, null);

        assertThat(told).as("both copies tell").hasSize(2);
    }

    // Prevents the key page, read by a handler of its own, from being left uncounted.
    @Test
    void theKeyPageIsTold() {
        String page = "ssh-ed25519 AAAA\n";
        var http =
                new ReplayHttpClient()
                        .answer(200, Map.of("Content-Type", List.of("text/plain")), page);
        var client =
                new GitHubClient(
                                BASE,
                                GitHubClient.WEB,
                                new Http(http, HttpObserver.NONE),
                                Strictness.LENIENT)
                        .withRetry(Retry.NONE)
                        .withListener(told::add);

        client.plainKeys("someone");

        assertThat(told)
                .extracting(Exchange::method, Exchange::path, Exchange::status, Exchange::bytes)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple(
                                "GET", "/someone.keys", 200, (long) bytes(page)));
    }
}
