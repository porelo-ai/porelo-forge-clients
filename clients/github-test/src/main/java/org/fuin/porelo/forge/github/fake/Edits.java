package org.fuin.porelo.forge.github.fake;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Clock;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Changes of a board as a person makes them on GitHub, outside the programs under test: moving an
 * item to a status, closing an issue, opening one, retitling one, commenting on one, linking a
 * sub-issue, and moving the board's clock on. Each takes the board's lock, so a script of them
 * applies as one change.
 *
 * <p>Each moves {@code updatedAt}: a value, a close or a new issue on the board moves the item's,
 * the issue's and the project's; a title moves the issue's, and the item's and the project's when
 * it is on the board; a comment moves the issue's alone; a link moves none. Issues are named {@code
 * owner/repo#number}, items by their index on the board or their node id.
 */
public final class Edits {
    /** The project field whose single-select value {@code move} sets. */
    static final String STATUS = "Status";

    /** The login a new issue is authored by, a person outside the programs under test. */
    static final String EDITOR = "fake-editor";

    private static final Pattern ISSUE = Pattern.compile("([^/#\\s]+)/([^/#\\s]+)#(\\d+)");
    private static final Pattern REPO = Pattern.compile("([^/#\\s]+)/([^/#\\s]+)");

    private Edits() {}

    /** Sets the status of the item at the index given in the board's order. */
    public static void move(Board board, int index, String status) {
        board.change(
                b -> {
                    if (index < 0 || index >= b.items.size())
                        throw new IllegalArgumentException(
                                "No item at index " + index + " of " + b.items.size());
                    move(b, b.items.get(index), status);
                });
    }

    /** Sets the status of the item of the node id given. */
    public static void move(Board board, String itemId, String status) {
        board.change(
                b -> {
                    for (Board.Item item : b.items) {
                        if (item.id.equals(itemId)) {
                            move(b, item, status);
                            return;
                        }
                    }
                    throw new IllegalArgumentException("No item " + itemId);
                });
    }

    private static void move(Board board, Board.Item item, String status) {
        Board.Field field = statusField(board);
        Board.Option option = null;
        for (Board.Option candidate : field.options)
            if (candidate.name().equals(status)) option = candidate;
        if (option == null)
            throw new IllegalArgumentException("No option " + status + " of " + STATUS);
        Instant now = board.now();
        item.values.put(field.id, new Board.Value(option.id(), null, null, now));
        item.updatedAt = now;
        if (item.contentId != null) {
            Board.Issue issue = board.issues.get(item.contentId);
            if (issue != null) issue.updatedAt = now;
        }
        board.touch();
    }

    private static Board.Field statusField(Board board) {
        for (Board.Field field : board.fields)
            if (field.name.equals(STATUS) && field.dataType.equals("SINGLE_SELECT")) return field;
        throw new IllegalArgumentException("The board has no single-select " + STATUS + " field");
    }

    /** Closes an issue as completed. */
    public static void close(Board board, String issueRef) {
        board.change(
                b -> {
                    Board.Issue issue = issue(b, issueRef);
                    Instant now = b.now();
                    issue.open = false;
                    issue.stateReason = "COMPLETED";
                    issue.closedAt = now;
                    issue.updatedAt = now;
                    Board.Item item = b.itemOf(issue.id);
                    if (item != null) {
                        item.updatedAt = now;
                        b.touch();
                    }
                });
    }

    /**
     * Opens an issue in the repository {@code owner/name}, at the board's end when asked to, and
     * returns its reference, {@code owner/name#number}.
     */
    public static String newIssue(Board board, String repoRef, String title, boolean onBoard) {
        Objects.requireNonNull(title, "title");
        String[] reference = new String[1];
        board.change(
                b -> {
                    Matcher named = REPO.matcher(repoRef);
                    if (!named.matches())
                        throw new IllegalArgumentException("Expected owner/name: " + repoRef);
                    Board.Repo repo = b.repo(named.group(1), named.group(2));
                    if (repo == null)
                        throw new IllegalArgumentException("No repository " + repoRef);
                    Instant now = b.now();
                    long databaseId = b.next();
                    Board.Issue issue =
                            new Board.Issue(
                                    Board.nodeId("I", databaseId),
                                    databaseId,
                                    ++repo.lastNumber,
                                    repo,
                                    title,
                                    "",
                                    now);
                    issue.author = EDITOR;
                    b.issues.put(issue.id, issue);
                    if (onBoard) {
                        long itemDatabaseId = b.next();
                        b.items.add(
                                new Board.Item(
                                        Board.nodeId("PVTI", itemDatabaseId),
                                        itemDatabaseId,
                                        issue.id,
                                        now));
                        b.touch();
                    }
                    reference[0] = repo.fullName() + "#" + issue.number;
                });
        return reference[0];
    }

