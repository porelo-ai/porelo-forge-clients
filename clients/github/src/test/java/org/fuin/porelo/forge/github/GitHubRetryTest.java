package org.fuin.porelo.forge.github;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.fuin.porelo.forge.github.model.ReposCreateDeployKeyRequest;
import org.fuin.porelo.forge.github.replay.ReplayHttpClient;
import org.fuin.porelo.forge.http.Http;
import org.fuin.porelo.forge.http.HttpObserver;
import org.fuin.porelo.forge.http.Retry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/** Counts what reaches the forge when a call fails, with a clock that never sleeps. */
class GitHubRetryTest {
    private static final URI BASE = URI.create("https://example.org/api/v1/");
    private static final String TOKEN = "synthetic-access-token";
    private static final Map<String, List<String>> NO_HEADERS = Map.of();

    private final Scripted http = new Scripted();
    private final List<Duration> waits = new ArrayList<>();

    @AfterEach
    void theThreadIsLeftUninterrupted() {
        Thread.interrupted();
    }

    // Prevents a short failure of the forge from failing a read.
    @ParameterizedTest
    @MethodSource
    void aReadIsSentAgain(String name, Object failure, String answer, Call read) {
        http.then(failure).then(answer(200, NO_HEADERS, answer));

        read.on(client());

        assertThat(http.attempts).as("the number told of each request").containsExactly(1, 2);
        assertThat(waits).as("the wait between them").containsExactly(Duration.ofSeconds(1));
    }

    static Stream<Arguments> aReadIsSentAgain() {
        Object down = answer(503, NO_HEADERS, "down");
        return Stream.of(
                Arguments.of("503", down, "[]", keys()),
                Arguments.of("lost", new IOException("reset"), "[]", keys()),
                Arguments.of("refused", new ConnectException("refused"), "[]", keys()),
                Arguments.of("log", down, "the log", (Call) GitHubRetryTest::log),
                Arguments.of("page of keys", down, "ssh-ed25519 A", (Call) c -> c.plainKeys("u")),
                Arguments.of("query", down, "{\"data\":{}}", graphQl("query { viewer { id } }")),
                Arguments.of(
                        "conditional",
                        down,
                        "[]",
                        (Call)
                                c ->
                                        c.issuesIfChanged(
                                                TOKEN, "o", "r", null, null, null, 1, 10, null)));
    }

    // Prevents a write from standing twice and a failure that stays from being asked again.
    @ParameterizedTest
    @MethodSource
    void anyOtherFailureReachesTheForgeOnce(String name, Object failure, Call call) {
        http.then(failure).then(answer(200, NO_HEADERS, "[]"));

        failed(call);

        assertThat(http.attempts).as("the requests").hasSize(1);
        assertThat(waits).as("the waits").isEmpty();
    }

    static Stream<Arguments> anyOtherFailureReachesTheForgeOnce() {
        Object down = answer(502, NO_HEADERS, "");
        IOException lost = new IOException("reset");
        Call delete = c -> c.deleteIssueComment(TOKEN, "o", "r", 1);
        return Stream.of(
                Arguments.of("429", answer(429, NO_HEADERS, ""), keys()),
                Arguments.of("404", answer(404, NO_HEADERS, ""), keys()),
                Arguments.of("unreadable", answer(200, NO_HEADERS, "<html>"), keys()),
                Arguments.of("timeout", new HttpTimeoutException("late"), keys()),
                Arguments.of("connect timeout", new HttpConnectTimeoutException("late"), keys()),
                Arguments.of(
                        "wrapped timeout",
                        new IOException(new HttpTimeoutException("late")),
                        keys()),
                Arguments.of("interrupt", new InterruptedException("stop"), keys()),
                Arguments.of("create, 502", down, create()),
                Arguments.of("create, lost", lost, create()),
                Arguments.of("create, not sent", new ConnectException("refused"), create()),
                Arguments.of("delete, 502", down, delete),
                Arguments.of("delete, lost", lost, delete),
                Arguments.of("mutation, 502", down, graphQl("mutation { a { id } }")),
                Arguments.of("mutation, lost", lost, graphQl("mutation { a { id } }")),
                Arguments.of(
                        "too costly",
                        answer(
                                200,
                                NO_HEADERS,
                                "{\"errors\":[{\"message\":\"Resource limits for this query"
                                        + " exceeded.\"}]}"),
                        graphQl("query { viewer { id } }")),
                Arguments.of(
                        "403 rate limit",
                        answer(403, Map.of("x-ratelimit-remaining", List.of("0")), ""),
                        keys()),
                Arguments.of("download", down, download()),
                Arguments.of("download, lost", lost, download()));
    }

