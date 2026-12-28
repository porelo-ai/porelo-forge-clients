package org.fuin.porelo.forge.forgejo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.forge.forgejo.ForgejoOperations.Context;
import org.fuin.porelo.forge.forgejo.model.Comment;
import org.fuin.porelo.forge.forgejo.model.Commit;
import org.fuin.porelo.forge.forgejo.model.DeployKey;
import org.fuin.porelo.forge.forgejo.model.Label;
import org.fuin.porelo.forge.forgejo.model.Organization;
import org.fuin.porelo.forge.forgejo.model.OrganizationPermissions;
import org.fuin.porelo.forge.forgejo.model.PublicKey;
import org.fuin.porelo.forge.forgejo.model.PullRequest;
import org.fuin.porelo.forge.forgejo.model.PullReview;
import org.fuin.porelo.forge.forgejo.model.PullReviewComment;
import org.fuin.porelo.forge.forgejo.model.Repository;
import org.fuin.porelo.forge.forgejo.model.User;
import org.fuin.porelo.forge.http.Http;
import org.fuin.porelo.forge.http.HttpObserver;
import org.fuin.porelo.forge.http.Retry;
import org.jspecify.annotations.Nullable;

/** Drives all operations in dependency order in one isolated live environment. */
final class ForgejoScenario {
    /**
     * A public key made only for this test, added and deleted again; its private half was
     * discarded.
     */
    static final String ADDED_PUBLIC_KEY =
            "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIK0/KIjf5jKU1F6jYSWxCNnQbmCGSfgPnYf0DlLinAJn forgejo-added";

    /**
     * A public key made only for this test, added to the repository as a read-only deploy key and
     * deleted again; its private half was discarded.
     */
    static final String DEPLOY_PUBLIC_KEY =
            "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIMYfrnVmGopWsaPkzQkP1JZXPVxD7vaY3PyW5R9mByk2 forgejo-deploy";

    static final String FORKED_REPO = "forked-repo";
    static final String EARLIER_COMMENT = "Earlier general comment fixture";
    static final String EDITED_COMMENT = "Edited general comment fixture";
    static final String LABEL = "area/topic a.b";
    static final String RENAMED_LABEL = "area/renamed a.b";

    private final ForgejoContainer fixture;
    private final ObjectMapper json = ForgejoJson.mapper(Strictness.STRICT);
    private final RecordingHttpClient transport;
    private final ForgejoClient client;
    private final List<Capture> captures = new ArrayList<>();
    private final String sha;
    private String actionsSha = "pending";
    private long index = 1;
    private long review = 1;
    private long run = 1;
    private long job = 1;
    private long key = 1;
    private long comment = 1;
    private long issueComment = 1;
    private long label = 1;
    private long deployKey = 1;
    private long longIndex = 1;
    private String since = "1970-01-01T00:00:00Z";

    /**
     * The recorder reads leniently, so an answer is kept even where it differs from the description
     * and the strict replay then names every difference; the live check reads strictly.
     */
    ForgejoScenario(ForgejoContainer fixture, Strictness strictness) {
        this.fixture = fixture;
        transport = new RecordingHttpClient(fixture.transport());
        client =
                new ForgejoClient(
                                fixture.base(), new Http(transport, HttpObserver.NONE), strictness)
                        .withRetry(Retry.NONE);
        sha =
                fixture.api("GET", ForgejoContainer.repoPath() + "/branches/feature", null)
                        .path("commit")
                        .path("id")
                        .asText();
        if (!sha.matches("[a-f0-9]{40,64}")) {
            throw new IllegalStateException("Feature branch did not return a commit identity");
        }
    }

    /** What the operations so far have made, for the next one to address. */
    private Context context() {
        return new Context(
                ForgejoContainer.OWNER,
                ForgejoContainer.REPO,
                sha,
                actionsSha,
                index,
                review,
                run,
                job,
                key,
                comment,
                issueComment,
                since,
                longIndex,
                label,
                deployKey);
    }

