package org.fuin.porelo.forge.github.fake;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * A local GitHub on the HTTP level, on the loopback address and a free port, answering REST and
 * GraphQL as the GitHub client asks them, from a {@link Board}. Each answer is charged its time by
 * the {@link CostModel} and kept in the record, {@link #served()}; planned faults, {@link
 * #faults()}, answer in place of a request's own answer. A request no route answers gets 501 naming
 * it, and is recorded as {@code unknown}.
 */
public final class FakeGitHub implements AutoCloseable {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern OPERATION =
            Pattern.compile("^\\s*(?:query|mutation)\\s+([A-Za-z_][A-Za-z0-9_]*)");

    private final Board board;
    private final List<Route> routes;
    private final FaultPlan faults = new FaultPlan();
    private final List<Served> served = new ArrayList<>();
    private volatile CostModel cost;
    private final HttpServer server;
    private final ExecutorService executor;
    private final Control control;
    private int restRemaining = 5000;
    private int graphQlRemaining = 5000;

    private FakeGitHub(Board board, CostModel cost, List<Route> routes, int port)
            throws IOException {
        this.board = Objects.requireNonNull(board, "board");
        this.cost = Objects.requireNonNull(cost, "cost");
        this.routes = List.copyOf(routes);
        this.control = new Control(this);
        this.server =
                HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 0);
        this.executor = Executors.newVirtualThreadPerTaskExecutor();
        server.setExecutor(executor);
        server.createContext("/", this::handle);
    }

    /** Starts a fake answering from the board, charging time by the cost model. */
    public static FakeGitHub start(Board board, CostModel cost) throws IOException {
        return start(board, cost, 0);
    }

    /**
     * Starts a fake answering from the board on the loopback address's port given, 0 for a free
     * one, charging time by the cost model.
     */
    public static FakeGitHub start(Board board, CostModel cost, int port) throws IOException {
        FakeGitHub fake = new FakeGitHub(board, cost, routes(), port);
        fake.server.start();
        return fake;
    }

    static List<Route> routes() {
        List<Route> all = new ArrayList<>(ReadRoutes.all());
        all.addAll(WriteRoutes.all());
        return all;
    }

    /** The API base a client is given, {@code http://127.0.0.1:<port>/}. */
    public URI base() {
        InetSocketAddress address = server.getAddress();
        return URI.create(
                "http://" + address.getAddress().getHostAddress() + ":" + address.getPort() + "/");
    }

    /** The board the fake answers from. */
    public Board board() {
        return board;
    }

    /** The faults planned for coming requests. */
    public FaultPlan faults() {
        return faults;
    }

    /** Replaces the cost model, such as to wait part of the charged time. */
    public void cost(CostModel cost) {
        this.cost = Objects.requireNonNull(cost, "cost");
    }

    /** Every request answered so far, in order. */
    public synchronized List<Served> served() {
        return List.copyOf(served);
    }

    /** Empties the record, so a test case counts only its own requests. */
    public synchronized void clearServed() {
        served.clear();
    }

    /** The time charged for every request answered so far. */
    public synchronized Duration charged() {
        Duration total = Duration.ZERO;
        for (Served one : served) total = total.plus(one.charged());
        return total;
    }

    @Override
    public void close() {
        server.stop(0);
        executor.close();
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            // The control endpoint is the fake's own, never GitHub's: not recorded, charged or
            // faulted.
            if (exchange.getRequestURI().getPath().startsWith(Control.PREFIX)) {
                control.handle(exchange);
                return;
            }
            Request request = request(exchange);
            Route route = null;
            String kind = "unknown";
            for (Route candidate : routes) {
                String named = candidate.kind(request);
                if (named != null) {
                    route = candidate;
                    kind = named;
                    break;
                }
            }
            Fault fault = faults.take(kind);
            if (fault == Fault.CUT) {
                record(request, kind, 0, 0, "CUT");
                exchange.close();
                return;
            }
            Reply reply;
            board.lock().lock();
            try {
                if (fault != null) reply = faulted(fault, request, route);
                else if (route == null) reply = unknown(request);
                else reply = route.answer(request, board);
            } finally {
                board.lock().unlock();
            }
            Duration charged =
                    record(
                            request,
                            kind,
                            reply.status(),
                            reply.body().length,
                            fault == null ? "none" : fault.name());
            waitFor(charged);
            send(exchange, reply, request);
        } catch (RuntimeException failure) {
            byte[] body = ("fake GitHub failed: " + failure).getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(500, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        }
    }

    private Reply faulted(Fault fault, Request request, @Nullable Route route) {
        long reset = board.now().plusSeconds(60).getEpochSecond();
        ObjectNode message = JSON.createObjectNode();
        return switch (fault) {
            case RATE_LIMIT -> {
                message.put("message", "API rate limit exceeded");
                yield Reply.json(
                        403,
                        message,
                        Map.of(
                                "x-ratelimit-remaining",
                                "0",
                                "x-ratelimit-reset",
                                Long.toString(reset)));
            }
            case SECONDARY_RATE_LIMIT -> {
                message.put("message", "You have exceeded a secondary rate limit.");
                yield Reply.json(403, message, Map.of("Retry-After", "60"));
            }
            case GRAPHQL_RATE_LIMIT -> {
                ObjectNode error = message.putArray("errors").addObject();
                error.put("type", "RATE_LIMITED");
                error.put("message", "API rate limit exceeded");
                yield Reply.json(200, message);
            }
            case BAD_GATEWAY -> {
                // A write cut at GitHub's limit has applied part of itself: the first part here.
                if (route != null
                        && request.graphQl()
                        && request.document() != null
                        && request.document().stripLeading().startsWith("mutation"))
                    route.answer(firstPartOnly(request), board);
                message.put("message", "Server Error");
                yield Reply.json(502, message);
            }
            case CUT -> throw new IllegalStateException("A cut has no answer");
        };
    }

    // The mutation's first part alone, as GitHub had applied it when it cut the request.
    private static Request firstPartOnly(Request request) {
        JsonNode variables = request.variables();
        if (variables == null || !variables.has("v0")) return request;
        ObjectNode first = JSON.createObjectNode();
        first.set("v0", variables.get("v0"));
        return new Request(
                request.method(),
                request.path(),
                request.query(),
                request.headers(),
                request.body(),
                request.operation(),
                request.document(),
                first);
    }

    private static Reply unknown(Request request) {
        ObjectNode message = JSON.createObjectNode();
        message.put(
                "message",
                "The fake GitHub has no route for "
                        + request.method()
                        + " "
                        + request.path()
                        + (request.operation() != null ? " " + request.operation() : ""));
        return Reply.json(501, message);
    }

    private synchronized Duration record(
            Request request, String kind, int status, long bytes, String fault) {
        Duration charged = cost.charge(kind, bytes);
        served.add(
                new Served(request.method(), request.path(), kind, status, bytes, charged, fault));
        if (status != 304) {
            if (request.graphQl()) graphQlRemaining = Math.max(0, graphQlRemaining - 1);
            else restRemaining = Math.max(0, restRemaining - 1);
        }
        return charged;
    }

    private void waitFor(Duration charged) {
        double factor = cost.waitFactor();
        if (factor <= 0) return;
        try {
            Thread.sleep(Duration.ofNanos((long) (charged.toNanos() * factor)));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private synchronized Map<String, String> limitHeaders(boolean graphQl) {
        int remaining = graphQl ? graphQlRemaining : restRemaining;
        return Map.of(
                "x-ratelimit-limit",
                "5000",
                "x-ratelimit-remaining",
                Integer.toString(remaining),
                "x-ratelimit-used",
                Integer.toString(5000 - remaining),
                "x-ratelimit-reset",
                Long.toString(board.now().plusSeconds(3600).getEpochSecond()),
                "x-ratelimit-resource",
                graphQl ? "graphql" : "core",
                "x-github-request-id",
                "FAKE:" + Long.toHexString(System.nanoTime()));
    }

    private void send(HttpExchange exchange, Reply reply, Request request) throws IOException {
        Map<String, String> headers = new LinkedHashMap<>(limitHeaders(request.graphQl()));
        headers.putAll(reply.headers());
        headers.forEach((name, value) -> exchange.getResponseHeaders().set(name, value));
        boolean empty = reply.body().length == 0;
        exchange.sendResponseHeaders(reply.status(), empty ? -1 : reply.body().length);
        if (!empty) {
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(reply.body());
            }
        }
    }

    private static Request request(HttpExchange exchange) throws IOException {
        URI uri = exchange.getRequestURI();
        Map<String, List<String>> query = new LinkedHashMap<>();
        String raw = uri.getRawQuery();
        if (raw != null) {
            for (String pair : raw.split("&")) {
                if (pair.isEmpty()) continue;
                int at = pair.indexOf('=');
                String name =
                        URLDecoder.decode(
                                at < 0 ? pair : pair.substring(0, at), StandardCharsets.UTF_8);
                String value =
                        at < 0
                                ? ""
                                : URLDecoder.decode(pair.substring(at + 1), StandardCharsets.UTF_8);
                query.computeIfAbsent(name, key -> new ArrayList<>()).add(value);
            }
        }
        Map<String, String> headers = new LinkedHashMap<>();
        exchange.getRequestHeaders()
                .forEach(
                        (name, values) -> {
                            if (!values.isEmpty())
                                headers.put(name.toLowerCase(Locale.ROOT), values.getFirst());
                        });
        byte[] body;
        try (InputStream in = exchange.getRequestBody()) {
            body = in.readAllBytes();
        }
        String path = uri.getPath();
        String operation = null;
        String document = null;
        JsonNode variables = null;
        if (exchange.getRequestMethod().equals("POST") && path.endsWith("/graphql")) {
            JsonNode envelope = JSON.readTree(body);
            document = envelope.path("query").asText();
            variables = envelope.path("variables");
            Matcher named = OPERATION.matcher(document);
            if (named.find()) operation = named.group(1);
        }
        return new Request(
                exchange.getRequestMethod(),
                path,
                query,
                headers,
                body,
                operation,
                document,
                variables);
    }
}
