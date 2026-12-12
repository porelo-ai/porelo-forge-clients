package org.fuin.porelo.forge.github.fake;

import java.util.List;
import java.util.Objects;

/**
 * Stories as a planning board holds them, made beside a generated board's issues: {@code stories}
 * open issues of the organization's issue type {@code storyType} in the board's first repository,
 * each an item whose status takes the {@code storyStatuses} in turn, with the repository's other
 * open issues on the board as their sub-issues, dealt out in turn.
 */
public record Planning(String storyType, int stories, List<String> storyStatuses) {
    /** Copies the statuses, and refuses a type the fake's organization lacks or an empty plan. */
    public Planning {
        Objects.requireNonNull(storyType, "storyType");
        if (!BoardWrites.ISSUE_TYPES.contains(storyType))
            throw new IllegalArgumentException(
                    "Expected one of the organization's issue types "
                            + BoardWrites.ISSUE_TYPES
                            + ": "
                            + storyType);
        if (stories < 1) throw new IllegalArgumentException("Expected stories: " + stories);
        storyStatuses = List.copyOf(storyStatuses);
        if (storyStatuses.isEmpty())
            throw new IllegalArgumentException("Expected at least one story status");
    }
}
