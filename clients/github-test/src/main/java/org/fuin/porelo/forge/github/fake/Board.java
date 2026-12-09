package org.fuin.porelo.forge.github.fake;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;
import org.jspecify.annotations.Nullable;

/**
 * The state the fake answers from: one organization's project, its fields, its items in their
 * order, and the repositories with their issues, labels and comments. Every route reads and changes
 * it under {@link #lock()}; a test changes it the same way, through {@link #change}.
 */
public final class Board {
    private final ReentrantLock lock = new ReentrantLock();
    // Read outside the lock too, for the rate limit's reset of every answer.
    private volatile Clock clock;
    private long sequence;
    // The rate limit's budgets, spent by the fake answering from this board and by its GraphQL
    // reads, which answer what is left.
    private final RateBudget budget = new RateBudget(this);

    final String org;
    final int projectNumber;
    final String projectId;
    final long projectDatabaseId;
    String projectTitle;
    Instant projectUpdatedAt;

    /**
     * When the board was made, which its repositories carry as their own times: on GitHub a
     * repository's times follow its pushes and edits, not the project's.
     */
    final Instant createdAt;

    final List<Field> fields = new ArrayList<>();
    final Map<String, Repo> repos = new LinkedHashMap<>();
    final Map<String, Issue> issues = new LinkedHashMap<>();
    final List<Item> items = new ArrayList<>();

    /**
     * Each removed item's database id, with the database id of the item before it when it was
     * removed, 0 when it was first: a cursor naming a removed item goes on after the item that held
     * its place, as GitHub's does.
     */
    final Map<Long, Long> removedAfter = new java.util.HashMap<>();

    /** Makes an empty board of the organization's project. */
    public Board(String org, int projectNumber, Clock clock) {
        this.org = Objects.requireNonNull(org, "org");
        this.projectNumber = projectNumber;
        this.clock = Objects.requireNonNull(clock, "clock");
        this.createdAt = clock.instant();
        this.projectId = nodeId("PVT", 1);
        this.projectDatabaseId = 1;
        this.projectTitle = "Board";
        this.projectUpdatedAt = clock.instant();
    }

    /** The lock every reader and writer of the board holds. */
    public ReentrantLock lock() {
        return lock;
    }

    /** Runs a change of the board under its lock, as a route's write does. */
    public void change(java.util.function.Consumer<Board> change) {
        lock.lock();
        try {
            change.accept(this);
        } finally {
            lock.unlock();
        }
    }

    /** The organization's login. */
    public String org() {
        return org;
    }

    /** The project's number. */
    public int projectNumber() {
        return projectNumber;
    }

    /** The project's node id. */
    public String projectId() {
        return projectId;
    }

    /** The time a change takes now, by the board's clock. */
    public Instant now() {
        return clock.instant();
    }

    /** The board's clock. */
    Clock clock() {
        return clock;
    }

    /** Replaces the board's clock, so a test moves time on. */
    public void clock(Clock clock) {
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /** The rate limit's budgets of the requests answered from this board. */
    RateBudget budget() {
        return budget;
    }

    /** A new number for an id, unique on this board. */
    long next() {
        return ++sequence;
    }

    /** A node id of the kind given, such as {@code I} or {@code PVTI}, for a database id. */
    static String nodeId(String kind, long databaseId) {
        return kind + "_fake" + Long.toString(databaseId, 36);
    }

    /** The repository of an owner and name, ignoring case as GitHub does, or null. */
    @Nullable Repo repo(String owner, String name) {
        for (Repo repo : repos.values())
            if (repo.owner.equalsIgnoreCase(owner) && repo.name.equalsIgnoreCase(name)) return repo;
        return null;
    }

    /** The item of an issue, or null when the issue is not on the board. */
    @Nullable Item itemOf(String issueId) {
        for (Item item : items) if (issueId.equals(item.contentId)) return item;
        return null;
    }

    /** Marks the project as changed now, as GitHub moves its {@code updatedAt}. */
    void touch() {
        projectUpdatedAt = now();
    }

    /** A project field. */
    static final class Field {
        final String id;
        final long databaseId;
        final String name;

        /** GitHub's data type: {@code SINGLE_SELECT}, {@code TEXT}, {@code NUMBER} or another. */
        final String dataType;

        final List<Option> options = new ArrayList<>();

        Field(String id, long databaseId, String name, String dataType) {
            this.id = id;
            this.databaseId = databaseId;
            this.name = name;
            this.dataType = dataType;
        }
    }

    /** A single-select field's option. */
    record Option(String id, String name, String color, String description) {}

    /** A repository with its labels. */
    static final class Repo {
        final String id;
        final long databaseId;
        final String owner;
        final String name;
        final Map<String, Label> labels = new LinkedHashMap<>();
        int lastNumber;

        Repo(String id, long databaseId, String owner, String name) {
            this.id = id;
            this.databaseId = databaseId;
            this.owner = owner;
            this.name = name;
        }

        String fullName() {
            return owner + "/" + name;
        }
    }

    /** A label of a repository. */
    static final class Label {
        final String id;
        final long databaseId;
        String name;
        String color;
        @Nullable String description;

        Label(String id, long databaseId, String name, String color, @Nullable String description) {
            this.id = id;
            this.databaseId = databaseId;
            this.name = name;
            this.color = color;
            this.description = description;
        }
    }

    /** An issue of a repository. */
    static final class Issue {
        final String id;
        final long databaseId;
        final int number;
        final Repo repo;
        String title;
        String body;
        boolean open = true;
        @Nullable String stateReason;
        final Instant createdAt;
        Instant updatedAt;
        @Nullable Instant closedAt;
        @Nullable String author;
        String authorAssociation = "MEMBER";
        @Nullable String issueType;
        final List<String> assignees = new ArrayList<>();

        /** The labels' node ids, in the order set. */
        final List<String> labels = new ArrayList<>();

        @Nullable String parentId;

        /** The sub-issues' node ids, in their order. */
        final List<String> subIssues = new ArrayList<>();

        /** The node ids of the issues this one is blocked by. */
        final List<String> blockedBy = new ArrayList<>();

        final List<Comment> comments = new ArrayList<>();

        Issue(
                String id,
                long databaseId,
                int number,
                Repo repo,
                String title,
                String body,
                Instant at) {
            this.id = id;
            this.databaseId = databaseId;
            this.number = number;
            this.repo = repo;
            this.title = title;
            this.body = body;
            this.createdAt = at;
            this.updatedAt = at;
        }
    }

    /** A comment of an issue. */
    record Comment(String id, long databaseId, String author, String body, Instant createdAt) {}

    /** An item of the project: an issue on the board, or a draft. */
    static final class Item {
        final String id;
        final long databaseId;

        /** The issue's node id, or null for a draft. */
        final @Nullable String contentId;

        boolean archived;
        Instant updatedAt;

        /** The field values by field id. */
        final Map<String, Value> values = new LinkedHashMap<>();

        Item(String id, long databaseId, @Nullable String contentId, Instant at) {
            this.id = id;
            this.databaseId = databaseId;
            this.contentId = contentId;
            this.updatedAt = at;
        }
    }

    /**
     * A field value of an item: a single-select option's id, a text or a number, and when it was
     * set.
     */
    record Value(
            @Nullable String optionId,
            @Nullable String text,
            @Nullable Double number,
            Instant updatedAt) {}
}
