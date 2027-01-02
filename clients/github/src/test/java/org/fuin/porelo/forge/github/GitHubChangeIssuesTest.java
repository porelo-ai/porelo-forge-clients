package org.fuin.porelo.forge.github;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.fuin.porelo.forge.github.GitHubGraphQl.FieldValue;
import org.fuin.porelo.forge.github.GitHubGraphQl.ItemChange;
import org.fuin.porelo.forge.github.replay.ReplayHttpClient;
import org.fuin.porelo.forge.http.Http;
import org.fuin.porelo.forge.http.HttpObserver;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Any number of changes, split into requests GitHub finishes, with one outcome per change. */
class GitHubChangeIssuesTest {
    private static final URI BASE = URI.create("https://api.github.com/");
    private static final String TOKEN = "synthetic-access-token";

    private static GitHubGraphQl graphQl(ReplayHttpClient http) {
        return new GitHubGraphQl(BASE, new Http(http, HttpObserver.NONE), Strictness.STRICT);
    }

    private static List<ItemChange> values(int count) {
        return IntStream.range(0, count)
                .<ItemChange>mapToObj(
                        index ->
                                new ItemChange.Value(
                                        FieldValue.number("PVTI_" + index, "F_RANK", index)))
                .toList();
    }

    private static String savedValues(int from, int count) {
        return IntStream.range(0, count)
                .mapToObj(
                        index ->
                                "\"a"
                                        + index
                                        + "\":{\"projectV2Item\":{\"id\":\"PVTI_"
                                        + (from + index)
                                        + "\"}}")
                .collect(Collectors.joining(",", "{\"data\":{", "}}"));
    }

    // Prevents changes from being lost, reordered or sent in one request GitHub cuts at 10 s.
    @Test
    void manyChangesGoInFullRequestsInTheirOrder() {
        var http =
                new ReplayHttpClient()
                        .answer(200, Map.of(), savedValues(0, 8))
                        .answer(200, Map.of(), savedValues(8, 8))
                        .answer(200, Map.of(), savedValues(16, 4));

        var batch = graphQl(http).changeIssues(TOKEN, "P_1", values(20));

        assertThat(http.requests()).as("8, 8 and 4 changes").hasSize(3);
        assertThat(batch.outcomes())
                .extracting(Batch.Outcome::value)
                .as("one outcome per change, in order")
                .containsExactlyElementsOf(
                        IntStream.range(0, 20).mapToObj(index -> "PVTI_" + index).toList());
        assertThat(batch.complete()).isTrue();
    }

    // Prevents heavy changes from filling a request by count alone.
    @Test
    void requestsAreSplitByWeight() {
        List<ItemChange> changes = new java.util.ArrayList<>();
        for (int index = 0; index < 6; index++)
            changes.add(new ItemChange.Close("I_" + index, GitHubGraphQl.StateReason.COMPLETED));
        changes.addAll(values(2));

        assertThat(GitHubGraphQl.requests(changes))
                .extracting(List::size)
                .as("5 closes, then a close and two values")
                .containsExactly(5, 3);
    }

    // Prevents a request that failed after it was sent from reading as refused or throwing away
    // the outcomes before it, and the requests after it from being sent while GitHub may still
    // apply it.
    @Test
    void aFailedRequestStopsTheCallAndKeepsWhatWasSaved() {
        var http =
                new ReplayHttpClient()
                        .answer(
                                200,
                                Map.of(
                                        "x-ratelimit-remaining",
                                        List.of("4000"),
                                        "x-ratelimit-reset",
                                        List.of("1900000000")),
                                savedValues(0, 8))
                        .answer(502, Map.of(), "{\"message\":\"Server Error\"}");

        var batch = graphQl(http).changeIssues(TOKEN, "P_1", values(20));

        assertThat(http.requests()).as("the third request is not sent").hasSize(2);
        assertThat(batch.outcomes())
                .extracting(Batch.Outcome::kind)
                .as("saved, unknown, then not sent")
                .containsExactlyElementsOf(
                        IntStream.range(0, 20)
                                .mapToObj(
                                        index ->
                                                index < 8
                                                        ? Batch.Kind.SAVED
                                                        : index < 16
                                                                ? Batch.Kind.UNKNOWN
                                                                : Batch.Kind.NOT_SENT)
                                .toList());
        assertThat(batch.unknown()).isTrue();
        assertThat(batch.rateLimit()).as("the rate limit the first answer named").isNotNull();
        assertThat(batch.outcomes().get(8).error()).as("why").isNotBlank();
    }

