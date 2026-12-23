package org.fuin.porelo.forge.github.fake;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import org.fuin.porelo.forge.github.Conditional;
import org.fuin.porelo.forge.github.CursorPage;
import org.fuin.porelo.forge.github.GitHubClient;
import org.fuin.porelo.forge.github.GitHubGraphQl;
import org.fuin.porelo.forge.github.GitHubGraphQl.IssueNumber;
import org.fuin.porelo.forge.github.GitHubGraphQl.IssueOnBoard;
import org.fuin.porelo.forge.github.GitHubGraphQl.IssueRef;
import org.fuin.porelo.forge.github.GitHubGraphQl.ItemLimits;
import org.fuin.porelo.forge.github.GitHubGraphQl.ItemStamp;
import org.fuin.porelo.forge.github.GitHubGraphQl.ItemValue;
import org.fuin.porelo.forge.github.GitHubGraphQl.ItemValues;
import org.fuin.porelo.forge.github.GitHubGraphQl.ListPage;
import org.fuin.porelo.forge.github.GitHubGraphQl.ProjectItem;
import org.fuin.porelo.forge.github.GitHubGraphQl.ProjectItems;
import org.fuin.porelo.forge.github.Page;
import org.fuin.porelo.forge.github.ProjectItemSummary;
import org.fuin.porelo.forge.github.Strictness;
import org.fuin.porelo.forge.github.model.Issue;
import org.fuin.porelo.forge.github.model.Label;
import org.fuin.porelo.forge.http.Http;
import org.fuin.porelo.forge.http.HttpObserver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Every read of the board path, through the real client in its strict mode against the fake: each
 * answer must parse as GitHub's does and hold what the board holds.
 */
class ReadRoutesTest {
    private static final String TOKEN = "synthetic-access-token";
    private static final String ORG = "fake-org";
    private static final int PROJECT = 3;
    private static final Instant NOW = Instant.parse("2026-06-01T12:00:00Z");

    private FakeGitHub github;
    private Board board;
    private GitHubGraphQl graphQl;
    private GitHubClient rest;

    @BeforeEach
    void start() throws Exception {
        board =
                BoardGenerator.generate(
                        ORG, PROJECT, BoardShape.small(), 11, Clock.fixed(NOW, ZoneOffset.UTC));
        github = FakeGitHub.start(board, CostModel.measured());
        HttpClient http =
                HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        graphQl =
                new GitHubGraphQl(
                        github.base(), new Http(http, HttpObserver.NONE), Strictness.STRICT);
        rest =
                new GitHubClient(
                        github.base(), new Http(http, HttpObserver.NONE), Strictness.STRICT);
    }

    @AfterEach
    void stop() {
        github.close();
    }

    // Prevents a reader of the board from missing, repeating or reordering items across pages, or
    // from reading an issue other than the one on the board.
    @Test
    void everyPageOfItemsTogetherIsTheBoardInOrder() {
        List<ProjectItem> read = new ArrayList<>();
        String after = null;
        int pages = 0;
        do {
            ProjectItems page = graphQl.projectItems(TOKEN, ORG, PROJECT, after, 7);
            assertThat(page.totalCount()).as("the total counts the whole board").isEqualTo(50);
            read.addAll(page.items());
            after = page.pageInfo().hasNextPage() ? page.pageInfo().endCursor() : null;
            pages++;
        } while (after != null);

        assertThat(pages).isEqualTo(8);
        assertThat(read).extracting(ProjectItem::id).containsExactlyElementsOf(itemIds());
        for (ProjectItem item : read) {
            Board.Item onBoard = item(item.id());
            assertThat(item.valueCount()).isEqualTo(onBoard.values.size());
            assertThat(item.updatedAt()).as("the item's own time").isEqualTo(onBoard.updatedAt);
            if (onBoard.contentId == null) {
                assertThat(item.issue()).as("a draft has no issue").isNull();
                continue;
            }
            Board.Issue issue = board.issues.get(onBoard.contentId);
            assertThat(item.issue()).isNotNull();
            assertThat(item.issue().id()).isEqualTo(issue.id);
            assertThat(item.issue().number()).isEqualTo(issue.number);
            assertThat(item.issue().title()).isEqualTo(issue.title);
            assertThat(item.issue().repository()).isEqualTo(issue.repo.fullName());
            assertThat(item.issue().state()).isEqualTo(issue.open ? "OPEN" : "CLOSED");
            assertThat(item.issue().subIssues().totalCount()).isEqualTo(issue.subIssues.size());
            assertThat(item.issue().blockedBy().nodes())
                    .extracting(IssueRef::id)
                    .containsExactlyElementsOf(issue.blockedBy);
        }
        assertThat(github.served()).extracting(Served::kind).containsOnly("GraphQL ProjectItems");
    }

