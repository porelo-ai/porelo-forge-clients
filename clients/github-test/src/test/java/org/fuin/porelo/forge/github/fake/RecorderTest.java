package org.fuin.porelo.forge.github.fake;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.URI;
import java.net.http.HttpRequest;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.Flow;
import org.fuin.porelo.forge.github.Strictness;
import org.fuin.porelo.forge.github.replay.ReplayHttpClient;
import org.fuin.porelo.forge.github.replay.ReplayHttpClient.Answer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The recorder over GitHub's recorded answers: the shape it takes and what it never writes. */
class RecorderTest {
    private static final String TOKEN = "synthetic-recorder-token-0451";
    private static final URI BASE = URI.create("https://api.github.com/");
    private static final ObjectMapper JSON = new ObjectMapper();

    /** The recordings that answer the recorder's reads, in the order it reads. */
    private static final List<String> BEFORE_ISSUES =
            List.of(
                    "projectFields",
                    "projectItems",
                    "projectItemStamps",
                    "projectItemsIfChanged",
                    "projectItemsNotModified",
                    "issuesIfChanged",
                    "issuesNotModified",
                    "labels");

    /** Keys whose values name a kind of content, GitHub's vocabulary rather than the board's. */
    private static final Set<String> TYPE_KEYS = Set.of("__typename", "content_type", "data_type");

    @TempDir Path temp;

    /** Every answer the recorder reads of the recorded board, in order. */
    private static List<Answer> board() throws IOException {
        List<Answer> answers = new ArrayList<>();
        for (String name : BEFORE_ISSUES) answers.addAll(ReplayHttpClient.recorded(name));
        answers.add(issueBoard());
        answers.add(comments());
        return answers;
    }

    /**
     * The recorded read by number asked for more issues than the board holds; this answer holds the
     * board's two in the places the recorder asks them.
     */
    private static Answer issueBoard() throws IOException {
        Answer recorded = ReplayHttpClient.recorded("issueBoardByNumber").getFirst();
        ObjectNode body = (ObjectNode) JSON.readTree(recorded.body());
        ObjectNode data = (ObjectNode) body.path("data");
        JsonNode first = data.path("r0").path("i0");
        JsonNode second = data.path("r0").path("i2");
        assertThat(second.path("number").asInt())
                .as("the run's first two issues, which the board holds")
                .isEqualTo(first.path("number").asInt() + 1);
        ObjectNode repository = JSON.createObjectNode();
        repository.set("i0", first);
        repository.set("i1", second);
        data.remove(List.of("r1", "r2"));
        data.set("r0", repository);
        body.remove("errors");
        return new Answer(recorded.status(), recorded.headers(), JSON.writeValueAsString(body));
    }

    /** The recorded comments of the board's two issues, without the unknown id asked between. */
    private static Answer comments() throws IOException {
        Answer recorded = ReplayHttpClient.recorded("readIssueComments").getFirst();
        ObjectNode body = (ObjectNode) JSON.readTree(recorded.body());
        var nodes = (com.fasterxml.jackson.databind.node.ArrayNode) body.path("data").path("nodes");
        nodes.remove(1);
        body.remove("errors");
        return new Answer(recorded.status(), recorded.headers(), JSON.writeValueAsString(body));
    }

    private static ReplayHttpClient replay(List<Answer> answers) {
        var replay = new ReplayHttpClient();
        answers.forEach(replay::answer);
        return replay;
    }

    private int run(ReplayHttpClient replay, Path out, ByteArrayOutputStream err) {
        return Recorder.run(
                new String[] {"--org", "fixture-org", "--project", "284", "--out", out.toString()},
                new ByteArrayInputStream((TOKEN + "\n").getBytes(StandardCharsets.UTF_8)),
                new PrintStream(err, true, StandardCharsets.UTF_8),
                BASE,
                replay,
                Strictness.STRICT);
    }

