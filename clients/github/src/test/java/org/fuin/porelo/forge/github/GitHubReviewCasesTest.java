package org.fuin.porelo.forge.github;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.fuin.porelo.forge.github.CaseReplay.TOKEN;

import java.util.List;
import java.util.Objects;
import org.fuin.porelo.forge.github.model.PullRequestReviewComment;
import org.fuin.porelo.forge.github.model.PullsCreateRequest;
import org.fuin.porelo.forge.github.model.PullsCreateReviewCommentRequest;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/**
 * The review cases a caller's tests proved GitHub's answers with, replayed through the client and
 * its GraphQL calls: a pull request opened once and found again, reviews, comments and threads read
 * whole or not, comments written, a thread resolved, and each failure's kind.
 */
class GitHubReviewCasesTest {
    private static final String OWNER = "fixture-org";
    private static final String REPO = "fixture-repo";
    private static final int NUMBER = 11;

    private static List<GitHubGraphQl.ReviewThread> threads(CaseReplay replay) {
        var answer = replay.graphQl().reviewThreads(TOKEN, OWNER, REPO, NUMBER, null);
        return Objects.requireNonNull(answer.data().repository())
                .pullRequest()
                .reviewThreads()
                .nodes();
    }

    private static GitHubGraphQl.Threads threadPage(CaseReplay replay) {
        return Objects.requireNonNull(
                        replay.graphQl()
                                .reviewThreads(TOKEN, OWNER, REPO, NUMBER, null)
                                .data()
                                .repository())
                .pullRequest()
                .reviewThreads();
    }

    private static @Nullable Long root(GitHubGraphQl.ReviewThread thread) {
        return thread.comments().nodes().isEmpty()
                ? null
                : thread.comments().nodes().get(0).databaseId();
    }

    /** Reads a pull request's whole conversation as a caller does, in the recorded order. */
    private static Conversation conversation(CaseReplay replay) {
        var client = replay.client();
        var pull = client.pull(TOKEN, OWNER, REPO, NUMBER);
        var comparison = client.compare(TOKEN, OWNER, REPO, pull.base().sha(), pull.head().sha());
        var reviews = client.reviews(TOKEN, OWNER, REPO, NUMBER, 1, 100);
        var comments = client.reviewComments(TOKEN, OWNER, REPO, NUMBER, 1, 100);
        var threads = threadPage(replay);
        return new Conversation(pull.head().sha(), comparison, reviews, comments, threads);
    }

    private record Conversation(
            String head,
            org.fuin.porelo.forge.github.model.CommitComparison comparison,
            Page<org.fuin.porelo.forge.github.model.PullRequestReview> reviews,
            Page<PullRequestReviewComment> comments,
            GitHubGraphQl.Threads threads) {}

    // Harm: a comment, a thread or a page left out passes a review as read when it was not.
    @Test
    void aPullRequestsConversationIsReadWholeWithItsDiffBase() throws Exception {
        var replay = new CaseReplay("comments-lines");
        var read = conversation(replay);
        assertThat(read.head())
                .as("the pull request's head")
                .isEqualTo("ddb2cdaa1ee183a0c5a021a6a9145a3b8a53a7cf");
        assertThat(read.comparison().mergeBaseCommit().sha())
                .as("the merge base, the old side of the diff")
                .isNotBlank();
        assertThat(read.reviews().more()).as("every review was on the page").isFalse();
        assertThat(read.comments().more()).as("every comment was on the page").isFalse();
        assertThat(read.comments().items()).as("the inline comments").isNotEmpty();
        assertThat(read.threads().pageInfo().hasNextPage())
                .as("every thread was on the page")
                .isFalse();
        assertThat(read.threads().nodes())
                .as("each thread's comments were read whole")
                .isNotEmpty()
                .allMatch(thread -> !thread.comments().pageInfo().hasNextPage());
        replay.verify();
    }

    // Harm: a comment of a review not yet submitted passes as one the pull request shows.
    @Test
    void aPendingCommentIsReadAsPendingAndIsAbsentFromTheRestList() throws Exception {
        var replay = new CaseReplay("comments-pending");
        var read = conversation(replay);
        var pending =
                read.threads().nodes().stream()
                        .flatMap(thread -> thread.comments().nodes().stream())
                        .filter(comment -> comment.state().equals("PENDING"))
                        .toList();
        assertThat(pending).as("the pending comments the threads hold").isNotEmpty();
        assertThat(read.comments().items())
                .extracting(PullRequestReviewComment::id)
                .as("the REST list leaves every pending comment out")
                .doesNotContainAnyElementsOf(
                        pending.stream().map(GitHubGraphQl.Comment::databaseId).toList());
        replay.verify();
    }

