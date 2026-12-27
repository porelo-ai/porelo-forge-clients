package org.fuin.porelo.forge.github;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * GitHub's recorded answers to one day filter on a board that also holds older items: the items and
 * their stamps alone name the same items.
 */
class GitHubRecordedFilterTest {
    private static final ObjectMapper JSON = GitHubJson.mapper(Strictness.STRICT);

    // Prevents a refresh that reads filtered stamps from resting on a filter GitHub ignores, or
    // answers with other items than for the items themselves, which would miss a changed item.
    @Test
    void filteredStampsNameTheItemsTheFilteredItemsNameAndLeaveOutTheOlderOnes() throws Exception {
        JsonNode items = GitHubRecordingTest.recording("keptItemsUpdatedSince");
        JsonNode stamps = GitHubRecordingTest.recording("keptItemStampsUpdatedSince");
        var context = JSON.treeToValue(items.path("context"), GitHubIssueOperations.Context.class);
        var stampsContext =
                JSON.treeToValue(stamps.path("context"), GitHubIssueOperations.Context.class);
        assertThat(stampsContext.projectId())
                .as("both were read from one board")
                .isEqualTo(context.projectId());
        assertThat(stampsContext.itemIds())
                .as("which held the same items")
                .isEqualTo(context.itemIds())
                .hasSize(3);
        assertThat(filter(items))
                .as("both sent the filter for the run's day")
                .isEqualTo(filter(stamps))
                .startsWith("updated:>=");

        List<String> named = answered(items);

        assertThat(answered(stamps)).as("the same items in the same order").isEqualTo(named);
        assertThat(named)
                .as("the run's item, and neither of the two older ones on the board")
                .contains(context.itemIds().getFirst())
                .doesNotContainAnyElementsOf(context.itemIds().subList(1, 3));
    }

    private static String filter(JsonNode recording) {
        List<String> filters = new ArrayList<>();
        for (JsonNode variable : recording.path("request_body").path("variables"))
            if (variable.asText().startsWith("updated:")) filters.add(variable.asText());
        assertThat(filters).as("the request's one filter variable").hasSize(1);
        return filters.getFirst();
    }

    private static List<String> answered(JsonNode recording) throws Exception {
        JsonNode nodes =
                JSON.readTree(recording.path("body").asText())
                        .path("data")
                        .path("organization")
                        .path("projectV2")
                        .path("items")
                        .path("nodes");
        List<String> ids = new ArrayList<>();
        for (JsonNode node : nodes) ids.add(node.path("id").asText());
        return ids;
    }
}
