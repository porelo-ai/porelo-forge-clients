package org.fuin.porelo.forge.github;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.List;
import org.fuin.porelo.forge.github.replay.ReplayHttpClient;
import org.fuin.porelo.forge.http.Http;
import org.fuin.porelo.forge.http.HttpObserver;
import org.junit.jupiter.api.Test;

/**
 * Replays the board steps' recordings through the strict client. A recording the issue recorder has
 * not written yet skips its test, by an assumption that names it.
 */
class GitHubBoardStepsRecordingTest {
    private static final ObjectMapper JSON = GitHubJson.mapper(Strictness.STRICT);

    private static JsonNode recorded(String name) throws Exception {
        assumeTrue(
                GitHubBoardStepsRecordingTest.class.getResource(
                                ReplayHttpClient.RECORDINGS + name + ".json")
                        != null,
                () -> "the recording " + name + ".json is not written yet");
        return GitHubRecordingTest.recording(name);
    }

    private static GitHubGraphQl graphql(ReplayHttpClient http) {
        return new GitHubGraphQl(
                GitHubRecordingTest.BASE, new Http(http, HttpObserver.NONE), Strictness.STRICT);
    }

    private static GitHubClient client(ReplayHttpClient http) {
        return new GitHubClient(
                GitHubRecordingTest.BASE,
                GitHubRecordingTest.BASE,
                new Http(http, HttpObserver.NONE),
                Strictness.STRICT);
    }

    private static JsonNode sent(ReplayHttpClient http) throws Exception {
        return JSON.readTree(GitHubRecordingTest.requestBody(http.requests().getFirst()));
    }

    // Prevents the look from failing on GitHub's real answer to an unknown repository and issue,
    // or from reading either as known.
    @Test
    void theLookReadsItsRecording() throws Exception {
        JsonNode recording = recorded("look");
        var context =
                JSON.treeToValue(recording.path("context"), GitHubBoardSteps.LookContext.class);
        var http = new ReplayHttpClient().recording("look");
        var look = GitHubBoardSteps.look(graphql(http), GitHubRecordingTest.TOKEN, context);
        assertThat(http.requests()).as("one request").hasSize(1);
        assertThat(sent(http))
                .as("the recorded query and variables")
                .isEqualTo(recording.path("request_body"));
        assertThat(look.repositories().keySet())
                .as("the known repositories alone, the unknown one dropped")
                .containsExactlyElementsOf(context.repositories());
        assertThat(look.issues().keySet())
                .as("the known issue alone, the id of no issue dropped")
                .containsExactly(context.knownIssueId());
        assertThat(look.itemCount())
                .as("the board's items, one fewer after the kept cursor's removal")
                .isEqualTo(4);
        assertThat(look.cost().cost()).as("a charged query").isPositive();
        assertThat(look.answeredAt()).as("GitHub's time of the answer").isNotNull();
    }

    // Prevents a part's read-back from failing on GitHub's real answer, or reading the wrong item.
    @Test
    void theReadBackWriteReadsItsRecording() throws Exception {
        JsonNode recording = recorded("changeIssuesReadBack");
        var context =
                JSON.treeToValue(recording.path("context"), GitHubBoardSteps.ReadBackContext.class);
        var http = new ReplayHttpClient().recording("changeIssuesReadBack");
        var written = GitHubBoardSteps.readBack(graphql(http), GitHubRecordingTest.TOKEN, context);
        assertThat(http.requests()).as("four parts in one request").hasSize(1);
        assertThat(sent(http))
                .as("the recorded mutation and variables")
                .isEqualTo(recording.path("request_body"));
        var outcomes = written.batch().outcomes();
        assertThat(outcomes).as("one outcome per change").hasSize(4);
        assertThat(outcomes)
                .as("every part saved with the item it read back")
                .allSatisfy(
                        outcome -> {
                            assertThat(outcome.error()).isNull();
                            assertThat(outcome.value()).isNotNull();
                        });
        assertThat(outcomes.getFirst().value().id())
                .as("the value's own item")
                .isEqualTo(context.itemId());
        assertThat(
                        outcomes.getFirst().value().values().stream()
                                .anyMatch(
                                        value ->
                                                value.number() != null
                                                        && value.number()
                                                                == GitHubBoardSteps
                                                                        .READ_BACK_NUMBER))
                .as("the number written, read back")
                .isTrue();
        assertThat(written.projectUpdatedAt()).as("the project's last change").isNotNull();
    }

