package org.fuin.porelo.forge.github;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * Holds every request to {@code Http.send}. Harm: a request sent past it, which no observer is told
 * of and which carries no trace.
 */
class GitHubSendingTest {
    /** Naming the redirect policy sends nothing; any other use of the JDK's client could. */
    private static final Pattern CLIENT = Pattern.compile("\\bHttpClient\\b(?!\\.Redirect\\b)");

    /**
     * A send on anything but the field {@code http}, which can only be an {@code Http}, and {@code
     * sending}, which hands a write's parts to this client.
     */
    private static final Pattern SEND =
            Pattern.compile("(?<!\\bhttp|\\bsending)(\\.|::)(send|sendAsync)\\b(?!\\.)");

    private static final Pattern COMMENT = Pattern.compile("(?s)/\\*.*?\\*/|(?m)^\\s*//.*$");

    @Test
    void noMainSourceSendsButThroughHttp() throws Exception {
        List<Path> sources;
        try (var files = Files.walk(Path.of("src/main/java"))) {
            sources = files.filter(file -> file.toString().endsWith(".java")).toList();
        }
        assertThat(sources)
                .extracting(file -> file.getFileName().toString())
                .as("the search reads the client")
                .contains("GitHubClient.java");
        for (Path source : sources) {
            assertThat(sends(Files.readString(source))).as("sends in %s", source).isEmpty();
        }
    }

    @Test
    void theSearchFindsAPlantedSend() {
        for (String planted :
                List.of(
                        "import java.net.http.HttpClient;",
                        "HttpClient.newHttpClient();",
                        "client.send(request, body);",
                        "client\n        .send(request, body);",
                        "transport().sendAsync(request, body);",
                        "Sender sender = client::send;")) {
            assertThat(sends(planted)).as("found in: %s", planted).isNotEmpty();
        }
        for (String allowed :
                List.of(
                        "import java.net.http.HttpClient.Redirect;",
                        "http.send(route, request, body);",
                        "/** The {@code HttpClient} it was given. */",
                        "    // Not client.send(request).")) {
            assertThat(sends(allowed)).as("not found in: %s", allowed).isEmpty();
        }
    }

    private static List<String> sends(String source) {
        // A call may be broken before its dot.
        String code = COMMENT.matcher(source).replaceAll("").replaceAll("\\s*(\\.|::)\\s*", "$1");
        List<String> found = new ArrayList<>();
        for (Pattern pattern : List.of(CLIENT, SEND)) {
            pattern.matcher(code).results().forEach(hit -> found.add(hit.group()));
        }
        return found;
    }
}
