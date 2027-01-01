package org.fuin.porelo.forge.github;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.http.HttpClient;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeSet;
import java.util.function.Consumer;
import org.fuin.porelo.forge.github.GitHubGraphQl.FieldValue;
import org.fuin.porelo.forge.github.GitHubGraphQl.IssueBoard;
import org.fuin.porelo.forge.github.GitHubGraphQl.ItemValue;
import org.fuin.porelo.forge.github.GitHubGraphQl.ProjectField;
import org.fuin.porelo.forge.github.GitHubGraphQl.ProjectFields;
import org.fuin.porelo.forge.github.model.DeployKey;
import org.fuin.porelo.forge.github.model.FullRepository;
import org.fuin.porelo.forge.github.model.Issue;
import org.fuin.porelo.forge.github.model.IssueField;
import org.fuin.porelo.forge.github.model.IssueLabelsInner;
import org.fuin.porelo.forge.github.model.IssuesCreateRequest;
import org.fuin.porelo.forge.github.model.IssuesUpdateRequest;
import org.fuin.porelo.forge.github.model.Label;
import org.fuin.porelo.forge.github.model.PublicUser;
import org.fuin.porelo.forge.github.model.PullRequest;
import org.fuin.porelo.forge.github.model.PullRequestReviewComment;
import org.fuin.porelo.forge.github.model.PullsCreateRequest;
import org.fuin.porelo.forge.github.model.PullsCreateReviewCommentRequest;
import org.fuin.porelo.forge.http.Http;
import org.fuin.porelo.forge.http.HttpObserver;
import org.fuin.porelo.forge.http.Retry;
import org.jspecify.annotations.Nullable;

/**
 * Records every issue and project call with one token: makes two issues in the fixture repository,
 * one in the kept repository and a project of its own, records each call in turn, measures what the
 * plans leave open, and deletes all it made, also on interrupt.
 */
final class GitHubIssueScenario implements AutoCloseable {
    // A second repository of the same owner, for links across repositories.
    static final String OTHER_REPO = "forge-clients-live-2";
    // A well-formed issue node id of no issue.
    static final String UNKNOWN_ISSUE = "I_kwDOAAAAAM4AAAAB";
    // Bounded, so a board GitHub keeps answering as changed fails the recording, never loops.
    private static final int SETTLE_ATTEMPTS = 3;
    // The same pause the recording gives GitHub's issue list to catch up.
    private static final long SETTLE_PAUSE_MILLIS = 2000;

    private final String token;
    private final String prefix;
    private final Consumer<String> report;
    private final RecordingHttpClient transport;
    private final GitHubClient client;
    private final GitHubGraphQl graphql;
    private final GitHubClient setup;
    private final GitHubGraphQl setupGraphql;
    private final HttpClient http;
    private final ObjectMapper json = GitHubJson.mapper(Strictness.STRICT);
    // The interrupt hook reads these from its own thread.
    private final List<String> madeIssues =
            java.util.Collections.synchronizedList(new ArrayList<>());
    private final List<String> closableIssues =
            java.util.Collections.synchronizedList(new ArrayList<>());
    private volatile @Nullable String madeProject;
    private final Thread shutdown = new Thread(this::cleanUpQuietly);
    private boolean cleaned;

    private final Instant since =
            Instant.now().minus(10, ChronoUnit.MINUTES).truncatedTo(ChronoUnit.SECONDS);
    private long number;
    private long other;
    private String issueA = "pending";
    private String issueB = "pending";
    private long subIssueId;
    private long thirdIssueId;
    private long thirdNumber;
    private String thirdIssue = "pending";
    // The issues the batch made, which the board steps put on the board.
    private final List<String> batchIssues = new ArrayList<>();
    private String etag = "pending";
    private String itemsEtag = "pending";
    private @Nullable JsonNode itemsBody;
    private String labelName;
    private int projectNumber;
    private String projectId = "pending";
    private String repositoryId = "pending";
    private List<String> itemIds = List.of();
    private String fieldId = "pending";
    private String statusFieldId = "pending";
    private String statusOptionId = "pending";
    private String doneOptionId = "pending";
    private String textFieldId = "pending";
    private String numberFieldId = "pending";
    private List<Long> fieldDatabaseIds = List.of();
    private String login = "pending";
    private long deployKey;
    private long pull;
    private @Nullable String pullBranch;

    /** Sorts the run's empty repository before the test organization's others. */
    private static final String EMPTY = "empty-";

    /** Every repository the run made, deleted after the cases that need it. */
    private final java.util.Set<String> forks =
            java.util.Collections.synchronizedSet(new java.util.LinkedHashSet<>());

    private String firstFork = "pending";
    private final List<String> orderBranches =
            java.util.Collections.synchronizedList(new ArrayList<>());
    private final List<Long> orderPulls = java.util.Collections.synchronizedList(new ArrayList<>());
    private String deployPublicKey = "pending";
    private String reviewThread = "pending";
    private long reviewComment;
    private String reviewedCommit = "pending";

    // The kept board, once the run has found it: from then on it is put back at the end.
    private volatile @Nullable String keptBoard;
    private int keptBoardNumber;
    private List<String> keptBoardItems = List.of();
    // The filtered items' ids and times, which their stamps must repeat.
    private List<String> keptAnswered = List.of();

    GitHubIssueScenario(HttpClient http, String token, String runId, Consumer<String> report) {
        this.token = token;
        this.http = http;
        this.prefix = "forge-client-issues-" + runId;
        this.labelName = label();
        this.report = report;
        transport = new RecordingHttpClient(http);
        client =
                new GitHubClient(
                                GitHubFixture.BASE,
                                GitHubFixture.WEB,
                                new Http(transport, HttpObserver.NONE),
                                Strictness.LENIENT)
                        .withRetry(Retry.NONE);
        graphql =
                new GitHubGraphQl(GitHubFixture.BASE, new Http(transport, HttpObserver.NONE))
                        .withRetry(Retry.NONE);
        setup =
                new GitHubClient(
                                GitHubFixture.BASE,
                                GitHubFixture.WEB,
                                new Http(http, HttpObserver.NONE),
                                Strictness.LENIENT)
                        .withRetry(Retry.NONE);
        setupGraphql =
                new GitHubGraphQl(GitHubFixture.BASE, new Http(http, HttpObserver.NONE))
                        .withRetry(Retry.NONE);
    }

    private GitHubIssueOperations.Context context(GitHubIssueOperations operation) {
        return switch (operation) {
            case keptItemsUpdatedSince, keptItemStampsUpdatedSince ->
                    context()
                            .onBoard(
                                    keptBoardNumber,
                                    Objects.requireNonNull(keptBoard, "the kept board"),
                                    keptBoardItems);
            default -> context();
        };
    }

    private GitHubIssueOperations.Context context() {
        return new GitHubIssueOperations.Context(
                GitHubFixture.OWNER,
                GitHubFixture.REPO,
                prefix,
                number,
                other,
                subIssueId,
                thirdIssueId,
                OTHER_REPO,
                thirdNumber,
                since.toString(),
                etag,
                itemsEtag,
                projectNumber,
                projectId,
                repositoryId,
                List.of(issueA, issueB),
                UNKNOWN_ISSUE,
                itemIds,
                fieldId,
                statusFieldId,
                statusOptionId,
                textFieldId,
                numberFieldId,
                fieldDatabaseIds,
                labelName,
                login,
                deployKey,
                pull,
                firstFork,
                reviewThread,
                reviewComment,
                reviewedCommit);
    }

    /** The run's label, with a slash, a space and a dot, so its name must reach GitHub whole. */
    private String label() {
        return prefix + "/topic a.b";
    }

    /** The name the run's label is changed to, again with a slash, a space and a dot. */
    private String renamedLabel() {
        return prefix + "/renamed a.b";
    }

    /** The account the token belongs to, which the recordings name as the reviewer. */
    String login() {
        String login =
                data("query { viewer { login } }", Map.of()).path("viewer").path("login").asText();
        if (!login.matches("[A-Za-z0-9-]{1,39}"))
            throw new IllegalStateException("The token's account has no login");
        return login;
    }

    List<GitHubScenario.Capture> run() throws Exception {
        Runtime.getRuntime().addShutdownHook(shutdown);
        repositoryId =
                data(
                                "query($o: String!, $r: String!) { repository(owner: $o, name: $r) { id } }",
                                Map.of("o", GitHubFixture.OWNER, "r", GitHubFixture.REPO))
                        .path("repository")
                        .path("id")
                        .asText();
        makeProject();
        List<GitHubScenario.Capture> captures = new ArrayList<>();
        for (var operation : GitHubIssueOperations.values()) {
            before(operation);
            var context = context(operation);
            var body = body(operation);
            Object result = operation.invoke(client, graphql, token, context, body);
            for (int attempt = 1;
                    operation == GitHubIssueOperations.projectItemsNotModified
                            && result instanceof Conditional<?> read
                            && read.changed();
                    attempt++) {
                settleItemsEtag(read, attempt);
                context = context();
                result = operation.invoke(client, graphql, token, context, body);
            }
            // What a call made is owned before it is judged, so a failed check still cleans it up.
            if (operation == GitHubIssueOperations.createIssue && result instanceof Issue a)
                made(a);
            if (operation == GitHubIssueOperations.createIssues && result instanceof Batch<?> batch)
                for (var outcome : batch.outcomes())
                    if (outcome.value() instanceof GitHubGraphQl.CreatedIssue created) {
                        madeIssues.add(created.id());
                        batchIssues.add(created.id());
                        closableIssues.add(GitHubFixture.REPO + "#" + created.number());
                    }
            requireUsefulResult(operation, result, context);
            after(operation, result);
            var exchanges = transport.take();
            if (exchanges.isEmpty())
                throw new IllegalStateException("Operation exchanged no response: " + operation);
            // A recorded operation is one exchange: only setup steps are ever tried again.
            if (exchanges.size() != 1)
                throw new IllegalStateException(
                        operation + " exchanged " + exchanges.size() + " answers, not one");
            if (operation == GitHubIssueOperations.projectItemsIfChanged)
                itemsBody = answerBody(exchanges.getLast());
            var recording = exchanges.getLast().deepCopy();
            recording.set("request_uri", exchanges.getFirst().path("request_uri"));
            recording.set("exchanges", json.valueToTree(exchanges));
            recording.set("context", json.valueToTree(context));
            if (operation.path(context).equals("/graphql"))
                recording.set(
                        "request_body",
                        json.readTree(GitHubRecordingTest.requestBody(transport.lastRequest())));
            else recording.set("request_body", body);
            captures.add(new GitHubScenario.Capture(operation.name(), recording));
            // Before the item delete, while both issues are on the board and open.
            if (operation == GitHubIssueOperations.readIssueComments) captures.addAll(boardSteps());
        }
        measureOptionReplacement();
        return List.copyOf(captures);
    }

