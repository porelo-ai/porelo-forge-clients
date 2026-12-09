package org.fuin.porelo.forge.github.fake;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet6Address;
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

    /** The largest request body read, 10 MB; a larger one is refused 413. */
    static final int MOST_BODY = 10 * 1024 * 1024;

    private final Board board;
    private final List<Route> routes;
    private final FaultPlan faults = new FaultPlan();
    private final List<Served> served = new ArrayList<>();
    private volatile CostModel cost;
    private final HttpServer server;
    private final ExecutorService executor;
    private final Control control;
    private Duration frontier = Duration.ZERO;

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

    /** Starts a fake answering by the routes given alone, so a test can add a route of its own. */
    static FakeGitHub start(Board board, CostModel cost, List<Route> routes) throws IOException {
        FakeGitHub fake = new FakeGitHub(board, cost, routes, 0);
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
        return base(server.getAddress());
    }

    /** The base of an address, an IPv6 one in brackets with its zone's sign escaped. */
    static URI base(InetSocketAddress address) {
        InetAddress host = address.getAddress();
        String name = host.getHostAddress();
        if (host instanceof Inet6Address) name = "[" + name.replace("%", "%25") + "]";
        return URI.create("http://" + name + ":" + address.getPort() + "/");
    }

    /**
     * Sets the size of the rate limit's budgets an hour, GitHub's 5,000 unless set: the requests
     * REST allows, and the points GraphQL allows. A smaller budget lets a test run it out with a
     * few requests; the board's clock moved past its reset makes it whole again.
     */
    public void rateLimit(int perHour) {
        board.budget().limit(perHour);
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
        frontier = Duration.ZERO;
    }

    /** The time charged for every request answered so far. */
    public synchronized Duration charged() {
        Duration total = Duration.ZERO;
        for (Served one : served) total = total.plus(one.charged());
        return total;
    }

    /**
     * The time a program waiting on these requests would have waited: from the first request's
     * start to the last answer's end, as charged, where requests sent at once run side by side.
     */
    public synchronized Duration elapsed() {
        if (served.isEmpty()) return Duration.ZERO;
        Duration first = served.getFirst().start();
        Duration last = Duration.ZERO;
        for (Served one : served) {
            if (one.start().compareTo(first) < 0) first = one.start();
            if (one.end().compareTo(last) > 0) last = one.end();
        }
        return last.minus(first);
    }

    // The charged time at which the latest answer already sent ended. A request that arrives
    // starts there: it may have waited for any answer sent before it, and for none still open,
    // so requests sent at once share a start and a chain adds up.
    private synchronized Duration frontier() {
        return frontier;
    }

    private synchronized void answered(Duration end) {
        if (end.compareTo(frontier) > 0) frontier = end;
    }

    @Override
    public void close() {
        server.stop(0);
        executor.close();
    }

    private void handle(HttpExchange exchange) throws IOException {
        Duration start = frontier();
        try (exchange) {
            // The control endpoint is the fake's own, never GitHub's: not recorded, charged or
            // faulted.
            if (exchange.getRequestURI().getPath().startsWith(Control.PREFIX)) {
                try {
                    control.handle(exchange);
                } catch (RuntimeException failure) {
                    sendFailure(exchange, failure);
                }
                return;
            }
            Request request;
            try {
                request = request(exchange);
            } catch (Unreadable unreadable) {
                Duration charged =
                        record(
                                start,
                                unreadable.request,
                                "malformed",
                                unreadable.reply.status(),
                                unreadable.reply.body().length,
                                "none");
                board.budget().spend(unreadable.request.graphQl(), 1);
                waitFor(charged);
                answered(start.plus(charged));
                send(exchange, unreadable.reply, unreadable.request);
                return;
            }
            String kind = "unknown";
            Fault fault = null;
            Reply reply;
            try {
                Route route = null;
                for (Route candidate : routes) {
                    String named = candidate.kind(request);
                    if (named != null) {
                        route = candidate;
                        kind = named;
                        break;
                    }
                }
                fault = faults.take(kind);
                if (fault == Fault.CUT) {
                    answered(start.plus(record(start, request, kind, 0, 0, "CUT")));
                    return;
                }
                board.lock().lock();
                try {
                    reply = answer(request, route, fault);
                } finally {
                    board.lock().unlock();
                }
            } catch (RuntimeException failure) {
                reply = failure(failure);
            }
            Duration charged =
                    record(
                            start,
                            request,
                            kind,
                            reply.status(),
                            reply.body().length,
                            fault == null ? "none" : fault.name());
            waitFor(charged);
            answered(start.plus(charged));
            send(exchange, reply, request);
        }
    }

    /**
     * The answer to a request: a planned fault's, the primary rate limit's once the request's
     * budget is spent, or the route's, each spending what GitHub would spend of it.
     */
    private Reply answer(Request request, @Nullable Route route, @Nullable Fault fault) {
        RateBudget budget = board.budget();
        boolean graphQl = request.graphQl();
        if (fault == null && budget.spent(graphQl)) {
            // GitHub refuses a request past the limit without counting it.
            long reset = budget.snapshot(graphQl).reset().getEpochSecond();
            return graphQl ? graphQlRateLimited() : rateLimited(reset);
        }
        Reply reply;
        if (fault != null) reply = faulted(fault, request, route);
        else if (route == null) reply = unknown(request);
        else reply = route.answer(request, board);
        boolean spent = fault == null && route != null && route.spendsItself();
        if (!spent && reply.status() != 304) budget.spend(graphQl, 1);
        return reply;
    }

    /** GitHub's primary rate limit for REST: 403, no request left, and the reset named. */
    static Reply rateLimited(long reset) {
        ObjectNode message = JSON.createObjectNode();
        message.put("message", "API rate limit exceeded");
        return Reply.json(
                403,
                message,
                Map.of("x-ratelimit-remaining", "0", "x-ratelimit-reset", Long.toString(reset)));
    }

    /** GitHub's primary rate limit for GraphQL: 200 whose only error is {@code RATE_LIMITED}. */
    static Reply graphQlRateLimited() {
        ObjectNode message = JSON.createObjectNode();
        ObjectNode error = message.putArray("errors").addObject();
        error.put("type", "RATE_LIMITED");
        error.put("message", "API rate limit exceeded");
        return Reply.json(200, message);
    }

    private static Reply failure(RuntimeException failure) {
        ObjectNode message = JSON.createObjectNode();
        message.put("message", "fake GitHub failed: " + failure);
        return Reply.json(500, message);
    }

    private static void sendFailure(HttpExchange exchange, RuntimeException failure)
            throws IOException {
        Reply reply = failure(failure);
        exchange.sendResponseHeaders(reply.status(), reply.body().length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(reply.body());
        }
    }

    private Reply faulted(Fault fault, Request request, @Nullable Route route) {
        long reset = board.now().plusSeconds(60).getEpochSecond();
        ObjectNode message = JSON.createObjectNode();
        return switch (fault) {
            case RATE_LIMIT -> rateLimited(reset);
            case SECONDARY_RATE_LIMIT -> {
                message.put("message", "You have exceeded a secondary rate limit.");
                yield Reply.json(403, message, Map.of("Retry-After", "60"));
            }
            case GRAPHQL_RATE_LIMIT -> graphQlRateLimited();
            case RESOURCE_LIMITS -> {
                // The client knows this end by its message alone; GitHubProjectsTest holds the
                // answer it reads, with no data of the query beside it.
                message.putNull("data");
                ObjectNode error = message.putArray("errors").addObject();
                error.put("message", "Resource limits for this query exceeded.");
                ObjectNode location = error.putArray("locations").addObject();
                location.put("line", 1);
                location.put("column", 1);
                yield Reply.json(200, message);
            }
            case BAD_GATEWAY -> {
                // A write cut at GitHub's limit has applied part of itself: the first part here.
                Request first = route == null ? null : firstPartOnly(request);
                if (route != null && first != null) route.answer(first, board);
                message.put("message", "Server Error");
                yield Reply.json(502, message);
            }
            case CUT -> throw new IllegalStateException("A cut has no answer");
        };
    }

    /**
     * The mutation's first part alone, as GitHub had applied it when it cut the request, or null
     * when the request is no mutation of parts.
     */
    private static @Nullable Request firstPartOnly(Request request) {
        String document = request.document();
        if (document == null || !document.stripLeading().startsWith("mutation")) return null;
        String first = WriteGraphQl.firstPart(document);
        if (first == null) return null;
        return new Request(
                request.method(),
                request.path(),
                request.query(),
                request.headers(),
                request.body(),
                request.operation(),
                first,
                request.variables());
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
            Duration start, Request request, String kind, int status, long bytes, String fault) {
        Duration charged = cost.charge(kind, bytes);
        served.add(
                new Served(
                        request.method(),
                        request.path(),
                        kind,
                        status,
                        bytes,
                        charged,
                        fault,
                        start,
                        start.plus(charged)));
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

    private Map<String, String> limitHeaders(boolean graphQl) {
        RateBudget.Snapshot budget = board.budget().snapshot(graphQl);
        return Map.of(
                "x-ratelimit-limit",
                Integer.toString(budget.limit()),
                "x-ratelimit-remaining",
                Integer.toString(budget.remaining()),
                "x-ratelimit-used",
                Integer.toString(budget.used()),
                "x-ratelimit-reset",
                Long.toString(budget.reset().getEpochSecond()),
                "x-ratelimit-resource",
                budget.resource(),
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

    /** A request the fake answers before any route: too large, or no JSON where JSON belongs. */
    private static final class Unreadable extends Exception {
        final transient Request request;
        final transient Reply reply;

        Unreadable(Request request, Reply reply) {
            super(null, null, false, false);
            this.request = request;
            this.reply = reply;
        }
    }

    private static Request request(HttpExchange exchange) throws IOException, Unreadable {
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
        String method = exchange.getRequestMethod();
        String path = uri.getPath();
        boolean graphQl = method.equals("POST") && path.endsWith("/graphql");
        // An unread GraphQL request still counts against GraphQL's limit, as an empty document.
        Request bare =
                new Request(
                        method, path, query, headers, new byte[0], null, graphQl ? "" : null, null);
        byte[] body;
        try (InputStream in = exchange.getRequestBody()) {
            body = in.readNBytes(MOST_BODY + 1);
        }
        if (body.length > MOST_BODY) {
            // GitHub's words for a body too large are not recorded.
            ObjectNode message = JSON.createObjectNode();
            message.put("message", "Payload Too Large");
            throw new Unreadable(bare, Reply.json(413, message));
        }
        String operation = null;
        String document = null;
        JsonNode variables = null;
        if (graphQl) {
            JsonNode envelope;
            try {
                envelope = JSON.readTree(body);
            } catch (JsonProcessingException unreadable) {
                throw new Unreadable(bare, problemsParsingJson());
            }
            document = envelope == null ? "" : envelope.path("query").asText();
            variables = envelope == null ? null : envelope.path("variables");
            Matcher named = OPERATION.matcher(document);
            if (named.find()) operation = named.group(1);
        }
        return new Request(method, path, query, headers, body, operation, document, variables);
    }

    /** GitHub's 400 for a body that is no JSON. */
    static Reply problemsParsingJson() {
        ObjectNode message = JSON.createObjectNode();
        message.put("message", "Problems parsing JSON");
        message.put("documentation_url", "https://docs.github.com/rest");
        message.put("status", "400");
        return Reply.json(400, message);
    }
}
