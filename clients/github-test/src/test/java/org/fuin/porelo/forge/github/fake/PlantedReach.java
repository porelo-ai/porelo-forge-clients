package org.fuin.porelo.forge.github.fake;

/** Breaks the package rule on purpose; only its test imports it. */
final class PlantedReach {
    private PlantedReach() {}

    static Object reach() {
        return new org.fuin.porelo.planted.Unlisted();
    }
}
