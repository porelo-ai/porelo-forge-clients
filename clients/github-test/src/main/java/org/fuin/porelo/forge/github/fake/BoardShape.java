package org.fuin.porelo.forge.github.fake;

import java.util.Map;
import java.util.Objects;

/**
 * The shape of a board as counts and size distributions only, never its content: what a generated
 * board is made to match. The real board's shape is taken once from a read of it; {@link #small()},
 * {@link #real()} and {@link #large()} are the sizes tests ask for.
 *
 * @param repositories how many repositories the board's issues lie in
 * @param items how many items the board holds
 * @param drafts how many of them are drafts
 * @param issuesOffBoard how many issues of those repositories are not on the board
 * @param closedShare the share of issues closed, 0 to 1
 * @param stories how many issues have sub-issues
 * @param subIssuesPerStory the mean number of sub-issues of an issue that has any
 * @param blockedShare the share of issues blocked by at least one other
 * @param labelsPerRepository how many labels each repository has
 * @param labelsPerIssue the mean number of labels on an issue
 * @param commentsPerIssue the mean number of comments on an issue
 * @param bodyBytes the body's size by percentile (keys 50, 90 and 99)
 * @param titleBytes the title's mean size
 * @param statusOptions how many options the status field has
 * @param extraFields how many fields beside the status field, alternately text and number
 */
public record BoardShape(
        int repositories,
        int items,
        int drafts,
        int issuesOffBoard,
        double closedShare,
        int stories,
        double subIssuesPerStory,
        double blockedShare,
        int labelsPerRepository,
        double labelsPerIssue,
        double commentsPerIssue,
        Map<Integer, Integer> bodyBytes,
        int titleBytes,
        int statusOptions,
        int extraFields) {
    /** Requires counts of 0 or more and shares between 0 and 1. */
    public BoardShape {
        bodyBytes = Map.copyOf(Objects.requireNonNull(bodyBytes, "bodyBytes"));
        if (repositories < 1
                || items < 0
                || drafts < 0
                || drafts > items
                || issuesOffBoard < 0
                || stories < 0
                || labelsPerRepository < 0
                || titleBytes < 1
                || statusOptions < 1
                || extraFields < 0)
            throw new IllegalArgumentException("Expected counts of 0 or more");
        if (closedShare < 0 || closedShare > 1 || blockedShare < 0 || blockedShare > 1)
            throw new IllegalArgumentException("Expected shares between 0 and 1");
    }

    /** 3 repositories and 50 items. */
    public static BoardShape small() {
        return real().scaled(3, 50);
    }

    /**
     * About the size of the operator's board: 21 repositories and 3,500 items, 454 of its issues
     * stories, until the recording of the real board replaces these counts.
     */
    public static BoardShape real() {
        return new BoardShape(
                21,
                3500,
                20,
                40,
                0.6,
                454,
                6.0,
                0.1,
                12,
                2.0,
                1.5,
                Map.of(50, 1200, 90, 6000, 99, 20000),
                60,
                7,
                4);
    }

    /** 50 repositories and 20,000 items. */
    public static BoardShape large() {
        return real().scaled(50, 20_000);
    }

    /** This shape with other counts of repositories and items, every proportion kept. */
    public BoardShape scaled(int repositories, int items) {
        double factor = (double) items / Math.max(1, this.items);
        return new BoardShape(
                repositories,
                items,
                (int) Math.round(drafts * factor),
                (int) Math.round(issuesOffBoard * factor),
                closedShare,
                (int) Math.round(stories * factor),
                subIssuesPerStory,
                blockedShare,
                labelsPerRepository,
                labelsPerIssue,
                commentsPerIssue,
                bodyBytes,
                titleBytes,
                statusOptions,
                extraFields);
    }
}
