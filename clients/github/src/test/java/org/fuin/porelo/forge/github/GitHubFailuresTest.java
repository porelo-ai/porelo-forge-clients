package org.fuin.porelo.forge.github;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import javax.net.ssl.SSLHandshakeException;
import org.fuin.porelo.forge.common.ForgeAnswer;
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
import org.junit.jupiter.params.provider.ValueSource;

/** Fails calls and reads what a person and a log are shown of it. */
class GitHubFailuresTest {
    private static final URI BASE = URI.create("https://example.org/api/v1/");
    private static final String TOKEN = "synthetic-access-token";
    private static final String LONG = "x".repeat(2000);

    @AfterEach
    void theThreadIsLeftUninterrupted() {
        Thread.interrupted();
    }

    // Prevents a token, a forged line or a page of text from reaching a message or a log.
    @ParameterizedTest
    @MethodSource
    void everyAnswerIsShownInOneFormatAndCleaned(
            int status, String body, String message, FailureKind kind) {
        GitHubException failure = refused(status, body);

        assertThat(failure).as("the message").hasMessage(message);
        ForgeAnswer answer = java.util.Objects.requireNonNull(failure.answer());
        assertThat(answer.status()).as("the answer's status").isEqualTo(status);
        assertThat(failure.getMessage()).as("ends with the answer").endsWith(answer.rendered());
        assertThat(failure.kind()).as("the kind").isEqualTo(kind);
        List<String> shown = new ArrayList<>(failure.forgeDetails());
        shown.add(String.valueOf(failure.forgeMessage()));
        shown.add(printed(failure));
        assertThat(shown).as("what is shown").noneMatch(text -> text.contains(TOKEN));
        assertThat(shown.subList(0, shown.size() - 1))
                .as("the forge's words")
                .allMatch(text -> text.length() <= 1000)
                .noneMatch(text -> text.contains("\n") || text.contains("\u202e"));
    }

    static Stream<Arguments> everyAnswerIsShownInOneFormatAndCleaned() {
        return Stream.of(
                Arguments.of(
                        404,
                        "{\"message\":\"no " + TOKEN + "\\nhere\\u202e\"}",
                        "GitHub request failed: HTTP 404 (no *** here )",
                        FailureKind.NOT_FOUND),
                Arguments.of(
                        422,
                        "{\"message\":\"" + LONG + "\",\"errors\":[\"" + LONG + "\"]}",
                        "GitHub request failed: HTTP 422 (" + LONG.substring(1000) + ")",
                        FailureKind.REFUSED),
                Arguments.of(
                        502,
                        "<html>" + TOKEN + "</html>",
                        "GitHub request failed: HTTP 502 (an HTML page)",
                        FailureKind.UNAVAILABLE),
                Arguments.of(
                        503,
                        "upstream " + TOKEN + " gone\nat line 2",
                        "GitHub request failed: HTTP 503 (upstream *** gone)",
                        FailureKind.UNAVAILABLE),
                Arguments.of(304, "", "GitHub request failed: HTTP 304", FailureKind.REFUSED),
                Arguments.of(
                        200,
                        "no json " + TOKEN,
                        "GitHub's answer cannot be decoded: Invalid JSON or missing required field: HTTP 200",
                        FailureKind.MALFORMED));
    }

    // Prevents a GraphQL failure from losing its code, or its kind when its text is cut.
    @Test
    void aGraphQlFailureNamesItsCodeAndKeepsItsKindPastTheCut() {
        GitHubException typed =
                graphQl("{\"type\":\"NOT_FOUND\",\"message\":\"" + LONG + TOKEN + "\"}");
        assertThat(typed)
                .as("the type")
                .hasMessage(
                        "GraphQL request failed: HTTP 200 (NOT_FOUND: "
                                + LONG.substring(1000)
                                + ")");
        assertThat(typed.kind()).as("its kind").isEqualTo(FailureKind.NOT_FOUND);
        assertThat(
                        graphQl(
                                "{\"extensions\":{\"code\":\"undefinedField\"},"
                                        + "\"message\":\"no "
                                        + TOKEN
                                        + "\"}"))
                .as("the code of the extensions")
                .hasMessage("GraphQL request failed: HTTP 200 (undefinedField: no ***)");
    }

    // Prevents a rate limit named only past the cut from passing as a refusal.
    @Test
    void aRateLimitIsJudgedByTheWholeMessage() {
        assertThat(refused(403, "{\"message\":\"" + LONG + " rate limit\"}").kind())
                .as("the kind")
                .isEqualTo(FailureKind.RATE_LIMITED);
    }

