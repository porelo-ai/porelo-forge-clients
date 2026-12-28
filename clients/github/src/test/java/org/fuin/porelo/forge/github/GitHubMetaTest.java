package org.fuin.porelo.forge.github;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

import java.util.List;
import java.util.Map;
import org.fuin.porelo.forge.github.replay.ReplayHttpClient;
import org.fuin.porelo.forge.http.Http;
import org.fuin.porelo.forge.http.HttpObserver;
import org.fuin.porelo.forge.http.Retry;
import org.junit.jupiter.api.Test;

class GitHubMetaTest {
    private static final Map<String, List<String>> JSON_TYPE =
            Map.of("content-type", List.of("application/json"));

    // Prevents a host key from being lost or changed, and a token from being sent with a call
    // whose answer is public.
    @Test
    void theHostKeysAndFingerprintsAreReadWithoutAToken() throws Exception {
        var http = new ReplayHttpClient().recording("meta");
        var recorded =
                GitHubJson.mapper(Strictness.STRICT)
                        .readTree(GitHubRecordingTest.recording("meta").path("body").asText());

        var meta =
                new GitHubClient(
                                GitHubRecordingTest.BASE,
                                new Http(http, HttpObserver.NONE),
                                Strictness.STRICT)
                        .withRetry(Retry.NONE)
                        .meta();

        assertThat(meta.sshKeys())
                .as("every recorded host key, whole")
                .hasSizeGreaterThan(1)
                .allMatch(key -> key.matches("(ssh|ecdsa)-[a-z0-9-]+ [A-Za-z0-9+/=]+"))
                .containsExactlyElementsOf(
                        recorded.path("ssh_keys").valueStream().map(key -> key.asText()).toList());
        var fingerprints = recorded.path("ssh_key_fingerprints");
        assertThat(meta.sshKeyFingerprints().SHA256_ED25519())
                .as("the Ed25519 key's fingerprint")
                .isNotBlank()
                .isEqualTo(fingerprints.path("SHA256_ED25519").asText());
        assertThat(meta.sshKeyFingerprints().SHA256_ECDSA())
                .as("the ECDSA key's fingerprint")
                .isNotBlank()
                .isEqualTo(fingerprints.path("SHA256_ECDSA").asText());
        assertThat(meta.sshKeyFingerprints().SHA256_RSA())
                .as("the RSA key's fingerprint")
                .isNotBlank()
                .isEqualTo(fingerprints.path("SHA256_RSA").asText());
        assertThat(http.requests()).as("one request").hasSize(1);
        var request = http.requests().getFirst();
        assertThat(request.method()).isEqualTo("GET");
        assertThat(request.uri()).isEqualTo(GitHubRecordingTest.BASE.resolve("/meta"));
        assertThat(request.headers().firstValue("Authorization")).as("no token is sent").isEmpty();
    }

    // Prevents an instance that publishes no host keys from reading as one with an empty list.
    @Test
    void anInstanceThatPublishesNoHostKeysReadsAsNull() {
        var http =
                new ReplayHttpClient()
                        .answer(200, JSON_TYPE, "{\"verifiable_password_authentication\":true}");

        var meta =
                new GitHubClient(
                                GitHubRecordingTest.BASE,
                                new Http(http, HttpObserver.NONE),
                                Strictness.STRICT)
                        .withRetry(Retry.NONE)
                        .meta();

        assertThat(meta.sshKeys()).as("no host keys named").isNull();
        assertThat(meta.sshKeyFingerprints()).as("no fingerprints named").isNull();
    }

    // Prevents a failed read from passing for an instance that publishes no host keys.
    @Test
    void aSpentLimitAndALostConnectionAreFailures() {
        var limited =
                new ReplayHttpClient()
                        .answer(
                                403,
                                Map.of("x-ratelimit-remaining", List.of("0")),
                                "{\"message\":\"API rate limit exceeded\"}");
        var lost = new ReplayHttpClient().answer(new ReplayHttpClient.Answer(0, Map.of(), ""));

        assertThatExceptionOfType(GitHubException.class)
                .isThrownBy(
                        () ->
                                new GitHubClient(
                                                GitHubRecordingTest.BASE,
                                                new Http(limited, HttpObserver.NONE))
                                        .withRetry(Retry.NONE)
                                        .meta())
                .satisfies(
                        failure -> assertThat(failure.kind()).isEqualTo(FailureKind.RATE_LIMITED))
                .withMessageContaining("rate limit");
        assertThatExceptionOfType(GitHubException.class)
                .isThrownBy(
                        () ->
                                new GitHubClient(
                                                GitHubRecordingTest.BASE,
                                                new Http(lost, HttpObserver.NONE))
                                        .withRetry(Retry.NONE)
                                        .meta())
                .satisfies(
                        failure -> assertThat(failure.kind()).isEqualTo(FailureKind.UNAVAILABLE));
    }

    // Prevents a run of the recorder from sending a second request or a token, which its one
    // allowed request may not carry.
    @Test
    void theRecorderSendsOneRequestWithoutAToken() throws Exception {
        var http = new ReplayHttpClient().recording("meta");

        GitHubMetaRecorder.read(http);

        assertThat(http.requests())
                .as("the one request")
                .singleElement()
                .satisfies(
                        request -> {
                            assertThat(request.uri().getPath()).isEqualTo("/meta");
                            assertThat(request.headers().firstValue("Authorization")).isEmpty();
                        });
    }

    // Prevents the recording from losing a host key when its address lists are cut.
    @Test
    void theRecorderCutsEveryListButTheHostKeys() throws Exception {
        var answer =
                GitHubJson.mapper(Strictness.STRICT)
                        .readTree(
                                "{\"ssh_keys\":[\"a\",\"b\"],\"web\":[\"1\",\"2\",\"3\"],"
                                        + "\"domains\":{\"website\":[\"x\",\"y\"]},\"git\":[]}");

        assertThat(GitHubMetaRecorder.shortened(answer).toString())
                .isEqualTo(
                        "{\"ssh_keys\":[\"a\",\"b\"],\"web\":[\"1\"],"
                                + "\"domains\":{\"website\":[\"x\"]},\"git\":[]}");
    }
}
