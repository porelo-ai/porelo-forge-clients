package org.fuin.porelo.forge.github.fake;

import java.time.Clock;

/**
 * Makes a board of a shape from a seed: the same shape and seed always make the same board, ids,
 * numbers, texts and order included.
 */
public final class BoardGenerator {
    private BoardGenerator() {}

    /** A board of the organization's project, of the shape given, made from the seed. */
    public static Board generate(
            String org, int projectNumber, BoardShape shape, long seed, Clock clock) {
        throw new UnsupportedOperationException("Not built yet");
    }
}