    // Prevents the one-time single sign-on page from being shown beyond its own accessor.
    @Test
    void theSingleSignOnPageStandsInNoText() {
        String page = "https://github.com/orgs/acme/sso?authorization_request=planted-request";
        var http =
                new ChunkedTransport(
                        403,
                        Map.of("X-GitHub-SSO", List.of("required; url=" + page)),
                        "{\"message\":\"see " + page + "\",\"errors\":[\"at " + page + "\"]}");
        GitHubException failure = failed(() -> client(http).ownKeys(TOKEN, 1, 1));
        assertThat(failure.singleSignOnUrl()).as("the page itself").isEqualTo(page);
        assertThat(printed(failure) + failure.answer() + failure.forgeDetails())
                .as("every text")
                .doesNotContain("planted-request");
        assertThat(
                        String.valueOf(
                                GitHubException.refusedForSingleSignOn("see " + page, page)
                                        .answer()))
                .as("the answer of one made for a test")
                .doesNotContain("planted-request");
    }

    private static GitHubException graphQl(String error) {
        var http = answering(200, "{\"data\":null,\"errors\":[" + error + "]}");
        return failed(() -> client(http).graphQl(TOKEN, Map.of("query", "q"), Object.class));
    }

    // Prevents a deploy key a forge repeats from reaching a log, also where the text is cut.
    @Test
    void theDeployKeyOfTheRequestIsHidden() throws Exception {
        String key = "ssh-ed25519 " + "A".repeat(900) + " planted";
        var http = answering(422, "{\"message\":\"" + "y".repeat(500) + key + " is in use\"}");
        var body =
                new ObjectMapper()
                        .readValue(
                                "{\"key\":\"" + key + "\",\"title\":\"t\"}",
                                ReposCreateDeployKeyRequest.class);

        GitHubException failure = failed(() -> client(http).addDeployKey(TOKEN, "o", "r", body));

        assertThat(failure.getMessage())
                .as("the key is replaced, not cut")
                .endsWith("y*** is in use)");
    }

    // Prevents the reason of a lost connection from being lost, or from showing a credential.
    @ParameterizedTest
    @MethodSource
    void aTransportsFailureKeepsItsWholeChainCleaned(
            Exception failing, Delivery delivery, List<String> classes) {
        failing.addSuppressed(new IllegalStateException("closing " + TOKEN));

        GitHubException failure = failed(() -> client(breaking(failing)).ownKeys(TOKEN, 1, 1));

        List<String> chain = new ArrayList<>();
        for (Throwable link = failure.getCause(); link != null; link = link.getCause()) {
            chain.add(link.toString().replaceFirst(":.*", ""));
        }
        assertThat(chain).as("each link's class").isEqualTo(classes);
        assertThat(failure.getCause().getStackTrace())
                .as("where it happened")
                .isEqualTo(failing.getStackTrace());
        assertThat(printed(failure))
                .as("the printed trace")
                .contains("IllegalStateException: closing ***")
                .doesNotContain(TOKEN);
        assertThat(failure.answer()).as("no answer came").isNull();
        assertThat(failure.delivery()).as("whether it was sent").isEqualTo(delivery);
        assertThat(failure.kind()).as("the kind").isEqualTo(FailureKind.UNAVAILABLE);
        assertThat(Thread.currentThread().isInterrupted())
                .as("the interrupt stays set")
                .isEqualTo(failing instanceof InterruptedException);
    }

    static Stream<Arguments> aTransportsFailureKeepsItsWholeChainCleaned() {
        IOException wrapped = new IOException("sending " + TOKEN, new ConnectException(TOKEN));
        return Stream.of(
                Arguments.of(
                        new ConnectException("to " + TOKEN),
                        Delivery.NOT_SENT,
                        List.of("java.net.ConnectException")),
                Arguments.of(
                        new HttpConnectTimeoutException("to " + TOKEN),
                        Delivery.NOT_SENT,
                        List.of("java.net.http.HttpConnectTimeoutException")),
                Arguments.of(
                        new HttpTimeoutException("to " + TOKEN),
                        Delivery.SENT_UNANSWERED,
                        List.of("java.net.http.HttpTimeoutException")),
                Arguments.of(
                        new SSLHandshakeException("with " + TOKEN),
                        Delivery.SENT_UNANSWERED,
                        List.of("javax.net.ssl.SSLHandshakeException")),
                Arguments.of(
                        wrapped,
                        Delivery.NOT_SENT,
                        List.of("java.io.IOException", "java.net.ConnectException")),
                Arguments.of(
                        new InterruptedException("at " + TOKEN),
                        Delivery.SENT_UNANSWERED,
                        List.of("java.lang.InterruptedException")));
    }

