package org.fuin.porelo.forge.github.fake;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.fuin.porelo.forge.github.Conditional;
import org.fuin.porelo.forge.github.CursorPage;
import org.fuin.porelo.forge.github.Exchange;
import org.fuin.porelo.forge.github.GitHubClient;
import org.fuin.porelo.forge.github.GitHubException;
import org.fuin.porelo.forge.github.GitHubGraphQl;
import org.fuin.porelo.forge.github.GitHubGraphQl.BoardIssue;
import org.fuin.porelo.forge.github.GitHubGraphQl.IssueComment;
import org.fuin.porelo.forge.github.GitHubGraphQl.IssueNumber;
import org.fuin.porelo.forge.github.GitHubGraphQl.ProjectField;
import org.fuin.porelo.forge.github.GitHubGraphQl.ProjectFields;
import org.fuin.porelo.forge.github.GitHubGraphQl.ProjectItem;
import org.fuin.porelo.forge.github.GitHubGraphQl.ProjectItems;
import org.fuin.porelo.forge.github.Page;
import org.fuin.porelo.forge.github.ProjectItemSummary;
import org.fuin.porelo.forge.github.Strictness;
import org.fuin.porelo.forge.github.model.Issue;
import org.fuin.porelo.forge.github.model.Label;
import org.fuin.porelo.forge.http.Http;
import org.fuin.porelo.forge.http.HttpObserver;
import org.fuin.porelo.forge.http.Retry;
import org.jspecify.annotations.Nullable;

/**
 * Reads a real organization project once, through the real client and with read calls only, and
 * writes what a generated board must match: {@code shape.json}, a {@link BoardShape} of counts and
 * distributions, and {@code times.json}, GitHub's times by request kind. Neither file holds a
 * title, body, login, label, repository name or id, so the output may be kept where the board's
 * content may not.
 *
 * <p>Run as {@code Recorder --org <login> --project <number> --out <directory>}, the token as the
 * first line of standard input: an argument would show in the process list. The directory must not
 * lie in a git checkout, where it could be committed, and must be new or empty; it and its files
 * are made readable by their owner alone.
 */
public final class Recorder {
    /** The API the recorder reads when run from the command line. */
    public static final URI GITHUB = URI.create("https://api.github.com/");

    /** How many items a page of the board asks for before GitHub makes it smaller. */
    static final int PAGE = 100;

    /** How many issues are read by number in one query, to time that query. */
    static final int ISSUE_READS = 100;

    /** How many issues' comments are read, to time that query and count comments. */
    static final int COMMENT_READS = 20;

    static final String SHAPE = "shape.json";
    static final String TIMES = "times.json";

    private static final Set<PosixFilePermission> OWNER_DIRECTORY =
            PosixFilePermissions.fromString("rwx------");
    private static final Set<PosixFilePermission> OWNER_FILE =
            PosixFilePermissions.fromString("rw-------");
    private static final Set<String> EXTRA_TYPES =
            Set.of("SINGLE_SELECT", "TEXT", "NUMBER", "DATE", "ITERATION");
    private static final ObjectMapper JSON =
            new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

    private final GitHubClient rest;
    private final GitHubGraphQl graphQl;
    private final Map<String, List<Exchange>> timed = new TreeMap<>();

    /** What the next answers are counted as: the call made, never the path with its names. */
    private String kind = "unlabeled";

    /**
     * A recorder that reads through the given transport.
     *
     * @param base the API's base, {@link #GITHUB} for github.com
     * @param http a transport that follows no redirects
     */
    public Recorder(URI base, HttpClient http, Strictness strictness) {
        rest =
                new GitHubClient(base, new Http(http, HttpObserver.NONE), strictness)
                        .withRetry(Retry.NONE)
                        .withListener(this::told);
        graphQl =
                new GitHubGraphQl(base, new Http(http, HttpObserver.NONE), strictness)
                        .withRetry(Retry.NONE)
                        .withListener(this::told);
    }

    /** Reads the board named by the arguments and exits non-zero on any failure, saying why. */
    public static void main(String[] args) {
        HttpClient http =
                HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        int status = run(args, System.in, System.err, GITHUB, http, Strictness.LENIENT);
        if (status != 0) System.exit(status);
    }