    // Prevents a filtered read from selecting items the filter leaves out, or counting the whole
    // board, and an unknown filter from answering anything, as GitHub answers it nothing.
    @Test
    void aFilterSelectsItsItemsAndAnUnknownOneNone() {
        Board.Repo repo = board.repos.get(ORG + "/repo-02");
        List<String> ofRepo =
                board.items.stream()
                        .filter(
                                item ->
                                        item.contentId != null
                                                && board.issues.get(item.contentId).repo == repo)
                        .map(item -> item.id)
                        .toList();
        ProjectItems byRepo =
                graphQl.projectItems(TOKEN, ORG, PROJECT, null, 100, "repo:FAKE-ORG/Repo-02");
        assertThat(ofRepo).as("the board has items of the repository").isNotEmpty();
        assertThat(byRepo.items()).extracting(ProjectItem::id).containsExactlyElementsOf(ofRepo);
        assertThat(byRepo.totalCount()).isEqualTo(ofRepo.size());

        LocalDate day = LocalDate.of(2026, 3, 1);
        List<String> since =
                board.items.stream()
                        .filter(
                                item ->
                                        !LocalDate.ofInstant(item.updatedAt, ZoneOffset.UTC)
                                                .isBefore(day))
                        .map(item -> item.id)
                        .toList();
        ProjectItems updated =
                graphQl.projectItems(TOKEN, ORG, PROJECT, null, 100, "updated:>=2026-03-01");
        assertThat(since).as("the day splits the board").isNotEmpty().hasSizeLessThan(50);
        assertThat(updated.items()).extracting(ProjectItem::id).containsExactlyElementsOf(since);

        ProjectItems unknown =
                graphQl.projectItems(TOKEN, ORG, PROJECT, null, 100, "nosuchfield:x");
        assertThat(unknown.items()).isEmpty();
        assertThat(unknown.totalCount()).isZero();
        assertThat(unknown.pageInfo().hasNextPage()).isFalse();
    }

    // Prevents a split of a board by repositories from missing or sharing an item: GitHub reads
    // 'repo:a,b' as either repository, '-repo:a' as every item not of it, '-repo:a,b' as every item
    // of neither, and ANDs each with a day. A draft, of no repository, only a '-repo:' selects.
    @Test
    void repositoryListsAndExclusionsSplitTheBoardWithTheDay() {
        board.retime((index, at) -> NOW.minus(Duration.ofDays(index % 3)));
        board.change(changed -> changed.items.getFirst().contentId = null);
        String one = ORG + "/repo-01";
        String two = ORG + "/repo-02";
        LocalDate day = LocalDate.ofInstant(NOW, ZoneOffset.UTC).minusDays(1);
        List<String> eitherSince = new ArrayList<>();
        List<String> otherSince = new ArrayList<>();
        List<String> otherBefore = new ArrayList<>();
        List<String> neither = new ArrayList<>();
        for (Board.Item item : board.items) {
            if (item.archived) continue;
            String repo =
                    item.contentId == null
                            ? null
                            : board.issues.get(item.contentId).repo.fullName();
            boolean since = !LocalDate.ofInstant(item.updatedAt, ZoneOffset.UTC).isBefore(day);
            boolean either = one.equals(repo) || two.equals(repo);
            if (either && since) eitherSince.add(item.id);
            if (!one.equals(repo)) (since ? otherSince : otherBefore).add(item.id);
            if (!either) neither.add(item.id);
        }
        assertThat(eitherSince).as("both repositories hold recent items").isNotEmpty();
        assertThat(otherSince)
                .as("items of other repositories, the draft among them, are recent")
                .contains(board.items.getFirst().id);
        assertThat(otherBefore).as("items of other repositories are older").isNotEmpty();
        assertThat(neither)
                .as("a third repository holds items besides the draft")
                .hasSizeGreaterThan(1);

        assertThat(read("repo:FAKE-ORG/Repo-01,fake-org/repo-02 updated:>=" + day))
                .as("either repository, since the day")
                .containsExactlyElementsOf(eitherSince);
        assertThat(read("-repo:" + one + " updated:>=" + day))
                .as("not the one repository, since the day")
                .containsExactlyElementsOf(otherSince);
        assertThat(read("updated:<" + day + " -repo:" + one))
                .as("not the one repository, before the day")
                .containsExactlyElementsOf(otherBefore);
        assertThat(read("-REPO:" + one + "," + two))
                .as("neither repository")
                .containsExactlyElementsOf(neither);
        assertThat(read("repo:" + one + ","))
                .as("an empty repository name is not understood")
                .isEmpty();
    }

