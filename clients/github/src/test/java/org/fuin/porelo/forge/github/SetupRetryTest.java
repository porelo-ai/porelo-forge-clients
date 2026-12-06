package org.fuin.porelo.forge.github;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** What the issue recorder's setup does when GitHub fails it for a moment. */
class SetupRetryTest {
    private static final String TOKEN = "synthetic-setup-token";

    private final List<Duration> waits = new ArrayList<>();
    private final List<String> reports = new ArrayList<>();

    private <T> T run(Callable<T> step) throws Exception {
        return SetupRetry.run("make the field", step, waits::add, reports::add);
    }

    private static Callable<String> failingThen(int failures, GitHubException failure) {
        var calls = new AtomicInteger();
        return () -> {
            if (calls.incrementAndGet() <= failures) throw failure;
            return "done";
        };
    }

    // Prevents a step that succeeds from being slowed or repeated.
    @Test
    void aStepThatSucceedsRunsOnceWithoutAWait() throws Exception {
        var calls = new AtomicInteger();

        assertThat(run(() -> "done" + calls.incrementAndGet())).isEqualTo("done1");
        assertThat(waits).isEmpty();
        assertThat(reports).isEmpty();
    }

    // Prevents one passing GitHub fault from failing a whole recording run.
    @Test
    void anUnavailableGitHubIsTriedAgainWithGrowingWaits() throws Exception {
        var failure = GitHubException.of(FailureKind.UNAVAILABLE, "Service Unavailable", null);

        assertThat(run(failingThen(2, failure))).isEqualTo("done");
        assertThat(waits).containsExactly(Duration.ofSeconds(2), Duration.ofSeconds(4));
        assertThat(reports).hasSize(2).allMatch(line -> line.contains("make the field"));
    }

    // Prevents a rate limit from being met with a request before it ends.
    @Test
    void aRateLimitWaitsItsOwnDelayUpToAMinute() throws Exception {
        var limited =
                GitHubException.of(
                        FailureKind.RATE_LIMITED, "rate limited", Duration.ofSeconds(30));
        var long_ =
                GitHubException.of(FailureKind.RATE_LIMITED, "rate limited", Duration.ofHours(1));

        run(failingThen(1, limited));
        run(failingThen(1, long_));

        assertThat(waits).containsExactly(Duration.ofSeconds(30), Duration.ofSeconds(60));
    }

    // Prevents a lasting fault from hiding behind endless tries or losing what came before.
    @Test
    void aFaultThatLastsFailsAfterFourTriesWithTheEarlierOnes() {
        var calls = new AtomicInteger();
        Callable<String> failing =
                () -> {
                    throw GitHubException.of(
                            FailureKind.UNAVAILABLE,
                            "Bad Gateway " + calls.incrementAndGet(),
                            null);
                };

        var thrown = catchThrowableOfType(GitHubException.class, () -> run(failing));

        assertThat(thrown).hasMessage("Bad Gateway 4");
        assertThat(thrown.getSuppressed())
                .as("the three earlier failures")
                .extracting(Throwable::getMessage)
                .containsExactly("Bad Gateway 1", "Bad Gateway 2", "Bad Gateway 3");
        assertThat(waits)
                .containsExactly(
                        Duration.ofSeconds(2), Duration.ofSeconds(4), Duration.ofSeconds(8));
        assertThat(reports).hasSize(3);
    }

    // Prevents a defect of the run, or a write that may have been taken, from being repeated.
    @Test
    void aRefusalOrAnUnknownWriteFailsAtOnce() {
        for (var kind :
                List.of(
                        FailureKind.REFUSED,
                        FailureKind.CREDENTIAL_REFUSED,
                        FailureKind.NOT_FOUND,
                        FailureKind.MALFORMED,
                        FailureKind.WRITE_OUTCOME_UNKNOWN)) {
            var failure = GitHubException.of(kind, "refused", null);

            assertThatExceptionOfType(GitHubException.class)
                    .as("%s is not tried again", kind)
                    .isThrownBy(() -> run(failingThen(1, failure)));
        }
        assertThat(waits).isEmpty();
    }

    // Prevents a write that checks first from failing on a lost answer it can see through.
    @Test
    void aCheckedWriteIsTriedAgainAfterAnUnknownOutcome() throws Exception {
        var lost = GitHubException.of(FailureKind.WRITE_OUTCOME_UNKNOWN, "Bad Gateway", null);

        String done =
                SetupRetry.runChecked(
                        "make the field", failingThen(1, lost), waits::add, reports::add);

        assertThat(done).isEqualTo("done");
        assertThat(waits).containsExactly(Duration.ofSeconds(2));
    }

    // Prevents an interrupted run from going on with its tries.
    @Test
    void anInterruptedWaitIsPassedOn() {
        var failure = GitHubException.of(FailureKind.UNAVAILABLE, "Service Unavailable", null);

        assertThatExceptionOfType(InterruptedException.class)
                .isThrownBy(
                        () ->
                                SetupRetry.run(
                                        "make the field",
                                        failingThen(1, failure),
                                        wait -> {
                                            throw new InterruptedException();
                                        },
                                        reports::add));
    }

    // Prevents a report line from carrying a credential a failure's words may hold.
    @Test
    void theReportLineNamesTheFailureAndNoToken() throws Exception {
        var failure =
                GitHubException.of(FailureKind.UNAVAILABLE, "failed for token " + TOKEN, null);

        run(failingThen(1, failure));

        assertThat(reports.getFirst())
                .contains("make the field", "try 1", "UNAVAILABLE")
                .doesNotContain(TOKEN);
    }

    // Prevents a field whose making answered nothing from being made a second time on the next try.
    @Test
    void aFieldMadeUnderALostAnswerIsNotMadeAgain() throws Exception {
        var fields = new java.util.HashSet<String>(Set.of("Title"));
        var creates = new AtomicInteger();
        var lost = GitHubException.of(FailureKind.WRITE_OUTCOME_UNKNOWN, "Bad Gateway", null);

        SetupRetry.runChecked(
                "make the field Kind",
                () ->
                        SetupRetry.createUnlessPresent(
                                "Kind",
                                () -> Set.copyOf(fields),
                                () -> {
                                    fields.add("Kind");
                                    if (creates.incrementAndGet() == 1) throw lost;
                                }),
                waits::add,
                reports::add);

        assertThat(creates).as("GitHub made the field on the first try").hasValue(1);
        assertThat(waits).hasSize(1);
    }

    // Prevents the by-name read from missing a field the project's answer names.
    @Test
    void theFieldReadNamesEveryFieldOfTheAnswer() throws Exception {
        var answer =
                new ObjectMapper()
                        .readTree(
                                """
                                {"node": {"fields": {"nodes": [{"name": "Title"}, {"name": "Kind"}, {}]}}}
                                """);

        assertThat(GitHubIssueScenario.fieldNames(answer)).contains("Title", "Kind");
    }

    // Prevents a field made under a lost answer from being made twice.
    @Test
    void aFieldThatExistsIsNotMadeAgain() throws Exception {
        var made = new AtomicInteger();

        boolean createdPresent =
                SetupRetry.createUnlessPresent(
                        "Kind", () -> Set.of("Kind", "Title"), made::incrementAndGet);
        boolean createdAbsent =
                SetupRetry.createUnlessPresent("Key", () -> Set.of("Title"), made::incrementAndGet);

        assertThat(createdPresent).as("a present field is kept").isFalse();
        assertThat(createdAbsent).as("an absent one is made").isTrue();
        assertThat(made).hasValue(1);
    }
}