    // Prevents an outage from holding a call without end or from hiding what the forge said last.
    @Test
    void aReadThatKeepsFailingEndsWithItsLastFailure() {
        for (String said : List.of("first", "second", "third", "last", "never asked")) {
            http.then(answer(500, NO_HEADERS, "{\"message\":\"" + said + "\"}"));
        }

        assertThat(failed(keys()).forgeMessage()).as("the forge's words").isEqualTo("last");
        assertThat(http.attempts).as("the requests").containsExactly(1, 2, 3, 4);
        assertThat(waits)
                .as("the growing waits")
                .containsExactly(
                        Duration.ofSeconds(1), Duration.ofSeconds(2), Duration.ofSeconds(4));
    }

    // Prevents a read from coming back sooner than the forge asked, or from waiting too long.
    @Test
    void aNamedWaitIsKept() {
        http.then(answer(503, Map.of("Retry-After", List.of("7")), ""))
                .then(answer(503, Map.of("Retry-After", List.of("61")), ""));

        failed(keys());

        assertThat(waits).as("the wait taken").containsExactly(Duration.ofSeconds(7));
        assertThat(http.attempts).as("the requests").hasSize(2);
    }

    // Prevents a try or a wait past the call's deadline.
    @Test
    void aWaitThatDoesNotFitIntoTheTimeLeftEndsTheCall() {
        http.then(answer(503, NO_HEADERS, ""));

        failed(c -> keys().on(c.within(Instant.now().plusMillis(900))));

        assertThat(http.attempts).as("the requests").hasSize(1);
        assertThat(waits).as("the waits").isEmpty();
    }

    // Prevents a caller that sets nothing from losing a read to one short failure.
    @Test
    void aClientTriesAgainUnlessToldOtherwise() {
        http.then(answer(503, NO_HEADERS, "")).then(answer(200, NO_HEADERS, "[]"));
        keys().on(new GitHubClient(BASE, new Http(http, HttpObserver.NONE)));
        assertThat(http.attempts).as("the requests").containsExactly(1, 2);
    }

    // Prevents a copy of a client from trying again though its caller turned that off.
    @Test
    void everyCopyKeepsTheRetry() {
        List<Call> copies =
                List.of(
                        c -> keys().on(c.within(Instant.now().plusSeconds(60))),
                        c -> keys().on(c.withMostAnswerBytes(100)),
                        c -> keys().on(c.withListener(told -> {})));
        for (Call copy : copies) {
            http.then(answer(503, NO_HEADERS, ""));
            catchThrowableOfType(
                    GitHubException.class, () -> copy.on(client().withRetry(Retry.NONE)));
        }
        assertThat(http.attempts).as("one request each").hasSameSizeAs(copies);
    }

    // Prevents a log's second step from spending the tries of its first, or from repeating it.
    @Test
    void eachStepOfALogHasItsOwnTries() {
        Object down = answer(503, NO_HEADERS, "");
        String store = "https://store.example/log?sig=1";
        http.then(down).then(down).then(answer(302, Map.of("Location", List.of(store)), ""));
        http.then(down).then(down).then(down).then(answer(200, NO_HEADERS, "the log"));

        assertThat(client().jobLogs(TOKEN, "o", "r", 1).text()).as("the log").isEqualTo("the log");

        assertThat(http.attempts).as("the tries").containsExactly(1, 2, 3, 1, 2, 3, 4);
    }

