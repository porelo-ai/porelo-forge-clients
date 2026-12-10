package org.fuin.porelo.forge.github.fake;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;

/**
 * The fake's own HTTP/1.1 server on the loopback address: every answer's {@code Date} header is the
 * board's clock, which the JDK's server would overwrite with the real one, so a client that takes
 * GitHub's time from it sees the board's times as past once the board's clock moved on. Connections
 * are kept between requests; a request body comes by {@code Content-Length} or chunked; a handler
 * that answers nothing closes the connection, as GitHub's cut does.
 */
final class Wire implements AutoCloseable {
    /** Answers one request; an exchange left unanswered closes its connection. */
    interface Handler {
        /** Answers the exchange, or leaves it unanswered to cut the connection. */
        void handle(Exchange exchange) throws IOException;
    }

    /** The longest request line or header line read, 64 KB; a longer one closes the connection. */
    private static final int MOST_LINE = 64 * 1024;

    /** The most header lines of one request; more close the connection. */
    private static final int MOST_HEADERS = 200;

    /** The most of an unread body skipped to keep the connection; more close it. */
    private static final long MOST_SKIPPED = 1024 * 1024;

    private static final DateTimeFormatter DATE =
            DateTimeFormatter.ofPattern("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US)
                    .withZone(ZoneOffset.UTC);

    private final ServerSocket server;
    private final Supplier<Instant> clock;
    private final Handler handler;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final Set<Socket> open = ConcurrentHashMap.newKeySet();
    private volatile boolean closed;

    private Wire(ServerSocket server, Supplier<Instant> clock, Handler handler) {
        this.server = server;
        this.clock = clock;
        this.handler = handler;
    }

    /** Listens on the address given, port 0 for a free one, until closed. */
    static Wire start(InetSocketAddress address, Supplier<Instant> clock, Handler handler)
            throws IOException {
        ServerSocket server = new ServerSocket();
        try {
            server.bind(address);
        } catch (IOException failed) {
            server.close();
            throw failed;
        }
        Wire wire =
                new Wire(
                        server,
                        Objects.requireNonNull(clock, "clock"),
                        Objects.requireNonNull(handler, "handler"));
        wire.executor.execute(wire::accept);
        return wire;
    }

    /** The address listened on. */
    InetSocketAddress address() {
        return new InetSocketAddress(server.getInetAddress(), server.getLocalPort());
    }

    @Override
    public void close() {
        closed = true;
        try {
            server.close();
        } catch (IOException ignored) {
            // Closing a listening socket that fails leaves nothing to do.
        }
        for (Socket socket : open) closeQuietly(socket);
        executor.close();
    }

    private void accept() {
        while (!server.isClosed()) {
            Socket socket;
            try {
                socket = server.accept();
            } catch (IOException closed) {
                return;
            }
            open.add(socket);
            // A connection accepted while close() went past the open ones is closed here.
            if (closed) {
                open.remove(socket);
                closeQuietly(socket);
                return;
            }
            try {
                executor.execute(() -> serve(socket));
            } catch (RuntimeException shutDown) {
                open.remove(socket);
                closeQuietly(socket);
                return;
            }
        }
    }

    private void serve(Socket socket) {
        try (socket) {
            InputStream in = new BufferedInputStream(socket.getInputStream());
            OutputStream out = new BufferedOutputStream(socket.getOutputStream());
            while (true) {
                Exchange exchange = read(in, out);
                if (exchange == null) return;
                try {
                    handler.handle(exchange);
                } catch (RuntimeException failure) {
                    if (!exchange.answered) failed(exchange, failure);
                    return;
                }
                if (!exchange.answered || exchange.closing) return;
                if (!exchange.body.finish()) return;
            }
        } catch (IOException | RuntimeException broken) {
            // A broken connection or a handler's failure ends the connection; the client sees it.
        } finally {
            open.remove(socket);
        }
    }

    private @Nullable Exchange read(InputStream in, OutputStream out) throws IOException {
        String line = line(in);
        while (line != null && line.isEmpty()) line = line(in);
        if (line == null) return null;
        String[] parts = line.split(" ");
        if (parts.length != 3 || !parts[2].startsWith("HTTP/1.")) return null;
        Map<String, List<String>> headers = new LinkedHashMap<>();
        for (int count = 0; ; count++) {
            String header = line(in);
            if (header == null || count > MOST_HEADERS) return null;
            if (header.isEmpty()) break;
            int colon = header.indexOf(':');
            if (colon <= 0) return null;
            headers.computeIfAbsent(
                            header.substring(0, colon).trim().toLowerCase(Locale.ROOT),
                            name -> new ArrayList<>())
                    .add(header.substring(colon + 1).trim());
        }
        URI uri;
        try {
            uri = URI.create(parts[1]);
        } catch (IllegalArgumentException unreadable) {
            return null;
        }
        Body body = body(in, headers);
        if (body == null) return null;
        if ("100-continue".equalsIgnoreCase(first(headers, "expect"))) {
            out.write("HTTP/1.1 100 Continue\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
        }
        boolean close =
                "close".equalsIgnoreCase(first(headers, "connection"))
                        || parts[2].equals("HTTP/1.0");
        return new Exchange(parts[0], uri, headers, body, out, close);
    }

    private static @Nullable Body body(InputStream in, Map<String, List<String>> headers) {
        String encoding = first(headers, "transfer-encoding");
        if (encoding != null) {
            if (!encoding.equalsIgnoreCase("chunked")) return null;
            return new Body(new Chunked(in));
        }
        String length = first(headers, "content-length");
        if (length == null) return new Body(new Limited(in, 0));
        try {
            long size = Long.parseLong(length);
            return size < 0 ? null : new Body(new Limited(in, size));
        } catch (NumberFormatException unreadable) {
            return null;
        }
    }

    private static @Nullable String first(Map<String, List<String>> headers, String name) {
        List<String> values = headers.get(name);
        return values == null || values.isEmpty() ? null : values.getFirst();
    }

    /** One line up to CRLF, null at the end of the stream or past the longest line. */
    private static @Nullable String line(InputStream in) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        while (true) {
            int next = in.read();
            if (next < 0) return null;
            if (next == '\n') break;
            if (bytes.size() >= MOST_LINE) return null;
            bytes.write(next);
        }
        String line = bytes.toString(StandardCharsets.ISO_8859_1);
        return line.endsWith("\r") ? line.substring(0, line.length() - 1) : line;
    }

    /** Answers a handler's failure 500 with its words, so its caller sees why. */
    private static void failed(Exchange exchange, RuntimeException failure) throws IOException {
        String words = failure.getClass().getName() + ": " + failure.getMessage();
        exchange.closing = true;
        exchange.respond(
                500,
                Map.of("Content-Type", "text/plain; charset=utf-8"),
                words.getBytes(StandardCharsets.UTF_8));
    }

    private static void closeQuietly(Socket socket) {
        try {
            socket.close();
        } catch (IOException ignored) {
            // A socket that fails to close is gone either way.
        }
    }

    /** One request and its answer. */
    final class Exchange {
        private final String method;
        private final URI uri;
        private final Map<String, List<String>> headers;
        private final Body body;
        private final OutputStream out;
        private boolean closing;
        private boolean answered;

        private Exchange(
                String method,
                URI uri,
                Map<String, List<String>> headers,
                Body body,
                OutputStream out,
                boolean closing) {
            this.method = method;
            this.uri = uri;
            this.headers = Collections.unmodifiableMap(headers);
            this.body = body;
            this.out = out;
            this.closing = closing;
        }

        /** The request's method, as sent. */
        String method() {
            return method;
        }

        /** The request's target. */
        URI uri() {
            return uri;
        }

        /** The request's headers, each name in lower case, its values in the order sent. */
        Map<String, List<String>> headers() {
            return headers;
        }

        /** The first value of the header named, in any case, or null. */
        @Nullable String header(String name) {
            return first(headers, name.toLowerCase(Locale.ROOT));
        }

        /** The request's body, read at most once. */
        InputStream body() {
            return body.in;
        }

        /**
         * Sends the answer: its status, its headers, a {@code Date} of the board's clock, its
         * length and its body; a 204 or 304 carries no body, and the answer to a HEAD request none,
         * its length said.
         */
        void respond(int status, Map<String, String> fields, byte[] content) throws IOException {
            if (answered) throw new IllegalStateException("The exchange is answered already");
            answered = true;
            boolean bodiless = status == 204 || status == 304;
            boolean headOnly = method.equals("HEAD");
            StringBuilder head = new StringBuilder();
            head.append("HTTP/1.1 ")
                    .append(status)
                    .append(' ')
                    .append(reason(status))
                    .append("\r\n");
            fields.forEach(
                    (name, value) -> {
                        String lower = name.toLowerCase(Locale.ROOT);
                        if (lower.equals("date")
                                || lower.equals("content-length")
                                || lower.equals("transfer-encoding")
                                || lower.equals("connection")) return;
                        head.append(name).append(": ").append(value).append("\r\n");
                    });
            head.append("Date: ").append(DATE.format(clock.get())).append("\r\n");
            if (!bodiless) head.append("Content-Length: ").append(content.length).append("\r\n");
            if (closing) head.append("Connection: close\r\n");
            head.append("\r\n");
            out.write(head.toString().getBytes(StandardCharsets.ISO_8859_1));
            if (!bodiless && !headOnly) out.write(content);
            out.flush();
        }
    }

    private static String reason(int status) {
        return switch (status) {
            case 200 -> "OK";
            case 201 -> "Created";
            case 204 -> "No Content";
            case 304 -> "Not Modified";
            case 400 -> "Bad Request";
            case 401 -> "Unauthorized";
            case 403 -> "Forbidden";
            case 404 -> "Not Found";
            case 409 -> "Conflict";
            case 413 -> "Payload Too Large";
            case 422 -> "Unprocessable Entity";
            case 429 -> "Too Many Requests";
            case 500 -> "Internal Server Error";
            case 501 -> "Not Implemented";
            case 502 -> "Bad Gateway";
            case 503 -> "Service Unavailable";
            default -> "Status";
        };
    }

    /** A request body and what of it is left unread once the request is answered. */
    private static final class Body {
        final Remaining in;

        Body(Remaining in) {
            this.in = in;
        }

        /** Reads past what the handler left, so the next request starts clean; false to close. */
        boolean finish() throws IOException {
            return in.skipRest(MOST_SKIPPED);
        }
    }

    /** A body stream that can skip to its end. */
    private abstract static class Remaining extends InputStream {
        /** Skips the rest, at most the bytes given; false when more was left. */
        abstract boolean skipRest(long most) throws IOException;

        @Override
        public void close() {
            // The connection outlives the body; what is left is skipped once answered.
        }
    }

    /** A body of a known length. */
    private static final class Limited extends Remaining {
        private final InputStream in;
        private long left;

        Limited(InputStream in, long length) {
            this.in = in;
            this.left = length;
        }

        @Override
        public int read() throws IOException {
            if (left <= 0) return -1;
            int next = in.read();
            if (next >= 0) left--;
            return next;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            if (left <= 0) return -1;
            int read = in.read(buffer, offset, (int) Math.min(length, left));
            if (read > 0) left -= read;
            return read;
        }

        @Override
        boolean skipRest(long most) throws IOException {
            if (left > most) return false;
            while (left > 0) {
                long skipped = in.skip(left);
                if (skipped <= 0) {
                    if (in.read() < 0) return false;
                    skipped = 1;
                }
                left -= skipped;
            }
            return true;
        }
    }

    /** A chunked body. */
    private static final class Chunked extends Remaining {
        private final InputStream in;
        private long left;
        private boolean done;

        Chunked(InputStream in) {
            this.in = in;
        }

        private boolean next() throws IOException {
            if (done) return false;
            if (left == 0) {
                String size = line(in);
                if (size == null) throw new IOException("A chunked body ended early");
                int extension = size.indexOf(';');
                if (extension >= 0) size = size.substring(0, extension);
                size = size.trim();
                if (!size.matches("[0-9a-fA-F]{1,15}"))
                    throw new IOException("A chunk's size is unreadable");
                left = Long.parseLong(size, 16);
                if (left == 0) {
                    for (int count = 0; ; count++) {
                        String trailer = line(in);
                        if (trailer == null || count > MOST_HEADERS)
                            throw new IOException("A chunked body's trailer is unreadable");
                        if (trailer.isEmpty()) break;
                    }
                    done = true;
                    return false;
                }
            }
            return true;
        }

        private void endOfChunk() throws IOException {
            if (left == 0 && line(in) == null) throw new IOException("A chunk ended early");
        }

        @Override
        public int read() throws IOException {
            if (!next()) return -1;
            int value = in.read();
            if (value < 0) throw new IOException("A chunk ended early");
            left--;
            endOfChunk();
            return value;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            if (length == 0) return 0;
            if (!next()) return -1;
            int read = in.read(buffer, offset, (int) Math.min(length, left));
            if (read < 0) throw new IOException("A chunk ended early");
            left -= read;
            endOfChunk();
            return read;
        }

        @Override
        boolean skipRest(long most) throws IOException {
            long skipped = 0;
            byte[] buffer = new byte[8192];
            int read;
            while ((read = read(buffer, 0, buffer.length)) > 0) {
                skipped += read;
                if (skipped > most) return false;
            }
            return true;
        }
    }
}