    List<Capture> run() throws Exception {
        for (ForgejoOperations operation : ForgejoOperations.values()) {
            if (operation == ForgejoOperations.runs) {
                fixture.workflow();
                JsonNode jobs = fixture.waitForJobs();
                actionsSha = jobs.path("sha").asText();
                run = jobs.path("run").asLong();
                job = jobs.path("job").asLong();
            }
            if (operation == ForgejoOperations.createIssueComment) {
                since = afterAnEarlierComment();
            }
            if (operation == ForgejoOperations.statusesFirstPage) {
                secondStatus();
            }
            if (operation == ForgejoOperations.pulls) {
                orderedPulls();
            }
            if (operation == ForgejoOperations.pullCommitsAboveMaximum) {
                longIndex = fixture.longPull();
            }
            if (operation == ForgejoOperations.userRepositories) {
                fixture.reachableRepositories();
            }
            if (operation == ForgejoOperations.updateLabel) {
                fixture.api(
                        "POST",
                        ForgejoContainer.repoPath() + "/issues/" + index + "/labels",
                        json.valueToTree(Map.of("labels", List.of(label))));
            }
            JsonNode body = body(operation);
            String token =
                    switch (operation) {
                        // The administrator may push everywhere; the reviewer only where allowed.
                        case createReview, userRepositories, userRepositoriesFirstPage ->
                                fixture.reviewerToken();
                        default -> fixture.adminToken();
                    };
            Object result = operation.invoke(client, token, context(), body);
            requireUsefulResult(operation, result);
            if (operation == ForgejoOperations.updateLabel) {
                var carried = new ArrayList<String>();
                fixture.api(
                                "GET",
                                ForgejoContainer.repoPath() + "/issues/" + index + "/labels",
                                null)
                        .forEach(l -> carried.add(l.path("name").asText()));
                assertThat(carried)
                        .as("the pull request carrying the label carries it under its new name")
                        .containsExactly(RENAMED_LABEL);
            }
            if (operation == ForgejoOperations.plainKeys) {
                String seeded =
                        String.join(
                                " ",
                                List.of(ForgejoContainer.REVIEWER_PUBLIC_KEY.split(" "))
                                        .subList(0, 2));
                assertThat((List<Object>) result)
                        .as("the key page lists exactly the seeded key, without its comment")
                        .containsExactly(seeded);
            }
            switch (result) {
                case PullRequest pull when operation == ForgejoOperations.createPull ->
                        index = identity(pull.number(), "Created pull request has no number");
                case PullReview created when operation == ForgejoOperations.createReview ->
                        review = identity(created.id(), "Created review has no identity");
                case PullReviewComment created
                        when operation == ForgejoOperations.createReviewComment ->
                        comment = identity(created.id(), "Created review comment has no identity");
                case Comment created when operation == ForgejoOperations.createIssueComment ->
                        issueComment = identity(created.id(), "Created comment has no identity");
                case PublicKey added when operation == ForgejoOperations.addKey ->
                        key = identity(added.id(), "Added key has no identity");
                case Label created when operation == ForgejoOperations.createLabel ->
                        label = identity(created.id(), "Created label has no identity");
                case DeployKey added when operation == ForgejoOperations.addDeployKey ->
                        deployKey = identity(added.id(), "Added deploy key has no identity");
                default -> {}
            }
            List<ObjectNode> exchanges = transport.take();
            assertThat(exchanges)
                    .as("each operation must actually exchange a response")
                    .isNotEmpty();
            ObjectNode recording = exchanges.getLast().deepCopy();
            recording.set("request_uri", exchanges.getFirst().path("request_uri"));
            recording.set("exchanges", json.valueToTree(exchanges));
            recording.set("context", json.valueToTree(context()));
            recording.set("request_body", body);
            captures.add(new Capture(operation.name(), recording));
        }
        return List.copyOf(captures);
    }

    private static long identity(@Nullable Long id, String missing) {
        if (id == null || id < 1) {
            throw new IllegalStateException(missing);
        }
        return id;
    }

    /**
     * Opens two more pull requests after the first, each in a later second, then comments on the
     * first, so the order of creation and the order of last update differ.
     */
    private void orderedPulls() throws InterruptedException {
        nextSecond();
        fixture.branchPull("order-second", "Second in order");
        nextSecond();
        fixture.branchPull("order-third", "Third in order");
        nextSecond();
        fixture.api(
                "POST",
                ForgejoContainer.repoPath() + "/issues/" + index + "/comments",
                json.valueToTree(Map.of("body", "Updates the oldest pull request")));
    }

