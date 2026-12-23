package org.fuin.porelo.forge.github;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.Map;
import org.fuin.porelo.forge.github.replay.ReplayHttpClient;
import org.fuin.porelo.forge.http.Http;
import org.fuin.porelo.forge.http.HttpObserver;
import org.junit.jupiter.api.Test;

class GitHubLiveCheckTest {
    // Prevents the scheduled live check from passing while the comments query goes unchecked, as it
    // would whenever no thread has a second page of comments.
    @Test
    void readingThreadsAlsoReadsTheFirstThreadsCommentsThroughTheCommentsQuery() throws Exception {
        var http = new ReplayHttpClient().recording("reviewThreads").recording("threadComments");

        String resolved =
                GitHubLiveCheck.readThreads(
                        new GitHubGraphQl(
                                GitHubRecordingTest.BASE,
                                new Http(http, HttpObserver.NONE),
                                Strictness.STRICT),
                        GitHubRecordingTest.TOKEN,
                        1);

        // The recording reads the threads before one is resolved.
        assertThat(resolved).as("the recorded thread is not resolved").isNull();
        assertThat(http.requests()).as("threads and then comments are queried").hasSize(2);
        assertThat(
                        GitHubJson.mapper(Strictness.STRICT)
                                .readTree(
                                        GitHubRecordingTest.requestBody(http.requests().getLast()))
                                .path("query")
                                .asText())
                .as("the second query is the comments query")
                .isEqualTo(GitHubGraphQl.THREAD_COMMENTS);
    }

    // Prevents a failed check from printing a job log, which can carry what the job printed, into
    // the CI log.
    @Test
    void aFailedResultCheckDoesNotPrintTheResult() {
        assertThatExceptionOfType(AssertionError.class)
                .isThrownBy(
                        () ->
                                GitHubScenario.requireUsefulResult(
                                        GitHubOperations.jobLogs, "printed-by-the-job"))
                .withMessageNotContaining("printed-by-the-job");
    }

    // Prevents the live check from printing review comments into the CI log when the comments
    // query disagrees with the threads query.
    @Test
    void disagreeingCommentsAreReportedWithoutTheirText() throws Exception {
        var json = GitHubJson.mapper(Strictness.STRICT);
        var comments =
                json.readTree(
                        GitHubRecordingTest.recording("threadComments").path("body").asText());
        ((ObjectNode) comments.at("/data/node/comments/nodes/0"))
                .put("body", "written-by-a-reviewer");
        // Both sides carry a text of their own, so neither may reach the message.
        var threads =
                json.readTree(GitHubRecordingTest.recording("reviewThreads").path("body").asText());
        ((ObjectNode)
                        threads.at(
                                "/data/repository/pullRequest/reviewThreads/nodes/0/comments/nodes/0"))
                .put("body", "written-by-another-reviewer");
        var http =
                new ReplayHttpClient()
                        .answer(200, Map.of(), threads.toString())
                        .answer(200, Map.of(), comments.toString());

        assertThatExceptionOfType(AssertionError.class)
                .isThrownBy(
                        () ->
                                GitHubLiveCheck.readThreads(
                                        new GitHubGraphQl(
                                                GitHubRecordingTest.BASE,
                                                new Http(http, HttpObserver.NONE),
                                                Strictness.STRICT),
                                        GitHubRecordingTest.TOKEN,
                                        1))
                .withMessageNotContaining("written-by-a-reviewer")
                .withMessageNotContaining("written-by-another-reviewer");
    }

    // Prevents the live check from missing a resolved thread on the retained pull.
    @Test
    void aResolvedThreadIsSeen() throws Exception {
        var json = GitHubJson.mapper(Strictness.STRICT);
        var threads =
                json.readTree(GitHubRecordingTest.recording("reviewThreads").path("body").asText());
        ((ObjectNode) threads.at("/data/repository/pullRequest/reviewThreads/nodes/0"))
                .put("isResolved", true);
        var http =
                new ReplayHttpClient()
                        .answer(200, Map.of(), threads.toString())
                        .recording("threadComments");

        String resolved =
                GitHubLiveCheck.readThreads(
                        new GitHubGraphQl(
                                GitHubRecordingTest.BASE,
                                new Http(http, HttpObserver.NONE),
                                Strictness.STRICT),
                        GitHubRecordingTest.TOKEN,
                        1);

        assertThat(resolved)
                .as("a resolved thread is seen by its node id")
                .isEqualTo(
                        threads.at("/data/repository/pullRequest/reviewThreads/nodes/0/id")
                                .asText());
    }