    // Harm: a reply hiding text with bidirectional or zero-width characters reaches the reader
    // cleaned, so nothing can hold it.
    @Test
    void aReplyWithHiddenCharactersIsReadWordForWord() throws Exception {
        for (String name : List.of("comments-held-bidi", "comments-held-zero-width")) {
            var replay = new CaseReplay(name);
            var read = conversation(replay);
            var recorded =
                    new com.fasterxml.jackson.databind.ObjectMapper()
                            .readTree(CaseReplay.exchange(name, 3).path("body").asText())
                            .findValuesAsText("body");
            assertThat(read.comments().items())
                    .extracting(PullRequestReviewComment::body)
                    .as("%s: every body as GitHub sent it", name)
                    .allMatch(recorded::contains)
                    .anyMatch(
                            body ->
                                    body.codePoints()
                                            .anyMatch(
                                                    c ->
                                                            (c >= 0x202A && c <= 0x202E)
                                                                    || (c >= 0x2066 && c <= 0x2069)
                                                                    || c == 0x200B
                                                                    || c == 0x200C
                                                                    || c == 0x200D
                                                                    || c == 0x2060
                                                                    || c == 0xFEFF));
            replay.verify();
        }
    }

    // Harm: a thread that vanished while its comments were read passes as read whole.
    @Test
    void aThreadThatVanishesWhileItsCommentsAreReadLeavesTheReadPartial() throws Exception {
        var replay = new CaseReplay("comments-cut-off");
        var read = conversation(replay);
        var unfinished =
                read.threads().nodes().stream()
                        .filter(thread -> thread.comments().pageInfo().hasNextPage())
                        .toList();
        assertThat(unfinished).as("a thread with more comments").hasSize(1);
        var variables = CaseReplay.exchange("comments-cut-off", 5).path("request_body");
        var more =
                replay.graphQl()
                        .threadComments(
                                TOKEN,
                                unfinished.get(0).id(),
                                unfinished.get(0).comments().pageInfo().endCursor());
        assertThat(more.data().node())
                .as("the thread is gone, so its comments cannot be read whole")
                .isNull();
        assertThat(variables.path("variables").path("id").asText())
                .as("the recorded continuation asks for that thread")
                .isEqualTo(unfinished.get(0).id());
        replay.verify();
    }

    // Harm: a review's general text or a file thread dropped hides what a reviewer said.
    @Test
    void aReviewsGeneralTextAndAFileThreadAreRead() throws Exception {
        var replay = new CaseReplay("comments-outside-profile");
        var read = conversation(replay);
        assertThat(read.reviews().items())
                .as("a review with general text")
                .anyMatch(review -> review.body() != null && !review.body().isBlank());
        assertThat(read.threads().nodes())
                .as("a thread on a whole file has no line")
                .anyMatch(thread -> thread.line() == null);
        replay.verify();
    }

    // Harm: a comment written to another line, path or commit than asked misleads every reader.
    @Test
    void anInlineCommentIsWrittenAsAskedAndNamesItsThread() throws Exception {
        for (String name : List.of("post-line", "post-mention")) {
            var replay = new CaseReplay(name);
            var asked = CaseReplay.exchange(name, 0).path("request_body");
            var created =
                    replay.client()
                            .createReviewComment(
                                    TOKEN,
                                    OWNER,
                                    REPO,
                                    NUMBER,
                                    new PullsCreateReviewCommentRequest(
                                            asked.path("body").asText(),
                                            asked.path("commit_id").asText(),
                                            asked.path("path").asText(),
                                            null,
                                            PullsCreateReviewCommentRequest.SideEnum.RIGHT,
                                            asked.path("line").asInt(),
                                            asked.path("start_line").asInt(),
                                            PullsCreateReviewCommentRequest.StartSideEnum.RIGHT,
                                            null,
                                            null));
            assertThat(created.id()).as("%s: the new thread's root", name).isEqualTo(4467633645L);
            replay.verify();
        }
    }