    /** Waits into the next whole second, as Forgejo keeps its times to the second. */
    private static void nextSecond() throws InterruptedException {
        Instant next = Instant.now().plusSeconds(1).truncatedTo(ChronoUnit.SECONDS);
        Thread.sleep(Math.max(0, Duration.between(Instant.now(), next).toMillis()) + 50);
    }

    /** Gives the commit a second status, so one per page makes a next page and a full last one. */
    private void secondStatus() {
        fixture.api(
                "POST",
                ForgejoContainer.repoPath() + "/statuses/" + sha,
                json.valueToTree(
                        Map.of(
                                "state",
                                "success",
                                "context",
                                "fixture/second",
                                "description",
                                "Second status",
                                "target_url",
                                "https://example.org/build/2")));
    }

    /**
     * Writes a comment, then waits into the next whole second and returns it, so reading since then
     * must leave the earlier comment out.
     */
    private String afterAnEarlierComment() throws InterruptedException {
        fixture.api(
                "POST",
                ForgejoContainer.repoPath() + "/issues/" + index + "/comments",
                json.valueToTree(Map.of("body", EARLIER_COMMENT)));
        Instant next = Instant.now().plusSeconds(1).truncatedTo(ChronoUnit.SECONDS);
        Thread.sleep(Math.max(0, Duration.between(Instant.now(), next).toMillis()) + 50);
        return next.toString();
    }

    private JsonNode body(ForgejoOperations operation) {
        return json.valueToTree(
                switch (operation) {
                    case createHook ->
                            Map.of(
                                    "type",
                                    "forgejo",
                                    "active",
                                    true,
                                    "events",
                                    // Forgejo has no wildcard: an unknown name subscribes to
                                    // nothing.
                                    List.of(
                                            "pull_request",
                                            "pull_request_review_approved",
                                            "pull_request_review_rejected",
                                            "pull_request_review_comment",
                                            "action_run_success",
                                            "action_run_failure"),
                                    "config",
                                    Map.of(
                                            "url",
                                            fixture.hookUrl(),
                                            "content_type",
                                            "json",
                                            "secret",
                                            fixture.hookSecret()));
                    case createPull ->
                            Map.of(
                                    "base",
                                    "main",
                                    "head",
                                    "feature",
                                    "title",
                                    "Review fixture",
                                    "body",
                                    "Exercise a real review");
                    case createReview ->
                            Map.of(
                                    "event",
                                    "APPROVED",
                                    "body",
                                    "Approved fixture",
                                    "commit_id",
                                    sha,
                                    "comments",
                                    List.of(
                                            Map.of(
                                                    "path",
                                                    "review.txt",
                                                    "new_position",
                                                    1,
                                                    "old_position",
                                                    0,
                                                    "body",
                                                    "Review comment fixture")));
                    case createReviewComment ->
                            Map.of(
                                    "path",
                                    "review.txt",
                                    "new_position",
                                    1,
                                    "body",
                                    "Added review comment fixture");
                    case createIssueComment -> Map.of("body", "General comment fixture");
                    case editIssueComment -> Map.of("body", EDITED_COMMENT);
                    case dismissReview -> Map.of("message", "Exercise dismissal", "priors", false);
                    case createStatus ->
                            Map.of(
                                    "state",
                                    "success",
                                    "context",
                                    "fixture/build",
                                    "description",
                                    "Fixture passed",
                                    "target_url",
                                    "https://example.org/build/1");
                    case createRepository -> Map.of("name", ForgejoOperations.CREATED_REPO);
                    case addKey -> Map.of("title", "Added key", "key", ADDED_PUBLIC_KEY);
                    case createLabel ->
                            Map.of(
                                    "name",
                                    LABEL,
                                    "color",
                                    "#0e8a16",
                                    "description",
                                    "Fixture label");
                    // The description left out, so the recording shows whether Forgejo keeps it.
                    case updateLabel -> Map.of("name", RENAMED_LABEL, "color", "#b60205");
                    case addDeployKey ->
                            Map.of(
                                    "title",
                                    "Deploy key",
                                    "key",
                                    DEPLOY_PUBLIC_KEY,
                                    "read_only",
                                    true);
                    case fork -> Map.of("name", FORKED_REPO);
                    // What the client sends of itself, so the replay checks it.
                    case closePull -> Map.of("state", "closed");
                    default -> null;
                });
    }

