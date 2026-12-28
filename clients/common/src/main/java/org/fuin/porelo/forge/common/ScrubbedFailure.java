package org.fuin.porelo.forge.common;

import java.util.ArrayDeque;
import java.util.Collection;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * A copy of a failure whose message is cleaned as {@link ForgeWords#clean} says, since a
 * transport's message may hold an address or a header. It has the original's stack trace and class
 * name, and its cause and suppressed failures are copies too.
 */
public final class ScrubbedFailure extends Exception {
    /** More links are no failure anybody reads, and printing recurses into each. */
    private static final int MOST_LINKS = 100;

    private final String type;

    private ScrubbedFailure(Throwable original, Collection<String> lent) {
        super(original.getMessage() == null ? null : ForgeWords.clean(original.getMessage(), lent));
        type = original.getClass().getName();
    }

    /**
     * Copies a failure with everything it was caused by. The copy ends where a failure comes again
     * and after 100 of them.
     *
     * @param lent every credential and signed address the failed call was given
     */
    public static ScrubbedFailure of(Throwable failure, Collection<String> lent) {
        List<String> values = List.copyOf(lent);
        Map<Throwable, ScrubbedFailure> copies = new IdentityHashMap<>();
        Deque<Throwable> open = new ArrayDeque<>();
        ScrubbedFailure first = copy(failure, values, copies, open);
        while (!open.isEmpty()) {
            Throwable original = open.remove();
            ScrubbedFailure copy = copies.get(original);
            if (copy == null) continue;
            for (Throwable suppressed : original.getSuppressed()) {
                if (room(suppressed, copies)) {
                    copy.addSuppressed(copy(suppressed, values, copies, open));
                }
            }
        }
        return first;
    }

    private static boolean room(Throwable next, Map<Throwable, ScrubbedFailure> copies) {
        return copies.size() < MOST_LINKS && !copies.containsKey(next);
    }

    /** Copies a failure with its causes, which so come before anything suppressed. */
    private static ScrubbedFailure copy(
            Throwable original,
            Collection<String> lent,
            Map<Throwable, ScrubbedFailure> copies,
            Deque<Throwable> open) {
        ScrubbedFailure first = link(original, lent, copies, open);
        ScrubbedFailure last = first;
        Throwable cause = original.getCause();
        while (cause != null && room(cause, copies)) {
            ScrubbedFailure next = link(cause, lent, copies, open);
            last.initCause(next);
            last = next;
            cause = cause.getCause();
        }
        return first;
    }

    private static ScrubbedFailure link(
            Throwable original,
            Collection<String> lent,
            Map<Throwable, ScrubbedFailure> copies,
            Deque<Throwable> open) {
        ScrubbedFailure copy = new ScrubbedFailure(original, lent);
        copy.setStackTrace(original.getStackTrace());
        copies.put(original, copy);
        open.add(original);
        return copy;
    }

    /** Returns the original's class name and the cleaned message. */
    @Override
    public String toString() {
        String message = getMessage();
        return message == null ? type : type + ": " + message;
    }
}
