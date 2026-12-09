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
import org.junit.jupiter.api.Test;

/** Any number of changes, split into requests GitHub finishes, with one outcome per change. */
class GitHubChangeIssuesTest {
    private static final URI BASE = URI.create("https://api.github.com/");
    private static final String TOKEN = "synthetic-access-token";

    private static GitHubGraphQl graphQl(ReplayHttpClient http) {
        return new GitHubGraphQl(BASE, http, Strictness.STRICT);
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
