package org.fuin.porelo.forge.github.fake;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.SplittableRandom;

/**
 * Makes a board of a shape from a seed: the same shape and seed always make the same board, ids,
 * numbers, texts and order included.
 */
public final class BoardGenerator {
    private static final long YEAR_SECONDS = 365L * 24 * 3600;
    private static final int LOGINS = 8;
    private static final int DRAFT = -1;

    private static final String[] WORDS = {
        "board",
        "item",
        "issue",
        "field",
        "value",
        "status",
        "change",
        "read",
        "write",
        "page",
        "cursor",
        "label",
        "story",
        "task",
        "parent",
        "child",
        "blocked",
        "open",
        "closed",
        "repo",
        "client",
        "server",
        "answer",
        "request",
        "limit",
        "cost",
        "order",
        "rank",
        "build",
        "test",
        "check",
        "release",
        "module",
        "record",
        "token",
        "time",
        "plan",
        "round",
        "review",
        "merge",
        "branch",
        "commit",
        "draft",
        "comment",
        "author",
        "assignee",
        "number",
        "text",
        "option",
        "column",
        "view",
        "filter",
        "query",
        "update",
        "create",
        "delete",
        "move",
        "sort",
        "group",
        "milestone",
        "estimate",
        "size",
        "share",
        "list"
    };

    private static final String[] STATUS_NAMES = {
        "Backlog", "Ready", "In progress", "In review", "Blocked", "Done", "Dropped"
    };

    private static final String[] COLORS = {
        "GRAY", "BLUE", "GREEN", "YELLOW", "ORANGE", "RED", "PINK", "PURPLE"
    };

    private static final String[] LABEL_NAMES = {
        "bug",
        "enhancement",
        "documentation",
        "question",
        "good first issue",
        "help wanted",
        "invalid",
        "wontfix",
        "duplicate",
        "security",
        "performance",
        "accessibility"
    };

    private static final String[] ISSUE_TYPES = {"Task", "Bug", "Feature"};

    private BoardGenerator() {}

    /**
     * A board of the organization's project, of the shape given, with the fields named, made from
     * the seed: the shape's counts of status options and extra fields give way to the fields given.
     * Their first single-select field named {@code Status} is the board's status; the others are
     * filled on about half the items, each single-select with one of its options.
     */
    public static Board generate(
            String org,
            int projectNumber,
            BoardShape shape,
            long seed,
            Clock clock,
            List<FieldSpec> fields) {
        List<FieldSpec> ordered = new ArrayList<>();
        java.util.Set<String> names = new java.util.HashSet<>();
        for (FieldSpec field : fields) {
            if (!names.add(field.name()))
                throw new IllegalArgumentException("Expected each field once: " + field.name());
            // The status goes first, where the generator places every item by it.
            if (ordered.isEmpty() && isStatus(field)) ordered.add(field);
        }
        if (ordered.isEmpty())
            throw new IllegalArgumentException("Expected a single-select field named Status");
        for (FieldSpec field : fields) if (field != ordered.getFirst()) ordered.add(field);
        return generate(org, projectNumber, shape, seed, clock, ordered, fields);
    }

    /**
     * The board {@link #generate(String, int, BoardShape, long, Clock, List)} makes, with the
     * planning's stories beside its issues: each a new open issue of the story type in the first
     * repository, numbered after its last, an item appended to the board with the story statuses in
     * turn, and the repository's other open issues on the board dealt out to the stories in turn as
     * their sub-issues, leaving a parent they had; refused when that repository holds no such
     * issue. The shape's issues are the same as without a planning; the stories come from a random
     * stream of their own.
     */
    public static Board generate(
            String org,
            int projectNumber,
            BoardShape shape,
            long seed,
            Clock clock,
            List<FieldSpec> fields,
            Planning planning) {
        Board board = generate(org, projectNumber, shape, seed, clock, fields);
        Board.Field status = null;
        for (Board.Field field : board.fields)
            if (status == null
                    && field.name.equals("Status")
                    && field.dataType.equals("SINGLE_SELECT")) status = field;
        if (status == null)
            throw new IllegalArgumentException("Expected a single-select field named Status");
        List<String> optionIds = new ArrayList<>();
        for (String name : planning.storyStatuses()) {
            String found = null;
            for (Board.Option option : status.options)
                if (option.name().equals(name)) found = option.id();
            if (found == null)
                throw new IllegalArgumentException("Expected an option of Status: " + name);
            optionIds.add(found);
        }
        stories(board, shape, planning, status, optionIds, new SplittableRandom(~seed));
        return board;
    }

