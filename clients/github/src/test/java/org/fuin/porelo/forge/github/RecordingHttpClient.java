package org.fuin.porelo.forge.github;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.net.Authenticator;
import java.net.CookieHandler;
import java.net.ProxySelector;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import org.fuin.porelo.forge.github.replay.ReplayHttpClient;

/** Observes only responses to the client calls; output remains in memory until scrubbed. */
final class RecordingHttpClient extends HttpClient {
    private final HttpClient delegate;
    private HttpRequest lastRequest;
    private final ObjectMapper json = new ObjectMapper();
    private final List<ObjectNode> exchanges = new ArrayList<>();

    RecordingHttpClient(HttpClient delegate) {
        this.delegate = delegate;
    }

    HttpRequest lastRequest() {
        return java.util.Objects.requireNonNull(lastRequest);
    }

    List<ObjectNode> take() {
        List<ObjectNode> result = List.copyOf(exchanges);
        exchanges.clear();
        return result;
    }

    /** Captures text responses from a live transport without persisting headers or tokens. */
    @Override
    public <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> handler)
            throws IOException, InterruptedException {
        lastRequest = request;
        var read = new java.io.ByteArrayOutputStream();
        HttpResponse<T> response =
                delegate.send(request, info -> new Copying<>(handler.apply(info), read));
        // The key page is read as bytes, up to its bound; it is text all the same.
        String body =
                switch (response.body()) {
                    case String text -> text;
                    case byte[] bytes -> new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
                    // An attachment, written to a stream: its bytes are no text.
                    case Long written -> null;
                    default ->
                            throw new IllegalArgumentException(
                                    "The fixture transport captures only texts and attachments");
                };
        ObjectNode recorded = json.createObjectNode();
        // Redirect queries may contain storage signatures that are unknown to the fixture.
        if (exchanges.isEmpty()) {
            recorded.put(
                    "request_uri",
                    request.uri().getRawPath()
                            + (request.uri().getRawQuery() == null
                                    ? ""
                                    : "?" + request.uri().getRawQuery()));
        }
        recorded.put("status", response.statusCode());
        Map<String, List<String>> headers = new java.util.LinkedHashMap<>();
        for (String name :
                List.of(
                        "content-type",
                        // The time of the answer, which a look reports as GitHub's.
                        "date",
                        "location",
                        "link",
                        "etag",
                        "x-accepted-github-permissions",
                        "x-github-request-id",
                        "x-total-count",
                        "retry-after",
                        "x-ratelimit-limit",
                        "x-ratelimit-remaining",
                        "x-ratelimit-reset")) {
            List<String> values = response.headers().allValues(name);
            // GitHub's request id is hex; in lower case no part of it reads as an issue's citation.
            if (name.equals("x-github-request-id")) {
                values = values.stream().map(value -> value.toLowerCase(Locale.ROOT)).toList();
            }
            if (!values.isEmpty()) {
                headers.put(name, values);
            }
        }
        recorded.set("headers", json.valueToTree(headers));
        if (body != null) recorded.put("body", body);
        else
            recorded.put(
                    ReplayHttpClient.BODY_BASE64,
                    java.util.Base64.getEncoder().encodeToString(read.toByteArray()));
        exchanges.add(recorded);
        return response;
    }

    /** Copies what a reader is given, before it takes it. */
    private record Copying<T>(
            HttpResponse.BodySubscriber<T> reader, java.io.ByteArrayOutputStream copy)
            implements HttpResponse.BodySubscriber<T> {
        @Override
        public java.util.concurrent.CompletionStage<T> getBody() {
            return reader.getBody();
        }

        @Override
        public void onSubscribe(java.util.concurrent.Flow.Subscription subscription) {
            reader.onSubscribe(subscription);
        }

        @Override
        public void onNext(List<java.nio.ByteBuffer> items) {
            for (var item : items) {
                byte[] bytes = new byte[item.remaining()];
                item.duplicate().get(bytes);
                copy.writeBytes(bytes);
            }
            reader.onNext(items);
        }

        @Override
        public void onError(Throwable failure) {
            reader.onError(failure);
        }

        @Override
        public void onComplete() {
            reader.onComplete();
        }
    }

    /** Uses the caller’s transport configuration. */
    @Override
    public Optional<CookieHandler> cookieHandler() {
        return delegate.cookieHandler();
    }

    /** Uses the caller’s transport configuration. */
    @Override
    public Optional<Duration> connectTimeout() {
        return delegate.connectTimeout();
    }

    /** Uses the caller’s transport configuration. */
    @Override
    public Redirect followRedirects() {
        return delegate.followRedirects();
    }

    /** Uses the caller’s transport configuration. */
    @Override
    public Optional<ProxySelector> proxy() {
        return delegate.proxy();
    }

    /** Uses the caller’s transport configuration. */
    @Override
    public SSLContext sslContext() {
        return delegate.sslContext();
    }

    /** Uses the caller’s transport configuration. */
    @Override
    public SSLParameters sslParameters() {
        return delegate.sslParameters();
    }

    /** Uses the caller’s transport configuration. */
    @Override
    public Optional<Authenticator> authenticator() {
        return delegate.authenticator();
    }

    /** Uses the caller’s transport configuration. */
    @Override
    public Version version() {
        return delegate.version();
    }

    /** Uses the caller’s transport configuration. */
    @Override
    public Optional<Executor> executor() {
        return delegate.executor();
    }

    /** Live scenarios use synchronous calls only. */
    @Override
    public <T> CompletableFuture<HttpResponse<T>> sendAsync(
            HttpRequest request, HttpResponse.BodyHandler<T> handler) {
        throw new UnsupportedOperationException();
    }

    /** Live scenarios use synchronous calls only. */
    @Override
    public <T> CompletableFuture<HttpResponse<T>> sendAsync(
            HttpRequest request,
            HttpResponse.BodyHandler<T> handler,
            HttpResponse.PushPromiseHandler<T> push) {
        throw new UnsupportedOperationException();
    }
}