    private List<String> read(String query) {
        return graphQl.projectItems(TOKEN, ORG, PROJECT, null, 100, query).items().stream()
                .map(ProjectItem::id)
                .toList();
    }

    // Prevents a stand-in board from keeping the generator's spread of times, or a project time
    // older than its newest item, once a test lumps its items on a few days.
    @Test
    void retimeGivesEachItemItsTimeByIndexAndMovesTheProjectOn() {
        board.change(changed -> changed.items.getFirst().archived = true);
        Instant later = NOW.plus(Duration.ofDays(30));
        List<Instant> before = board.items.stream().map(item -> item.updatedAt).toList();
        board.retime((index, at) -> index == 1 ? later : at.minusSeconds(index));
        for (int index = 0; index < board.items.size(); index++)
            assertThat(board.items.get(index).updatedAt)
                    .as("the new time of item %d, the archived first one included", index)
                    .isEqualTo(index == 1 ? later : before.get(index).minusSeconds(index));
        assertThat(board.projectUpdatedAt).as("the newest item's time").isEqualTo(later);
    }

    // Prevents a retime from setting the project's time back, which GitHub's never goes.
    @Test
    void retimeToOlderTimesLeavesTheProjectsTime() {
        Instant project = board.projectUpdatedAt;
        board.retime((index, at) -> NOW.minus(Duration.ofDays(400)));
        assertThat(board.projectUpdatedAt).as("the project's time stays").isEqualTo(project);
    }

    // Prevents a retime that fails halfway from leaving a board half retimed.
    @Test
    void retimeRefusingANullTimeChangesNoItem() {
        List<Instant> before = board.items.stream().map(item -> item.updatedAt).toList();
        Instant project = board.projectUpdatedAt;
        assertThatNullPointerException()
                .isThrownBy(
                        () -> board.retime((index, at) -> index == 1 ? null : NOW.plusSeconds(9)))
                .withMessageContaining("item 1");
        assertThat(board.items.stream().map(item -> item.updatedAt).toList())
                .as("no item retimed")
                .containsExactlyElementsOf(before);
        assertThat(board.projectUpdatedAt).as("the project's time stays").isEqualTo(project);
    }

    // Prevents a client tested against the fake from relying on the day filter to see a comment,
    // which GitHub's filter never shows: it selects by the item's own time, which a comment leaves.
    @Test
    void theDayFilterSelectsByTheItemsTimeNotItsIssues() {
        Board.Item item =
                board.items.stream()
                        .filter(candidate -> candidate.contentId != null)
                        .findFirst()
                        .orElseThrow();
        Board.Issue issue = board.issues.get(item.contentId);
        Edits.advance(board, Duration.ofDays(400));
        String today = "updated:>=" + LocalDate.ofInstant(board.now(), ZoneOffset.UTC);

        Edits.comment(board, issue.repo.fullName() + "#" + issue.number, "echo marker");
        ProjectItems afterComment = graphQl.projectItems(TOKEN, ORG, PROJECT, null, 100, today);
        Edits.move(board, item.id, "Done");
        ProjectItems afterValue = graphQl.projectItems(TOKEN, ORG, PROJECT, null, 100, today);

        assertThat(afterComment.items())
                .as("a comment moves only the issue, so the item stays out")
                .isEmpty();
        assertThat(afterValue.items())
                .as("a value moves the item, so it comes in")
                .extracting(ProjectItem::id)
                .containsExactly(item.id);
    }

