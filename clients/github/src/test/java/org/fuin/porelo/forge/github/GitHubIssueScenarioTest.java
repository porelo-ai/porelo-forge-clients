package org.fuin.porelo.forge.github;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class GitHubIssueScenarioTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    private static JsonNode json(String text) throws Exception {
        return JSON.readTree(text);
    }

    // A changed board taken for unchanged would record a 304 the first answer no longer backs.
    @Test
    void aChangedFieldValueOfAnItemIsNamedByWhereItIs() throws Exception {
        var before = json("[{\"id\":1,\"fields\":[{\"id\":7,\"value\":3}]},{\"id\":2}]");
        var after = json("[{\"id\":1,\"fields\":[{\"id\":7,\"value\":11}]},{\"id\":2}]");

        assertThat(GitHubIssueScenario.changes(before, after, ""))
                .as("the one changed value, by its JSON pointer")
                .containsExactly("/0/fields/0/value");
    }

    @Test
    void anItemAddedIsNamedAsTheWholeList() throws Exception {
        assertThat(
                        GitHubIssueScenario.changes(
                                json("[{\"id\":1}]"), json("[{\"id\":1},{\"id\":2}]"), ""))
                .as("a list of another length is named whole")
                .containsExactly("/");
    }

    @Test
    void aFieldOnlyTheSecondAnswerHasIsNamed() throws Exception {
        assertThat(
                        GitHubIssueScenario.changes(
                                json("[{\"id\":1}]"), json("[{\"id\":1,\"archived\":true}]"), ""))
                .as("a field only the second answer has")
                .containsExactly("/0/archived");
    }

    @Test
    void theSameItemsInAnotherKeyOrderAreNoChange() throws Exception {
        var before = json("[{\"id\":1,\"content_type\":\"Issue\"}]");
        var after = json("[{\"content_type\":\"Issue\",\"id\":1}]");

        assertThat(GitHubIssueScenario.changes(before, after, ""))
                .as("only GitHub's own change report, so the read is made again")
                .isEmpty();
    }

    // An issue GitHub does not know yet would end a whole recording run that left its issues.
    @Test
    void theReadOfANewIssuesParentWaitsWhileGitHubDoesNotFindIt() throws Exception {
        var reads = new AtomicInteger();
        var waits = new ArrayList<Duration>();
        var said = new ArrayList<String>();

        String parent =
                GitHubIssueScenario.awaitParent(
                        () -> {
                            if (reads.incrementAndGet() < 3)
                                throw GitHubException.refused(404, "Not Found");
                            return "parent";
                        },
                        waits::add,
                        said::add);

        assertThat(parent).as("the third read's parent").isEqualTo("parent");
        assertThat(waits)
                .as("two waits of 2 s")
                .containsExactly(Duration.ofSeconds(2), Duration.ofSeconds(2));
        assertThat(said).singleElement().asString().contains("4 s");
    }

    // A refused token waited on would hide the fault for 30 s and send it 15 times.
    @Test
    void theReadOfANewIssuesParentEndsAtAnyOtherFailure() {
        var waits = new ArrayList<Duration>();

        assertThatExceptionOfType(GitHubException.class)
                .isThrownBy(
                        () ->
                                GitHubIssueScenario.awaitParent(
                                        () -> {
                                            throw GitHubException.refused(401, "Bad credentials");
                                        },
                                        waits::add,
                                        said -> {}));
        assertThat(waits).as("no wait").isEmpty();
    }
}
