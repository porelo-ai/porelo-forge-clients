package org.fuin.porelo.forge.forgejo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.fuin.porelo.forge.forgejo.RecordedCase.TOKEN;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.stream.IntStream;
import org.fuin.porelo.forge.forgejo.model.ActionRun;
import org.fuin.porelo.forge.forgejo.model.ActionRunJob;
import org.junit.jupiter.api.Test;

/**
 * What the adapters' build cases proved of Forgejo 17, replayed from their recordings through the
 * client: runs and their states, jobs and their results, log tails and refusals.
 */
class ForgejoBuildCasesTest {
    private static final String OWNER = "porelo-ai";
    private static final String FRONTEND = "porelo-frontend";
    private static final String ADAPTERS = "porelo-adapters";
    private static final String COMMIT = "0123456789abcdef0123456789abcdef01234567";
    private static final String RED = "e95e5cc23d1b979120b3ca160c40a32514f1bd8b";
    private static final String GREEN = "3b29f5c2cb4f99760a92de863391ed1964e7f179";
    private static final int TAIL = 64 * 1024;

    // A wrong head sends a task to build or review the wrong commit.
    @Test
    void aBranchNamesItsHeadCommit() throws Exception {
        var replay = RecordedCase.of("head");
        var branch = replay.client.branch(TOKEN, OWNER, FRONTEND, "main");
        assertThat(java.util.Objects.requireNonNull(branch.commit()).id())
                .as("the branch's head is the recorded commit")
                .isEqualTo("ce370b8f8b4224fcbcaaf3ce10502d66b9ce2bd6");
        replay.requireReplayedWhole();
    }

    // An absent branch read as a fault would stop a task that should only find nothing.
    @Test
    void anAbsentBranchIsNotFoundWhileItsRepositoryIsThere() throws Exception {
        var replay = RecordedCase.of("absent-branch");
        assertThatExceptionOfType(ForgejoException.class)
                .as("Forgejo answers an absent branch with 404")
                .isThrownBy(
                        () ->
                                replay.client.branch(
                                        TOKEN, OWNER, FRONTEND, "no-such-branch-for-the-suite"))
                .satisfies(
                        failure ->
                                assertThat(failure.kind())
                                        .as("an absent branch is not found")
                                        .isEqualTo(FailureKind.NOT_FOUND));
        assertThat(replay.client.repository(TOKEN, OWNER, FRONTEND))
                .as("the repository itself answers, so only the branch is missing")
                .isNotNull();
        replay.requireReplayedWhole();
    }

    // A missing repository taken for a missing branch would report an empty build instead of a
    // wrong address.
    @Test
    void aMissingRepositoryIsNotFoundForItsBranchAndItself() throws Exception {
        var replay = RecordedCase.of("no-repository");
        String repo = "no-such-repository-for-the-suite";
        assertThatExceptionOfType(ForgejoException.class)
                .as("the branch of a missing repository is not found")
                .isThrownBy(() -> replay.client.branch(TOKEN, OWNER, repo, "main"))
                .satisfies(
                        failure ->
                                assertThat(failure.kind())
                                        .as("Forgejo's 404 for the branch")
                                        .isEqualTo(FailureKind.NOT_FOUND));
        assertThatExceptionOfType(ForgejoException.class)
                .as("the repository itself is not found either")
                .isThrownBy(() -> replay.client.repository(TOKEN, OWNER, repo))
                .satisfies(
                        failure ->
                                assertThat(failure.kind())
                                        .as("Forgejo's 404 for the repository")
                                        .isEqualTo(FailureKind.NOT_FOUND));
        replay.requireReplayedWhole();
    }

    // A refused token taken for a missing branch would hide that the credential must change.
    @Test
    void aRefusedTokenIsACredentialRefusal() throws Exception {
        var replay = RecordedCase.of("credential-refused");
        assertThatExceptionOfType(ForgejoException.class)
                .as("Forgejo answers a token it does not know with 401")
                .isThrownBy(() -> replay.client.branch(TOKEN, OWNER, FRONTEND, "main"))
                .satisfies(
                        failure ->
                                assertThat(failure.kind())
                                        .as("a 401 refuses the credential")
                                        .isEqualTo(FailureKind.CREDENTIAL_REFUSED));
        replay.requireReplayedWhole();
    }

    // A rate limit read as a failure would end a task that only had to wait.
    @Test
    void aRateLimitWaitsAsLongAsItsRetryAfterSays() throws Exception {
        requireRateLimited("rate-limited", Duration.ofSeconds(30));
        requireRateLimited("primary-rate-limited", Duration.ofSeconds(60));
    }