    // Prevents the live check from passing on keys of another account that only match in number.
    @Test
    void theKeysReadOwnAndPublicMustBeTheSame() throws Exception {
        var http = keyRecordings();

        GitHubLiveCheck.readKeys(keyClient(http), GitHubRecordingTest.TOKEN, reviewer());

        assertThat(http.requests()).as("all five key reads are made").hasSize(5);
    }

    @Test
    void anOwnKeyThatIsNotShownPubliclyFailsTheCheck() throws Exception {
        var http =
                new ReplayHttpClient()
                        .recording("keys")
                        .recording("signingKeys")
                        .recording("plainKeys")
                        .answer(200, Map.of(), withAnotherId("ownKeys"))
                        .recording("ownSigningKeys");

        assertThatExceptionOfType(AssertionError.class)
                .isThrownBy(
                        () ->
                                GitHubLiveCheck.readKeys(
                                        keyClient(http), GitHubRecordingTest.TOKEN, reviewer()))
                .withMessageContaining("own keys");
    }

    @Test
    void aKeyPageWithAnotherKeyFailsTheCheck() throws Exception {
        var http =
                new ReplayHttpClient()
                        .recording("keys")
                        .recording("signingKeys")
                        .answer(
                                200,
                                Map.of("content-type", java.util.List.of("text/plain")),
                                "ssh-ed25519 AAAA\n")
                        .recording("ownKeys")
                        .recording("ownSigningKeys");

        assertThatExceptionOfType(AssertionError.class)
                .isThrownBy(
                        () ->
                                GitHubLiveCheck.readKeys(
                                        keyClient(http), GitHubRecordingTest.TOKEN, reviewer()))
                .withMessageContaining("key page");
    }

    @Test
    void anOwnSigningKeyThatIsNotShownPubliclyFailsTheCheck() throws Exception {
        var http =
                new ReplayHttpClient()
                        .recording("keys")
                        .recording("signingKeys")
                        .recording("plainKeys")
                        .recording("ownKeys")
                        .answer(200, Map.of(), withAnotherId("ownSigningKeys"));

        assertThatExceptionOfType(AssertionError.class)
                .isThrownBy(
                        () ->
                                GitHubLiveCheck.readKeys(
                                        keyClient(http), GitHubRecordingTest.TOKEN, reviewer()))
                .withMessageContaining("own signing keys");
    }

    /** The recorded answer with its first key's identity changed. */
    private static String withAnotherId(String name) throws Exception {
        var json = GitHubJson.mapper(Strictness.STRICT);
        var keys = json.readTree(GitHubRecordingTest.recording(name).path("body").asText());
        ((ObjectNode) keys.path(0)).put("id", keys.path(0).path("id").asLong() + 1);
        return json.writeValueAsString(keys);
    }

    private static ReplayHttpClient keyRecordings() throws Exception {
        return new ReplayHttpClient()
                .recording("keys")
                .recording("signingKeys")
                .recording("plainKeys")
                .recording("ownKeys")
                .recording("ownSigningKeys");
    }

    private static GitHubClient keyClient(ReplayHttpClient http) {
        return new GitHubClient(
                GitHubRecordingTest.BASE,
                GitHubRecordingTest.BASE,
                new Http(http, HttpObserver.NONE),
                Strictness.LENIENT);
    }

    private static org.fuin.porelo.forge.github.model.SimpleUser reviewer() throws Exception {
        var json = GitHubJson.mapper(Strictness.STRICT);
        return json.treeToValue(
                json.readTree(GitHubRecordingTest.recording("reviews").path("body").asText())
                        .path(0)
                        .path("user"),
                org.fuin.porelo.forge.github.model.SimpleUser.class);
    }

    // Prevents the check of who owns the test organization from failing for every owner, as a
    // comparison of the generated enum with its text does.
    @Test
    void theRecordedOwnerIsAnActiveOwnerAndAPendingOneIsNot() throws Exception {
        var json = GitHubJson.mapper(Strictness.STRICT);
        var body =
                (com.fasterxml.jackson.databind.node.ObjectNode)
                        json.readTree(
                                GitHubRecordingTest.recording("orgMembership")
                                        .path("body")
                                        .asText());

        assertThat(
                        GitHubLiveCheck.isActiveOwner(
                                json.treeToValue(
                                        body,
                                        org.fuin.porelo.forge.github.model.OrgMembership.class)))
                .as("the recorded owner has accepted")
                .isTrue();
        body.put("state", "pending");
        assertThat(
                        GitHubLiveCheck.isActiveOwner(
                                json.treeToValue(
                                        body,
                                        org.fuin.porelo.forge.github.model.OrgMembership.class)))
                .as("an invited owner has not")
                .isFalse();
    }
}
