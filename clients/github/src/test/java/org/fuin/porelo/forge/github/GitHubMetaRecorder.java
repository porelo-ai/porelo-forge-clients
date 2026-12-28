package org.fuin.porelo.forge.github;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.http.HttpClient;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.forge.github.model.ApiOverview;
import org.fuin.porelo.forge.http.Http;
import org.fuin.porelo.forge.http.HttpObserver;
import org.fuin.porelo.forge.http.Retry;

/**
 * Records or checks {@code meta} alone: one request to GitHub, which carries no token, and nothing
 * else, so no run of the other recorders repeats it.
 */
public final class GitHubMetaRecorder {
    static final String NAME = "meta";
    private static final String HOST_KEYS = "ssh_keys";
    private static final ObjectMapper JSON = new ObjectMapper();

    private GitHubMetaRecorder() {}

    /** Runs {@code record <directory>} or {@code check}. */
    public static void main(String[] args) throws Exception {
        boolean record = args.length == 2 && args[0].equals("record");
        if (!record && !(args.length == 1 && args[0].equals("check")))
            throw new IllegalArgumentException("Expected record <directory> or check");
        try (var http =
                HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()) {
            var transport = new RecordingHttpClient(http);
            var meta = read(transport);
            if (record) {
                var directory =
                        GitHubRecorder.checkedDirectory(
                                Path.of(args[1]).toAbsolutePath().normalize());
                var capture = new GitHubScenario.Capture(NAME, recording(transport.take()));
                GitHubRecorder.writeAll(
                        directory, List.of(capture), new RecordingScrubber(List.of(), Map.of()));
            }
            System.out.println("meta read strictly, " + meta.sshKeys().size() + " host keys");
        }
    }

    /** Reads the call strictly and fails unless GitHub names its host keys and fingerprints. */
    static ApiOverview read(HttpClient http) {
        var meta =
                new GitHubClient(
                                GitHubFixture.BASE,
                                GitHubFixture.WEB,
                                new Http(http, HttpObserver.NONE),
                                Strictness.STRICT)
                        .withRetry(Retry.NONE)
                        .meta();
        assertThat(meta.sshKeys()).as("GitHub publishes its ssh host keys").isNotEmpty();
        assertThat(meta.sshKeyFingerprints()).as("GitHub publishes their fingerprints").isNotNull();
        return meta;
    }

    private static ObjectNode recording(List<ObjectNode> exchanges) throws Exception {
        if (exchanges.size() != 1)
            throw new IllegalStateException("meta exchanged " + exchanges.size() + " answers");
        var exchange = exchanges.getFirst().deepCopy();
        exchange.put("body", shortened(JSON.readTree(exchange.path("body").asText())).toString());
        var recording = exchange.deepCopy();
        recording.set("exchanges", JSON.createArrayNode().add(exchange));
        return recording;
    }

    /**
     * The answer with the first entry alone of every list but the host keys: GitHub's address
     * ranges are long and change often.
     */
    static JsonNode shortened(JsonNode answer) {
        for (var field : answer.properties()) {
            if (field.getValue() instanceof ArrayNode list) {
                while (!field.getKey().equals(HOST_KEYS) && list.size() > 1)
                    list.remove(list.size() - 1);
            } else {
                shortened(field.getValue());
            }
        }
        return answer;
    }
}
