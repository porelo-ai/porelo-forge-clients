package org.fuin.porelo.forge.github.fake;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * The writes GraphQL and REST share, each checked whole before it changes the board, so a refused
 * one leaves the board as it was. Each moves {@code updatedAt} as measured on GitHub: an issue's
 * own change moves the issue's, its item's and the project's; a field value moves the item's, its
 * issue's and the project's; an organization issue field set or removed moves the issue's, its
 * item's about a second later and the project's to the item's; a sub-issue or blocked-by link moves
 * none; an item's place moves only the project's order.
 */
final class BoardWrites {
    /** The login the programs under test write as, the token's owner. */
    static final String WRITER = "fake-writer";

    /**
     * The organization's issue types by their place, {@code IT_fake1} on: GitHub's defaults, then a
     * type a planning organization adds.
     */
    static final List<String> ISSUE_TYPES = List.of("Task", "Bug", "Feature", "Story");

    /** GitHub's color for a label made without one. */
    static final String LABEL_COLOR = "ededed";

    private static final Pattern LOGIN =
            Pattern.compile("[A-Za-z0-9](?:[A-Za-z0-9]|-(?=[A-Za-z0-9])){0,38}");

    private BoardWrites() {}

    /** A write GitHub refuses: its error type, such as {@code NOT_FOUND}, and its words. */
    static final class Refused extends RuntimeException {
        private final String type;

        Refused(String type, String message) {
            super(message, null, false, false);
            this.type = type;
        }

        String type() {
            return type;
        }

        /** Whether REST answers it 404 rather than 422. */
        boolean notFound() {
            return type.equals("NOT_FOUND");
        }
    }

    // Lookups

    /** GitHub's words for an id it does not know, as recorded in {@code changeItemsBlockers}. */
    static Refused unknownNode(String id) {
        return new Refused(
                "NOT_FOUND", "Could not resolve to a node with the global id of '" + id + "'.");
    }

    static Board.Issue issue(Board board, String id) {
        Board.Issue issue = board.issues.get(id);
        if (issue == null) throw unknownNode(id);
        return issue;
    }

    static Board.Item item(Board board, String id) {
        for (Board.Item item : board.items) if (item.id.equals(id)) return item;
        throw unknownNode(id);
    }

    static Board.Field field(Board board, String id) {
        for (Board.Field field : board.fields) if (field.id.equals(id)) return field;
        throw unknownNode(id);
    }

    static Board.Repo repoById(Board board, String id) {
        for (Board.Repo repo : board.repos.values()) if (repo.id.equals(id)) return repo;
        throw unknownNode(id);
    }

    static void project(Board board, String projectId) {
        if (!board.projectId.equals(projectId)) throw unknownNode(projectId);
    }

    /** The issue of a REST {@code id}, its database id. */
    static Board.Issue issueByDatabaseId(Board board, long databaseId) {
        for (Board.Issue issue : board.issues.values())
            if (issue.databaseId == databaseId) return issue;
        throw new Refused("NOT_FOUND", "Not Found");
    }

    static Board.Issue issueByNumber(Board.Repo repo, Board board, long number) {
        for (Board.Issue issue : board.issues.values())
            if (issue.repo == repo && issue.number == number) return issue;
        throw new Refused("NOT_FOUND", "Not Found");
    }

    /** A label of the repository by its node id; GitHub's words end without a full stop here. */
    static Board.Label labelById(Board.Repo repo, String id) {
        for (Board.Label label : repo.labels.values()) if (label.id.equals(id)) return label;
        // As recorded in changeItemsKindsRefused, this one message has no full stop.
        throw new Refused(
                "NOT_FOUND", "Could not resolve to a node with the global id of '" + id + "'");
    }

    static Board.@Nullable Label labelByName(Board.Repo repo, String name) {
        for (Board.Label label : repo.labels.values())
            if (label.name.equalsIgnoreCase(name)) return label;
        return null;
    }

    static String issueTypeId(String name) {
        int index = ISSUE_TYPES.indexOf(name);
        if (index < 0) throw new IllegalArgumentException("No issue type " + name);
        return Board.nodeId("IT", index + 1);
    }

    static String issueTypeName(String id) {
        for (String name : ISSUE_TYPES) if (issueTypeId(name).equals(id)) return name;
        throw unknownNode(id);
    }

    // Side effects

    /** An issue's own change: the issue's, its item's and the project's {@code updatedAt} move. */
    static void issueChanged(Board board, Board.Issue issue) {
        Instant now = board.now();
        issue.updatedAt = now;
        Board.Item item = board.itemOf(issue.id);
        if (item != null) {
            item.updatedAt = now;
            board.touch();
        }
    }

