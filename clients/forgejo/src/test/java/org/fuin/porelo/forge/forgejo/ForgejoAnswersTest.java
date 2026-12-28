package org.fuin.porelo.forge.forgejo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpHeaders;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.forge.http.Http;
import org.fuin.porelo.forge.http.HttpObserver;
import org.fuin.porelo.forge.http.Retry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ForgejoAnswersTest {
    private static final URI BASE = URI.create("https://example.org/api/v1/");
    private static final String TOKEN = "synthetic-access-token";
    private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");
    private static final Duration WAIT = Duration.ofMinutes(3);
    private static final String SECRET_BODY = "unsafe-answer-content";

    private static ForgejoException failure(int status, Map<String, List<String>> headers) {
        var http = new ReplayHttpClient().answer(status, headers, "{\"message\":\"refused\"}");
        var thrown =
                org.assertj.core.api.Assertions.catchThrowableOfType(
                        ForgejoException.class,
                        () ->
                                new ForgejoClient(BASE, new Http(http, HttpObserver.NONE))
                                        .withRetry(Retry.NONE)
                                        .user(TOKEN));
        assertThat(thrown).as("a status of %s is a failure", status).isNotNull();
        return thrown;
    }

    private static HttpHeaders headers(String name, String value) {
        return HttpHeaders.of(Map.of(name, List.of(value)), (key, values) -> true);
    }

    // Prevents waiting on a refusal forever, or giving up on a limit that only asks for a wait.
    @Test
    void a429IsARateLimitAndARefusalIsNot() {
        var limited = failure(429, Map.of("retry-after", List.of("7")));
        assertThat(limited.rateLimited()).as("429 is Forgejo's rate limit").isTrue();
        assertThat(limited.delay(NOW)).as("the delay it asks").isEqualTo(Duration.ofSeconds(7));
        var refused =
                failure(
                        403,
                        Map.of("x-ratelimit-remaining", List.of("0"), "retry-after", List.of("7")));
        assertThat(refused.rateLimited())
                .as("Forgejo 17 refuses with a 403 only for a missing permission")
                .isFalse();
        assertThat(refused.delay(NOW)).as("a refusal gives no delay").isNull();
        assertThat(refused.rateLimit())
                .as("what a proxy said stays readable")
                .isNotNull()
                .extracting(RateLimit::remaining)
                .isEqualTo(0L);
    }

    // Prevents a caller from retrying too early or waiting without an end.
    @Test
    void theDelayFollowsRetryAfterThenTheResetThenTheCallersWait() {
        var date =
                DateTimeFormatter.RFC_1123_DATE_TIME.format(
                        NOW.plusSeconds(90).atOffset(ZoneOffset.UTC));
        assertThat(RateLimit.delay(RateLimit.read(headers("retry-after", date), NOW), NOW, WAIT))
                .as("an HTTP date counts from now")
                .isEqualTo(Duration.ofSeconds(90));
        String reset = String.valueOf(NOW.plusSeconds(30).getEpochSecond());
        assertThat(
                        RateLimit.delay(
                                RateLimit.read(headers("x-ratelimit-reset", reset), NOW),
                                NOW,
                                WAIT))
                .as("without a wait asked, up to the reset")
                .isEqualTo(Duration.ofSeconds(30));
        assertThat(RateLimit.delay(null, NOW, WAIT))
                .as("with nothing said, the caller's wait")
                .isEqualTo(WAIT);
        String past = String.valueOf(NOW.minusSeconds(30).getEpochSecond());
        assertThat(
                        RateLimit.delay(
                                RateLimit.read(headers("x-ratelimit-reset", past), NOW), NOW, WAIT))
                .as("a reset already past asks for no wait")
                .isEqualTo(Duration.ZERO);
    }

    // Prevents a forged or garbled header from failing the read of a refusal's status.
    @Test
    void anUnreadableHeaderIsNoValue() {
        assertThat(RateLimit.read(headers("retry-after", "soon"), NOW))
                .as("an unreadable wait is nothing")
                .isNull();
        assertThat(RateLimit.read(headers("x-ratelimit-reset", "999999999999999999"), NOW))
                .as("a reset past every instant is nothing")
                .isNull();
        assertThat(RateLimit.read(headers("x-ratelimit-limit", "-1"), NOW))
                .as("a negative count is nothing")
                .isNull();
    }

    private static Delivery deliveryOf(Exception failure) {
        var http = new ReplayHttpClient();
        http.failure = failure;
        var thrown =
                org.assertj.core.api.Assertions.catchThrowableOfType(
                        ForgejoException.class,
                        () ->
                                new ForgejoClient(BASE, new Http(http, HttpObserver.NONE))
                                        .withRetry(Retry.NONE)
                                        .user(TOKEN));
        assertThat(thrown).as("%s fails the call", failure.getClass()).isNotNull();
        assertThat(thrown.getMessage())
                .as("the message holds nothing of the transport's")
                .doesNotContain("broken-transport-detail");
        assertThat(thrown.status()).as("nothing answered").isZero();
        return thrown.delivery();
    }

    // Prevents a write that may have reached the forge from being sent twice, and one that never
    // left from being given up.
    @Test
    void aFailureNamesWhetherTheRequestMayHaveBeenSent() {
        assertThat(deliveryOf(new ConnectException("broken-transport-detail")))
                .as("a connection never made sent nothing")
                .isEqualTo(Delivery.NOT_SENT);
        assertThat(deliveryOf(new HttpConnectTimeoutException("broken-transport-detail")))
                .as("a connection that timed out sent nothing")
                .isEqualTo(Delivery.NOT_SENT);
        var wrapped = new IOException("broken-transport-detail");
        wrapped.initCause(new ConnectException("broken-transport-detail"));
        assertThat(deliveryOf(wrapped))
                .as("a connection failure the JDK wraps sent nothing")
                .isEqualTo(Delivery.NOT_SENT);
        assertThat(deliveryOf(new HttpTimeoutException("broken-transport-detail")))
                .as("a timeout waiting for the answer may have reached the forge")
                .isEqualTo(Delivery.SENT_UNANSWERED);
        assertThat(deliveryOf(new IOException("broken-transport-detail")))
                .as("a reset may have reached the forge")
                .isEqualTo(Delivery.SENT_UNANSWERED);
        assertThat(deliveryOf(new InterruptedException("broken-transport-detail")))
                .as("an interrupt may have reached the forge")
                .isEqualTo(Delivery.SENT_UNANSWERED);
        assertThat(Thread.interrupted()).as("the interrupt stays set for the caller").isTrue();
    }

    // Prevents an undecodable answer to a write from being taken for one that never arrived.
    @Test
    void anAnswerNamesThatItWasAnswered() {
        var http = new ReplayHttpClient().answer(200, Map.of(), "not json");
        assertThatExceptionOfType(ForgejoException.class)
                .as("an undecodable answer came back")
                .isThrownBy(
                        () ->
                                new ForgejoClient(BASE, new Http(http, HttpObserver.NONE))
                                        .withRetry(Retry.NONE)
                                        .user(TOKEN))
                .satisfies(
                        ex ->
                                assertThat(ex.delivery())
                                        .as("it was answered")
                                        .isEqualTo(Delivery.ANSWERED));
        assertThat(failure(403, Map.of()).delivery())
                .as("a refusal was answered")
                .isEqualTo(Delivery.ANSWERED);
    }

    // Prevents a caller from stopping early, or asking for a page that does not exist.
    @Test
    void aPageSaysWhetherAnotherFollows() {
        String one = "[{\"id\":1}]";
        String next = "<https://example.org/api/v1/user/keys?page=2>; rel=\"next\"";
        String last = "<https://example.org/api/v1/user/keys?page=1>; rel=\"first\"";
        record Case(String why, Map<String, List<String>> headers, boolean more) {}
        for (Case c :
                List.of(
                        new Case("a next link", Map.of("link", List.of(next)), true),
                        new Case("a link without next", Map.of("link", List.of(last)), false),
                        new Case("more counted", Map.of("x-total-count", List.of("2")), true),
                        new Case("all counted", Map.of("x-total-count", List.of("1")), false),
                        new Case("more said", Map.of("x-hasmore", List.of("true")), true),
                        new Case(
                                "no more said on a full page",
                                Map.of("x-hasmore", List.of("false")),
                                false),
                        new Case(
                                "an unreadable count on a full page",
                                Map.of("x-total-count", List.of("abc")),
                                true),
                        new Case("a full page and nothing else", Map.of(), true))) {
            var http = new ReplayHttpClient().answer(200, c.headers(), one);
            var page =
                    new ForgejoClient(BASE, new Http(http, HttpObserver.NONE))
                            .withRetry(Retry.NONE)
                            .ownKeys(TOKEN, 1, 1);
            assertThat(page.more()).as(c.why()).isEqualTo(c.more());
            assertThat(page.items()).as("the page keeps its item").hasSize(1);
        }
        var shortPage = new ReplayHttpClient().answer(200, Map.of(), one);
        assertThat(
                        new ForgejoClient(BASE, new Http(shortPage, HttpObserver.NONE))
                                .withRetry(Retry.NONE)
                                .ownKeys(TOKEN, 1, 2)
                                .more())
                .as("a short page and nothing else is the last one")
                .isFalse();
    }

    // Prevents a list cut short where Forgejo sends no paging header: a caller reading on while
    // more follows reaches every item and stops on a short or empty page.
    @Test
    void aListWithoutPagingHeadersIsReadToItsEnd() {
        var http =
                new ReplayHttpClient()
                        .answer(200, Map.of(), keys(30, 1))
                        .answer(200, Map.of(), keys(10, 31));
        var client =
                new ForgejoClient(BASE, new Http(http, HttpObserver.NONE)).withRetry(Retry.NONE);
        int read = 0;
        int page = 1;
        for (boolean more = true; more; page++) {
            var keys = client.ownKeys(TOKEN, page, 30);
            read += keys.items().size();
            more = keys.more();
        }
        assertThat(read).as("every key of the two pages").isEqualTo(40);
        assertThat(http.requests).as("the short page ends the list").hasSize(2);
    }

    // Prevents a list that ends on a full page from being cut or read forever: the empty page
    // after it ends it, for one request more.
    @Test
    void aListEndingOnAFullPageEndsOnTheEmptyOneAfter() {
        var http =
                new ReplayHttpClient()
                        .answer(200, Map.of(), keys(30, 1))
                        .answer(200, Map.of(), keys(30, 31))
                        .answer(200, Map.of(), "[]");
        var client =
                new ForgejoClient(BASE, new Http(http, HttpObserver.NONE)).withRetry(Retry.NONE);
        int read = 0;
        int page = 1;
        for (boolean more = true; more; page++) {
            var keys = client.ownKeys(TOKEN, page, 30);
            read += keys.items().size();
            more = keys.more();
        }
        assertThat(read).as("every key of the two full pages").isEqualTo(60);
        assertThat(http.requests).as("one request more for the empty page").hasSize(3);
    }

    private static String keys(int count, int first) {
        var keys = new ArrayList<String>();
        for (int id = first; id < first + count; id++) keys.add("{\"id\":" + id + "}");
        return "[" + String.join(",", keys) + "]";
    }

    // Prevents a run list's own count from being lost where it has no headers.
    @Test
    void aRunListCountsItsOwnEnd() {
        var more =
                new ReplayHttpClient()
                        .answer(200, Map.of(), "{\"total_count\":2,\"workflow_runs\":[]}");
        assertThat(
                        new ForgejoClient(BASE, new Http(more, HttpObserver.NONE))
                                .withRetry(Retry.NONE)
                                .runs(TOKEN, "o", "r", "abc", 1, 1)
                                .more())
                .as("two runs at one per page continue")
                .isTrue();
        var whole =
                new ReplayHttpClient()
                        .answer(200, Map.of(), "{\"total_count\":1,\"workflow_runs\":[]}");
        assertThat(
                        new ForgejoClient(BASE, new Http(whole, HttpObserver.NONE))
                                .withRetry(Retry.NONE)
                                .runs(TOKEN, "o", "r", "abc", 1, 1)
                                .more())
                .as("one run at one per page ends")
                .isFalse();
        var uncounted =
                new ReplayHttpClient().answer(200, Map.of(), "{\"workflow_runs\":[{\"id\":1}]}");
        assertThat(
                        new ForgejoClient(BASE, new Http(uncounted, HttpObserver.NONE))
                                .withRetry(Retry.NONE)
                                .runs(TOKEN, "o", "r", "abc", 1, 1)
                                .more())
                .as("a full page of runs without a count or a header may continue")
                .isTrue();
        var shortRuns =
                new ReplayHttpClient().answer(200, Map.of(), "{\"workflow_runs\":[{\"id\":1}]}");
        assertThat(
                        new ForgejoClient(BASE, new Http(shortRuns, HttpObserver.NONE))
                                .withRetry(Retry.NONE)
                                .runs(TOKEN, "o", "r", "abc", 1, 2)
                                .more())
                .as("a short page of runs without a count or a header ends")
                .isFalse();
    }

    // Prevents a legal answer from being refused, since Forgejo names no maximum for a body or a
    // list it answers unpaged.
    @Test
    void aSuccessfulAnswerOfAnySizeIsRead() {
        int large = 24 * 1024 * 1024;
        String body = "[" + " ".repeat(large) + "]";
        var http = new ReplayHttpClient().answer(200, Map.of(), body);
        assertThat(
                        new ForgejoClient(BASE, new Http(http, HttpObserver.NONE))
                                .withRetry(Retry.NONE)
                                .ownKeys(TOKEN, 1, 1)
                                .items())
                .as("an answer over 16 MiB is read")
                .isEmpty();
        assertThat(http.delivered.getFirst()).as("to its end").isEqualTo(body.length());
    }

    // Prevents an oversized successful answer from consuming memory beyond the caller's bound.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aSuccessfulAnswerPastTheCallersBoundStopsReading(boolean withDeadline) {
        int bound = 32 * 1024 * 1024;
        String body = " ".repeat(33 * 1024 * 1024) + "[]";
        var http = new ReplayHttpClient().answer(200, Map.of(), body);
        var bounded =
                new ForgejoClient(BASE, new Http(http, HttpObserver.NONE))
                        .withRetry(Retry.NONE)
                        .withMostAnswerBytes(bound);
        var client = withDeadline ? bounded.within(Instant.MAX) : bounded;

        assertThatExceptionOfType(ForgejoException.class)
                .as("the successful answer exceeds the caller's bound")
                .isThrownBy(() -> client.ownKeys(TOKEN, 1, 1))
                .withMessage("Forgejo answer exceeds " + bound + " bytes: HTTP 200")
                .satisfies(
                        ex -> {
                            assertThat(ex.status()).as("the answer's status stays").isEqualTo(200);
                            assertThat(ex.delivery())
                                    .as("the request was answered")
                                    .isEqualTo(Delivery.ANSWERED);
                        });
        assertThat(http.delivered.getFirst())
                .as("reading stops at the buffer crossing the bound")
                .isLessThanOrEqualTo(bound + ReplayHttpClient.Chunks.SIZE);
    }

    // Prevents a byte bound from counting characters or refusing an answer exactly at the bound.
    @Test
    void anAnswerBoundCountsBytesAndLeavesOtherCopiesUnchanged() {
        String body = "[{\"id\":1,\"key\":\"€\"}]";
        int bytes = body.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
        var http = new ReplayHttpClient();
        for (int i = 0; i < 4; i++) {
            http.answer(200, Map.of(), body);
        }
        var original =
                new ForgejoClient(BASE, new Http(http, HttpObserver.NONE)).withRetry(Retry.NONE);
        var bounded = original.withMostAnswerBytes(bytes - 1);
        var exact = bounded.withMostAnswerBytes(bytes);
        var restored = bounded.withMostAnswerBytes(ForgejoClient.DEFAULT_MOST_ANSWER_BYTES);

        assertThat(exact.ownKeys(TOKEN, 1, 1).items())
                .as("exactly the byte bound is read")
                .hasSize(1);
        assertThat(original.ownKeys(TOKEN, 1, 1).items())
                .as("the original keeps its default")
                .hasSize(1);
        assertThat(restored.ownKeys(TOKEN, 1, 1).items())
                .as("the default is an accepted bound")
                .hasSize(1);
        assertThatExceptionOfType(ForgejoException.class)
                .as("changing a copy leaves the smaller bound intact")
                .isThrownBy(() -> bounded.ownKeys(TOKEN, 1, 1))
                .withMessage("Forgejo answer exceeds " + (bytes - 1) + " bytes: HTTP 200");
    }

    // Prevents a delete answer from bypassing the caller's successful-answer bound.
    @Test
    void aDeleteAnswerUsesTheCallersBound() {
        String body = " []";
        var http = new ReplayHttpClient().answer(200, Map.of(), body);
        var client =
                new ForgejoClient(BASE, new Http(http, HttpObserver.NONE))
                        .withRetry(Retry.NONE)
                        .withMostAnswerBytes(2);

        assertThatExceptionOfType(ForgejoException.class)
                .as("a delete also stops reading past the bound")
                .isThrownBy(() -> client.deleteIssueComment(TOKEN, "o", "r", 1))
                .withMessage("Forgejo answer exceeds 2 bytes: HTTP 200");
    }

    // Prevents an invalid bound from disabling the guard or overflowing an array size.
    @Test
    void anAnswerBoundOutsideTheArrayRangeIsRefused() {
        var client =
                new ForgejoClient(BASE, new Http(new ReplayHttpClient(), HttpObserver.NONE))
                        .withRetry(Retry.NONE);
        for (int bound : List.of(0, -1, ForgejoClient.DEFAULT_MOST_ANSWER_BYTES + 1)) {
            assertThatExceptionOfType(IllegalArgumentException.class)
                    .as("%s is outside the supported byte range", bound)
                    .isThrownBy(() -> client.withMostAnswerBytes(bound));
        }
    }

    // Prevents the successful-answer bound from losing the failure at the end of a log.
    @Test
    void aLogPastTheCallersAnswerBoundStillKeepsItsTail() {
        String end = "e".repeat(BoundedAnswer.LOG_TAIL_BYTES - 8) + "fin-mark";
        String body = "discarded" + end;
        var http = new ReplayHttpClient().answer(200, Map.of(), body);
        var read =
                new ForgejoClient(BASE, new Http(http, HttpObserver.NONE))
                        .withRetry(Retry.NONE)
                        .withMostAnswerBytes(32)
                        .jobLogs(TOKEN, "o", "r", 1);

        assertThat(http.delivered.getFirst())
                .as("the log is read to its end")
                .isEqualTo(body.length());
        assertThat(read.text()).as("its last mebibyte is kept").isEqualTo(end);
        assertThat(read.cut()).as("the discarded prefix is reported").isTrue();
    }

    // Prevents a long error page from being read like an answer, while its status still decides.
    @Test
    void anErrorAnswerOneByteOverItsBoundKeepsItsStatus() {
        String over = SECRET_BODY + " ".repeat(BoundedAnswer.ERROR_BYTES);
        var http = new ReplayHttpClient().answer(429, Map.of("retry-after", List.of("3")), over);
        assertThatExceptionOfType(ForgejoException.class)
                .as("one error answer past its bound")
                .isThrownBy(
                        () ->
                                new ForgejoClient(BASE, new Http(http, HttpObserver.NONE))
                                        .withRetry(Retry.NONE)
                                        .user(TOKEN))
                .withMessage(
                        "Forgejo answer exceeds "
                                + BoundedAnswer.ERROR_BYTES
                                + " bytes: HTTP 429, retry after 3 s")
                .satisfies(
                        ex -> {
                            assertThat(ex.status()).as("its status stays").isEqualTo(429);
                            assertThat(ex.rateLimited()).as("still a rate limit").isTrue();
                            assertThat(ex.delay(NOW))
                                    .as("still its delay")
                                    .isEqualTo(Duration.ofSeconds(3));
                        });
        assertThat(http.delivered.getFirst())
                .as("the reading stops at the buffer that crosses the bound")
                .isLessThanOrEqualTo(BoundedAnswer.ERROR_BYTES + ReplayHttpClient.Chunks.SIZE);

        String exact = "{\"message\":\"refused\"}";
        var within =
                new ReplayHttpClient()
                        .answer(
                                403,
                                Map.of(),
                                exact + " ".repeat(BoundedAnswer.ERROR_BYTES - exact.length()));
        assertThatExceptionOfType(ForgejoException.class)
                .as("an error answer exactly at its bound is read")
                .isThrownBy(
                        () ->
                                new ForgejoClient(BASE, new Http(within, HttpObserver.NONE))
                                        .withRetry(Retry.NONE)
                                        .user(TOKEN))
                .withMessage("Forgejo request failed: HTTP 403 (refused)");
    }

    // Prevents the reading from going on after its bound, which is what the bound is there to stop.
    @Test
    void theReadingStopsAtTheBufferThatCrossesTheBound() {
        int several = 3 * ReplayHttpClient.Chunks.SIZE;
        var error =
                new ReplayHttpClient()
                        .answer(403, Map.of(), " ".repeat(BoundedAnswer.ERROR_BYTES + several));
        assertThatExceptionOfType(ForgejoException.class)
                .as("an error answer several buffers past its bound")
                .isThrownBy(
                        () ->
                                new ForgejoClient(BASE, new Http(error, HttpObserver.NONE))
                                        .withRetry(Retry.NONE)
                                        .user(TOKEN));
        assertThat(error.delivered.getFirst())
                .as("an error answer stops at the crossing buffer")
                .isLessThanOrEqualTo(BoundedAnswer.ERROR_BYTES + ReplayHttpClient.Chunks.SIZE);
    }

    private static JobLog log(String text) {
        var http = new ReplayHttpClient().answer(200, Map.of(), text);
        return new ForgejoClient(BASE, new Http(http, HttpObserver.NONE))
                .withRetry(Retry.NONE)
                .jobLogs(TOKEN, "o", "r", 1);
    }

    // Prevents a build's failure at the end of a long log from being lost, or a whole log from
    // being called cut.
    @Test
    void aLongLogKeepsItsTailAndSaysItWasCut() {
        int tail = BoundedAnswer.LOG_TAIL_BYTES;
        String end = "e".repeat(tail - 8) + "fin-mark";
        var cut = log("dropped" + end);
        assertThat(cut.text().length()).as("exactly its last mebibyte").isEqualTo(tail);
        assertThat(cut.text()).as("the tail itself").isEqualTo(end);
        assertThat(cut.cut()).as("a log one over was cut").isTrue();
        var whole = log(end);
        assertThat(whole.text()).as("a log at the tail's size is whole").isEqualTo(end);
        assertThat(whole.cut()).as("and not cut").isFalse();
        var much = log("x".repeat(5 * tail) + end);
        assertThat(much.text()).as("past the buffer's compaction too").isEqualTo(end);
        assertThat(much.cut()).as("and cut").isTrue();
    }

    // Prevents a real build's long log from being refused, losing the failure at its end.
    @Test
    void aLogOfAnyLengthIsReadToItsEndKeepingItsTail() {
        String end = "e".repeat(BoundedAnswer.LOG_TAIL_BYTES - 8) + "fin-mark";
        String text = "x".repeat(96 * 1024 * 1024) + end;
        var http = new ReplayHttpClient().answer(200, Map.of(), text);
        var read =
                new ForgejoClient(BASE, new Http(http, HttpObserver.NONE))
                        .withRetry(Retry.NONE)
                        .jobLogs(TOKEN, "o", "r", 1);
        assertThat(http.delivered.getFirst()).as("the whole log was read").isEqualTo(text.length());
        assertThat(read.text()).as("its last mebibyte").isEqualTo(end);
        assertThat(read.cut()).as("and it says it was longer").isTrue();
    }

    private static ForgejoException refused(int status, String body) {
        var http = new ReplayHttpClient().answer(status, Map.of(), body);
        var thrown =
                org.assertj.core.api.Assertions.catchThrowableOfType(
                        ForgejoException.class,
                        () ->
                                new ForgejoClient(BASE, new Http(http, HttpObserver.NONE))
                                        .withRetry(Retry.NONE)
                                        .user(TOKEN));
        assertThat(thrown).as("a status of %s is a failure", status).isNotNull();
        return thrown;
    }

    // Prevents a person from losing Forgejo's own words on a refusal.
    @Test
    void aRefusalCarriesForgejosOwnWords() {
        var refused =
                refused(
                        404,
                        "{\"message\":\"GetUserByName\",\"url\":\"http://localhost:3000/api/swagger\","
                                + "\"errors\":[\"user redirect does not exist [name: nobody]\"]}");
        assertThat(refused.forgeMessage())
                .as("Forgejo's message word for word")
                .isEqualTo("GetUserByName");
        assertThat(refused.forgeDetails())
                .as("each entry of Forgejo's errors")
                .containsExactly("user redirect does not exist [name: nobody]");
        assertThat(refused.requestId()).as("Forgejo sends no request id").isNull();
    }

    // Prevents the request's token, which Forgejo echoes in a refusal, from reaching a person.
    @Test
    void forgejosWordsNeverCarryTheRequestsToken() {
        var refused =
                refused(
                        401,
                        "{\"message\":\"task with token \\\""
                                + TOKEN
                                + "\\\": resource does not exist\",\"errors\":[\"token "
                                + TOKEN
                                + "\"]}");
        assertThat(refused.forgeMessage())
                .as("Forgejo's message without the token")
                .isEqualTo("task with token \"***\": resource does not exist");
        assertThat(refused.forgeDetails())
                .as("the details without the token")
                .containsExactly("token ***");
    }

    // Prevents the client's own fallback wording from passing as Forgejo's words.
    @Test
    void theClientsOwnWordsAreNeverForgejos() {
        var page = refused(502, "<html>" + SECRET_BODY + "</html>");
        assertThat(page.getMessage())
                .as("the client's fallback")
                .isEqualTo("Forgejo request failed: HTTP 502 (an HTML page)");
        assertThat(page.forgeMessage()).as("no forge message for a page").isNull();
        assertThat(page.forgeDetails()).as("no details for a page").isEmpty();
        var silent = refused(404, "{\"url\":\"x\"}");
        assertThat(silent.forgeMessage()).as("no message in the answer").isNull();
        assertThat(silent.forgeDetails()).as("no errors in the answer").isEmpty();
    }

    // Prevents a blank message from passing as Forgejo's words and hiding the client's own.
    @Test
    void aBlankMessageIsNoMessageOfForgejos() {
        var blank = refused(422, "{\"message\":\"\",\"errors\":[{\"code\":1},\"kept\"]}");
        assertThat(blank.forgeMessage()).as("a blank message is none").isNull();
        assertThat(blank.getMessage())
                .as("the client's fallback")
                .isEqualTo("Forgejo request failed: HTTP 422");
        assertThat(blank.forgeDetails()).as("only an entry with words").containsExactly("kept");
    }
}
