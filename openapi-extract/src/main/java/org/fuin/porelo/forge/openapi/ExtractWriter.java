package org.fuin.porelo.forge.openapi;

import com.fasterxml.jackson.core.util.DefaultIndenter;
import com.fasterxml.jackson.core.util.DefaultPrettyPrinter;
import com.fasterxml.jackson.core.util.Separators;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Locale;
import org.fuin.porelo.forge.openapi.Corrections.Addition;
import org.fuin.porelo.forge.openapi.Corrections.Setting;

/** Stamps an extract's provenance and writes its consistently formatted JSON atomically. */
final class ExtractWriter {
    private final ObjectMapper mapper;

    ExtractWriter(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    /**
     * Stamps where the extract came from, prints it with fixed indentation and replaces the output
     * file with it in one move.
     */
    void write(
            Path output,
            ObjectNode extract,
            URI source,
            String expectedDigest,
            List<Addition> additions,
            List<Setting> settings)
            throws IOException {
        ObjectNode info = Json.requireObject(extract.path("info"), "info");
        ObjectNode origin =
                info.putObject("x-extracted-from")
                        .put("source", source.toString())
                        .put("sha256", expectedDigest.toLowerCase(Locale.ROOT));
        if (!additions.isEmpty()) {
            var added = origin.putArray("added");
            additions.forEach(addition -> added.add(addition.schema() + "." + addition.property()));
        }
        if (!settings.isEmpty()) {
            var set = origin.putArray("set");
            settings.forEach(setting -> set.add(setting.schema() + "#" + setting.pointer()));
        }
        DefaultIndenter indenter = new DefaultIndenter("  ", "\n");
        DefaultPrettyPrinter printer =
                new DefaultPrettyPrinter()
                        .withObjectIndenter(indenter)
                        .withArrayIndenter(indenter)
                        .withSeparators(
                                Separators.createDefaultInstance()
                                        .withObjectFieldValueSpacing(Separators.Spacing.AFTER));
        String json = mapper.writer(printer).writeValueAsString(extract) + "\n";
        writeAtomically(output, json);
    }

    private static void writeAtomically(Path output, String json) throws IOException {
        Path absolute = output.toAbsolutePath().normalize();
        Path directory = absolute.getParent();
        if (directory == null) {
            throw new IOException("Output has no directory: " + output);
        }
        Path temporary = Files.createTempFile(directory, "openapi-extract-", ".json");
        try {
            Files.writeString(temporary, json, StandardCharsets.UTF_8);
            Files.move(
                    temporary,
                    absolute,
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }
}