    private static void requireRateLimited(String name, Duration wait) throws Exception {
        var replay = RecordedCase.of(name);
        assertThatExceptionOfType(ForgejoException.class)
                .as("%s: a 429 fails the call", name)
                .isThrownBy(() -> replay.client.runsUpTo(TOKEN, OWNER, FRONTEND, COMMIT, 50))
                .satisfies(
                        failure -> {
                            assertThat(failure.kind())
                                    .as("%s: a 429 is a rate limit", name)
                                    .isEqualTo(FailureKind.RATE_LIMITED);
                            assertThat(failure.delay())
                                    .as("%s: the wait is the answer's Retry-After", name)
                                    .isEqualTo(wait);
                        });
        replay.requireReplayedWhole();
    }

    // An unreachable forge read as an empty build would report a verdict nobody made.
    @Test
    void anUnreachableForgeIsUnavailableAndNothingWasDelivered() throws Exception {
        var replay = RecordedCase.of("unreachable");
        assertThatExceptionOfType(ForgejoException.class)
                .as("a refused connection fails the call")
                .isThrownBy(() -> replay.client.runsUpTo(TOKEN, OWNER, FRONTEND, COMMIT, 50))
                .satisfies(
                        failure -> {
                            assertThat(failure.kind())
                                    .as("a forge that cannot be reached is unavailable")
                                    .isEqualTo(FailureKind.UNAVAILABLE);
                            assertThat(failure.delivery())
                                    .as("a connection never made sent nothing")
                                    .isEqualTo(Delivery.NOT_SENT);
                        });
        replay.requireReplayedWhole();
    }

    // A commit without runs read as passed would release work nothing built.
    @Test
    void aCommitWithoutABuildHasNoRunsReadWhole() throws Exception {
        var replay = RecordedCase.of("no-build");
        var runs =
                replay.client.runsUpTo(
                        TOKEN, OWNER, FRONTEND, "0000000000000000000000000000000000000000", 50);
        assertThat(runs.items()).as("the commit has no run").isEmpty();
        assertThat(runs.whole()).as("the empty list was read whole").isTrue();
        replay.requireReplayedWhole();
    }

