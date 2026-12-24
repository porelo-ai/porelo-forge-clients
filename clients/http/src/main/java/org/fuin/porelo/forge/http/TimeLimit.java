package org.fuin.porelo.forge.http;

import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import org.jspecify.annotations.Nullable;

/**
 * Holds an answer's body to its request's timeout, which the JDK ends with the answer's headers.
 * The limit ends once the reader's body is complete, so a body handed out as a stream is read on
 * for as long as its caller likes.
 */
final class TimeLimit {
    private final Duration timeout;
    private final long started = System.nanoTime();

    /** Starts the time now. */
    TimeLimit(Duration timeout) {
        this.timeout = timeout;
    }

    <T> HttpResponse.BodyHandler<T> holding(HttpResponse.BodyHandler<T> handler) {
        return info -> new Limited<>(handler.apply(info));
    }

    private long left() {
        // The conversion ends at the largest number, where Duration.toNanos would throw.
        return Math.max(0, TimeUnit.NANOSECONDS.convert(timeout) - (System.nanoTime() - started));
    }

    private final class Limited<T> implements HttpResponse.BodySubscriber<T> {
        private final HttpResponse.BodySubscriber<T> reader;
        private final CompletableFuture<T> body = new CompletableFuture<>();
        private final CompletableFuture<@Nullable Void> read = new CompletableFuture<>();

        /** Held while the reader is told something, which must be one thing at a time. */
        private final Object turn = new Object();

        private volatile Flow.@Nullable Subscription subscription;
        private volatile boolean over;

        private Limited(HttpResponse.BodySubscriber<T> reader) {
            this.reader = reader;
            read.orTimeout(left(), TimeUnit.NANOSECONDS)
                    .whenComplete(
                            (done, late) -> {
                                // Telling the reader may wait, and the JDK's timer is shared.
                                if (late != null) Thread.startVirtualThread(this::cut);
                            });
        }

        private void cut() {
            over = true;
            HttpTimeoutException late =
                    new HttpTimeoutException("The answer's body took longer than " + timeout);
            // Before the cancel, on which the JDK fails the exchange with words of its own, and
            // before the reader is told, which may still be in its turn.
            body.completeExceptionally(late);
            Flow.Subscription current = subscription;
            if (current != null) current.cancel();
            synchronized (turn) {
                reader.onError(late);
            }
        }

        // Not asked before the JDK does: a reader that maps a stream waits in here for its bytes.
        @Override
        public CompletionStage<T> getBody() {
            reader.getBody()
                    .whenComplete(
                            (value, failure) -> {
                                read.complete(null);
                                if (failure == null) body.complete(value);
                                else body.completeExceptionally(failure);
                            });
            return body;
        }

        @Override
        public void onSubscribe(Flow.Subscription given) {
            subscription = given;
            synchronized (turn) {
                reader.onSubscribe(given);
            }
            if (over) given.cancel();
        }

        @Override
        public void onNext(List<ByteBuffer> items) {
            synchronized (turn) {
                if (!over) reader.onNext(items);
            }
        }

        @Override
        public void onError(Throwable failure) {
            synchronized (turn) {
                if (!over) reader.onError(failure);
            }
        }

        @Override
        public void onComplete() {
            synchronized (turn) {
                if (!over) reader.onComplete();
            }
        }
    }
}