    // Prevents the times-only read from costing what the full one costs: without relations asked,
    // no stamp carries them and the page costs less, while each keeps its item's and issue's times.
    @Test
    void leanStampsCarryTheTimesAlone() {
        var full = graphQl.projectItemStamps(TOKEN, ORG, PROJECT, null, 100, null, true);
        var lean = graphQl.projectItemStamps(TOKEN, ORG, PROJECT, null, 100, null, false);

        assertThat(lean.items()).extracting(ItemStamp::id).containsExactlyElementsOf(itemIds());
        for (ItemStamp stamp : lean.items()) {
            Board.Item item = item(stamp.id());
            assertThat(stamp.updatedAt()).isEqualTo(item.updatedAt);
            assertThat(stamp.issueId()).isEqualTo(item.contentId);
            assertThat(stamp.subIssues()).as("no sub-issues asked").isNull();
            assertThat(stamp.blockedBy()).as("no blockers asked").isNull();
        }
        assertThat(full.items())
                .as("the full read still names them")
                .anySatisfy(stamp -> assertThat(stamp.subIssues()).isNotNull());
        assertThat(lean.cost().cost())
                .as("the lean page costs less than the full one")
                .isLessThan(full.cost().cost());
    }

    // Prevents the values-only read from naming another issue, repository or value than the full
    // read of the same page, or from missing an item across its pages, while it costs less.
    @Test
    void itemValuesMatchTheFullReadAtLessCost() {
        List<ItemValues> read = new ArrayList<>();
        String after = null;
        do {
            var page = graphQl.projectItemValues(TOKEN, ORG, PROJECT, after, 20, 50, null);
            assertThat(page.totalCount()).as("the total counts the whole board").isEqualTo(50);
            read.addAll(page.items());
            after = page.pageInfo().hasNextPage() ? page.pageInfo().endCursor() : null;
        } while (after != null);

        assertThat(read).extracting(ItemValues::id).containsExactlyElementsOf(itemIds());
        var full = graphQl.projectItems(TOKEN, ORG, PROJECT, null, 100);
        var values = graphQl.projectItemValues(TOKEN, ORG, PROJECT, null, 100, 50, null);
        for (int index = 0; index < full.items().size(); index++) {
            ProjectItem item = full.items().get(index);
            ItemValues slim = values.items().get(index);
            assertThat(slim.id()).as("the same item in its place").isEqualTo(item.id());
            assertThat(slim.archived()).as("its archived flag").isEqualTo(item.archived());
            assertThat(slim.updatedAt()).as("its time").isEqualTo(item.updatedAt());
            assertThat(slim.values()).as("the item's values").isEqualTo(item.values());
            assertThat(slim.valuesPage()).as("its values' cursor").isEqualTo(item.valuesPage());
            if (item.issue() == null) {
                assertThat(slim.issueId()).as("no issue on " + item.id()).isNull();
                assertThat(slim.repository()).as("no repository on " + item.id()).isNull();
            } else {
                assertThat(slim.issueId()).as("its issue").isEqualTo(item.issue().id());
                assertThat(slim.repository())
                        .as("its issue's repository")
                        .isEqualTo(item.issue().repository());
            }
        }
        assertThat(values.cost().cost())
                .as("the values-only page costs less than the full one")
                .isLessThan(full.cost().cost());
    }

