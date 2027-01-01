package org.fuin.porelo.forge.forgejo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.forge.forgejo.model.CreateIssueCommentOption;
import org.fuin.porelo.forge.http.Http;
import org.fuin.porelo.forge.http.HttpObserver;
import org.fuin.porelo.forge.http.Retry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

/** What a caller of the interface relies on without seeing Forgejo's wire format. */
class ForgejoInterfaceTest {
    private static final URI BASE = URI.create("https://example.org/forgejo/api/v1/");
    private static final String TOKEN = "synthetic-access-token";
    private static final Map<String, List<String>> JSON =
            Map.of("content-type", List.of("application/json"));

    private static ForgejoException readFailing(int status, String body) {
        var http = new ReplayHttpClient().answer(status, JSON, body);
        return catchThrowableOfType(
                ForgejoException.class,
                () ->
                        new ForgejoClient(BASE, new Http(http, HttpObserver.NONE))
                                .withRetry(Retry.NONE)
                                .user(TOKEN));
    }

    // Prevents a caller from having to read Forgejo's statuses and words to know what happened.
    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            value = {
                "401|{\"message\":\"token is required\"}|CREDENTIAL_REFUSED",
                "403|{\"message\":\"token does not have at least one of required scope(s): [read:user]\"}|CREDENTIAL_REFUSED",
                "403|{\"message\":\"this pull request is locked\"}|REFUSED",
                "404|{\"message\":\"The target couldn't be found.\"}|NOT_FOUND",
                "422|{\"message\":\"Validation failed\"}|REFUSED",
                "500|{\"message\":\"Internal Server Error\"}|UNAVAILABLE",
                "200|not json|MALFORMED"
            })
    void aReadsFailureIsJudgedByItsAnswer(int status, String body, FailureKind kind) {
        assertThat(readFailing(status, body).kind())
                .as("a read answered %s means %s", status, kind)
                .isEqualTo(kind);
    }

    // Prevents a caller from waiting without a time when Forgejo limits the rate.
    @Test
    void aRateLimitIsJudgedAsSuchAndNamesAWait() {
        var failure = readFailing(429, "{\"message\":\"rate limited\"}");

        assertThat(failure.kind()).as("a 429 limits the rate").isEqualTo(FailureKind.RATE_LIMITED);
        assertThat(failure.delay()).as("a rate limit always names a wait").isNotNull();
    }

    // Prevents a write Forgejo may have taken from being repeated.
    @Test
    void aWriteWithoutARefusalHasAnUnknownOutcome() {
        var http =
                new ReplayHttpClient().answer(500, JSON, "{\"message\":\"Internal Server Error\"}");

        var failure =
                catchThrowableOfType(
                        ForgejoException.class,
                        () ->
                                new ForgejoClient(BASE, new Http(http, HttpObserver.NONE))
                                        .withRetry(Retry.NONE)
                                        .deleteIssueComment(TOKEN, "o", "r", 1));

        assertThat(failure.kind())
                .as("a delete answered 500 may have been taken")
                .isEqualTo(FailureKind.WRITE_OUTCOME_UNKNOWN);
    }

    // Prevents a broken token from leaving the machine or reading as a programming error.
    @Test
    void aMalformedTokenIsARefusedCredentialAndNothingIsSent() {
        var http = new ReplayHttpClient();

        var failure =
                catchThrowableOfType(
                        ForgejoException.class,
                        () ->
                                new ForgejoClient(BASE, new Http(http, HttpObserver.NONE))
                                        .withRetry(Retry.NONE)
                                        .user("bad token"));

        assertThat(failure.kind())
                .as("a token with a space is refused")
                .isEqualTo(FailureKind.CREDENTIAL_REFUSED);
        assertThat(http.requests).as("nothing reaches Forgejo").isEmpty();
    }

    // Prevents a caller's fake from throwing a failure the real client could not.
    @ParameterizedTest
    @EnumSource(FailureKind.class)
    void aFailureMadeForAKindHasThatKind(FailureKind kind) {
        var failure = ForgejoException.of(kind, "said", null);

        assertThat(failure.kind()).as("of(%s) gives that kind back", kind).isEqualTo(kind);
        assertThat(failure.delay() != null)
                .as("only a rate limit names a wait")
                .isEqualTo(kind == FailureKind.RATE_LIMITED);
    }

    // Prevents a log's tail from starting inside a character.
    @Test
    void aLogsLastBytesStartAtAWholeCharacter() {
        var log = new JobLog("ab€cd", false);

        assertThat(log.last(4))
                .as("the euro sign does not fit in four bytes with two letters")
                .isEqualTo(new JobLog("cd", true));
        assertThat(log.last(100)).as("a short log stays whole").isSameAs(log);
    }

    // Prevents a page larger than Forgejo answers from ending a list at Forgejo's own maximum.
    @Test
    void aListingAsksPagesForgejoAnswersWhole() {
        var asked = new ArrayList<List<Integer>>();

        var listing =
                Listing.read(
                        120,
                        (page, size) -> {
                            asked.add(List.of(page, size));
                            return new Page<>(
                                    Collections.nCopies(page < 3 ? size : 20, page), page < 3);
                        });

        assertThat(asked)
                .as("pages of at most 50, Forgejo's default maximum")
                .containsExactly(List.of(1, 50), List.of(2, 50), List.of(3, 50));
        assertThat(listing.whole()).isTrue();
        assertThat(listing.items()).hasSize(120);
    }

    // Prevents a run beyond the most from being taken as absent.
    @Test
    void aListingSaysWhetherItWasReadWhole() {
        assertThat(Listing.read(2, (page, size) -> new Page<>(List.of(1, 2, 3), true)))
                .as("more than the most is cut")
                .isEqualTo(new Listing<>(List.of(1, 2), false));
        assertThat(Listing.read(5, (page, size) -> new Page<>(List.of(1), false)))
                .as("a last page ends the list")
                .isEqualTo(new Listing<>(List.of(1), true));
    }

    // Prevents one call from outliving the budget its caller keeps across several.
    @Test
    void aDeadlineCutsEachRequestsTimeoutAndSendsNothingOnceItPassed() {
        var http = new ReplayHttpClient().answer(200, JSON, "{\"login\":\"x\",\"id\":1}");
        Forgejo client =
                new ForgejoClient(BASE, new Http(http, HttpObserver.NONE)).withRetry(Retry.NONE);

        var late =
                catchThrowableOfType(
                        ForgejoException.class,
                        () -> client.within(Instant.MIN).withMostAnswerBytes(4096).user(TOKEN));
        assertThat(late.kind())
                .as("a passed deadline sends nothing")
                .isEqualTo(FailureKind.UNAVAILABLE);
        assertThat(http.requests).as("nothing went out after the deadline").isEmpty();

        client.withMostAnswerBytes(4096).within(Instant.now().plusSeconds(5)).user(TOKEN);
        assertThat(http.requests.getFirst().timeout().orElseThrow())
                .as("the request's timeout is cut to the time left")
                .isLessThanOrEqualTo(Duration.ofSeconds(5));
    }

    // Prevents a caller from doing URL arithmetic on what Porelo hands it.
    @Test
    void aClientIsBuiltFromAWebOrAnApiAddress() {
        var http = new ReplayHttpClient();
        var web = URI.create("https://example.org/forgejo/");

        assertThat(
                        ForgejoClient.forWeb(
                                        URI.create("https://example.org/forgejo"),
                                        new Http(http, HttpObserver.NONE))
                                .webRoot())
                .as("the web root keeps its path")
                .isEqualTo(web);
        assertThat(ForgejoClient.forApi(BASE, new Http(http, HttpObserver.NONE)).webRoot())
                .as("the API lies at api/v1 below the web root")
                .isEqualTo(web);
        assertThat(ForgejoClient.forWeb(web, new Http(http, HttpObserver.NONE)).authorizeEndpoint())
                .as("sign-in lies below the web root")
                .isEqualTo(URI.create("https://example.org/forgejo/login/oauth/authorize"));
        assertThat(
                        ForgejoClient.forWeb(web, new Http(http, HttpObserver.NONE))
                                .accessTokenEndpoint())
                .as("the token endpoint lies below the web root")
                .isEqualTo(URI.create("https://example.org/forgejo/login/oauth/access_token"));
    }

    // Prevents one server from being taken for two by the spelling of its address.
    @ParameterizedTest
    @ValueSource(
            strings = {
                "https://example.org:443/forgejo",
                "https://example.org./forgejo/",
                "https://Example.org/forgejo"
            })
    void everySpellingOfAnAddressGivesOneWebRoot(String address) {
        var http = new Http(new ReplayHttpClient(), HttpObserver.NONE);
        URI web = URI.create("https://example.org/forgejo/");

        assertThat(ForgejoClient.forWeb(URI.create(address), http).webRoot()).isEqualTo(web);
        assertThat(
                        ForgejoClient.forApi(
                                        URI.create(address.replaceAll("/$", "") + "/api/v1"), http)
                                .webRoot())
                .isEqualTo(web);
    }

    // Prevents a person from being sent to sign in, or a key page from being read, at an address
    // guessed from a base that is no Forgejo API.
    @Test
    void aBaseThatIsNoApiHasNoWebRoot() {
        var http = new ReplayHttpClient();
        var client =
                new ForgejoClient(
                        URI.create("https://example.org/custom/"),
                        new Http(http, HttpObserver.NONE));

        for (org.assertj.core.api.ThrowableAssert.ThrowingCallable call :
                java.util.List.<org.assertj.core.api.ThrowableAssert.ThrowingCallable>of(
                        client::webRoot,
                        client::authorizeEndpoint,
                        client::accessTokenEndpoint,
                        () -> client.plainKeys("alice"))) {
            assertThatExceptionOfType(IllegalStateException.class).isThrownBy(call);
        }
        assertThat(http.requests).as("nothing sent").isEmpty();
    }

    // Prevents credentials or extra parts of an address from reaching a request.
    @ParameterizedTest
    @CsvSource({
        "https://user:secret@example.org/api/v1/",
        "https://example.org/api/v1/?a=b",
        "https://example.org/api/v1/#part",
        "ftp://example.org/api/v1/"
    })
    void anAddressWithMoreThanAHostAndPathIsRefused(String address) {
        var http = new ReplayHttpClient();

        assertThatExceptionOfType(IllegalArgumentException.class)
                .as("%s is no API address", address)
                .isThrownBy(
                        () ->
                                ForgejoClient.forApi(
                                        URI.create(address), new Http(http, HttpObserver.NONE)));
        assertThatExceptionOfType(IllegalArgumentException.class)
                .as("%s is no web address", address)
                .isThrownBy(
                        () ->
                                ForgejoClient.forWeb(
                                        URI.create(address.replace("api/v1/", "")),
                                        new Http(http, HttpObserver.NONE)));
    }

    // Prevents an empty page that says more follows from being taken for the list's end.
    @Test
    void anEmptyPageThatSaysMoreFollowsLeavesTheListUnread() {
        assertThat(Listing.read(5, (page, size) -> new Page<>(List.<Integer>of(), true)).whole())
                .as("Forgejo said more follows")
                .isFalse();
    }

    // Prevents a later deadline from lengthening the budget an earlier one set.
    @Test
    void aSecondDeadlineNeverExtendsTheFirst() {
        var http = new ReplayHttpClient();

        var late =
                catchThrowableOfType(
                        ForgejoException.class,
                        () ->
                                new ForgejoClient(BASE, new Http(http, HttpObserver.NONE))
                                        .withRetry(Retry.NONE)
                                        .within(Instant.now().minusSeconds(1))
                                        .within(Instant.now().plusSeconds(60))
                                        .user(TOKEN));

        assertThat(late.kind()).as("the earlier deadline holds").isEqualTo(FailureKind.UNAVAILABLE);
        assertThat(http.requests).as("nothing went out").isEmpty();
    }

    // Prevents a negative tail from being found only after the whole log was read.
    @Test
    void aNegativeTailIsRefusedBeforeAnythingIsSent() {
        var http = new ReplayHttpClient();

        assertThatExceptionOfType(IllegalArgumentException.class)
                .as("a tail cannot be negative")
                .isThrownBy(
                        () ->
                                new ForgejoClient(BASE, new Http(http, HttpObserver.NONE))
                                        .withRetry(Retry.NONE)
                                        .jobLogs(TOKEN, "o", "r", 1, -1));
        assertThat(http.requests).as("nothing reaches Forgejo").isEmpty();
    }

    // Prevents a comment whose answer was lost from being written twice, or a refusal from being
    // taken for a comment that may stand.
    @ParameterizedTest
    @CsvSource({
        "-1, UNAVAILABLE",
        "0, WRITE_OUTCOME_UNKNOWN",
        "500, WRITE_OUTCOME_UNKNOWN",
        "401, CREDENTIAL_REFUSED",
        "404, NOT_FOUND",
        "422, REFUSED"
    })
    void aCommentOnAPullRequestIsJudgedByWhatItsAnswerSays(int status, FailureKind kind)
            throws Exception {
        // -1: the connection is refused, so nothing was sent; 0: it is lost after sending.
        var http =
                switch (status) {
                    case -1 -> new ReplayHttpClient().lost(new ConnectException("Refused"));
                    case 0 -> new ReplayHttpClient().lost(new IOException("Lost before an answer"));
                    default -> new ReplayHttpClient().answer(status, JSON, "{\"message\":\"No\"}");
                };
        Forgejo forgejo =
                new ForgejoClient(BASE, new Http(http, HttpObserver.NONE)).withRetry(Retry.NONE);

        var failure =
                catchThrowableOfType(
                        ForgejoException.class,
                        () ->
                                forgejo.createIssueComment(
                                        TOKEN,
                                        "o",
                                        "r",
                                        7,
                                        new CreateIssueCommentOption("Closed by review", null)));

        assertThat(failure.kind()).as("answered %s", status).isEqualTo(kind);
        assertThat(http.requests).as("a write is sent once").hasSize(1);
        assertThat(http.requests.getFirst().uri().getPath())
                .isEqualTo("/forgejo/api/v1/repos/o/r/issues/7/comments");
        assertThat(
                        ForgejoJson.mapper(Strictness.LENIENT)
                                .readTree(
                                        ForgejoRecordingTest.requestBody(http.requests.getFirst()))
                                .path("body")
                                .asText())
                .isEqualTo("Closed by review");
    }
}