    private void before(GitHubIssueOperations operation) throws Exception {
        switch (operation) {
            case profile -> login = login();
            case userRepositories -> makeEmptyRepository();
            case closePull -> openPull();
            // Named before the request, so a fork made under a lost answer is deleted too.
            case fork -> forks.add(prefix + "-fork");
            case forkAgain -> forks.add(prefix + "-fork-2");
            case GitHubIssueOperations.forks -> awaitForksListed();
            case pullsDefaultOrder -> {
                orderPulls.add(branchPull(prefix + "-order-1"));
                // GitHub keeps its times to the second, so the second opens in a later one.
                Thread.sleep(1_100);
                orderPulls.add(branchPull(prefix + "-order-2"));
            }
            case addDeployKey -> deployPublicKey = GitHubFixture.newPublicKey();
            case keptItemsUpdatedSince -> putOnKeptBoard();
            case outdatedThreads -> makeOutdatedThread();
            case issue -> {
                var b =
                        setupStep(
                                "make the second issue",
                                () ->
                                        setup.createIssue(
                                                token,
                                                GitHubFixture.OWNER,
                                                GitHubFixture.REPO,
                                                newIssue("b")));
                made(b);
                other = b.number();
                subIssueId = b.id();
                issueB = b.nodeId();
                var c =
                        setupStep(
                                "make the other repository's issue",
                                () ->
                                        setup.createIssue(
                                                token,
                                                GitHubFixture.OWNER,
                                                OTHER_REPO,
                                                newIssue("c")));
                made(c);
                thirdIssueId = c.id();
                thirdNumber = c.number();
                thirdIssue = c.nodeId();
            }
            case issues -> awaitListed();
            case projectItems -> awaitBoardItems();
            case addProjectItems -> awaitIssuesResolved();
            case updateLabel ->
                    checkedStep(
                            "label the issue",
                            () ->
                                    setup.updateIssue(
                                            token,
                                            GitHubFixture.OWNER,
                                            GitHubFixture.REPO,
                                            number,
                                            new IssuesUpdateRequest(
                                                    null,
                                                    null,
                                                    null,
                                                    null,
                                                    null,
                                                    null,
                                                    List.of(label()),
                                                    null,
                                                    null,
                                                    null)));
            case statusChanges ->
                    checkedStep(
                            "move the item's status",
                            () ->
                                    setupGraphql.setFieldValues(
                                            token,
                                            projectId,
                                            List.of(
                                                    FieldValue.option(
                                                            itemIds.get(0),
                                                            statusFieldId,
                                                            doneOptionId))));
            default -> {}
        }
    }

    /**
     * GitHub at times answers the board's read with the tag of the read before as changed, with a
     * new tag: an answer with the same items is dropped and the read made again with the new tag,
     * while one with other items fails the recording and names where they changed.
     */
    private void settleItemsEtag(Conditional<?> read, int attempt) throws Exception {
        var changes =
                changes(
                        Objects.requireNonNull(itemsBody, "the board's first answer"),
                        answerBody(transport.take().getLast()),
                        "");
        if (!changes.isEmpty())
            throw new IllegalStateException(
                    "The board changed between two reads, at " + String.join(", ", changes));
        if (attempt == SETTLE_ATTEMPTS)
            throw new IllegalStateException(
                    "GitHub answered the board with the same items as changed "
                            + attempt
                            + " times, its items the same");
        report("items answered changed with the same items, read again with the new entity tag");
        itemsEtag = Objects.requireNonNull(read.etag(), "the items' new entity tag");
        Thread.sleep(SETTLE_PAUSE_MILLIS);
    }

    private JsonNode answerBody(JsonNode exchange) throws Exception {
        return json.readTree(exchange.path("body").asText());
    }

    /** The JSON pointers at which two answers differ, empty when they are the same. */
    static List<String> changes(JsonNode before, JsonNode after, String at) {
        if (before.equals(after)) return List.of();
        List<String> found = new ArrayList<>();
        if (before.isObject() && after.isObject()) {
            var names = new TreeSet<String>();
            before.fieldNames().forEachRemaining(names::add);
            after.fieldNames().forEachRemaining(names::add);
            for (var name : names)
                found.addAll(changes(before.path(name), after.path(name), at + "/" + name));
        } else if (before.isArray() && after.isArray() && before.size() == after.size()) {
            for (int i = 0; i < before.size(); i++)
                found.addAll(changes(before.get(i), after.get(i), at + "/" + i));
        } else found.add(at.isEmpty() ? "/" : at);
        return found;
    }

    /** Waits until GitHub's board lists the items the run added, which it may do a little later. */
    private void awaitBoardItems() throws Exception {
        for (int attempt = 0; attempt < 30; attempt++) {
            var listed =
                    setupStep(
                                    "read the board",
                                    () ->
                                            setupGraphql.projectItems(
                                                    token,
                                                    GitHubFixture.OWNER,
                                                    projectNumber,
                                                    null))
                            .items()
                            .stream()
                            .map(GitHubGraphQl.ProjectItem::id)
                            .toList();
            if (listed.containsAll(itemIds)) {
                report("board listed the added items after about " + 2 * attempt + " s");
                return;
            }
            Thread.sleep(2000);
        }
        throw new IllegalStateException("GitHub's board did not list the added items in a minute");
    }

    /** Waits until GitHub's fork list shows the run's two forks, which it may do a little later. */
    private void awaitForksListed() throws Exception {
        for (int attempt = 0; attempt < 15; attempt++) {
            var listed =
                    setupStep(
                                    "read the fork list",
                                    () ->
                                            setup.forks(
                                                    token,
                                                    GitHubFixture.OWNER,
                                                    GitHubFixture.REPO,
                                                    1,
                                                    2))
                            .items()
                            .stream()
                            .map(org.fuin.porelo.forge.github.model.MinimalRepository::name)
                            .toList();
            if (listed.containsAll(List.of(prefix + "-fork", prefix + "-fork-2"))) {
                report("fork list showed the run's forks after about " + 2 * attempt + " s");
                return;
            }
            Thread.sleep(2000);
        }
        throw new IllegalStateException("GitHub's fork list did not show the run's forks");
    }

    /**
     * Makes a private repository without a commit and waits until the token's list starts with it.
     */
    private void makeEmptyRepository() throws Exception {
        String name = EMPTY + prefix;
        // Named before the request, so one made under a lost answer is deleted too.
        forks.add(name);
        rest(
                "POST",
                "orgs/" + GitHubFixture.OWNER + "/repos",
                Map.of("name", name, "private", true));
        String first = "none";
        for (int attempt = 0; attempt < 15; attempt++) {
            var listed =
                    setupStep(
                            "read the token's repositories",
                            () -> setup.userRepositories(token, 1, 2));
            if (!listed.items().isEmpty()) first = listed.items().getFirst().name();
            if (first.equals(name)) {
                report("the token's list showed the new repository after " + 2 * attempt + " s");
                return;
            }
            Thread.sleep(2000);
        }
        throw new IllegalStateException(
                "The token's list starts with " + first + ", not with the new " + name);
    }

    /** Waits until GitHub's issue list shows the run's issues, which it may do a little later. */
    private void awaitListed() throws Exception {
        for (int attempt = 0; attempt < 30; attempt++) {
            var listed =
                    setupStep(
                            "read the issue list",
                            () ->
                                    setup.issues(
                                            token,
                                            GitHubFixture.OWNER,
                                            GitHubFixture.REPO,
                                            "open",
                                            null,
                                            since,
                                            1,
                                            50));
            if (listed.items().stream().filter(i -> i.title().startsWith(prefix)).count() >= 2) {
                report("issue list showed the new issues after about " + 2 * attempt + " s");
                return;
            }
            Thread.sleep(2000);
        }
        throw new IllegalStateException("GitHub's list did not show the new issues in a minute");
    }

    private void after(GitHubIssueOperations operation, Object result) throws Exception {
        switch (operation) {
            case addDeployKey -> deployKey = Objects.requireNonNull(((DeployKey) result).id());
            case pullsDefaultOrder -> removeOrderPulls();
            case forkContentsWhileCopying ->
                    report(
                            "fork contents read at once answered "
                                    + (result instanceof GitHubException refused
                                            ? refused.status() + " " + refused.kind()
                                            : ((Page<?>) result).items().size() + " commits"));
            case fork -> {
                firstFork = Objects.requireNonNull(((FullRepository) result).name());
                forks.add(firstFork);
            }
            case forkAgain, forkAgainSameName -> {
                if (result instanceof FullRepository forked)
                    forks.add(Objects.requireNonNull(forked.name()));
                report(
                        operation
                                + " answered "
                                + (result instanceof GitHubException refused
                                        ? refused.status() + " " + refused.kind()
                                        : "the fork " + ((FullRepository) result).name()));
                if (operation == GitHubIssueOperations.forkAgainSameName) removeForks();
            }
            case userRepositories -> removeForks();
            case closePull -> removePullBranch();
            case keptItemsUpdatedSince ->
                    keptAnswered =
                            ((GitHubGraphQl.ProjectItems) result)
                                    .items().stream()
                                            .map(item -> item.id() + " " + item.updatedAt())
                                            .toList();
            case keptItemStampsUpdatedSince -> {
                var stamped =
                        ((GitHubGraphQl.ItemStamps) result)
                                .items().stream()
                                        .map(stamp -> stamp.id() + " " + stamp.updatedAt())
                                        .toList();
                if (!stamped.equals(keptAnswered))
                    throw new IllegalStateException(
                            "The filtered stamps "
                                    + stamped
                                    + " are not the filtered items "
                                    + keptAnswered);
                clearKeptBoard();
            }
            case outdatedComments, outdatedCommentsReplied ->
                    ((Page<?>) result)
                            .items().stream()
                                    .map(PullRequestReviewComment.class::cast)
                                    .forEach(this::reportLines);
            case outdatedThreadResolved -> removeOrderPulls();
            case updateLabel -> {
                labelName = renamedLabel();
                var carried =
                        setup
                                .issue(token, GitHubFixture.OWNER, GitHubFixture.REPO, number)
                                .labels()
                                .stream()
                                .map(IssueLabelsInner::name)
                                .toList();
                report("issue carrying the changed label lists " + carried);
                if (!carried.equals(List.of(renamedLabel())))
                    throw new IllegalStateException(
                            "The issue does not carry the label under its new name alone: "
                                    + carried);
            }
            case createIssue -> {
                var a = (Issue) result;
                number = a.number();
                issueA = a.nodeId();
                typeIssueA();
            }
            case issuesIfChanged -> {
                var read = (Conditional<?>) result;
                etag = Objects.requireNonNull(read.etag(), "the issue list's entity tag");
                report(
                        "issues ETag weak="
                                + etag.startsWith("W/")
                                + " remaining="
                                + remaining(read));
            }
            case issuesNotModified -> {
                var read = (Conditional<?>) result;
                report("issues 304 changed=" + read.changed() + " remaining=" + remaining(read));
            }
            case parentIssueNone -> report("parent of an issue without one: " + describe(result));
            case refusedPermissions ->
                    report(
                            "refusal: "
                                    + describe(result)
                                    + " accepted="
                                    + ((GitHubException) result).acceptedPermissions());
            case projectFields -> readFields((ProjectFields) result);
            case setFieldOptions -> {
                var options = ((GitHubGraphQl.FieldOptions) result).options();
                report(
                        "setFieldOptions answered "
                                + options.size()
                                + " options, names "
                                + options.stream().map(GitHubGraphQl.FieldOption::name).toList());
            }
            case addProjectItems -> {
                var batch = (Batch<?>) result;
                itemIds =
                        batch.outcomes().stream()
                                .map(outcome -> (String) Objects.requireNonNull(outcome.value()))
                                .toList();
            }
            case deleteProjectItems -> {
                var batch = (Batch<?>) result;
                var place =
                        setupGraphql.issueBoard(token, List.of(issueA), projectId).issues().get(0);
                report(
                        "delete batch: outcomes "
                                + batch.outcomes().stream()
                                        .map(o -> o.error() == null ? "deleted" : "refused")
                                        .toList()
                                + "; issue still read="
                                + (place != null)
                                + ", still on the project="
                                + (place != null && place.itemId() != null));
            }
            case setFieldValuesPartly -> {
                var batch = (Batch<?>) result;
                var board = setupGraphql.issueBoard(token, List.of(issueA, issueB), projectId);
                report(
                        "partial batch: outcomes "
                                + batch.outcomes().stream()
                                        .map(o -> o.error() == null ? "saved" : "refused")
                                        .toList()
                                + "; part before the refused one applied="
                                + hasText(board, 0, textFieldId, "partly")
                                + ", part after applied="
                                + hasNumber(board, 1, numberFieldId, 7));
            }
            case projectItemsIfChanged -> {
                var read = (Conditional<?>) result;
                itemsEtag = Objects.requireNonNull(read.etag(), "the items' entity tag");
                report(
                        "items ETag weak="
                                + itemsEtag.startsWith("W/")
                                + " remaining="
                                + remaining(read));
            }
            case projectItemsNotModified -> {
                var read = (Conditional<?>) result;
                report("items 304 changed=" + read.changed() + " remaining=" + remaining(read));
                setup.projectItemsIfChanged(
                        token,
                        GitHubFixture.OWNER,
                        projectNumber,
                        null,
                        50,
                        fieldDatabaseIds,
                        itemsEtag);
                setupGraphql.setFieldValues(
                        token,
                        projectId,
                        List.of(FieldValue.number(itemIds.get(0), numberFieldId, 11)));
                var again =
                        setup.projectItemsIfChanged(
                                token,
                                GitHubFixture.OWNER,
                                projectNumber,
                                null,
                                50,
                                fieldDatabaseIds,
                                itemsEtag);
                report("items after only a field value changed: changed=" + again.changed());
            }
            case addCrossSubIssue -> measureCrossSubIssue();
            case issueBoard -> {
                report("issueBoard of 3 ids cost=" + ((IssueBoard) result).cost().cost());
                measureBoardCost();
            }
            case issueBoardByNumber -> {
                report("issueBoardByNumber of 6 cost=" + ((IssueBoard) result).cost().cost());
                measureBoardByNumberCost();
            }
            case statusChanges -> {
                int read = ((GitHubGraphQl.StatusChanges) result).changes().size();
                report("status moves read: " + read);
                awaitStatusMove(read);
            }
            case createIssues -> {
                var batch = (Batch<?>) result;
                int created =
                        ((GitHubGraphQl.CreatedIssue)
                                        Objects.requireNonNull(batch.outcomes().get(1).value()))
                                .number();
                var child =
                        awaitParent(
                                () ->
                                        setup.parentIssue(
                                                token,
                                                GitHubFixture.OWNER,
                                                GitHubFixture.REPO,
                                                created),
                                SetupRetry.CLOCK,
                                this::report);
                report(
                        "createIssue with parentIssueId: parent is the first issue="
                                + child.nodeId().equals(issueA));
            }
            default -> {}
        }
    }

