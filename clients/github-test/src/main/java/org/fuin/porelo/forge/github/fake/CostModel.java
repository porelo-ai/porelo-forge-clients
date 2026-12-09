package org.fuin.porelo.forge.github.fake;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * The time GitHub would take for a request: a latency by its kind, plus the time of each part of a
 * mutation by its field, plus its bytes at a bandwidth. Past the cut, GitHub ends a mutation with a
 * 502 having applied the parts that ended before it. The fake charges it as simulated time and, by
 * default, does not wait, so a run over a board of real size takes seconds; a wait factor above
 * zero makes it also wait that share of it.
 *
 * @param latencies the latency by request kind, as {@link Route#kind} names it
 * @param otherLatency the latency of a kind not named
 * @param bytesPerSecond the bandwidth the answer's bytes travel at
 * @param waitFactor the share of the charged time the fake actually waits, 0 for none
 * @param partLatencies the time a mutation's part takes by its mutation field, such as {@code
 *     addProjectV2ItemById}; a field not named adds nothing
 * @param cut the time at which GitHub ends a mutation with a 502, or null for none
 */
public record CostModel(
        Map<String, Duration> latencies,
        Duration otherLatency,
        long bytesPerSecond,
        double waitFactor,
        Map<String, Duration> partLatencies,
        @Nullable Duration cut) {
    /**
     * Requires a bandwidth, latencies of 0 or more, so no answer ends before it starts, a finite
     * factor of 0 or more, so the fake never waits forever, and a cut after the start; NaN is
     * refused, since every comparison lets it pass.
     */
    public CostModel {
        latencies = Map.copyOf(latencies);
        partLatencies = Map.copyOf(partLatencies);
        Objects.requireNonNull(otherLatency, "otherLatency");
        if (bytesPerSecond <= 0) throw new IllegalArgumentException("Expected a bandwidth");
        if (!Double.isFinite(waitFactor) || waitFactor < 0)
            throw new IllegalArgumentException("Expected a finite factor of 0 or more");
        if (otherLatency.isNegative()
                || latencies.values().stream().anyMatch(Duration::isNegative)
                || partLatencies.values().stream().anyMatch(Duration::isNegative))
            throw new IllegalArgumentException("Expected latencies of 0 or more");
        if (cut != null && !cut.isPositive())
            throw new IllegalArgumentException("Expected a cut after the start");
    }

    /** A model that charges no part of a mutation and cuts none. */
    public CostModel(
            Map<String, Duration> latencies,
            Duration otherLatency,
            long bytesPerSecond,
            double waitFactor) {
        this(latencies, otherLatency, bytesPerSecond, waitFactor, Map.of(), null);
    }

    /**
     * The model measured against github.com from the operator's line: the time to GitHub's first
     * byte by request kind, each mutation's part by its field, GitHub's cut at 10 s, and the rest
     * at 1.5 MB/s.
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
                0,
                measuredParts(),
                Duration.ofSeconds(10));
    }

    /**
     * Each part on top of the mutation's 400 ms, from the times the client's notes measure: an item
     * added, a close or a reopen 0.9 s, so 5 take 4.9 s and 10 stay under the cut at 9.4 s; a value
     * or a set of labels or assignees 0.55 s, so 8 values take 4.8 s and 20 pass the cut after 17;
     * a comment or a new issue 0.7 s, so 5 new issues take 3.9 s and 10 7.4 s; a text 0.6 s, so 16
     * reach the cut after 15; a link 0.5 s. A type, a place and an item taken off are not measured
     * and take 0.6 s, as the client weighs every other change.
     */
    private static Map<String, Duration> measuredParts() {
        Duration added = Duration.ofMillis(900);
        Duration value = Duration.ofMillis(550);
        Duration text = Duration.ofMillis(600);
        Duration link = Duration.ofMillis(500);
        Duration comment = Duration.ofMillis(700);
        Duration unmeasured = Duration.ofMillis(600);
        return Map.ofEntries(
                Map.entry("addProjectV2ItemById", added),
                Map.entry("closeIssue", added),
                Map.entry("reopenIssue", added),
                Map.entry("updateProjectV2ItemFieldValue", value),
                Map.entry("clearProjectV2ItemFieldValue", value),
                Map.entry("replaceActorsForAssignable", value),
                Map.entry("updateIssue", text),
                Map.entry("addBlockedBy", link),
                Map.entry("removeBlockedBy", link),
                Map.entry("addSubIssue", link),
                Map.entry("removeSubIssue", link),
                Map.entry("addComment", comment),
                Map.entry("createIssue", comment),
                Map.entry("updateIssueIssueType", unmeasured),
                Map.entry("reprioritizeSubIssue", unmeasured),
                Map.entry("updateProjectV2ItemPosition", unmeasured),
                Map.entry("deleteProjectV2Item", unmeasured),
                Map.entry("updateProjectV2Field", unmeasured));
    }

    /** Returns this model, waiting the given share of every charged time. */
    public CostModel waiting(double factor) {
        return new CostModel(latencies, otherLatency, bytesPerSecond, factor, partLatencies, cut);
    }

    /** The time charged for an answer of the kind and size given. */
    public Duration charge(String kind, long bytes) {
        return charge(kind, List.of(), bytes);
    }

    /**
     * The time charged for an answer of the kind and size given to a mutation whose parts, by their
     * fields, GitHub worked on: the cut once they reach it, since GitHub then answers at the cut.
     */
    public Duration charge(String kind, List<String> parts, long bytes) {
        Duration work = work(kind, parts, parts.size());
        if (cut != null && !parts.isEmpty() && work.compareTo(cut) >= 0) return cut;
        return work.plusNanos(bytes * 1_000_000_000L / bytesPerSecond);
    }

    /**
     * How many of a mutation's parts, by their fields, end before the cut: all of them when the
     * model has no cut or they fit.
     */
    public int partsBeforeCut(String kind, List<String> parts) {
        if (cut == null) return parts.size();
        for (int count = 1; count <= parts.size(); count++)
            if (work(kind, parts, count).compareTo(cut) >= 0) return count - 1;
        return parts.size();
    }

    /** The kind's latency and the first {@code count} parts' times. */
    private Duration work(String kind, List<String> parts, int count) {
        Duration work = latencies.getOrDefault(kind, otherLatency);
        for (String part : parts.subList(0, count))
            work = work.plus(partLatencies.getOrDefault(part, Duration.ZERO));
        return work;
    }
}