    static void requireUsefulResult(ForgejoOperations operation, Object result) {
        assertThat(result).as("%s must return a payload", operation).isNotNull();
        if (operation == ForgejoOperations.issueComments) {
            assertThat((List<?>) result)
                    .extracting(value -> ((Comment) value).body())
                    .as("reading since a time finds the comment after it and not the one before")
                    .contains(EDITED_COMMENT)
                    .doesNotContain(EARLIER_COMMENT);
        }
        if (operation == ForgejoOperations.pulls || operation == ForgejoOperations.pullsNewest) {
            var pulls = ((Page<?>) result).items().stream().map(PullRequest.class::cast).toList();
            assertThat(pulls)
                    .as("%s lists the three open pull requests", operation)
                    .extracting(PullRequest::number)
                    .hasSize(3)
                    .doesNotHaveDuplicates();
        }
        // Forgejo 17's own order was measured the same as sort=newest, not by the last update.
        if (operation == ForgejoOperations.pulls || operation == ForgejoOperations.pullsNewest) {
            var created =
                    ((Page<?>) result)
                            .items().stream()
                                    .map(pull -> ((PullRequest) pull).createdAt())
                                    .toList();
            assertThat(created)
                    .as("%s lists the newest created first", operation)
                    .doesNotContainNull()
                    .doesNotHaveDuplicates()
                    .isSortedAccordingTo(
                            java.util.Comparator.<java.time.OffsetDateTime>reverseOrder());
        }
        if (operation == ForgejoOperations.pullCommits) {
            var commits = ((Page<?>) result).items().stream().map(Commit.class::cast).toList();
            assertThat(commits)
                    .as("the fixture's commits are one by an account and one by none")
                    .hasSize(2);
            assertThat(commits.getFirst().author())
                    .as("the last commit's author is linked")
                    .isNotNull();
            assertThat(commits.getLast().author())
                    .as("no account has the first commit's address")
                    .isNull();
            assertThat(commits.getLast().commit().verification())
                    .as("the verdict is asked for")
                    .isNotNull();
        }
        if (operation == ForgejoOperations.pullCommitsAboveMaximum) {
            var capped = (Page<?>) result;
            assertThat(capped.items())
                    .as("a limit above the maximum comes back capped")
                    .hasSize(ForgejoContainer.FORGEJO_MAXIMUM);
            assertThat(capped.more()).as("the capped page says more follows").isTrue();
            assertThat(capped.total())
                    .as("the page counts the whole list")
                    .isEqualTo(ForgejoContainer.FORGEJO_MAXIMUM + 1L);
        }
        if (operation == ForgejoOperations.statusesFirstPage) {
            assertThat(((Page<?>) result).more())
                    .as("a page with a next link says a further page follows")
                    .isTrue();
        }
        if (operation == ForgejoOperations.statusesLastPage) {
            assertThat(((Page<?>) result).more())
                    .as("a full last page says nothing follows")
                    .isFalse();
        }
        if (operation == ForgejoOperations.createLabel) {
            var created = (Label) result;
            assertThat(created.name()).as("the label keeps its whole name").isEqualTo(LABEL);
            assertThat(created.color()).as("its color, answered without #").isEqualTo("0e8a16");
            assertThat(created.description()).as("its description").isEqualTo("Fixture label");
        }
        if (operation == ForgejoOperations.updateLabel) {
            var changed = (Label) result;
            assertThat(changed.name())
                    .as("the label takes its whole new name")
                    .isEqualTo(RENAMED_LABEL);
            assertThat(changed.color()).as("its new color, answered without #").isEqualTo("b60205");
            assertThat(changed.description())
                    .as("its description, sent as null, stays as it was")
                    .isEqualTo("Fixture label");
        }
        if (operation == ForgejoOperations.labels) {
            assertThat(((Page<?>) result).items())
                    .as("the repository's labels include the created one")
                    .anyMatch(l -> LABEL.equals(((Label) l).name()));
        }
        if (operation == ForgejoOperations.orgRepositories) {
            assertThat(((Page<?>) result).items())
                    .as("the organization's repositories include the created one")
                    .anyMatch(r -> ForgejoOperations.CREATED_REPO.equals(((Repository) r).name()));
        }
        if (operation == ForgejoOperations.userRepositories) {
            assertThat(((Page<?>) result).items())
                    .extracting(
                            r -> ((Repository) r).fullName(),
                            r -> ((Repository) r)._private(),
                            r -> ((Repository) r).empty(),
                            r ->
                                    java.util.Objects.requireNonNull(((Repository) r).permissions())
                                            .push())
                    .as("the reviewer's own, shared and team repositories with their flags")
                    .containsExactlyInAnyOrder(
                            tuple(
                                    ForgejoContainer.OWNER + "/" + ForgejoContainer.REPO,
                                    false,
                                    false,
                                    true),
                            tuple(
                                    ForgejoContainer.OWNER + "/" + ForgejoContainer.READ_ONLY,
                                    true,
                                    false,
                                    false),
                            tuple(
                                    ForgejoContainer.TEAM_ORG + "/" + ForgejoContainer.TEAM_REPO,
                                    true,
                                    false,
                                    false),
                            tuple(
                                    ForgejoContainer.REVIEWER + "/" + ForgejoContainer.EMPTY,
                                    true,
                                    true,
                                    true));
        }
        if (operation == ForgejoOperations.userRepositoriesFirstPage) {
            assertThat(((Page<?>) result).more()).as("a further page follows").isTrue();
        }
        if (operation == ForgejoOperations.addDeployKey) {
            var added = (DeployKey) result;
            assertThat(added.readOnly()).as("the deploy key is read-only").isTrue();
            assertThat(added.title()).as("the deploy key keeps its title").isEqualTo("Deploy key");
        }
        if (operation == ForgejoOperations.deployKeys) {
            assertThat(((Page<?>) result).items())
                    .as("the repository lists the added deploy key")
                    .anyMatch(k -> "Deploy key".equals(((DeployKey) k).title()));
        }
        if (operation == ForgejoOperations.profile) {
            assertThat(((User) result).login())
                    .as("the profile is the asked account's")
                    .isEqualTo(ForgejoContainer.REVIEWER);
        }
        if (operation == ForgejoOperations.organization) {
            assertThat(((Organization) result).name())
                    .as("the organization read is the asked one")
                    .isEqualTo(ForgejoContainer.OWNER);
        }
        if (operation == ForgejoOperations.commits) {
            assertThat(((Page<?>) result).items())
                    .as("the repository's commits carry their revisions")
                    .allMatch(commit -> ((Commit) commit).sha() != null);
        }
        if (operation == ForgejoOperations.closePull) {
            var closed = (PullRequest) result;
            assertThat(closed.state()).as("the pull request is closed").isEqualTo("closed");
            assertThat(closed.merged()).as("and not merged").isNotEqualTo(Boolean.TRUE);
        }
        if (operation == ForgejoOperations.forks) {
            assertThat(((Page<?>) result).items())
                    .as("the repository lists the fork just made, with its owner and parent")
                    .anyMatch(
                            r -> {
                                var fork = (Repository) r;
                                return FORKED_REPO.equals(fork.name())
                                        && Boolean.TRUE.equals(fork.fork())
                                        && fork.owner() != null
                                        && fork.parent() != null
                                        && ForgejoContainer.REPO.equals(fork.parent().name());
                            });
            return;
        }
        if (operation == ForgejoOperations.fork) {
            var forked = (Repository) result;
            assertThat(forked.name()).as("the fork takes the asked name").isEqualTo(FORKED_REPO);
            assertThat(forked.fork()).as("the answer is a fork").isTrue();
            return;
        }
        if (result instanceof Page<?> page) {
            assertThat(page.items())
                    .as("%s must exercise a seeded item, not only an empty page", operation)
                    .isNotEmpty();
        } else if (result instanceof Collection<?> collection) {
            assertThat(collection)
                    .as("%s must exercise a seeded item, not only an empty array", operation)
                    .isNotEmpty();
        } else if (result instanceof JobLog logs) {
            assertThat(logs.text())
                    .as("the live job must execute and produce its expected output")
                    .contains("fixture-complete");
        } else if (result instanceof OrganizationPermissions permissions) {
            assertThat(permissions.isOwner())
                    .as("the fixture administrator owns the seeded organization")
                    .isTrue();
        } else if (result instanceof Repository repository) {
            assertThat(repository.name())
                    .as("repository creation and lookup address the same fixture repository")
                    .isEqualTo(ForgejoOperations.CREATED_REPO);
        }
    }

    record Capture(String operation, ObjectNode recording) {}
}
