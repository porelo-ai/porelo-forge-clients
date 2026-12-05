package org.fuin.porelo.forge.github;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.fuin.porelo.forge.github.CaseReplay.TOKEN;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import org.fuin.porelo.forge.github.model.Job;
import org.fuin.porelo.forge.github.model.WorkflowRun;
import org.junit.jupiter.api.Test;

/**
 * The build cases a caller's tests proved GitHub's Actions answers with, replayed through the
 * client: a commit's runs, their jobs, a job's log tail, and each failure's kind.
 */
class GitHubBuildCasesTest {
    private static final String OWNER = "fixture-org";
    private static final String REPO = "fixture-repo";
    private static final String GENERATED_SHA = "0123456789abcdef0123456789abcdef01234567";
    private static final int TAIL = 65536;
    private static final List<String> NINE_FAILED =
            List.of(
                    "Linux:success",
                    "Whether the leased leg is proven:success",
                    "Windows:failure",
                    "Test against a leased machine:success",
                    "Prove the packages install (ubuntu:26.04, ubuntu:26.04@sha256:f144425ff09be612d6d9ad965196e9cdc23...:success",
                    "Prove the packages install (debian:13, debian:13@sha256:913f6706df59a68922d1dd08f78c2476560a8d367...:success",
                    "Prove the packages install (fedora:43, fedora:43@sha256:a651ddf48ea28a06ed4e1e6519f51c9f47e7a5a13...:success",
                    "Prove the packages install (fedora:44, fedora:44@sha256:43b29f65a41eb9c35e1cd5323e3bdf3b655c2357a...:success",
                    "Publish to Artifactory:success");

    private static List<String> named(List<WorkflowRun> runs) {
        return runs.stream()
                .map(
                        run ->
                                run.name()
                                        + ":"
                                        + (run.conclusion() != null
                                                ? run.conclusion()
                                                : run.status()))
                .toList();
    }

    private static List<String> jobs(List<Job> jobs) {
        return jobs.stream().map(job -> job.name() + ":" + job.conclusion()).toList();
    }

    private static String recordedBody(String name, int index) throws Exception {
        return CaseReplay.exchange(name, index).path("body").asText();
    }

    private static String tail(String text, int bytes) {
        byte[] all = text.getBytes(StandardCharsets.UTF_8);
        return all.length <= bytes
                ? text
                : new String(all, all.length - bytes, bytes, StandardCharsets.UTF_8);
    }

    // Harm: a passed build read as anything else, or a job left out, misleads the person waiting.
    @Test
    void aPassedBuildIsOneSuccessfulRunWithNineSuccessfulJobs() throws Exception {
        var replay = new CaseReplay("passed");
        var runs =
                replay.client()
                        .runsUpTo(
                                TOKEN,
                                OWNER,
                                REPO,
                                "3b29f5c2cb4f99760a92de863391ed1964e7f179",
                                100);
        assertThat(named(runs.items())).as("the commit's one run").containsExactly("Build:success");
        assertThat(runs.whole()).as("no run was left unread").isTrue();
        var jobs = replay.client().jobsUpTo(TOKEN, OWNER, REPO, runs.items().get(0).id(), 100);
        assertThat(jobs(jobs.items()))
                .as("the run's nine jobs, every one green")
                .hasSize(9)
                .allMatch(job -> job.endsWith(":success"));
        assertThat(jobs.whole()).as("no job was left unread").isTrue();
        replay.verify();
    }