    /**
     * Records the board steps, each its own recording: the REST item list's page tags across a
     * removal and an add, a poll's look, and a write that reads its items back.
     */
    private List<GitHubScenario.Capture> boardSteps() throws Exception {
        List<GitHubScenario.Capture> captures = new ArrayList<>();
        captures.add(pageTagsStep());
        captures.add(cursorGoneStep());
        captures.add(lookStep());
        captures.add(readBackStep());
        return captures;
    }

    /** One recording of every exchange since the last, with the step's context. */
    private GitHubScenario.Capture capture(String name, Object context, boolean graphQl)
            throws Exception {
        var exchanges = transport.take();
        if (exchanges.isEmpty())
            throw new IllegalStateException("The step exchanged no response: " + name);
        var recording = exchanges.getLast().deepCopy();
        recording.set("request_uri", exchanges.getFirst().path("request_uri"));
        recording.set("exchanges", json.valueToTree(exchanges));
        recording.set("context", json.valueToTree(context));
        if (graphQl) {
            if (exchanges.size() != 1)
                throw new IllegalStateException(
                        name + " exchanged " + exchanges.size() + " answers, not one");
            recording.set(
                    "request_body",
                    json.readTree(GitHubRecordingTest.requestBody(transport.lastRequest())));
        } else recording.set("request_body", json.createObjectNode());
        return new GitHubScenario.Capture(name, recording);
    }

    /**
     * Reads the REST item list in pages of {@value GitHubBoardSteps#PAGE_SIZE} and keeps each
     * page's tag, takes the first page's first item off the board and reads every page again with
     * its tag, then puts that issue back and reads every page again with the tags of the second
     * read. Fails unless GitHub answers as measured: a removal changes the page that held the item
     * alone, an add the last page alone.
     */
    private GitHubScenario.Capture pageTagsStep() throws Exception {
        List<String> more = new ArrayList<>();
        more.add(thirdIssue);
        more.addAll(batchIssues);
        checkedStep(
                "put three more issues on the board",
                () -> setupGraphql.addProjectItems(token, projectId, more));
        awaitRestItems(itemIds.size() + more.size());
        List<@Nullable String> cursors = new ArrayList<>();
        List<Conditional<CursorPage<ProjectItemSummary>>> first = new ArrayList<>();
        String after = null;
        do {
            cursors.add(after);
            var page =
                    GitHubBoardSteps.page(
                            client,
                            token,
                            GitHubFixture.OWNER,
                            projectNumber,
                            GitHubBoardSteps.PAGE_SIZE,
                            fieldDatabaseIds,
                            after,
                            null);
            first.add(page);
            after = Objects.requireNonNull(page.value(), "a first read's page").after();
        } while (after != null && first.size() < 10);
        if (first.size() < 3)
            throw new IllegalStateException("The board read as " + first.size() + " pages, not 3");
        var firstItems = Objects.requireNonNull(first.getFirst().value()).items();
        // Not the page's last item, whose place the next page's cursor names.
        if (firstItems.size() < 2)
            throw new IllegalStateException("The first page holds fewer than two items");
        var removed = firstItems.getFirst();
        String content = Objects.requireNonNull(removed.issue(), "the removed item's issue").id();
        var tagsRead = GitHubBoardSteps.tags(first);
        var pending =
                new GitHubBoardSteps.PagesContext(
                        GitHubFixture.OWNER,
                        projectNumber,
                        projectId,
                        GitHubBoardSteps.PAGE_SIZE,
                        fieldDatabaseIds,
                        cursors,
                        1,
                        removed.id(),
                        content,
                        "pending",
                        tagsRead,
                        List.of(),
                        List.of(),
                        List.of());
        GitHubBoardSteps.saved(
                graphql.deleteProjectItems(token, projectId, List.of(removed.id())), "The removal");
        awaitPageChanged(cursors.getFirst(), tagsRead.getFirst());
        awaitPagesSettled(cursors);
        var second = GitHubBoardSteps.pages(client, token, pending, tagsRead);
        var tagsAfterRemoval = GitHubBoardSteps.tags(second);
        String added =
                GitHubBoardSteps.saved(
                        graphql.addProjectItems(token, projectId, List.of(content)), "The add");
        awaitPageChanged(cursors.getLast(), tagsAfterRemoval.getLast());
        awaitPagesSettled(cursors);
        var third = GitHubBoardSteps.pages(client, token, pending, tagsAfterRemoval);
        // The later operations address the issue's item by its new id.
        List<String> ids = new ArrayList<>(itemIds);
        ids.replaceAll(id -> id.equals(removed.id()) ? added : id);
        itemIds = List.copyOf(ids);
        var context =
                new GitHubBoardSteps.PagesContext(
                        GitHubFixture.OWNER,
                        projectNumber,
                        projectId,
                        GitHubBoardSteps.PAGE_SIZE,
                        fieldDatabaseIds,
                        cursors,
                        1,
                        removed.id(),
                        content,
                        added,
                        tagsRead,
                        GitHubBoardSteps.statuses(second),
                        tagsAfterRemoval,
                        GitHubBoardSteps.statuses(third));
        report(
                "page tags of "
                        + cursors.size()
                        + " pages: after a removal from page 1 "
                        + context.statusesAfterRemoval()
                        + ", after the add "
                        + context.statusesAfterAdd());
        var capture = capture("projectItemsPageTags", context, false);
        if (!context.statusesAfterRemoval().equals(GitHubBoardSteps.AFTER_REMOVAL)
                || !context.statusesAfterAdd().equals(GitHubBoardSteps.AFTER_ADD))
            throw new IllegalStateException(
                    "GitHub's page tags differ from the measured "
                            + GitHubBoardSteps.AFTER_REMOVAL
                            + " and "
                            + GitHubBoardSteps.AFTER_ADD);
        return capture;
    }

    /**
     * Reads the first page and the second at the cursor that names the first page's last item,
     * takes that item off the board, and reads the second page at the same cursor with its tag and
     * without. Fails unless GitHub answers as measured: the cursor keeps working as if the item
     * were there, 304 with the tag, the same items and tag without it. Puts the issue back after.
     */
    private GitHubScenario.Capture cursorGoneStep() throws Exception {
        var first = itemPage(null, null);
        var firstPage = Objects.requireNonNull(first.value(), "the first page");
        String cursor = Objects.requireNonNull(firstPage.after(), "the second page's cursor");
        var removed = firstPage.items().getLast();
        String content = Objects.requireNonNull(removed.issue(), "the removed item's issue").id();
        var second = itemPage(cursor, null);
        var secondPage = Objects.requireNonNull(second.value(), "the second page");
        String pageTag = Objects.requireNonNull(second.etag(), "the second page's tag");
        GitHubBoardSteps.saved(
                graphql.deleteProjectItems(token, projectId, List.of(removed.id())), "The removal");
        awaitPageChanged(null, Objects.requireNonNull(first.etag(), "the first page's tag"));
        List<@Nullable String> both = new ArrayList<>();
        both.add(null);
        both.add(cursor);
        awaitPagesSettled(both);
        var withTag = itemPage(cursor, pageTag);
        var without = itemPage(cursor, null);
        var withoutPage = Objects.requireNonNull(without.value(), "the page read without a tag");
        var context =
                new GitHubBoardSteps.CursorGoneContext(
                        GitHubFixture.OWNER,
                        projectNumber,
                        projectId,
                        GitHubBoardSteps.PAGE_SIZE,
                        fieldDatabaseIds,
                        cursor,
                        removed.id(),
                        content,
                        GitHubBoardSteps.ids(secondPage),
                        pageTag,
                        withTag.changed() ? 200 : 304,
                        without.changed() ? 200 : 304,
                        GitHubBoardSteps.ids(withoutPage),
                        Objects.requireNonNull(without.etag(), "the tag read without one"),
                        withoutPage.after() != null);
        report(
                "cursor of a removed item: with its tag "
                        + context.statusWithTag()
                        + ", without "
                        + context.statusWithout()
                        + ", same items="
                        + context.itemsWithout().equals(context.pageItems())
                        + ", same tag="
                        + context.tagWithout().equals(pageTag)
                        + ", next="
                        + context.nextWithout());
        var capture = capture("projectItemsCursorGone", context, false);
        String added =
                GitHubBoardSteps.saved(
                        checkedStep(
                                "put the issue back",
                                () ->
                                        setupGraphql.addProjectItems(
                                                token, projectId, List.of(content))),
                        "The add");
        List<String> ids = new ArrayList<>(itemIds);
        ids.replaceAll(id -> id.equals(removed.id()) ? added : id);
        itemIds = List.copyOf(ids);
        if (context.statusWithTag() != 304
                || context.statusWithout() != 200
                || !context.itemsWithout().equals(context.pageItems())
                || !context.tagWithout().equals(pageTag)
                || !context.nextWithout())
            throw new IllegalStateException(
                    "GitHub's cursor of a removed item answers otherwise than measured");
        return capture;
    }

    /** One recorded page of the item list in pages of the board steps' size. */
    private Conditional<CursorPage<ProjectItemSummary>> itemPage(
            @Nullable String cursor, @Nullable String tag) {
        return GitHubBoardSteps.page(
                client,
                token,
                GitHubFixture.OWNER,
                projectNumber,
                GitHubBoardSteps.PAGE_SIZE,
                fieldDatabaseIds,
                cursor,
                tag);
    }

    /**
     * Waits until GitHub's REST item list holds the count given, which it may do a little later.
     */
    private void awaitRestItems(int count) throws Exception {
        for (int attempt = 0; attempt < 30; attempt++) {
            int listed =
                    setupStep(
                                    "read the item list",
                                    () ->
                                            setup.projectItemsIfChanged(
                                                    token,
                                                    GitHubFixture.OWNER,
                                                    projectNumber,
                                                    null,
                                                    50,
                                                    List.of(),
                                                    null))
                            .value()
                            .items()
                            .size();
            if (listed >= count) {
                report("item list held " + count + " items after about " + 2 * attempt + " s");
                return;
            }
            Thread.sleep(2000);
        }
        throw new IllegalStateException("GitHub's item list did not hold " + count + " items");
    }

