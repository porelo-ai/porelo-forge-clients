package org.fuin.porelo.forge.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Harm: a request that reaches another endpoint than its route says, under the caller's token. */
class RouteTest {
    private static final Route REF = new Route("forge", "GET", "/repos/{owner}/git/{ref}");

    @Test
    void argumentsArePutInAsTheCallerEncodedThem() {
        assertThat(REF.path("a%2Eb", "heads/fix/v1%2E0"))
                .as("a dot and a reference with a slash")
                .isEqualTo("/repos/a%2Eb/git/heads/fix/v1%2E0");
        assertThat(new Route("forge", "GET", "/{username}.keys").path("octo"))
                .as("a parameter inside a segment")
                .isEqualTo("/octo.keys");
        assertThat(new Route("forge", "GET", "/c/{basehead}").path("main...fix"))
                .as("dots that are no segment")
                .isEqualTo("/c/main...fix");
        assertThat(REF.path("{ref}", "$1"))
                .as("an argument that looks like a parameter or a group")
                .isEqualTo("/repos/{ref}/git/$1");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "",
                " ",
                ".",
                "..",
                "%2E%2e",
                ".%2e",
                "a/../b",
                "a/%2e%2E/b",
                "a//b",
                "/a",
                "a/",
                "a?b",
                "a#b",
                "a b",
                "a%",
                "a%2",
                "a%zz",
                "a\nb"
            })
    void anArgumentThatIsNotOneEncodedPartIsRefusedUnnamed(String argument) {
        assertThatThrownBy(() -> REF.path("secret-owner", argument))
                .as("the argument '%s'", argument)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage(
                        "An argument of /repos/{owner}/git/{ref} is blank, a dot segment or not"
                                + " encoded");
    }

    @Test
    void aWrongCountIsRefused() {
        assertThatThrownBy(() -> REF.path("a"))
                .as("too few")
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> REF.path("a", "b", "c"))
                .as("too many")
                .isInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "repos", "https://host/x", "/a?b=c", "/a#b", "/{a", "/a b"})
    void aTemplateThatIsNoPathIsRefused(String template) {
        assertThatThrownBy(() -> new Route("forge", "GET", template))
                .as("an address or a query would reach the observer")
                .isInstanceOf(IllegalArgumentException.class);
    }
}