    // Prevents a shape that miscounts the board it was read from, so a generated board would not
    // be the size or mix of the real one.
    @Test
    void theShapeCountsTheRecordedBoard() throws Exception {
        Path out = temp.resolve("out");
        var err = new ByteArrayOutputStream();

        assertThat(run(replay(board()), out, err)).as(err.toString()).isZero();

        BoardShape shape = Shapes.read(out.resolve(Recorder.SHAPE));
        assertThat(shape.repositories()).isEqualTo(1);
        assertThat(shape.items()).isEqualTo(2);
        assertThat(shape.drafts()).isZero();
        assertThat(shape.issuesOffBoard()).as("both listed issues are on the board").isZero();
        assertThat(shape.closedShare()).isZero();
        assertThat(shape.stories()).as("one issue has a sub-issue").isEqualTo(1);
        assertThat(shape.subIssuesPerStory()).isEqualTo(1.0);
        assertThat(shape.blockedShare()).as("one of two issues is blocked").isEqualTo(0.5);
        assertThat(shape.labelsPerRepository()).isEqualTo(12);
        assertThat(shape.labelsPerIssue()).isZero();
        assertThat(shape.commentsPerIssue()).as("one comment on each").isEqualTo(1.0);
        assertThat(shape.bodyBytes())
                .as("bodies of 15 and 23 bytes, by nearest rank")
                .isEqualTo(Map.of(50, 15, 90, 23, 99, 23));
        assertThat(shape.titleBytes()).isEqualTo(30);
        assertThat(shape.statusOptions()).isEqualTo(3);
        assertThat(shape.extraFields()).as("Kind, Key and Rank").isEqualTo(3);
    }

    // Prevents a call from going untimed or being timed under another kind, so the cost model
    // built from the times would charge the wrong latency.
    @Test
    void everyCallIsTimedUnderItsKind() throws Exception {
        Path out = temp.resolve("out");
        var err = new ByteArrayOutputStream();

        assertThat(run(replay(board()), out, err)).as(err.toString()).isZero();

        JsonNode times = JSON.readTree(out.resolve(Recorder.TIMES).toFile());
        List<String> kinds = new ArrayList<>();
        times.fieldNames().forEachRemaining(kinds::add);
        assertThat(kinds)
                .containsExactlyInAnyOrder(
                        "GraphQL ProjectFields",
                        "GraphQL ProjectItems",
                        "GraphQL ProjectItemStamps",
                        "GET /orgs/{org}/projectsV2/{number}/items",
                        "GET /orgs/{org}/projectsV2/{number}/items 304",
                        "GET /repos/{owner}/{repo}/issues",
                        "GET /repos/{owner}/{repo}/issues 304",
                        "GET /repos/{owner}/{repo}/labels",
                        "GraphQL IssueBoardByNumber",
                        "GraphQL IssueComments");
        for (JsonNode kind : times) {
            assertThat(kind.path("count").asInt()).isEqualTo(1);
            assertThat(kind.path("minMillis").asLong())
                    .isLessThanOrEqualTo(kind.path("maxMillis").asLong());
        }
        assertThat(
                        times.path("GET /orgs/{org}/projectsV2/{number}/items 304")
                                .path("bytes")
                                .asLong())
                .as("a 304 has no body")
                .isZero();
        assertThat(times.path("GraphQL ProjectItems").path("bytes").asLong())
                .isEqualTo(
                        ReplayHttpClient.recorded("projectItems")
                                .getFirst()
                                .body()
                                .getBytes(StandardCharsets.UTF_8)
                                .length);
    }

    // Prevents the board's content from leaving through the output: no title, body, login, label,
    // repository name or id of any answer read may appear in either file.
    @Test
    void noValueOfTheAnswersReachesTheOutput() throws Exception {
        Path out = temp.resolve("out");
        var err = new ByteArrayOutputStream();
        List<Answer> answers = board();

        assertThat(run(replay(answers), out, err)).as(err.toString()).isZero();

        Set<String> values = new TreeSet<>();
        for (Answer answer : answers) {
            if (!answer.body().isEmpty()) collect(JSON.readTree(answer.body()), values);
        }
        assertThat(values)
                .as("the scan covers names, titles and ids")
                .contains("fixture-org/fixture-repo", "fixture-reviewer")
                // Each recording run names its issues anew, so their kinds are looked for.
                .anyMatch(value -> value.startsWith("forge-client-issues-"))
                .anyMatch(value -> value.startsWith("I_kwDO"))
                .anyMatch(value -> value.matches("[0-9]{9,}"));
        // The files' own keys are the record's component names, fixed in code, so only what the
        // run filled in is scanned: every value, and the request kinds that key the times.
        List<String> filled = new ArrayList<>();
        leaves(JSON.readTree(out.resolve(Recorder.SHAPE).toFile()), filled);
        JsonNode times = JSON.readTree(out.resolve(Recorder.TIMES).toFile());
        times.fieldNames().forEachRemaining(filled::add);
        leaves(times, filled);
        String written = String.join("\n", filled);
        assertThat(written).as("the scan sees the kinds").contains("GraphQL ProjectItems");
        assertThat(values).as("values the output holds").noneMatch(written::contains);
    }

