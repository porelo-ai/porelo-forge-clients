package org.fuin.porelo.forge.common;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Cleans texts that hold what no message may show. */
class ForgeWordsTest {
    private static final List<String> LENT = List.of("tok", "tok-long", "p w/1", "");

    // Prevents a credential from reaching a message, whole, in part or encoded.
    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            value = {
                "bad tok here|bad *** here",
                "the longer one: tok-long.|the longer one: ***.",
                "Bearer tok,tok|Bearer ***,***",
                "as in a URL: p+w%2F1|as in a URL: ***",
                "in its path: p%20w%2F1|in its path: ***",
                "in small: p%20w%2f1 p+w%2f1|in small: *** ***",
                "https://user:pass@host/a@b|https://***@host/a@b",
                "https://a@b@host|https://***@host",
                "mail a@b.example|mail a@b.example"
            })
    void lentValuesAndUserInformationAreHidden(String text, String clean) {
        assertThat(ForgeWords.clean(text, LENT)).as("the cleaned text").isEqualTo(clean);
    }

    // Prevents a one-character secret from being replaced inside what replaced another.
    @Test
    void aReplacementIsNotReplacedAgain() {
        assertThat(ForgeWords.clean("a*b", List.of("*", "a"))).as("one pass").isEqualTo("******b");
        assertThat(ForgeWords.clean("https://me:pass@host/", List.of("https://")))
                .as("a value that ends before a URL's user information")
                .isEqualTo("******@host/");
    }

    // Prevents a forge's text from forging a line of a log or turning the text on a screen.
    @Test
    void whatIsNotSeenBecomesASpace() {
        assertThat(ForgeWords.clean("a\nb\u001b[31m\u202ec\u200bd\u2028e\u0085f", List.of()))
                .as("controls, bidi, zero-width and line separators")
                .isEqualTo("a b [31m c d e f");
    }

    // Prevents a page of text in a message, and half a character at its end.
    @Test
    void theTextIsCutAfterAWholeCodePoint() {
        String whole = "x".repeat(999) + "\ud83d\ude00";
        assertThat(ForgeWords.clean(whole, List.of())).as("1000 fit").isEqualTo(whole);
        assertThat(ForgeWords.clean(whole + "\ud83d\ude00", List.of()))
                .as("the one after is cut whole")
                .isEqualTo(whole);
    }

    // Prevents the cut from sparing the part of a credential that lies before it.
    @Test
    void aCredentialAcrossTheCutIsHiddenFirst() {
        assertThat(ForgeWords.clean("x".repeat(998) + "secret-value", List.of("secret-value")))
                .as("hidden, then cut")
                .isEqualTo("x".repeat(998) + "**");
    }
}
