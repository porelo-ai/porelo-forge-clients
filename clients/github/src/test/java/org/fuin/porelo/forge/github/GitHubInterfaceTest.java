package org.fuin.porelo.forge.github;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.forge.github.model.IssuesUpdateCommentRequest;
import org.fuin.porelo.forge.github.replay.ReplayHttpClient;
import org.fuin.porelo.forge.http.Http;
import org.fuin.porelo.forge.http.HttpObserver;
import org.fuin.porelo.forge.http.Retry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

/** What a caller of the interfaces relies on without seeing GitHub's wire format. */
class GitHubInterfaceTest {
    private static final URI BASE = GitHubRecordingTest.BASE;
    private static final String TOKEN = GitHubRecordingTest.TOKEN;
    private static final Map<String, List<String>> JSON =
            Map.of("content-type", List.of("application/json"));

    private static GitHubException readFailing(int status, String body) {
        var http = new ReplayHttpClient().answer(status, JSON, body);
        return catchThrowableOfType(
                GitHubException.class,
                () ->
                        new GitHubClient(BASE, new Http(http, HttpObserver.NONE))
                                .withRetry(Retry.NONE)
                                .user(TOKEN));
    }

    // Prevents a caller from having to read GitHub's statuses and words to know what happened.
    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            value = {
                "401|{\"message\":\"Bad credentials\"}|CREDENTIAL_REFUSED",
                "403|{\"message\":\"Resource not accessible by personal access token\"}|CREDENTIAL_REFUSED",
                "403|{\"message\":\"Resource protected by organization SAML enforcement.\"}|CREDENTIAL_REFUSED",
                "403|{\"message\":\"Unable to create comment because issue is locked.\"}|REFUSED",
                "404|{\"message\":\"Not Found\"}|NOT_FOUND",
                "422|{\"message\":\"Validation Failed\"}|REFUSED",
                "502|{\"message\":\"Server Error\"}|UNAVAILABLE",
                "200|not json|MALFORMED"
            })
    void aReadsFailureIsJudgedByItsAnswer(int status, String body, FailureKind kind) {
        assertThat(readFailing(status, body).kind())
                .as("a read answered %s means %s", status, kind)
                .isEqualTo(kind);
    }

    // Prevents a caller from waiting without a time when GitHub limits the rate.
    @Test
    void aRateLimitIsJudgedAsSuchAndNamesAWait() {
        var failure = readFailing(429, "{\"message\":\"API rate limit exceeded\"}");

        assertThat(failure.kind()).as("a 429 limits the rate").isEqualTo(FailureKind.RATE_LIMITED);
        assertThat(failure.delay()).as("a rate limit always names a wait").isNotNull();
    }

    // Prevents a mutation GitHub may have taken from being repeated, and a lost query from being
    // mistaken for one.
    @Test
    void aMutationWithoutAUsableAnswerHasAnUnknownOutcomeAndAQueryDoesNot() {
        var mutation = new ReplayHttpClient().answer(502, JSON, "{\"message\":\"Server Error\"}");
        var query = new ReplayHttpClient().answer(502, JSON, "{\"message\":\"Server Error\"}");

        var written =
                catchThrowableOfType(
                        GitHubException.class,
                        () ->
                                new GitHubGraphQl(BASE, new Http(mutation, HttpObserver.NONE))
                                        .withRetry(Retry.NONE)
                                        .resolveReviewThread(TOKEN, "T1"));
        var read =
                catchThrowableOfType(
                        GitHubException.class,
                        () ->
                                new GitHubGraphQl(BASE, new Http(query, HttpObserver.NONE))
                                        .withRetry(Retry.NONE)
                                        .reviewThreads(TOKEN, "o", "r", 1, null));

        assertThat(written.kind())
                .as("a mutation answered 502 may have been taken")
                .isEqualTo(FailureKind.WRITE_OUTCOME_UNKNOWN);
        assertThat(read.kind())
                .as("a query answered 502 only failed")
                .isEqualTo(FailureKind.UNAVAILABLE);
    }

    // Prevents a broken token from leaving the machine or reading as a programming error.
    @Test
    void aMalformedTokenIsARefusedCredentialAndNothingIsSent() {
        var http = new ReplayHttpClient();

        var failure =
                catchThrowableOfType(
                        GitHubException.class,
                        () ->
                                new GitHubClient(BASE, new Http(http, HttpObserver.NONE))
                                        .withRetry(Retry.NONE)
                                        .user("bad token"));

        assertThat(failure.kind())
                .as("a token with a space is refused")
                .isEqualTo(FailureKind.CREDENTIAL_REFUSED);
        assertThat(http.requests()).as("nothing reaches GitHub").isEmpty();
    }

    // Prevents a caller's fake from throwing a failure the real client could not.
    @ParameterizedTest
    @EnumSource(FailureKind.class)
    void aFailureMadeForAKindHasThatKind(FailureKind kind) {
        var failure = GitHubException.of(kind, "said", null);

        assertThat(failure.kind()).as("of(%s) gives that kind back", kind).isEqualTo(kind);
        assertThat(failure.delay() != null)
                .as("only a rate limit names a wait")
                .isEqualTo(kind == FailureKind.RATE_LIMITED);
    }

    // Prevents a caller's test from seeing a wait GitHub named where the client fills in its own.
    @Test
    void aRateLimitMadeWithoutAWaitNamesNone() {
        var unnamed = GitHubException.of(FailureKind.RATE_LIMITED, "said", null);
        var named =
                GitHubException.of(
                        FailureKind.RATE_LIMITED, "said", GitHubClient.DEFAULT_RATE_LIMIT_DELAY);

        assertThat(unnamed.delay())
                .as("the client's default")
                .isEqualTo(GitHubClient.DEFAULT_RATE_LIMIT_DELAY);
        assertThat(unnamed.namedDelay()).as("no wait named").isNull();
        assertThat(java.util.Objects.requireNonNull(unnamed.answer()).retryAfter())
                .as("nor in the answer")
                .isNull();
        assertThat(named.namedDelay())
                .as("a wait given is GitHub's word, also when it equals the default")
                .isEqualTo(GitHubClient.DEFAULT_RATE_LIMIT_DELAY)
                .isEqualTo(named.delay());
        assertThat(java.util.Objects.requireNonNull(named.answer()).retryAfter())
                .as("and the answer's")
                .isEqualTo(GitHubClient.DEFAULT_RATE_LIMIT_DELAY);
    }

    // Prevents a log's tail from starting inside a character or growing past what was asked.
    @Test
    void aLogsLastBytesStartAtAWholeCharacter() {
        var log = new JobLog("ab€cd", false);

        assertThat(log.last(4))
                .as("the euro sign's three bytes and two more do not fit in four")
                .isEqualTo(new JobLog("cd", true));
        assertThat(log.last(5))
                .as("five bytes hold the euro sign and two letters")
                .isEqualTo(new JobLog("€cd", true));
        assertThat(log.last(100)).as("a short log stays whole").isSameAs(log);
    }

    // Prevents a run or job beyond the most from being taken as absent.
    @Test
    void aListingSaysWhetherItWasReadWhole() {
        List<Integer> asked = new ArrayList<>();
        Listing<Integer> cut =
                Listing.read(
                        3,
                        (page, size) -> {
                            asked.add(size);
                            return new Page<>(
                                    List.of(page * 10, page * 10 + 1, page * 10 + 2), true);
                        });
        Listing<Integer> whole = Listing.read(5, (page, size) -> new Page<>(List.of(1, 2), false));
        Listing<Integer> emptyPage =
                Listing.read(5, (page, size) -> new Page<>(List.<Integer>of(), true));

        assertThat(cut)
                .as("more than the most is cut")
                .isEqualTo(new Listing<>(List.of(10, 11, 12), false));
        assertThat(asked).as("a page asks for no more than the most").containsExactly(3);
        assertThat(whole)
                .as("a last page ends the list")
                .isEqualTo(new Listing<>(List.of(1, 2), true));
        assertThat(emptyPage.whole())
                .as("an empty page that says more follows leaves the list unread")
                .isFalse();
    }

    // Prevents one call from outliving the budget its caller keeps across several.
    @Test
    void aDeadlineCutsEachRequestsTimeoutAndSendsNothingOnceItPassed() throws Exception {
        var http = new ReplayHttpClient().recording("user");
        GitHub client =
                new GitHubClient(BASE, new Http(http, HttpObserver.NONE)).withRetry(Retry.NONE);

        var late =
                catchThrowableOfType(
                        GitHubException.class,
                        () -> client.within(Instant.MIN).withMostAnswerBytes(4096).user(TOKEN));
        assertThat(late.kind())
                .as("a passed deadline sends nothing")
                .isEqualTo(FailureKind.UNAVAILABLE);
        assertThat(http.requests()).as("nothing went out after the deadline").isEmpty();

        client.withMostAnswerBytes(4096).within(Instant.now().plusSeconds(5)).user(TOKEN);
        assertThat(http.requests().getFirst().timeout().orElseThrow())
                .as("the request's timeout is cut to the time left")
                .isLessThanOrEqualTo(Duration.ofSeconds(5));
    }

    // Prevents a caller from doing URL arithmetic on what Porelo hands it.
    @Test
    void aClientIsBuiltFromAWebOrAnApiAddress() {
        var http = new ReplayHttpClient();

        assertThat(
                        GitHubClient.forWeb(
                                        URI.create("https://github.com"),
                                        new Http(http, HttpObserver.NONE))
                                .webRoot())
                .as("github.com is its own web root")
                .isEqualTo(URI.create("https://github.com/"));
        assertThat(
                        GitHubClient.forApi(
                                        URI.create("https://api.github.com"),
                                        new Http(http, HttpObserver.NONE))
                                .webRoot())
                .as("api.github.com belongs to github.com")
                .isEqualTo(URI.create("https://github.com/"));
        assertThat(
                        GitHubClient.forApi(
                                        URI.create("https://ghe.example.org/git/api/v3/"),
                                        new Http(http, HttpObserver.NONE))
                                .webRoot())
                .as("an Enterprise API lies below its web root")
                .isEqualTo(URI.create("https://ghe.example.org/git/"));
        assertThat(
                        GitHubClient.forWeb(
                                        URI.create("https://ghe.example.org/git/"),
                                        new Http(http, HttpObserver.NONE))
                                .deviceCodeEndpoint())
                .as("sign-in lies below the web root")
                .isEqualTo(URI.create("https://ghe.example.org/git/login/device/code"));
        assertThat(
                        GitHubClient.forWeb(
                                        URI.create("https://github.com/"),
                                        new Http(http, HttpObserver.NONE))
                                .accessTokenEndpoint())
                .as("the token endpoint lies below the web root")
                .isEqualTo(URI.create("https://github.com/login/oauth/access_token"));
    }

    // Prevents an Enterprise client from calling github.com's API.
    @Test
    void anEnterpriseWebAddressCallsItsOwnApi() throws Exception {
        var http = new ReplayHttpClient().recording("user");

        GitHubClient.forWeb(
                        URI.create("https://ghe.example.org/"), new Http(http, HttpObserver.NONE))
                .user(TOKEN);

        assertThat(http.requests().getFirst().uri())
                .as("an Enterprise Server answers below api/v3")
                .isEqualTo(URI.create("https://ghe.example.org/api/v3/user"));
    }

    // Prevents a spelling of github.com from being taken for an Enterprise Server, whose API path
    // would get the token, and its web pages and API from lying on different servers.
    @ParameterizedTest
    @ValueSource(
            strings = {"https://github.com:443/", "https://github.com./", "HTTPS://GitHub.com"})
    void everySpellingOfGitHubsWebAddressIsGitHub(String address) throws Exception {
        var http = new ReplayHttpClient().recording("user");
        var client = GitHubClient.forWeb(URI.create(address), new Http(http, HttpObserver.NONE));

        client.user(TOKEN);

        assertThat(client.webRoot()).isEqualTo(URI.create("https://github.com/"));
        assertThat(http.requests().getFirst().uri())
                .isEqualTo(URI.create("https://api.github.com/user"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"https://api.github.com:443/", "https://API.github.com./"})
    void everySpellingOfGitHubsApiAddressIsGitHub(String address) throws Exception {
        var http = new ReplayHttpClient().recording("user");
        var client = GitHubClient.forApi(URI.create(address), new Http(http, HttpObserver.NONE));

        client.user(TOKEN);

        assertThat(client.webRoot()).isEqualTo(URI.create("https://github.com/"));
        assertThat(http.requests().getFirst().uri())
                .isEqualTo(URI.create("https://api.github.com/user"));
    }

    // Prevents a token from going to another port of github.com, or there in clear text.
    @ParameterizedTest
    @ValueSource(strings = {"https://%s:8443/", "http://%s/", "http://%s.:443/"})
    void gitHubOnAnotherPortOrSchemeIsRefused(String address) {
        var http = new Http(new ReplayHttpClient(), HttpObserver.NONE);
        URI web = URI.create(address.formatted("github.com"));

        assertThatExceptionOfType(IllegalArgumentException.class)
                .isThrownBy(() -> GitHubClient.forWeb(web, http));
        assertThatExceptionOfType(IllegalArgumentException.class)
                .isThrownBy(() -> GitHubGraphQl.forWeb(web, http));
        assertThatExceptionOfType(IllegalArgumentException.class)
                .isThrownBy(
                        () ->
                                GitHubClient.forApi(
                                        URI.create(address.formatted("api.github.com")), http));
    }

    // Prevents credentials or extra parts of an address from reaching a request.
    @ParameterizedTest
    @CsvSource({
        "https://user:secret@github.com/",
        "https://github.com/?a=b",
        "https://github.com/#part",
        "ftp://github.com/",
        "https://example.org/not-an-api/"
    })
    void anAddressWithMoreThanAHostAndPathIsRefused(String address) {
        var http = new ReplayHttpClient();

        assertThatExceptionOfType(IllegalArgumentException.class)
                .as("%s is no API address", address)
                .isThrownBy(
                        () ->
                                GitHubClient.forApi(
                                        URI.create(address), new Http(http, HttpObserver.NONE)));
        if (!address.contains("not-an-api")) {
            assertThatExceptionOfType(IllegalArgumentException.class)
                    .as("%s is no web address", address)
                    .isThrownBy(
                            () ->
                                    GitHubClient.forWeb(
                                            URI.create(address),
                                            new Http(http, HttpObserver.NONE)));
        }
    }

    // Prevents a delete GitHub may have done from being repeated or reported as not done.
    @Test
    void aDeleteWithoutAUsableAnswerHasAnUnknownOutcome() {
        var http = new ReplayHttpClient().answer(502, JSON, "{\"message\":\"Server Error\"}");

        var failure =
                catchThrowableOfType(
                        GitHubException.class,
                        () ->
                                new GitHubClient(BASE, new Http(http, HttpObserver.NONE))
                                        .withRetry(Retry.NONE)
                                        .deleteIssueComment(TOKEN, "o", "r", 1));

        assertThat(failure.kind())
                .as("a delete answered 502 may have been done")
                .isEqualTo(FailureKind.WRITE_OUTCOME_UNKNOWN);
    }

    // Prevents a mutation GitHub took from being repeated because its answer had another shape.
    @Test
    void aMutationAnsweredInAnotherShapeHasAnUnknownOutcomeAndAQueryIsMalformed() {
        var mutation =
                new ReplayHttpClient()
                        .answer(200, JSON, "{\"data\":{\"resolveReviewThread\":\"x\"}}");
        var query = new ReplayHttpClient().answer(200, JSON, "{\"data\":{\"repository\":\"x\"}}");

        var written =
                catchThrowableOfType(
                        GitHubException.class,
                        () ->
                                new GitHubGraphQl(BASE, new Http(mutation, HttpObserver.NONE))
                                        .withRetry(Retry.NONE)
                                        .resolveReviewThread(TOKEN, "T1"));
        var read =
                catchThrowableOfType(
                        GitHubException.class,
                        () ->
                                new GitHubGraphQl(BASE, new Http(query, HttpObserver.NONE))
                                        .withRetry(Retry.NONE)
                                        .reviewThreads(TOKEN, "o", "r", 1, null));

        assertThat(written.kind())
                .as("GitHub answered the mutation, so it may have taken it")
                .isEqualTo(FailureKind.WRITE_OUTCOME_UNKNOWN);
        assertThat(read.kind())
                .as("a query's answer of another shape is malformed")
                .isEqualTo(FailureKind.MALFORMED);
    }

    // Prevents a document holding a mutation from being judged a read by how it begins.
    @Test
    void aGraphQlDocumentIsAReadOnlyWithoutAMutation() {
        assertThat(GitHubClient.writes("POST", Map.of("query", "# note\nmutation M { a }")))
                .as("a comment before a mutation does not hide it")
                .isTrue();
        assertThat(GitHubClient.writes("POST", Map.of("query", "query Q { a } mutation M { b }")))
                .as("a mutation after a query makes the document a write")
                .isTrue();
        assertThat(GitHubClient.writes("POST", Map.of("query", "query Q { mutationCount }")))
                .as("a field named like the keyword is no mutation")
                .isFalse();
    }

    // Prevents an oversized refusal from hiding that the token was refused or the thing is missing.
    @Test
    void anOversizedRefusalKeepsItsKind() {
        var body = "{\"message\":\"Not Found\",\"pad\":\"" + "x".repeat(70 * 1024) + "\"}";

        assertThat(readFailing(404, body).kind())
                .as("a 404 stays not found however long its body")
                .isEqualTo(FailureKind.NOT_FOUND);
    }

    // Prevents a later deadline from lengthening the budget an earlier one set.
    @Test
    void aSecondDeadlineNeverExtendsTheFirst() {
        var http = new ReplayHttpClient();
        var client =
                new GitHubClient(BASE, new Http(http, HttpObserver.NONE)).withRetry(Retry.NONE);

        var late =
                catchThrowableOfType(
                        GitHubException.class,
                        () ->
                                client.within(Instant.now().minusSeconds(1))
                                        .within(Instant.now().plusSeconds(60))
                                        .user(TOKEN));

        assertThat(late.kind()).as("the earlier deadline holds").isEqualTo(FailureKind.UNAVAILABLE);
        assertThat(http.requests()).as("nothing went out").isEmpty();
    }

    // Prevents a negative tail from being found only after the whole log was read.
    @Test
    void aNegativeTailIsRefusedBeforeAnythingIsSent() {
        var http = new ReplayHttpClient();

        assertThatExceptionOfType(IllegalArgumentException.class)
                .as("a tail cannot be negative")
                .isThrownBy(
                        () ->
                                new GitHubClient(BASE, new Http(http, HttpObserver.NONE))
                                        .withRetry(Retry.NONE)
                                        .jobLogs(TOKEN, "o", "r", 1, -1));
        assertThat(http.requests()).as("nothing reaches GitHub").isEmpty();
    }

    // Prevents a comment whose answer was lost from being written twice, or a refusal from being
    // taken for a comment that may stand.
    @ParameterizedTest
    @CsvSource({
        "0, WRITE_OUTCOME_UNKNOWN",
        "502, WRITE_OUTCOME_UNKNOWN",
        "403, CREDENTIAL_REFUSED",
        "404, NOT_FOUND",
        "422, REFUSED"
    })
    void aCommentOnAPullRequestIsJudgedByWhatItsAnswerSays(int status, FailureKind kind) {
        String message =
                status == 403
                        ? "{\"message\":\"Resource not accessible by personal access token\"}"
                        : "{\"message\":\"No\"}";
        var http = new ReplayHttpClient().answer(status, JSON, message);
        GitHub github =
                new GitHubClient(BASE, new Http(http, HttpObserver.NONE)).withRetry(Retry.NONE);

        var failure =
                catchThrowableOfType(
                        GitHubException.class,
                        () ->
                                github.createIssueComment(
                                        TOKEN,
                                        "o",
                                        "r",
                                        7,
                                        new IssuesUpdateCommentRequest("Closed by review")));

        assertThat(failure.kind()).as("answered %s", status).isEqualTo(kind);
        assertThat(http.requests()).as("a write is sent once").hasSize(1);
        assertThat(http.requests().getFirst().uri().getPath())
                .isEqualTo("/repos/o/r/issues/7/comments");
        assertThat(GitHubRecordingTest.requestBody(http.requests().getFirst()))
                .isEqualTo("{\"body\":\"Closed by review\"}");
    }
}