    // Prevents a rate limit from being read as unknown, which drops its wait, or from sending more.
    @Test
    void aRateLimitStopsTheCall() {
        var http =
                new ReplayHttpClient()
                        .answer(
                                200,
                                Map.of(),
                                "{\"errors\":[{\"type\":\"RATE_LIMITED\","
                                        + "\"message\":\"API rate limit exceeded\"}]}");

        var batch = graphQl(http).changeIssues(TOKEN, "P_1", values(10));

        assertThat(http.requests()).hasSize(1);
        assertThat(batch.outcomes())
                .extracting(Batch.Outcome::kind)
                .containsExactlyElementsOf(
                        IntStream.range(0, 10)
                                .mapToObj(
                                        index ->
                                                index < 8
                                                        ? Batch.Kind.RATE_LIMITED
                                                        : Batch.Kind.NOT_SENT)
                                .toList());
        assertThat(batch.rateLimited()).isTrue();
    }

    // Prevents the wait GitHub named to one request from being lost to the answer of another
    // beside it, so the caller comes back too early. Sent one after the other, so each order of
    // the answers is sure; the merge is the one requests side by side use.
    @ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"4000, 10", "10, 4000"})
    void aNamedWaitOutlastsTheOtherAnswersLimit(String savedLeft, String refusedLeft) {
        var refusedLast =
                new ReplayHttpClient()
                        .answer(200, limit(savedLeft), savedValues(0, 8))
                        .answer(403, limit(refusedLeft, "90"), SECONDARY);
        // A request refused for what it holds lets the next one go, so its answer comes first.
        var refusedFirst =
                new ReplayHttpClient()
                        .answer(422, limit(savedLeft, "90"), "{\"message\":\"No\"}")
                        .answer(403, limit(refusedLeft), SECONDARY);

        for (var http : List.of(refusedLast, refusedFirst)) {
            var batch = graphQl(http).changeIssues(TOKEN, "P_1", values(16));

            assertThat(http.requests()).hasSize(2);
            assertThat(batch.rateLimited()).isTrue();
            assertThat(batch.namedDelay())
                    .as("the wait GitHub named")
                    .isEqualTo(java.time.Duration.ofSeconds(90));
            assertThat(java.util.Objects.requireNonNull(batch.rateLimit()).remaining())
                    .as("the fewer requests left")
                    .isEqualTo(10L);
        }
    }

    // Prevents a short wait named to one request from cutting the wait until the reset that an
    // answer with no request left asks for, that wait from standing still while time passes, and
    // the
    // order in which answers come from changing it.
    @ParameterizedTest
    @ValueSource(strings = {"012", "021", "102", "120", "201", "210"})
    void aNamedWaitDoesNotShortenTheWaitUntilTheReset(String order) {
        Instant reset = Instant.ofEpochSecond(Instant.now().getEpochSecond() + 4000);
        List<Map<String, List<String>>> answers =
                List.of(
                        spent(reset.minusSeconds(1000), Map.of()),
                        spent(reset, Map.of("retry-after", List.of("30"))),
                        limit("10", "90"));
        var http = new ReplayHttpClient();
        // A request refused for what it holds lets the next one go; the last one meets the limit.
        for (int at = 0; at < 3; at++)
            http.answer(
                    at < 2 ? 422 : 403,
                    answers.get(order.charAt(at) - '0'),
                    at < 2 ? "{\"message\":\"No\"}" : SECONDARY);

        var batch = graphQl(http).changeIssues(TOKEN, "P_1", values(24));

        assertThat(http.requests()).hasSize(3);
        assertThat(batch.rateLimited()).isTrue();
        assertThat(batch.namedDelay(reset.minusSeconds(1000)))
                .as("until the reset, counted from when it is asked")
                .isEqualTo(java.time.Duration.ofSeconds(1000));
    }

    private static Map<String, List<String>> spent(Instant reset, Map<String, List<String>> more) {
        Map<String, List<String>> headers = new java.util.HashMap<>(more);
        headers.put("x-ratelimit-remaining", List.of("0"));
        headers.put("x-ratelimit-reset", List.of(String.valueOf(reset.getEpochSecond())));
        return headers;
    }

    private static final String SECONDARY =
            "{\"message\":\"You have exceeded a secondary rate limit.\"}";

    private static Map<String, List<String>> limit(String remaining) {
        return Map.of("x-ratelimit-remaining", List.of(remaining));
    }

    private static Map<String, List<String>> limit(String remaining, String retryAfter) {
        return Map.of(
                "x-ratelimit-remaining", List.of(remaining), "retry-after", List.of(retryAfter));
    }

    // Prevents the requests after a part refused for the rate limit from being sent into it.
    @Test
    void aPartRefusedForTheRateLimitStopsTheCall() {
        String saved = savedValues(0, 7);
        String answer =
                saved.substring(0, saved.length() - 2)
                        + ",\"a7\":null},\"errors\":[{\"type\":\"RATE_LIMITED\","
                        + "\"path\":[\"a7\"],\"message\":\"too quickly\"}]}";
        var http = new ReplayHttpClient().answer(200, Map.of(), answer);

        var batch = graphQl(http).changeIssues(TOKEN, "P_1", values(10));

        assertThat(http.requests()).hasSize(1);
        assertThat(batch.outcomes().subList(7, 10))
                .extracting(Batch.Outcome::kind)
                .containsExactly(Batch.Kind.RATE_LIMITED, Batch.Kind.NOT_SENT, Batch.Kind.NOT_SENT);
    }

    // Prevents an answer that names another item than the one sent from throwing away what was
    // saved before it, or from being trusted.
    @Test
    void anUnreadableAnswerReadsAsUnknownAndStopsTheCall() {
        var http =
                new ReplayHttpClient()
                        .answer(200, Map.of(), savedValues(0, 8))
                        .answer(200, Map.of(), savedValues(0, 8));

        var batch = graphQl(http).changeIssues(TOKEN, "P_1", values(20));

        assertThat(http.requests()).hasSize(2);
        assertThat(batch.outcomes().subList(7, 17))
                .extracting(Batch.Outcome::kind)
                .as("the first request saved, the second unknown, the third not sent")
                .containsExactly(
                        Batch.Kind.SAVED,
                        Batch.Kind.UNKNOWN,
                        Batch.Kind.UNKNOWN,
                        Batch.Kind.UNKNOWN,
                        Batch.Kind.UNKNOWN,
                        Batch.Kind.UNKNOWN,
                        Batch.Kind.UNKNOWN,
                        Batch.Kind.UNKNOWN,
                        Batch.Kind.UNKNOWN,
                        Batch.Kind.NOT_SENT);
    }

    // Prevents a refused token from being sent again with every later request.
    @Test
    void aRefusedTokenStopsTheCall() {
        var http =
                new ReplayHttpClient().answer(401, Map.of(), "{\"message\":\"Bad credentials\"}");

        var batch = graphQl(http).changeIssues(TOKEN, "P_1", values(10));

        assertThat(http.requests()).hasSize(1);
        assertThat(batch.outcomes())
                .extracting(Batch.Outcome::kind)
                .containsExactlyElementsOf(
                        IntStream.range(0, 10)
                                .mapToObj(
                                        index ->
                                                index < 8
                                                        ? Batch.Kind.REFUSED
                                                        : Batch.Kind.NOT_SENT)
                                .toList());
    }

    // Prevents a blank token from reading as a call whose parts were merely not sent.
    @Test
    void aBlankTokenIsRefusedBeforeSending() {
        var http = new ReplayHttpClient();
        assertThatExceptionOfType(IllegalArgumentException.class)
                .isThrownBy(() -> graphQl(http).changeIssues(" ", "P_1", values(2)));
        assertThat(http.requests()).isEmpty();
    }

    // Prevents a request GitHub refused whole, which saved nothing, from stopping the others.
    @Test
    void aRefusedRequestLetsTheNextOneGo() {
        var http =
                new ReplayHttpClient()
                        .answer(404, Map.of(), "{\"message\":\"Not Found\"}")
                        .answer(200, Map.of(), savedValues(8, 2));

        var batch = graphQl(http).changeIssues(TOKEN, "P_1", values(10));

        assertThat(http.requests()).hasSize(2);
        assertThat(batch.outcomes())
                .extracting(Batch.Outcome::kind)
                .containsExactlyElementsOf(
                        IntStream.range(0, 10)
                                .mapToObj(
                                        index -> index < 8 ? Batch.Kind.REFUSED : Batch.Kind.SAVED)
                                .toList());
    }

    // Prevents a call from reporting more requests left than GitHub last allowed: the lowest of
    // its answers' remaining counts stands, not the last to come, and on a tie the later reset.
    @Test
    void theLowestRateLimitOfTheRequestsStands() {
        var http =
                new ReplayHttpClient()
                        .answer(200, limit(100, 2000), savedValues(0, 8))
                        .answer(200, limit(4000, 3000), savedValues(8, 8))
                        .answer(200, limit(100, 1000), savedValues(16, 8));

        var batch = graphQl(http).changeIssues(TOKEN, "P_1", values(24));

        assertThat(batch.rateLimit())
                .isEqualTo(new RateLimit(5000L, 100L, Instant.ofEpochSecond(2000), null));
    }

    private static Map<String, List<String>> limit(long remaining, long reset) {
        return Map.of(
                "x-ratelimit-limit", List.of("5000"),
                "x-ratelimit-remaining", List.of(Long.toString(remaining)),
                "x-ratelimit-reset", List.of(Long.toString(reset)));
    }

    // Prevents GitHub's answer to a request it ended on its side (HTTP 200, no data, an error
    // naming neither a part nor a type) from reading as refused: some of its parts may be saved,
    // so they are unknown and nothing more is sent.
    @Test
    void anErrorNamingNoPartReadsAsUnknownAndStopsTheCall() {
        var http =
                new ReplayHttpClient()
                        .answer(
                                200,
                                Map.of(),
                                "{\"data\":null,\"errors\":[{\"message\":\"Something went wrong"
                                        + " while executing your query. This may be the result of a"
                                        + " timeout, or it could be a GitHub bug.\"}]}")
                        .answer(200, Map.of(), savedValues(8, 2));

        var batch = graphQl(http).changeIssues(TOKEN, "P_1", values(10));

        assertThat(http.requests()).as("the second request is not sent").hasSize(1);
        assertThat(batch.outcomes())
                .extracting(Batch.Outcome::kind)
                .containsExactlyElementsOf(
                        IntStream.range(0, 10)
                                .mapToObj(
                                        index ->
                                                index < 8
                                                        ? Batch.Kind.UNKNOWN
                                                        : Batch.Kind.NOT_SENT)
                                .toList());
    }

    // Prevents an error with no data that carries details but names no place, path, type or code
    // from reading as refused: nothing positively says GitHub refused it before it ran, so some
    // of its parts may be saved, and sending on could write a comment twice.
    @Test
    void anErrorCarryingOnlyDetailsReadsAsUnknownAndStopsTheCall() {
        var http =
                new ReplayHttpClient()
                        .answer(
                                200,
                                Map.of(),
                                "{\"errors\":[{\"message\":\"Invalid value\","
                                        + "\"extensions\":{\"problems\":[{\"explanation\":"
                                        + "\"echo marker\"}]}}]}")
                        .answer(200, Map.of(), savedValues(8, 2));

        var batch = graphQl(http).changeIssues(TOKEN, "P_1", values(10));

        assertThat(http.requests()).as("the second request is not sent").hasSize(1);
        assertThat(batch.outcomes())
                .extracting(Batch.Outcome::kind)
                .containsExactlyElementsOf(
                        IntStream.range(0, 10)
                                .mapToObj(
                                        index ->
                                                index < 8
                                                        ? Batch.Kind.UNKNOWN
                                                        : Batch.Kind.NOT_SENT)
                                .toList());
    }

    // Prevents one named error from covering another that names nothing: GitHub ended the request
    // on its side as FC-1's case shows, and the named error beside it says nothing of the rest; nor
    // may a code that is no refusal of the document, such as a timeout, read as refused.
    @ParameterizedTest
    @ValueSource(
            strings = {
                "{\"data\":null,\"errors\":[{\"message\":\"Not found\",\"type\":\"NOT_FOUND\","
                        + "\"path\":[\"x\"]},{\"message\":\"Something went wrong while executing"
                        + " your query.\"}]}",
                "{\"data\":null,\"errors\":[{\"message\":\"Timeout\","
                        + "\"extensions\":{\"code\":\"TIMEOUT\"}}]}"
            })
    void anErrorNamingNothingKnownReadsAsUnknownBesideAnother(String answer) {
        var http =
                new ReplayHttpClient()
                        .answer(200, Map.of(), answer)
                        .answer(200, Map.of(), savedValues(8, 2));

        var batch = graphQl(http).changeIssues(TOKEN, "P_1", values(10));

        assertThat(http.requests()).as("the second request is not sent").hasSize(1);
        assertThat(batch.outcomes().subList(0, 8))
                .extracting(Batch.Outcome::kind)
                .containsOnly(Batch.Kind.UNKNOWN);
    }

    // Prevents an error that names a path, a type or a code alone from reading as unknown: each
    // is GitHub naming what it refused, nothing of it ran, so the call goes on.
    @Test
    void aRefusalNamingAPathATypeOrACodeReadsAsRefusedAndTheCallGoesOn() {
        var http =
                new ReplayHttpClient()
                        .answer(
                                200,
                                Map.of(),
                                "{\"errors\":[{\"message\":\"Could not resolve\","
                                        + "\"path\":[\"mutation\",\"a0\",\"input\"]}]}")
                        .answer(
                                200,
                                Map.of(),
                                "{\"errors\":[{\"message\":\"Not found\","
                                        + "\"type\":\"NOT_FOUND\"}]}")
                        .answer(
                                200,
                                Map.of(),
                                "{\"errors\":[{\"message\":\"Missing attribute\","
                                        + "\"extensions\":{\"code\":"
                                        + "\"missingRequiredInputObjectAttribute\"}}]}")
                        .answer(200, Map.of(), savedValues(24, 2));

        var batch = graphQl(http).changeIssues(TOKEN, "P_1", values(26));

        assertThat(http.requests()).as("every request is sent").hasSize(4);
        assertThat(batch.outcomes())
                .extracting(Batch.Outcome::kind)
                .containsExactlyElementsOf(
                        IntStream.range(0, 26)
                                .mapToObj(
                                        index -> index < 24 ? Batch.Kind.REFUSED : Batch.Kind.SAVED)
                                .toList());
    }

    // Prevents the token from reaching an outcome through a failure outside GitHub's answer whose
    // message carries it, as a transport's may.
    @Test
    void aFailureOutsideTheAnswerNeverShowsTheToken() {
        var http =
                new ReplayHttpClient()
                        .otherwise(
                                request -> {
                                    throw new IllegalStateException("broke with " + TOKEN);
                                });

        var batch = graphQl(http).changeIssues(TOKEN, "P_1", values(2));

        assertThat(batch.outcomes())
                .allSatisfy(
                        o -> {
                            assertThat(o.kind()).isEqualTo(Batch.Kind.UNKNOWN);
                            assertThat(o.error()).contains("broke with").doesNotContain(TOKEN);
                        });
    }

    // Prevents a request refused before it went on the wire, by a check while it is written or
    // by the client's deadline, from reading as unknown or refused: nothing was sent, and the
    // call stops as after any request not sent.
    @Test
    void aRequestRefusedBeforeSendingReadsAsNotSent() {
        var graphQl = graphQl(new ReplayHttpClient());

        Batch<String> checked =
                graphQl.send(
                        TOKEN,
                        "P_1",
                        values(10),
                        false,
                        request -> {
                            throw new IllegalArgumentException("echo marker");
                        });
        Batch<String> late =
                graphQl.send(
                        TOKEN,
                        "P_1",
                        values(10),
                        false,
                        request ->
                                () -> {
                                    throw new GitHubException(
                                            0,
                                            "GitHub request not sent: the call's deadline passed");
                                });

        assertThat(checked.outcomes())
                .allSatisfy(o -> assertThat(o.kind()).isEqualTo(Batch.Kind.NOT_SENT));
        assertThat(checked.outcomes().get(0).error()).contains("echo marker");
        assertThat(late.outcomes())
                .allSatisfy(o -> assertThat(o.kind()).isEqualTo(Batch.Kind.NOT_SENT));
    }

    // Prevents the token from reaching an outcome through GitHub's own failure, whose message a
    // caller logs.
    @Test
    void aFailureOfGitHubNeverShowsTheToken() {
        Batch<String> batch =
                graphQl(new ReplayHttpClient())
                        .send(
                                TOKEN,
                                "P_1",
                                values(2),
                                false,
                                request ->
                                        () -> {
                                            throw new GitHubException(502, "broke with " + TOKEN);
                                        });

        assertThat(batch.outcomes())
                .hasSize(2)
                .allSatisfy(
                        o -> assertThat(o.error()).contains("broke with").doesNotContain(TOKEN));
    }

    // Prevents a request refused while it is written, after one that was saved, from reading as
    // anything but not sent, or from letting a later request go: one after the other and side by
    // side alike.
    @ParameterizedTest
    @ValueSource(ints = {1, 3})
    void aSecondRequestRefusedBeforeSendingKeepsTheFirstAndStopsTheThird(int sideBySide) {
        // Three requests of 8 changes of the same 8 items, so side by side each waits for the one
        // before it and the order is fixed.
        List<ItemChange> changes = new java.util.ArrayList<>();
        for (String field : List.of("F_A", "F_B", "F_C"))
            for (int index = 0; index < 8; index++)
                changes.add(new ItemChange.Value(FieldValue.number("PVTI_" + index, field, index)));
        var written = new java.util.concurrent.atomic.AtomicInteger();

        Batch<String> batch =
                graphQl(new ReplayHttpClient())
                        .withRequestsSideBySide(sideBySide)
                        .send(
                                TOKEN,
                                "P_1",
                                changes,
                                false,
                                request -> {
                                    if (written.incrementAndGet() == 2)
                                        throw new IllegalArgumentException("echo marker");
                                    return () ->
                                            new Batch<>(
                                                    request.stream()
                                                            .map(each -> Batch.Outcome.of("saved"))
                                                            .toList(),
                                                    null,
                                                    java.time.Duration.ofSeconds(1));
                                });

        assertThat(written).as("the third request is not even written").hasValue(2);
        assertThat(batch.outcomes().subList(0, 8))
                .as("the first request")
                .allSatisfy(o -> assertThat(o.kind()).isEqualTo(Batch.Kind.SAVED));
        assertThat(batch.outcomes().subList(8, 24))
                .as("the request refused and the one after it")
                .hasSize(16)
                .allSatisfy(o -> assertThat(o.kind()).isEqualTo(Batch.Kind.NOT_SENT));
        assertThat(batch.outcomes().get(8).error()).contains("echo marker");
    }

    // Prevents a failure outside GitHub's answer in one request side by side from throwing away
    // what the others saved: its parts read as unknown, and the call stops like after one.
    @Test
    void aFailureOutsideTheAnswerSideBySideKeepsWhatTheOthersSaved() {
        // The failing request waits until the one beside it is on the wire, so that one is sent
        // whatever the threads' order; a request not yet sent when the call stops is rightly not.
        var besideSent = new java.util.concurrent.CountDownLatch(1);
        var http =
                new ReplayHttpClient()
                        .otherwise(
                                request -> {
                                    if (GitHubRecordingTest.requestBody(request)
                                            .contains("PVTI_0")) {
                                        try {
                                            besideSent.await(
                                                    5, java.util.concurrent.TimeUnit.SECONDS);
                                        } catch (InterruptedException interrupted) {
                                            Thread.currentThread().interrupt();
                                        }
                                        throw new IllegalStateException("transport broke");
                                    }
                                    besideSent.countDown();
                                    return new ReplayHttpClient.Answer(
                                            200, Map.of(), savedValues(8, 8));
                                });
        List<ItemChange> changes = new java.util.ArrayList<>(values(16));
        for (int index = 0; index < 8; index++)
            changes.add(new ItemChange.Value(FieldValue.number("PVTI_" + index, "F_ESTIMATE", 1)));

        var batch = graphQl(http).withRequestsSideBySide(2).changeIssues(TOKEN, "P_1", changes);

        assertThat(batch.outcomes().subList(0, 8))
                .allSatisfy(
                        o -> {
                            assertThat(o.kind()).isEqualTo(Batch.Kind.UNKNOWN);
                            assertThat(o.error()).contains("transport broke");
                        });
        assertThat(batch.outcomes().subList(8, 16))
                .as("the request beside it keeps what it saved")
                .allSatisfy(o -> assertThat(o.kind()).isEqualTo(Batch.Kind.SAVED));
        assertThat(batch.outcomes().subList(16, 24))
                .as("the request that waited for it is not sent")
                .allSatisfy(o -> assertThat(o.kind()).isEqualTo(Batch.Kind.NOT_SENT));
    }

    // Prevents a variable of invalid value, or a document that does not parse, from reading as
    // unknown and stopping the call: GitHub answers both with no data, no code and no path, but
    // with the place in the document, and nothing of it ran.
    @Test
    void aRefusalNamingItsPlaceReadsAsRefusedAndTheCallGoesOn() {
        var http =
                new ReplayHttpClient()
                        .answer(
                                200,
                                Map.of(),
                                "{\"errors\":[{\"extensions\":{\"value\":{\"projectId\":1},"
                                        + "\"problems\":[{\"path\":[\"projectId\"],"
                                        + "\"explanation\":\"Could not coerce value 1 to ID\"}]},"
                                        + "\"locations\":[{\"line\":1,\"column\":10}],"
                                        + "\"message\":\"Variable $input0 of type"
                                        + " UpdateProjectV2ItemFieldValueInput! was provided"
                                        + " invalid value for projectId\"}]}")
                        .answer(
                                200,
                                Map.of(),
                                "{\"errors\":[{\"message\":\"Parse error on \\\"}\\\" (RCURLY)"
                                        + " at [1, 20]\",\"locations\":[{\"line\":1,"
                                        + "\"column\":20}]}]}")
                        .answer(200, Map.of(), savedValues(16, 2));

        var batch = graphQl(http).changeIssues(TOKEN, "P_1", values(18));

        assertThat(http.requests()).as("every request is sent").hasSize(3);
        assertThat(batch.outcomes())
                .extracting(Batch.Outcome::kind)
                .containsExactlyElementsOf(
                        IntStream.range(0, 18)
                                .mapToObj(
                                        index -> index < 16 ? Batch.Kind.REFUSED : Batch.Kind.SAVED)
                                .toList());
    }

    // Prevents a document GitHub refused before running it, an error that names where in the
    // document it lies, from reading as unknown: nothing of it ran, so the call goes on.
    @Test
    void aDocumentRefusedBeforeItRanReadsAsRefusedAndTheCallGoesOn() {
        var http =
                new ReplayHttpClient()
                        .answer(
                                200,
                                Map.of(),
                                "{\"errors\":[{\"path\":[\"mutation\",\"a0\",\"input\"],"
                                        + "\"extensions\":{\"code\":\"argumentLiteralsIncompatible\"},"
                                        + "\"locations\":[{\"line\":1,\"column\":40}],"
                                        + "\"message\":\"Argument 'input' has an invalid value\"}]}")
                        .answer(200, Map.of(), savedValues(8, 2));

        var batch = graphQl(http).changeIssues(TOKEN, "P_1", values(10));

        assertThat(http.requests()).hasSize(2);
        assertThat(batch.outcomes().subList(0, 8))
                .allSatisfy(o -> assertThat(o.kind()).isEqualTo(Batch.Kind.REFUSED));
    }

    // Prevents a clash or a bad change in a later request from throwing after earlier ones were
    // saved, and an empty call from reading as done.
    @Test
    void everyChangeIsCheckedBeforeTheFirstRequest() {
        var http = new ReplayHttpClient();
        List<ItemChange> clash = new java.util.ArrayList<>(values(17));
        clash.add(new ItemChange.Value(FieldValue.number("PVTI_0", "F_RANK", 9)));
        List<ItemChange> bad = new java.util.ArrayList<>(values(17));
        bad.add(new ItemChange.Comment("I_1", " "));

        assertThatExceptionOfType(IllegalArgumentException.class)
                .isThrownBy(() -> graphQl(http).changeIssues(TOKEN, "P_1", clash));
        assertThatExceptionOfType(IllegalArgumentException.class)
                .isThrownBy(() -> graphQl(http).changeIssues(TOKEN, "P_1", bad));
        assertThatExceptionOfType(IllegalArgumentException.class)
                .isThrownBy(() -> graphQl(http).changeIssues(TOKEN, "P_1", List.of()));
        assertThat(http.requests()).as("nothing sent").isEmpty();
    }

    // Prevents a request from being started that the deadline would cut while GitHub applies it.
    @Test
    void aDeadlineTooCloseSendsNothingMore() {
        var http = new ReplayHttpClient();
        var graphQl = graphQl(http).within(Instant.now().plusSeconds(5));

        var batch = graphQl.changeIssues(TOKEN, "P_1", values(10));

        assertThat(http.requests()).isEmpty();
        assertThat(batch.outcomes())
                .allSatisfy(outcome -> assertThat(outcome.isNotSent()).isTrue());
    }
}
