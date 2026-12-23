package org.fuin.porelo.forge.github.fake;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import org.fuin.porelo.forge.github.Batch;
import org.fuin.porelo.forge.github.GitHubGraphQl;
import org.fuin.porelo.forge.github.GitHubGraphQl.FieldValue;
import org.fuin.porelo.forge.github.GitHubGraphQl.ItemChange;
import org.fuin.porelo.forge.github.GitHubGraphQl.ItemStamp;
import org.fuin.porelo.forge.github.GitHubGraphQl.ProjectField;
import org.fuin.porelo.forge.github.GitHubGraphQl.ProjectItem;
import org.fuin.porelo.forge.github.Strictness;
import org.fuin.porelo.forge.http.Http;
import org.fuin.porelo.forge.http.HttpObserver;
import org.junit.jupiter.api.Test;

/**
 * The parts together on a generated board of real size, through the real client: a whole read, a
 * write, and the stamps that find the write again, with the requests and time GitHub would take.
 */
class RealSizeBoardTest {
    private static final String TOKEN = "synthetic-access-token";
    private static final Instant START = Instant.parse("2026-06-01T00:00:00Z");

    // Prevents the generator, the reads and the writes from disagreeing on a board of real size:
    // every item reads back, a move is saved in one request, and a stamp read after it finds it.
    @Test
    void aWholeReadAMoveAndTheStampsThatFindItAgree() throws Exception {
        Board board =
                BoardGenerator.generate(
                        "fake-org", 1, BoardShape.real(), 7, Clock.fixed(START, ZoneOffset.UTC));
        try (var github = FakeGitHub.start(board, CostModel.measured())) {
            var graphQl =
                    new GitHubGraphQl(
                            github.base(),
                            new Http(HttpClient.newHttpClient(), HttpObserver.NONE),
                            Strictness.STRICT);

            List<ProjectItem> items = new ArrayList<>();
            String after = null;
            do {
                var page = graphQl.projectItems(TOKEN, "fake-org", 1, after, 100);
                items.addAll(page.items());
                after = page.pageInfo().hasNextPage() ? page.pageInfo().endCursor() : null;
            } while (after != null);
            assertThat(items).as("every item of the real shape reads back").hasSize(3500);
            assertThat(github.served()).hasSize(35);
            assertThat(github.charged())
                    .as("a whole read costs GitHub's time per page, which the fake only charges")
                    .isGreaterThan(Duration.ofSeconds(35 * 3));

            ProjectField status =
                    graphQl.projectFields(TOKEN, "fake-org", 1, null).fields().stream()
                            .filter(field -> field.name().equals("Status"))
                            .findFirst()
                            .orElseThrow();
            ProjectItem moved =
                    items.stream().filter(item -> item.issue() != null).findFirst().orElseThrow();
            String done = status.options().getLast().id();
            // Far past every stamp the generator gave, so the day filter finds the move alone.
            Instant moveAt = START.plus(Duration.ofDays(30));
            board.clock(Clock.fixed(moveAt, ZoneOffset.UTC));
            github.clearServed();

            Batch<String> saved =
                    graphQl.changeIssues(
                            TOKEN,
                            board.projectId(),
                            List.of(
                                    new ItemChange.Value(
                                            new FieldValue(
                                                    moved.id(), status.id(), done, null, null))));

            assertThat(saved.outcomes())
                    .singleElement()
                    .satisfies(o -> assertThat(o.kind()).isEqualTo(Batch.Kind.SAVED));
            assertThat(github.served()).as("a move is one request").hasSize(1);

            var stamps =
                    graphQl.projectItemStamps(
                            TOKEN,
                            "fake-org",
                            1,
                            null,
                            100,
                            "updated:>=" + LocalDate.ofInstant(moveAt, ZoneOffset.UTC),
                            true);
            assertThat(stamps.items())
                    .extracting(ItemStamp::id)
                    .as("the moved item is found by the day filter, the others are older")
                    .containsExactly(moved.id());
        }
    }
}