    // Prevents a reader of the REST item list from trusting a page's tag GitHub changes on a
    // removal or an add, or refetching one it keeps.
    @Test
    void thePageTagsReadTheirRecording() throws Exception {
        JsonNode recording = recorded("projectItemsPageTags");
        var c = JSON.treeToValue(recording.path("context"), GitHubBoardSteps.PagesContext.class);
        var http = new ReplayHttpClient().recording("projectItemsPageTags");
        var client = client(http);
        var graphql = graphql(http);
        String token = GitHubRecordingTest.TOKEN;
        List<String> none = new ArrayList<>();
        for (int i = 0; i < c.cursors().size(); i++) none.add(null);
        var first = GitHubBoardSteps.pages(client, token, c, none);
        String deleted =
                GitHubBoardSteps.saved(
                        graphql.deleteProjectItems(
                                token, c.projectId(), List.of(c.removedItemId())),
                        "The removal");
        var second = GitHubBoardSteps.pages(client, token, c, c.tagsRead());
        String added =
                GitHubBoardSteps.saved(
                        graphql.addProjectItems(
                                token, c.projectId(), List.of(c.removedContentId())),
                        "The add");
        var third = GitHubBoardSteps.pages(client, token, c, c.tagsAfterRemoval());

        assertThat(http.requests())
                .as("three reads of every page, a removal and an add")
                .hasSize(3 * c.cursors().size() + 2);
        assertThat(c.cursors()).as("three pages or more").hasSizeGreaterThanOrEqualTo(3);
        assertThat(GitHubBoardSteps.tags(first))
                .as("the first read's tags")
                .isEqualTo(c.tagsRead());
        assertThat(first.getFirst().value().items().getFirst().id())
                .as("the removed item was the first page's first")
                .isEqualTo(c.removedItemId());
        assertThat(deleted).isEqualTo(c.removedItemId());
        assertThat(added).isEqualTo(c.addedItemId());
        assertThat(GitHubBoardSteps.statuses(second))
                .as("after the removal")
                .isEqualTo(c.statusesAfterRemoval())
                .isEqualTo(GitHubBoardSteps.AFTER_REMOVAL);
        assertThat(GitHubBoardSteps.tags(second)).isEqualTo(c.tagsAfterRemoval());
        assertThat(GitHubBoardSteps.statuses(third))
                .as("after the add")
                .isEqualTo(c.statusesAfterAdd())
                .isEqualTo(GitHubBoardSteps.AFTER_ADD);
        assertThat(
                        third.getLast().value().items().stream()
                                .map(item -> item.issue() == null ? "" : item.issue().id()))
                .as("the issue put back ends the last page")
                .last()
                .isEqualTo(c.removedContentId());
        int pages = c.cursors().size();
        for (int read = 1; read < 3; read++)
            for (int page = 0; page < pages; page++) {
                var request = http.requests().get(read * pages + read + page);
                assertThat(request.headers().firstValue("If-None-Match"))
                        .as("read %s of page %s sends the tag it holds", read + 1, page + 1)
                        .contains((read == 1 ? c.tagsRead() : c.tagsAfterRemoval()).get(page));
            }
    }

    // Prevents a reader from taking a page whose cursor names a removed item for changed, or the
    // cursor for one that no longer works.
    @Test
    void theCursorOfARemovedItemReadsItsRecording() throws Exception {
        JsonNode recording = recorded("projectItemsCursorGone");
        var c =
                JSON.treeToValue(
                        recording.path("context"), GitHubBoardSteps.CursorGoneContext.class);
        var http = new ReplayHttpClient().recording("projectItemsCursorGone");
        var client = client(http);
        String token = GitHubRecordingTest.TOKEN;
        var first =
                GitHubBoardSteps.page(
                        client,
                        token,
                        c.owner(),
                        c.projectNumber(),
                        c.perPage(),
                        c.fieldIds(),
                        null,
                        null);
        var second =
                GitHubBoardSteps.page(
                        client,
                        token,
                        c.owner(),
                        c.projectNumber(),
                        c.perPage(),
                        c.fieldIds(),
                        c.cursor(),
                        null);
        GitHubBoardSteps.saved(
                graphql(http).deleteProjectItems(token, c.projectId(), List.of(c.removedItemId())),
                "The removal");
        var withTag =
                GitHubBoardSteps.page(
                        client,
                        token,
                        c.owner(),
                        c.projectNumber(),
                        c.perPage(),
                        c.fieldIds(),
                        c.cursor(),
                        c.pageTag());
        var without =
                GitHubBoardSteps.page(
                        client,
                        token,
                        c.owner(),
                        c.projectNumber(),
                        c.perPage(),
                        c.fieldIds(),
                        c.cursor(),
                        null);

        assertThat(http.requests()).as("four reads and a removal").hasSize(5);
        assertThat(first.value().items().getLast().id())
                .as("the removed item ended the first page")
                .isEqualTo(c.removedItemId());
        assertThat(GitHubBoardSteps.ids(second.value())).isEqualTo(c.pageItems());
        assertThat(second.etag()).isEqualTo(c.pageTag());
        assertThat(withTag.changed()).as("the page with its tag, the item gone").isFalse();
        assertThat(c.statusWithTag()).isEqualTo(304);
        assertThat(without.changed()).as("the page without a tag").isTrue();
        assertThat(GitHubBoardSteps.ids(without.value()))
                .as("the same items as before the removal, in their order")
                .isEqualTo(c.pageItems())
                .isEqualTo(c.itemsWithout());
        assertThat(without.etag()).as("the same tag").isEqualTo(c.pageTag());
        assertThat(c.nextWithout()).as("a next page still named").isTrue();
    }

    // Prevents a committed board step recording from carrying a credential.
    @Test
    void theBoardStepRecordingsAreFreeOfCredentialShapes() throws Exception {
        for (String name : GitHubBoardSteps.NAMES) {
            if (GitHubBoardStepsRecordingTest.class.getResource(
                            ReplayHttpClient.RECORDINGS + name + ".json")
                    == null) continue;
            assertThat(GitHubRecorder.CREDENTIAL.matcher(recorded(name).toString()).find())
                    .as("%s must contain no credential shape", name)
                    .isFalse();
        }
    }
}
