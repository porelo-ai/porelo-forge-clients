package org.fuin.porelo.forge.github.fake;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Requests the client never sends, for the tests of what the fake answers to them: malformed
 * bodies, documents and headers the client could not produce.
 */
final class Raw {
    static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient HTTP =
            HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();

    private Raw() {}

    /** Sends a request with the body given, or none, and reads the answer as text. */
    static HttpResponse<String> send(FakeGitHub github, String method, String path, String body)
            throws IOException, InterruptedException {
        return send(github, method, path, body.getBytes(StandardCharsets.UTF_8));
    }

    static HttpResponse<String> send(FakeGitHub github, String method, String path, byte[] body)
            throws IOException, InterruptedException {
        URI uri = github.base().resolve(path.startsWith("/") ? path.substring(1) : path);
        HttpRequest.Builder request =
                HttpRequest.newBuilder(uri)
                        .header("Authorization", "Bearer synthetic-access-token")
                        .header("Content-Type", "application/json");
        if (body.length == 0) request.method(method, HttpRequest.BodyPublishers.noBody());
        else request.method(method, HttpRequest.BodyPublishers.ofByteArray(body));
        return HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    /** Posts a GraphQL document with its variables and reads the answer as JSON. */
    static JsonNode graphQl(FakeGitHub github, String document, JsonNode variables)
            throws IOException, InterruptedException {
        var envelope = JSON.createObjectNode();
        envelope.put("query", document);
        envelope.set("variables", variables);
        HttpResponse<String> answer = send(github, "POST", "graphql", envelope.toString());
        if (answer.statusCode() != 200)
            throw new AssertionError("Expected 200, got " + answer.statusCode() + answer.body());
        return JSON.readTree(answer.body());
    }

    /** An answer read off a socket: its status, its headers by lower-case name, its body. */
    record Answer(int status, Map<String, String> headers, String body) {}

    /**
     * A GET over a plain socket, since the JDK's client refuses to set {@code Host}: the request's
     * lines are written as given, with the extra headers after {@code Host}.
     */
    static Answer get(FakeGitHub github, String path, String host, Map<String, String> extra)
            throws IOException {
        URI base = github.base();
        try (Socket socket = new Socket(base.getHost(), base.getPort())) {
            StringBuilder request =
                    new StringBuilder("GET ")
                            .append(path)
                            .append(" HTTP/1.1\r\nHost: ")
                            .append(host)
                            .append("\r\nAuthorization: Bearer synthetic-access-token\r\n");
            extra.forEach(
                    (name, value) ->
                            request.append(name).append(": ").append(value).append("\r\n"));
            request.append("Connection: close\r\n\r\n");
            OutputStream out = socket.getOutputStream();
            out.write(request.toString().getBytes(StandardCharsets.UTF_8));
            out.flush();
            InputStream in = socket.getInputStream();
            ByteArrayOutputStream all = new ByteArrayOutputStream();
            in.transferTo(all);
            String text = all.toString(StandardCharsets.UTF_8);
            int end = text.indexOf("\r\n\r\n");
            String[] lines = text.substring(0, end).split("\r\n");
            int status = Integer.parseInt(lines[0].split(" ")[1]);
            Map<String, String> headers = new LinkedHashMap<>();
            for (int index = 1; index < lines.length; index++) {
                int colon = lines[index].indexOf(':');
                headers.put(
                        lines[index].substring(0, colon).toLowerCase(Locale.ROOT),
                        lines[index].substring(colon + 1).strip());
            }
            return new Answer(status, headers, text.substring(end + 4));
        }
    }
}
