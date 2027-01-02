package org.fuin.porelo.forge.github.fake;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/** The faults planned for coming requests, each for the next requests whose kind starts so. */
public final class FaultPlan {
    private final Deque<Planned> planned = new ArrayDeque<>();

    private record Planned(String kindPrefix, Fault fault, int[] left) {}

    /**
     * Answers the next {@code count} requests whose kind starts with the prefix with the fault; an
     * empty prefix matches every request. A fault of writes alone passes over a read.
     */
    public synchronized FaultPlan next(int count, String kindPrefix, Fault fault) {
        if (count <= 0) throw new IllegalArgumentException("Expected a positive count");
        planned.add(
                new Planned(
                        Objects.requireNonNull(kindPrefix),
                        Objects.requireNonNull(fault),
                        new int[] {count}));
        return this;
    }

    /** Drops every planned fault. */
    public synchronized void clear() {
        planned.clear();
    }

    /**
     * The fault for a request of the kind given, a write or a read, taking it from the plan, or
     * null for none.
     */
    synchronized @Nullable Fault take(String kind, boolean write) {
        for (var iterator = planned.iterator(); iterator.hasNext(); ) {
            Planned entry = iterator.next();
            if (!write && entry.fault() == Fault.SECONDARY_WRITE_LIMIT) continue;
            if (kind.startsWith(entry.kindPrefix())) {
                if (--entry.left()[0] == 0) iterator.remove();
                return entry.fault();
            }
        }
        return null;
    }
}
