package org.fuin.porelo.forge.github;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import java.net.URI;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.forge.github.replay.ReplayHttpClient;
import org.fuin.porelo.forge.http.Http;
import org.fuin.porelo.forge.http.HttpObserver;
import org.junit.jupiter.api.Test;

/** What a caller learns of a token: its scopes, and why GitHub refused it. */
class GitHubTokenTest {
    private static final URI BASE = GitHubRecordingTest.BASE;
    private static final String USER =
            "{\"login\":\"octocat\",\"id\":1,\"type\":\"User\",\"user_view_type\":\"public\"}";

    // Prevents a classic token's scopes from being lost or read with their spaces.
    @Test
    void aClassicTokensScopesAreReadFromItsUserAnswer() throws Exception {
        var http =
                new ReplayHttpClient()
                        .answer(
                                200,
                                Map.of(
                                        "content-type",
                                        List.of("application/json"),
                                        "x-oauth-scopes",
                                        List.of("repo, read:org, admin:public_key")),
                                USER);

        var scopes =
                new GitHubClient(BASE, new Http(http, HttpObserver.NONE), Strictness.LENIENT)
                        .scopes("token");

        assertThat(scopes).contains(List.of("repo", "read:org", "admin:public_key"));
        assertThat(http.requests().getFirst().uri().getPath()).isEqualTo("/user");
    }

    // Prevents a token GitHub names no scopes for from reading as one that holds none.
    @Test
    void aTokenWithoutScopesSaysNothing() throws Exception {
        var http =
                new ReplayHttpClient()
                        .answer(200, Map.of("content-type", List.of("application/json")), USER);

        assertThat(
                        new GitHubClient(
                                        BASE, new Http(http, HttpObserver.NONE), Strictness.LENIENT)
                                .scopes("token"))
                .isEmpty();
    }

    // Prevents a classic token that holds no scope from reading as untold.
    @Test
    void aClassicTokenWithoutAnyScopeHoldsAnEmptyList() throws Exception {
        var http =
                new ReplayHttpClient()
                        .answer(
                                200,
                                Map.of(
                                        "content-type",
                                        List.of("application/json"),
                                        "x-oauth-scopes",
                                        List.of("")),
                                USER);

        assertThat(
                        new GitHubClient(
                                        BASE, new Http(http, HttpObserver.NONE), Strictness.LENIENT)
                                .scopes("token"))
                .contains(List.of());
    }

    // Prevents single sign-on from reading as a missing permission, or the reverse.
    @Test
    void singleSignOnIsToldApartFromAMissingPermission() {
        var sso =
                GitHubException.refused(
                        403,
                        "Resource protected by organization SAML enforcement. You must grant your"
                                + " Personal Access token access to this organization.");
        var missing =
                GitHubException.refused(403, "Resource not accessible by personal access token");

        assertThat(sso.kind()).isEqualTo(FailureKind.CREDENTIAL_REFUSED);
        assertThat(sso.singleSignOnRequired()).isTrue();
        assertThat(missing.kind()).isEqualTo(FailureKind.CREDENTIAL_REFUSED);
        assertThat(missing.singleSignOnRequired()).isFalse();
    }

    private static final String SSO_TOKEN = "synthetic-sso-token-value";
    private static final String SSO_URL =
            "https://github.com/orgs/acme/sso?authorization_request=A1B2C3";

    private static GitHubException refusedWith(Map<String, List<String>> headers, String message) {
        var http = new ReplayHttpClient().answer(403, headers, "{\"message\":\"" + message + "\"}");
        return org.assertj.core.api.Assertions.catchThrowableOfType(
                GitHubException.class,
                () ->
                        new GitHubClient(
                                        BASE, new Http(http, HttpObserver.NONE), Strictness.LENIENT)
                                .scopes(SSO_TOKEN));
    }

    // Prevents a token the organization's single sign-on refuses from reading as a missing
    // permission when GitHub says so in its header alone, and gives the page that authorizes it.
    @Test
    void theSingleSignOnHeaderNamesTheAuthorizationPage() {
        var refused =
                refusedWith(
                        Map.of("x-github-sso", List.of("required; url=" + SSO_URL)),
                        "Some new wording");

        assertThat(refused.singleSignOnRequired()).as("the header says so").isTrue();
        assertThat(refused.kind()).isEqualTo(FailureKind.CREDENTIAL_REFUSED);
        assertThat(refused.singleSignOnUrl()).as("the page that authorizes").isEqualTo(SSO_URL);
        assertThat(refused.getMessage() + refused)
                .as("the one-time page is in no message")
                .doesNotContain("authorization_request");
    }

    // Prevents the message's own form from losing its meaning where no header comes.
    @Test
    void theSingleSignOnMessageAloneStillTells() {
        var refused =
                refusedWith(
                        Map.of(),
                        "Resource protected by organization SAML enforcement. You must grant your"
                                + " Personal Access token access to this organization.");

        assertThat(refused.singleSignOnRequired()).isTrue();
        assertThat(refused.singleSignOnUrl()).as("no header, no page").isNull();
    }

