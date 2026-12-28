package org.fuin.porelo.forge.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import org.fuin.porelo.forge.http.Retry.Again;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** Runs work that fails, on a clock that only the waits and the work move on. */
class RetryTest {
    private static final Function<Exception, Again> REPEATED = failure -> Again.YES;
    private static final Duration LONG = Duration.ofSeconds(Long.MAX_VALUE);

    /** Begins just before the number overflows, as System.nanoTime may. */
    private long now = Long.MAX_VALUE - 5;

    private Duration oversleep = Duration.ZERO;
    private final List<Duration> waits = new ArrayList<>();
    private final List<Exception> thrown = new ArrayList<>();
    private final List<String> bound = new ArrayList<>();
    private final Retry retry = clocked(Retry.STANDARD);

    @AfterEach
    void theThreadIsLeftUninterrupted() {
        Thread.interrupted();
    }

    // Prevents a passing fault from failing a call, and tries that follow each other at once.
    @Test
    void aFailedTryIsRepeatedAfterAGrowingWaitUntilItSucceeds() throws Exception {
        assertThat(retry.call(null, REPEATED, failing(2))).as("the answer").isEqualTo("done");
        assertThat(waits).as("the waits").containsExactly(seconds(1), seconds(2));
    }

    // Prevents tries without an end, and a failure that hides the service's own.
    @Test
    void theLastFailureIsThrownOnceTheTriesAreUsedUp() {
        Throwable end = catchThrowable(() -> retry.call(null, REPEATED, failing(9)));
        assertThat(thrown).as("the tries").hasSize(4);
        assertThat(end).as("the last failure itself").isSameAs(thrown.getLast());
        assertThat(waits).as("the waits").containsExactly(seconds(1), seconds(2), seconds(4));
    }

    // Prevents a write from being sent twice.
    @Test
    void workTheCallerDoesNotRepeatRunsOnce() {
        assertThatThrownBy(() -> retry.call(null, failure -> Again.NO, failing(9)))
                .as("the failure")
                .isInstanceOf(IOException.class);
        assertThatThrownBy(() -> clocked(Retry.NONE).call(null, REPEATED, failing(9)))
                .as("the failure without a retry")
                .isInstanceOf(IOException.class);
        assertThat(thrown).as("one try each").hasSize(2);
        assertThat(waits).as("no wait").isEmpty();
    }

    // Prevents asking a service again before the time it named, and a wait of any length it names.
    @Test
    void aNamedWaitIsKeptUpToTheLongest() {
        assertThatThrownBy(() -> retry.call(null, failure -> Again.after(seconds(60)), failing(9)))
                .as("the longest wait")
                .isInstanceOf(IOException.class);
        assertThat(waits).as("kept each time").containsOnly(seconds(60)).hasSize(3);

        waits.clear();
        assertThatThrownBy(
                        () ->
                                retry.call(
                                        null,
                                        failure -> Again.after(seconds(60).plusNanos(1)),
                                        failing(9)))
                .as("a longer one")
                .isInstanceOf(IOException.class);
        assertThat(waits).as("ends at once").isEmpty();
    }

    // Prevents a named wait of 0 from sending all tries at once.
    @Test
    void aNamedWaitShorterThanTheGrowingOneDoesNotShortenIt() throws Exception {
        retry.call(null, failure -> Again.after(Duration.ZERO), failing(1));
        assertThat(waits).as("the growing wait").containsExactly(seconds(1));
    }

    // Prevents a call from outliving its deadline, and a wait that cannot help.
    @Test
    void aWaitThatDoesNotEndBeforeTheDeadlineIsNotBegun() {
        assertThatThrownBy(() -> retry.call(seconds(3), REPEATED, failing(9)))
                .as("the failure")
                .isInstanceOf(IOException.class);
        assertThat(waits).as("1 s fits, 2 s end with the deadline").containsExactly(seconds(1));
    }

    // Prevents a try after the deadline when the machine woke the thread late.
    @Test
    void noTryStartsOnceTheWaitWentPastTheDeadline() {
        oversleep = seconds(5);
        assertThatThrownBy(() -> retry.call(seconds(3), REPEATED, failing(9)))
                .as("the failure")
                .isInstanceOf(IOException.class);
        assertThat(thrown).as("one try").hasSize(1);
    }

    // Prevents an overflow from ending the call or sending without a wait.
    @Test
    void theLongestTimesAreHeld() throws Exception {
        Retry patient = clocked(new Retry(4, Duration.ofDays(1), LONG));
        assertThat(patient.call(LONG, REPEATED, failing(3))).as("the answer").isEqualTo("done");
        assertThat(waits)
                .as("the waits")
                .containsExactly(Duration.ofDays(1), Duration.ofDays(2), Duration.ofDays(4));
    }

    // Prevents waits that grow without a bound, and a doubling that overflows and hides the
    // failure.
    @Test
    void aGrowingWaitStopsAtTheLongest() {
        assertThatThrownBy(
                        () ->
                                clocked(new Retry(4, seconds(40), seconds(60)))
                                        .call(null, REPEATED, failing(9)))
                .as("the failure")
                .isInstanceOf(IOException.class);
        assertThat(waits).as("the waits").containsExactly(seconds(40), seconds(60), seconds(60));

        waits.clear();
        thrown.clear();
        Duration most = LONG.minusSeconds(1);
        assertThatThrownBy(
                        () ->
                                new Retry(3, most, LONG)
                                        .pausing(waits::add)
                                        .call(null, REPEATED, failing(9)))
                .as("the failure, not an overflow")
                .isSameAs(thrown.getLast());
        assertThat(waits).as("the longest waits").containsExactly(most, LONG);
    }

