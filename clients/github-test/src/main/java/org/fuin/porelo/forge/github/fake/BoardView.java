package org.fuin.porelo.forge.github.fake;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * The board's lookups one read needs, built once per request under the board's lock: issues by id
 * and by number, items by id and by issue, fields by id, and who each issue blocks. A read of a
 * page touches many issues, and the board keeps only lists.
 */
final class BoardView {
    final Board board;
    private @Nullable Map<String, Board.Item> itemsByContent;
    private @Nullable Map<String, Board.Item> itemsById;
    private @Nullable Map<String, Board.Issue> issuesByNumber;
    private @Nullable Map<String, List<Board.Issue>> blocking;
    private final Map<String, Board.Field> fields = new HashMap<>();

    BoardView(Board board) {
        this.board = board;
        for (Board.Field field : board.fields) fields.put(field.id, field);
    }

    /** The issue of a node id, or null. */
    Board.@Nullable Issue issue(@Nullable String id) {
        if (id == null) return null;
        Board.Issue issue = board.issues.get(id);
        if (issue != null) return issue;
        for (Board.Issue other : board.issues.values()) if (other.id.equals(id)) return other;
        return null;
    }

    /** The issues of node ids, in their order, leaving out any the board no longer holds. */
    List<Board.Issue> issues(List<String> ids) {
        List<Board.Issue> found = new ArrayList<>(ids.size());
        for (String id : ids) {
            Board.Issue issue = issue(id);
            if (issue != null) found.add(issue);
        }
        return found;
    }

    /** The issue of a repository and number, or null. */
    Board.@Nullable Issue issue(Board.Repo repo, long number) {
        if (issuesByNumber == null) {
            Map<String, Board.Issue> byNumber = new HashMap<>();
            for (Board.Issue issue : board.issues.values())
                byNumber.put(numberKey(issue.repo, issue.number), issue);
            issuesByNumber = byNumber;
        }
        return issuesByNumber.get(numberKey(repo, number));
    }

    private static String numberKey(Board.Repo repo, long number) {
        return repo.fullName().toLowerCase(Locale.ROOT) + "#" + number;
    }

    /** The item of an issue, or null when it is not on the board. */
    Board.@Nullable Item itemOf(String issueId) {
        if (itemsByContent == null) {
            Map<String, Board.Item> byContent = new HashMap<>();
            for (Board.Item item : board.items)
                if (item.contentId != null) byContent.put(item.contentId, item);
            itemsByContent = byContent;
        }
        return itemsByContent.get(issueId);
    }

    /** The item of a node id, or null. */
    Board.@Nullable Item item(@Nullable String id) {
        if (id == null) return null;
        if (itemsById == null) {
            Map<String, Board.Item> byId = new HashMap<>();
            for (Board.Item item : board.items) byId.put(item.id, item);
            itemsById = byId;
        }
        return itemsById.get(id);
    }

    /** The field of a node id, or null. */
    Board.@Nullable Field field(String id) {
        return fields.get(id);
    }

    /** The label of a repository by its node id, or null. */
    static Board.@Nullable Label label(Board.Repo repo, String id) {
        Board.Label label = repo.labels.get(id);
        if (label != null) return label;
        for (Board.Label other : repo.labels.values()) if (other.id.equals(id)) return other;
        return null;
    }

    /** An issue's labels in the order set, leaving out any its repository no longer holds. */
    static List<Board.Label> labels(Board.Issue issue) {
        List<Board.Label> labels = new ArrayList<>(issue.labels.size());
        for (String id : issue.labels) {
            Board.Label label = label(issue.repo, id);
            if (label != null) labels.add(label);
        }
        return labels;
    }

    /** The issues an issue blocks, in the board's order. */
    List<Board.Issue> blocking(Board.Issue issue) {
        if (blocking == null) {
            Map<String, List<Board.Issue>> blocks = new HashMap<>();
            for (Board.Issue blocked : board.issues.values())
                for (String blocker : blocked.blockedBy)
                    blocks.computeIfAbsent(blocker, key -> new ArrayList<>()).add(blocked);
            blocking = blocks;
        }
        return blocking.getOrDefault(issue.id, List.of());
    }