    // Prevents a file from being written into the caller's stream twice.
    @Test
    void theStoreOfADownloadIsAskedOnce() {
        String store =
                "https://objects.githubusercontent.com/github-production-repository-file-5/1";
        http.then(answer(302, Map.of("Location", List.of(store)), ""))
                .then(new IOException("reset"))
                .then(answer(200, NO_HEADERS, "file"));
        failed(download());
        assertThat(http.attempts).as("the redirect and the store").containsExactly(1, 1);
    }

    // Prevents the board's client from trying again though its caller turned that off.
    @Test
    void theGraphQlClientTakesTheRetryToo() {
        GitHubGraphQl board =
                new GitHubGraphQl(BASE, new Http(http, HttpObserver.NONE)).withRetry(Retry.NONE);
        http.then(answer(502, NO_HEADERS, ""));
        catchThrowableOfType(
                GitHubException.class,
                () ->
                        board.within(Instant.now().plusSeconds(60))
                                .withRequestsSideBySide(2)
                                .reviewThreads(TOKEN, "o", "r", 1, null));
        assertThat(http.attempts).as("the requests").hasSize(1);
    }

    private static Call graphQl(String query) {
        return c -> c.graphQl(TOKEN, Map.of("query", query), Object.class);
    }

    private static Call download() {
        AttachmentLink file =
                AttachmentLink.of(
                                URI.create("https://github.com/user-attachments/files/1/test.zip"))
                        .orElseThrow();
        return c -> c.downloadFromPage(file, java.io.OutputStream.nullOutputStream());
    }

    private GitHubClient client() {
        return new GitHubClient(BASE, new Http(http, HttpObserver.NONE))
                .withRetry(Retry.STANDARD.pausing(waits::add));
    }

    private GitHubException failed(Call call) {
        GitHubException failure =
                catchThrowableOfType(GitHubException.class, () -> call.on(client()));
        assertThat(failure).as("the call fails").isNotNull();
        return failure;
    }

    private static Call keys() {
        return c -> c.ownKeys(TOKEN, 1, 1);
    }

    private static void log(GitHubClient client) {
        client.jobLogs(TOKEN, "o", "r", 1);
    }

    private static Call create() {
        return c ->
                c.addDeployKey(
                        TOKEN,
                        "o",
                        "r",
                        new ObjectMapper()
                                .convertValue(
                                        Map.of("key", "ssh-ed25519 A", "title", "t"),
                                        ReposCreateDeployKeyRequest.class));
    }

    private static Consumer<ReplayHttpClient> answer(
            int status, Map<String, List<String>> headers, String body) {
        Map<String, List<String>> all = new java.util.HashMap<>(headers);
        all.put("Content-Type", List.of("text/plain"));
        return http -> http.answer(status, all, body);
    }

    /** One call of a client. */
    @FunctionalInterface
    interface Call {
        void on(GitHubClient client);
    }

    /** Answers each request with the next step, an answer or the failure of its connection. */
    private static final class Scripted extends ReplayHttpClient {
        private final Deque<Object> steps = new ArrayDeque<>();
        final List<Integer> attempts = new ArrayList<>();

        Scripted then(Object step) {
            steps.add(step);
            return this;
        }

        @Override
        @SuppressWarnings("unchecked")
        public <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> handler)
                throws IOException {
            attempts.add(Http.BEFORE.isBound() ? Http.BEFORE.get().attempt() : 1);
            Object step = steps.remove();
            if (step instanceof IOException broken) throw broken;
            if (step instanceof InterruptedException stopped) throw sneaky(stopped);
            ((Consumer<ReplayHttpClient>) step).accept(this);
            return super.send(request, handler);
        }

        /** The stand-in declares no interrupt, which the JDK's client does. */
        @SuppressWarnings("unchecked")
        private static <E extends Throwable> E sneaky(Throwable failure) throws E {
            throw (E) failure;
        }
    }
}
