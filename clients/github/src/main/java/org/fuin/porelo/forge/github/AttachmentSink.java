package org.fuin.porelo.forge.github;

import java.io.OutputStream;
import java.net.http.HttpHeaders;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import org.jspecify.annotations.Nullable;

/**
 * Writes a file's bytes to the caller's stream as they come, and nothing of any answer but a 200.
 * It holds what went wrong itself, since a transport hides a stopped body behind its own failure.
 */
final class AttachmentSink implements HttpResponse.BodyHandler<Long> {
    private static final int PIECE = 64 * 1024;

    private final OutputStream into;
    private final Duration rateLimitDelay;
    private volatile int status;
    private volatile @Nullable HttpHeaders headers;
    private volatile @Nullable GitHubException verdict;
    private volatile @Nullable Throwable broken;
    private volatile long written;

    /** Guarded by this, so that no write starts once the call is over. */
    private boolean over;

    AttachmentSink(OutputStream into, Duration rateLimitDelay) {
        this.into = Objects.requireNonNull(into, "into");
        this.rateLimitDelay = rateLimitDelay;
    }

    /** Returns the status of the answer, or 0 while none came. */
    int status() {
        return status;
    }

    long written() {
        return written;
    }

    /** Returns the answer's failure, or null when it was a 200. */
    @Nullable GitHubException verdict() {
        return verdict;
    }

    /** Returns what the caller's stream threw, or null. */
    @Nullable Throwable broken() {
        return broken;
    }

    HttpHeaders headers() {
        return Objects.requireNonNull(headers, "headers");
    }

    /** Ends the writing for good; the stream is the caller's alone again. */
    synchronized void end() {
        over = true;
    }

    @Override
    public HttpResponse.BodySubscriber<Long> apply(HttpResponse.ResponseInfo info) {
        status = info.statusCode();
        headers = info.headers();
        verdict =
                status == 200
                        ? null
                        : GitHubClient.refusal(
                                status,
                                "GitHub's file store refused the attachment",
                                info.headers(),
                                rateLimitDelay);
        return new Writer(status == 200);
    }

    private synchronized boolean write(byte[] piece) {
        if (over) return false;
        try {
            into.write(piece);
            written += piece.length;
            return true;
        } catch (Throwable failure) {
            broken = failure;
            over = true;
            return false;
        }
    }

    private final class Writer implements HttpResponse.BodySubscriber<Long> {
        private final boolean wanted;
        private final CompletableFuture<Long> result = new CompletableFuture<>();
        private Flow.@Nullable Subscription subscription;

        private Writer(boolean wanted) {
            this.wanted = wanted;
        }

        @Override
        public CompletionStage<Long> getBody() {
            return result;
        }

        @Override
        public void onSubscribe(Flow.Subscription given) {
            subscription = given;
            if (wanted) given.request(1);
            else stop();
        }

        @Override
        public void onNext(List<ByteBuffer> items) {
            if (result.isDone()) return;
            for (ByteBuffer item : items) {
                while (item.hasRemaining()) {
                    byte[] piece = new byte[Math.min(item.remaining(), PIECE)];
                    item.get(piece);
                    if (!write(piece)) {
                        stop();
                        return;
                    }
                }
            }
            Objects.requireNonNull(subscription).request(1);
        }

        /** Completes before cancelling, since a transport may fail the exchange on the cancel. */
        private void stop() {
            result.complete(written);
            Objects.requireNonNull(subscription).cancel();
        }

        @Override
        public void onError(Throwable failure) {
            result.completeExceptionally(failure);
        }

        @Override
        public void onComplete() {
            result.complete(written);
        }
    }
}