    /**
     * Runs as {@link #main} does, against the API and transport given.
     *
     * @return 0 when both files are written, 2 for unusable arguments or input, 1 for a failed read
     */
    static int run(
            String[] args,
            InputStream in,
            PrintStream err,
            URI base,
            HttpClient http,
            Strictness strictness) {
        Map<String, String> options;
        try {
            options = options(args);
        } catch (IllegalArgumentException wrong) {
            err.println(wrong.getMessage());
            err.println(
                    "Usage: Recorder --org <login> --project <number> --out <directory> < token");
            return 2;
        }
        int project;
        try {
            project = Integer.parseInt(required(options, "--project"));
        } catch (NumberFormatException wrong) {
            err.println("Expected a project number");
            return 2;
        }
        String token;
        try {
            token = token(in);
        } catch (IOException | IllegalArgumentException refused) {
            err.println(refused.getMessage());
            return 2;
        }
        Path out;
        try {
            out = prepare(Path.of(required(options, "--out")));
        } catch (IOException | IllegalArgumentException refused) {
            err.println("Refused the output directory: " + refused.getMessage());
            return 2;
        }
        try {
            new Recorder(base, http, strictness)
                    .record(token, required(options, "--org"), project, out);
            err.println("Wrote " + out.resolve(SHAPE) + " and " + out.resolve(TIMES));
            return 0;
        } catch (IOException | RuntimeException failed) {
            String message = String.valueOf(failed.getMessage());
            // A failure's message is shown, so the token is taken out in case it ever names it.
            err.println(
                    "Failed: "
                            + failed.getClass().getSimpleName()
                            + ": "
                            + message.replace(token, "[token]"));
            if (failed instanceof GitHubException)
                new Diagnosis(base, http).print(token, required(options, "--org"), project, err);
            return 1;
        }
    }

    private static String required(Map<String, String> options, String name) {
        return java.util.Objects.requireNonNull(options.get(name), name);
    }

    private static Map<String, String> options(String[] args) {
        Map<String, String> options = new HashMap<>();
        Set<String> known = Set.of("--org", "--project", "--out");
        for (int index = 0; index < args.length; index += 2) {
            String name = args[index];
            if (!known.contains(name)) throw new IllegalArgumentException("Unknown option " + name);
            // An option where a value belongs is a value forgotten, never an organization named so.
            if (index + 1 >= args.length
                    || args[index + 1].isBlank()
                    || args[index + 1].startsWith("--"))
                throw new IllegalArgumentException("Expected a value for " + name);
            if (options.put(name, args[index + 1]) != null)
                throw new IllegalArgumentException("Given twice: " + name);
        }
        for (String name : known)
            if (!options.containsKey(name)) throw new IllegalArgumentException("Missing " + name);
        return options;
    }

    /** The token, the first line of the input, which must hold one. */
    static String token(InputStream in) throws IOException {
        var reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
        String line = reader.readLine();
        if (line == null || line.strip().isEmpty())
            throw new IllegalArgumentException("Expected the token as the first line of input");
        return line.strip();
    }

    /**
     * Makes the output directory owner-only, creating it if it is missing; refuses one inside a git
     * checkout, where its files could be committed, and one that holds anything, whose files could
     * be mistaken for this run's.
     *
     * @return the directory's absolute path
     */
    static Path prepare(Path directory) throws IOException {
        Path out = directory.toAbsolutePath().normalize();
        @Nullable Path existing = out;
        while (existing != null && !Files.exists(existing)) existing = existing.getParent();
        if (existing != null) {
            refuseCheckout(existing.toRealPath());
        }
        refuseCheckout(out);
        if (Files.exists(out)) {
            if (!Files.isDirectory(out))
                throw new IllegalArgumentException("Not a directory: " + out);
            try (var entries = Files.list(out)) {
                if (entries.findAny().isPresent())
                    throw new IllegalArgumentException("Not empty: " + out);
            }
        } else {
            @Nullable Path parent = out.getParent();
            if (parent != null) Files.createDirectories(parent);
            Files.createDirectory(out, PosixFilePermissions.asFileAttribute(OWNER_DIRECTORY));
        }
        Files.setPosixFilePermissions(out, OWNER_DIRECTORY);
        return out;
    }

    private static void refuseCheckout(Path path) {
        for (@Nullable Path at = path; at != null; at = at.getParent()) {
            if (Files.exists(at.resolve(".git")))
                throw new IllegalArgumentException("Inside a git checkout: " + at);
        }
    }

    /**
     * Reads the board and writes {@value #SHAPE} and {@value #TIMES} into a directory {@link
     * #prepare} made.
     */
    void record(String token, String org, int project, Path out) throws IOException {
        BoardShape shape = read(token, org, project);
        Path shapeFile = ownerOnly(out.resolve(SHAPE));
        Shapes.write(shape, shapeFile);
        Path timesFile = ownerOnly(out.resolve(TIMES));
        try (var stream = Files.newOutputStream(timesFile, StandardOpenOption.WRITE)) {
            JSON.writeValue(stream, times());
        }
    }

