package org.fuin.porelo.forge.github.fake;

import java.time.Duration;
import java.util.Map;
import java.util.Objects;

/**
 * The time GitHub would take for a request: a latency by its kind, plus its bytes at a bandwidth.
 * The fake charges it as simulated time and, by default, does not wait, so a run over a board of
 * real size takes seconds; a wait factor above zero makes it also wait that share of it.
 *
 * @param latencies the latency by request kind, as {@link Route#kind} names it
 * @param otherLatency the latency of a kind not named
 * @param bytesPerSecond the bandwidth the answer's bytes travel at
 * @param waitFactor the share of the charged time the fake actually waits, 0 for none
 */
public record CostModel(
        Map<String, Duration> latencies,
        Duration otherLatency,
        long bytesPerSecond,
        double waitFactor) {
    /**
     * Requires a bandwidth, latencies of 0 or more, so no answer ends before it starts, and a
     * finite factor of 0 or more, so the fake never waits forever; NaN is refused, since every
     * comparison lets it pass.
     */
    public CostModel {
        latencies = Map.copyOf(latencies);
        Objects.requireNonNull(otherLatency, "otherLatency");
        if (bytesPerSecond <= 0) throw new IllegalArgumentException("Expected a bandwidth");
        if (!Double.isFinite(waitFactor) || waitFactor < 0)
            throw new IllegalArgumentException("Expected a finite factor of 0 or more");
        if (otherLatency.isNegative() || latencies.values().stream().anyMatch(Duration::isNegative))
            throw new IllegalArgumentException("Expected latencies of 0 or more");
    }

    /**
     * The model measured against github.com from the operator's line: the time to GitHub's first
     * byte by request kind, and the rest at 1.5 MB/s.
     */
    public static CostModel measured() {
        return new CostModel(
                Map.of(
                        "GraphQL ProjectItems", Duration.ofMillis(3000),
                        "GraphQL ProjectItemStamps", Duration.ofMillis(1400),
                        // Measured with 2 repositories and 1 issue id; a larger look is not
                        // measured. The project fields query alone measured 440 ms.
                        "GraphQL Look", Duration.ofMillis(550),
                        "GET /orgs/{org}/projectsV2/{number}/items", Duration.ofMillis(1000),
                        "GET /repos/{owner}/{repo}/issues", Duration.ofMillis(1000)),
                Duration.ofMillis(400),
                1_500_000,
                0);
    }

    /** Returns this model, waiting the given share of every charged time. */
    public CostModel waiting(double factor) {
        return new CostModel(latencies, otherLatency, bytesPerSecond, factor);
    }

    /** The time charged for an answer of the kind and size given. */
    public Duration charge(String kind, long bytes) {
        Duration latency = latencies.getOrDefault(kind, otherLatency);
        return latency.plusNanos(bytes * 1_000_000_000L / bytesPerSecond);
    }
}