    // Prevents a change check from missing a change: every stamp must carry its item's and issue's
    // times and the issue's counted relations.
    @Test
    void stampsMatchTheBoard() {
        List<ItemStamp> stamps = new ArrayList<>();
        String after = null;
        do {
            var page = graphQl.projectItemStamps(TOKEN, ORG, PROJECT, after, 20, null, true);
            stamps.addAll(page.items());
            after = page.pageInfo().hasNextPage() ? page.pageInfo().endCursor() : null;
        } while (after != null);

        assertThat(stamps).extracting(ItemStamp::id).containsExactlyElementsOf(itemIds());
        for (ItemStamp stamp : stamps) {
            Board.Item item = item(stamp.id());
            assertThat(stamp.updatedAt()).isEqualTo(item.updatedAt);
            assertThat(stamp.issueId()).isEqualTo(item.contentId);
            if (item.contentId == null) continue;
            Board.Issue issue = board.issues.get(item.contentId);
            assertThat(stamp.issueUpdatedAt()).isEqualTo(issue.updatedAt);
            assertThat(stamp.subIssues().nodes())
                    .extracting(IssueRef::id)
                    .containsExactlyElementsOf(issue.subIssues);
        }
    }

    // Prevents a read by number from answering another issue, losing its parent or its item, or
    // failing on an unknown number or repository, which GitHub answers as null in its place.
    @Test
    void issuesAreFoundByNumberWithTheirParents() {
        Board.Issue child =
                board.issues.values().stream()
                        .filter(issue -> issue.parentId != null && onBoard(issue))
                        .findFirst()
                        .orElseThrow();
        Board.Issue parent = board.issues.get(child.parentId);
        var read =
                graphQl.issueBoardByNumber(
                        TOKEN,
                        List.of(
                                number(child),
                                new IssueNumber(ORG, child.repo.name, 99_999),
                                number(parent),
                                new IssueNumber(ORG, "no-such-repo", 1)),
                        board.projectId());

        IssueOnBoard found = read.issues().get(0);
        assertThat(found).isNotNull();
        assertThat(found.issue().id()).isEqualTo(child.id);
        assertThat(found.issue().parent()).isNotNull();
        assertThat(found.issue().parent().id()).isEqualTo(parent.id);
        assertThat(found.itemId()).isEqualTo(board.itemOf(child.id).id);
        assertThat(found.values()).hasSize(board.itemOf(child.id).values.size());
        assertThat(read.issues().get(1)).as("an unknown number").isNull();
        assertThat(read.issues().get(2).issue().id()).isEqualTo(parent.id);
        assertThat(read.issues().get(3)).as("an unknown repository").isNull();
    }

    // Prevents a read by node id from answering the wrong issue, or failing on an id GitHub does
    // not know, and an issue off the board from showing an item.
    @Test
    void issuesAreFoundByIdOnAndOffTheBoard() {
        Board.Issue off =
                board.issues.values().stream()
                        .filter(issue -> !onBoard(issue))
                        .findFirst()
                        .orElseThrow();
        Board.Issue on =
                board.issues.values().stream()
                        .filter(ReadRoutesTest.this::onBoard)
                        .findFirst()
                        .orElseThrow();

        var read =
                graphQl.issueBoard(TOKEN, List.of(on.id, "I_unknown", off.id), board.projectId());

        assertThat(read.issues().get(0).itemId()).isEqualTo(board.itemOf(on.id).id);
        assertThat(read.issues().get(1)).isNull();
        assertThat(read.issues().get(2).issue().id()).isEqualTo(off.id);
        assertThat(read.issues().get(2).itemId()).as("off the board").isNull();
    }