    // Prevents a hang on a transport whose failure is its own cause's cause.
    @Test
    void aCircleOfCausesEnds() {
        IOException first = new IOException("first");
        first.initCause(new IOException("second", first));
        assertThat(failed(() -> client(breaking(first)).ownKeys(TOKEN, 1, 1)).delivery())
                .as("whether it was sent")
                .isEqualTo(Delivery.SENT_UNANSWERED);
        IOException deep = new ConnectException("refused");
        for (int link = 0; link < 150; link++) deep = new IOException("wrapped", deep);
        IOException wrapped = deep;
        assertThat(failed(() -> client(breaking(wrapped)).ownKeys(TOKEN, 1, 1)).delivery())
                .as("a connection never made, far down")
                .isEqualTo(Delivery.NOT_SENT);
    }

    // Prevents a one-time address of a file store, or of the forge itself, from reaching a log.
    @ParameterizedTest
    @ValueSource(strings = {"https://store.example/log", "https://example.org/store/log"})
    void aSignedAddressStandsInNoCause(String store) {
        String signed = store + "?sig=planted-signature";
        var http =
                new ReplayHttpClient() {
                    @Override
                    public <T> HttpResponse<T> send(
                            HttpRequest request, HttpResponse.BodyHandler<T> handler)
                            throws IOException {
                        if (request.uri().toString().equals(signed)) {
                            throw new IOException("reset by " + signed);
                        }
                        return super.send(request, handler);
                    }
                };
        http.answer(302, Map.of("Location", List.of(signed)), "");

        GitHubException failure = failed(() -> client(http).jobLogs(TOKEN, "o", "r", 1));

        assertThat(printed(failure))
                .as("the printed trace")
                .contains("java.io.IOException: reset by")
                .doesNotContain("planted-signature");
    }

    // Prevents a caller's test from being answered otherwise than a real call would.
    @Test
    void aFailureMadeForATestKeepsItsMessageAndHoldsTheAnswer() {
        GitHubException refused = GitHubException.refused(422, "said");
        assertThat(refused).as("its message").hasMessage("said");
        assertThat(refused.answer()).as("its answer").isEqualTo(answer(422, "said", null));

        for (FailureKind kind : FailureKind.values()) {
            GitHubException made = GitHubException.of(kind, "said", Duration.ofSeconds(7));
            assertThat(made).as("the message of %s", kind).hasMessage("said");
            assertThat(made.kind()).as("the kind").isEqualTo(kind);
            if (kind == FailureKind.WRITE_OUTCOME_UNKNOWN) {
                assertThat(made.answer()).as("nothing answered").isNull();
            } else {
                Duration wait = kind == FailureKind.RATE_LIMITED ? Duration.ofSeconds(7) : null;
                assertThat(made.answer())
                        .as("the answer of %s", kind)
                        .isEqualTo(answer(made.status(), "said", wait));
            }
        }
    }

    // Prevents a caller's own deadline from reading as an outage of the forge, or an outage from
    // reading as the deadline, by which a caller judges whether to wait for the forge.
    @Test
    void anExpiredDeadlineIsToldFromAnOutage() {
        GitHubException passed =
                failed(
                        () ->
                                client(answering(200, "[]"))
                                        .within(Instant.now().minusSeconds(1))
                                        .ownKeys(TOKEN, 1, 1));
        GitHubException ranOut =
                failed(
                        () ->
                                client(timingOutAfter(Duration.ofMillis(300)))
                                        .within(Instant.now().plusMillis(250))
                                        .ownKeys(TOKEN, 1, 1));
        GitHubException written =
                failed(
                        () ->
                                client(timingOutAfter(Duration.ofMillis(300)))
                                        .within(Instant.now().plusMillis(250))
                                        .deleteKey(TOKEN, 1));

        assertThat(passed.deadlineExpired()).as("not sent, the deadline passed").isTrue();
        assertThat(passed.kind()).isEqualTo(FailureKind.UNAVAILABLE);
        assertThat(ranOut.deadlineExpired()).as("cut to the deadline and ran out").isTrue();
        assertThat(ranOut.kind()).isEqualTo(FailureKind.UNAVAILABLE);
        assertThat(ranOut).hasMessageContaining("the call's deadline passed");
        assertThat(written.deadlineExpired()).as("a write that was sent").isTrue();
        assertThat(written.kind()).isEqualTo(FailureKind.WRITE_OUTCOME_UNKNOWN);

        Instant later = Instant.now().plusSeconds(20);
        assertThat(
                        failed(
                                        () ->
                                                client(breaking(new ConnectException("refused")))
                                                        .within(later)
                                                        .ownKeys(TOKEN, 1, 1))
                                .deadlineExpired())
                .as("a refused connection")
                .isFalse();
        assertThat(
                        failed(
                                        () ->
                                                client(
                                                                breaking(
                                                                        new HttpConnectTimeoutException(
                                                                                "connect")))
                                                        .within(later)
                                                        .ownKeys(TOKEN, 1, 1))
                                .deadlineExpired())
                .as("the transport's own connect timeout, before the deadline")
                .isFalse();
    }

