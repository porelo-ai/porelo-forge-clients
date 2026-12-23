package org.fuin.porelo.forge.github.fake;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import org.fuin.porelo.forge.github.Conditional;
import org.fuin.porelo.forge.github.CursorPage;
import org.fuin.porelo.forge.github.GitHubClient;
import org.fuin.porelo.forge.github.GitHubGraphQl;
import org.fuin.porelo.forge.github.ProjectItemSummary;
import org.fuin.porelo.forge.github.Strictness;
import org.fuin.porelo.forge.http.Http;
import org.fuin.porelo.forge.http.HttpObserver;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The REST item list's pages and their tags across a removal and an add, through the real client,
 * answered as GitHub answered them in the recordings {@code projectItemsPageTags} and {@code
 * projectItemsCursorGone}.
 */
class ItemPageTagsTest {
    private static final String TOKEN = "synthetic-access-token";
    private static final int PER_PAGE = 2;
    private static final ObjectMapper JSON = new ObjectMapper();

    /**
     * What GitHub answered each page, measured live on a board of 197 items in pages of 50, used
     * while the recording is not written: once an item inside the first page is gone, the first
     * page alone changed; once its issue is back, the last page alone. The recording's own statuses
     * take their place when it is there.
     */
    private static final List<Integer> MEASURED_AFTER_REMOVAL = List.of(200, 304, 304);

    private static final List<Integer> MEASURED_AFTER_ADD = List.of(304, 304, 200);

    private Board board;
    private FakeGitHub github;
    private GitHubClient rest;
    private GitHubGraphQl graphQl;

    // Five issues of fake-org/one, all on the board: three pages of two.
    @BeforeEach
    void start() throws Exception {
        Instant at = Instant.parse("2026-01-01T00:00:00Z");
        board = new Board("fake-org", 1, Clock.fixed(at, ZoneOffset.UTC));
        board.change(
                b -> {
                    long repoId = b.next();
                    Board.Repo repo =
                            new Board.Repo(Board.nodeId("R", repoId), repoId, "fake-org", "one");
                    b.repos.put(repo.id, repo);
                    for (int number = 1; number <= 5; number++) {
                        long issueId = b.next();
                        Board.Issue issue =
                                new Board.Issue(
                                        Board.nodeId("I", issueId),
                                        issueId,
                                        number,
                                        repo,
                                        "Issue " + number,
                                        "",
                                        at);
                        repo.lastNumber = number;
                        b.issues.put(issue.id, issue);
                        long itemId = b.next();
                        b.items.add(
                                new Board.Item(Board.nodeId("PVTI", itemId), itemId, issue.id, at));
                    }
                });
        github = FakeGitHub.start(board, CostModel.measured());
        HttpClient http =
                HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        rest =
                new GitHubClient(
                        github.base(), new Http(http, HttpObserver.NONE), Strictness.STRICT);
        graphQl =
                new GitHubGraphQl(
                        github.base(), new Http(http, HttpObserver.NONE), Strictness.STRICT);
    }

    @AfterEach
    void stop() {
        github.close();
    }

    private Conditional<CursorPage<ProjectItemSummary>> page(
            @Nullable String cursor, @Nullable String tag) {
        return rest.projectItemsIfChanged(TOKEN, "fake-org", 1, cursor, PER_PAGE, List.of(), tag);
    }

    private static List<String> ids(Conditional<CursorPage<ProjectItemSummary>> read) {
        return read.value().items().stream().map(ProjectItemSummary::id).toList();
    }

    /** The recording's context, or null while it is not written. */
    private static @Nullable JsonNode recorded(String name) throws Exception {
        Path file = RecordingStructureTest.RECORDINGS.resolve(name + ".json");
        return Files.exists(file) ? JSON.readTree(file.toFile()).path("context") : null;
    }

    private static List<Integer> statuses(
            @Nullable JsonNode context, String key, List<Integer> measured) {
        if (context == null) return measured;
        List<Integer> recorded = new ArrayList<>();
        context.path(key).forEach(status -> recorded.add(status.asInt()));
        return recorded;
    }

