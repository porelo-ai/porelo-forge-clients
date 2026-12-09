package org.fuin.porelo.forge.github.fake;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.io.PrintStream;
import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The fake as its own process: its arguments, its line, and its end when its input closes. */
class FakeGitHubMainTest {

    // Prevents a caller's defaults from changing under it: seed 1, fake-org, project 1, a free
    // port and no waiting.
    @Test
    void theDefaultsHoldWhenOnlyASizeIsGiven() {
        var options = FakeGitHubMain.parse(new String[] {"--size", "small"});

        assertThat(options.shape()).isEqualTo(BoardShape.small());
        assertThat(options.seed()).isEqualTo(1);
        assertThat(options.org()).isEqualTo("fake-org");
        assertThat(options.project()).isEqualTo(1);
        assertThat(options.port()).isZero();
        assertThat(options.waitFactor()).isZero();
        assertThat(options.cost().waitFactor()).isZero();
    }

    // Prevents an argument from being read into the wrong option.
    @Test
    void everyArgumentIsRead() {
        var options =
                FakeGitHubMain.parse(
                        new String[] {
                            "--size", "large", "--seed", "42", "--org", "other-org",
                            "--project", "7", "--port", "18080", "--wait", "0.5"
                        });

        assertThat(options.shape()).isEqualTo(BoardShape.large());
        assertThat(options.seed()).isEqualTo(42);
        assertThat(options.org()).isEqualTo("other-org");
        assertThat(options.project()).isEqualTo(7);
        assertThat(options.port()).isEqualTo(18080);
        assertThat(options.cost().waitFactor()).isEqualTo(0.5);
    }

    // Prevents a shape file from being misread, so a board of a recorded shape is not made of
    // another's counts.
    @Test
    void aShapeFileIsRead(@TempDir Path folder) throws Exception {
        Path file = folder.resolve("shape.json");
        Files.writeString(
                file,
                """
                {"repositories":2,"items":10,"drafts":1,"issuesOffBoard":3,"closedShare":0.5,
                 "stories":2,"subIssuesPerStory":3.0,"blockedShare":0.1,"labelsPerRepository":4,
                 "labelsPerIssue":1.0,"commentsPerIssue":1.0,"bodyBytes":{"50":100,"90":200,"99":300},
                 "titleBytes":40,"statusOptions":5,"extraFields":2}
                """);

        var options = FakeGitHubMain.parse(new String[] {"--shape", file.toString()});

        assertThat(options.shape().repositories()).isEqualTo(2);
        assertThat(options.shape().items()).isEqualTo(10);
        assertThat(options.shape().bodyBytes()).containsEntry(90, 200);
    }

    // Prevents a mistyped or missing argument from starting a board nobody asked for.
    @Test
    void aWrongArgumentIsRefused() {
        assertThatIllegalArgumentException().isThrownBy(() -> FakeGitHubMain.parse(new String[0]));
        assertThatIllegalArgumentException()
                .isThrownBy(() -> FakeGitHubMain.parse(new String[] {"--size", "huge"}));
        assertThatIllegalArgumentException()
                .isThrownBy(
                        () ->
                                FakeGitHubMain.parse(
                                        new String[] {"--size", "small", "--shape", "x.json"}));
        assertThatIllegalArgumentException()
                .isThrownBy(() -> FakeGitHubMain.parse(new String[] {"--size", "small", "--seed"}));
        assertThatIllegalArgumentException()
                .isThrownBy(
                        () ->
                                FakeGitHubMain.parse(
                                        new String[] {"--size", "small", "--port", "x"}));
        assertThatIllegalArgumentException()
                .isThrownBy(
                        () ->
                                FakeGitHubMain.parse(
                                        new String[] {"--size", "small", "--colour", "1"}));
        assertThatIllegalArgumentException()
                .isThrownBy(
                        () -> FakeGitHubMain.parse(new String[] {"--shape", "no-such-shape.json"}));
    }

    // Prevents a caller from waiting forever for the fake, or the fake from outliving its caller:
    // it prints its base once it listens, answers there, and stops when its input closes.
    @Test
    void itPrintsItsBaseServesAndStopsWhenItsInputCloses() throws Exception {
        var options = FakeGitHubMain.parse(new String[] {"--size", "small"});
        var input = new PipedOutputStream();
        var stdin = new PipedInputStream(input);
        var printed = new PipedInputStream();
        var stdout = new PrintStream(new PipedOutputStream(printed), true, StandardCharsets.UTF_8);
        CompletableFuture<Void> running =
                CompletableFuture.runAsync(
                        () -> {
                            try {
                                FakeGitHubMain.run(HandBuiltBoard.make(), options, stdin, stdout);
                            } catch (Exception failure) {
                                throw new IllegalStateException(failure);
                            }
                        });

        String line =
                new BufferedReader(new InputStreamReader(printed, StandardCharsets.UTF_8))
                        .readLine();

        assertThat(line).matches("fake GitHub at http://127\\.0\\.0\\.1:\\d+/");
        URI base = URI.create(line.substring(FakeGitHubMain.LISTENING.length()));
        assertThat(base.getPort()).as("a free port, never 0").isPositive();
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        assertThat(
                        http.send(
                                        HttpRequest.newBuilder(base.resolve("_fake/served"))
                                                .build(),
                                        HttpResponse.BodyHandlers.ofString())
                                .statusCode())
                .isEqualTo(200);

        input.write("ignored\n".getBytes(StandardCharsets.UTF_8));
        assertThat(running).as("input that does not end keeps it running").isNotDone();
        input.close();
        running.get(10, TimeUnit.SECONDS);

        assertThatThrownBy(
                        () ->
                                http.send(
                                        HttpRequest.newBuilder(base.resolve("_fake/served"))
                                                .build(),
                                        HttpResponse.BodyHandlers.ofString()))
                .as("the port no longer answers")
                .isInstanceOf(ConnectException.class);
    }
}