    private static void stories(
            Board board,
            BoardShape shape,
            Planning planning,
            Board.Field status,
            List<String> optionIds,
            SplittableRandom random) {
        Board.Repo repo = board.repos.values().iterator().next();
        Instant now = board.projectUpdatedAt;
        Instant latest = Instant.EPOCH;
        for (Board.Issue issue : board.issues.values())
            if (issue.createdAt.isAfter(latest)) latest = issue.createdAt;
        // The repository's open issues on the board before the stories join it, in the board's
        // order.
        List<Board.Issue> children = new ArrayList<>();
        for (Board.Item item : board.items) {
            Board.Issue issue = item.contentId == null ? null : board.issues.get(item.contentId);
            if (issue != null && issue.repo == repo && issue.open) children.add(issue);
        }
        if (children.isEmpty())
            throw new IllegalArgumentException(
                    "Expected an open issue of "
                            + repo.fullName()
                            + " on the board for the stories");
        List<Board.Issue> stories = new ArrayList<>(planning.stories());
        for (int index = 0; index < planning.stories(); index++) {
            Instant createdAt = latest.plusSeconds(index + 1L);
            if (createdAt.isAfter(now)) createdAt = now;
            long id = board.next();
            Board.Issue story =
                    new Board.Issue(
                            Board.nodeId("I", id),
                            id,
                            ++repo.lastNumber,
                            repo,
                            title(random, shape.titleBytes()),
                            words(random, 0, bodyBytes(random, shape)),
                            createdAt);
            story.author = login(random);
            story.issueType = planning.storyType();
            board.issues.put(story.id, story);
            stories.add(story);
            long itemId = board.next();
            Board.Item item =
                    new Board.Item(Board.nodeId("PVTI", itemId), itemId, story.id, createdAt);
            item.values.put(
                    status.id,
                    new Board.Value(
                            optionIds.get(index % optionIds.size()), null, null, createdAt));
            board.items.add(item);
        }
        for (int index = 0; index < children.size(); index++) {
            Board.Issue child = children.get(index);
            Board.Issue story = stories.get(index % stories.size());
            if (child.parentId != null) {
                Board.Issue old = board.issues.get(child.parentId);
                if (old != null) old.subIssues.remove(child.id);
            }
            child.parentId = story.id;
            story.subIssues.add(child.id);
        }
    }

    private static boolean isStatus(FieldSpec field) {
        return field.name().equals("Status") && field.dataType().equals("SINGLE_SELECT");
    }

    /** A board of the organization's project, of the shape given, made from the seed. */
    public static Board generate(
            String org, int projectNumber, BoardShape shape, long seed, Clock clock) {
        List<FieldSpec> fields = new ArrayList<>();
        List<String> options = new ArrayList<>();
        for (int index = 0; index < shape.statusOptions(); index++)
            options.add(
                    index < STATUS_NAMES.length ? STATUS_NAMES[index] : "Status " + (index + 1));
        fields.add(new FieldSpec("Status", "SINGLE_SELECT", options));
        for (int index = 0; index < shape.extraFields(); index++)
            fields.add(
                    index % 2 == 0
                            ? FieldSpec.text("Text " + (index / 2 + 1))
                            : FieldSpec.number("Number " + (index / 2 + 1)));
        return generate(org, projectNumber, shape, seed, clock, fields, fields);
    }