    /** Every leaf value of a JSON tree, and the keys of the body sizes, which are filled in. */
    private static void leaves(JsonNode node, List<String> leaves) {
        if (node.isObject()) {
            node.properties()
                    .forEach(
                            property -> {
                                if (property.getKey().equals("bodyBytes"))
                                    property.getValue().fieldNames().forEachRemaining(leaves::add);
                                leaves(property.getValue(), leaves);
                            });
        } else if (node.isArray()) {
            node.forEach(element -> leaves(element, leaves));
        } else {
            leaves.add(node.asText());
        }
    }

    /**
     * Collects the values worth looking for: every text but GitHub's own vocabulary, which is no
     * content (a type such as {@code Issue}, a state such as {@code OPEN}), and every number long
     * enough to be an id. The kinds of content GitHub names by type are left out by their key.
     */
    private static void collect(JsonNode node, Set<String> values) {
        if (node.isObject()) {
            node.properties()
                    .forEach(
                            property -> {
                                if (!TYPE_KEYS.contains(property.getKey()))
                                    collect(property.getValue(), values);
                            });
        } else if (node.isArray()) {
            node.forEach(element -> collect(element, values));
        } else if (node.isTextual()) {
            String text = node.asText();
            if (!text.isEmpty() && !text.matches("[A-Z_]+")) values.add(text);
        } else if (node.isIntegralNumber() && node.asLong() >= 1_000_000) {
            values.add(node.asText());
        }
    }

    // Prevents the token from leaving through the output files or the console.
    @Test
    void theTokenAppearsNowhereInTheOutput() throws Exception {
        Path out = temp.resolve("out");
        var err = new ByteArrayOutputStream();
        var replay = replay(board());

        assertThat(run(replay, out, err)).as(err.toString()).isZero();

        assertThat(replay.requests().getFirst().headers().firstValue("authorization"))
                .as("the token was sent, so its absence below means something")
                .hasValueSatisfying(header -> assertThat(header).contains(TOKEN));
        try (var files = Files.list(out)) {
            for (Path file : files.toList())
                assertThat(Files.readString(file)).as(file.toString()).doesNotContain(TOKEN);
        }
        assertThat(err.toString()).doesNotContain(TOKEN);
    }

    // Prevents a failed read from printing the token, should GitHub's answer ever echo it.
    @Test
    void aFailureDoesNotPrintTheToken() throws Exception {
        Path out = temp.resolve("out");
        var err = new ByteArrayOutputStream();
        var replay =
                replay(
                        List.of(
                                new Answer(
                                        401,
                                        Map.of("content-type", List.of("application/json")),
                                        "{\"message\":\"Bad credentials " + TOKEN + "\"}")));

        assertThat(run(replay, out, err)).isEqualTo(1);

        assertThat(err.toString()).startsWith("Failed").doesNotContain(TOKEN);
        try (var files = Files.list(out)) {
            assertThat(files.toList()).as("nothing is written of a failed read").isEmpty();
        }
    }