    /**
     * A field value's change: the item's and the project's {@code updatedAt} move, not its issue's.
     */
    static void itemChanged(Board board, Board.Item item) {
        item.updatedAt = board.now();
        board.touch();
    }

    /**
     * An organization issue field set or removed on an issue: GitHub moves the issue's {@code
     * updatedAt}, its item's about a second later, and the project's to the item's.
     */
    static void issueFieldsChanged(Board board, Board.Issue issue) {
        Instant now = board.now();
        issue.updatedAt = now;
        Board.Item item = board.itemOf(issue.id);
        if (item != null) {
            item.updatedAt = now.plusSeconds(1);
            board.projectUpdatedAt = item.updatedAt;
        }
    }

    /**
     * Replaces all of an issue's issue field values with those given, checked before, as GitHub
     * replaces the whole list an update sends; a value sent again unchanged keeps its node id, as
     * GitHub's recordings show, and a new or changed one takes a new id.
     */
    static void issueFieldValues(
            Board board, Board.Issue issue, List<Board.IssueFieldValue> values) {
        Map<Long, Board.IssueFieldValue> held = new java.util.LinkedHashMap<>(issue.fieldValues);
        issue.fieldValues.clear();
        for (Board.IssueFieldValue value : values) {
            Board.IssueFieldValue before = held.get(value.fieldId());
            String nodeId =
                    before != null
                                    && java.util.Objects.equals(before.option(), value.option())
                                    && java.util.Objects.equals(before.text(), value.text())
                                    && java.util.Objects.equals(before.number(), value.number())
                            ? before.nodeId()
                            : Board.nodeId(value.option() != null ? "IFSSV" : "IFV", board.next());
            issue.fieldValues.put(
                    value.fieldId(),
                    new Board.IssueFieldValue(
                            nodeId, value.fieldId(), value.option(), value.text(), value.number()));
        }
        issueFieldsChanged(board, issue);
    }

    // Field values

    /** Sets a value: an option's id, a text or a number, by the field's type. */
    static Board.Item setValue(
            Board board,
            String itemId,
            String fieldId,
            @Nullable String optionId,
            @Nullable String text,
            @Nullable Double number) {
        Board.Item item = item(board, itemId);
        Board.Field field = field(board, fieldId);
        // GitHub's words for a value of the wrong kind are not recorded.
        if (optionId != null) {
            if (!field.dataType.equals("SINGLE_SELECT"))
                throw new Refused("VALIDATION", "The field " + field.name + " takes no option");
            boolean known = false;
            for (Board.Option option : field.options) known |= option.id().equals(optionId);
            if (!known)
                throw new Refused(
                        "VALIDATION", "The single select option Id does not belong to the field");
        } else if (text != null) {
            if (!field.dataType.equals("TEXT"))
                throw new Refused("VALIDATION", "The field " + field.name + " takes no text");
        } else if (number != null) {
            if (!field.dataType.equals("NUMBER"))
                throw new Refused("VALIDATION", "The field " + field.name + " takes no number");
        } else {
            throw new Refused("VALIDATION", "A value names an option, a text or a number");
        }
        item.values.put(field.id, new Board.Value(optionId, text, number, board.now()));
        itemChanged(board, item);
        return item;
    }

    static Board.Item clearValue(Board board, String itemId, String fieldId) {
        Board.Item item = item(board, itemId);
        Board.Field field = field(board, fieldId);
        item.values.remove(field.id);
        itemChanged(board, item);
        return item;
    }

    // Issue's own changes

    /** Changes an issue's title, body or labels; a blank title refuses the whole change. */
    static void updateIssue(
            Board board,
            Board.Issue issue,
            @Nullable String title,
            @Nullable String body,
            @Nullable List<String> labelIds) {
        // As recorded in changeItemsBlankTitle.
        if (title != null && title.isBlank())
            throw new Refused("UNPROCESSABLE", "Title can't be blank");
        List<String> labels = null;
        if (labelIds != null) {
            labels = new ArrayList<>();
            for (String id : labelIds) labels.add(labelById(issue.repo, id).id);
        }
        if (title != null) issue.title = title;
        if (body != null) issue.body = body;
        if (labels != null) {
            issue.labels.clear();
            issue.labels.addAll(labels);
        }
        issueChanged(board, issue);
    }

    /** Replaces an issue's assignees. */
    static void assign(Board board, Board.Issue issue, List<String> logins) {
        for (String login : logins) {
            // The board has no accounts; a login GitHub could not hold stands for an unknown one.
            if (!LOGIN.matcher(login).matches())
                throw new Refused(
                        "NOT_FOUND",
                        "Could not resolve to a user or bot with the login '" + login + "'.");
        }
        issue.assignees.clear();
        issue.assignees.addAll(logins);
        issueChanged(board, issue);
    }

