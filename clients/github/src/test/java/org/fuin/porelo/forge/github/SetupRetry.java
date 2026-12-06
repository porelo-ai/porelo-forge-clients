package org.fuin.porelo.forge.github;

import java.time.Duration;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.function.Consumer;

/**
 * Tries a setup step of the issue recorder again when GitHub fails it for a moment, never a
 * recorded request: at most four tries, waiting 2, 4 and 8 s between them, or a rate limit's own
 * delay up to a minute.
 */
final class SetupRetry {
    static final int TRIES = 4;
    static final Duration MOST_WAIT = Duration.ofMinutes(1);

    /** Waits between two tries; a test passes one that only notes the wait. */
    interface Sleeper {
        void sleep(Duration wait) throws InterruptedException;
    }

    /** A step that changes something, run again after a read showed what it left. */
    interface Write {
        void make() throws Exception;
    }

    /** Waits on the clock. */
    static final Sleeper CLOCK = wait -> Thread.sleep(wait.toMillis());

    private SetupRetry() {}

    /**
     * Runs a step, trying it again while GitHub answers it unavailable or rate-limited; any other
     * failure, a write that may have been taken among them, is a fault of the run and thrown at
     * once.
     */
    static <T> T run(String what, Callable<T> step, Sleeper sleeper, Consumer<String> report)
            throws Exception {
        return run(what, step, sleeper, report, false);
    }

    /**
     * Runs a step that looks before it writes, so a write whose answer was lost may be tried again
     * too: the next try finds what the lost one made.
     */
    static <T> T runChecked(String what, Callable<T> step, Sleeper sleeper, Consumer<String> report)
            throws Exception {
        return run(what, step, sleeper, report, true);
    }

    /** Makes a field unless the project already has one of that name; says whether it made one. */
    static boolean createUnlessPresent(String name, Callable<Set<String>> present, Write create)
            throws Exception {
        if (present.call().contains(name)) return false;
        create.make();
        return true;
    }

    private static <T> T run(
            String what,
            Callable<T> step,
            Sleeper sleeper,
            Consumer<String> report,
            boolean checked)
            throws Exception {
        java.util.List<GitHubException> earlier = new java.util.ArrayList<>();
        for (int attempt = 1; ; attempt++) {
            try {
                return step.call();
            } catch (GitHubException failure) {
                FailureKind kind = failure.kind();
                boolean passing =
                        kind == FailureKind.UNAVAILABLE
                                || kind == FailureKind.RATE_LIMITED
                                || (checked && kind == FailureKind.WRITE_OUTCOME_UNKNOWN);
                if (!passing || attempt == TRIES) {
                    for (var before : earlier) if (before != failure) failure.addSuppressed(before);
                    throw failure;
                }
                earlier.add(failure);
                Duration wait = Duration.ofSeconds(1L << attempt);
                Duration delay = failure.delay();
                if (kind == FailureKind.RATE_LIMITED && delay != null && delay.compareTo(wait) > 0)
                    wait = delay.compareTo(MOST_WAIT) > 0 ? MOST_WAIT : delay;
                // The kind and GitHub's request id only: a failure's words may hold a credential.
                report.accept(
                        "setup step '"
                                + what
                                + "' failed on try "
                                + attempt
                                + " with "
                                + kind
                                + (failure.requestId() == null
                                        ? ""
                                        : " (request " + failure.requestId() + ")")
                                + "; trying again in "
                                + wait.toSeconds()
                                + " s");
                sleeper.sleep(wait);
            }
        }
    }
}
