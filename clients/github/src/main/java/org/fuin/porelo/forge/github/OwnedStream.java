package org.fuin.porelo.forge.github;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.atomic.AtomicBoolean;
import org.jspecify.annotations.Nullable;

/**
 * The caller's stream of a file to send: the transport may not close it, gets it once and reads
 * nothing once the call is over. What it throws is kept, since the transport hides it behind its
 * own failure.
 */
final class OwnedStream extends FilterInputStream {
    private final AtomicBoolean given = new AtomicBoolean();
    private volatile @Nullable Throwable broken;

    /** Guarded by this, so that no read starts once the call is over. */
    private boolean over;

    OwnedStream(InputStream stream) {
        super(stream);
    }

    /** Gives the stream once and then none, so a second try fails instead of sending nothing. */
    @Nullable InputStream once() {
        return given.compareAndSet(false, true) ? this : null;
    }

    /** Returns what the stream threw, or null. */
    @Nullable Throwable broken() {
        return broken;
    }

    /**
     * Ends the reading for good, after a read in progress; the stream is the caller's alone again.
     */
    synchronized void end() {
        over = true;
    }

    private void requireCall() throws IOException {
        if (over) throw new IOException("The upload is over");
    }

    @Override
    public synchronized int read() throws IOException {
        requireCall();
        try {
            return super.read();
        } catch (IOException | RuntimeException | Error failure) {
            broken = failure;
            throw failure;
        }
    }

    @Override
    public synchronized int read(byte[] into, int offset, int length) throws IOException {
        requireCall();
        try {
            return super.read(into, offset, length);
        } catch (IOException | RuntimeException | Error failure) {
            broken = failure;
            throw failure;
        }
    }

    @Override
    public void close() {
        // It is the caller's to close.
    }
}