    // Harm: a failed job's log not read, or read with the token sent to its storage host.
    @Test
    void aFailedBuildNamesItsFailedJobAndReadsTheTailOfItsLogWithoutTheToken() throws Exception {
        for (String name : List.of("failed", "logs-failure")) {
            var replay = new CaseReplay(name);
            var runs =
                    replay.client()
                            .runsUpTo(
                                    TOKEN,
                                    OWNER,
                                    REPO,
                                    "e95e5cc23d1b979120b3ca160c40a32514f1bd8b",
                                    100);
            assertThat(named(runs.items()))
                    .as("%s: the commit's failed run", name)
                    .containsExactly("Build:failure");
            var jobs = replay.client().jobsUpTo(TOKEN, OWNER, REPO, 40105516390L, 100);
            assertThat(jobs(jobs.items()))
                    .as("%s: the run's jobs and results", name)
                    .containsExactlyElementsOf(NINE_FAILED);
            Job failed = jobs.items().get(2);
            JobLog log = replay.client().jobLogs(TOKEN, OWNER, REPO, failed.id(), TAIL);
            String recorded = recordedBody(name, 3);
            assertThat(log.text())
                    .as("%s: the log's last bytes, as recorded", name)
                    .isEqualTo(tail(recorded, TAIL));
            assertThat(log.cut()).as("%s: a log longer than the tail says so", name).isTrue();
            replay.verify();
        }
    }

    // Harm: the failing tests a log names are lost when the tail is read from the wrong end.
    @Test
    void aFailedTestRunsLogTailNamesTheFailedTests() throws Exception {
        var replay = new CaseReplay("failed-tests");
        var runs =
                replay.client()
                        .runsUpTo(
                                TOKEN,
                                OWNER,
                                REPO,
                                "2665984cb97ee201e778d0bb91d5191ec0256be4",
                                100);
        assertThat(named(runs.items())).as("the failed run").containsExactly("Build:failure");
        assertThat(runs.items().get(0).event()).as("the run's trigger").isEqualTo("push");
        var jobs = replay.client().jobsUpTo(TOKEN, OWNER, REPO, runs.items().get(0).id(), 100);
        assertThat(jobs(jobs.items()))
                .as("the one failed job")
                .containsExactly("Build, packages and publish:failure");
        assertThat(jobs.items().get(0).htmlUrl())
                .as("the job's own page")
                .endsWith("/fixture-org/fixture-repo/actions/runs/41221215415/job/124796177250");
        JobLog log = replay.client().jobLogs(TOKEN, OWNER, REPO, jobs.items().get(0).id(), TAIL);
        assertThat(log.text())
                .as("the tail names the failed tests")
                .contains(
                        "StandInReplayTest.aCommentSentToGitHubAndAReadAtOnceBothFinish",
                        "StandInReplayTest.pendingReadsGitHubAgainAfterItsPullRequestsWereStacked");
        replay.verify();
    }

    // Harm: a job without its log read leaves a person guessing; an asked log never read is lost.
    @Test
    void everyJobsLogIsReadWhenAllAreAsked() throws Exception {
        var replay = new CaseReplay("logs-all");
        var runs =
                replay.client()
                        .runsUpTo(
                                TOKEN,
                                OWNER,
                                REPO,
                                "3b29f5c2cb4f99760a92de863391ed1964e7f179",
                                100);
        var jobs = replay.client().jobsUpTo(TOKEN, OWNER, REPO, runs.items().get(0).id(), 100);
        assertThat(jobs.items()).as("the run's nine jobs").hasSize(9);
        for (Job job : jobs.items()) {
            JobLog log = replay.client().jobLogs(TOKEN, OWNER, REPO, job.id(), TAIL);
            assertThat(log.text())
                    .as("job %s's own log", job.id())
                    .isEqualTo("generated green job " + job.id() + "\n");
            assertThat(log.cut()).as("a short log is whole").isFalse();
        }
        replay.verify();
    }

    // Harm: a log read when none was asked spends requests and bytes for nothing.
    @Test
    void aFailedBuildIsReadWithoutAnyLogWhenNoneIsAsked() throws Exception {
        var replay = new CaseReplay("logs-none");
        var runs =
                replay.client()
                        .runsUpTo(
                                TOKEN,
                                OWNER,
                                REPO,
                                "e95e5cc23d1b979120b3ca160c40a32514f1bd8b",
                                100);
        var jobs = replay.client().jobsUpTo(TOKEN, OWNER, REPO, runs.items().get(0).id(), 100);
        assertThat(jobs(jobs.items()))
                .as("the run's jobs and results")
                .containsExactlyElementsOf(NINE_FAILED);
        replay.verify();
    }