    /**
     * Waits until a page read with its tag answers changed, so the recorded reads see the write;
     * then waits once more as long, so every other page has caught up too.
     */
    /**
     * Waits until every page answers the same tags twice, 3 s apart: GitHub shows a change on one
     * page before another, so tags taken right after the first change shows may still move.
     */
    private void awaitPagesSettled(List<@Nullable String> cursors) throws Exception {
        List<String> before = pageTags(cursors);
        for (int attempt = 0; attempt < 10; attempt++) {
            Thread.sleep(3000);
            List<String> now = pageTags(cursors);
            if (now.equals(before)) {
                report("pages settled after about " + 3 * (attempt + 1) + " s");
                return;
            }
            before = now;
        }
        throw new IllegalStateException("The pages' tags did not settle in 30 s");
    }

    private List<String> pageTags(List<@Nullable String> cursors) throws Exception {
        List<String> tags = new ArrayList<>();
        for (String cursor : cursors)
            tags.add(
                    Objects.requireNonNull(
                            setupStep(
                                            "read a page for its tag",
                                            () ->
                                                    GitHubBoardSteps.page(
                                                            setup,
                                                            token,
                                                            GitHubFixture.OWNER,
                                                            projectNumber,
                                                            GitHubBoardSteps.PAGE_SIZE,
                                                            fieldDatabaseIds,
                                                            cursor,
                                                            null))
                                    .etag(),
                            "a page's tag"));
        return tags;
    }

    private void awaitPageChanged(@Nullable String cursor, String tag) throws Exception {
        for (int attempt = 0; attempt < 15; attempt++) {
            var read =
                    setupStep(
                            "read a page with its tag",
                            () ->
                                    GitHubBoardSteps.page(
                                            setup,
                                            token,
                                            GitHubFixture.OWNER,
                                            projectNumber,
                                            GitHubBoardSteps.PAGE_SIZE,
                                            fieldDatabaseIds,
                                            cursor,
                                            tag));
            if (read.changed()) {
                report("page changed after about " + 2 * attempt + " s");
                Thread.sleep(SETTLE_PAUSE_MILLIS);
                return;
            }
            Thread.sleep(2000);
        }
        throw new IllegalStateException("The page did not change in 30 s");
    }

    /**
     * Records one look at the project, both repositories of the recording and one it does not hold,
     * the first issue and an id of no issue. The first issue is closed before the look, so it is
     * the issue that changed last, and reopened after: the look's newest for its repository must be
     * that closed issue's change, as GitHub answers the newest issue of any state.
     */
    private GitHubScenario.Capture lookStep() throws Exception {
        // Through the setup client, so the close is no exchange of the look's recording.
        checkedStep(
                "close the first issue before the look",
                () ->
                        setupGraphql.closeIssues(
                                token,
                                List.of(
                                        new GitHubGraphQl.IssueClose(
                                                issueA, GitHubGraphQl.StateReason.COMPLETED))));
        try {
            return lookAfterClose();
        } finally {
            checkedStep(
                    "reopen the first issue after the look",
                    () -> setupGraphql.reopenIssues(token, List.of(issueA)));
        }
    }

    private GitHubScenario.Capture lookAfterClose() throws Exception {
        var context =
                new GitHubBoardSteps.LookContext(
                        projectId,
                        List.of(
                                GitHubFixture.OWNER + "/" + GitHubFixture.REPO,
                                GitHubFixture.OWNER + "/" + OTHER_REPO),
                        GitHubFixture.OWNER + "/" + GitHubIssueOperations.ABSENT_REPO,
                        issueA,
                        UNKNOWN_ISSUE);
        long started = System.nanoTime();
        var look = GitHubBoardSteps.look(graphql, token, context);
        long millis = (System.nanoTime() - started) / 1_000_000;
        report(
                "look of 3 repositories and 2 issues cost="
                        + look.cost().cost()
                        + " in "
                        + millis
                        + " ms, read "
                        + look.repositories().size()
                        + " repositories and "
                        + look.issues().size()
                        + " issues");
        if (look.repositories().size() != 2 || look.issues().size() != 1)
            throw new IllegalStateException("The look read an unknown repository or issue");
        var closed = Objects.requireNonNull(look.issues().get(issueA));
        var mark =
                Objects.requireNonNull(
                        look.repositories().get(GitHubFixture.OWNER + "/" + GitHubFixture.REPO));
        report(
                "look's newest="
                        + mark.newestUpdated()
                        + ", closed issue's updatedAt="
                        + closed.updatedAt()
                        + ", fields="
                        + look.fields().size()
                        + " more="
                        + look.moreFields());
        if (closed.open() || !closed.updatedAt().equals(mark.newestUpdated()))
            throw new IllegalStateException(
                    "The look's newest is not the closed issue that changed last");
        return capture("look", context, true);
    }

    /**
     * Records one write that reads its items back: a number on the second item, the first issue
     * closed, a label on the second, the other repository's issue a sub-issue of the first. Puts
     * the board back after: the issue reopened, the sub-issue and the label taken off.
     */
    private GitHubScenario.Capture readBackStep() throws Exception {
        String labelId =
                data(
                                "query($o: String!, $r: String!) { repository(owner: $o, name: $r)"
                                        + " { labels(first: 1) { nodes { id } } } }",
                                Map.of("o", GitHubFixture.OWNER, "r", GitHubFixture.REPO))
                        .path("repository")
                        .path("labels")
                        .path("nodes")
                        .path(0)
                        .path("id")
                        .asText("");
        if (labelId.isEmpty())
            throw new IllegalStateException("The fixture repository has no label to set");
        var context =
                new GitHubBoardSteps.ReadBackContext(
                        projectId,
                        itemIds.get(1),
                        numberFieldId,
                        issueA,
                        issueB,
                        labelId,
                        issueA,
                        thirdIssue);
        long started = System.nanoTime();
        boolean recorded = false;
        var written = GitHubBoardSteps.readBack(graphql, token, context);
        long millis = (System.nanoTime() - started) / 1_000_000;
        try {
            var outcomes = written.batch().outcomes();
            report(
                    "changeIssuesReadBack of 4 parts took "
                            + millis
                            + " ms, outcomes "
                            + outcomes.stream()
                                    .map(
                                            o ->
                                                    o.error() != null
                                                            ? "refused"
                                                            : o.value() == null
                                                                    ? "saved without"
                                                                    : "item")
                                    .toList()
                            + ", project updatedAt read="
                            + (written.projectUpdatedAt() != null));
            if (outcomes.stream().anyMatch(o -> o.error() != null))
                throw new IllegalStateException("A part of the read-back write was refused");
            var captured = capture("changeIssuesReadBack", context, true);
            recorded = true;
            return captured;
        } finally {
            // Each undone on its own, so one that fails, as when its part was refused, neither
            // hides the write's own failure nor leaves the others done. The run made issue B, so
            // it carried no label before.
            List<Exception> failed = new ArrayList<>();
            undo(
                    failed,
                    () ->
                            checkedStep(
                                    "reopen the first issue",
                                    () -> setupGraphql.reopenIssues(token, List.of(issueA))));
            undo(
                    failed,
                    () ->
                            checkedStep(
                                    "take the sub-issue off",
                                    () ->
                                            setup.removeSubIssue(
                                                    token,
                                                    GitHubFixture.OWNER,
                                                    GitHubFixture.REPO,
                                                    number,
                                                    thirdIssueId)));
            undo(
                    failed,
                    () ->
                            checkedStep(
                                    "take the label off",
                                    () ->
                                            setupGraphql.changeItems(
                                                    token,
                                                    projectId,
                                                    List.of(
                                                            new GitHubGraphQl.ItemChange.Labels(
                                                                    issueB, List.of())))));
            // Loud only when the write stood, so a failed undo never hides why the write failed.
            if (recorded && !failed.isEmpty()) {
                var failure = new IllegalStateException("A read-back undo step failed");
                failed.forEach(failure::addSuppressed);
                throw failure;
            }
        }
    }

    private interface Undo {
        void run() throws Exception;
    }

    private void undo(List<Exception> failed, Undo step) {
        try {
            step.run();
        } catch (Exception failure) {
            failed.add(failure);
        }
    }

    private void readFields(ProjectFields fields) {
        List<Long> named = new java.util.ArrayList<>();
        for (ProjectField field : fields.fields()) {
            if (List.of("Kind", "Key", "Rank", "Status").contains(field.name()))
                named.add(field.databaseId());
            switch (field.name()) {
                case "Kind" -> fieldId = field.id();
                case "Key" -> textFieldId = field.id();
                case "Rank" -> numberFieldId = field.id();
                case "Status" -> {
                    statusFieldId = field.id();
                    statusOptionId = field.options().getFirst().id();
                    doneOptionId = field.options().getLast().id();
                }
                default -> {}
            }
        }
        for (String id : List.of(fieldId, textFieldId, numberFieldId, statusFieldId))
            if (id.equals("pending")) throw new IllegalStateException("The project lacks a field");
        fieldDatabaseIds = List.copyOf(named);
    }

    /**
     * Sets an option on an item, replaces the field's options keeping that option's name, and says
     * whether the item kept its value and the option its id.
     */
    private void measureOptionReplacement() throws Exception {
        var before = setupGraphql.projectFields(token, GitHubFixture.OWNER, projectNumber, null);
        var kind =
                before.fields().stream()
                        .filter(f -> f.id().equals(fieldId))
                        .findFirst()
                        .orElseThrow();
        var story = kind.options().getFirst();
        setupGraphql.setFieldValues(
                token, projectId, List.of(FieldValue.option(itemIds.get(1), fieldId, story.id())));
        var replaced = setupGraphql.setFieldOptions(token, fieldId, GitHubIssueOperations.OPTIONS);
        var board = setupGraphql.issueBoard(token, List.of(issueB), projectId);
        ItemValue kept = value(board, 0, fieldId);
        report(
                "setFieldOptions again: same name kept its id="
                        + replaced.options().getFirst().id().equals(story.id())
                        + "; item kept a value="
                        + (kept != null)
                        + (kept == null
                                ? ""
                                : ", its option id the new one="
                                        + replaced.options()
                                                .getFirst()
                                                .id()
                                                .equals(kept.optionId())));
    }

    /**
     * Gives the first issue the repository's issue type {@code Task}, or its first type when it has
     * no {@code Task}, so the board's reads are recorded with a typed issue beside untyped ones.
     */
    private void typeIssueA() {
        var types =
                data(
                                "query IssueTypes($i: ID!) { node(id: $i) { ... on Issue {"
                                        + " repository { issueTypes(first: 25)"
                                        + " { nodes { id name } } } } } }",
                                Map.of("i", issueA))
                        .path("node")
                        .path("repository")
                        .path("issueTypes")
                        .path("nodes");
        if (types.isEmpty())
            throw new IllegalStateException("the repository has no issue type to give");
        var type = types.get(0);
        for (var each : types) if (each.path("name").asText().equals("Task")) type = each;
        data(
                "mutation TypeIssue($i: ID!, $t: ID!) {"
                        + " updateIssueIssueType(input: {issueId: $i, issueTypeId: $t})"
                        + " { issue { id } } }",
                Map.of("i", issueA, "t", type.path("id").asText()));
        report("issue a typed " + type.path("name").asText());
    }

    /** Says which repositories GraphQL names among an issue's sub-issues, one being elsewhere. */
    private void measureCrossSubIssue() {
        var subIssues = setupGraphql.issueSubIssues(token, issueA, null);
        report(
                "GraphQL subIssues with one in another repository lists "
                        + subIssues.nodes().stream()
                                .map(GitHubGraphQl.IssueRef::repository)
                                .toList());
    }