    // The board with its fields in the board's order, the status first, and their order as
    // asked, which the project answers.
    private static Board generate(
            String org,
            int projectNumber,
            BoardShape shape,
            long seed,
            Clock clock,
            List<FieldSpec> ordered,
            List<FieldSpec> asked) {
        SplittableRandom random = new SplittableRandom(seed);
        Board board = new Board(org, projectNumber, clock);
        Instant now = clock.instant().truncatedTo(ChronoUnit.SECONDS);
        board.projectUpdatedAt = now;
        fields(board, ordered, random);
        List<Board.Repo> repos = repositories(board, shape, random);
        List<Board.Issue> issues = issues(board, shape, random, repos, now);
        subIssues(shape, random, issues);
        blockers(shape, random, issues);
        items(board, shape, random, issues, now);
        // The project answers its fields in the order asked; the status stays found by name.
        List<Board.Field> answered = new ArrayList<>();
        for (FieldSpec field : asked)
            for (Board.Field made : board.fields)
                if (made.name.equals(field.name())) answered.add(made);
        board.fields.clear();
        board.fields.addAll(answered);
        return board;
    }

    private static void fields(Board board, List<FieldSpec> fields, SplittableRandom random) {
        for (FieldSpec spec : fields) {
            long id = board.next();
            boolean select = spec.dataType().equals("SINGLE_SELECT");
            Board.Field field =
                    new Board.Field(
                            Board.nodeId(select ? "PVTSSF" : "PVTF", id),
                            id,
                            spec.name(),
                            spec.dataType());
            for (int index = 0; index < spec.options().size(); index++)
                field.options.add(
                        new Board.Option(
                                String.format("%08x", random.nextInt()),
                                spec.options().get(index),
                                COLORS[index % COLORS.length],
                                words(random, 4, 30)));
            board.fields.add(field);
        }
    }

    private static List<Board.Repo> repositories(
            Board board, BoardShape shape, SplittableRandom random) {
        List<Board.Repo> repos = new ArrayList<>();
        for (int index = 1; index <= shape.repositories(); index++) {
            long id = board.next();
            Board.Repo repo =
                    new Board.Repo(
                            Board.nodeId("R", id),
                            id,
                            board.org(),
                            String.format("repo-%02d", index));
            for (int label = 0; label < shape.labelsPerRepository(); label++) {
                long labelId = board.next();
                String name =
                        label < LABEL_NAMES.length
                                ? LABEL_NAMES[label]
                                : "area-" + WORDS[label % WORDS.length] + "-" + label;
                Board.Label created =
                        new Board.Label(
                                Board.nodeId("LA", labelId),
                                labelId,
                                name,
                                String.format("%06x", random.nextInt(0x1000000)),
                                random.nextInt(4) == 0 ? null : words(random, 4, 40));
                repo.labels.put(created.id, created);
            }
            board.repos.put(repo.fullName(), repo);
            repos.add(repo);
        }
        return repos;
    }

    private static List<Board.Issue> issues(
            Board board,
            BoardShape shape,
            SplittableRandom random,
            List<Board.Repo> repos,
            Instant now) {
        // At the shape's bounds at most 1,200,000, and no product below grows past an int.
        int count = shape.items() - shape.drafts() + shape.issuesOffBoard();
        long[] created = new long[count];
        for (int index = 0; index < count; index++)
            created[index] = now.getEpochSecond() - random.nextLong(YEAR_SECONDS);
        // Numbers grow with time in each repository, as GitHub gives them.
        Arrays.sort(created);
        List<Board.Issue> issues = new ArrayList<>(count);
        for (long seconds : created) {
            Board.Repo repo = repos.get(random.nextInt(repos.size()));
            Instant createdAt = Instant.ofEpochSecond(seconds);
            long id = board.next();
            Board.Issue issue =
                    new Board.Issue(
                            Board.nodeId("I", id),
                            id,
                            ++repo.lastNumber,
                            repo,
                            title(random, shape.titleBytes()),
                            words(random, 0, bodyBytes(random, shape)),
                            createdAt);
            issue.updatedAt = between(random, createdAt, now);
            issue.author = login(random);
            if (random.nextInt(3) == 0)
                issue.issueType = ISSUE_TYPES[random.nextInt(ISSUE_TYPES.length)];
            if (random.nextDouble() < shape.closedShare()) {
                issue.open = false;
                issue.stateReason = random.nextInt(5) == 0 ? "NOT_PLANNED" : "COMPLETED";
                issue.closedAt = issue.updatedAt;
            }
            int assignees = random.nextInt(3);
            for (int index = 0; index < assignees; index++) {
                String login = login(random);
                if (!issue.assignees.contains(login)) issue.assignees.add(login);
            }
            labels(random, shape, repo, issue);
            comments(board, random, shape, issue);
            board.issues.put(issue.id, issue);
            issues.add(issue);
        }
        return issues;
    }