    // Harm: a write whose answer was lost repeated, or read as refused, writes it twice or never.
    @Test
    void aCommentOrResolveWhoseAnswerIsLostIsAWriteOfUnknownOutcome() throws Exception {
        var post = new CaseReplay("post-lost-answer");
        var asked = CaseReplay.exchange("post-lost-answer", 0).path("request_body");
        var lost =
                catchThrowableOfType(
                        GitHubException.class,
                        () ->
                                post.client()
                                        .createReviewComment(
                                                TOKEN,
                                                OWNER,
                                                REPO,
                                                NUMBER,
                                                new PullsCreateReviewCommentRequest(
                                                        asked.path("body").asText(),
                                                        asked.path("commit_id").asText(),
                                                        asked.path("path").asText(),
                                                        null,
                                                        PullsCreateReviewCommentRequest.SideEnum
                                                                .RIGHT,
                                                        asked.path("line").asInt(),
                                                        asked.path("start_line").asInt(),
                                                        PullsCreateReviewCommentRequest
                                                                .StartSideEnum.RIGHT,
                                                        null,
                                                        null)));
        assertThat(lost.kind())
                .as("the comment may stand")
                .isEqualTo(FailureKind.WRITE_OUTCOME_UNKNOWN);
        post.verify();
        var resolve = new CaseReplay("resolve-lost-answer");
        var target =
                threads(resolve).stream()
                        .filter(thread -> Long.valueOf(201).equals(root(thread)))
                        .findFirst()
                        .orElseThrow();
        var unanswered =
                catchThrowableOfType(
                        GitHubException.class,
                        () -> resolve.graphQl().resolveReviewThread(TOKEN, target.id()));
        assertThat(unanswered.kind())
                .as("the thread may be resolved")
                .isEqualTo(FailureKind.WRITE_OUTCOME_UNKNOWN);
        resolve.verify();
    }

    // Harm: another thread than the one named resolved, or one resolved twice.
    @Test
    void theThreadOfARootCommentIsFoundAndResolvedOnce() throws Exception {
        var replay = new CaseReplay("resolve-open");
        var target =
                threads(replay).stream()
                        .filter(thread -> Long.valueOf(201).equals(root(thread)))
                        .toList();
        assertThat(target)
                .as("the one thread whose root is comment 201")
                .singleElement()
                .satisfies(
                        thread -> {
                            assertThat(thread.id()).as("its node").isEqualTo("PRRT_2");
                            assertThat(thread.isResolved()).as("it is open").isFalse();
                        });
        var resolved = replay.graphQl().resolveReviewThread(TOKEN, "PRRT_2");
        assertThat(resolved.data().resolveReviewThread().thread().isResolved())
                .as("GitHub says it is resolved")
                .isTrue();
        replay.verify();
    }

    // Harm: a resolved thread resolved again, or a missing one claimed missing on a partial read.
    @Test
    void aResolvedUnknownOrUnprovableThreadIsToldFromTheThreadList() throws Exception {
        var already = new CaseReplay("resolve-already-resolved");
        assertThat(threads(already))
                .filteredOn(thread -> Long.valueOf(201).equals(root(thread)))
                .as("the named thread is already resolved")
                .singleElement()
                .satisfies(thread -> assertThat(thread.isResolved()).as("resolved").isTrue());
        already.verify();
        var complete = new CaseReplay("resolve-unknown-complete");
        var whole = threadPage(complete);
        assertThat(whole.pageInfo().hasNextPage()).as("the list is whole").isFalse();
        assertThat(whole.nodes())
                .as("no thread has root 999, and every root is known")
                .allMatch(thread -> root(thread) != null && root(thread) != 999L);
        complete.verify();
        var partial = new CaseReplay("resolve-unknown-partial");
        assertThat(threads(partial))
                .as("a thread whose root cannot be known")
                .anyMatch(thread -> root(thread) == null);
        partial.verify();
    }