    /** Says what reading up to 100 real issues of the fixture repository costs in points. */
    private void measureBoardCost() {
        var ids =
                setup
                        .issues(
                                token,
                                GitHubFixture.OWNER,
                                GitHubFixture.REPO,
                                "all",
                                null,
                                null,
                                1,
                                100)
                        .items()
                        .stream()
                        .filter(i -> i.pullRequest() == null)
                        .map(Issue::nodeId)
                        .toList();
        var board = setupGraphql.issueBoard(token, ids, projectId);
        report("issueBoard of " + ids.size() + " issues cost=" + board.cost().cost());
    }

    /**
     * Says what reading up to 100 real issues of both fixture repositories by number costs in
     * points and time, beside reading the same issues by id.
     */
    private void measureBoardByNumberCost() {
        List<Issue> issues = new ArrayList<>();
        for (String repository : List.of(GitHubFixture.REPO, OTHER_REPO))
            setup
                    .issues(token, GitHubFixture.OWNER, repository, "all", null, null, 1, 50)
                    .items()
                    .stream()
                    .filter(i -> i.pullRequest() == null)
                    .forEach(issues::add);
        var numbers =
                issues.stream()
                        .map(
                                i ->
                                        new GitHubGraphQl.IssueNumber(
                                                GitHubFixture.OWNER,
                                                i.repositoryUrl()
                                                        .getPath()
                                                        .substring(
                                                                i.repositoryUrl()
                                                                                .getPath()
                                                                                .lastIndexOf('/')
                                                                        + 1),
                                                i.number().intValue()))
                        .toList();
        long started = System.nanoTime();
        var byNumber = setupGraphql.issueBoardByNumber(token, numbers, projectId);
        long byNumberMillis = (System.nanoTime() - started) / 1_000_000;
        started = System.nanoTime();
        var byId =
                setupGraphql.issueBoard(
                        token, issues.stream().map(Issue::nodeId).toList(), projectId);
        long byIdMillis = (System.nanoTime() - started) / 1_000_000;
        report(
                "issueBoardByNumber of "
                        + numbers.size()
                        + " issues in 2 repositories cost="
                        + byNumber.cost().cost()
                        + " in "
                        + byNumberMillis
                        + " ms; issueBoard of the same cost="
                        + byId.cost().cost()
                        + " in "
                        + byIdMillis
                        + " ms; same issues read="
                        + byNumber.issues().stream()
                                .map(b -> b == null ? null : b.issue().id())
                                .toList()
                                .equals(
                                        byId.issues().stream()
                                                .map(b -> b == null ? null : b.issue().id())
                                                .toList()));
    }

    /**
     * Reads an issue's status moves again for two minutes and says whether and when the move set
     * over the API appears after the read that missed it.
     */
    private void awaitStatusMove(int readAtOnce) throws InterruptedException {
        for (int waited = 5; waited <= 120; waited += 5) {
            Thread.sleep(5000);
            int read = setupGraphql.statusChanges(token, issueA, null).changes().size();
            if (read > readAtOnce) {
                report("status move by setFieldValues listed after about " + waited + " s");
                return;
            }
        }
        report("status move by setFieldValues not listed in 120 s");
    }

    private IssuesCreateRequest newIssue(String suffix) throws Exception {
        return json.treeToValue(
                json.valueToTree(
                        Map.of("title", prefix + "-" + suffix, "body", "Fixture issue " + suffix)),
                IssuesCreateRequest.class);
    }

    private JsonNode body(GitHubIssueOperations operation) {
        return json.valueToTree(
                switch (operation) {
                    case createIssue ->
                            Map.of(
                                    "title",
                                    prefix + "-a",
                                    "body",
                                    "Fixture issue a",
                                    "issue_field_values",
                                    List.of(
                                            Map.of(
                                                    "field_id",
                                                    GitHubFixture.PRIORITY_FIELD,
                                                    "value",
                                                    "High")));
                    case updateIssue -> Map.of("body", "Fixture issue a, edited");
                    case refusedPermissions -> Map.of("name", prefix, "head_sha", "0".repeat(40));
                    case createLabel ->
                            Map.of(
                                    "name",
                                    label(),
                                    "color",
                                    "0e8a16",
                                    "description",
                                    "Fixture label");
                    case updateLabel ->
                            Map.of(
                                    "new_name",
                                    renamedLabel(),
                                    "color",
                                    "b60205",
                                    "description",
                                    "Fixture label, changed");
                    case addDeployKey ->
                            Map.of("title", prefix, "key", deployPublicKey, "read_only", true);
                    case fork, forkAgainSameName ->
                            Map.of(
                                    "organization",
                                    GitHubFixture.OWNER,
                                    "name",
                                    prefix + "-fork",
                                    "default_branch_only",
                                    true);
                    case forkAgain ->
                            Map.of(
                                    "organization",
                                    GitHubFixture.OWNER,
                                    "name",
                                    prefix + "-fork-2",
                                    "default_branch_only",
                                    true);
                    // What the client sends of itself, so the replay checks it.
                    case closePull -> Map.of("state", "closed");
                    case replyOutdated -> Map.of("body", "Fixture reply");
                    default -> Map.of();
                });
    }

    /**
     * Opens the run's pull request from a branch of its own holding one new file, as the token's
     * account; the close removes the branch again.
     */
    private void openPull() throws Exception {
        pullBranch = prefix;
        pull = branchPull(prefix);
    }

    /**
     * Opens a pull request from a new branch of that name holding one new file, as the token's
     * account, and returns its number.
     */
    private long branchPull(String branch) throws Exception {
        return branchPull(branch, "fixture\n");
    }

    private long branchPull(String branch, String text) throws Exception {
        String base =
                Objects.requireNonNull(
                        setup.repository(token, GitHubFixture.OWNER, GitHubFixture.REPO)
                                .defaultBranch());
        String sha =
                setup.ref(token, GitHubFixture.OWNER, GitHubFixture.REPO, "heads/" + base)
                        ._object()
                        .sha();
        // Named before the request, so a branch made under a lost answer is deleted too.
        if (!branch.equals(prefix)) orderBranches.add(branch);
        rest(
                "POST",
                GitHubFixture.ROOT + "/git/refs",
                Map.of("ref", "refs/heads/" + branch, "sha", sha));
        putFile(branch, text, null);
        return Objects.requireNonNull(
                setup.createPull(
                                token,
                                GitHubFixture.OWNER,
                                GitHubFixture.REPO,
                                json.treeToValue(
                                        json.valueToTree(
                                                Map.of(
                                                        "title", branch, "head", branch, "base",
                                                        base)),
                                        PullsCreateRequest.class))
                        .number());
    }