    private static void labels(
            SplittableRandom random, BoardShape shape, Board.Repo repo, Board.Issue issue) {
        List<Board.Label> labels = new ArrayList<>(repo.labels.values());
        int wanted = Math.min(labels.size(), around(random, shape.labelsPerIssue()));
        for (int index = 0; index < wanted; index++) {
            Board.Label label = labels.get(random.nextInt(labels.size()));
            if (!issue.labels.contains(label.id)) issue.labels.add(label.id);
        }
    }

    private static void comments(
            Board board, SplittableRandom random, BoardShape shape, Board.Issue issue) {
        int count = around(random, shape.commentsPerIssue());
        List<Instant> times = new ArrayList<>(count);
        for (int index = 0; index < count; index++)
            times.add(between(random, issue.createdAt, issue.updatedAt));
        Collections.sort(times);
        for (Instant at : times) {
            long id = board.next();
            issue.comments.add(
                    new Board.Comment(
                            Board.nodeId("IC", id),
                            id,
                            login(random),
                            words(random, 10, 20 + random.nextInt(400)),
                            at));
        }
    }

    private static void subIssues(
            BoardShape shape, SplittableRandom random, List<Board.Issue> issues) {
        List<Board.Issue> order = shuffled(random, issues);
        int stories = Math.min(shape.stories(), order.size());
        // Sub-issues come only from issues that are no story, so no tree holds a cycle.
        int next = stories;
        for (int story = 0; story < stories && next < order.size(); story++) {
            Board.Issue parent = order.get(story);
            int count = Math.max(1, around(random, shape.subIssuesPerStory()));
            for (int index = 0; index < count && next < order.size(); index++) {
                Board.Issue child = order.get(next++);
                child.parentId = parent.id;
                parent.subIssues.add(child.id);
            }
        }
    }

    private static void blockers(
            BoardShape shape, SplittableRandom random, List<Board.Issue> issues) {
        if (issues.size() < 2) return;
        for (Board.Issue issue : issues) {
            if (random.nextDouble() >= shape.blockedShare()) continue;
            int count = random.nextInt(4) == 0 ? 2 : 1;
            for (int index = 0; index < count; index++) {
                Board.Issue blocker = issues.get(random.nextInt(issues.size()));
                if (blocker != issue && !issue.blockedBy.contains(blocker.id))
                    issue.blockedBy.add(blocker.id);
            }
        }
    }