    private static Path ownerOnly(Path file) throws IOException {
        Files.createFile(file, PosixFilePermissions.asFileAttribute(OWNER_FILE));
        Files.setPosixFilePermissions(file, OWNER_FILE);
        return file;
    }

    /** Reads the board through every call the fake must answer, and takes its shape. */
    BoardShape read(String token, String org, int project) {
        List<ProjectField> fields = new ArrayList<>();
        @Nullable String projectId = null;
        @Nullable String after = null;
        kind = "GraphQL ProjectFields";
        do {
            ProjectFields page = graphQl.projectFields(token, org, project, after);
            projectId = page.id();
            fields.addAll(page.fields());
            after = page.pageInfo().hasNextPage() ? page.pageInfo().endCursor() : null;
        } while (after != null);

        List<ProjectItem> items = items(token, org, project);

        kind = "GraphQL ProjectItemStamps";
        after = null;
        do {
            var page = graphQl.projectItemStamps(token, org, project, after, PAGE, null, true);
            after = page.pageInfo().hasNextPage() ? page.pageInfo().endCursor() : null;
        } while (after != null);

        kind = "GET /orgs/{org}/projectsV2/{number}/items";
        Conditional<CursorPage<ProjectItemSummary>> first =
                rest.projectItemsIfChanged(token, org, project, null, PAGE, null);
        rest.projectItemsIfChanged(token, org, project, null, PAGE, first.etag());

        Map<String, BoardIssue> issues = new LinkedHashMap<>();
        int drafts = 0;
        for (ProjectItem item : items) {
            BoardIssue issue = item.issue();
            if (issue == null) drafts++;
            else issues.putIfAbsent(issue.id(), issue);
        }
        Set<String> repositories = new LinkedHashSet<>();
        for (BoardIssue issue : issues.values()) repositories.add(issue.repository());

        int offBoard = 0;
        List<Integer> labelCounts = new ArrayList<>();
        for (String repository : repositories) {
            String[] parts = repository.split("/", 2);
            kind = "GET /repos/{owner}/{repo}/issues";
            Conditional<Page<Issue>> listed =
                    rest.issuesIfChanged(
                            token, parts[0], parts[1], "all", null, null, 1, PAGE, null);
            rest.issuesIfChanged(
                    token, parts[0], parts[1], "all", null, null, 1, PAGE, listed.etag());
            Page<Issue> page = listed.value();
            if (page != null) {
                for (Issue listedIssue : page.items()) {
                    if (listedIssue.pullRequest() == null
                            && !issues.containsKey(listedIssue.nodeId())) offBoard++;
                }
            }
            labelCounts.add(labels(token, parts[0], parts[1]));
        }

        List<BoardIssue> sample = new ArrayList<>(issues.values());
        if (!sample.isEmpty()) {
            kind = "GraphQL IssueBoardByNumber";
            List<IssueNumber> numbers = new ArrayList<>();
            for (BoardIssue issue : sample.subList(0, Math.min(ISSUE_READS, sample.size()))) {
                String[] parts = issue.repository().split("/", 2);
                numbers.add(new IssueNumber(parts[0], parts[1], issue.number()));
            }
            graphQl.issueBoardByNumber(token, numbers, java.util.Objects.requireNonNull(projectId));
        }

        double commentsPerIssue = 0;
        if (!sample.isEmpty()) {
            kind = "GraphQL IssueComments";
            List<String> ids = new ArrayList<>();
            for (BoardIssue issue : sample.subList(0, Math.min(COMMENT_READS, sample.size())))
                ids.add(issue.id());
            Map<String, List<IssueComment>> comments = graphQl.issueComments(token, ids);
            int count = 0;
            for (List<IssueComment> list : comments.values()) count += list.size();
            commentsPerIssue = comments.isEmpty() ? 0 : (double) count / comments.size();
        }
        kind = "unlabeled";
        return shape(fields, items.size(), drafts, issues, labelCounts, offBoard, commentsPerIssue);
    }

    /**
     * Reads every item of the board; a page GitHub ends for the resources it used is asked again at
     * half its size, as a caller of the client must.
     */
    private List<ProjectItem> items(String token, String org, int project) {
        List<ProjectItem> items = new ArrayList<>();
        @Nullable String after = null;
        int size = PAGE;
        kind = "GraphQL ProjectItems";
        while (true) {
            ProjectItems page;
            try {
                page = graphQl.projectItems(token, org, project, after, size);
            } catch (GitHubException failure) {
                if (!failure.resourceLimited() || size == 1) throw failure;
                size = Math.max(1, size / 2);
                continue;
            }
            items.addAll(page.items());
            if (!page.pageInfo().hasNextPage()) return items;
            after = page.pageInfo().endCursor();
            if (after == null) return items;
        }
    }