    // An outstanding run read as finished would give a verdict too early.
    @Test
    void waitingRunsAreReadWithTheirTriggers() throws Exception {
        var replay = RecordedCase.of("queued");
        var runs = replay.client.runsUpTo(TOKEN, OWNER, FRONTEND, COMMIT, 50);
        assertThat(runs.items())
                .as("both runs wait, one pushed and one for a pull request")
                .extracting(
                        ActionRun::workflowId, ActionRun::status, ActionRun::event, ActionRun::id)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple("wait.yml", "waiting", "push", 10L),
                        org.assertj.core.groups.Tuple.tuple(
                                "wait.yml", "waiting", "pull_request", 3L));
        assertThat(runs.whole()).as("the list was read whole").isTrue();
        replay.requireReplayedWhole();
    }

    // A running build read as finished would give a verdict too early.
    @Test
    void aRunningRunIsReadAsRunning() throws Exception {
        var replay = RecordedCase.of("running");
        var runs = replay.client.runsUpTo(TOKEN, OWNER, FRONTEND, COMMIT, 50);
        assertThat(runs.items())
                .as("the one run is running")
                .extracting(ActionRun::workflowId, ActionRun::status, ActionRun::id)
                .containsExactly(org.assertj.core.groups.Tuple.tuple("long.yml", "running", 10L));
        replay.requireReplayedWhole();
    }

    // A state the reader does not know taken for success would release unapproved work.
    @Test
    void aRunAwaitingApprovalKeepsItsOwnState() throws Exception {
        var replay = RecordedCase.of("action-required");
        var runs =
                replay.client.runsUpTo(
                        TOKEN,
                        OWNER,
                        "porelo-buildtools",
                        "7759386cb7f4df607556bc6bf73713181a45c3d0",
                        50);
        assertThat(runs.items())
                .as("the run waits for approval, a state of its own")
                .extracting(ActionRun::workflowId, ActionRun::status)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple("check.yml", "action_required"));
        replay.requireReplayedWhole();
    }

    // A passed build misread would hold back work that may go on.
    @Test
    void aPassedBuildHasOneSuccessfulRunAndJob() throws Exception {
        var replay = RecordedCase.of("passed");
        var runs = replay.client.runsUpTo(TOKEN, OWNER, FRONTEND, GREEN, 50);
        assertThat(runs.items())
                .as("one successful run")
                .extracting(ActionRun::workflowId, ActionRun::status, ActionRun::id)
                .containsExactly(org.assertj.core.groups.Tuple.tuple("wait.yml", "success", 1L));
        assertThat(replay.client.jobs(TOKEN, OWNER, FRONTEND, 1))
                .as("its one job succeeded")
                .extracting(ActionRunJob::name, ActionRunJob::status)
                .containsExactly(org.assertj.core.groups.Tuple.tuple("first", "success"));
        replay.requireReplayedWhole();
    }

    // A failed job hidden among passed runs would release a broken build.
    @Test
    void aFailedBuildNamesItsFailedJobAndItsLogTail() throws Exception {
        for (String name : List.of("failed", "logs-failure")) {
            var replay = RecordedCase.of(name);
            requireRedRuns(replay);
            JobLog log = replay.client.jobLogs(TOKEN, OWNER, FRONTEND, 5, TAIL);
            byte[] recorded = replay.body(4).getBytes(StandardCharsets.UTF_8);
            assertThat(log.cut()).as("%s: the recorded log is longer than its tail", name).isTrue();
            assertThat(log.text())
                    .as(
                            "%s: the tail is the recorded log's last bytes from a whole character",
                            name)
                    .isEqualTo(tail(recorded, TAIL));
            assertThat(log.text())
                    .as("%s: the tail holds why the job failed", name)
                    .endsWith("Job 'test' failed\n");
            replay.requireReplayedWhole();
        }
    }

    // Reading logs nobody asked for spends the call's time; none is read here.
    @Test
    void aFailedBuildIsReadWithoutLogs() throws Exception {
        var replay = RecordedCase.of("logs-none");
        requireRedRuns(replay);
        replay.requireReplayedWhole();
    }

    private static void requireRedRuns(RecordedCase replay) {
        var runs = replay.client.runsUpTo(TOKEN, OWNER, FRONTEND, RED, 50);
        assertThat(runs.items())
                .as("%s: three runs, one failed", replay.name)
                .extracting(ActionRun::workflowId, ActionRun::status, ActionRun::id)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple("wait.yml", "success", 6L),
                        org.assertj.core.groups.Tuple.tuple("ok.yml", "success", 5L),
                        org.assertj.core.groups.Tuple.tuple("fail.yml", "failure", 4L));
        assertThat(runs.whole()).as("%s: the list was read whole", replay.name).isTrue();
        assertThat(replay.client.jobs(TOKEN, OWNER, FRONTEND, 4))
                .as("%s: the failed run's job failed", replay.name)
                .extracting(ActionRunJob::id, ActionRunJob::name, ActionRunJob::status)
                .containsExactly(org.assertj.core.groups.Tuple.tuple(5L, "test", "failure"));
        assertThat(replay.client.jobs(TOKEN, OWNER, FRONTEND, 6))
                .as("%s: the waiting workflow's job passed", replay.name)
                .extracting(ActionRunJob::name, ActionRunJob::status)
                .containsExactly(org.assertj.core.groups.Tuple.tuple("first", "success"));
        assertThat(replay.client.jobs(TOKEN, OWNER, FRONTEND, 5))
                .as("%s: both jobs of the passing workflow passed", replay.name)
                .extracting(ActionRunJob::name, ActionRunJob::status)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple("build", "success"),
                        org.assertj.core.groups.Tuple.tuple("lint", "success"));
    }

    // A passing job's log asked for must come whole, not cut.
    @Test
    void aShortLogIsReadWhole() throws Exception {
        var replay = RecordedCase.of("logs-all");
        var runs = replay.client.runsUpTo(TOKEN, OWNER, FRONTEND, GREEN, 50);
        assertThat(runs.items())
                .as("one successful run")
                .extracting(ActionRun::status)
                .containsExactly("success");
        assertThat(replay.client.jobs(TOKEN, OWNER, FRONTEND, 1))
                .as("its job succeeded")
                .extracting(ActionRunJob::name, ActionRunJob::status)
                .containsExactly(org.assertj.core.groups.Tuple.tuple("first", "success"));
        JobLog log = replay.client.jobLogs(TOKEN, OWNER, FRONTEND, 1, TAIL);
        assertThat(log.text()).as("the short log comes whole").isEqualTo(replay.body(2));
        assertThat(log.cut()).as("nothing of it was cut").isFalse();
        replay.requireReplayedWhole();
    }

    // A cancelled build read as passed or failed would give the wrong verdict.
    @Test
    void cancelledRunsAndTheirJobsAreCancelled() throws Exception {
        var replay = RecordedCase.of("cancelled");
        var runs = replay.client.runsUpTo(TOKEN, OWNER, FRONTEND, COMMIT, 50);
        assertThat(runs.items())
                .as("both runs were cancelled")
                .extracting(ActionRun::workflowId, ActionRun::status, ActionRun::id)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple("wait.yml", "cancelled", 3L),
                        org.assertj.core.groups.Tuple.tuple("ok.yml", "cancelled", 2L));
        assertThat(replay.client.jobs(TOKEN, OWNER, FRONTEND, 3))
                .as("the waiting workflow's job was cancelled")
                .extracting(ActionRunJob::name, ActionRunJob::status)
                .containsExactly(org.assertj.core.groups.Tuple.tuple("first", "cancelled"));
        assertThat(replay.client.jobs(TOKEN, OWNER, FRONTEND, 2))
                .as("both jobs of the other workflow were cancelled")
                .extracting(ActionRunJob::name, ActionRunJob::status)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple("build", "cancelled"),
                        org.assertj.core.groups.Tuple.tuple("lint", "cancelled"));
        replay.requireReplayedWhole();
    }

    // A log longer than what is kept must come as its end, where a failure is told.
    @Test
    void aLongLogComesAsItsTail() throws Exception {
        var replay = RecordedCase.of("log-tail");
        assertThat(replay.client.runsUpTo(TOKEN, OWNER, FRONTEND, COMMIT, 50).items())
                .as("one failed run")
                .extracting(ActionRun::workflowId, ActionRun::status)
                .containsExactly(org.assertj.core.groups.Tuple.tuple("tail.yml", "failure"));
        assertThat(replay.client.jobs(TOKEN, OWNER, FRONTEND, 1))
                .as("its job failed")
                .extracting(ActionRunJob::name, ActionRunJob::status)
                .containsExactly(org.assertj.core.groups.Tuple.tuple("unit", "failure"));
        JobLog log = replay.client.jobLogs(TOKEN, OWNER, FRONTEND, 1, TAIL);
        assertThat(log.text().getBytes(StandardCharsets.UTF_8))
                .as("the tail is as long as asked")
                .hasSize(TAIL);
        assertThat(log.text()).as("the tail is the log's end").endsWith("END\n");
        assertThat(log.cut()).as("the three mebibyte log was cut").isTrue();
        replay.requireReplayedWhole();
    }

    // A failed job past the first fifty would be lost if the job list came in pages.
    @Test
    void aRunsSixtyJobsComeWholeInOneAnswer() throws Exception {
        var replay = RecordedCase.of("many-jobs");
        replay.client.runsUpTo(TOKEN, OWNER, FRONTEND, COMMIT, 50);
        List<ActionRunJob> jobs = replay.client.jobs(TOKEN, OWNER, FRONTEND, 1);
        assertThat(jobs).as("Forgejo answers all sixty jobs at once").hasSize(60);
        assertThat(jobs.getLast().name()).as("the last leg is read").isEqualTo("leg 60");
        assertThat(jobs.getLast().status()).as("and it failed").isEqualTo("failure");
        assertThat(jobs.subList(0, 59))
                .as("every other leg passed")
                .allMatch(job -> "success".equals(job.status()));
        assertThat(replay.client.jobLogs(TOKEN, OWNER, FRONTEND, 60, TAIL).text())
                .as("the failed leg's log")
                .isEqualTo("the last leg failed\n");
        replay.requireReplayedWhole();
    }

    // Each of fifty logs must be its own job's, read whole when within the tail.
    @Test
    void fiftyLogsAreEachReadWhole() throws Exception {
        var replay = RecordedCase.of("shared-logs");
        replay.client.runsUpTo(TOKEN, OWNER, FRONTEND, COMMIT, 50);
        assertThat(replay.client.jobs(TOKEN, OWNER, FRONTEND, 1))
                .as("fifty legs, all passed")
                .hasSize(50)
                .allMatch(job -> "success".equals(job.status()));
        for (int job = 1; job <= 50; job++) {
            JobLog log = replay.client.jobLogs(TOKEN, OWNER, FRONTEND, job, TAIL);
            assertThat(log.text())
                    .as("leg %d's log comes whole", job)
                    .isEqualTo(replay.body(job + 1));
            assertThat(log.cut()).as("leg %d's log is not cut", job).isFalse();
        }
        replay.requireReplayedWhole();
    }

    // A list read only to its first page would miss a run that decides the verdict.
    @Test
    void sixtyRunsReadUpToFiftyAreNotWholeAndTheirSecondPageEndsThem() throws Exception {
        var replay = RecordedCase.of("many-runs");
        var first = replay.client.runsUpTo(TOKEN, OWNER, FRONTEND, COMMIT, 50);
        assertThat(first.items())
                .as("the first fifty runs, in Forgejo's order")
                .extracting(ActionRun::id)
                .containsExactlyElementsOf(
                        IntStream.rangeClosed(1, 50).mapToObj(Long::valueOf).toList());
        assertThat(first.whole()).as("ten runs were left unread").isFalse();
        var second = replay.client.runs(TOKEN, OWNER, FRONTEND, COMMIT, 2, 50);
        assertThat(second.items())
                .as("the last ten runs")
                .extracting(ActionRun::workflowId)
                .containsExactlyElementsOf(
                        IntStream.rangeClosed(51, 60)
                                .mapToObj(id -> "workflow-" + id + ".yml")
                                .toList());
        assertThat(second.more()).as("nothing follows the second page").isFalse();
        assertThat(second.total()).as("Forgejo counts sixty").isEqualTo(60L);
        replay.requireReplayedWhole();
    }

    // Runs of one workflow for two triggers must stay apart, each with its own page.
    @Test
    void oneWorkflowRunsOncePerTrigger() throws Exception {
        var replay = RecordedCase.of("triggers");
        var runs =
                replay.client.runsUpTo(
                        TOKEN, OWNER, ADAPTERS, "997951a163827581d3e30bc8319584a65d4603cc", 50);
        assertThat(runs.items())
                .as("one run for the pull request and one for the push")
                .extracting(ActionRun::id, ActionRun::event, ActionRun::status, ActionRun::htmlUrl)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple(
                                10L,
                                "pull_request",
                                "success",
                                "https://example.org/core/triggers/actions/runs/4"),
                        org.assertj.core.groups.Tuple.tuple(
                                9L,
                                "push",
                                "success",
                                "https://example.org/core/triggers/actions/runs/3"));
        for (long run : List.of(10L, 9L)) {
            assertThat(replay.client.jobs(TOKEN, OWNER, ADAPTERS, run))
                    .as("run %d's two jobs passed", run)
                    .extracting(ActionRunJob::name, ActionRunJob::status)
                    .containsExactly(
                            org.assertj.core.groups.Tuple.tuple("build", "success"),
                            org.assertj.core.groups.Tuple.tuple("lint", "success"));
        }
        replay.requireReplayedWhole();
    }

    // The failed tests a person reads come from the failed job's log tail.
    @Test
    void aFailedJobsLogTailNamesItsFailedTests() throws Exception {
        var replay = RecordedCase.of("failed-tests");
        var runs =
                replay.client.runsUpTo(
                        TOKEN, OWNER, ADAPTERS, "2665984cb97ee201e778d0bb91d5191ec0256be4", 50);
        assertThat(runs.items())
                .as("one failed run, pushed, with its page")
                .extracting(ActionRun::id, ActionRun::status, ActionRun::event, ActionRun::htmlUrl)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple(
                                11L,
                                "failure",
                                "push",
                                "https://example.org/core/maven-failure/actions/runs/1"));
        assertThat(replay.client.jobs(TOKEN, OWNER, ADAPTERS, 11))
                .as("its one job failed")
                .extracting(ActionRunJob::id, ActionRunJob::name, ActionRunJob::status)
                .containsExactly(org.assertj.core.groups.Tuple.tuple(17L, "test", "failure"));
        JobLog log = replay.client.jobLogs(TOKEN, OWNER, ADAPTERS, 17, TAIL);
        assertThat(log.cut()).as("the short log comes whole").isFalse();
        for (String test :
                List.of(
                        "aCommentSentToGitHubAndAReadAtOnceBothFinish",
                        "aCommentSentToGitHubIsOneResultThatGitHubsReplyJoins",
                        "aCommentWhoseLineDiffersFromItsThreadIsHeldAndTheRunPartial",
                        "aForgedReplyToIsRefusedAndNothingIsWritten",
                        "aReplyToASentReplyGoesToItsRootOnGitHub",
                        "aSentCommentThatGitHubReadsBackOddlyIsNotHeld",
                        "pendingReadsGitHubAgainAfterItsPullRequestsWereStacked")) {
            assertThat(log.text())
                    .as("the tail names the failed test %s", test)
                    .contains("[ERROR]   StandInReplayTest." + test + ":");
        }
        replay.requireReplayedWhole();
    }

    /** The last bytes of a text, from the first whole UTF-8 character on. */
    private static String tail(byte[] all, int bytes) {
        int from = Math.max(0, all.length - bytes);
        while (from < all.length && (all[from] & 0xC0) == 0x80) {
            from++;
        }
        return new String(all, from, all.length - from, StandardCharsets.UTF_8);
    }
}