    /** Sets an issue's type by its id, or none. */
    static void type(Board board, Board.Issue issue, @Nullable String typeId) {
        issue.issueType = typeId == null ? null : issueTypeName(typeId);
        issueChanged(board, issue);
    }

    /** Closes an issue; closing a closed one takes the new reason, as measured. */
    static void close(Board board, Board.Issue issue, String reason) {
        String upper = reason.toUpperCase(Locale.ROOT);
        if (!List.of("COMPLETED", "NOT_PLANNED", "DUPLICATE").contains(upper))
            throw new Refused("VALIDATION", "Unknown state reason " + reason);
        if (issue.open) issue.closedAt = board.now();
        issue.open = false;
        issue.stateReason = upper;
        issueChanged(board, issue);
    }

    /** Reopens an issue; one already open is saved as it is, as measured. */
    static void reopen(Board board, Board.Issue issue) {
        if (!issue.open) {
            issue.open = true;
            // closedAt keeps when it was last closed.
            issue.stateReason = "REOPENED";
        }
        issueChanged(board, issue);
    }

    // Links, which move no updatedAt

    static void addBlocker(Board.Issue issue, Board.Issue blocker) {
        // As recorded in changeItemsBlockers.
        if (issue == blocker)
            throw new Refused(
                    "VALIDATION",
                    "An error occurred while adding the blocking issue to the issue. Validation"
                            + " failed: Target issue cannot be the same as the source issue");
        // As measured through GraphQL, which is all that is known of a blocker already in place.
        if (issue.blockedBy.contains(blocker.id))
            throw new Refused(
                    "VALIDATION",
                    "An error occurred while adding the blocking issue to the issue. Validation"
                            + " failed: Target issue has already been taken");
        issue.blockedBy.add(blocker.id);
    }

    /** Removing a blocker that is not in place is saved, as measured. */
    static void removeBlocker(Board.Issue issue, Board.Issue blocker) {
        issue.blockedBy.remove(blocker.id);
    }

    static void addSub(Board board, Board.Issue parent, Board.Issue sub, boolean replaceParent) {
        String failed =
                "Failed to add sub-issue #" + sub.number + " to parent #" + parent.number + ".";
        // GitHub's words for an issue under itself are not known.
        if (parent == sub)
            throw new Refused("VALIDATION", failed + " An issue cannot be its own sub-issue");
        if (parent.subIssues.contains(sub.id))
            // As measured through GraphQL, which names the one parent too when it may not move.
            throw new Refused(
                    "VALIDATION",
                    failed
                            + " Issue may not contain duplicate sub-issues"
                            + (replaceParent ? "" : " and Sub issue may only have one parent"));
        if (sub.parentId != null) {
            // As recorded in changeItemsSubs.
            if (!replaceParent)
                throw new Refused("VALIDATION", failed + " Sub issue may only have one parent");
            Board.Issue old = board.issues.get(sub.parentId);
            if (old != null) old.subIssues.remove(sub.id);
        }
        sub.parentId = parent.id;
        parent.subIssues.add(sub.id);
    }

    /** Removing a sub-issue that is not one is saved, as measured. */
    static void removeSub(Board.Issue parent, Board.Issue sub) {
        if (parent.subIssues.remove(sub.id)) sub.parentId = null;
    }

    /** Puts a sub-issue after or before another sub-issue of the same parent. */
    static void reorderSub(
            Board.Issue parent, String subId, @Nullable String afterId, @Nullable String beforeId) {
        String neighbour = afterId != null ? afterId : beforeId;
        // As recorded in changeItemsKindsRefused, where an unknown neighbour id answered so too.
        if (neighbour == null || !parent.subIssues.contains(neighbour))
            throw new Refused(
                    "VALIDATION",
                    "Provided positional argument is not a sub-issue of the provided parent.");
        // GitHub's words for a sub-issue that is not one are not recorded.
        if (!parent.subIssues.contains(subId))
            throw new Refused(
                    "VALIDATION", "Provided sub-issue is not a sub-issue of the provided parent.");
        parent.subIssues.remove(subId);
        int at = parent.subIssues.indexOf(neighbour);
        parent.subIssues.add(afterId != null ? at + 1 : at, subId);
    }

    // The board's items

    /**
     * Puts an item after another, or first; the item's and the project's {@code updatedAt} move,
     * not its issue's, as GitHub's do.
     */
    static void position(Board board, String itemId, @Nullable String afterId) {
        Board.Item item = item(board, itemId);
        Board.Item after = afterId == null ? null : item(board, afterId);
        board.items.remove(item);
        board.items.add(after == null ? 0 : board.items.indexOf(after) + 1, item);
        item.updatedAt = board.now();
        board.touch();
    }

