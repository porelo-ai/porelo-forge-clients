package org.fuin.porelo.forge.github.fake;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import org.jspecify.annotations.Nullable;

/**
 * GitHub's primary rate limit as the fake keeps it: one budget for REST, {@code core}, and one for
 * GraphQL, {@code graphql}, each of the same size an hour. A budget's hour starts with the first
 * request that spends from it and ends at its reset, by the board's clock; past the reset it is
 * whole again. A request of a budget spent answers GitHub's primary rate limit.
 */
final class RateBudget {
    /** GitHub's budget of a token an hour, for REST requests and GraphQL points alike. */
    static final int GITHUB_LIMIT = 5000;

    private static final Duration HOUR = Duration.ofHours(1);

    /** What a budget holds now. */
    record Snapshot(String resource, int limit, int remaining, Instant reset) {
        int used() {
            return limit - remaining;
        }
    }

    private final Board board;
    private int limit = GITHUB_LIMIT;
    private final Window core = new Window("core");
    private final Window graphQl = new Window("graphql");

    /** One resource's spending in its current hour. */
    private static final class Window {
        final String resource;
        int used;
        @Nullable Instant reset;

        Window(String resource) {
            this.resource = resource;
        }
    }

    RateBudget(Board board) {
        this.board = board;
    }

    /** Sets the size of each budget an hour; what was spent in the current hour stays spent. */
    synchronized void limit(int perHour) {
        if (perHour < 1) throw new IllegalArgumentException("Expected a limit of 1 or more");
        limit = perHour;
    }

    /** Whether the resource's budget is spent, so its next request is refused. */
    synchronized boolean spent(boolean graphQl) {
        Window window = window(graphQl);
        return window.used >= limit;
    }

    /** Spends points of the resource's budget, starting its hour if none runs. */
    synchronized Snapshot spend(boolean graphQl, int points) {
        Window window = window(graphQl);
        if (window.reset == null) window.reset = now().plus(HOUR);
        window.used = (int) Math.min(limit, (long) window.used + Math.max(0, points));
        return snapshot(window);
    }

    /** What the resource's budget holds now. */
    synchronized Snapshot snapshot(boolean graphQl) {
        return snapshot(window(graphQl));
    }

    private Snapshot snapshot(Window window) {
        Instant reset = window.reset == null ? now().plus(HOUR) : window.reset;
        return new Snapshot(window.resource, limit, Math.max(0, limit - window.used), reset);
    }

    /** The resource's window, whole again once the board's clock reached its reset. */
    private Window window(boolean graphQl) {
        Window window = graphQl ? this.graphQl : core;
        if (window.reset != null && !now().isBefore(window.reset)) {
            window.used = 0;
            window.reset = null;
        }
        return window;
    }

    // To the second, as GitHub names a reset.
    private Instant now() {
        return board.now().truncatedTo(ChronoUnit.SECONDS);
    }
}
