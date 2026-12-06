package org.fuin.porelo.forge.github;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.URI;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.forge.github.replay.ReplayHttpClient;
import org.junit.jupiter.api.Test;

/**
 * The calls the agents' token cannot record, read from GitHub's own documented answers, which stand
 * in for recordings until the operator's session makes them: an App installation's repositories
 * need an installation token, and a fork a token that may create a repository. The examples are
 * older than the description's schemas and carry fields it no longer has, so they are read
 * leniently.
 */
class GitHubDocumentedAnswersTest {
    private static final URI BASE = GitHubRecordingTest.BASE;
    private static final Map<String, List<String>> JSON_TYPE =
            Map.of("content-type", List.of("application/json; charset=utf-8"));

    // Prevents a total above what was read from ending the listing early.
    @Test
    void aTotalAboveThePageSaysMoreFollow() throws Exception {
        var answer =
                ((ObjectNode) GitHubClientTest.extractExample("repository-paginated-2").deepCopy())
                        .put("total_count", 3);
        var http = new ReplayHttpClient().answer(200, JSON_TYPE, answer.toString());

        var page =
                new GitHubClient(BASE, http, Strictness.LENIENT)
                        .installationRepositories("installation-token", 1, 1);

        assertThat(page.more()).as("two more repositories follow").isTrue();
    }
}