    // Prevents repeating on a deadline that passed before the call began.
    @Test
    void aDeadlineAlreadyPastAllowsNoRepeat() {
        assertThatThrownBy(() -> retry.call(Duration.ofNanos(Long.MIN_VALUE), REPEATED, failing(9)))
                .as("the failure")
                .isInstanceOf(IOException.class);
        assertThat(waits).as("no wait").isEmpty();
    }

    // Prevents a caller that is told to stop from waiting on or losing the interrupt.
    @Test
    void anInterruptEndsTheCallAndStaysSet() {
        Retry interrupted =
                Retry.STANDARD.pausing(
                        wait -> {
                            throw new InterruptedException();
                        });
        assertThatThrownBy(() -> interrupted.call(null, REPEATED, failing(9)))
                .as("the last failure")
                .isSameAs(thrown.getLast());
        assertThat(thrown).as("one try").hasSize(1);
        assertThat(Thread.currentThread().isInterrupted()).as("the thread's flag").isTrue();

        assertThatThrownBy(() -> retry.call(null, REPEATED, failing(9)))
                .as("on a thread already interrupted")
                .isInstanceOf(IOException.class);
        assertThat(thrown).as("one more try").hasSize(2);
        assertThat(waits).as("no wait").isEmpty();
    }

    // Prevents an interrupt from being taken for a fault of the service.
    @Test
    void theWorksOwnInterruptIsNeverRepeated() {
        InterruptedException stop = new InterruptedException();
        List<Exception> judged = new ArrayList<>();
        assertThatThrownBy(
                        () ->
                                retry.call(
                                        null,
                                        failure -> {
                                            judged.add(failure);
                                            return Again.YES;
                                        },
                                        () -> {
                                            throw stop;
                                        }))
                .as("the interrupt")
                .isSameAs(stop);
        assertThat(judged).as("asked of nobody").isEmpty();
    }

    // Prevents an observer from being told a wrong number, or losing what the caller bound.
    @Test
    void eachTryAfterTheFirstIsBoundWithItsNumberAndWait() throws Exception {
        Before callers = new Before(1, seconds(7), Duration.ZERO, "turn");
        ScopedValue.where(Http.BEFORE, callers).call(() -> retry.call(null, REPEATED, failing(2)));
        assertThat(bound)
                .as("what each try had bound")
                .containsExactly(
                        "1 PT7S PT0S turn", "2 PT0S PT1S failed try", "3 PT0S PT2S failed try");
        assertThat(Http.BEFORE.isBound()).as("nothing stays bound").isFalse();

        bound.clear();
        thrown.clear();
        ScopedValue.where(Http.BEFORE, new Before(3, Duration.ZERO, Duration.ZERO, "again"))
                .call(() -> retry.call(null, REPEATED, failing(1)));
        assertThat(bound)
                .as("counted on from the caller's own number")
                .containsExactly("3 PT0S PT0S again", "4 PT0S PT1S failed try");
    }

    // Prevents a log that names a repeat which never comes, or a taker that fails the call.
    @Test
    void theTakerIsToldOfEachTryThatIsRepeated() {
        List<Retry.FailedTry> told = new ArrayList<>();
        Retry telling =
                retry.telling(
                        failed -> {
                            told.add(failed);
                            throw new IllegalStateException("a taker's own fault");
                        });
        Thread.currentThread().setUncaughtExceptionHandler((thread, failure) -> {});
        try {
            assertThatThrownBy(() -> telling.call(null, REPEATED, failing(9)))
                    .as("the work's failure, not the taker's")
                    .isInstanceOf(IOException.class);
        } finally {
            Thread.currentThread().setUncaughtExceptionHandler(null);
        }
        assertThat(told)
                .as("each try but the last")
                .containsExactly(
                        new Retry.FailedTry(1, thrown.get(0), seconds(1)),
                        new Retry.FailedTry(2, thrown.get(1), seconds(2)),
                        new Retry.FailedTry(3, thrown.get(2), seconds(4)));
        assertThat(told.getFirst().toString())
                .as("a line without the failure's message")
                .contains("IOException")
                .doesNotContain("try 1");
    }

    private Retry clocked(Retry given) {
        return given.pausing(
                new Retry.Pause() {
                    @Override
                    public void sleep(Duration wait) {
                        waits.add(wait);
                        now += wait.plus(oversleep).toNanos();
                    }

                    @Override
                    public long nanoTime() {
                        return now;
                    }
                });
    }

    /** Fails this often, each time anew, and then answers. */
    private ScopedValue.CallableOp<String, IOException> failing(int times) {
        return () -> {
            now++;
            Before before = Http.BEFORE.isBound() ? Http.BEFORE.get() : null;
            bound.add(told(before));
            if (thrown.size() == times) return "done";
            IOException failure = new IOException("try " + (thrown.size() + 1));
            thrown.add(failure);
            throw failure;
        };
    }

    private static String told(@Nullable Before before) {
        return before == null
                ? "nothing"
                : before.attempt()
                        + " "
                        + before.queued()
                        + " "
                        + before.held()
                        + " "
                        + before.reason();
    }

    private static Duration seconds(long count) {
        return Duration.ofSeconds(count);
    }
}
