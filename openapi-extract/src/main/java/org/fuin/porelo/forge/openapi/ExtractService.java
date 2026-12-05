package org.fuin.porelo.forge.openapi;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import org.fuin.porelo.forge.openapi.Corrections.Addition;
import org.fuin.porelo.forge.openapi.Corrections.Replacement;
import org.fuin.porelo.forge.openapi.Corrections.Setting;

/** Fetches a pinned description and writes its extract, or checks an extract, step by step. */
final class ExtractService {
    private final OpenApiExtract.Downloader downloader;
    private final ObjectMapper mapper =
            new ObjectMapper()
                    .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                    .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                    .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private final Corrections corrections = new Corrections(mapper);
    private final ExtractWriter writer = new ExtractWriter(mapper);

    ExtractService(OpenApiExtract.Downloader downloader) {
        this.downloader = downloader;
    }

    void fetch(
            URI source,
            String expectedDigest,
            Path output,
            List<Replacement> replacements,
            List<Addition> additions,
            List<Setting> settings,
            Selection selection)
            throws IOException, InterruptedException {
        byte[] bytes = download(source, expectedDigest);
        String text = Corrections.replace(new String(bytes, StandardCharsets.UTF_8), replacements);
        OpenApiDocument document = new OpenApiDocument(parse(text));
        ObjectNode extract = document.extract(selection);
        corrections.correct(extract, additions, settings);
        new OpenApiDocument(extract).check(selection);
        writer.write(output, extract, source, expectedDigest, additions, settings);
    }

    private byte[] download(URI source, String expectedDigest)
            throws IOException, InterruptedException {
        HttpsSource.validate(source);
        if (!expectedDigest.matches("[a-fA-F0-9]{64}")) {
            throw new IllegalArgumentException(
                    "SHA-256 must contain exactly 64 hexadecimal digits");
        }
        byte[] bytes = downloader.download(source);
        String actualDigest = sha256(bytes);
        if (!actualDigest.equalsIgnoreCase(expectedDigest)) {
            throw new Problems(
                    List.of(
                            "SHA-256 mismatch: expected "
                                    + expectedDigest
                                    + ", actual "
                                    + actualDigest));
        }
        return bytes;
    }

    void check(Path extract, Selection selection) throws IOException {
        new OpenApiDocument(parse(Files.readString(extract, StandardCharsets.UTF_8)))
                .check(selection);
    }

    private ObjectNode parse(String text) throws IOException {
        return Json.requireObject(mapper.readTree(text), "description");
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 is unavailable", ex);
        }
    }
}
