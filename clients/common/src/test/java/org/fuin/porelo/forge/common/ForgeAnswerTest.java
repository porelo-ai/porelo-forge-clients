package org.fuin.porelo.forge.common;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpHeaders;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Reads answers of a forge and renders them. */
class ForgeAnswerTest {
    private static final Instant NOW = Instant.parse("2030-01-01T00:00:00Z");

    // Prevents the forge's own words from being lost to the person who reads the failure.
    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            quoteCharacter = '`',
            value = {
                "{\"message\":\"m\",\"error\":\"e\"}|HTTP 400 (e: m)",
                "{\"message\":\"m\",\"errcode\":\"E\",\"code\":7,\"error\":\"e\"}|HTTP 400 (E: m)",
                "{\"message\":\"m\",\"code\":7}|HTTP 400 (7: m)",
                "{\"error\":\"e\",\"error_description\":\"d\"}|HTTP 400 (e: d)",
                "{\"errorMessage\":\"m\"}|HTTP 400 (m)",
                "{\"errors\":[{\"message\":\"m\"}]}|HTTP 400 (m)",
                "{\"error\":\"e\"}|HTTP 400 (e)",
                "{\"errcode\":\"E\",\"error\":\"e\"}|HTTP 400 (E: e)",
                "{\"code\":\"E\"}|HTTP 400 (E)",
                "{\"message\":{\"a\":1},\"code\":[1]}|HTTP 400",
                "{\"message\":\" \",\"error\":\"e\"}|HTTP 400 (e)",
                "{}|HTTP 400",
                "``|HTTP 400",
                "<!DOCTYPE html><p>secret page|HTTP 400 (an HTML page)",
                "plain words|HTTP 400 (plain words)"
            })
    void anAnswerIsRenderedInOneFormat(String body, String rendered) {
        assertThat(read(400, Map.of(), body, List.of()).rendered())
                .as("the rendered answer")
                .isEqualTo(rendered);
    }

    // Prevents a page of a proxy, or a second line, from standing in a message.
    @Test
    void anyOtherBodyGivesItsFirstLineAndAPageItsName() {
        assertThat(read(502, Map.of(), "\n  \n first \nsecond", List.of()).message())
                .as("the first line that is not blank")
                .isEqualTo("first");
        assertThat(
                        read(
                                        502,
                                        Map.of("content-type", "Text/HTML; charset=utf-8"),
                                        "hi",
                                        List.of())
                                .message())
                .as("a page by its type")
                .isEqualTo("an HTML page");
    }

    // Prevents a secret that holds a line break, or stands in any member, from being shown.
    @Test
    void theTextsAreCleanedOfWhatWasLent() {
        assertThat(read(400, Map.of(), "no pass\nword here", List.of("pass\nword")).message())
                .as("hidden before the line is chosen")
                .isEqualTo("no *** here");
        assertThat(
                        read(
                                        400,
                                        Map.of(),
                                        "{\"code\":\"tok\",\"message\":\"tok \\u202e\"}",
                                        List.of("tok"))
                                .rendered())
                .as("code and message")
                .isEqualTo("HTTP 400 (***: ***  )");
        assertThat(new ForgeAnswer(400, null, "a\nb", null).message())
                .as("made by hand")
                .isEqualTo("a b");
    }

    // Prevents a caller from asking again before the time the forge named.
    @Test
    void theWaitIsInWholeSecondsRoundedUp() {
        assertThat(read(429, Map.of("retry-after", "30"), "", List.of()).rendered())
                .as("the wait asked")
                .isEqualTo("HTTP 429, retry after 30 s");
        assertThat(
                        read(
                                        403,
                                        Map.of(
                                                "x-ratelimit-remaining",
                                                "0",
                                                "x-ratelimit-reset",
                                                "" + (NOW.getEpochSecond() + 9)),
                                        "",
                                        List.of())
                                .retryAfter())
                .as("until a spent limit's reset")
                .isEqualTo(Duration.ofSeconds(9));
        assertThat(new ForgeAnswer(429, null, null, Duration.ofMillis(1001)).retryAfter())
                .as("rounded up")
                .isEqualTo(Duration.ofSeconds(2));
    }

    private static ForgeAnswer read(
            int status, Map<String, String> headers, String body, List<String> lent) {
        Map<String, List<String>> all = new java.util.HashMap<>();
        headers.forEach((name, value) -> all.put(name, List.of(value)));
        return ForgeAnswer.read(
                status, HttpHeaders.of(all, (name, value) -> true), body, NOW, lent);
    }
}