    /** Commits the branch's one file, over the file of that blob unless it is null. */
    private void putFile(String branch, String text, @Nullable String blob) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("message", "Fixture change of " + branch);
        body.put(
                "content",
                java.util.Base64.getEncoder()
                        .encodeToString(text.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        body.put("branch", branch);
        if (blob != null) body.put("sha", blob);
        rest("PUT", GitHubFixture.ROOT + "/contents/" + branch + ".txt", body);
    }

    /**
     * Opens a pull request, comments on two of its file's lines, changes those lines with a second
     * commit and waits until GitHub marks the thread outdated.
     */
    private void makeOutdatedThread() throws Exception {
        String branch = prefix + "-outdated";
        pull = branchPull(branch, "one\ntwo\nthree\nfour\nfive\n");
        orderPulls.add(pull);
        reviewedCommit =
                setup.ref(token, GitHubFixture.OWNER, GitHubFixture.REPO, "heads/" + branch)
                        ._object()
                        .sha();
        reviewComment =
                setup.createReviewComment(
                                token,
                                GitHubFixture.OWNER,
                                GitHubFixture.REPO,
                                pull,
                                json.treeToValue(
                                        json.valueToTree(
                                                Map.of(
                                                        "body",
                                                        "Fixture comment on two lines",
                                                        "commit_id",
                                                        reviewedCommit,
                                                        "path",
                                                        branch + ".txt",
                                                        "start_line",
                                                        GitHubIssueOperations.COMMENTED_FROM,
                                                        "start_side",
                                                        "RIGHT",
                                                        "line",
                                                        GitHubIssueOperations.COMMENTED_TO,
                                                        "side",
                                                        "RIGHT")),
                                        PullsCreateReviewCommentRequest.class))
                        .id();
        String blob =
                rest("GET", GitHubFixture.ROOT + "/contents/" + branch + ".txt?ref=" + branch, null)
                        .path("sha")
                        .asText();
        putFile(branch, "one\nsecond\nthird\nfour\nfive\n", blob);
        long pushed = System.nanoTime();
        for (int attempt = 0; attempt < 30; attempt++) {
            var threads =
                    setupStep(
                                    "read the pull request's threads",
                                    () ->
                                            setupGraphql.reviewThreads(
                                                    token,
                                                    GitHubFixture.OWNER,
                                                    GitHubFixture.REPO,
                                                    (int) pull,
                                                    null))
                            .data()
                            .repository()
                            .pullRequest()
                            .reviewThreads()
                            .nodes();
            if (threads.size() == 1 && threads.getFirst().isOutdated()) {
                reviewThread = threads.getFirst().id();
                report(
                        "thread outdated about "
                                + (System.nanoTime() - pushed) / 1_000_000
                                + " ms after the push");
                return;
            }
            Thread.sleep(2000);
        }
        throw new IllegalStateException(
                "GitHub did not mark the thread outdated in a minute after the push");
    }

    /** Says which lines and commits GitHub names for a comment of the outdated thread. */
    private void reportLines(PullRequestReviewComment comment) {
        report(
                (comment.inReplyToId() == null ? "outdated comment" : "reply to it")
                        + ": lines "
                        + comment.startLine()
                        + " to "
                        + comment.line()
                        + ", original lines "
                        + comment.originalStartLine()
                        + " to "
                        + comment.originalLine()
                        + ", commit is the first="
                        + reviewedCommit.equals(comment.commitId())
                        + ", original commit is the first="
                        + reviewedCommit.equals(comment.originalCommitId()));
    }

    /**
     * Takes everything but the two kept items off the kept board, puts the run's first issue on it
     * and waits until GitHub's filter for the run's day answers that item, twice the same.
     */
    private void putOnKeptBoard() throws Exception {
        JsonNode board = null;
        for (JsonNode node :
                data(
                                "query($o: String!, $q: String!) { organization(login: $o) { projectsV2(first: 20, query: $q) { nodes { id number title closed } } } }",
                                Map.of("o", GitHubFixture.OWNER, "q", GitHubIssueLiveCheck.PROJECT))
                        .path("organization")
                        .path("projectsV2")
                        .path("nodes"))
            if (node.path("title").asText().equals(GitHubIssueLiveCheck.PROJECT)
                    && !node.path("closed").asBoolean()) board = node;
        if (board == null)
            throw new IllegalStateException("No kept board; run kept-github-issues first");
        keptBoardNumber = board.path("number").asInt();
        keptBoard = board.path("id").asText();
        clearKeptBoard();
        var kept = keptBoardRead(null);
        report("kept items' times before: " + times(kept));
        String added =
                GitHubBoardSteps.saved(
                        checkedStep(
                                "put the first issue on the kept board",
                                () ->
                                        setupGraphql.addProjectItems(
                                                token,
                                                Objects.requireNonNull(keptBoard),
                                                List.of(issueA))),
                        "The add to the kept board");
        List<String> ids = new ArrayList<>();
        ids.add(added);
        kept.forEach(item -> ids.add(item.id()));
        keptBoardItems = List.copyOf(ids);
        List<String> before = List.of();
        for (int attempt = 0; attempt < 30; attempt++) {
            var now = times(keptBoardRead(GitHubIssueOperations.updatedSince(since)));
            if (now.equals(before) && now.stream().anyMatch(item -> item.startsWith(added))) {
                report(
                        "kept board's filter settled after about "
                                + 2 * attempt
                                + " s on "
                                + now.size()
                                + " items; the whole board: "
                                + times(keptBoardRead(null)));
                return;
            }
            before = now;
            Thread.sleep(2000);
        }
        throw new IllegalStateException(
                "GitHub's filter did not answer the item added to the kept board in a minute");
    }

    private List<GitHubGraphQl.ProjectItem> keptBoardRead(@Nullable String filter)
            throws Exception {
        return setupStep(
                        "read the kept board",
                        () ->
                                setupGraphql.projectItems(
                                        token,
                                        GitHubFixture.OWNER,
                                        keptBoardNumber,
                                        null,
                                        100,
                                        filter))
                .items();
    }

    private static List<String> times(List<GitHubGraphQl.ProjectItem> items) {
        return items.stream().map(item -> item.id() + " " + item.updatedAt()).toList();
    }

    /**
     * Takes every item but the two kept ones off the kept board, and fails unless the board then
     * holds exactly those two, read twice, since GitHub's automation may add an item later.
     */
    private void clearKeptBoard() throws Exception {
        String board = keptBoard;
        if (board == null) return;
        int clean = 0;
        List<GitHubGraphQl.ProjectItem> items = List.of();
        for (int attempt = 0; attempt < 30; attempt++) {
            items = keptBoardRead(null);
            var others = items.stream().filter(item -> !isKept(item)).toList();
            // Nothing is taken off a board whose kept items are not both recognized.
            if (items.size() - others.size() != 2)
                throw new IllegalStateException(
                        "The kept board does not hold its two kept items; run kept-github-issues");
            if (others.isEmpty() && items.size() == 2) {
                if (++clean == 2) {
                    report("kept board holds its two items: " + times(items));
                    return;
                }
            } else clean = 0;
            if (!others.isEmpty())
                setupGraphql.deleteProjectItems(
                        token,
                        board,
                        others.stream()
                                .limit(GitHubGraphQl.MAX_BATCH)
                                .map(GitHubGraphQl.ProjectItem::id)
                                .toList());
            Thread.sleep(2000);
        }
        throw new IllegalStateException(
                "The kept board does not hold exactly its two items but " + items.size());
    }

    private static boolean isKept(GitHubGraphQl.ProjectItem item) {
        var issue = item.issue();
        return issue != null
                && List.of(GitHubIssueLiveCheck.ISSUE, GitHubIssueLiveCheck.SUB_ISSUE)
                        .contains(issue.title());
    }

    private void removePullBranch() throws Exception {
        if (pullBranch != null) {
            rest("DELETE", GitHubFixture.ROOT + "/git/refs/heads/" + pullBranch, null);
            pullBranch = null;
        }
    }

    /**
     * Deletes every fork an answer named, each once, trying again while GitHub may still be copying
     * into it; what could not be deleted stays named for the run's failure list.
     */
    private void removeForks() throws Exception {
        Exception last = null;
        for (var name : List.copyOf(forks)) {
            for (int attempt = 1; ; attempt++) {
                try {
                    rest("DELETE", "repos/" + GitHubFixture.OWNER + "/" + name, null);
                    forks.remove(name);
                    break;
                } catch (IllegalStateException refused) {
                    // A name never made, or one already gone, is no fork left behind.
                    if (String.valueOf(refused.getMessage()).endsWith(" 404")) {
                        forks.remove(name);
                        break;
                    }
                    if (attempt == 5) {
                        last = refused;
                        break;
                    }
                    Thread.sleep(2_000);
                }
            }
        }
        if (last != null) throw last;
    }

    /**
     * Closes the order and outdated cases' pull requests and deletes their branches, each tried on
     * its own, so one failure leaves nothing else behind; deleting a branch also closes its pull
     * request.
     */
    private void removeOrderPulls() throws Exception {
        Exception last = null;
        for (var number : List.copyOf(orderPulls)) {
            try {
                rest("PATCH", GitHubFixture.ROOT + "/pulls/" + number, Map.of("state", "closed"));
                orderPulls.remove(number);
            } catch (Exception failed) {
                last = failed;
            }
        }
        for (var branch : List.copyOf(orderBranches)) {
            try {
                rest("DELETE", GitHubFixture.ROOT + "/git/refs/heads/" + branch, null);
                orderBranches.remove(branch);
            } catch (Exception failed) {
                // GitHub answers 422 for a branch that is not there, so none is left behind.
                if (String.valueOf(failed.getMessage()).endsWith(" 422"))
                    orderBranches.remove(branch);
                else last = failed;
            }
        }
        if (last != null) throw last;
    }

    /**
     * Lists the organization's repositories whose name holds the run's, newest first, so a fork no
     * answer named is found too.
     */
    private List<String> leftRepositories() throws Exception {
        List<String> left = new ArrayList<>();
        rest(
                        "GET",
                        "orgs/"
                                + GitHubFixture.OWNER
                                + "/repos?sort=created&direction=desc&per_page=100",
                        null)
                .forEach(
                        repository -> {
                            String name = repository.path("name").asText();
                            if (name.contains(prefix)) left.add(name);
                        });
        return left;
    }

    /** One REST call of the setup, outside what is recorded. */
    private JsonNode rest(String method, String path, @Nullable Object body) throws Exception {
        var request =
                java.net.http.HttpRequest.newBuilder(GitHubFixture.BASE.resolve(path))
                        .header("Authorization", "Bearer " + token)
                        .header("Accept", "application/vnd.github+json")
                        .method(
                                method,
                                body == null
                                        ? java.net.http.HttpRequest.BodyPublishers.noBody()
                                        : java.net.http.HttpRequest.BodyPublishers.ofString(
                                                json.writeValueAsString(body)))
                        .build();
        var response = http.send(request, java.net.http.HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() >= 300)
            throw new IllegalStateException(
                    method + " " + path + " was refused with " + response.statusCode());
        return response.body().isBlank() ? json.nullNode() : json.readTree(response.body());
    }

    /** Deletes this run's label and any an earlier run left behind. */
    private void removeLabels() {
        var labels = setup.labels(token, GitHubFixture.OWNER, GitHubFixture.REPO, 1, 100);
        for (var label : labels.items()) {
            if (label.name().startsWith("forge-client-issues-")
                    && (label.name().endsWith("/topic a.b")
                            || label.name().endsWith("/renamed a.b")))
                setup.deleteLabel(token, GitHubFixture.OWNER, GitHubFixture.REPO, label.name());
        }
    }

    private void made(Issue issue) {
        madeIssues.add(issue.nodeId());
        closableIssues.add(repositoryOf(issue) + "#" + issue.number());
    }

    private static String repositoryOf(Issue issue) {
        String path = issue.repositoryUrl().getPath();
        return path.substring(path.lastIndexOf('/') + 1);
    }

    private void makeProject() throws Exception {
        String org =
                setupStep(
                                "read the organization",
                                () ->
                                        data(
                                                "query($o: String!) { organization(login: $o) { id } }",
                                                Map.of("o", GitHubFixture.OWNER)))
                        .path("organization")
                        .path("id")
                        .asText();
        JsonNode project =
                setupStep(
                                "make the project",
                                () ->
                                        data(
                                                "mutation($i: CreateProjectV2Input!) { createProjectV2(input: $i) { projectV2 { id number } } }",
                                                Map.of(
                                                        "i",
                                                        Map.of("ownerId", org, "title", prefix))))
                        .path("createProjectV2")
                        .path("projectV2");
        projectId = project.path("id").asText();
        madeProject = projectId;
        projectNumber = project.path("number").asInt();
        String field =
                "mutation($i: CreateProjectV2FieldInput!) { createProjectV2Field(input: $i) { projectV2Field { ... on ProjectV2FieldCommon { id } } } }";
        makeField(
                field,
                "Kind",
                Map.of(
                        "projectId",
                        projectId,
                        "dataType",
                        "SINGLE_SELECT",
                        "name",
                        "Kind",
                        "singleSelectOptions",
                        List.of(Map.of("name", "Story", "color", "GRAY", "description", ""))));
        makeField(field, "Key", Map.of("projectId", projectId, "dataType", "TEXT", "name", "Key"));
        makeField(
                field,
                "Rank",
                Map.of("projectId", projectId, "dataType", "NUMBER", "name", "Rank"));
    }

    /**
     * Makes a project field unless the project has one of its name, so a try after an answer that
     * got lost does not make it twice.
     */
    private void makeField(String mutation, String name, Map<String, Object> input)
            throws Exception {
        SetupRetry.runChecked(
                "make the field " + name,
                () ->
                        SetupRetry.createUnlessPresent(
                                name, this::fieldNames, () -> data(mutation, Map.of("i", input))),
                SetupRetry.CLOCK,
                this::report);
    }

    /** The names of the project's fields. */
    private java.util.Set<String> fieldNames() {
        return fieldNames(
                data(
                        "query($p: ID!) { node(id: $p) { ... on ProjectV2 { fields(first: 50) { nodes { ... on ProjectV2FieldCommon { name } } } } } }",
                        Map.of("p", projectId)));
    }

    /** The field names a project's field read answered. */
    static java.util.Set<String> fieldNames(JsonNode data) {
        var names = new java.util.HashSet<String>();
        data.path("node")
                .path("fields")
                .path("nodes")
                .forEach(field -> names.add(field.path("name").asText()));
        return names;
    }

    /** A setup step tried again while GitHub answers it unavailable or rate-limited. */
    private <T> T setupStep(String what, java.util.concurrent.Callable<T> step) throws Exception {
        return SetupRetry.run(what, step, SetupRetry.CLOCK, this::report);
    }

    /** A setup step whose write may be repeated, since doing it twice changes nothing. */
    private <T> T checkedStep(String what, java.util.concurrent.Callable<T> step) throws Exception {
        return SetupRetry.runChecked(what, step, SetupRetry.CLOCK, this::report);
    }

    /**
     * Reads a new issue's parent, waiting while GitHub answers 404: it does not know the issue yet,
     * or not yet its parent, which read the same.
     */
    static <T> T awaitParent(
            java.util.concurrent.Callable<T> read,
            SetupRetry.Sleeper sleeper,
            java.util.function.Consumer<String> report)
            throws Exception {
        for (int attempt = 0; attempt < 15; attempt++) {
            try {
                T parent = read.call();
                report.accept("parent of a new issue read after about " + 2 * attempt + " s");
                return parent;
            } catch (GitHubException unknown) {
                if (unknown.kind() != FailureKind.NOT_FOUND) throw unknown;
            }
            sleeper.sleep(java.time.Duration.ofSeconds(2));
        }
        throw new IllegalStateException("GitHub did not name the new issue's parent in 30 s");
    }

    /**
     * Waits until GitHub resolves every issue the batch will add, so the recorded batch does not
     * meet an issue GitHub has made but cannot yet find.
     */
    private void awaitIssuesResolved() throws Exception {
        for (int attempt = 0; attempt < 15; attempt++) {
            try {
                JsonNode nodes =
                        setupStep(
                                        "resolve the batch's issues",
                                        () ->
                                                data(
                                                        "query($ids: [ID!]!) { nodes(ids: $ids) { id } }",
                                                        Map.of("ids", List.of(issueA, issueB))))
                                .path("nodes");
                boolean all = nodes.size() == 2;
                for (JsonNode node : nodes) all &= node.path("id").isTextual();
                if (all) {
                    report("issues resolved for the batch after about " + 2 * attempt + " s");
                    return;
                }
            } catch (GitHubException unresolved) {
                if (unresolved.kind() != FailureKind.NOT_FOUND) throw unresolved;
            }
            Thread.sleep(2000);
        }
        throw new IllegalStateException("GitHub did not resolve the batch's issues in 30 s");
    }

    private JsonNode data(String query, Map<String, Object> variables) {
        var answer = setup.graphQlAnswer(token, Map.of("query", query, "variables", variables));
        answer.failOnErrors();
        return answer.envelope().path("data");
    }

    /** Deletes the project and every issue made; one GitHub keeps is closed and said. */
    void cleanUp() {
        synchronized (this) {
            if (cleaned) return;
            cleaned = true;
        }
        // An interrupted run must still send its cleanup; the flag is set again afterwards.
        boolean interrupted = Thread.interrupted();
        try {
            removeAll();
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    private void removeAll() {
        List<String> failures = new ArrayList<>();
        List<String> issues;
        List<String> closable;
        synchronized (madeIssues) {
            issues = List.copyOf(madeIssues);
            closable = List.copyOf(closableIssues);
        }
        if (madeProject != null) {
            try {
                data(
                        "mutation($i: DeleteProjectV2Input!) { deleteProjectV2(input: $i) { projectV2 { id } } }",
                        Map.of("i", Map.of("projectId", madeProject)));
            } catch (RuntimeException failed) {
                failures.add("project");
            }
        }
        try {
            removePullBranch();
        } catch (Exception failed) {
            failures.add("pull request branch " + pullBranch);
        }
        try {
            removeOrderPulls();
        } catch (Exception failed) {
            failures.add("pull requests " + orderPulls + " and branches " + orderBranches);
        }
        try {
            clearKeptBoard();
        } catch (Exception failed) {
            failures.add("items on the kept board: " + failed.getMessage());
        }
        try {
            removeForks();
        } catch (Exception failed) {
            for (var name : forks) failures.add("fork " + GitHubFixture.OWNER + "/" + name);
        }
        try {
            List<String> left = leftRepositories();
            report("organization repositories of the run left: " + left);
            for (var name : left) failures.add("repository " + GitHubFixture.OWNER + "/" + name);
        } catch (Exception failed) {
            failures.add("the organization's repository list");
        }
        // Always, so a label an earlier run left behind goes too.
        try {
            removeLabels();
        } catch (RuntimeException failed) {
            failures.add("label");
        }
        int deleted = 0;
        List<String> kept = new ArrayList<>();
        for (int index = 0; index < issues.size(); index++) {
            try {
                data(
                        "mutation($i: DeleteIssueInput!) { deleteIssue(input: $i) { clientMutationId } }",
                        Map.of("i", Map.of("issueId", issues.get(index))));
                deleted++;
            } catch (RuntimeException refused) {
                // Deleting an issue takes a repository's administrator; a member closes it.
                kept.add(closable.get(index));
            }
        }
        int closed = close(kept);
        report(
                "cleanup: deleted "
                        + deleted
                        + ", closed "
                        + closed
                        + " of "
                        + issues.size()
                        + " issues, project "
                        + (failures.contains("project") ? "kept" : "deleted"));
        if (closed < kept.size()) failures.add((kept.size() - closed) + " issues left open");
        if (!failures.isEmpty())
            throw new IllegalStateException("Could not remove what the run made: " + failures);
    }

    private int close(List<String> issues) {
        int closed = 0;
        for (String closable : issues) {
            try {
                int hash = closable.lastIndexOf('#');
                long issueNumber = Long.parseLong(closable.substring(hash + 1));
                setup.updateIssue(
                        token,
                        GitHubFixture.OWNER,
                        closable.substring(0, hash),
                        issueNumber,
                        json.treeToValue(
                                json.valueToTree(
                                        Map.of("state", "closed", "state_reason", "not_planned")),
                                IssuesUpdateRequest.class));
                closed++;
            } catch (Exception failed) {
                // Counted as left open.
            }
        }
        return closed;
    }

    private void cleanUpQuietly() {
        try {
            cleanUp();
        } catch (RuntimeException failed) {
            report(failed.getMessage());
        }
    }

    @Override
    public void close() {
        try {
            cleanUp();
        } finally {
            try {
                Runtime.getRuntime().removeShutdownHook(shutdown);
            } catch (IllegalStateException shuttingDown) {
                // The hook runs or ran already.
            }
        }
    }

    private void report(String line) {
        report.accept("MEASURED " + line);
    }

    private static String remaining(Conditional<?> read) {
        return read.rateLimit() == null ? "none" : String.valueOf(read.rateLimit().remaining());
    }

    private static String describe(Object result) {
        return result instanceof GitHubException refused
                ? "refused " + refused.status()
                : "answered";
    }

    private static @Nullable ItemValue value(IssueBoard board, int index, String field) {
        var issue = Objects.requireNonNull(board.issues().get(index), "an issue on the board");
        return issue.values().stream()
                .filter(v -> v.fieldId().equals(field))
                .findFirst()
                .orElse(null);
    }

    private static boolean hasText(IssueBoard board, int index, String field, String text) {
        var found = value(board, index, field);
        return found != null && text.equals(found.text());
    }

    private static boolean hasNumber(IssueBoard board, int index, String field, double number) {
        var found = value(board, index, field);
        return found != null && found.number() != null && found.number() == number;
    }

    /** What a recording must hold to be worth replaying. */
    static void requireUsefulResult(
            GitHubIssueOperations operation, Object result, GitHubIssueOperations.Context context) {
        assertThat(result).as("%s must return a payload", operation).isNotNull();
        switch (operation) {
            case parentIssueNone ->
                    assertThat(((GitHubException) result).status())
                            .as("an issue without a parent answers 404")
                            .isEqualTo(404);
            case refusedPermissions ->
                    assertThat(((GitHubException) result).status())
                            .as("a call the token may not make is refused")
                            .isEqualTo(403);
            case issuesNotModified, projectItemsNotModified ->
                    assertThat(((Conditional<?>) result).changed())
                            .as("%s answers not changed", operation)
                            .isFalse();
            case issuesIfChanged, projectItemsIfChanged ->
                    assertThat(((Conditional<?>) result).etag())
                            .as("%s carries an entity tag", operation)
                            .isNotBlank();
            case createLabel -> {
                var label = (Label) result;
                assertThat(label.name())
                        .as("the label keeps its whole name")
                        .endsWith("/topic a.b");
                assertThat(label.color()).as("its color, without #").isEqualTo("0e8a16");
                assertThat(label.description()).as("its description").isEqualTo("Fixture label");
            }
            case labels ->
                    assertThat(((Page<?>) result).items())
                            .as("the repository's labels include the run's")
                            .anyMatch(l -> ((Label) l).name().endsWith("/topic a.b"));
            case updateLabel -> {
                var label = (Label) result;
                assertThat(label.name())
                        .as("the label takes its whole new name")
                        .endsWith("/renamed a.b");
                assertThat(label.color()).as("its new color").isEqualTo("b60205");
                assertThat(label.description())
                        .as("its new description")
                        .isEqualTo("Fixture label, changed");
            }
            case issueFields -> {
                @SuppressWarnings("unchecked")
                var fields = (List<IssueField>) result;
                var priority =
                        fields.stream()
                                .filter(f -> f.name().equals("Priority"))
                                .findFirst()
                                .orElseThrow(() -> new AssertionError("no field Priority"));
                assertThat(priority.dataType())
                        .as("Priority is a single select")
                        .isEqualTo(IssueField.DataTypeEnum.SINGLE_SELECT);
                assertThat(priority.options())
                        .as("Priority's options carry their ids and names")
                        .isNotEmpty()
                        .allMatch(o -> o.id() > 0 && !o.name().isBlank());
            }
            case profile ->
                    assertThat(result)
                            .as("the profile is read without a token, as a public account")
                            .isInstanceOfSatisfying(
                                    PublicUser.class,
                                    user -> assertThat(user.login()).isNotBlank());
            case scopes ->
                    assertThat((java.util.Optional<?>) result)
                            .as("a fine-grained token's scopes are untold")
                            .isEmpty();
            case commits ->
                    assertThat(((Page<?>) result).items())
                            .as("one commit proves the token reaches the code")
                            .hasSize(1);
            case addDeployKey ->
                    assertThat(((DeployKey) result).readOnly())
                            .as("the deploy key is read-only")
                            .isTrue();
            case deployKeys ->
                    assertThat(((Page<?>) result).items())
                            .as("the repository lists the run's deploy key")
                            .anyMatch(
                                    k ->
                                            ((DeployKey) k)
                                                    .title()
                                                    .startsWith("forge-client-issues-"));
            case fork -> {
                var forked = (FullRepository) result;
                assertThat(forked.fork()).as("the answer is a fork").isTrue();
                assertThat(forked.name()).as("under the run's own name").endsWith("-fork");
            }
            // What GitHub names in a second answer is the observation, so only its kind is held.
            case forkAgain, forkAgainSameName -> {
                if (result instanceof GitHubException refused)
                    assertThat(refused.kind())
                            .as("%s is refused, not failed", operation)
                            .isEqualTo(FailureKind.REFUSED);
                else
                    assertThat(((FullRepository) result).fork())
                            .as("%s answers a fork", operation)
                            .isTrue();
            }
            case forkContentsWhileCopying -> {
                if (result instanceof GitHubException refused)
                    assertThat(refused.status())
                            .as("a fork still being copied is refused as not found or conflict")
                            .isIn(404, 409);
                else
                    assertThat(result)
                            .as("a fork's contents are otherwise a list, empty or copied")
                            .isInstanceOf(Page.class);
            }
            case forks -> {
                var listed =
                        ((Page<?>) result)
                                .items().stream()
                                        .map(
                                                org.fuin.porelo.forge.github.model.MinimalRepository
                                                                .class
                                                        ::cast)
                                        .toList();
                assertThat(listed)
                        .as("the fork list's page holds the run's two forks, newest first")
                        .extracting(org.fuin.porelo.forge.github.model.MinimalRepository::name)
                        .satisfiesExactly(
                                newest -> assertThat(newest).endsWith("-fork-2"),
                                first -> assertThat(first).endsWith("-fork"));
                assertThat(listed)
                        .as("each is a fork with its owner")
                        .allMatch(r -> Boolean.TRUE.equals(r.fork()) && r.owner() != null);
            }
            case userRepositories -> {
                var page = (Page<?>) result;
                var listed =
                        page.items().stream()
                                .map(org.fuin.porelo.forge.github.model.Repository.class::cast)
                                .toList();
                assertThat(listed).as("a full page").hasSize(2);
                assertThat(page.more()).as("a next page follows").isTrue();
                assertThat(listed)
                        .as("each is private, the token may push, and has its addresses")
                        .allMatch(
                                r ->
                                        r._private()
                                                && r.permissions() != null
                                                && r.permissions().push()
                                                && r.cloneUrl().endsWith(r.fullName() + ".git")
                                                && r.sshUrl().endsWith(r.fullName() + ".git"));
                var empty = listed.getFirst();
                assertThat(empty.name()).as("the run's empty one is first").startsWith(EMPTY);
                assertThat(empty.defaultBranch())
                        .as("GitHub names a default branch for an empty repository")
                        .isEqualTo("main");
            }
            case pullsDefaultOrder -> {
                var listed =
                        ((Page<?>) result)
                                .items().stream()
                                        .map(
                                                org.fuin.porelo.forge.github.model.PullRequestSimple
                                                                .class
                                                        ::cast)
                                        .toList();
                assertThat(listed).as("the two pull requests opened in turn come first").hasSize(2);
                assertThat(listed.subList(0, 2))
                        .extracting(org.fuin.porelo.forge.github.model.PullRequestSimple::title)
                        .as("GitHub's own order is the newest created first")
                        .allMatch(
                                t -> t.startsWith("forge-client-issues-") && t.contains("-order-"))
                        .isSortedAccordingTo(java.util.Comparator.reverseOrder());
            }
            case closePull -> {
                var closed = (PullRequest) result;
                assertThat(closed.state())
                        .as("the pull request is closed")
                        .isEqualTo(PullRequest.StateEnum.CLOSED);
                assertThat(closed.merged()).as("and not merged").isFalse();
            }
            case issues, subIssues, blockedBy, blocking ->
                    assertThat(((Page<?>) result).items())
                            .as("%s lists an issue", operation)
                            .isNotEmpty();
            case readIssueComments -> {
                @SuppressWarnings("unchecked")
                var read = (Map<String, List<GitHubGraphQl.IssueComment>>) result;
                assertThat(read.values())
                        .as(
                                "each issue's comment from the batch in the order of the ids, the unknown"
                                        + " id left out")
                        .map(
                                comments ->
                                        comments.stream()
                                                .map(GitHubGraphQl.IssueComment::body)
                                                .toList())
                        .containsExactly(List.of("First of a batch"), List.of("Second of a batch"));
            }
            case addProjectItems,
                    setFieldValues,
                    createIssues,
                    closeIssues,
                    reopenIssues,
                    addComments ->
                    assertThat(((Batch<?>) result).complete())
                            .as("%s saved every part", operation)
                            .isTrue();
            case setFieldValuesPartly ->
                    assertThat(((Batch<?>) result).complete()).as("a part was refused").isFalse();
            case deleteProjectItems -> {
                var outcomes = ((Batch<?>) result).outcomes();
                assertThat(outcomes).as("one outcome per item sent").hasSize(2);
                assertThat(outcomes.get(0).value()).as("the known item is deleted").isNotNull();
                assertThat(outcomes.get(1).error()).as("the unknown item is refused").isNotNull();
            }
            case itemValues ->
                    assertThat(((GitHubGraphQl.ListPage<?>) result).nodes())
                            .as("the item's values are read by its id")
                            .isNotEmpty();
            case projectItems -> {
                var issues =
                        ((GitHubGraphQl.ProjectItems) result)
                                .items().stream()
                                        .map(GitHubGraphQl.ProjectItem::issue)
                                        .filter(Objects::nonNull)
                                        .toList();
                assertThat(issues).as("the board has issues").isNotEmpty();
                var named =
                        issues.stream()
                                .map(GitHubGraphQl.BoardIssue::parent)
                                .filter(Objects::nonNull)
                                .toList();
                assertThat(named).as("a sub-issue on the board names its parent").isNotEmpty();
                assertThat(
                                issues.stream()
                                        .map(
                                                issue ->
                                                        new GitHubGraphQl.IssueParent(
                                                                issue.id(),
                                                                issue.number(),
                                                                issue.repository()))
                                        .toList())
                        .as(
                                "each parent named is an issue on the board, by id, number and repository")
                        .containsAll(named);
            }
            case projectItemsByRepo -> {
                var page = (GitHubGraphQl.ProjectItems) result;
                assertThat(page.items()).as("the repository's items").isNotEmpty();
                assertThat(page.items())
                        .extracting(item -> item.issue().repository())
                        .as("all of one repository")
                        .containsOnly(page.items().getFirst().issue().repository());
                assertThat(page.totalCount())
                        .as("counted under the filter")
                        .isEqualTo(page.items().size());
            }
            case projectItemsUpdatedSince -> {
                var page = (GitHubGraphQl.ProjectItems) result;
                assertThat(page.items()).as("the items changed on the run's day").isNotEmpty();
                assertThat(page.totalCount())
                        .as("counted under the filter")
                        .isEqualTo(page.items().size());
            }
            case projectItemStamps -> {
                var page = (GitHubGraphQl.ItemStamps) result;
                assertThat(page.items()).as("the board's stamps").isNotEmpty();
                assertThat(page.totalCount()).as("all of them").isEqualTo(page.items().size());
                assertThat(page.items())
                        .as("each the stamp of an issue, with its time and relations")
                        .allSatisfy(
                                stamp -> {
                                    assertThat(stamp.issueId()).isNotNull();
                                    assertThat(stamp.issueUpdatedAt()).isNotNull();
                                    assertThat(stamp.subIssues()).isNotNull();
                                    assertThat(stamp.blockedBy()).isNotNull();
                                });
                assertThat(page.items())
                        .as("an issue names its sub-issue")
                        .anySatisfy(
                                stamp -> assertThat(stamp.subIssues().totalCount()).isPositive());
            }
            case projectItemStampsLean -> {
                var page = (GitHubGraphQl.ItemStamps) result;
                assertThat(page.items()).as("the board's stamps").isNotEmpty();
                assertThat(page.items())
                        .as("each with its issue's id and time and no relations")
                        .allSatisfy(
                                stamp -> {
                                    assertThat(stamp.issueId()).isNotNull();
                                    assertThat(stamp.issueUpdatedAt()).isNotNull();
                                    assertThat(stamp.subIssues()).isNull();
                                    assertThat(stamp.blockedBy()).isNull();
                                });
            }
            case projectItemValues -> {
                var page = (GitHubGraphQl.ProjectItemValues) result;
                assertThat(page.items()).as("the board's items").isNotEmpty();
                assertThat(page.totalCount()).as("all of them").isEqualTo(page.items().size());
                assertThat(page.items())
                        .as("each an issue's item, with its repository")
                        .allSatisfy(
                                item -> {
                                    assertThat(item.issueId()).isNotNull();
                                    assertThat(item.repository()).contains("/");
                                });
                assertThat(page.items())
                        .as("an item carries a value")
                        .anySatisfy(item -> assertThat(item.values()).isNotEmpty());
            }
            case keptItemsUpdatedSince -> {
                var page = (GitHubGraphQl.ProjectItems) result;
                requireFiltered(
                        page.items().stream().map(GitHubGraphQl.ProjectItem::id).toList(),
                        page.totalCount(),
                        context);
            }
            case keptItemStampsUpdatedSince -> {
                var page = (GitHubGraphQl.ItemStamps) result;
                requireFiltered(
                        page.items().stream().map(GitHubGraphQl.ItemStamp::id).toList(),
                        page.totalCount(),
                        context);
            }
            case outdatedThreads -> {
                var threads =
                        ((GitHubGraphQl.ThreadsResponse) result)
                                .data()
                                .repository()
                                .pullRequest()
                                .reviewThreads()
                                .nodes();
                assertThat(threads).as("the pull request's one thread").hasSize(1);
                var thread = threads.getFirst();
                assertThat(thread.id()).as("the run's thread").isEqualTo(context.reviewThread());
                assertThat(thread.isOutdated()).as("the push changed its lines").isTrue();
                assertThat(thread.isResolved()).as("and it is open").isFalse();
            }
            case outdatedComments -> {
                var comments = ((Page<?>) result).items();
                assertThat(comments).as("the thread's one comment").hasSize(1);
                requireOriginal((PullRequestReviewComment) comments.getFirst(), context);
            }
            case replyOutdated ->
                    assertThat(((PullRequestReviewComment) result).inReplyToId())
                            .as("the reply names the first comment as the one it answers")
                            .isEqualTo(context.reviewComment());
            case outdatedCommentsReplied -> {
                var comments = ((Page<?>) result).items();
                assertThat(comments).as("the comment and its reply").hasSize(2);
                requireOriginal((PullRequestReviewComment) comments.getFirst(), context);
                assertThat(((PullRequestReviewComment) comments.getLast()).inReplyToId())
                        .as("the reply names the first comment")
                        .isEqualTo(context.reviewComment());
            }
            case resolveOutdated -> {
                var thread =
                        ((GitHubGraphQl.ResolveResponse) result)
                                .data()
                                .resolveReviewThread()
                                .thread();
                assertThat(thread.id()).as("the run's thread").isEqualTo(context.reviewThread());
                assertThat(thread.isResolved()).as("is resolved").isTrue();
            }
            case outdatedThreadResolved -> {
                var thread =
                        Objects.requireNonNull(
                                ((GitHubGraphQl.ThreadResponse) result).data().node(),
                                "the thread");
                assertThat(thread.isResolved()).as("the thread is resolved").isTrue();
                assertThat(thread.isOutdated()).as("and still outdated").isTrue();
                assertThat(thread.resolvedBy()).as("with its resolver").isNotNull();
                assertThat(thread.comments().nodes()).as("and both comments").hasSize(2);
            }
            case openIssueIds -> {
                var page = (GitHubGraphQl.OpenIssueIds) result;
                assertThat(page.ids())
                        .as("a full page of open issue ids")
                        .hasSize(GitHubIssueOperations.OPEN_IDS_PAGE);
                assertThat(page.pageInfo().hasNextPage()).as("a next page follows").isTrue();
                assertThat(page.totalCount())
                        .as("more open issues than a page")
                        .isGreaterThan(GitHubIssueOperations.OPEN_IDS_PAGE);
            }
            case projectItemsUnknownFilter -> {
                var page = (GitHubGraphQl.ProjectItems) result;
                assertThat(page.items()).as("no item for a filter GitHub does not know").isEmpty();
                assertThat(page.totalCount()).as("and none counted").isZero();
            }
            case issueBoardByNumber -> {
                var board = ((IssueBoard) result).issues();
                assertThat(board).as("one place per reference").hasSize(6);
                assertThat(board.get(0)).as("the first issue is read by number").isNotNull();
                assertThat(board.get(0).itemId())
                        .as("the first issue was taken off the board")
                        .isNull();
                assertThat(board.get(1)).as("the other repository's issue is read").isNotNull();
                assertThat(board.get(2)).as("the second issue is read").isNotNull();
                assertThat(board.get(2).itemId())
                        .as("the second issue is on the board")
                        .isNotNull();
                assertThat(board.get(3)).as("an unknown number reads null").isNull();
                assertThat(board.get(4)).as("an unknown repository reads null").isNull();
                assertThat(board.get(5)).as("a pull request's number reads null").isNull();
                var first = board.get(0).issue();
                assertThat(board.get(2).issue().parent())
                        .as("the second issue, the first's sub-issue, names its parent")
                        .isEqualTo(
                                new GitHubGraphQl.IssueParent(
                                        first.id(), first.number(), first.repository()));
            }
            case issueBoard -> {
                var board = ((IssueBoard) result).issues();
                assertThat(board).as("one place per id").hasSize(3);
                assertThat(board.get(0)).as("the first issue is read").isNotNull();
                assertThat(board.get(0).issue().fieldOptions())
                        .as("the first issue's priority, set when it was made")
                        .contains(new GitHubGraphQl.IssueFieldOption("Priority", "High"));
                assertThat(board.get(2)).as("an unknown id reads null").isNull();
                assertThat(board.get(0).issue().author())
                        .as("the first issue's author, the recording's account")
                        .isNotNull();
                assertThat(board.get(0).archived()).as("its item is not archived").isFalse();
                var first = board.get(0).issue();
                assertThat(board.get(1).issue().parent())
                        .as("the second issue, the first's sub-issue, names its parent")
                        .isEqualTo(
                                new GitHubGraphQl.IssueParent(
                                        first.id(), first.number(), first.repository()));
                assertThat(first.parent()).as("the first issue has no parent").isNull();
            }
            default -> {}
        }
    }

    /** The filter answers the run's item and neither kept one, and counts what it answers. */
    private static void requireFiltered(
            List<String> ids, int totalCount, GitHubIssueOperations.Context context) {
        assertThat(context.itemIds()).as("the run's item and the two kept ones").hasSize(3);
        assertThat(ids)
                .as("the run's item, changed on its day, and neither kept one")
                .contains(context.itemIds().getFirst())
                .doesNotContainAnyElementsOf(context.itemIds().subList(1, 3));
        assertThat(totalCount).as("counted under the filter").isEqualTo(ids.size());
    }

    /** An outdated comment still names the commit and the lines it was made on. */
    private static void requireOriginal(
            PullRequestReviewComment comment, GitHubIssueOperations.Context context) {
        assertThat(comment.id()).as("the run's comment").isEqualTo(context.reviewComment());
        assertThat(comment.originalCommitId())
                .as("the commit commented on")
                .isEqualTo(context.reviewedCommit());
        assertThat(comment.originalStartLine())
                .as("the first line commented on")
                .isEqualTo(GitHubIssueOperations.COMMENTED_FROM);
        assertThat(comment.originalLine())
                .as("the last line commented on")
                .isEqualTo(GitHubIssueOperations.COMMENTED_TO);
    }

    static Map<String, String> identities(String login) {
        Map<String, String> identities = new LinkedHashMap<>();
        identities.put(GitHubFixture.OWNER, "fixture-org");
        identities.put(OTHER_REPO, "fixture-other-repo");
        identities.put(GitHubFixture.REPO, "fixture-repo");
        identities.put(login, "fixture-reviewer");
        return identities;
    }
}