    /** Puts an issue on the board, at its end; one already on it answers its item, as measured. */
    static Board.Item addItem(Board board, String contentId) {
        Board.Issue issue = issue(board, contentId);
        Board.Item existing = board.itemOf(issue.id);
        if (existing != null) return existing;
        long databaseId = board.next();
        Board.Item item =
                new Board.Item(Board.nodeId("PVTI", databaseId), databaseId, issue.id, board.now());
        board.items.add(item);
        board.touch();
        return item;
    }

    static void deleteItem(Board board, String itemId) {
        Board.Item item = item(board, itemId);
        int at = board.items.indexOf(item);
        board.removedAfter.put(item.databaseId, at == 0 ? 0L : board.items.get(at - 1).databaseId);
        board.items.remove(item);
        board.touch();
    }

    // New things

    /** Adds a comment; GitHub moves the issue's {@code updatedAt} with it. */
    static Board.Comment comment(Board board, Board.Issue issue, String body) {
        long databaseId = board.next();
        Board.Comment comment =
                new Board.Comment(
                        Board.nodeId("IC", databaseId), databaseId, WRITER, body, board.now());
        issue.comments.add(comment);
        issue.updatedAt = board.now();
        return comment;
    }

    /** Opens an issue with the repository's next number. */
    static Board.Issue createIssue(
            Board board,
            Board.Repo repo,
            String title,
            @Nullable String body,
            List<String> labelIds,
            Board.@Nullable Issue parent) {
        // GitHub's words for a blank title when updating, as recorded in changeItemsBlankTitle.
        if (title.isBlank()) throw new Refused("UNPROCESSABLE", "Title can't be blank");
        List<String> labels = new ArrayList<>();
        for (String id : labelIds) labels.add(labelById(repo, id).id);
        long databaseId = board.next();
        Board.Issue issue =
                new Board.Issue(
                        Board.nodeId("I", databaseId),
                        databaseId,
                        ++repo.lastNumber,
                        repo,
                        title,
                        body == null ? "" : body,
                        board.now());
        issue.author = WRITER;
        issue.labels.addAll(labels);
        board.issues.put(issue.id, issue);
        if (parent != null) addSub(board, parent, issue, false);
        return issue;
    }

    /** Makes a label in a repository, keyed by its name. */
    static Board.Label createLabel(
            Board board,
            Board.Repo repo,
            String name,
            @Nullable String color,
            @Nullable String description) {
        if (name.isBlank() || labelByName(repo, name) != null)
            throw new Refused("VALIDATION", "Validation Failed");
        long databaseId = board.next();
        Board.Label label =
                new Board.Label(
                        Board.nodeId("LA", databaseId),
                        databaseId,
                        name,
                        color == null ? LABEL_COLOR : color,
                        description);
        repo.labels.put(name, label);
        return label;
    }

    /** Renames or recolors a label; it stays in its place among the repository's labels. */
    static void updateLabel(
            Board.Repo repo,
            Board.Label label,
            @Nullable String newName,
            @Nullable String color,
            @Nullable String description) {
        if (newName != null) {
            Board.Label other = labelByName(repo, newName);
            if (newName.isBlank() || (other != null && other != label))
                throw new Refused("VALIDATION", "Validation Failed");
            List<Map.Entry<String, Board.Label>> entries = new ArrayList<>(repo.labels.entrySet());
            repo.labels.clear();
            for (Map.Entry<String, Board.Label> entry : entries)
                repo.labels.put(
                        entry.getValue() == label ? newName : entry.getKey(), entry.getValue());
            label.name = newName;
        }
        if (color != null) label.color = color;
        if (description != null) label.description = description;
    }

    /** Deletes a label and takes it off every issue carrying it. */
    static void deleteLabel(Board board, Board.Repo repo, Board.Label label) {
        repo.labels.values().remove(label);
        for (Board.Issue issue : board.issues.values()) issue.labels.remove(label.id);
    }

    /**
     * Replaces a single-select field's options, each with a new id, and empties every item's value
     * of that field, its option's name kept or not, as GitHub does.
     */
    static Board.Field setOptions(Board board, String fieldId, List<Board.Option> wanted) {
        Board.Field field = field(board, fieldId);
        // GitHub's words for a field of another type are not recorded.
        if (!field.dataType.equals("SINGLE_SELECT"))
            throw new Refused(
                    "VALIDATION", "The field " + field.name + " is no single select field");
        List<Board.Option> options = new ArrayList<>();
        for (Board.Option option : wanted)
            options.add(
                    new Board.Option(
                            String.format(Locale.ROOT, "%08x", board.next()),
                            option.name(),
                            option.color(),
                            option.description()));
        for (Board.Item item : board.items) item.values.remove(field.id);
        field.options.clear();
        field.options.addAll(options);
        // No change of a field's definition moves the project's time on GitHub.
        return field;
    }
}
