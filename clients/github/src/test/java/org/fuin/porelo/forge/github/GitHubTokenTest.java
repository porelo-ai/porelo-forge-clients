package org.fuin.porelo.forge.github;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import java.net.URI;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.forge.github.replay.ReplayHttpClient;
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

        var scopes = new GitHubClient(BASE, http, Strictness.LENIENT).scopes("token");

        assertThat(scopes).contains(List.of("repo", "read:org", "admin:public_key"));
        assertThat(http.requests().getFirst().uri().getPath()).isEqualTo("/user");
    }

    // Prevents a token GitHub names no scopes for from reading as one that holds none.
    @Test
    void aTokenWithoutScopesSaysNothing() throws Exception {
        var http =
                new ReplayHttpClient()
                        .answer(200, Map.of("content-type", List.of("application/json")), USER);

        assertThat(new GitHubClient(BASE, http, Strictness.LENIENT).scopes("token")).isEmpty();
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

        assertThat(new GitHubClient(BASE, http, Strictness.LENIENT).scopes("token"))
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
