package org.fuin.porelo.forge.github.fake;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.io.IOException;
import java.io.InputStream;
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

    /** The largest shape file read, 1 MB; a recorded shape is a few hundred bytes. */
    static final int MOST_BYTES = 1024 * 1024;

    private Shapes() {}

    /**
     * Reads a shape written by {@link #write}; a file above 1 MB is refused before more of it is
     * read, and a shape past {@link BoardShape}'s bounds fails as unreadable.
     *
     * @throws IllegalArgumentException when the file is larger than 1 MB
     */
    public static BoardShape read(Path file) throws IOException {
        byte[] bytes;
        try (InputStream in = Files.newInputStream(file)) {
            bytes = in.readNBytes(MOST_BYTES + 1);
        }
        if (bytes.length > MOST_BYTES)
            throw new IllegalArgumentException(
                    "The shape " + file + " is larger than 1 MB (" + MOST_BYTES + " bytes)");
        return JSON.readValue(bytes, BoardShape.class);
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