    // Harm: a cancelled run read as passed releases work whose checks never finished.
    @Test
    void aCancelledRunAndItsJobAreReadAsCancelled() throws Exception {
        var replay = new CaseReplay("cancelled");
        var runs = replay.client().runsUpTo(TOKEN, OWNER, REPO, GENERATED_SHA, 100);
        assertThat(named(runs.items())).as("the cancelled run").containsExactly("Build:cancelled");
        var jobs = replay.client().jobsUpTo(TOKEN, OWNER, REPO, 1, 100);
        assertThat(jobs(jobs.items())).as("its cancelled job").containsExactly("Linux:cancelled");
        replay.verify();
    }

    // Harm: a run waiting for approval read as green or as no build hides work left to do.
    @Test
    void runsWaitingForApprovalAreReadWithThatConclusion() throws Exception {
        var replay = new CaseReplay("action-required");
        var runs =
                replay.client()
                        .runsUpTo(
                                TOKEN,
                                OWNER,
                                REPO,
                                "7759386cb7f4df607556bc6bf73713181a45c3d0",
                                100);
        assertThat(named(runs.items()))
                .as("both runs wait for approval")
                .containsExactly("Build:action_required", "Shared rules check:action_required");
        assertThat(runs.items())
                .extracting(WorkflowRun::event)
                .as("both were started by a pull request")
                .containsOnly("pull_request");
        replay.verify();
    }