    // Prevents a reader that takes small nested lists from losing their rest: the first page says
    // more follow, and the cursor reads exactly the rest.
    @Test
    void nestedListsAreReadToTheirEndByCursor() {
        Board.Issue story =
                board.issues.values().stream()
                        .filter(issue -> issue.subIssues.size() > 1 && onBoard(issue))
                        .findFirst()
                        .orElseThrow();
        Board.Item item = board.itemOf(story.id);
        board.change(
                changed -> {
                    for (Board.Label label : story.repo.labels.values())
                        if (!story.labels.contains(label.id)) story.labels.add(label.id);
                });
        ItemLimits one = new ItemLimits(1, 1, 1, 1);
        ProjectItem read =
                graphQl.projectItems(TOKEN, ORG, PROJECT, null, 100, one, null).items().stream()
                        .filter(candidate -> candidate.id().equals(item.id))
                        .findFirst()
                        .orElseThrow();

        var subs = read.issue().subIssues();
        assertThat(subs.pageInfo().hasNextPage()).isTrue();
        List<IssueRef> allSubs = new ArrayList<>(subs.nodes());
        ListPage<IssueRef> rest =
                graphQl.issueSubIssues(TOKEN, story.id, subs.pageInfo().endCursor());
        allSubs.addAll(rest.nodes());
        assertThat(rest.pageInfo().hasNextPage()).isFalse();
        assertThat(allSubs).extracting(IssueRef::id).containsExactlyElementsOf(story.subIssues);

        List<String> labels = new ArrayList<>(read.issue().labels());
        labels.addAll(
                graphQl.issueLabels(TOKEN, story.id, read.issue().labelsPage().endCursor())
                        .nodes());
        assertThat(labels)
                .containsExactlyElementsOf(
                        BoardView.labels(story).stream().map(label -> label.name).toList());

        List<ItemValue> values = new ArrayList<>(read.values());
        if (read.valuesPage().hasNextPage())
            values.addAll(
                    graphQl.itemValues(TOKEN, item.id, read.valuesPage().endCursor()).nodes());
        assertThat(values)
                .extracting(ItemValue::fieldId)
                .containsExactlyElementsOf(item.values.keySet());
    }

    // Prevents an issue's older comments from being lost or reordered past the newest hundred.
    @Test
    void commentsAreReadPastTheNewestHundred() {
        Board.Issue issue = board.issues.values().iterator().next();
        board.change(
                changed -> {
                    issue.comments.clear();
                    for (int index = 0; index < 250; index++)
                        issue.comments.add(
                                new Board.Comment(
                                        Board.nodeId("IC", 900_000 + index),
                                        900_000 + index,
                                        "user-01",
                                        "echo marker " + index,
                                        NOW.minusSeconds(1000 - index)));
                });

        var read = graphQl.issueComments(TOKEN, List.of(issue.id, "I_unknown"));

        assertThat(read).containsOnlyKeys(issue.id);
        assertThat(read.get(issue.id))
                .extracting(GitHubGraphQl.IssueComment::id)
                .containsExactlyElementsOf(issue.comments.stream().map(Board.Comment::id).toList());
        assertThat(github.served())
                .extracting(Served::kind)
                .containsExactly(
                        "GraphQL IssueComments",
                        "GraphQL OlderIssueComments",
                        "GraphQL OlderIssueComments");
    }

    // Prevents a board reader from missing a field or an option, or reading the wrong kind.
    @Test
    void fieldsAreTheBoards() {
        var fields = graphQl.projectFields(TOKEN, ORG, PROJECT, null);

        assertThat(fields.id()).isEqualTo(board.projectId());
        assertThat(fields.fields())
                .extracting(GitHubGraphQl.ProjectField::id)
                .containsExactlyElementsOf(board.fields.stream().map(field -> field.id).toList());
        assertThat(fields.fields().getFirst().options())
                .extracting(GitHubGraphQl.FieldOption::id)
                .containsExactlyElementsOf(
                        board.fields.getFirst().options.stream().map(Board.Option::id).toList());
        assertThat(fields.cost().cost()).isEqualTo(1);
    }

    // Prevents a cost that does not grow with the page and nested lists asked, which would hide
    // what a big read costs.
    @Test
    void theCostGrowsWithWhatIsAsked() {
        var small =
                graphQl.projectItems(
                        TOKEN, ORG, PROJECT, null, 1, new ItemLimits(1, 1, 1, 1), null);
        var large = graphQl.projectItems(TOKEN, ORG, PROJECT, null, 50);

        assertThat(small.cost().cost()).isEqualTo(1);
        assertThat(large.cost().cost()).isGreaterThan(1);
        assertThat(large.cost().remaining())
                .isEqualTo(small.cost().remaining() - large.cost().cost());
    }

