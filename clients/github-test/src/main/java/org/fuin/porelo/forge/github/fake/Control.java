package org.fuin.porelo.forge.github.fake;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.time.Duration;
import java.util.List;

/**
 * The fake's own endpoint under {@code /_fake/}, which is never a GitHub path: it reads and clears
 * the record, plans faults, applies edit scripts and moves the board's clock on, for a caller that
 * runs the fake as its own process. Its requests are not recorded, charged or faulted; the fake
 * refuses a request from a browser or for another host before it reaches here, as it refuses one
 * for any route.
 */
final class Control {
    /** The path every control request starts with. */
    static final String PREFIX = "/_fake/";

    private static final ObjectMapper JSON = new ObjectMapper();

    /** The largest control body read, 64 KB; a larger one is refused 413. */
    static final int MOST_BODY = 64 * 1024;

    private final FakeGitHub fake;

    Control(FakeGitHub fake) {
        this.fake = fake;
    }

    void handle(HttpExchange exchange) throws IOException {
        byte[] body;
        try (InputStream in = exchange.getRequestBody()) {
            body = in.readNBytes(MOST_BODY + 1);
        }
        if (body.length > MOST_BODY) {
            send(exchange, message(413, "A control body holds at most " + MOST_BODY + " bytes"));
            return;
        }
        Reply reply;
        try {
            reply = answer(exchange.getRequestMethod(), exchange.getRequestURI().getPath(), body);
        } catch (JsonProcessingException | IllegalArgumentException refused) {
            reply = message(400, String.valueOf(refused.getMessage()));
        }
        send(exchange, reply);
    }

    private static void send(HttpExchange exchange, Reply reply) throws IOException {
        reply.headers().forEach((name, value) -> exchange.getResponseHeaders().set(name, value));
        exchange.sendResponseHeaders(reply.status(), reply.body().length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(reply.body());
        }
    }

    private Reply answer(String method, String path, byte[] body) throws IOException {
        String route = method + " " + path.substring(PREFIX.length() - 1);
        return switch (route) {
            case "GET /served" -> served();
            case "POST /served/clear" -> {
                fake.clearServed();
                yield done();
            }
            case "GET /charged" -> {
                ObjectNode charged = JSON.createObjectNode();
                charged.put("chargedMillis", fake.charged().toMillis());
                charged.put("elapsedMillis", fake.elapsed().toMillis());
                yield Reply.json(200, charged);
            }
            case "POST /faults" -> {
                JsonNode planned = JSON.readTree(body);
                if (planned == null || !planned.isObject())
                    throw new IllegalArgumentException("Expected {count, kindPrefix, fault}");
                String fault = planned.path("fault").asText("");
                fake.faults()
                        .next(
                                planned.path("count").asInt(0),
                                planned.path("kindPrefix").asText(""),
                                Fault.valueOf(fault));
                yield done();
            }
            case "POST /faults/clear" -> {
                fake.faults().clear();
                yield done();
            }
            case "POST /edits" -> {
                JsonNode script = JSON.readTree(body);
                if (script == null) throw new IllegalArgumentException("Expected a list of edits");
                List<String> opened = Edits.apply(fake.board(), script);
                ObjectNode result = JSON.createObjectNode();
                result.put("applied", script.size());
                ArrayNode issues = result.putArray("opened");
                opened.forEach(issues::add);
                yield Reply.json(200, result);
            }
            case "POST /clock" -> {
                JsonNode move = JSON.readTree(body);
                if (move == null || !move.path("advanceSeconds").isIntegralNumber())
                    throw new IllegalArgumentException("Expected {advanceSeconds}");
                Edits.advance(
                        fake.board(), Duration.ofSeconds(move.path("advanceSeconds").asLong()));
                ObjectNode now = JSON.createObjectNode();
                now.put("now", BoardView.time(fake.board().now()));
                yield Reply.json(200, now);
            }
            default -> message(404, "The fake has no control route " + route);
        };
    }

    private Reply served() {
        ArrayNode all = JSON.createArrayNode();
        for (Served one : fake.served()) {
            ObjectNode node = all.addObject();
            node.put("method", one.method());
            node.put("path", one.path());
            node.put("kind", one.kind());
            node.put("status", one.status());
            node.put("bytes", one.bytes());
            node.put("chargedMillis", one.charged().toMillis());
            node.put("fault", one.fault());
            node.put("startMillis", one.start().toMillis());
            node.put("endMillis", one.end().toMillis());
        }
        return Reply.json(200, all);
    }

    private static Reply done() {
        return message(200, "done");
    }

    private static Reply message(int status, String text) {
        ObjectNode message = JSON.createObjectNode();
        message.put("message", text);
        return Reply.json(status, message);
    }
}