    // Harm: a queued or running build read as finished, or one of two runs of a workflow dropped.
    @Test
    void queuedAndRunningRunsAreReadWithTheirStateAndTrigger() throws Exception {
        var queued = new CaseReplay("queued");
        var runs = queued.client().runsUpTo(TOKEN, OWNER, REPO, GENERATED_SHA, 100);
        assertThat(runs.items())
                .extracting(WorkflowRun::status, WorkflowRun::conclusion, WorkflowRun::event)
                .as("a push run and a pull request run of one workflow, both queued")
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple("queued", null, "push"),
                        org.assertj.core.groups.Tuple.tuple("queued", null, "pull_request"));
        queued.verify();
        var running = new CaseReplay("running");
        assertThat(running.client().runsUpTo(TOKEN, OWNER, REPO, GENERATED_SHA, 100).items())
                .extracting(WorkflowRun::status, WorkflowRun::conclusion)
                .as("the active run")
                .containsExactly(org.assertj.core.groups.Tuple.tuple("in_progress", null));
        running.verify();
    }

    // Harm: more runs than are read must never pass as the whole list.
    @Test
    void moreRunsThanTheMostAreReadAsNotWhole() throws Exception {
        var replay = new CaseReplay("many-runs");
        var client = replay.client();
        var runs =
                Listing.read(
                        50,
                        (page, size) -> client.runs(TOKEN, OWNER, REPO, GENERATED_SHA, page, 100));
        assertThat(runs.items()).as("the most asked").hasSize(50);
        assertThat(runs.whole()).as("sixty runs exist, fifty were kept").isFalse();
        replay.verify();
    }

    // Harm: a failed job late in a long list is lost, and with it the build's verdict.
    @Test
    void aFailedJobAfterManyGreenOnesIsReadWithItsLog() throws Exception {
        var replay = new CaseReplay("many-jobs");
        replay.client().runsUpTo(TOKEN, OWNER, REPO, GENERATED_SHA, 100);
        var jobs = replay.client().jobsUpTo(TOKEN, OWNER, REPO, 1, 100);
        assertThat(jobs.items()).as("all sixty jobs").hasSize(60);
        assertThat(jobs.whole()).as("the list was read whole").isTrue();
        Job last = jobs.items().get(59);
        assertThat(String.valueOf(last.conclusion()))
                .as("the last leg failed")
                .isEqualTo("failure");
        assertThat(replay.client().jobLogs(TOKEN, OWNER, REPO, last.id(), TAIL).text())
                .as("its log")
                .isEqualTo("the last leg failed\n");
        replay.verify();
    }

    // Harm: a long log read whole instead of by its tail floods memory; a tail cut mid-way lies.
    @Test
    void aLongLogIsReadAsItsTailOnly() throws Exception {
        var replay = new CaseReplay("log-tail");
        replay.client().runsUpTo(TOKEN, OWNER, REPO, GENERATED_SHA, 100);
        var jobs = replay.client().jobsUpTo(TOKEN, OWNER, REPO, 1, 100);
        JobLog log = replay.client().jobLogs(TOKEN, OWNER, REPO, jobs.items().get(0).id(), TAIL);
        assertThat(log.text().getBytes(StandardCharsets.UTF_8))
                .as("exactly the tail asked")
                .hasSize(TAIL);
        assertThat(log.text()).as("the log's own end").endsWith("xEND\n");
        assertThat(log.cut()).as("the longer log says it was cut").isTrue();
        replay.verify();
    }

    // Harm: fifty logs read whole would exceed any byte budget a caller keeps.
    @Test
    void fiftyLongLogsAreEachReadAsTheirTail() throws Exception {
        var replay = new CaseReplay("shared-logs");
        replay.client().runsUpTo(TOKEN, OWNER, REPO, GENERATED_SHA, 100);
        var jobs = replay.client().jobsUpTo(TOKEN, OWNER, REPO, 1, 100);
        assertThat(jobs.items()).as("fifty jobs").hasSize(50);
        for (Job job : jobs.items()) {
            JobLog log = replay.client().jobLogs(TOKEN, OWNER, REPO, job.id(), TAIL);
            assertThat(log.text().getBytes(StandardCharsets.UTF_8))
                    .as("job %s's tail", job.id())
                    .hasSize(TAIL);
            assertThat(log.cut()).as("job %s's log was longer", job.id()).isTrue();
        }
        replay.verify();
    }

    // Harm: a run of another trigger dropped, or a job shown with another run's page.
    @Test
    void runsOfEveryTriggerAreReadWithTheirJobsAndPages() throws Exception {
        var replay = new CaseReplay("triggers");
        var runs =
                replay.client()
                        .runsUpTo(
                                TOKEN,
                                OWNER,
                                REPO,
                                "997951a163827581d3e30bc8319584a65d4603cc",
                                100);
        assertThat(runs.items())
                .extracting(WorkflowRun::name, WorkflowRun::event)
                .as("a scheduled and a pushed run")
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple("Shared rules check", "schedule"),
                        org.assertj.core.groups.Tuple.tuple("Build", "push"));
        for (WorkflowRun run : runs.items()) {
            var jobs = replay.client().jobsUpTo(TOKEN, OWNER, REPO, run.id(), 100);
            assertThat(jobs.items())
                    .as("run %s's one job", run.id())
                    .singleElement()
                    .satisfies(
                            job ->
                                    assertThat(job.htmlUrl())
                                            .as("the job's page is under its own run")
                                            .contains("/actions/runs/" + run.id() + "/job/"));
        }
        replay.verify();
    }

    // Harm: a commit without builds read as a failure or a forge error.
    @Test
    void aCommitWithoutBuildsHasNoRunsAndThatIsTheWholeList() throws Exception {
        var replay = new CaseReplay("no-build");
        var runs =
                replay.client()
                        .runsUpTo(
                                TOKEN,
                                OWNER,
                                REPO,
                                "0000000000000000000000000000000000000000",
                                100);
        assertThat(runs.items()).as("no run").isEmpty();
        assertThat(runs.whole()).as("an empty list is whole").isTrue();
        replay.verify();
    }

    // Harm: a branch's head read wrong points the build at another commit.
    @Test
    void aBranchsHeadIsItsReferencesCommit() throws Exception {
        var replay = new CaseReplay("head");
        assertThat(replay.client().ref(TOKEN, OWNER, REPO, "heads/main")._object().sha())
                .as("the branch's head")
                .isEqualTo("068ad307633718a7b9fdaf5381f9b8d53c3b87ec");
        replay.verify();
    }

    // Harm: a missing branch or repository read as a refused credential sends the person to
    // replace a working token.
    @Test
    void aMissingBranchOrRepositoryIsNotFound() throws Exception {
        var branch = new CaseReplay("absent-branch");
        var missing =
                catchThrowableOfType(
                        GitHubException.class,
                        () ->
                                branch.client()
                                        .ref(
                                                TOKEN,
                                                OWNER,
                                                REPO,
                                                "heads/no-such-branch-for-the-suite"));
        assertThat(missing.kind()).as("the missing branch").isEqualTo(FailureKind.NOT_FOUND);
        assertThat(branch.client().repository(TOKEN, OWNER, REPO).name())
                .as("the repository itself is there")
                .isNotBlank();
        branch.verify();
        var repository = new CaseReplay("no-repository");
        String absent = "no-such-repository-for-the-suite";
        assertThat(
                        catchThrowableOfType(
                                        GitHubException.class,
                                        () ->
                                                repository
                                                        .client()
                                                        .ref(TOKEN, OWNER, absent, "heads/main"))
                                .kind())
                .as("a branch of a missing repository")
                .isEqualTo(FailureKind.NOT_FOUND);
        assertThat(
                        catchThrowableOfType(
                                        GitHubException.class,
                                        () -> repository.client().repository(TOKEN, OWNER, absent))
                                .kind())
                .as("the missing repository")
                .isEqualTo(FailureKind.NOT_FOUND);
        repository.verify();
    }

    // Harm: a refused token read as a missing branch hides that the credential must be replaced.
    @Test
    void aRefusedTokenIsCredentialRefused() throws Exception {
        var replay = new CaseReplay("credential-refused");
        var refused =
                catchThrowableOfType(
                        GitHubException.class,
                        () -> replay.client().ref(TOKEN, OWNER, REPO, "heads/main"));
        assertThat(refused.kind()).as("Bad credentials").isEqualTo(FailureKind.CREDENTIAL_REFUSED);
        replay.verify();
    }

    // Harm: a rate limit read as a refusal stops work that only had to wait; a wrong wait
    // hammers GitHub.
    @Test
    void aRateLimitIsRateLimitedWithItsWait() throws Exception {
        var secondary = new CaseReplay("rate-limited");
        var limited =
                catchThrowableOfType(
                        GitHubException.class,
                        () -> secondary.client().runs(TOKEN, OWNER, REPO, GENERATED_SHA, 1, 100));
        assertThat(limited.kind()).as("a secondary limit").isEqualTo(FailureKind.RATE_LIMITED);
        assertThat(limited.delay())
                .as("the wait GitHub asked")
                .isBetween(Duration.ofSeconds(29), Duration.ofSeconds(30));
        secondary.verify();
        var primary = new CaseReplay("primary-rate-limited");
        var spent =
                catchThrowableOfType(
                        GitHubException.class,
                        () -> primary.client().runs(TOKEN, OWNER, REPO, GENERATED_SHA, 1, 100));
        assertThat(spent.kind()).as("no request left").isEqualTo(FailureKind.RATE_LIMITED);
        assertThat(spent.delay())
                .as("without a reset, the default wait")
                .isEqualTo(GitHubClient.DEFAULT_RATE_LIMIT_DELAY);
        primary.verify();
    }

    // Harm: a lost connection read as no build passes a commit nobody checked.
    @Test
    void aLostConnectionIsUnavailable() throws Exception {
        var replay = new CaseReplay("unreachable");
        var lost =
                catchThrowableOfType(
                        GitHubException.class,
                        () -> replay.client().runs(TOKEN, OWNER, REPO, GENERATED_SHA, 1, 100));
        assertThat(lost.kind()).as("no answer to a read").isEqualTo(FailureKind.UNAVAILABLE);
        replay.verify();
    }
}
