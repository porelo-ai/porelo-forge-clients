package org.fuin.porelo.forge.github.fake;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** The fake's own HTTP server, as a client of the JDK sees it. */
class WireTest {
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    /**
     * Echoes a request's body; on {@code /path} answers the path without reading the body; on
     * {@code /fail} fails.
     */
    private static Wire echo(AtomicReference<Instant> clock) throws Exception {
        return Wire.start(
                new InetSocketAddress(InetAddress.getLoopbackAddress(), 0),
                clock::get,
                exchange -> {
                    String path = exchange.uri().getPath();
                    if (path.equals("/fail")) throw new IllegalStateException("echo marker");
                    byte[] content =
                            path.startsWith("/path")
                                    ? path.getBytes(StandardCharsets.UTF_8)
                                    : exchange.body().readAllBytes();
                    exchange.respond(200, Map.of("Content-Type", "text/plain"), content);
                });
    }

    /** One answer read from a raw connection: its status line and its body. */
    private record Answer(String status, String body) {}

    private static Answer answer(InputStream in) throws IOException {
        String status = line(in);
        int length = 0;
        for (String header = line(in); !header.isEmpty(); header = line(in)) {
            if (header.toLowerCase(java.util.Locale.ROOT).startsWith("content-length:"))
                length = Integer.parseInt(header.substring(header.indexOf(':') + 1).trim());
        }
        return new Answer(status, new String(in.readNBytes(length), StandardCharsets.UTF_8));
    }

    private static String line(InputStream in) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        for (int next = in.read(); next != '\n'; next = in.read()) {
            if (next < 0) throw new IOException("The connection closed");
            if (next != '\r') bytes.write(next);
        }
        return bytes.toString(StandardCharsets.ISO_8859_1);
    }

    private static void write(OutputStream out, String raw) throws IOException {
        out.write(raw.getBytes(StandardCharsets.ISO_8859_1));
        out.flush();
    }

    // Prevents a body the handler leaves unread, or one sent in chunks, from being read as the
    // next request on the same connection, which would answer a request nobody sent.
    @Test
    void theNextRequestOnAConnectionStartsAfterTheBodyReadOrNot() throws Exception {
        try (Wire wire = echo(new AtomicReference<>(Instant.EPOCH));
                Socket socket = new Socket()) {
            socket.connect(wire.address());
            socket.setSoTimeout(10_000);
            OutputStream out = socket.getOutputStream();
            InputStream in = socket.getInputStream();
            String hidden = "GET /path/hidden HTTP/1.1\r\nHost: x\r\n\r\n";

            write(
                    out,
                    "POST /path/first HTTP/1.1\r\nHost: x\r\nContent-Length: "
                            + hidden.length()
                            + "\r\n\r\n"
                            + hidden);
            Answer first = answer(in);
            write(
                    out,
                    "POST /echo HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: chunked\r\n\r\n"
                            + "5\r\necho \r\n6\r\nmarker\r\n0\r\n\r\n");
            Answer second = answer(in);
            write(out, "GET /path/third HTTP/1.1\r\nHost: x\r\n\r\n");
            Answer third = answer(in);

            assertThat(List.of(first.body(), second.body(), third.body()))
                    .as("each request answered once, on the one connection, the hidden one never")
                    .containsExactly("/path/first", "echo marker", "/path/third");
        }
    }

    // Prevents a failing handler from reading to its caller as a connection closed, which hides
    // the failure's words.
    @Test
    void aHandlersFailureIsAnswered500WithItsWords() throws Exception {
        try (Wire wire = echo(new AtomicReference<>(Instant.EPOCH))) {
            HttpRequest request =
                    HttpRequest.newBuilder(FakeGitHub.base(wire.address()).resolve("fail"))
                            .GET()
                            .build();

            HttpResponse<String> answer = HTTP.send(request, HttpResponse.BodyHandlers.ofString());

            assertThat(answer.statusCode()).isEqualTo(500);
            assertThat(answer.body()).as("the failure's words").contains("echo marker");
        }
    }

    private static URI uri(Wire wire) {
        return FakeGitHub.base(wire.address()).resolve("echo");
    }

    // Prevents the JDK's client, which sends a body of unknown length in chunks, from having it
    // read as empty or garbled.
    @Test
    void aChunkedBodyOfTheJdksClientIsReadWhole() throws Exception {
        try (Wire wire = echo(new AtomicReference<>(Instant.EPOCH))) {
            byte[] sent = "echo marker ".repeat(5_000).getBytes(StandardCharsets.UTF_8);
            HttpRequest chunked =
                    HttpRequest.newBuilder(uri(wire))
                            .POST(
                                    HttpRequest.BodyPublishers.ofInputStream(
                                            () -> new ByteArrayInputStream(sent)))
                            .build();
            HttpRequest sized =
                    HttpRequest.newBuilder(uri(wire))
                            .POST(HttpRequest.BodyPublishers.ofString("echo marker"))
                            .build();

            HttpResponse<byte[]> first =
                    HTTP.send(chunked, HttpResponse.BodyHandlers.ofByteArray());
            HttpResponse<String> second = HTTP.send(sized, HttpResponse.BodyHandlers.ofString());

            assertThat(first.body()).as("the chunked body, whole").isEqualTo(sent);
            assertThat(second.body()).as("the next request, whole").isEqualTo("echo marker");
        }
    }

    // Prevents an answer from carrying the real time where the board's clock stands elsewhere.
    @Test
    void everyAnswerIsDatedByTheClockGiven() throws Exception {
        AtomicReference<Instant> clock =
                new AtomicReference<>(Instant.parse("2031-02-03T04:05:06Z"));
        try (Wire wire = echo(clock)) {
            HttpRequest request = HttpRequest.newBuilder(uri(wire)).GET().build();

            HttpResponse<String> answer = HTTP.send(request, HttpResponse.BodyHandlers.ofString());

            assertThat(answer.headers().allValues("Date"))
                    .as("one Date, the clock's")
                    .containsExactly("Mon, 03 Feb 2031 04:05:06 GMT");
        }
    }
}