    // Prevents a caller from sending a person to a page that is not GitHub's own, or that holds
    // the request's credential.
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(
            strings = {
                "required; url=http://github.com/orgs/acme/sso?authorization_request=A1",
                "required; url=https://github.com.evil.example/orgs/acme/sso",
                "required; url=https://evil.example/github.com",
                "required; url=https://someone@github.com/orgs/acme/sso",
                "required; url=https://github.com:8443/orgs/acme/sso",
                "required; url=not a url",
                "required; url=",
                "required",
                "url=https://github.com/orgs/acme/sso",
                "required; url=https://github.com/orgs/acme/sso?authorization_request=" + SSO_TOKEN,
                "partial-results; organizations=1,2",
                "required; url=https://GITHUB.COM/orgs/acme/sso",
                "required; url=https://github.com./orgs/acme/sso",
                "required; url=https://github.com\\@evil.example/orgs/acme/sso",
                "required; url=https://github.com/orgs/acme /sso",
                "required; url=https://github.com/settings/tokens",
                "required; url=https://github.com/login/oauth/authorize?client_id=x",
                "required; url=https://github.com/orgs/acme/sso/../../evil",
                "required; url=https://github.com/orgs/acme/sso\u202e",
                "required; url=https://github.com/orgs/acme/sso,required;url=https://evil.example"
            })
    void anUnfitSingleSignOnHeaderGivesNoPage(String header) {
        var refused = refusedWith(Map.of("x-github-sso", List.of(header)), "Some new wording");

        assertThat(refused.singleSignOnUrl()).as("%s gives no page", header).isNull();
        assertThat(refused.singleSignOnRequired())
                .as("%s alone does not say single sign-on is required", header)
                .isFalse();
    }

    // Prevents a list answer that names organizations it left out from reading as a refusal.
    @Test
    void aPartialListAnswerIsReadAsAnyOther() {
        var http =
                new ReplayHttpClient()
                        .answer(
                                200,
                                Map.of(
                                        "x-github-sso",
                                        List.of("partial-results; organizations=1,2"),
                                        "x-oauth-scopes",
                                        List.of("repo")),
                                "{\"login\":\"someone\"}");

        assertThat(
                        new GitHubClient(
                                        BASE, new Http(http, HttpObserver.NONE), Strictness.LENIENT)
                                .scopes(SSO_TOKEN))
                .as("the answer is read as any other")
                .contains(List.of("repo"));
    }

    // Prevents the one-time page from reaching a text the words make of themselves.
    @Test
    void theWordsNameNoPage() {
        var headers =
                java.net.http.HttpHeaders.of(
                        Map.of("x-github-sso", List.of("required; url=" + SSO_URL)),
                        (a, b) -> true);

        var words = GitHubWords.rest(headers, null, List.of(SSO_TOKEN));

        assertThat(words.singleSignOnUrl()).isEqualTo(SSO_URL);
        assertThat(words.toString()).doesNotContain("authorization_request").contains("given");
    }

    // Prevents an answer too long to read from giving a page no credential was checked against.
    @Test
    void anAnswerTooLongToReadGivesNoPage() {
        var http =
                new ReplayHttpClient()
                        .answer(
                                403,
                                Map.of("x-github-sso", List.of("required; url=" + SSO_URL)),
                                "{\"message\":\"" + "x".repeat(70 * 1024) + "\"}");

        var refused =
                org.assertj.core.api.Assertions.catchThrowableOfType(
                        GitHubException.class,
                        () ->
                                new GitHubClient(
                                                BASE,
                                                new Http(http, HttpObserver.NONE),
                                                Strictness.LENIENT)
                                        .scopes(SSO_TOKEN));

        assertThat(refused.singleSignOnUrl()).isNull();
    }

    // Prevents a caller's test from faking a page the client would never give.
    @Test
    void aFakeSingleSignOnRefusalCarriesOnlyAFitPage() {
        var fake = GitHubException.refusedForSingleSignOn("Some new wording", SSO_URL);

        assertThat(fake.singleSignOnRequired()).isTrue();
        assertThat(fake.singleSignOnUrl()).isEqualTo(SSO_URL);
        assertThat(fake.kind()).isEqualTo(FailureKind.CREDENTIAL_REFUSED);
        assertThat(fake.status()).isEqualTo(403);
        assertThatIllegalArgumentException()
                .isThrownBy(
                        () ->
                                GitHubException.refusedForSingleSignOn(
                                        "Some new wording", "https://evil.example/orgs/a/sso"));
    }

    // Prevents a refusal with neither the header nor the message from reading as single sign-on.
    @Test
    void aRefusalWithNeitherIsNoSingleSignOn() {
        var refused = refusedWith(Map.of(), "Resource not accessible by personal access token");

        assertThat(refused.singleSignOnRequired()).isFalse();
        assertThat(refused.singleSignOnUrl()).isNull();
    }

    // Prevents a caller's test from making a refusal the client could never throw.
    @Test
    void aRefusalIsJudgedByItsStatus() {
        assertThat(GitHubException.refused(422, "Validation Failed").kind())
                .isEqualTo(FailureKind.REFUSED);
        assertThat(GitHubException.refused(404, "Not Found").kind())
                .isEqualTo(FailureKind.NOT_FOUND);
        assertThat(GitHubException.refused(422, "Validation Failed").status()).isEqualTo(422);
        assertThat(GitHubException.refused(503, "Service Unavailable").kind())
                .isEqualTo(FailureKind.UNAVAILABLE);
        assertThatIllegalArgumentException().isThrownBy(() -> GitHubException.refused(200, "OK"));
    }
}
