package org.fuin.porelo.forge.forgejo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.assertj.core.groups.Tuple.tuple;
import static org.fuin.porelo.forge.forgejo.RecordedCase.TOKEN;

import java.util.List;
import java.util.Objects;
import org.fuin.porelo.forge.forgejo.model.CreatePullRequestOption;
import org.fuin.porelo.forge.forgejo.model.CreatePullReviewComment;
import org.fuin.porelo.forge.forgejo.model.CreatePullReviewOptions;
import org.fuin.porelo.forge.forgejo.model.PullRequest;
import org.fuin.porelo.forge.forgejo.model.PullReview;
import org.fuin.porelo.forge.forgejo.model.PullReviewComment;
import org.fuin.porelo.forge.forgejo.model.User;
import org.junit.jupiter.api.Test;

/**
 * What the adapters' review cases proved of Forgejo 17, replayed from their recordings through the
 * client: a pull request opened once and found again, refused openings, reviews and their comments
 * read and written, and the account a token stands for.
 */
class ForgejoReviewCasesTest {
    private static final String OWNER = "core";
    private static final String REPO = "probe";
    private static final String BRANCH = "porelo/t";
    private static final String HEAD = "9f4b530e5ed93571ea9c468722a4d8189acd5c20";
    private static final String SCOPE_REFUSED =
            "token does not have at least one of required scope(s): [write:repository]";
    private static final CreatePullRequestOption OPEN =
            new CreatePullRequestOption(
                    null, null, "main", null, null, BRANCH, null, null, "Fix the login");

    // A second pull request for the same branch would split its review.
    @Test
    void anOpenPullRequestFromTheBranchIsFoundAndNoneIsOpened() throws Exception {
        var replay = RecordedCase.of("pull-request-open");
        assertThat(replay.client.repository(TOKEN, OWNER, REPO).defaultBranch())
                .as("the pull request goes into the default branch")
                .isEqualTo("main");
        var open = replay.client.pulls(TOKEN, OWNER, REPO, "open", null, 1, 50);
        assertThat(open.items())
                .as("the branch's pull request is open into main")
                .extracting(
                        PullRequest::number,
                        pull -> Objects.requireNonNull(pull.head()).ref(),
                        pull -> Objects.requireNonNull(pull.base()).ref())
                .containsExactly(tuple(1L, BRANCH, "main"));
        assertThat(open.more()).as("the one page holds every open pull request").isFalse();
        assertThat(open.total()).as("Forgejo counts one").isEqualTo(1L);
        replay.requireReplayedWhole();
    }

    // An opening the forge took but the caller missed would be opened twice.
    @Test
    void aPullRequestIsOpenedOnceWhenNoneIsOpen() throws Exception {
        var replay = RecordedCase.of("pull-request-opened");
        requireNoneOpen(replay);
        PullRequest created = replay.client.createPull(TOKEN, OWNER, REPO, OPEN);
        assertThat(created.number()).as("Forgejo numbers the new pull request").isEqualTo(1L);
        assertThat(Objects.requireNonNull(created.head()).ref())
                .as("it is the branch's")
                .isEqualTo(BRANCH);
        replay.requireReplayedWhole();
    }

    // A token that may only read must not pass for one that is wrong, nor its reason be lost.
    @Test
    void anOpeningWithAReadOnlyTokenIsACredentialRefusalWithForgejosReason() throws Exception {
        var replay = RecordedCase.of("pull-request-refused");
        requireNoneOpen(replay);
        assertThatExceptionOfType(ForgejoException.class)
                .as("Forgejo refuses the opening with 403")
                .isThrownBy(() -> replay.client.createPull(TOKEN, OWNER, REPO, OPEN))
                .satisfies(
                        failure -> {
                            assertThat(failure.kind())
                                    .as("a missing scope refuses the credential")
                                    .isEqualTo(FailureKind.CREDENTIAL_REFUSED);
                            assertThat(failure.forgeMessage())
                                    .as("the reason a person sees is Forgejo's own")
                                    .isEqualTo(SCOPE_REFUSED);
                        });
        replay.requireReplayedWhole();
    }

    /** Reads the repository, no open pull request and the branch's newest commit. */
    private static void requireNoneOpen(RecordedCase replay) {
        assertThat(replay.client.repository(TOKEN, OWNER, REPO).defaultBranch())
                .as("%s: the default branch", replay.name)
                .isEqualTo("main");
        var open = replay.client.pulls(TOKEN, OWNER, REPO, "open", null, 1, 50);
        assertThat(open.items()).as("%s: no pull request is open", replay.name).isEmpty();
        assertThat(open.total()).as("%s: Forgejo counts none", replay.name).isZero();
        var branch = replay.client.branch(TOKEN, OWNER, REPO, BRANCH);
        assertThat(Objects.requireNonNull(branch.commit()).message())
                .as("%s: the branch's newest commit names the title", replay.name)
                .isEqualTo("Fix the login\n");
    }

