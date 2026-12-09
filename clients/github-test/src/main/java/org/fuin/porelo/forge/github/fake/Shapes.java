package org.fuin.porelo.forge.github.fake;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * Reads and writes a {@link BoardShape} as JSON, so the shape the recorder took of a real board
 * reaches a test that generates a board like it.
 */
public final class Shapes {
    private static final ObjectMapper JSON =
            new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

    private Shapes() {}

    /** Reads a shape written by {@link #write}. */
    public static BoardShape read(Path file) throws IOException {
        return JSON.readValue(file.toFile(), BoardShape.class);
    }

    /**
     * Writes a shape, replacing what the file held; a file that exists keeps its permissions, so a
     * caller may create it owner-only first.
     */
    public static void write(BoardShape shape, Path file) throws IOException {
        try (var out =
                Files.newOutputStream(
                        file,
                        StandardOpenOption.CREATE,
                        StandardOpenOption.TRUNCATE_EXISTING,
                        StandardOpenOption.WRITE)) {
            JSON.writeValue(out, shape);
        }
    }
}