    // Prevents a poll of a repository's issues from paging wrongly, from answering 200 while
    // nothing changed, or 304 after a change.
    @Test
    void anIssueListPagesAndAnswersNotModifiedUntilAChange() {
        Board.Repo repo = board.repos.get(ORG + "/repo-01");
        List<Issue> read = new ArrayList<>();
        int page = 1;
        Page<Issue> one;
        do {
            one = rest.issues(TOKEN, ORG, repo.name, "all", null, null, page++, 5);
            read.addAll(one.items());
        } while (one.more());
        List<Board.Issue> expected =
                board.issues.values().stream()
                        .filter(issue -> issue.repo == repo)
                        .sorted(
                                Comparator.comparing((Board.Issue issue) -> issue.updatedAt)
                                        .thenComparingInt(issue -> issue.number)
                                        .reversed())
                        .toList();
        assertThat(read)
                .extracting(Issue::number)
                .containsExactlyElementsOf(expected.stream().map(issue -> issue.number).toList());

        Conditional<Page<Issue>> first =
                rest.issuesIfChanged(TOKEN, ORG, repo.name, "all", null, null, 1, 5, null);
        assertThat(first.etag())
                .as("a strong tag, as issuesIfChanged records")
                .matches("\"[0-9a-f]{64}\"");
        Conditional<Page<Issue>> again =
                rest.issuesIfChanged(TOKEN, ORG, repo.name, "all", null, null, 1, 5, first.etag());
        assertThat(again.changed()).as("nothing changed").isFalse();

        Board.Issue last = expected.getLast();
        board.change(
                changed -> {
                    last.title = "Changed title";
                    last.updatedAt = NOW.plusSeconds(60);
                });
        Conditional<Page<Issue>> after =
                rest.issuesIfChanged(TOKEN, ORG, repo.name, "all", null, null, 1, 5, first.etag());
        assertThat(after.changed()).isTrue();
        assertThat(after.value().items().getFirst().title()).isEqualTo("Changed title");
        assertThat(github.served())
                .extracting(Served::kind)
                .containsOnly("GET /repos/{owner}/{repo}/issues");
        assertThat(github.served().stream().filter(Served::notModified)).hasSize(1);
    }

    // Prevents a poll of the project's items from losing items across cursor pages, from missing
    // the values of the fields it names, or from answering 200 while nothing changed.
    @Test
    void theProjectItemListPagesByCursorAndAnswersNotModified() {
        List<Long> fieldIds = board.fields.stream().map(field -> field.databaseId).toList();
        List<ProjectItemSummary> read = new ArrayList<>();
        String after = null;
        String firstTag = null;
        do {
            Conditional<CursorPage<ProjectItemSummary>> page =
                    rest.projectItemsIfChanged(TOKEN, ORG, PROJECT, after, 20, fieldIds, null);
            if (firstTag == null) firstTag = page.etag();
            read.addAll(page.value().items());
            after = page.value().after();
        } while (after != null);

        assertThat(read).extracting(ProjectItemSummary::id).containsExactlyElementsOf(itemIds());
        for (ProjectItemSummary summary : read) {
            Board.Item item = item(summary.id());
            assertThat(summary.updatedAt()).isEqualTo(item.updatedAt);
            assertThat(summary.values()).hasSize(board.fields.size());
            Board.Value status = item.values.get(board.fields.getFirst().id);
            assertThat(summary.values().getFirst().optionId())
                    .isEqualTo(status == null ? null : status.optionId());
            if (item.contentId != null)
                assertThat(Objects.requireNonNull(summary.issue()).number())
                        .isEqualTo(board.issues.get(item.contentId).number);
        }
        var again = rest.projectItemsIfChanged(TOKEN, ORG, PROJECT, null, 20, fieldIds, firstTag);
        assertThat(again.changed()).isFalse();
    }

