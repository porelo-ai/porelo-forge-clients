package org.fuin.porelo.forge.github.fake;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.assertj.core.api.Assertions.withinPercentage;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** The generated board: its shape, its sameness from a seed and the time it takes. */
class BoardGeneratorTest {
    private static final Instant NOW = Instant.parse("2026-06-01T12:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

    // Prevents a board from changing between runs of one seed, which would make every measured
    // run against it incomparable to the last.
    @Test
    void theSameSeedMakesTheSameBoardAndAnotherSeedAnother() {
        Board first = BoardGenerator.generate("fake-org", 7, BoardShape.small(), 42, CLOCK);
        Board again = BoardGenerator.generate("fake-org", 7, BoardShape.small(), 42, CLOCK);
        Board other = BoardGenerator.generate("fake-org", 7, BoardShape.small(), 43, CLOCK);

        assertThat(fingerprint(again)).isEqualTo(fingerprint(first));
        assertThat(fingerprint(other)).isNotEqualTo(fingerprint(first));
    }

    // Prevents a board of the real size from taking so long that a measurement waits on it; the
    // bound leaves room for a loaded machine.
    @Test
    void theRealShapeIsGeneratedInUnderTenSeconds() {
        BoardShape real = BoardShape.real();
        long start = System.nanoTime();
        Board board = BoardGenerator.generate("fake-org", 1, real, 1, CLOCK);
        Duration took = Duration.ofNanos(System.nanoTime() - start);

        assertThat(took).isLessThan(Duration.ofSeconds(10));
        assertThat(board.items).hasSize(real.items());
        assertThat(board.repos).hasSize(real.repositories());
    }

    // Prevents a generated board from missing the counts its shape names, so a run over it would
    // measure another board than the one asked for.
    @Test
    void theBoardHoldsTheShapesCounts() {
        BoardShape shape = BoardShape.small();
        Board board = BoardGenerator.generate("fake-org", 1, shape, 5, CLOCK);

        assertThat(board.items).hasSize(shape.items());
        assertThat(board.items.stream().filter(item -> item.contentId == null))
                .as("drafts")
                .hasSize(shape.drafts());
        assertThat(board.issues)
                .as("issues on and off the board")
                .hasSize(shape.items() - shape.drafts() + shape.issuesOffBoard());
        assertThat(board.repos).hasSize(shape.repositories());
        assertThat(board.repos.values())
                .allSatisfy(repo -> assertThat(repo.labels).hasSize(shape.labelsPerRepository()));
        assertThat(board.fields.getFirst().dataType).isEqualTo("SINGLE_SELECT");
        assertThat(board.fields.getFirst().options).hasSize(shape.statusOptions());
        assertThat(board.fields.subList(1, board.fields.size()))
                .extracting(field -> field.dataType)
                .containsExactly("TEXT", "NUMBER", "TEXT", "NUMBER");
        assertThat(board.issues.values().stream().filter(issue -> !issue.subIssues.isEmpty()))
                .as("stories")
                .hasSize(shape.stories());
        Set<String> ids = new HashSet<>();
        for (Board.Item item : board.items) assertThat(ids.add(item.id)).isTrue();
    }

    // Prevents a sub-issue tree or a blocker that GitHub could not hold: a child naming another
    // parent than the one listing it, or an issue blocking itself.
    @Test
    void treesAndBlockersAreConsistent() {
        Board board = BoardGenerator.generate("fake-org", 1, BoardShape.small(), 9, CLOCK);

        for (Board.Issue issue : board.issues.values()) {
            for (String child : issue.subIssues)
                assertThat(board.issues.get(child).parentId).isEqualTo(issue.id);
            assertThat(issue.blockedBy).doesNotContain(issue.id);
            assertThat(issue.updatedAt).isBetween(issue.createdAt, NOW);
            assertThat(issue.open).isEqualTo(issue.closedAt == null);
        }
        assertThat(board.issues.values())
                .as("some are closed and some blocked, as the shape's shares ask")
                .anyMatch(issue -> !issue.open)
                .anyMatch(issue -> !issue.blockedBy.isEmpty());
    }

    // Prevents a generated board from holding the shape's counts but not its proportions, so a
    // run over it would read another mix of closed, blocked, linked, labelled and long issues.
    // Each measure lies within 10 % of the shape's, a share within 0.03.
    @Test
    void theRealBoardsProportionsAreTheShapes() {
        BoardShape shape = BoardShape.real();
        Board board = BoardGenerator.generate("fake-org", 1, shape, 1, CLOCK);
        List<Board.Issue> issues = new ArrayList<>(board.issues.values());
        int count = issues.size();

        double closed = issues.stream().filter(issue -> !issue.open).count() / (double) count;
        double blocked =
                issues.stream().filter(issue -> !issue.blockedBy.isEmpty()).count()
                        / (double) count;
        List<Board.Issue> stories =
                issues.stream().filter(issue -> !issue.subIssues.isEmpty()).toList();
        double subIssues =
                stories.stream().mapToInt(issue -> issue.subIssues.size()).average().orElse(0);
        double labels = issues.stream().mapToInt(issue -> issue.labels.size()).average().orElse(0);
        double comments =
                issues.stream().mapToInt(issue -> issue.comments.size()).average().orElse(0);
        List<Integer> bodies =
                issues.stream()
                        .map(issue -> issue.body.getBytes(java.nio.charset.StandardCharsets.UTF_8))
                        .map(bytes -> bytes.length)
                        .sorted()
                        .toList();

        assertThat(closed).as("closed share").isCloseTo(shape.closedShare(), within(0.03));
        assertThat(blocked).as("blocked share").isCloseTo(shape.blockedShare(), within(0.03));
        assertThat(subIssues)
                .as("sub-issues per story")
                .isCloseTo(shape.subIssuesPerStory(), withinPercentage(10));
        assertThat(labels)
                .as("labels per issue")
                .isCloseTo(shape.labelsPerIssue(), withinPercentage(10));
        assertThat(comments)
                .as("comments per issue")
                .isCloseTo(shape.commentsPerIssue(), withinPercentage(10));
        for (int percentile : List.of(50, 90, 99))
            assertThat((double) Recorder.percentile(bodies, percentile))
                    .as("body bytes at percentile " + percentile)
                    .isCloseTo(shape.bodyBytes().get(percentile), withinPercentage(10));
    }

    private static List<String> fingerprint(Board board) {
        List<String> parts = new ArrayList<>();
        for (Board.Field field : board.fields) {
            parts.add(field.id + field.name + field.dataType);
            for (Board.Option option : field.options) parts.add(option.toString());
        }
        for (Board.Issue issue : board.issues.values()) {
            parts.add(
                    String.join(
                            "|",
                            issue.id,
                            issue.repo.fullName(),
                            Integer.toString(issue.number),
                            issue.title,
                            issue.body,
                            issue.updatedAt.toString(),
                            issue.labels.toString(),
                            issue.subIssues.toString(),
                            issue.blockedBy.toString(),
                            issue.assignees.toString(),
                            issue.comments.toString()));
        }
        for (Board.Item item : board.items)
            parts.add(item.id + item.contentId + item.updatedAt + item.values);
        return parts;
    }
}
