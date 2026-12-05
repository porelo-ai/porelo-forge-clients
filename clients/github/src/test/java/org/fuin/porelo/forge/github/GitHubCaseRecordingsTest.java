package org.fuin.porelo.forge.github;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.regex.Pattern;
import org.fuin.porelo.forge.github.replay.ReplayHttpClient;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * The case recordings moved from a caller's tests hold no credential, no private host and no real
 * account, as {@link RecordingScrubber} demands of every recording here.
 */
class GitHubCaseRecordingsTest {
    /** Every case recording, by name. */
    static final List<String> CASES =
            List.of(
                    "absent-branch",
                    "account-github",
                    "account-refused-github",
                    "action-required",
                    "cancelled",
                    "comments-cut-off",
                    "comments-held-bidi",
                    "comments-held-zero-width",
                    "comments-lines",
                    "comments-outside-profile",
                    "comments-pending",
                    "credential-refused",
                    "failed",
                    "failed-tests",
                    "head",
                    "log-tail",
                    "logs-all",
                    "logs-failure",
                    "logs-none",
                    "many-jobs",
                    "many-runs",
                    "no-build",
                    "no-repository",
                    "passed",
                    "post-line",
                    "post-lost-answer",
                    "post-mention",
                    "primary-rate-limited",
                    "pull-request-open-github",
                    "pull-request-opened-github",
                    "pull-request-refused-github",
                    "queued",
                    "rate-limited",
                    "resolve-already-resolved",
                    "resolve-lost-answer",
                    "resolve-open",
                    "resolve-unknown-complete",
                    "resolve-unknown-partial",
                    "running",
                    "shared-logs",
                    "token-error",
                    "token-redirect",
                    "token-refused",
                    "triggers",
                    "unreachable");

    // Public package hosts a recorded build log names; every forge host is below example.org.
    private static final Pattern HOST = Pattern.compile("https?://([A-Za-z0-9.-]+)");
    private static final Pattern EMAIL =
            Pattern.compile("[A-Za-z0-9_.+-]+@([A-Za-z0-9-]+\\.)+[a-z]+");
    private static final Pattern ADDRESS =
            Pattern.compile(
                    "(?<![0-9.])(?:127|10|192\\.168)(?:\\.[0-9]{1,3}){2,3}(?![0-9.])|localhost");

    static List<String> cases() {
        return CASES;
    }

    // Harm: a token, a private host or a real account published with the test sources.
    @ParameterizedTest(name = "{0} is scrubbed")
    @MethodSource("cases")
    void aCaseRecordingHoldsNoCredentialPrivateHostOrRealAccount(String name) throws Exception {
        String text;
        try (var input =
                getClass().getResourceAsStream(ReplayHttpClient.RECORDINGS + name + ".json")) {
            assertThat(input).as("the recording %s exists", name).isNotNull();
            text = new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
        assertThat(GitHubRecorder.CREDENTIAL.matcher(text).find())
                .as("%s holds nothing shaped as a credential", name)
                .isFalse();
        assertThat(HOST.matcher(text).results().map(match -> match.group(1)).distinct())
                .as("%s names forge hosts only below example.org", name)
                .allMatch(
                        host ->
                                host.equals("example.org")
                                        || host.endsWith(".example.org")
                                        || host.endsWith(".apache.org")
                                        || host.equals("central.sonatype.com"));
        assertThat(EMAIL.matcher(text).results().map(match -> match.group()).distinct())
                .as("%s names fixture addresses only", name)
                .allMatch(
                        mail ->
                                mail.endsWith("@example.org")
                                        || mail.endsWith("@example.invalid")
                                        || mail.equals("git@github.com"));
        assertThat(ADDRESS.matcher(text).find())
                .as("%s names no loopback or private address", name)
                .isFalse();
        assertThat(text)
                .as("%s names the fixture accounts, not the recording's", name)
                .doesNotContain("porelo-ai", "porelo-frontend", "porelo-adapters");
    }
}