    // Harm: a token GitHub echoes in its error leaks into messages and logs.
    @Test
    void aRefusalThatEchoesTheTokenNamesItsKindWithoutTheToken() throws Exception {
        var refused = new CaseReplay("token-refused");
        var credential =
                catchThrowableOfType(
                        GitHubException.class,
                        () -> refused.client().pull(TOKEN, OWNER, REPO, NUMBER));
        assertThat(credential.kind()).as("a 401").isEqualTo(FailureKind.CREDENTIAL_REFUSED);
        assertThat(credential.getMessage() + credential.forgeMessage())
                .as("the token is scrubbed")
                .doesNotContain(TOKEN);
        refused.verify();
        var error = new CaseReplay("token-error");
        var other =
                catchThrowableOfType(
                        GitHubException.class,
                        () -> error.client().pull(TOKEN, OWNER, REPO, NUMBER));
        assertThat(other.kind()).as("a 422").isEqualTo(FailureKind.REFUSED);
        assertThat(other.getMessage() + other.forgeMessage())
                .as("the token is scrubbed")
                .doesNotContain(TOKEN);
        error.verify();
    }

    // Harm: an API redirect to another host followed carries the token, or reads a stranger's
    // answer as GitHub's.
    @Test
    void anApiRedirectToAnotherHostIsNotFollowed() throws Exception {
        var replay = new CaseReplay("token-redirect");
        var redirected =
                catchThrowableOfType(
                        GitHubException.class,
                        () -> replay.client().pull(TOKEN, OWNER, REPO, NUMBER));
        assertThat(redirected.status()).as("the redirect is the failure").isEqualTo(302);
        replay.verify();
    }

    // Harm: a second pull request opened for a branch that has one, or none opened at all.
    @Test
    void aPullRequestIsOpenedOnceAndFoundAgain() throws Exception {
        // The branch read (exchange 2) titles the pull request; the client has no call for it.
        var opened = new CaseReplay("pull-request-opened-github", 2);
        var client = opened.client();
        String into = client.repository(TOKEN, OWNER, REPO).defaultBranch();
        assertThat(into).as("the default branch").isEqualTo("main");
        assertThat(
                        client.pullsOfHead(TOKEN, OWNER, REPO, OWNER + ":porelo/t", "open", 1, 2)
                                .items())
                .as("none is open from the branch")
                .isEmpty();
        var created =
                client.createPull(
                        TOKEN,
                        OWNER,
                        REPO,
                        new PullsCreateRequest(
                                "Fix the login", "porelo/t", null, into, null, null, null, null));
        assertThat(created.number()).as("the new pull request").isEqualTo(1);
        opened.verify();
        var open = new CaseReplay("pull-request-open-github");
        open.client().repository(TOKEN, OWNER, REPO);
        assertThat(
                        open.client()
                                .pullsOfHead(TOKEN, OWNER, REPO, OWNER + ":porelo/t", "open", 1, 2)
                                .items())
                .as("the one open from the branch is found, none opened")
                .singleElement()
                .satisfies(pull -> assertThat(pull.number()).as("its number").isEqualTo(1));
        open.verify();
    }

    // Harm: a token that may only read, refused the create, read as a lost write invites a retry.
    @Test
    void aCreateRefusedForAMissingPermissionIsCredentialRefused() throws Exception {
        var replay = new CaseReplay("pull-request-refused-github", 2);
        var client = replay.client();
        String into = client.repository(TOKEN, OWNER, REPO).defaultBranch();
        client.pullsOfHead(TOKEN, OWNER, REPO, OWNER + ":porelo/t", "open", 1, 2);
        var refused =
                catchThrowableOfType(
                        GitHubException.class,
                        () ->
                                client.createPull(
                                        TOKEN,
                                        OWNER,
                                        REPO,
                                        new PullsCreateRequest(
                                                "Fix the login",
                                                "porelo/t",
                                                null,
                                                into,
                                                null,
                                                null,
                                                null,
                                                null)));
        assertThat(refused.kind())
                .as("Resource not accessible by personal access token")
                .isEqualTo(FailureKind.CREDENTIAL_REFUSED);
        replay.verify();
    }

    // Harm: the account a token stands for misnamed, or a refused token read as another failure.
    @Test
    void theAccountOfATokenIsReadAndAnUnknownTokenRefused() throws Exception {
        var account = new CaseReplay("account-github");
        var user = account.client().user(TOKEN);
        assertThat(user.toString()).as("the account's login").contains("fixture-reviewer");
        account.verify();
        var refused = new CaseReplay("account-refused-github");
        assertThat(
                        catchThrowableOfType(
                                        GitHubException.class, () -> refused.client().user(TOKEN))
                                .kind())
                .as("Bad credentials")
                .isEqualTo(FailureKind.CREDENTIAL_REFUSED);
        refused.verify();
    }
}
