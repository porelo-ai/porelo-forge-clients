package org.fuin.porelo.forge.forgejo;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.File;
import java.net.URISyntaxException;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/** Holds the moved cases to what the module asks of a recording. */
class RecordedCasesTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    // A case without its test would be carried along and prove nothing.
    @Test
    void theRecordedCasesAreExactlyTheOnesTheTestsReplay() throws URISyntaxException {
        File directory =
                new File(
                        Objects.requireNonNull(
                                        RecordedCasesTest.class.getResource("/recordings/cases"))
                                .toURI());
        assertThat(
                        Arrays.stream(Objects.requireNonNull(directory.list()))
                                .map(name -> name.replaceFirst("\\.json$", ""))
                                .sorted()
                                .toList())
                .as("every case file is one the tests replay, and none is missing")
                .containsExactlyElementsOf(RecordedCase.ALL.stream().sorted().toList());
    }

    static List<String> cases() {
        return RecordedCase.ALL;
    }

    // A credential or a private address in a committed recording would leak it.
    @ParameterizedTest(name = "{0} is scrubbed")
    @MethodSource("cases")
    void everyCaseIsScrubbedAsTheRecorderScrubs(String name) throws Exception {
        try (var input =
                RecordedCasesTest.class.getResourceAsStream(
                        "/recordings/cases/" + name + ".json")) {
            JsonNode recording = JSON.readTree(input);
            assertThat(new RecordingScrubber(List.of()).scrub(recording))
                    .as("%s is unchanged by the recorder's scrubber", name)
                    .isEqualTo(recording);
            assertThat(recording.toString())
                    .as("%s names no loopback, private or other example host", name)
                    .doesNotContain("127.0.0.1", "localhost", ".invalid", "forge.example");
            for (JsonNode exchange : recording.path("exchanges")) {
                assertThat(
                                exchange.path("recorded").asBoolean()
                                        ? exchange.path("source").isTextual()
                                        : exchange.path("why").isTextual())
                        .as("%s: a recorded exchange names its source, one made by hand why", name)
                        .isTrue();
            }
        }
    }
}
