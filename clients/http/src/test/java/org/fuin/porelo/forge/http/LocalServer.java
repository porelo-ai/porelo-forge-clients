package org.fuin.porelo.forge.http;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Answers every connection with the same bytes and closes it, so an answer can break off; keeps
 * each request as it came, its framing headers included.
 */
final class LocalServer implements AutoCloseable {
    final List<String> requests = new CopyOnWriteArrayList<>();
    private final ServerSocket socket;
    private final byte[] answer;

    LocalServer(String answer) throws IOException {
        this.answer = answer.getBytes(StandardCharsets.UTF_8);
        socket = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        Thread.ofVirtual().start(this::serve);
    }

    static String ok(String body, String... headers) {
        StringBuilder answer = new StringBuilder("HTTP/1.1 200 OK\r\nConnection: close\r\n");
        for (String header : headers) answer.append(header).append("\r\n");
        return answer + "Content-Length: " + body.length() + "\r\n\r\n" + body;
    }

    int port() {
        return socket.getLocalPort();
    }

    URI address(String pathAndQuery) {
        return URI.create("http://127.0.0.1:" + port() + pathAndQuery);
    }

    private void serve() {
        while (!socket.isClosed()) {
            try (Socket connection = socket.accept()) {
                requests.add(read(connection.getInputStream()));
                connection.getOutputStream().write(answer);
                connection.getOutputStream().flush();
            } catch (IOException closed) {
                // The test ended or its client went away; the next connection is served.
            }
        }
    }

    private static String read(InputStream in) throws IOException {
        StringBuilder request = new StringBuilder();
        while (request.indexOf("\r\n\r\n") < 0) request.append(next(in));
        String head = request.toString();
        if (head.toLowerCase(java.util.Locale.ROOT).contains("transfer-encoding: chunked")) {
            while (!request.toString().endsWith("0\r\n\r\n")) request.append(next(in));
        } else {
            int length =
                    head.lines()
                            .filter(
                                    line ->
                                            line.toLowerCase(java.util.Locale.ROOT)
                                                    .startsWith("content-length:"))
                            .mapToInt(line -> Integer.parseInt(line.substring(15).strip()))
                            .findFirst()
                            .orElse(0);
            for (int i = 0; i < length; i++) request.append(next(in));
        }
        return request.toString();
    }

    private static char next(InputStream in) throws IOException {
        int read = in.read();
        if (read < 0) throw new IOException("The request broke off");
        return (char) read;
    }

    @Override
    public void close() throws IOException {
        socket.close();
    }
}
