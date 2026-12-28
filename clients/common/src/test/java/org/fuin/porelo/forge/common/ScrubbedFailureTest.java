package org.fuin.porelo.forge.common;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.ConnectException;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Copies failures of a transport and reads what the copies show. */
class ScrubbedFailureTest {
    private static final List<String> LENT = List.of("planted-token");

    // Prevents a credential in any link from reaching a log, and the cause from being lost.
    @Test
    void everyLinkIsCopiedWithItsClassItsPlaceAndACleanedMessage() {
        IOException original =
                new IOException(
                        "sent planted-token",
                        new ConnectException("to https://me:planted-token@host/"));
        original.addSuppressed(new IllegalStateException("closing planted-token"));

        ScrubbedFailure copy = ScrubbedFailure.of(original, LENT);

        assertThat(copy.toString()).as("the failure").isEqualTo("java.io.IOException: sent ***");
        assertThat(copy.getStackTrace())
                .as("where it happened")
                .isEqualTo(original.getStackTrace());
        assertThat(copy.getCause())
                .as("its cause")
                .hasToString("java.net.ConnectException: to https://***@host/");
        assertThat(copy.getSuppressed())
                .as("what was suppressed")
                .singleElement()
                .hasToString("java.lang.IllegalStateException: closing ***");
        assertThat(printed(copy)).as("the printed trace").doesNotContain("planted-token");
    }

    // Prevents a failure without a message from showing a made-up one.
    @Test
    void aFailureWithoutAMessageShowsItsClassAlone() {
        assertThat(ScrubbedFailure.of(new InterruptedException(), LENT))
                .as("the copy")
                .hasToString("java.lang.InterruptedException")
                .hasNoCause();
    }

    // Prevents a hang or an overflow on a chain that ends nowhere or late.
    @Test
    void aCycleAndAVeryLongChainEnd() {
        IOException first = new IOException("first");
        IOException second = new IOException("second", first);
        first.initCause(second);
        ScrubbedFailure copy = ScrubbedFailure.of(first, LENT);
        assertThat(copy.getCause())
                .as("the second link")
                .hasToString("java.io.IOException: second");
        assertThat(copy.getCause()).as("where the cycle closes").hasNoCause();

        Exception deep = new IOException("0");
        for (int link = 1; link < 100_000; link++) deep = new IOException("" + link, deep);
        assertThat(printed(ScrubbedFailure.of(deep, LENT)))
                .as("a chain of 100000")
                .contains("99999", "99900")
                .doesNotContain("99899");
    }

    // Prevents the reason of a failure from being lost where it was suppressed as well.
    @Test
    void aCauseThatWasAlsoSuppressedStaysACause() {
        IOException reason = new IOException("reason");
        IOException original = new IOException("outer", new IOException("inner", reason));
        original.addSuppressed(reason);
        assertThat(ScrubbedFailure.of(original, LENT).getCause().getCause())
                .as("the last cause")
                .hasToString("java.io.IOException: reason");
    }

    private static String printed(Throwable failure) {
        StringWriter text = new StringWriter();
        failure.printStackTrace(new PrintWriter(text, true));
        return text.toString();
    }
}