    /** How many labels a repository has, read 100 a page. */
    private int labels(String token, String owner, String repo) {
        kind = "GET /repos/{owner}/{repo}/labels";
        int count = 0;
        for (int page = 1; ; page++) {
            Page<Label> labels = rest.labels(token, owner, repo, page, PAGE);
            count += labels.items().size();
            if (!labels.more()) return count;
        }
    }

    private static BoardShape shape(
            List<ProjectField> fields,
            int items,
            int drafts,
            Map<String, BoardIssue> issues,
            List<Integer> labelCounts,
            int offBoard,
            double commentsPerIssue) {
        int statusOptions = -1;
        int extraFields = 0;
        for (ProjectField field : fields) {
            if (field.name().equals("Status") && field.dataType().equals("SINGLE_SELECT")) {
                statusOptions = field.options().size();
            } else if (EXTRA_TYPES.contains(field.dataType())) {
                extraFields++;
            }
        }
        if (statusOptions < 1)
            throw new IllegalStateException("The board has no single-select Status field");

        int closed = 0;
        int stories = 0;
        long subIssues = 0;
        int blocked = 0;
        long labels = 0;
        long titleBytes = 0;
        List<Integer> bodies = new ArrayList<>();
        for (BoardIssue issue : issues.values()) {
            if (issue.state().equals("CLOSED")) closed++;
            if (issue.subIssues().totalCount() > 0) {
                stories++;
                subIssues += issue.subIssues().totalCount();
            }
            if (issue.blockedBy().totalCount() > 0) blocked++;
            labels += issue.labelCount();
            titleBytes += bytes(issue.title());
            String body = issue.body();
            bodies.add(body == null ? 0 : bytes(body));
        }
        int count = issues.size();
        Collections.sort(bodies);
        Map<Integer, Integer> bodyBytes = new TreeMap<>();
        for (int percentile : new int[] {50, 90, 99})
            bodyBytes.put(percentile, bodies.isEmpty() ? 0 : percentile(bodies, percentile));
        long labelSum = 0;
        for (int labelCount : labelCounts) labelSum += labelCount;
        return new BoardShape(
                Math.max(1, labelCounts.size()),
                items,
                drafts,
                offBoard,
                share(closed, count),
                stories,
                stories == 0 ? 0 : (double) subIssues / stories,
                share(blocked, count),
                labelCounts.isEmpty() ? 0 : Math.round((float) labelSum / labelCounts.size()),
                count == 0 ? 0 : (double) labels / count,
                commentsPerIssue,
                bodyBytes,
                count == 0 ? 1 : (int) Math.max(1, Math.round((double) titleBytes / count)),
                statusOptions,
                extraFields);
    }

    private static double share(int part, int whole) {
        return whole == 0 ? 0 : (double) part / whole;
    }

    private static int bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8).length;
    }

    /** The nearest-rank percentile of sorted values. */
    static <T extends Comparable<T>> T percentile(List<T> sorted, int percentile) {
        int rank = (int) Math.ceil(percentile / 100.0 * sorted.size());
        return sorted.get(Math.max(0, rank - 1));
    }

    private void told(Exchange exchange) {
        // A 304 costs GitHub other work than a full answer, so it is timed as a kind of its own.
        String named = exchange.status() == 304 ? kind + " 304" : kind;
        timed.computeIfAbsent(named, ignored -> new ArrayList<>()).add(exchange);
    }

    /**
     * GitHub's times by request kind.
     *
     * @param count how many answers of the kind came
     * @param bytes their body bytes together
     * @param minMillis the fastest, from sending to the answer's end
     * @param medianMillis the median
     * @param p90Millis the 90th percentile
     * @param maxMillis the slowest
     */
    public record KindTimes(
            int count,
            long bytes,
            long minMillis,
            long medianMillis,
            long p90Millis,
            long maxMillis) {}

    /** The times of every kind answered so far. */
    Map<String, KindTimes> times() {
        Map<String, KindTimes> times = new TreeMap<>();
        for (var entry : timed.entrySet()) {
            List<Long> millis = new ArrayList<>();
            long bytes = 0;
            for (Exchange exchange : entry.getValue()) {
                millis.add(exchange.time().toMillis());
                bytes += exchange.bytes();
            }
            Collections.sort(millis);
            times.put(
                    entry.getKey(),
                    new KindTimes(
                            millis.size(),
                            bytes,
                            millis.getFirst(),
                            percentile(millis, 50),
                            percentile(millis, 90),
                            millis.getLast()));
        }
        return times;
    }
}
