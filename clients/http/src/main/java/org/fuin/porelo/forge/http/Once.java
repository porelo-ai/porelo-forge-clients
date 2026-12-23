package org.fuin.porelo.forge.http;

import java.util.concurrent.atomic.AtomicBoolean;
import org.jspecify.annotations.Nullable;

/**
 * Work given to an observer to wrap: it runs once whatever the wrapper does, since a write sent
 * twice is as wrong as one never sent, and its own failure stays apart from the wrapper's.
 */
final class Once implements Runnable {
    private final Runnable work;
    private final AtomicBoolean started = new AtomicBoolean();
    private volatile @Nullable Throwable failure;

    Once(Runnable work) {
        this.work = work;
    }

    @Override
    public void run() {
        if (!started.compareAndSet(false, true)) return;
        try {
            work.run();
        } catch (Throwable own) {
            failure = own;
        }
    }

    /** Runs the work if the wrapper did not, and throws the work's own failure if it had one. */
    void finish() {
        run();
        Throwable own = failure;
        if (own != null) Once.<RuntimeException>rethrow(own);
    }

    /** Throws it as it is: a checked one may come from work in a language that checks none. */
    @SuppressWarnings("unchecked")
    private static <E extends Throwable> void rethrow(Throwable own) throws E {
        throw (E) own;
    }
}