    private static void items(
            Board board,
            BoardShape shape,
            SplittableRandom random,
            List<Board.Issue> issues,
            Instant now) {
        List<Board.Issue> order = shuffled(random, issues);
        List<Board.Issue> onBoard =
                order.subList(Math.min(shape.issuesOffBoard(), order.size()), order.size());
        List<Integer> places = new ArrayList<>(onBoard.size() + shape.drafts());
        for (int index = 0; index < onBoard.size(); index++) places.add(index);
        for (int draft = 0; draft < shape.drafts(); draft++) places.add(DRAFT);
        places = shuffled(random, places);
        Board.Field status = board.fields.getFirst();
        Instant yearAgo = now.minusSeconds(YEAR_SECONDS);
        for (int place : places) {
            Board.Issue issue = place == DRAFT ? null : onBoard.get(place);
            long id = board.next();
            Instant from = issue != null ? issue.createdAt : between(random, yearAgo, now);
            Board.Item item =
                    new Board.Item(
                            Board.nodeId("PVTI", id), id, issue == null ? null : issue.id, from);
            Instant last = from;
            if (random.nextInt(10) != 0) {
                Board.Option option = status.options.get(random.nextInt(status.options.size()));
                Instant at = between(random, from, now);
                item.values.put(status.id, new Board.Value(option.id(), null, null, at));
                if (at.isAfter(last)) last = at;
            }
            for (Board.Field field : board.fields.subList(1, board.fields.size())) {
                if (random.nextBoolean()) continue;
                Instant at = between(random, from, now);
                Board.Value value =
                        switch (field.dataType) {
                            case "TEXT" -> new Board.Value(null, words(random, 1, 20), null, at);
                            case "SINGLE_SELECT" ->
                                    new Board.Value(
                                            field.options
                                                    .get(random.nextInt(field.options.size()))
                                                    .id(),
                                            null,
                                            null,
                                            at);
                            default ->
                                    new Board.Value(
                                            null, null, (double) random.nextInt(1, 1000), at);
                        };
                item.values.put(field.id, value);
                if (at.isAfter(last)) last = at;
            }
            item.updatedAt = last;
            board.items.add(item);
        }
    }

    /** A count around a mean: uniform from 0 to twice the mean, so the mean holds. */
    private static int around(SplittableRandom random, double mean) {
        if (mean <= 0) return 0;
        return (int) Math.floor(random.nextDouble() * 2 * mean + 0.5);
    }

    /** A body's size, drawn so its 50th, 90th and 99th percentiles fall where the shape says. */
    private static int bodyBytes(SplittableRandom random, BoardShape shape) {
        int p50 = shape.bodyBytes().getOrDefault(50, 1000);
        int p90 = Math.max(p50, shape.bodyBytes().getOrDefault(90, p50));
        int p99 = Math.max(p90, shape.bodyBytes().getOrDefault(99, p90));
        double share = random.nextDouble();
        double size;
        if (share < 0.5) size = p50 * share / 0.5;
        else if (share < 0.9) size = p50 + (p90 - p50) * (share - 0.5) / 0.4;
        else if (share < 0.99) size = p90 + (p99 - p90) * (share - 0.9) / 0.09;
        else size = p99 + p99 * (share - 0.99) / 0.01;
        return (int) size;
    }

    private static String title(SplittableRandom random, int meanBytes) {
        int bytes = Math.max(8, (int) (meanBytes * (0.5 + random.nextDouble())));
        String words = words(random, 8, bytes);
        return Character.toUpperCase(words.charAt(0)) + words.substring(1);
    }

    /** Words of ASCII letters to about the size given, never shorter than the least asked. */
    static String words(SplittableRandom random, int least, int bytes) {
        int target = Math.max(least, bytes);
        StringBuilder text = new StringBuilder(target + 12);
        while (text.length() < target) {
            if (!text.isEmpty()) text.append(random.nextInt(12) == 0 ? ".\n" : " ");
            text.append(WORDS[random.nextInt(WORDS.length)]);
        }
        return text.toString();
    }

    private static String login(SplittableRandom random) {
        return String.format("user-%02d", random.nextInt(LOGINS) + 1);
    }

    private static Instant between(SplittableRandom random, Instant from, Instant to) {
        long span = Math.max(0, to.getEpochSecond() - from.getEpochSecond());
        return Instant.ofEpochSecond(from.getEpochSecond() + random.nextLong(span + 1));
    }

    private static <T> List<T> shuffled(SplittableRandom random, List<T> list) {
        List<T> copy = new ArrayList<>(list);
        for (int index = copy.size() - 1; index > 0; index--)
            Collections.swap(copy, index, random.nextInt(index + 1));
        return copy;
    }
}