    // Prevents a removal from changing pages GitHub keeps, or an add from changing any page but
    // the last, so a reader refetches pages for nothing or misses the one that changed.
    @Test
    void aRemovalChangesItsPageAndAnAddTheLast() throws Exception {
        JsonNode recording = recorded("projectItemsPageTags");
        List<@Nullable String> cursors = new ArrayList<>();
        List<String> tags = new ArrayList<>();
        String after = null;
        List<String> firstPage = List.of();
        do {
            cursors.add(after);
            var read = page(after, null);
            if (firstPage.isEmpty()) firstPage = ids(read);
            tags.add(read.etag());
            after = read.value().after();
        } while (after != null);
        assertThat(cursors).as("three pages of two").hasSize(3);
        String removed = firstPage.getFirst();
        String content = board.items.getFirst().contentId;
        graphQl.deleteProjectItems(TOKEN, board.projectId(), List.of(removed));

        List<Integer> afterRemoval = new ArrayList<>();
        List<String> removalTags = new ArrayList<>();
        for (int index = 0; index < cursors.size(); index++) {
            var read = page(cursors.get(index), tags.get(index));
            afterRemoval.add(read.changed() ? 200 : 304);
            removalTags.add(read.etag());
        }
        graphQl.addProjectItems(TOKEN, board.projectId(), List.of(content));
        List<Integer> afterAdd = new ArrayList<>();
        for (int index = 0; index < cursors.size(); index++)
            afterAdd.add(page(cursors.get(index), removalTags.get(index)).changed() ? 200 : 304);

        assertThat(afterRemoval)
                .as("each page with its tag once the first page's first item is gone")
                .isEqualTo(statuses(recording, "statusesAfterRemoval", MEASURED_AFTER_REMOVAL));
        assertThat(afterAdd)
                .as("each page with its tag once that issue is back")
                .isEqualTo(statuses(recording, "statusesAfterAdd", MEASURED_AFTER_ADD));
    }

    // Prevents a comment by someone else from leaving the open-issue list's tag or changing pages
    // but the commented issue's, as GitHub was measured to: its list 200, its page alone 200.
    @Test
    void aCommentChangesTheOpenListAndTheIssuesPageAlone() throws Exception {
        List<@Nullable String> cursors = new ArrayList<>();
        List<String> tags = new ArrayList<>();
        String after = null;
        do {
            cursors.add(after);
            var read = page(after, null);
            tags.add(read.etag());
            after = read.value().after();
        } while (after != null);
        var list = rest.issuesIfChanged(TOKEN, "fake-org", "one", "open", null, null, 1, 100, null);
        String commented = board.items.get(2).contentId;
        int number =
                board.issues.values().stream()
                        .filter(issue -> issue.id.equals(commented))
                        .findFirst()
                        .orElseThrow()
                        .number;

        Edits.comment(board, "fake-org/one#" + number, "echo marker");

        assertThat(
                        rest.issuesIfChanged(
                                        TOKEN,
                                        "fake-org",
                                        "one",
                                        "open",
                                        null,
                                        null,
                                        1,
                                        100,
                                        list.etag())
                                .changed())
                .as("the repository's open-issue list after a comment")
                .isTrue();
        List<Integer> statuses = new ArrayList<>();
        for (int index = 0; index < cursors.size(); index++)
            statuses.add(page(cursors.get(index), tags.get(index)).changed() ? 200 : 304);
        assertThat(statuses)
                .as("the second page holds the commented issue's item")
                .containsExactly(304, 200, 304);
    }

    // Prevents a cursor whose item was removed from failing, skipping an item or shifting the page
    // after it, where GitHub answers that page as if the item were still there.
    @Test
    void aCursorOfARemovedItemReadsThePageItNamed() throws Exception {
        JsonNode recording = recorded("projectItemsCursorGone");
        var first = page(null, null);
        String cursor = first.value().after();
        String removed = ids(first).getLast();
        var second = page(cursor, null);
        graphQl.deleteProjectItems(TOKEN, board.projectId(), List.of(removed));

        var withTag = page(cursor, second.etag());
        var without = page(cursor, null);

        int expectedWithTag = recording == null ? 304 : recording.path("statusWithTag").asInt();
        assertThat(withTag.changed() ? 200 : 304)
                .as("the page with its tag, the item its cursor names gone")
                .isEqualTo(expectedWithTag);
        assertThat(without.changed()).as("the page without a tag").isTrue();
        assertThat(ids(without))
                .as("the same items as before the removal, in their order")
                .isEqualTo(ids(second));
        assertThat(without.etag()).as("the same tag").isEqualTo(second.etag());
        assertThat(without.value().after()).as("a next page still named").isNotNull();
    }
}
