package org.fuin.porelo.forge.github.fake;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** A generated board with a planning's stories beside its issues. */
class PlanningBoardTest {
    private static final Instant NOW = Instant.parse("2026-06-01T12:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final List<FieldSpec> FIELDS =
            List.of(FieldSpec.singleSelect("Status", "Backlog", "Ready", "In progress", "Done"));
    private static final Planning PLANNING =
            new Planning("Story", 11, List.of("Backlog", "Ready", "In progress"));

    private static Board planned() {
        return planned(PLANNING);
    }

    private static Board planned(Planning planning) {
        return BoardGenerator.generate(
                "fake-org", 7, BoardShape.small(), 42, CLOCK, FIELDS, planning);
    }

    private static List<Board.Issue> stories(Board board) {
        List<Board.Issue> stories = new ArrayList<>();
        for (Board.Issue issue : board.issues.values())
            if ("Story".equals(issue.issueType)) stories.add(issue);
        return stories;
    }

    private static Board.Item item(Board board, Board.Issue issue) {
        return board.items.stream()
                .filter(item -> issue.id.equals(item.contentId))
                .findFirst()
                .orElseThrow();
    }

    private static String optionName(Board board, Board.Item item) {
        Board.Field status = board.fields.getFirst();
        String id = item.values.get(status.id).optionId();
        return status.options.stream()
                .filter(option -> option.id().equals(id))
                .findFirst()
                .orElseThrow()
                .name();
    }

    // Prevents a planning fixture from finding fewer stories than it asked for, or stories outside
    // the one repository it reads them from.
    @Test
    void theStoriesAreOpenItemsOfTheStoryTypeInTheFirstRepository() {
        Board board = planned();

        List<Board.Issue> stories = stories(board);
        assertThat(stories).hasSize(11);
        Board.Repo first = board.repos.values().iterator().next();
        assertThat(stories).allSatisfy(story -> assertThat(story.repo).isSameAs(first));
        assertThat(stories).allSatisfy(story -> assertThat(story.open).isTrue());
        assertThat(stories).allSatisfy(story -> assertThat(story.parentId).isNull());
        assertThat(stories.stream().map(story -> optionName(board, item(board, story))))
                .containsExactly(
                        "Backlog",
                        "Ready",
                        "In progress",
                        "Backlog",
                        "Ready",
                        "In progress",
                        "Backlog",
                        "Ready",
                        "In progress",
                        "Backlog",
                        "Ready");
        Board plain = BoardGenerator.generate("fake-org", 7, BoardShape.small(), 42, CLOCK, FIELDS);
        assertThat(stories.getFirst().number)
                .as("numbered right after the repository's last issue")
                .isEqualTo(plain.repos.values().iterator().next().lastNumber + 1);
        assertThat(stories.getLast().number).isEqualTo(first.lastNumber);
    }

    // Prevents a story without sub-issues, or a repository issue left out of the plan, which would
    // leave the fixture's columns without the work a planner rolls up.
    @Test
    void everyOtherOpenIssueOfTheRepositoryOnTheBoardIsASubIssueOfAStory() {
        // The small shape's first repository holds 7 open issues on the board: enough for 3.
        Board board = planned(new Planning("Story", 3, List.of("Ready")));
        Board.Repo first = board.repos.values().iterator().next();
        List<Board.Issue> stories = stories(board);

        List<Board.Issue> children = new ArrayList<>();
        for (Board.Item item : board.items) {
            Board.Issue issue = item.contentId == null ? null : board.issues.get(item.contentId);
            if (issue != null && issue.repo == first && issue.open && !stories.contains(issue))
                children.add(issue);
        }
        assertThat(children).hasSizeGreaterThanOrEqualTo(stories.size());
        for (Board.Issue child : children) {
            Board.Issue parent = board.issues.get(child.parentId);
            assertThat(parent).isNotNull();
            assertThat(stories).contains(parent);
            assertThat(parent.subIssues).contains(child.id);
        }
        for (Board.Issue issue : board.issues.values())
            for (String sub : issue.subIssues)
                assertThat(board.issues.get(sub).parentId)
                        .as("each sub-issue names the parent that lists it")
                        .isEqualTo(issue.id);
        assertThat(stories).allSatisfy(story -> assertThat(story.subIssues).isNotEmpty());
    }

    // Prevents the planning from changing the shape's own issues, so a seed keeps its board.
    @Test
    void theShapesIssuesStayAsTheSeedMakesThem() {
        Board plain = BoardGenerator.generate("fake-org", 7, BoardShape.small(), 42, CLOCK, FIELDS);
        Board board = planned();

        for (Board.Issue issue : plain.issues.values()) {
            Board.Issue same = board.issues.get(issue.id);
            assertThat(same.number).isEqualTo(issue.number);
            assertThat(same.title).isEqualTo(issue.title);
            assertThat(same.issueType).isEqualTo(issue.issueType);
        }
        assertThat(board.items).hasSize(plain.items.size() + 11);
    }

    // Prevents one seed from making two planning boards, which would make a fixture's run
    // incomparable to the last.
    @Test
    void theSameSeedMakesTheSamePlanningBoard() {
        Board first = planned();
        Board again = planned();

        assertThat(again.issues.keySet()).containsExactlyElementsOf(first.issues.keySet());
        for (Board.Issue issue : first.issues.values()) {
            Board.Issue same = again.issues.get(issue.id);
            assertThat(same.title).isEqualTo(issue.title);
            assertThat(same.body).isEqualTo(issue.body);
            assertThat(same.parentId).isEqualTo(issue.parentId);
            assertThat(same.subIssues).isEqualTo(issue.subIssues);
        }
    }

    // Prevents a story that GitHub could not hold: an id given twice, or made before the issues it
    // follows or after the board's time.
    @Test
    void theStoriesHaveTheirOwnIdsAndFollowTheShapesIssues() {
        Board plain = BoardGenerator.generate("fake-org", 7, BoardShape.small(), 42, CLOCK, FIELDS);
        Board board = planned();
        Instant latest = Instant.EPOCH;
        for (Board.Issue issue : plain.issues.values())
            if (issue.createdAt.isAfter(latest)) latest = issue.createdAt;

        assertThat(board.items.stream().map(item -> item.id)).doesNotHaveDuplicates();
        assertThat(board.issues.values().stream().map(issue -> issue.databaseId))
                .doesNotHaveDuplicates();
        for (Board.Issue story : stories(board)) {
            assertThat(story.createdAt).isAfter(latest).isBeforeOrEqualTo(NOW);
            assertThat(item(board, story).updatedAt).isEqualTo(story.createdAt);
        }
    }

    // Prevents a sub-issue listed by two parents when the planning takes it from a story of the
    // shape.
    @Test
    void aSubIssueTakenFromTheShapesStoryLeavesIt() {
        Board plain = BoardGenerator.generate("fake-org", 7, BoardShape.small(), 42, CLOCK, FIELDS);
        Board board = planned(new Planning("Story", 3, List.of("Ready")));

        List<Board.Issue> moved = new ArrayList<>();
        for (Board.Issue issue : plain.issues.values())
            if (issue.parentId != null
                    && !board.issues.get(issue.id).parentId.equals(issue.parentId))
                moved.add(issue);
        assertThat(moved).as("the seed moves at least one sub-issue").isNotEmpty();
        for (Board.Issue issue : moved)
            assertThat(board.issues.get(issue.parentId).subIssues).doesNotContain(issue.id);
    }

    // Prevents stories without any sub-issue when the first repository holds no open issue on the
    // board, which a fixture would take for a plan.
    @Test
    void aFirstRepositoryWithoutOpenIssuesOnTheBoardIsRefused() {
        BoardShape shape = BoardShape.small().scaled(100, 2);
        Board plain = BoardGenerator.generate("fake-org", 7, shape, 1, CLOCK, FIELDS);
        Board.Repo first = plain.repos.values().iterator().next();
        assertThat(plain.issues.values().stream().filter(issue -> issue.repo == first))
                .as("the seed leaves the first repository empty")
                .isEmpty();

        assertThatThrownBy(
                        () ->
                                BoardGenerator.generate(
                                        "fake-org", 7, shape, 1, CLOCK, FIELDS, PLANNING))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(first.fullName());
    }

    // Prevents a planning without stories or statuses, which would make no plan at all.
    @Test
    void aPlanningWithoutStoriesOrStatusesIsRefused() {
        assertThatThrownBy(() -> new Planning("Story", 0, List.of("Ready")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("stories");
        assertThatThrownBy(() -> new Planning("Story", 1, List.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("status");
    }

    // Prevents a fixture from asking for a type the fake's writes would refuse, or a column the
    // board lacks, and getting a board that differs from the one it asked for.
    @Test
    void anUnknownTypeOrStatusIsRefused() {
        assertThatThrownBy(() -> new Planning("Epic", 1, List.of("Ready")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Epic");
        assertThatThrownBy(
                        () ->
                                BoardGenerator.generate(
                                        "fake-org",
                                        7,
                                        BoardShape.small(),
                                        42,
                                        CLOCK,
                                        FIELDS,
                                        new Planning("Story", 1, List.of("Shipped"))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Shipped");
    }

    // Prevents the fake's type writes from refusing Story, which the planning fixture sets.
    @Test
    void theOrganizationKnowsTheStoryType() {
        String id = BoardWrites.issueTypeId("Story");

        assertThat(BoardWrites.issueTypeName(id)).isEqualTo("Story");
        assertThat(RestShapes.issueType("Story", NOW).get("node_id").asText()).isEqualTo(id);
        assertThat(RestShapes.issueType("Story", NOW).get("color").asText()).isEqualTo("green");
        assertThat(BoardWrites.issueTypeId("Task")).isEqualTo(Board.nodeId("IT", 1));
    }
}
