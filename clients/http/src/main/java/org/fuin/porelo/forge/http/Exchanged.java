package org.fuin.porelo.forge.http;

import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicLong;

/** One request on its way: counts both bodies as they stream and tells how it went. */
final class Exchanged {
    private final Observed observed;
    private final AtomicLong sent = new AtomicLong();
    private final AtomicLong received = new AtomicLong();
    private volatile boolean answered;
    private volatile boolean stopped;

    Exchanged(Observed observed) {
        this.observed = observed;
    }

    /** Tells that the answer's body is over; only the first time counts. */
    void over() {
        observed.sent(sent.get());
        observed.ended(received.get());
    }

    /** Tells that the request failed, with what came of an answer before. */
    void failed(Throwable failure) {
        if (answered) over();
        else observed.sent(sent.get());
        Class<?> type = failure.getClass();
        // An anonymous class has no name of its own.
        while (type.getSimpleName().isEmpty()) type = type.getSuperclass();
        observed.failed(type.getSimpleName());
    }

    /** Counts what is read of a request's body; one read anew is counted anew. */
    HttpRequest.BodyPublisher counting(HttpRequest.BodyPublisher body) {
        return new HttpRequest.BodyPublisher() {
            @Override
            public long contentLength() {
                return body.contentLength();
            }

            @Override
            public void subscribe(Flow.Subscriber<? super ByteBuffer> subscriber) {
                sent.set(0);
                body.subscribe(
                        new Flow.Subscriber<>() {
                            @Override
                            public void onSubscribe(Flow.Subscription subscription) {
                                subscriber.onSubscribe(subscription);
                            }

                            @Override
                            public void onNext(ByteBuffer item) {
                                sent.addAndGet(item.remaining());
                                subscriber.onNext(item);
                            }

                            @Override
                            public void onError(Throwable failure) {
                                subscriber.onError(failure);
                            }

                            @Override
                            public void onComplete() {
                                subscriber.onComplete();
                            }
                        });
            }
        };
    }

    /** Tells of the answer and counts what comes of its body. */
    <T> HttpResponse.BodyHandler<T> counting(HttpResponse.BodyHandler<T> handler) {
        return info -> {
            answered = true;
            observed.answered(info.statusCode(), info.headers());
            return new Counting<>(handler.apply(info));
        };
    }

    private final class Counting<T> implements HttpResponse.BodySubscriber<T> {
        private final HttpResponse.BodySubscriber<T> reader;

        private Counting(HttpResponse.BodySubscriber<T> reader) {
            this.reader = reader;
        }

        @Override
        public CompletionStage<T> getBody() {
            return reader.getBody();
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            reader.onSubscribe(
                    new Flow.Subscription() {
                        @Override
                        public void request(long n) {
                            subscription.request(n);
                        }

                        @Override
                        public void cancel() {
                            stopped = true;
                            over();
                            subscription.cancel();
                        }
                    });
        }

        @Override
        public void onNext(List<ByteBuffer> items) {
            // Counted before the reader takes them, which empties them.
            received.addAndGet(items.stream().mapToLong(ByteBuffer::remaining).sum());
            reader.onNext(items);
        }

        @Override
        public void onError(Throwable failure) {
            // The JDK reports a reader's own stop as a failure too, which it is not.
            if (!stopped) failed(failure);
            reader.onError(failure);
        }

        @Override
        public void onComplete() {
            over();
            reader.onComplete();
        }
    }
}