    /** A value's option name, or null when the option is gone. */
    @Nullable String optionName(String fieldId, String optionId) {
        Board.Field field = field(fieldId);
        if (field == null) return null;
        for (Board.Option option : field.options)
            if (option.id().equals(optionId)) return option.name();
        return null;
    }

    /** An item's values in the order of the board's fields. */
    List<Map.Entry<Board.Field, Board.Value>> values(Board.Item item) {
        List<Map.Entry<Board.Field, Board.Value>> values = new ArrayList<>(item.values.size());
        for (Board.Field field : board.fields) {
            Board.Value value = item.values.get(field.id);
            if (value != null) values.add(Map.entry(field, value));
        }
        return values;
    }

    /** When an item last changed, its issue's change included, as GitHub's filter reads it. */
    Instant changed(Board.Item item) {
        Board.Issue issue = issue(item.contentId);
        if (issue != null && issue.updatedAt.isAfter(item.updatedAt)) return issue.updatedAt;
        return item.updatedAt;
    }

    /** A time as GitHub writes it, to the second. */
    static String time(Instant at) {
        return at.truncatedTo(ChronoUnit.SECONDS).toString();
    }

    /**
     * A list's cursor as GitHub gives it for an issue's labels, sub-issues, blockers and an item's
     * values: the place of the entry in the list, from 1, in Base64 without padding.
     */
    static String place(int place) {
        return Base64.getEncoder()
                .withoutPadding()
                .encodeToString(Integer.toString(place).getBytes(StandardCharsets.UTF_8));
    }

    /** The place a list cursor names, 0 for none, or -1 for a cursor of no place. */
    static int place(@Nullable String cursor) {
        if (cursor == null) return 0;
        try {
            return Math.max(
                    0,
                    Integer.parseInt(
                            new String(
                                    Base64.getDecoder().decode(cursor), StandardCharsets.UTF_8)));
        } catch (IllegalArgumentException unreadable) {
            return -1;
        }
    }

    /**
     * An item cursor: the item's database id and its place in the selection it was read from, so a
     * page after it holds when items before it moved, as GitHub's own cursor names the item.
     */
    static String itemCursor(Board.Item item, int place) {
        return Base64.getEncoder()
                .encodeToString(
                        ("cursor:v2:" + item.databaseId + ":" + place)
                                .getBytes(StandardCharsets.UTF_8));
    }

    /**
     * The count of a selection's items an item cursor follows, or -1 for a cursor of no item. A
     * cursor of an item no longer selected goes on after the item that held its place: a removed
     * item's predecessor when it was removed, an unselected one's on the board, in turn until one
     * is selected; so the page after it is the one it named, as GitHub answers it.
     */
    static int itemsBefore(Board board, List<Board.Item> selection, @Nullable String cursor) {
        if (cursor == null) return 0;
        String[] parts;
        try {
            parts =
                    new String(Base64.getDecoder().decode(cursor), StandardCharsets.UTF_8)
                            .split(":");
        } catch (IllegalArgumentException unreadable) {
            return -1;
        }
        if (parts.length != 4 || !parts[0].equals("cursor") || !parts[1].equals("v2")) return -1;
        try {
            long databaseId = Long.parseLong(parts[2]);
            int place = Integer.parseInt(parts[3]);
            java.util.Set<Long> seen = new java.util.HashSet<>();
            while (databaseId != 0 && seen.add(databaseId)) {
                for (int index = 0; index < selection.size(); index++)
                    if (selection.get(index).databaseId == databaseId) return index + 1;
                Long before = board.removedAfter.get(databaseId);
                if (before == null) {
                    int at = -1;
                    for (int index = 0; index < board.items.size(); index++)
                        if (board.items.get(index).databaseId == databaseId) at = index;
                    // A cursor of an item this board never held: its place alone is left.
                    if (at < 0) return Math.min(selection.size(), Math.max(0, place));
                    before = at == 0 ? 0L : board.items.get(at - 1).databaseId;
                }
                databaseId = before;
            }
            return 0;
        } catch (NumberFormatException unreadable) {
            return -1;
        }
    }
}