    // Prevents a project GitHub answers as null without an error, as a token that may not see it
    // gets, from stopping the run with no hint: the run then asks what the token sees and prints
    // it, the permissions GitHub wanted included, without the token or any name.
    @Test
    void aProjectAnsweredAsNullIsDiagnosed() throws Exception {
        Path out = temp.resolve("out");
        var err = new ByteArrayOutputStream();
        var json = Map.of("content-type", List.of("application/json"));
        var replay =
                replay(
                        List.of(
                                new Answer(200, json, "{\"data\":{\"organization\":null}}"),
                                new Answer(
                                        200,
                                        Map.of(
                                                "content-type",
                                                List.of("application/json"),
                                                "x-accepted-github-permissions",
                                                List.of("organization_projects=read")),
                                        "{\"data\":{\"viewer\":{\"login\":\"fixture-login\"},"
                                                + "\"organization\":null}}"),
                                new Answer(
                                        404, json, "{\"message\":\"Not Found " + TOKEN + "\"}")));

        assertThat(run(replay, out, err)).isEqualTo(1);

        assertThat(err.toString())
                .contains("token's account found: yes")
                .contains("organization found: no (null)")
                .contains("GitHub's errors: none")
                .contains("x-accepted-github-permissions: organization_projects=read")
                .contains("REST project: HTTP 404")
                .doesNotContain(TOKEN)
                .doesNotContain("fixture-login");
        assertThat(replay.requests())
                .as("the diagnosis asks once by GraphQL and once by REST, reading only")
                .hasSize(3)
                .allSatisfy(r -> assertThat(r.method()).isIn("GET", "POST"));
    }

    // Prevents a page GitHub ends for its resources from stopping the read of a large board: the
    // page is asked again at half its size.
    @Test
    void aPageEndedForItsResourcesIsAskedAgainSmaller() throws Exception {
        Path out = temp.resolve("out");
        var err = new ByteArrayOutputStream();
        List<Answer> answers = new ArrayList<>(board());
        answers.add(
                1,
                new Answer(
                        200,
                        Map.of("content-type", List.of("application/json; charset=utf-8")),
                        "{\"data\":{\"organization\":{\"projectV2\":{\"items\":null}}},"
                                + "\"errors\":[{\"message\":\"Resource limits for this query"
                                + " exceeded.\",\"locations\":[{\"line\":1,\"column\":1}]}]}"));
        var replay = replay(answers);

        assertThat(run(replay, out, err)).as(err.toString()).isZero();

        assertThat(firstOf(replay.requests().get(1))).isEqualTo(100);
        assertThat(firstOf(replay.requests().get(2))).as("half the page").isEqualTo(50);
        assertThat(Shapes.read(out.resolve(Recorder.SHAPE)).items()).isEqualTo(2);
    }

    private static int firstOf(HttpRequest request) throws IOException {
        var body = new ByteArrayOutputStream();
        request.bodyPublisher()
                .orElseThrow()
                .subscribe(
                        new Flow.Subscriber<ByteBuffer>() {
                            public void onSubscribe(Flow.Subscription subscription) {
                                subscription.request(Long.MAX_VALUE);
                            }

                            public void onNext(ByteBuffer item) {
                                byte[] bytes = new byte[item.remaining()];
                                item.get(bytes);
                                body.writeBytes(bytes);
                            }

                            public void onError(Throwable throwable) {}

                            public void onComplete() {}
                        });
        return JSON.readTree(body.toByteArray()).path("variables").path("first").asInt();
    }

    // Prevents the board's shape from being written where a commit could take it along.
    @Test
    void aDirectoryInsideAGitCheckoutIsRefused() throws Exception {
        Files.createDirectory(temp.resolve(".git"));
        Path out = temp.resolve("deep").resolve("out");
        var err = new ByteArrayOutputStream();
        var replay = replay(board());

        assertThat(run(replay, out, err)).isEqualTo(2);

        assertThat(err.toString()).contains("Inside a git checkout");
        assertThat(out).doesNotExist();
        assertThat(replay.requests()).as("nothing is read before the output is safe").isEmpty();
    }

    // Prevents a directory inside a worktree, whose .git is a file naming its checkout, from
    // passing as outside any checkout.
    @Test
    void aDirectoryInsideAWorktreeIsRefused() throws Exception {
        Files.writeString(temp.resolve(".git"), "gitdir: elsewhere");
        Path out = temp.resolve("deep").resolve("out");

        assertThatExceptionOfType(IllegalArgumentException.class)
                .isThrownBy(() -> Recorder.prepare(out))
                .withMessageContaining("Inside a git checkout");
        assertThat(out).doesNotExist();
    }

