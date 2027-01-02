package org.fuin.porelo.forge.github;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import com.fasterxml.jackson.databind.ObjectMapper;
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
import org.fuin.porelo.forge.github.replay.ReplayHttpClient;
import org.fuin.porelo.forge.http.Http;
import org.fuin.porelo.forge.http.HttpObserver;
import org.fuin.porelo.forge.http.Retry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class GitHubAnswersTest {
    private static final URI BASE = URI.create("https://example.org/");
    private static final String TOKEN = "synthetic-access-token";
    private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");
    private static final Duration WAIT = Duration.ofMinutes(3);
    private static final String SECRET_BODY = "unsafe-answer-content";

    private static GitHubException failure(int status, Map<String, List<String>> headers) {
        var http = new ChunkedTransport(status, headers, "{\"message\":\"refused\"}");
        var thrown =
                org.assertj.core.api.Assertions.catchThrowableOfType(
                        GitHubException.class,
                        () ->
                                new GitHubClient(BASE, new Http(http, HttpObserver.NONE))
                                        .withRetry(Retry.NONE)
                                        .ownKeys(TOKEN, 1, 1));
        assertThat(thrown).as("a status of %s is a failure", status).isNotNull();
        return thrown;
    }

    private static HttpHeaders headers(String name, String value) {
        return HttpHeaders.of(Map.of(name, List.of(value)), (key, values) -> true);
    }

    // Prevents waiting on a refusal forever, or giving up on a limit that only asks for a wait.
    @Test
    void aRateLimitIsToldFromARefusalAndGivesTheDelay() {
        String reset = String.valueOf(NOW.plusSeconds(3600).getEpochSecond());
        var exhausted =
                failure(
                        403,
                        Map.of(
                                "x-ratelimit-remaining",
                                List.of("0"),
                                "x-ratelimit-reset",
                                List.of(reset)));
        assertThat(exhausted.rateLimited()).as("a 403 with nothing remaining is a limit").isTrue();
        assertThat(exhausted.delay(NOW))
                .as("the delay runs up to that reset")
                .isEqualTo(Duration.ofHours(1));
        assertThat(failure(403, Map.of()).rateLimited())
                .as("the same 403 without the headers is a missing permission")
                .isFalse();
        assertThat(failure(403, Map.of()).delay()).as("a refusal gives no delay").isNull();
        assertThat(failure(403, Map.of("x-ratelimit-remaining", List.of("5"))).rateLimited())
                .as("requests remaining make a 403 a refusal")
                .isFalse();
        assertThat(failure(403, Map.of("retry-after", List.of("7"))).delay(NOW))
                .as("a 403 asking for a wait is a limit")
                .isEqualTo(Duration.ofSeconds(7));
        assertThat(failure(429, Map.of()).delay(NOW))
                .as("a 429 saying nothing waits one minute")
                .isEqualTo(Duration.ofMinutes(1));
        assertThat(failure(404, Map.of("x-ratelimit-remaining", List.of("0"))).rateLimited())
                .as("only 403 and 429 can be limits")
                .isFalse();
        var named =
                new ChunkedTransport(
                        403,
                        Map.of(),
                        "{\"message\":\"You have exceeded a secondary Rate Limit\"}");
        assertThatExceptionOfType(GitHubException.class)
                .as("a message naming a rate limit")
                .isThrownBy(
                        () ->
                                new GitHubClient(BASE, new Http(named, HttpObserver.NONE))
                                        .withRetry(Retry.NONE)
                                        .ownKeys(TOKEN, 1, 1))
                .satisfies(ex -> assertThat(ex.rateLimited()).as("makes it a limit").isTrue());
    }

    // Prevents a caller from taking the client's own minute for a wait GitHub named, so its pause
    // never grows.
    @Test
    void onlyAWaitGitHubNamedIsTheNamedDelay() {
        var unnamed =
                limited(
                        Map.of(
                                "x-ratelimit-remaining",
                                List.of("4000"),
                                "x-ratelimit-reset",
                                RESET));
        assertThat(unnamed.delay(NOW)).as("the client's minute").isEqualTo(Duration.ofMinutes(1));
        assertThat(unnamed.namedDelay(NOW)).as("GitHub named no wait").isNull();
        assertThat(unnamed.namedDelay()).as("nor does the public method give one").isNull();

        var equal = limited(Map.of("retry-after", List.of("60")));
        assertThat(equal.delay(NOW)).as("the wait asked").isEqualTo(Duration.ofSeconds(60));
        assertThat(equal.namedDelay(NOW))
                .as("the same wait, told as GitHub's though it equals the default")
                .isEqualTo(Duration.ofSeconds(60));

        var spent =
                limited(Map.of("x-ratelimit-remaining", List.of("0"), "x-ratelimit-reset", RESET));
        assertThat(spent.namedDelay(NOW))
                .as("with no request left, GitHub names the time until the reset")
                .isEqualTo(Duration.ofHours(1))
                .isEqualTo(spent.delay(NOW));
        assertThat(limited(Map.of("x-ratelimit-reset", RESET)).namedDelay(NOW))
                .as("a reset that does not say how many requests are left is a wait too")
                .isEqualTo(Duration.ofHours(1));
        assertThat(failure(404, Map.of("retry-after", List.of("7"))).namedDelay(NOW))
                .as("a failure that is no rate limit names none")
                .isNull();
    }

    private static final List<String> RESET =
            List.of(String.valueOf(NOW.plusSeconds(3600).getEpochSecond()));

    private static GitHubException limited(Map<String, List<String>> headers) {
        var http =
                new ChunkedTransport(
                        403,
                        headers,
                        "{\"message\":\"You have exceeded a secondary rate limit.\"}");
        return org.assertj.core.api.Assertions.catchThrowableOfType(
                GitHubException.class,
                () ->
                        new GitHubClient(BASE, new Http(http, HttpObserver.NONE))
                                .withRetry(Retry.NONE)
                                .ownKeys(TOKEN, 1, 1));
    }

    // Prevents a refusal for a missing right from leaving the person unable to name the right.
    @Test
    void aRefusalNamesThePermissionsGitHubWouldAccept() {
        var named = failure(403, Map.of("x-accepted-github-permissions", List.of("issues=write")));
        assertThat(named.acceptedPermissions())
                .as("GitHub's header reaches the caller")
                .isEqualTo("issues=write");
        assertThat(failure(403, Map.of()).acceptedPermissions())
                .as("a refusal without the header names none")
                .isNull();
        assertThat(
                        failure(
                                        403,
                                        Map.of(
                                                "x-accepted-github-permissions",
                                                List.of(SECRET_BODY + " " + TOKEN)))
                                .acceptedPermissions())
                .as("a header that is no list of permissions is not passed on")
                .isNull();
    }

    // Prevents GraphQL's rate limit, answered with a 200, from reading as an ordinary failure.
    @Test
    void aRateLimitedGraphQlAnswerIsARateLimit() {
        var limited =
                new ChunkedTransport(
                        200,
                        Map.of(),
                        "{\"errors\":[{\"type\":\"RATE_LIMITED\",\"message\":\"limited\"}]}");
        assertThatExceptionOfType(GitHubException.class)
                .as("GraphQL's limit")
                .isThrownBy(
                        () ->
                                new GitHubClient(BASE, new Http(limited, HttpObserver.NONE))
                                        .withRetry(Retry.NONE)
                                        .graphQl(
                                                TOKEN,
                                                java.util.Map.of("query", "q"),
                                                Object.class))
                .satisfies(ex -> assertThat(ex.rateLimited()).as("is a limit").isTrue());
        var tooQuickly =
                new ChunkedTransport(
                        200,
                        Map.of(),
                        "{\"errors\":[{\"type\":\"UNPROCESSABLE\",\"path\":[\"addComment\"],"
                                + "\"message\":\"was submitted too quickly\"}]}");
        assertThatExceptionOfType(GitHubException.class)
                .as("one mutation past the limit on new content a minute")
                .isThrownBy(
                        () ->
                                new GitHubClient(BASE, new Http(tooQuickly, HttpObserver.NONE))
                                        .withRetry(Retry.NONE)
                                        .graphQl(
                                                TOKEN,
                                                java.util.Map.of("query", "q"),
                                                Object.class))
                .satisfies(
                        ex ->
                                assertThat(ex.rateLimited())
                                        .as("submitted too quickly is a limit")
                                        .isTrue());
        var other =
                new ChunkedTransport(
                        200, Map.of(), "{\"errors\":[{\"type\":\"OTHER\",\"message\":\"no\"}]}");
        assertThatExceptionOfType(GitHubException.class)
                .as("another GraphQL failure")
                .isThrownBy(
                        () ->
                                new GitHubClient(BASE, new Http(other, HttpObserver.NONE))
                                        .withRetry(Retry.NONE)
                                        .graphQl(
                                                TOKEN,
                                                java.util.Map.of("query", "q"),
                                                Object.class))
                .satisfies(ex -> assertThat(ex.rateLimited()).as("is not").isFalse());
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
        var remaining =
                HttpHeaders.of(
                        Map.of(
                                "x-ratelimit-remaining",
                                List.of("4900"),
                                "x-ratelimit-reset",
                                List.of(String.valueOf(NOW.plusSeconds(3000).getEpochSecond()))),
                        (key, values) -> true);
        assertThat(RateLimit.delay(RateLimit.read(remaining, NOW), NOW, WAIT))
                .as("requests remaining: a secondary limit, the caller's wait, not the reset")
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
        var http = new ChunkedTransport(failure);
        var thrown =
                org.assertj.core.api.Assertions.catchThrowableOfType(
                        GitHubException.class,
                        () ->
                                new GitHubClient(BASE, new Http(http, HttpObserver.NONE))
                                        .withRetry(Retry.NONE)
                                        .ownKeys(TOKEN, 1, 1));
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

    // Prevents an undecodable answer from being taken for one that never arrived, which a caller
    // would retry or blame on its own side instead of on what GitHub answered.
    @Test
    void anAnswerNamesThatItWasAnswered() {
        var http = new ChunkedTransport(203, Map.of(), "not json");
        assertThatExceptionOfType(GitHubException.class)
                .as("an undecodable answer came back")
                .isThrownBy(
                        () ->
                                new GitHubClient(BASE, new Http(http, HttpObserver.NONE))
                                        .withRetry(Retry.NONE)
                                        .ownKeys(TOKEN, 1, 1))
                .satisfies(
                        ex -> {
                            assertThat(ex.delivery())
                                    .as("it was answered")
                                    .isEqualTo(Delivery.ANSWERED);
                            assertThat(ex.status())
                                    .as("it carries the status GitHub answered with")
                                    .isEqualTo(203);
                        });
        assertThat(failure(403, Map.of()).delivery())
                .as("a refusal was answered")
                .isEqualTo(Delivery.ANSWERED);
    }

    // Prevents a GraphQL write whose answer does not decode from being sent again.
    @Test
    void anUndecodableGraphQlAnswerNamesThatItWasAnswered() {
        var http = new ChunkedTransport(203, Map.of(), "{\"data\":{}}");
        assertThatExceptionOfType(GitHubException.class)
                .as("valid JSON that is not the record asked for")
                .isThrownBy(
                        () ->
                                new GitHubClient(BASE, new Http(http, HttpObserver.NONE))
                                        .withRetry(Retry.NONE)
                                        .graphQl(TOKEN, Map.of("query", "q"), Integer.class))
                .satisfies(
                        ex -> {
                            assertThat(ex.delivery())
                                    .as("it was answered")
                                    .isEqualTo(Delivery.ANSWERED);
                            assertThat(ex.status())
                                    .as("it carries the status GitHub answered with")
                                    .isEqualTo(203);
                        });
    }

    // Prevents an undecodable answer to a read with a tag from being taken for one never sent.
    @Test
    void anUndecodableConditionalAnswerNamesItsStatus() {
        var http = new ChunkedTransport(203, Map.of(), "{\"broken\"");
        assertThatExceptionOfType(GitHubException.class)
                .as("broken JSON came back")
                .isThrownBy(
                        () ->
                                new GitHubClient(BASE, new Http(http, HttpObserver.NONE))
                                        .withRetry(Retry.NONE)
                                        .issuesIfChanged(
                                                TOKEN, "o", "r", null, null, null, 1, 10, null))
                .satisfies(
                        ex -> {
                            assertThat(ex.delivery())
                                    .as("it was answered")
                                    .isEqualTo(Delivery.ANSWERED);
                            assertThat(ex.status())
                                    .as("it carries the status GitHub answered with")
                                    .isEqualTo(203);
                        });
    }

    // Prevents a project's items that cannot be read from being blamed on another status.
    @Test
    void unreadableProjectItemsNameTheirStatus() {
        var http = new ChunkedTransport(203, Map.of(), "{}");
        assertThatExceptionOfType(GitHubException.class)
                .as("an object where the items' list belongs")
                .isThrownBy(
                        () ->
                                new GitHubClient(BASE, new Http(http, HttpObserver.NONE))
                                        .withRetry(Retry.NONE)
                                        .projectItemsIfChanged(TOKEN, "o", 1, null, 10, null))
                .satisfies(
                        ex -> {
                            assertThat(ex.delivery())
                                    .as("it was answered")
                                    .isEqualTo(Delivery.ANSWERED);
                            assertThat(ex.status())
                                    .as("it carries the status GitHub answered with")
                                    .isEqualTo(203);
                        });
    }

    // Prevents a caller from stopping early, or asking for a page that does not exist.
    @Test
    void aPageSaysWhetherAnotherFollows() {
        String one = "[{\"id\":1,\"key\":\"k\",\"created_at\":\"2026-01-01T00:00:00Z\"}]";
        String next = "<https://example.org/user/keys?page=2>; rel=\"next\", <x>; rel=\"last\"";
        var linked = new ChunkedTransport(200, Map.of("link", List.of(next)), one);
        assertThat(
                        new GitHubClient(BASE, new Http(linked, HttpObserver.NONE))
                                .withRetry(Retry.NONE)
                                .userKeys("octocat", 1, 1)
                                .more())
                .as("a next link continues")
                .isTrue();
        String last = "<https://example.org/user/keys?page=1>; rel=\"first\"";
        var ended = new ChunkedTransport(200, Map.of("link", List.of(last)), one);
        assertThat(
                        new GitHubClient(BASE, new Http(ended, HttpObserver.NONE))
                                .withRetry(Retry.NONE)
                                .userKeys("octocat", 2, 1)
                                .more())
                .as("a link without next ends")
                .isFalse();
        var full = new ChunkedTransport(200, Map.of(), one);
        assertThat(
                        new GitHubClient(BASE, new Http(full, HttpObserver.NONE))
                                .withRetry(Retry.NONE)
                                .userKeys("octocat", 1, 1)
                                .more())
                .as("a full page without a next link is the last")
                .isFalse();
    }

    // Prevents a run list's own count from being lost where it has no link.
    @Test
    void anEnvelopeCountsItsOwnEnd() {
        var more = new ChunkedTransport(200, Map.of(), "{\"total_count\":2,\"workflow_runs\":[]}");
        assertThat(
                        new GitHubClient(BASE, new Http(more, HttpObserver.NONE))
                                .withRetry(Retry.NONE)
                                .runs(TOKEN, "o", "r", "abc", 1, 1)
                                .more())
                .as("two runs at one per page continue")
                .isTrue();
        var whole = new ChunkedTransport(200, Map.of(), "{\"total_count\":1,\"workflow_runs\":[]}");
        assertThat(
                        new GitHubClient(BASE, new Http(whole, HttpObserver.NONE))
                                .withRetry(Retry.NONE)
                                .runs(TOKEN, "o", "r", "abc", 1, 1)
                                .more())
                .as("one run at one per page ends")
                .isFalse();
    }

    // Prevents a legal answer from being refused: GitHub names no maximum for a commit message, a
    // diff hunk or a project's text value, which many answers carry.
    @Test
    void aSuccessfulAnswerOfAnySizeIsRead() {
        int large = 24 * 1024 * 1024;
        String body = "[" + " ".repeat(large) + "]";
        var http = new ChunkedTransport(200, Map.of(), body);
        assertThat(
                        new GitHubClient(BASE, new Http(http, HttpObserver.NONE))
                                .withRetry(Retry.NONE)
                                .ownKeys(TOKEN, 1, 1)
                                .items())
                .as("an answer over 16 MiB is read")
                .isEmpty();
        assertThat(http.delivered).as("to its end").isEqualTo(body.length());
    }

    // Prevents an oversized successful answer from consuming memory beyond the caller's bound.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aSuccessfulAnswerPastTheCallersBoundStopsReading(boolean withDeadline) {
        int bound = 32 * 1024 * 1024;
        String body = " ".repeat(33 * 1024 * 1024) + "[]";
        var http = new ChunkedTransport(200, Map.of(), body);
        var bounded =
                new GitHubClient(BASE, new Http(http, HttpObserver.NONE))
                        .withRetry(Retry.NONE)
                        .withMostAnswerBytes(bound);
        var client = withDeadline ? bounded.within(Instant.MAX) : bounded;

        assertThatExceptionOfType(GitHubException.class)
                .as("the successful answer exceeds the caller's bound")
                .isThrownBy(() -> client.ownKeys(TOKEN, 1, 1))
                .withMessage("GitHub answer exceeds " + bound + " bytes: HTTP 200")
                .satisfies(
                        ex -> {
                            assertThat(ex.status()).as("the answer's status stays").isEqualTo(200);
                            assertThat(ex.delivery())
                                    .as("the request was answered")
                                    .isEqualTo(Delivery.ANSWERED);
                        });
        assertThat(http.delivered)
                .as("reading stops at the buffer crossing the bound")
                .isLessThanOrEqualTo(bound + ChunkedTransport.SIZE);
    }

    // Prevents a byte bound from counting characters or refusing an answer exactly at the bound.
    @Test
    void anAnswerBoundCountsBytesAndLeavesOtherCopiesUnchanged() {
        String body =
                "[{\"id\":1,\"key\":\"€\",\"url\":\"https://example.org/key/1\",\"title\":\"key\","
                        + "\"created_at\":\""
                        + NOW
                        + "\",\"verified\":true,\"read_only\":false}]";
        int bytes = body.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
        var http = new ReplayHttpClient();
        for (int i = 0; i < 4; i++) {
            http.answer(200, Map.of(), body);
        }
        var original =
                new GitHubClient(BASE, new Http(http, HttpObserver.NONE)).withRetry(Retry.NONE);
        var bounded = original.withMostAnswerBytes(bytes - 1);
        var exact = bounded.withMostAnswerBytes(bytes);
        var restored = bounded.withMostAnswerBytes(GitHubClient.DEFAULT_MOST_ANSWER_BYTES);

        assertThat(exact.ownKeys(TOKEN, 1, 1).items())
                .as("exactly the byte bound is read")
                .hasSize(1);
        assertThat(original.ownKeys(TOKEN, 1, 1).items())
                .as("the original keeps its default")
                .hasSize(1);
        assertThat(restored.ownKeys(TOKEN, 1, 1).items())
                .as("the default is an accepted bound")
                .hasSize(1);
        assertThatExceptionOfType(GitHubException.class)
                .as("changing a copy leaves the smaller bound intact")
                .isThrownBy(() -> bounded.ownKeys(TOKEN, 1, 1))
                .withMessage("GitHub answer exceeds " + (bytes - 1) + " bytes: HTTP 200");
    }

    // Prevents a delete answer from bypassing the caller's successful-answer bound.
    @Test
    void aDeleteAnswerUsesTheCallersBound() {
        String body = " []";
        var http = new ChunkedTransport(200, Map.of(), body);
        var client =
                new GitHubClient(BASE, new Http(http, HttpObserver.NONE))
                        .withRetry(Retry.NONE)
                        .withMostAnswerBytes(2);

        assertThatExceptionOfType(GitHubException.class)
                .as("a delete also stops reading past the bound")
                .isThrownBy(() -> client.deleteIssueComment(TOKEN, "o", "r", 1))
                .withMessage("GitHub answer exceeds 2 bytes: HTTP 200");
    }

    // Prevents a conditional read from bypassing the caller's successful-answer bound.
    @Test
    void aConditionalAnswerUsesTheCallersBound() {
        var http = new ChunkedTransport(200, Map.of(), " []");
        var client =
                new GitHubClient(BASE, new Http(http, HttpObserver.NONE))
                        .withRetry(Retry.NONE)
                        .withMostAnswerBytes(2);

        assertThatExceptionOfType(GitHubException.class)
                .as("a conditional read also stops reading past the bound")
                .isThrownBy(
                        () ->
                                client.issuesIfChanged(
                                        TOKEN, "o", "r", null, null, null, 1, 10, null))
                .withMessage("GitHub answer exceeds 2 bytes: HTTP 200");
    }

    // Prevents an invalid bound from disabling the guard or overflowing an array size.
    @Test
    void anAnswerBoundOutsideTheArrayRangeIsRefused() {
        var client =
                new GitHubClient(
                                BASE,
                                new Http(
                                        new ChunkedTransport(200, Map.of(), "[]"),
                                        HttpObserver.NONE))
                        .withRetry(Retry.NONE);
        for (int bound : List.of(0, -1, GitHubClient.DEFAULT_MOST_ANSWER_BYTES + 1)) {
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
        var http = new ChunkedTransport(200, Map.of(), body);
        var read =
                new GitHubClient(BASE, new Http(http, HttpObserver.NONE))
                        .withRetry(Retry.NONE)
                        .withMostAnswerBytes(32)
                        .jobLogs(TOKEN, "o", "r", 1);

        assertThat(http.delivered).as("the log is read to its end").isEqualTo(body.length());
        assertThat(read.text()).as("its last mebibyte is kept").isEqualTo(end);
        assertThat(read.cut()).as("the discarded prefix is reported").isTrue();
    }

    // Prevents the GraphQL wrapper from reading past the caller's answer bound.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aGraphQlAnswerPastTheCallersBoundStopsReading(boolean withDeadline) {
        int bound = 32 * 1024 * 1024;
        String body = " ".repeat(33 * 1024 * 1024) + "[]";
        var http = new ChunkedTransport(200, Map.of(), body);
        var bounded =
                new GitHubGraphQl(BASE, new Http(http, HttpObserver.NONE))
                        .withRetry(Retry.NONE)
                        .withMostAnswerBytes(bound);
        var client = withDeadline ? bounded.within(Instant.MAX) : bounded;

        assertThatExceptionOfType(GitHubException.class)
                .as("GraphQL uses the same successful-answer bound")
                .isThrownBy(() -> client.reviewThreads(TOKEN, "o", "r", 1, null))
                .withMessage("GitHub answer exceeds " + bound + " bytes: HTTP 200")
                .satisfies(
                        ex -> {
                            assertThat(ex.status()).as("the answer's status stays").isEqualTo(200);
                            assertThat(ex.delivery())
                                    .as("the request was answered")
                                    .isEqualTo(Delivery.ANSWERED);
                        });
        assertThat(http.delivered)
                .as("reading stops at the buffer crossing the bound")
                .isLessThanOrEqualTo(bound + ChunkedTransport.SIZE);
    }

    // Prevents the GraphQL wrapper from accepting a bound the REST client refuses.
    @Test
    void aGraphQlAnswerBoundOutsideTheArrayRangeIsRefused() {
        var client =
                new GitHubGraphQl(
                                BASE,
                                new Http(
                                        new ChunkedTransport(200, Map.of(), "[]"),
                                        HttpObserver.NONE))
                        .withRetry(Retry.NONE);
        for (int bound : List.of(0, -1, GitHubClient.DEFAULT_MOST_ANSWER_BYTES + 1)) {
            assertThatExceptionOfType(IllegalArgumentException.class)
                    .as("%s is outside the supported byte range", bound)
                    .isThrownBy(() -> client.withMostAnswerBytes(bound));
        }
    }

    // Prevents changing a GraphQL answer bound from extending a caller's deadline.
    @Test
    void changingTheGraphQlAnswerBoundKeepsTheDeadline() {
        var http = new ChunkedTransport(200, Map.of(), "[]");
        GitHubThreads client =
                new GitHubGraphQl(BASE, new Http(http, HttpObserver.NONE))
                        .withRetry(Retry.NONE)
                        .within(Instant.MIN);

        assertThatExceptionOfType(GitHubException.class)
                .as("the passed deadline still prevents sending")
                .isThrownBy(
                        () ->
                                client.withMostAnswerBytes(32)
                                        .reviewThreads(TOKEN, "o", "r", 1, null))
                .satisfies(
                        ex ->
                                assertThat(ex.delivery())
                                        .as("nothing is sent")
                                        .isEqualTo(Delivery.NOT_SENT));
        assertThat(http.sent).as("the transport is never called").isEmpty();
    }

    // Prevents changing the answer bound through the project interface from extending a deadline.
    @Test
    void theProjectInterfaceKeepsTheDeadlineThroughTheAnswerBound() {
        var http = new ChunkedTransport(200, Map.of(), "[]");
        GitHubProjects client =
                new GitHubGraphQl(BASE, new Http(http, HttpObserver.NONE))
                        .withRetry(Retry.NONE)
                        .within(Instant.MIN);

        assertThatExceptionOfType(GitHubException.class)
                .as("the passed deadline still prevents sending")
                .isThrownBy(() -> client.withMostAnswerBytes(32).projectFields(TOKEN, "o", 1, null))
                .satisfies(
                        ex ->
                                assertThat(ex.delivery())
                                        .as("nothing is sent")
                                        .isEqualTo(Delivery.NOT_SENT));
        assertThat(http.sent).as("the transport is never called").isEmpty();
    }

    // Prevents a long error page from being read like an answer, while its status still decides.
    @Test
    void anErrorAnswerOneByteOverItsBoundKeepsItsStatus() {
        String over = SECRET_BODY + " ".repeat(BoundedAnswer.ERROR_BYTES);
        var http = new ChunkedTransport(429, Map.of("retry-after", List.of("3")), over);
        assertThatExceptionOfType(GitHubException.class)
                .as("one error answer past its bound")
                .isThrownBy(
                        () ->
                                new GitHubClient(BASE, new Http(http, HttpObserver.NONE))
                                        .withRetry(Retry.NONE)
                                        .ownKeys(TOKEN, 1, 1))
                .withMessage(
                        "GitHub answer exceeds "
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
        assertThat(http.delivered)
                .as("the reading stops at the buffer that crosses the bound")
                .isLessThanOrEqualTo(BoundedAnswer.ERROR_BYTES + ChunkedTransport.SIZE);

        String exact = "{\"message\":\"refused\"}";
        var within =
                new ChunkedTransport(
                        403,
                        Map.of(),
                        exact + " ".repeat(BoundedAnswer.ERROR_BYTES - exact.length()));
        assertThatExceptionOfType(GitHubException.class)
                .as("an error answer exactly at its bound is read")
                .isThrownBy(
                        () ->
                                new GitHubClient(BASE, new Http(within, HttpObserver.NONE))
                                        .withRetry(Retry.NONE)
                                        .ownKeys(TOKEN, 1, 1))
                .withMessage("GitHub request failed: HTTP 403 (refused)");
    }

    // Prevents the reading from going on after its bound, which is what the bound is there to stop.
    @Test
    void theReadingStopsAtTheBufferThatCrossesTheBound() {
        int several = 3 * ChunkedTransport.SIZE;
        var error =
                new ChunkedTransport(
                        403, Map.of(), " ".repeat(BoundedAnswer.ERROR_BYTES + several));
        assertThatExceptionOfType(GitHubException.class)
                .as("an error answer several buffers past its bound")
                .isThrownBy(
                        () ->
                                new GitHubClient(BASE, new Http(error, HttpObserver.NONE))
                                        .withRetry(Retry.NONE)
                                        .ownKeys(TOKEN, 1, 1));
        assertThat(error.delivered)
                .as("an error answer stops at the crossing buffer")
                .isLessThanOrEqualTo(BoundedAnswer.ERROR_BYTES + ChunkedTransport.SIZE);
    }

    private static JobLog log(String text) {
        var http = new ChunkedTransport(200, Map.of(), text);
        return new GitHubClient(BASE, new Http(http, HttpObserver.NONE))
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
        var http = new ChunkedTransport(200, Map.of(), text);
        var read =
                new GitHubClient(BASE, new Http(http, HttpObserver.NONE))
                        .withRetry(Retry.NONE)
                        .jobLogs(TOKEN, "o", "r", 1);
        assertThat(http.delivered).as("the whole log was read").isEqualTo(text.length());
        assertThat(read.text()).as("its last mebibyte").isEqualTo(end);
        assertThat(read.cut()).as("and it says it was longer").isTrue();
    }

    private static final String REQUEST_ID = "C0F4:3A2B:1234567:12345678:65A1B2C3";

    private static GitHubException refused(
            int status, Map<String, List<String>> headers, String body) {
        var http = new ChunkedTransport(status, headers, body);
        var thrown =
                org.assertj.core.api.Assertions.catchThrowableOfType(
                        GitHubException.class,
                        () ->
                                new GitHubClient(BASE, new Http(http, HttpObserver.NONE))
                                        .withRetry(Retry.NONE)
                                        .ownKeys(TOKEN, 1, 1));
        assertThat(thrown).as("a status of %s is a failure", status).isNotNull();
        return thrown;
    }

    private static GitHubException graphQlRefused(Map<String, List<String>> headers, String body) {
        var http = new ChunkedTransport(200, headers, body);
        var thrown =
                org.assertj.core.api.Assertions.catchThrowableOfType(
                        GitHubException.class,
                        () ->
                                new GitHubClient(BASE, new Http(http, HttpObserver.NONE))
                                        .withRetry(Retry.NONE)
                                        .graphQl(TOKEN, Map.of("query", "q"), Object.class));
        assertThat(thrown).as("GraphQL errors are a failure").isNotNull();
        return thrown;
    }

    // Prevents a person from losing GitHub's own words and the id its support traces a refusal by.
    @Test
    void aRefusalCarriesGitHubsRequestIdAndItsOwnWords() {
        var refused =
                refused(
                        422,
                        Map.of("x-github-request-id", List.of(REQUEST_ID)),
                        "{\"message\":\"Validation Failed\",\"errors\":["
                                + "{\"resource\":\"Issue\",\"field\":\"title\","
                                + "\"code\":\"missing_field\"},"
                                + "{\"resource\":\"Issue\",\"code\":\"custom\","
                                + "\"message\":\"title is too long\"},"
                                + "\"a plain entry\"]}");
        assertThat(refused.requestId()).as("GitHub's request id").isEqualTo(REQUEST_ID);
        assertThat(refused.forgeMessage())
                .as("GitHub's message word for word")
                .isEqualTo("Validation Failed");
        assertThat(refused.forgeDetails())
                .as("each error detail in GitHub's order")
                .containsExactly(
                        "resource=Issue, field=title, code=missing_field",
                        "title is too long",
                        "a plain entry");
    }

    // Prevents the request's token from reaching a person through GitHub echoing it back.
    @Test
    void gitHubsWordsNeverCarryTheRequestsToken() {
        var refused =
                refused(
                        401,
                        Map.of("x-github-request-id", List.of(TOKEN)),
                        "{\"message\":\"Bad credentials: "
                                + TOKEN
                                + "\",\"errors\":[{\"message\":\"token "
                                + TOKEN
                                + " is revoked\"},{\"resource\":\""
                                + TOKEN
                                + "\"}]}");
        assertThat(refused.forgeMessage())
                .as("GitHub's message without the token")
                .isEqualTo("Bad credentials: ***");
        assertThat(refused.forgeDetails())
                .as("the details without the token")
                .containsExactly("token *** is revoked", "resource=***");
        assertThat(refused.requestId()).as("a request id that holds the token").isNull();
        var graphQl =
                graphQlRefused(
                        Map.of(),
                        "{\"errors\":[{\"message\":\"no "
                                + TOKEN
                                + "\",\"path\":[\""
                                + TOKEN
                                + "\"]}]}");
        assertThat(graphQl.forgeMessage())
                .as("a GraphQL message without the token")
                .isEqualTo("no ***");
        assertThat(graphQl.forgeDetails())
                .as("a GraphQL detail without the token")
                .containsExactly("no *** (path ***)");
    }

    // Prevents the client's own fallback wording from passing as GitHub's words.
    @Test
    void theClientsOwnWordsAreNeverGitHubs() {
        var page =
                refused(
                        502,
                        Map.of("x-github-request-id", List.of(REQUEST_ID)),
                        "<html>" + SECRET_BODY + "</html>");
        assertThat(page.getMessage())
                .as("the client's fallback")
                .isEqualTo("GitHub request failed: HTTP 502 (an HTML page)");
        assertThat(page.forgeMessage()).as("no forge message for a page").isNull();
        assertThat(page.forgeDetails()).as("no details for a page").isEmpty();
        assertThat(page.requestId())
                .as("the request id still names the answer")
                .isEqualTo(REQUEST_ID);
        var silent = refused(404, Map.of(), "{\"documentation_url\":\"x\"}");
        assertThat(silent.forgeMessage()).as("no message in the answer").isNull();
        assertThat(silent.requestId()).as("no request id in the answer").isNull();
        var undecodable =
                new ChunkedTransport(
                        203, Map.of("x-github-request-id", List.of(REQUEST_ID)), "{\"data\":{}}");
        assertThatExceptionOfType(GitHubException.class)
                .as("an answer that cannot be decoded")
                .isThrownBy(
                        () ->
                                new GitHubClient(BASE, new Http(undecodable, HttpObserver.NONE))
                                        .withRetry(Retry.NONE)
                                        .graphQl(TOKEN, Map.of("query", "q"), Integer.class))
                .satisfies(
                        ex -> {
                            assertThat(ex.requestId())
                                    .as("names its request id")
                                    .isEqualTo(REQUEST_ID);
                            assertThat(ex.forgeMessage())
                                    .as("but the words are the client's")
                                    .isNull();
                            assertThat(ex.forgeDetails()).as("and has no details").isEmpty();
                        });
    }

    // Prevents a header GitHub did not mean as a plain id from reaching a person's screen.
    @Test
    void aRequestIdThatIsNoPlainTokenIsDropped() {
        for (String value : List.of("A B", "A\u0007B", "A".repeat(65), "A_B", "")) {
            assertThat(
                            refused(403, Map.of("x-github-request-id", List.of(value)), "{}")
                                    .requestId())
                    .as("the header %s", value)
                    .isNull();
        }
        assertThat(
                        refused(403, Map.of("x-github-request-id", List.of("A".repeat(64))), "{}")
                                .requestId())
                .as("the longest id kept")
                .isEqualTo("A".repeat(64));
    }

    // Prevents a caller from parsing worded details to learn what kind of refusal GitHub answered.
    @Test
    void aGraphQlFailureNamesEachErrorsType() {
        var refused =
                graphQlRefused(
                        Map.of(),
                        "{\"data\":{\"resolveReviewThread\":null},\"errors\":["
                                + "{\"type\":\"FORBIDDEN\",\"path\":[\"resolveReviewThread\"],"
                                + "\"message\":\"Resource not accessible by integration\"},"
                                + "{\"type\":\"NOT_FOUND\",\"path\":[\"node\"],"
                                + "\"message\":\"Could not resolve to a node\"}"
                                + "]}");

        assertThat(refused.forgeErrorTypes()).containsExactly("FORBIDDEN", "NOT_FOUND");
    }

    private static final String RESOLVE_MUTATION =
            "mutation { resolveReviewThread(input: {threadId: \"t\"}) { thread { id } } }";

    private static GitHubException graphQlRefused(String query, String body) {
        var http = new ChunkedTransport(200, Map.of(), body);
        var thrown =
                catchThrowableOfType(
                        GitHubException.class,
                        () ->
                                new GitHubClient(BASE, new Http(http, HttpObserver.NONE))
                                        .withRetry(Retry.NONE)
                                        .graphQl(TOKEN, Map.of("query", query), Object.class));
        assertThat(thrown).as("GraphQL errors are a failure").isNotNull();
        return thrown;
    }

    // Prevents a mutation GitHub may have applied beside its errors from being taken as refused.
    @Test
    void aMutationAnsweredWithDataBesideErrorsMayHaveBeenApplied() {
        var refused =
                graphQlRefused(
                        RESOLVE_MUTATION,
                        "{\"data\":{\"resolveReviewThread\":{\"thread\":{\"id\":\"t\"}}},"
                                + "\"errors\":[{\"type\":\"FORBIDDEN\","
                                + "\"path\":[\"resolveReviewThread\"],\"message\":\"refused\"}]}");

        assertThat(refused.kind()).isEqualTo(FailureKind.WRITE_OUTCOME_UNKNOWN);
        assertThat(refused.forgeErrorTypes()).containsExactly("FORBIDDEN");
    }

    // Prevents a mutation that answered nothing beside its errors from losing its refusal.
    @Test
    void aMutationAnsweredWithoutDataKeepsItsErrorsKind() {
        for (String data :
                List.of("", "\"data\":null,", "\"data\":{\"resolveReviewThread\":null},")) {
            var refused =
                    graphQlRefused(
                            RESOLVE_MUTATION,
                            "{"
                                    + data
                                    + "\"errors\":[{\"type\":\"FORBIDDEN\","
                                    + "\"message\":\"refused\"}]}");

            assertThat(refused.kind())
                    .as("data %s", data)
                    .isEqualTo(FailureKind.CREDENTIAL_REFUSED);
        }
    }

    // Prevents a read answered with data beside its errors from being taken as a write.
    @Test
    void aQueryAnsweredWithDataBesideErrorsKeepsItsErrorsKind() {
        var refused =
                graphQlRefused(
                        "query { viewer { login } }",
                        "{\"data\":{\"viewer\":{\"login\":\"someone\"}},"
                                + "\"errors\":[{\"type\":\"FORBIDDEN\",\"message\":\"refused\"}]}");

        assertThat(refused.kind()).isEqualTo(FailureKind.CREDENTIAL_REFUSED);
    }

    // Prevents a caller's mapping of a refused resolve from resting on a guess of GitHub's answer.
    @Test
    void aRefusedResolveIsAnsweredAsRecorded() throws Exception {
        var name = GitHubOperations.resolveReviewThreadRefused.name();
        var recording = GitHubRecordingTest.recording(name);
        var thread = recording.path("context").path("thread").asText();
        var answer = new ObjectMapper().readTree(recording.path("body").asText());
        var types = new ArrayList<String>();
        answer.path("errors").forEach(error -> types.add(error.path("type").asText()));
        var http = new ReplayHttpClient().recording(name);

        var refused =
                catchThrowableOfType(
                        GitHubException.class,
                        () ->
                                new GitHubGraphQl(
                                                GitHubRecordingTest.BASE,
                                                new Http(http, HttpObserver.NONE),
                                                Strictness.STRICT)
                                        .withRetry(Retry.NONE)
                                        .resolveReviewThread(GitHubRecordingTest.TOKEN, thread));

        assertThat(refused).as("GitHub refused the resolve").isNotNull();
        assertThat(refused.status()).isEqualTo(recording.path("status").asInt());
        assertThat(refused.delivery()).isEqualTo(Delivery.ANSWERED);
        assertThat(refused.kind())
                .as("a resolve answered with no data keeps its error's kind")
                .isEqualTo(FailureKind.NOT_FOUND);
        assertThat(refused.forgeErrorTypes()).isNotEmpty().isEqualTo(types);
        assertThat(refused.forgeMessage())
                .as("GitHub's own words")
                .isEqualTo(answer.path("errors").path(0).path("message").asText());
    }

    // Prevents a type that is not a plain word, a credential among them, from reaching a caller.
    @Test
    void aGraphQlErrorTypeThatIsNotAPlainWordIsLeftOut() {
        var refused =
                graphQlRefused(
                        Map.of(),
                        "{\"errors\":["
                                + "{\"type\":\""
                                + TOKEN
                                + "\",\"message\":\"odd\"},"
                                + "{\"type\":\"FORBIDDEN or worse\",\"message\":\"odd\"},"
                                + "{\"message\":\"untyped\"},"
                                + "{\"type\":\"FORBIDDEN\",\"message\":\"refused\"}"
                                + "]}");

        assertThat(refused.forgeErrorTypes()).containsExactly("FORBIDDEN");
    }

    // Prevents a REST refusal or the client's own failure from claiming GraphQL error types.
    @Test
    void aRestFailureNamesNoErrorTypes() {
        var refused =
                refused(
                        403,
                        Map.of("content-type", List.of("application/json")),
                        "{\"message\":\"Resource not accessible by integration\",\"errors\":"
                                + "[{\"code\":\"FORBIDDEN\"}]}");

        assertThat(refused.forgeErrorTypes()).isEmpty();
        assertThat(GitHubException.of(FailureKind.UNAVAILABLE, "own", null).forgeErrorTypes())
                .isEmpty();
    }

    // Prevents every GraphQL error but the first from being lost, and the call's request id with
    // them.
    @Test
    void aGraphQlFailureCarriesEveryErrorAndTheRequestId() {
        var refused =
                graphQlRefused(
                        Map.of("x-github-request-id", List.of(REQUEST_ID)),
                        "{\"errors\":["
                                + "{\"type\":\"FORBIDDEN\",\"path\":[\"repository\",\"issue\"],"
                                + "\"message\":\"Resource not accessible by integration\"},"
                                + "{\"path\":[\"addComment\",0],\"message\":\"Body is too long\"}"
                                + "]}");
        assertThat(refused.requestId()).as("the call's request id").isEqualTo(REQUEST_ID);
        assertThat(refused.forgeMessage())
                .as("the named error's message")
                .isEqualTo("Resource not accessible by integration");
        assertThat(refused.forgeDetails())
                .as("every error with its type and path")
                .containsExactly(
                        "Resource not accessible by integration"
                                + " (type FORBIDDEN, path repository.issue)",
                        "Body is too long (path addComment.0)");
        var unreadable =
                new ChunkedTransport(
                        200,
                        Map.of("x-github-request-id", List.of(REQUEST_ID)),
                        "{\"data\":{\"repository\":null}}");
        assertThatExceptionOfType(GitHubException.class)
                .as("a GraphQL answer the reader cannot read")
                .isThrownBy(
                        () ->
                                new GitHubGraphQl(BASE, new Http(unreadable, HttpObserver.NONE))
                                        .withRetry(Retry.NONE)
                                        .mergeCommit(TOKEN, "o", "r", 7))
                .satisfies(
                        ex -> {
                            assertThat(ex.requestId())
                                    .as("names its request id")
                                    .isEqualTo(REQUEST_ID);
                            assertThat(ex.forgeMessage()).as("in the client's words").isNull();
                        });
    }

    // Prevents an answered failure in the client's own words from losing the id GitHub's support
    // traces.
    @Test
    void everyAnsweredFailureKeepsTheRequestIdInTheClientsOwnWords() {
        var undecodable =
                new ChunkedTransport(
                        203, Map.of("x-github-request-id", List.of(REQUEST_ID)), "not json");
        assertThatExceptionOfType(GitHubException.class)
                .as("a REST answer that cannot be decoded")
                .isThrownBy(
                        () ->
                                new GitHubClient(BASE, new Http(undecodable, HttpObserver.NONE))
                                        .withRetry(Retry.NONE)
                                        .ownKeys(TOKEN, 1, 1))
                .satisfies(
                        ex -> {
                            assertThat(ex.requestId())
                                    .as("names its request id")
                                    .isEqualTo(REQUEST_ID);
                            assertThat(ex.forgeMessage()).as("in the client's words").isNull();
                        });
        var oversized =
                new ChunkedTransport(
                        502,
                        Map.of("x-github-request-id", List.of(REQUEST_ID)),
                        "{\"message\":\"" + " ".repeat(BoundedAnswer.ERROR_BYTES) + "\"}");
        assertThatExceptionOfType(GitHubException.class)
                .as("an error answer past its bound")
                .isThrownBy(
                        () ->
                                new GitHubClient(BASE, new Http(oversized, HttpObserver.NONE))
                                        .withRetry(Retry.NONE)
                                        .ownKeys(TOKEN, 1, 1))
                .satisfies(
                        ex -> {
                            assertThat(ex.requestId())
                                    .as("names its request id")
                                    .isEqualTo(REQUEST_ID);
                            assertThat(ex.forgeMessage()).as("in the client's words").isNull();
                        });
    }

    // Prevents a blank message from passing as GitHub's words and hiding the client's own.
    @Test
    void aBlankMessageIsNoMessageOfGitHubs() {
        var blank = refused(422, Map.of(), "{\"message\":\"  \"}");
        assertThat(blank.forgeMessage()).as("a blank message is none").isNull();
        assertThat(blank.getMessage())
                .as("the client's fallback")
                .isEqualTo("GitHub request failed: HTTP 422");
    }
}