    // Comments lost or misplaced would give a review nobody wrote.
    @Test
    void reviewsAndTheirCommentsAreReadAndARecordedCommentIsWritten() throws Exception {
        var replay = RecordedCase.of("pull-request-reviews");
        PullRequest pull = replay.client.pull(TOKEN, OWNER, REPO, 1);
        assertThat(pull.state()).as("the pull request is open").isEqualTo("open");
        assertThat(Objects.requireNonNull(pull.head()).sha())
                .as("its head is the recorded commit")
                .isEqualTo(HEAD);
        var reviews = replay.client.reviews(TOKEN, OWNER, REPO, 1, 1, 50);
        assertThat(reviews.items())
                .as("two submitted reviews and the reader's own pending one")
                .extracting(PullReview::id, PullReview::state, PullReview::body)
                .containsExactly(
                        tuple(1L, "COMMENT", "Please check both sides of this change."),
                        tuple(2L, "COMMENT", ""),
                        tuple(3L, "PENDING", "Private unfinished review."));
        assertThat(reviews.more()).as("the one page holds every review").isFalse();
        List<PullReviewComment> first = replay.client.reviewComments(TOKEN, OWNER, REPO, 1, 1);
        assertThat(first)
                .as("a new-side and an old-side comment, the old one resolved by core")
                .extracting(
                        PullReviewComment::id,
                        PullReviewComment::path,
                        PullReviewComment::position,
                        PullReviewComment::originalPosition,
                        comment -> comment.resolver() == null ? null : comment.resolver().login())
                .containsExactly(
                        tuple(2L, "login.txt", 2, 0, null),
                        tuple(3L, "settings.txt", 0, 2, "core"));
        assertThat(replay.client.reviewComments(TOKEN, OWNER, REPO, 1, 2))
                .as("the reply review's comment on the same line and side")
                .extracting(
                        PullReviewComment::id,
                        PullReviewComment::path,
                        PullReviewComment::position,
                        comment -> Objects.requireNonNull(comment.user()).login())
                .containsExactly(tuple(5L, "login.txt", 2, "core"));
        assertThat(replay.client.reviewComments(TOKEN, OWNER, REPO, 1, 3))
                .as("the pending review's comment")
                .extracting(PullReviewComment::id, PullReviewComment::body)
                .containsExactly(tuple(7L, "Unsubmitted comment."));
        PullReview written = replay.client.createReview(TOKEN, OWNER, REPO, 1, lineComment());
        assertThat(written.id()).as("the written review's id").isEqualTo(4L);
        assertThat(written.state()).as("it is a comment").isEqualTo("COMMENT");
        assertThat(replay.client.reviewComments(TOKEN, OWNER, REPO, 1, 4))
                .as("its one comment, which a later read names its thread by")
                .extracting(
                        PullReviewComment::id, PullReviewComment::body, PullReviewComment::position)
                .containsExactly(tuple(9L, "Recorded single-line comment.", 3));
        assertThatExceptionOfType(ForgejoException.class)
                .as("a token that may only read cannot write a review")
                .isThrownBy(() -> replay.client.createReview(TOKEN, OWNER, REPO, 1, lineComment()))
                .satisfies(
                        failure -> {
                            assertThat(failure.kind())
                                    .as("its missing scope refuses the credential")
                                    .isEqualTo(FailureKind.CREDENTIAL_REFUSED);
                            assertThat(failure.forgeMessage())
                                    .as("Forgejo names the missing scope")
                                    .isEqualTo(SCOPE_REFUSED);
                        });
        assertThat(replay.client.pull(TOKEN, OWNER, REPO, 1).number())
                .as("a token that may only read reads the pull request")
                .isEqualTo(1L);
        var seen = replay.client.reviews(TOKEN, OWNER, REPO, 1, 1, 50);
        assertThat(seen.items())
                .as("another account sees no pending review of core's")
                .extracting(PullReview::id)
                .containsExactly(1L, 2L, 4L);
        assertThat(seen.total())
                .as("Forgejo's count still counts the hidden pending review")
                .isEqualTo(4L);
        assertThatExceptionOfType(ForgejoException.class)
                .as("reading the account needs read:user")
                .isThrownBy(() -> replay.client.user(TOKEN))
                .satisfies(
                        failure ->
                                assertThat(failure.kind())
                                        .as("the missing scope refuses the credential")
                                        .isEqualTo(FailureKind.CREDENTIAL_REFUSED));
        assertThat(replay.client.user(TOKEN).login())
                .as("with read:user the token names its account")
                .isEqualTo("reviewer");
        replay.requireReplayedWhole();
    }

    private static CreatePullReviewOptions lineComment() {
        return new CreatePullReviewOptions(
                "",
                List.of(
                        new CreatePullReviewComment(
                                "Recorded single-line comment.", 0L, 3L, 0L, "login.txt")),
                HEAD,
                "COMMENT");
    }

    // An account misread would let a token stand for someone else.
    @Test
    void aTokenNamesItsAccount() throws Exception {
        var replay = RecordedCase.of("account-forgejo");
        User user = replay.client.user(TOKEN);
        assertThat(user.login()).as("the token's account").isEqualTo("core");
        replay.requireReplayedWhole();
    }

    // A revoked token echoed in Forgejo's words would leak into what the caller shows.
    @Test
    void aRevokedTokenIsRefusedWithoutItsValueInTheReason() throws Exception {
        var replay = RecordedCase.of("account-refused-forgejo");
        String echoed = "{{token}}";
        assertThatExceptionOfType(ForgejoException.class)
                .as("Forgejo refuses a revoked token with 401")
                .isThrownBy(() -> replay.client.user(echoed))
                .satisfies(
                        failure -> {
                            assertThat(failure.kind())
                                    .as("a 401 refuses the credential")
                                    .isEqualTo(FailureKind.CREDENTIAL_REFUSED);
                            assertThat(failure.forgeMessage())
                                    .as("Forgejo's reason is kept without the token it echoed")
                                    .startsWith("oauth2 grant not found or revoked")
                                    .doesNotContain(echoed);
                        });
        replay.requireReplayedWhole();
    }
}