    // Prevents an option given where a value belongs from being taken as that value, such as an
    // organization named --project.
    @Test
    void anOptionWhereAValueBelongsIsRefused() {
        var err = new ByteArrayOutputStream();
        var replay = new ReplayHttpClient();

        int status =
                Recorder.run(
                        new String[] {
                            "--org", "--project", "1", "--out", temp.resolve("out").toString()
                        },
                        new ByteArrayInputStream((TOKEN + "\n").getBytes(StandardCharsets.UTF_8)),
                        new PrintStream(err, true, StandardCharsets.UTF_8),
                        BASE,
                        replay,
                        Strictness.STRICT);

        assertThat(status).isEqualTo(2);
        assertThat(err.toString()).contains("Expected a value for --org");
        assertThat(replay.requests()).isEmpty();
    }

    // Prevents this run's files from mixing with files already there, or overwriting them.
    @Test
    void aDirectoryThatHoldsAnythingIsRefused() throws Exception {
        Path out = Files.createDirectory(temp.resolve("out"));
        Files.writeString(out.resolve("other.txt"), "echo marker");

        assertThatExceptionOfType(IllegalArgumentException.class)
                .isThrownBy(() -> Recorder.prepare(out))
                .withMessageContaining("Not empty");
        assertThat(out.resolve("other.txt")).hasContent("echo marker");
    }

    // Prevents another account on the machine from reading the board's shape and times.
    @Test
    void theOutputIsReadableByItsOwnerAlone() throws Exception {
        Path out = temp.resolve("new").resolve("out");
        var err = new ByteArrayOutputStream();

        assertThat(run(replay(board()), out, err)).as(err.toString()).isZero();

        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(out)))
                .isEqualTo("rwx------");
        for (String name : List.of(Recorder.SHAPE, Recorder.TIMES))
            assertThat(
                            PosixFilePermissions.toString(
                                    Files.getPosixFilePermissions(out.resolve(name))))
                    .as(name)
                    .isEqualTo("rw-------");
    }

    // Prevents an empty directory that exists, open to others, from keeping its permissions.
    @Test
    void anEmptyDirectoryIsMadeOwnerOnly() throws Exception {
        Path out =
                Files.createDirectory(
                        temp.resolve("open"),
                        PosixFilePermissions.asFileAttribute(
                                PosixFilePermissions.fromString("rwxr-xr-x")));

        Recorder.prepare(out);

        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(out)))
                .isEqualTo("rwx------");
    }

    // Prevents a run without a token from reaching GitHub, and a token given as an argument
    // from being taken.
    @Test
    void theTokenComesFromTheInputAlone() {
        var err = new ByteArrayOutputStream();
        var replay = new ReplayHttpClient();
        int status =
                Recorder.run(
                        new String[] {
                            "--org",
                            "o",
                            "--project",
                            "1",
                            "--out",
                            temp.resolve("o").toString(),
                            "--token",
                            TOKEN
                        },
                        new ByteArrayInputStream(new byte[0]),
                        new PrintStream(err, true, StandardCharsets.UTF_8),
                        BASE,
                        replay,
                        Strictness.STRICT);

        assertThat(status).isEqualTo(2);
        assertThat(err.toString()).contains("Unknown option --token").doesNotContain(TOKEN);
        assertThat(replay.requests()).isEmpty();

        status =
                Recorder.run(
                        new String[] {
                            "--org", "o", "--project", "1", "--out", temp.resolve("o").toString()
                        },
                        new ByteArrayInputStream(new byte[0]),
                        new PrintStream(err, true, StandardCharsets.UTF_8),
                        BASE,
                        replay,
                        Strictness.STRICT);
        assertThat(status).isEqualTo(2);
        assertThat(err.toString()).contains("Expected the token");
        assertThat(replay.requests()).isEmpty();
        assertThat(temp.resolve("o"))
                .as("a run refused for its token leaves no folder behind")
                .doesNotExist();
    }

    // Prevents a shape written by the recorder from reading back as another.
    @Test
    void aShapeReadsBackAsWritten() throws Exception {
        Path file = temp.resolve("shape.json");

        Shapes.write(BoardShape.real(), file);

        BoardShape read = Shapes.read(file);
        assertThat(read).isEqualTo(BoardShape.real());
    }
}