    // Prevents a delta poll from reading every page after one change: each page of the item list
    // carries its own tag, a change moves only the tag of the page that holds its item, and every
    // other page sent with its tag answers 304, as measured on GitHub.
    @Test
    void aChangeMovesOnlyTheTagOfItsOwnPage() {
        List<Long> fieldIds = board.fields.stream().map(field -> field.databaseId).toList();
        List<String> cursors = new ArrayList<>();
        List<String> tags = new ArrayList<>();
        List<List<ProjectItemSummary>> pages = new ArrayList<>();
        String after = null;
        do {
            cursors.add(after);
            Conditional<CursorPage<ProjectItemSummary>> page =
                    rest.projectItemsIfChanged(TOKEN, ORG, PROJECT, after, 20, fieldIds, null);
            tags.add(page.etag());
            pages.add(page.value().items());
            after = page.value().after();
        } while (after != null);
        assertThat(pages).as("the board spans three pages or more").hasSizeGreaterThan(2);
        ProjectItemSummary changed =
                pages.get(1).stream().filter(s -> s.issue() != null).findFirst().orElseThrow();
        Board.Issue issue = board.issues.get(item(changed.id()).contentId);
        // Later than the reads, so the project's own time moves with the change, as on GitHub.
        Edits.advance(board, java.time.Duration.ofMinutes(1));
        Edits.title(
                board, ORG + "/" + issue.repo.name + "#" + issue.number, "echo marker retitled");

        for (int index = 0; index < pages.size(); index++) {
            var again =
                    rest.projectItemsIfChanged(
                            TOKEN, ORG, PROJECT, cursors.get(index), 20, fieldIds, tags.get(index));
            assertThat(again.changed())
                    .as("page %d, of which only page 1 holds the changed item", index)
                    .isEqualTo(index == 1);
            if (index == 1) assertThat(again.etag()).isNotEqualTo(tags.get(index));
        }
    }

    // Prevents the REST reads of one issue, its relations and its repository's labels from
    // answering anything but the board's, in a shape the strict client refuses.
    @Test
    void oneIssueItsRelationsAndLabelsAreTheBoards() {
        Board.Issue story =
                board.issues.values().stream()
                        .filter(issue -> !issue.subIssues.isEmpty())
                        .findFirst()
                        .orElseThrow();
        String repo = story.repo.name;

        Issue issue = rest.issue(TOKEN, ORG, repo, story.number);
        assertThat(issue.nodeId()).isEqualTo(story.id);
        assertThat(issue.subIssuesSummary().total()).isEqualTo(story.subIssues.size());
        assertThat(rest.subIssues(TOKEN, ORG, repo, story.number, 1, 100).items())
                .extracting(Issue::nodeId)
                .containsExactlyElementsOf(story.subIssues);
        Board.Issue child = board.issues.get(story.subIssues.getFirst());
        assertThat(rest.parentIssue(TOKEN, ORG, child.repo.name, child.number).nodeId())
                .isEqualTo(story.id);
        assertThat(rest.labels(TOKEN, ORG, repo, 1, 100).items())
                .extracting(Label::nodeId)
                .containsExactlyElementsOf(story.repo.labels.keySet());
        Board.Issue blocked =
                board.issues.values().stream()
                        .filter(other -> !other.blockedBy.isEmpty())
                        .findFirst()
                        .orElseThrow();
        assertThat(rest.blockedBy(TOKEN, ORG, blocked.repo.name, blocked.number, 1, 100).items())
                .extracting(Issue::nodeId)
                .containsExactlyElementsOf(blocked.blockedBy);
    }

    private List<String> itemIds() {
        return board.items.stream().map(item -> item.id).toList();
    }

    private Board.Item item(String id) {
        return board.items.stream().filter(item -> item.id.equals(id)).findFirst().orElseThrow();
    }

    private boolean onBoard(Board.Issue issue) {
        return board.itemOf(issue.id) != null;
    }

    private static IssueNumber number(Board.Issue issue) {
        return new IssueNumber(issue.repo.owner, issue.repo.name, issue.number);
    }

    // Prevents a page of more items than GitHub gives from being answered in part as if it were
    // the whole page asked for.
    @Test
    void aPageAboveAHundredItemsIsRefused() throws Exception {
        var variables = Raw.JSON.createObjectNode();
        variables.put("org", ORG);
        variables.put("number", PROJECT);
        variables.put("first", 101);

        var answer =
                Raw.graphQl(
                        github,
                        "query ProjectItems($org: String!, $number: Int!, $first: Int!) {"
                                + " organization(login: $org) { projectV2(number: $number) {"
                                + " items(first: $first) { nodes { id } } } } }",
                        variables);

        assertThat(answer.path("errors").path(0).path("message").asText())
                .contains("101")
                .contains("100");
        assertThat(
                        answer.path("data")
                                .path("organization")
                                .path("projectV2")
                                .path("items")
                                .isNull())
                .as(answer.toString())
                .isTrue();
    }
}