    /** Retitles an issue. */
    public static void title(Board board, String issueRef, String title) {
        Objects.requireNonNull(title, "title");
        board.change(
                b -> {
                    Board.Issue issue = issue(b, issueRef);
                    issue.title = title;
                    Instant now = b.now();
                    issue.updatedAt = now;
                    Board.Item item = b.itemOf(issue.id);
                    if (item != null) {
                        item.updatedAt = now;
                        b.touch();
                    }
                });
    }

    /**
     * Comments on an issue as someone else: GitHub moves the issue's updatedAt and its comment
     * count, so its repository's open-issue list and the page of items holding it, not the others.
     */
    public static void comment(Board board, String issueRef, String body) {
        Objects.requireNonNull(body, "body");
        board.change(
                b -> {
                    Board.Issue issue = issue(b, issueRef);
                    long databaseId = b.next();
                    issue.comments.add(
                            new Board.Comment(
                                    Board.nodeId("IC", databaseId),
                                    databaseId,
                                    EDITOR,
                                    body,
                                    b.now()));
                    issue.updatedAt = b.now();
                });
    }

    /** Makes one issue a sub-issue of another, at the end of its sub-issues. */
    public static void link(Board board, String parentRef, String subRef) {
        board.change(
                b -> {
                    Board.Issue parent = issue(b, parentRef);
                    Board.Issue sub = issue(b, subRef);
                    if (parent == sub)
                        throw new IllegalArgumentException("An issue is no sub-issue of itself");
                    if (sub.parentId != null)
                        throw new IllegalArgumentException(subRef + " already has a parent");
                    sub.parentId = parent.id;
                    parent.subIssues.add(sub.id);
                });
    }

    /** Moves the board's clock on, keeping it ticking or standing as it did. */
    public static void advance(Board board, Duration duration) {
        if (duration.isNegative())
            throw new IllegalArgumentException("A clock is moved on, never back");
        board.change(
                b -> {
                    Clock moved = Clock.offset(b.clock(), duration);
                    // A clock past the last instant would fail every later read of the time.
                    try {
                        moved.instant();
                    } catch (DateTimeException | ArithmeticException tooFar) {
                        throw new IllegalArgumentException(
                                "The clock cannot move on by " + duration, tooFar);
                    }
                    b.clock(moved);
                });
    }

    /**
     * Applies an edit script, a JSON list of edits, under the board's lock, in order; an edit that
     * fails stops the script and leaves the ones before it applied. Returns the references of the
     * issues it opened, in order.
     */
    public static List<String> apply(Board board, JsonNode script) {
        if (!script.isArray()) throw new IllegalArgumentException("Expected a list of edits");
        List<String> opened = new ArrayList<>();
        board.change(
                b -> {
                    int index = 0;
                    for (JsonNode edit : script) {
                        try {
                            String created = applyOne(b, edit);
                            if (created != null) opened.add(created);
                        } catch (IllegalArgumentException failure) {
                            throw new IllegalArgumentException(
                                    "Edit " + index + ": " + failure.getMessage(), failure);
                        }
                        index++;
                    }
                });
        return opened;
    }

    private static @Nullable String applyOne(Board board, JsonNode edit) {
        String kind = text(edit, "edit");
        switch (kind) {
            case "move" -> {
                JsonNode item = edit.path("item");
                if (item.isIntegralNumber()) move(board, item.asInt(), text(edit, "status"));
                else if (item.isTextual()) move(board, item.asText(), text(edit, "status"));
                else throw new IllegalArgumentException("Expected an item's index or id");
            }
            case "close" -> close(board, text(edit, "issue"));
            case "newIssue" -> {
                return newIssue(
                        board,
                        text(edit, "repo"),
                        text(edit, "title"),
                        edit.path("onBoard").asBoolean(false));
            }
            case "title" -> title(board, text(edit, "issue"), text(edit, "title"));
            case "link" -> link(board, text(edit, "parent"), text(edit, "sub"));
            case "comment" -> comment(board, text(edit, "issue"), text(edit, "body"));
            default -> throw new IllegalArgumentException("Unknown edit " + kind);
        }
        return null;
    }

    private static String text(JsonNode edit, String name) {
        JsonNode value = edit.get(name);
        if (value == null || !value.isTextual())
            throw new IllegalArgumentException("Expected the text " + name);
        return value.asText();
    }

    private static Board.Issue issue(Board board, String reference) {
        Matcher named = ISSUE.matcher(reference);
        if (!named.matches())
            throw new IllegalArgumentException("Expected owner/repo#number: " + reference);
        Board.Repo repo = board.repo(named.group(1), named.group(2));
        int number = Integer.parseInt(named.group(3));
        if (repo != null) {
            for (Board.Issue issue : board.issues.values())
                if (issue.repo == repo && issue.number == number) return issue;
        }
        throw new IllegalArgumentException("No issue " + reference);
    }
}
