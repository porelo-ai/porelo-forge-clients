package org.fuin.porelo.forge.http;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Function;
import org.jspecify.annotations.Nullable;

/**
 * Tries a call again after a growing wait, for as long as its caller judges that it may be
 * repeated. It knows no request: only the caller can tell a read from a write.
 *
 * <p>An instance is immutable: one may serve several threads at once.
 */
public final class Retry {
    /** At most 4 tries, with waits that grow from 1 second and are never over 60 seconds. */
    public static final Retry STANDARD =
            new Retry(4, Duration.ofSeconds(1), Duration.ofSeconds(60));

    /** Tries once. */
    public static final Retry NONE = new Retry(1, Duration.ZERO, Duration.ZERO);

    private static final String REASON = "failed try";

    private final int mostTries;
    private final Duration firstWait;
    private final Duration longestWait;
    private final Consumer<FailedTry> taker;
    private final Pause pause;

    /**
     * Sets the bounds.
     *
     * @param mostTries how often a call is tried in all, 1 or more
     * @param firstWait the wait after the first try, doubled after each further one
     * @param longestWait the longest single wait: a growing one stops there, and a longer one that
     *     a service asks for ends the call
     */
    public Retry(int mostTries, Duration firstWait, Duration longestWait) {
        this(mostTries, firstWait, longestWait, failed -> {}, Thread::sleep);
    }

    private Retry(
            int mostTries,
            Duration firstWait,
            Duration longestWait,
            Consumer<FailedTry> taker,
            Pause pause) {
        if (mostTries < 1 || firstWait.isNegative() || longestWait.isNegative()) {
            throw new IllegalArgumentException("Expected 1 or more tries and no negative wait");
        }
        this.mostTries = mostTries;
        this.firstWait = firstWait;
        this.longestWait = longestWait;
        this.taker = Objects.requireNonNull(taker, "taker");
        this.pause = Objects.requireNonNull(pause, "pause");
    }

    /**
     * Returns the same retry that tells the taker of each failed try before the wait for the next.
     * What the taker throws goes to the thread's uncaught exception handler. It returns at once,
     * since its time is the call's; an interrupt or the deadline may still prevent the next try.
     */
    public Retry telling(Consumer<FailedTry> taker) {
        return new Retry(mostTries, firstWait, longestWait, taker, pause);
    }

    /** Returns the same retry with another way to wait, such as a test's. */
    public Retry pausing(Pause pause) {
        return new Retry(mostTries, firstWait, longestWait, taker, pause);
    }

    /**
     * Runs the work until it succeeds or may not be tried again, and then throws its last failure,
     * the same object. A wait that does not end before the time left is not begun. An interrupt
     * while waiting sets the thread's flag again and ends the call with the last failure; an {@link
     * InterruptedException} of the work is thrown at once. Every try after the first is bound to
     * {@link Http#BEFORE}.
     *
     * @param left the time the whole call has from now on, or null for no deadline; the work itself
     *     limits each of its tries to it
     * @param judge says of a failure whether the work may be repeated, and returns at once
     * @param work makes everything a try uses up anew
     */
    public <T extends @Nullable Object, X extends Exception> T call(
            @Nullable Duration left,
            Function<? super Exception, Again> judge,
            ScopedValue.CallableOp<T, X> work)
            throws X {
        long started = pause.nanoTime();
        // A caller that bound its own number of the try is counted on from there.
        int first = Http.BEFORE.isBound() ? Http.BEFORE.get().attempt() : 1;
        Duration growing = shorter(firstWait, longestWait);
        Duration waited = Duration.ZERO;
        for (int attempt = 1; ; attempt++) {
            try {
                return attempt == 1
                        ? work.call()
                        : ScopedValue.where(
                                        Http.BEFORE,
                                        new Before(
                                                first + attempt - 1, Duration.ZERO, waited, REASON))
                                .call(work);
            } catch (Exception failure) {
                if (failure instanceof InterruptedException || attempt == mostTries) throw failure;
                Again again = judge.apply(failure);
                if (!again.again() || again.atLeast().compareTo(longestWait) > 0) throw failure;
                waited = growing.compareTo(again.atLeast()) < 0 ? again.atLeast() : growing;
                if (left != null
                        && TimeUnit.NANOSECONDS.convert(waited) >= remaining(left, started)) {
                    throw failure;
                }
                if (Thread.currentThread().isInterrupted()) throw failure;
                FailedTry failed = new FailedTry(first + attempt - 1, failure, waited);
                Guarded.tell(() -> taker.accept(failed));
                try {
                    pause.sleep(waited);
                } catch (InterruptedException stopped) {
                    Thread.currentThread().interrupt();
                    throw failure;
                }
                // A sleep may last longer than asked, on a busy machine or one that was suspended.
                if (left != null && remaining(left, started) <= 0) throw failure;
                growing = doubled(growing);
            }
        }
    }

    private long remaining(Duration left, long started) {
        // The conversion ends at the largest number, where Duration.toNanos would throw.
        return Math.max(0, TimeUnit.NANOSECONDS.convert(left)) - (pause.nanoTime() - started);
    }

    private Duration doubled(Duration wait) {
        // Compared before it is doubled, which may be more than a Duration holds.
        return wait.compareTo(longestWait.dividedBy(2)) > 0 ? longestWait : wait.multipliedBy(2);
    }

    private static Duration shorter(Duration one, Duration other) {
        return one.compareTo(other) < 0 ? one : other;
    }

    /**
     * What the caller says of a failure.
     *
     * @param again whether the work may be repeated
     * @param atLeast the wait a service asked for, 0 for none; the growing wait holds when longer
     */
    public record Again(boolean again, Duration atLeast) {
        /** The failure is the caller's. */
        public static final Again NO = new Again(false, Duration.ZERO);

        /** The work is repeated after the growing wait. */
        public static final Again YES = new Again(true, Duration.ZERO);

        /** Requires a wait of 0 or more. */
        public Again {
            if (atLeast.isNegative()) {
                throw new IllegalArgumentException("Expected no negative wait");
            }
        }

        /** The work is repeated no sooner than after this wait. */
        public static Again after(Duration atLeast) {
            return new Again(true, atLeast);
        }
    }

    /**
     * A failed try that is to be followed by another.
     *
     * @param attempt the number of the failed try, 1 for the first unless the caller bound another
     * @param failure what the try threw
     * @param delay how long is waited before the next
     */
    public record FailedTry(int attempt, Exception failure, Duration delay) {
        /** Names the failure's type alone, since its message may hold an address or a secret. */
        @Override
        public String toString() {
            return "FailedTry[attempt="
                    + attempt
                    + ", failure="
                    + failure.getClass().getName()
                    + ", delay="
                    + delay
                    + "]";
        }
    }

    /** How the time between two tries passes. */
    @FunctionalInterface
    public interface Pause {
        /** Returns once the wait is over. */
        void sleep(Duration wait) throws InterruptedException;

        /** Returns the time as {@link System#nanoTime} does, which a waiting test moves on. */
        default long nanoTime() {
            return System.nanoTime();
        }
    }
}
