package org.fuin.porelo.forge.openapi;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

/** Runs the extract tool as its command line does, over fixtures, for the tests. */
final class ExtractRuns {
    static final String SOURCE = "https://example.org/api.json";

    private ExtractRuns() {}

    static Result fetch(byte[] source, Path output, String operation, String... extra)
            throws Exception {
        return fetchWithDigest(source, output, digest(source), operation, extra);
    }

    static Result fetchWithDigest(
            byte[] source, Path output, String digest, String operation, String... extra)
            throws Exception {
        List<String> args = fetchArguments(output, digest, operation);
        args.addAll(List.of(extra));
        return run(args, uri -> source);
    }

    static List<String> fetchArguments(Path output, String digest, String operation) {
        return new ArrayList<>(
                List.of(
                        "fetch",
                        "--source",
                        SOURCE,
                        "--sha256",
                        digest,
                        "--out",
                        output.toString(),
                        "--operation",
                        operation));
    }

    static Result run(List<String> args, OpenApiExtract.Downloader downloader) throws Exception {
        ByteArrayOutputStream error = new ByteArrayOutputStream();
        try (PrintStream stream = new PrintStream(error, true, StandardCharsets.UTF_8)) {
            int status = OpenApiExtract.run(args.toArray(String[]::new), downloader, stream);
            return new Result(status, error.toString(StandardCharsets.UTF_8));
        }
    }

    static byte[] fixture(String name) throws IOException {
        try (var input = ExtractRuns.class.getResourceAsStream("/" + name)) {
            if (input == null) {
                throw new IOException("Missing fixture: " + name);
            }
            return input.readAllBytes();
        }
    }

    static String digest(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    record Result(int status, String error) {}
}