    // Prevents the JDK's own timer from ending a request at the deadline unrecognized.
    @Test
    void aServerThatNeverAnswersEndsAtTheDeadline() throws Exception {
        try (var silent = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
                var transport =
                        HttpClient.newBuilder()
                                .followRedirects(HttpClient.Redirect.NEVER)
                                .build()) {
            URI api = URI.create("http://127.0.0.1:" + silent.getLocalPort() + "/api/v1/");
            var client =
                    new GitHubClient(api, new Http(transport, HttpObserver.NONE))
                            .within(Instant.now().plusMillis(500));

            assertThat(failed(() -> client.ownKeys(TOKEN, 1, 1)).deadlineExpired()).isTrue();
        }
    }

    // Prevents a connect timeout that ends shortly before the deadline from being blamed on it.
    @Test
    void aConnectTimeoutShortlyBeforeTheDeadlineIsNoExpiredDeadline() {
        Instant deadline;
        GitHubException failure;
        // Again when the machine paused past the deadline, which says nothing about the client.
        do {
            deadline = Instant.now().plusMillis(40);
            Instant end = deadline;
            failure =
                    failed(
                            () ->
                                    client(breaking(new HttpConnectTimeoutException("connect")))
                                            .within(end)
                                            .ownKeys(TOKEN, 1, 1));
        } while (!Instant.now().isBefore(deadline));

        assertThat(failure.deadlineExpired()).isFalse();
    }

    // Prevents a request that ran out of its own timeout from being blamed on a deadline that
    // passed only while the thread waited to go on.
    @Test
    void aRequestsOwnTimeoutIsNoExpiredDeadline() {
        var client =
                new GitHubClient(
                                BASE,
                                BASE,
                                new Http(timingOutAfter(Duration.ofMillis(300)), HttpObserver.NONE),
                                Strictness.LENIENT,
                                Duration.ofMillis(50),
                                Duration.ofSeconds(60))
                        .withRetry(Retry.NONE)
                        .within(Instant.now().plusMillis(250));

        assertThat(failed(() -> client.ownKeys(TOKEN, 1, 1)).deadlineExpired()).isFalse();
    }

    private static HttpClient timingOutAfter(Duration time) {
        return new ReplayHttpClient() {
            @Override
            public <T> java.net.http.HttpResponse<T> send(
                    java.net.http.HttpRequest request,
                    java.net.http.HttpResponse.BodyHandler<T> handler)
                    throws IOException {
                try {
                    Thread.sleep(time);
                } catch (InterruptedException stopped) {
                    throw new IOException(stopped);
                }
                throw new HttpTimeoutException("request timed out");
            }
        };
    }

    private static ForgeAnswer answer(
            int status, String message, @org.jspecify.annotations.Nullable Duration wait) {
        return new ForgeAnswer(status, null, message, wait);
    }

    private static GitHubException refused(int status, String body) {
        return failed(() -> client(answering(status, body)).ownKeys(TOKEN, 1, 1));
    }

    private static GitHubException failed(
            org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
        GitHubException failure = catchThrowableOfType(GitHubException.class, call);
        assertThat(failure).as("the call fails").isNotNull();
        return failure;
    }

    private static GitHubClient client(HttpClient http) {
        return new GitHubClient(BASE, new Http(http, HttpObserver.NONE)).withRetry(Retry.NONE);
    }

    private static HttpClient answering(int status, String body) {
        return new ChunkedTransport(status, Map.of(), body);
    }

    private static HttpClient breaking(Exception failure) {
        return new ChunkedTransport(failure);
    }

    private static String printed(Throwable failure) {
        StringWriter text = new StringWriter();
        failure.printStackTrace(new PrintWriter(text, true));
        return text.toString();
    }
}
