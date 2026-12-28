package net.hypixel.nerdbot.marmalade.resilience;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Delayed;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class DiscordRequestPacerTest {

    @Test
    void spacesThousandsOfAlreadyCompleteRequestsWithoutStackGrowthOrBursts() {
        ManualScheduler scheduler = new ManualScheduler();
        List<Long> startedAt = new ArrayList<>();
        DiscordRequestPacer pacer = pacer(scheduler, 20, 5, null);

        for (int index = 0; index < 10_000; index++) {
            pacer.submit(() -> {
                startedAt.add(scheduler.now());
                return CompletableFuture.completedFuture(null);
            });
        }
        scheduler.advance(Duration.ofMinutes(9));

        assertThat(startedAt).hasSize(10_000);
        for (int index = 20; index < startedAt.size(); index++) {
            assertThat(startedAt.get(index) - startedAt.get(index - 20)).isGreaterThanOrEqualTo(1_000);
        }
        assertThat(startedAt).allSatisfy(start -> assertThat(start % 50).isZero());
    }

    @Test
    void stalledRequestsHoldAllInFlightSlots() {
        ManualScheduler scheduler = new ManualScheduler();
        List<CompletableFuture<Void>> stalled = new ArrayList<>();
        AtomicInteger starts = new AtomicInteger();
        DiscordRequestPacer pacer = pacer(scheduler, 20, 5, null);

        for (int index = 0; index < 20; index++) {
            pacer.submit(() -> {
                starts.incrementAndGet();
                CompletableFuture<Void> future = new CompletableFuture<>();
                stalled.add(future);
                return future;
            });
        }
        scheduler.advance(Duration.ofSeconds(1));

        assertThat(starts).hasValue(5);
        stalled.getFirst().complete(null);
        scheduler.advance(Duration.ZERO);
        assertThat(starts).hasValue(6);
    }

    @Test
    void safetyStopPausesAndResumesAtTheEndOfTheRollingWindow() {
        ManualScheduler scheduler = new ManualScheduler();
        DiscordRejectionCounter counter = new DiscordRejectionCounter(clock(scheduler));
        DiscordRequestPacer pacer = pacer(scheduler, 20, 5, counter);
        AtomicInteger starts = new AtomicInteger();

        for (int index = 0; index <= DiscordRejectionCounter.DEFAULT_PAUSE_THRESHOLD; index++) {
            counter.recordResponse(switch (index % 3) {
                case 0 -> 401;
                case 1 -> 403;
                default -> 429;
            });
        }
        pacer.submit(() -> {
            starts.incrementAndGet();
            return CompletableFuture.completedFuture(null);
        });
        scheduler.advance(Duration.ofMinutes(9));
        assertThat(starts).hasValue(0);

        scheduler.advance(Duration.ofMinutes(1).plusMillis(1));
        assertThat(starts).hasValue(1);
    }

    @Test
    void thrownAndFailedSuppliersReleaseTheirSlots() {
        ManualScheduler scheduler = new ManualScheduler();
        DiscordRequestPacer pacer = pacer(scheduler, 10, 1, null);
        AtomicInteger starts = new AtomicInteger();
        CompletableFuture<Void> thrown = pacer.submit(() -> {
            starts.incrementAndGet();
            throw new IllegalStateException("broken");
        });
        CompletableFuture<Void> failed = pacer.submit(() -> {
            starts.incrementAndGet();
            return CompletableFuture.failedFuture(new IllegalStateException("also broken"));
        });
        CompletableFuture<Void> succeeds = pacer.submit(() -> {
            starts.incrementAndGet();
            return CompletableFuture.completedFuture(null);
        });

        scheduler.advance(Duration.ofSeconds(1));

        assertThat(thrown).isCompletedExceptionally();
        assertThat(failed).isCompletedExceptionally();
        assertThat(succeeds).isCompleted();
        assertThat(starts).hasValue(3);
    }

    private DiscordRequestPacer pacer(ManualScheduler scheduler, int startsPerSecond, int maxInFlight,
                                      DiscordRejectionCounter counter) {
        DiscordRequestPacer.Builder builder = DiscordRequestPacer.builder()
            .scheduler(scheduler)
            .clock(clock(scheduler))
            .maxStartsPerSecond(startsPerSecond)
            .maxInFlight(maxInFlight);
        if (counter != null) {
            builder.rejectionCounter(counter);
        }
        return builder.build();
    }

    private Clock clock(ManualScheduler scheduler) {
        return new Clock() {
            @Override
            public ZoneOffset getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(java.time.ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return Instant.ofEpochMilli(scheduler.now());
            }
        };
    }

    private static final class ManualScheduler extends AbstractExecutorService implements ScheduledExecutorService {

        private final List<Task> tasks = new ArrayList<>();
        private long now;
        private boolean shutdown;

        long now() {
            return now;
        }

        void advance(Duration duration) {
            long target = now + duration.toMillis();
            while (true) {
                Task next = tasks.stream().filter(task -> !task.cancelled && task.due <= target)
                    .min(Comparator.comparingLong(task -> task.due)).orElse(null);
                if (next == null) {
                    now = target;
                    return;
                }
                tasks.remove(next);
                now = next.due;
                next.command.run();
                next.done = true;
            }
        }

        @Override
        public ScheduledFuture<?> schedule(Runnable command, long delay, TimeUnit unit) {
            if (shutdown) {
                throw new RejectedExecutionException();
            }
            Task task = new Task(command, now + Math.max(0, unit.toMillis(delay)));
            tasks.add(task);
            return task;
        }

        @Override
        public void execute(Runnable command) {
            command.run();
        }

        @Override
        public <V> ScheduledFuture<V> schedule(Callable<V> callable, long delay, TimeUnit unit) {
            throw new UnsupportedOperationException();
        }

        @Override
        public ScheduledFuture<?> scheduleAtFixedRate(Runnable command, long initialDelay, long period, TimeUnit unit) {
            throw new UnsupportedOperationException();
        }

        @Override
        public ScheduledFuture<?> scheduleWithFixedDelay(Runnable command, long initialDelay, long delay, TimeUnit unit) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void shutdown() {
            shutdown = true;
        }

        @Override
        public List<Runnable> shutdownNow() {
            shutdown = true;
            return List.of();
        }

        @Override
        public boolean isShutdown() {
            return shutdown;
        }

        @Override
        public boolean isTerminated() {
            return shutdown;
        }

        @Override
        public boolean awaitTermination(long timeout, TimeUnit unit) {
            return true;
        }

        private final class Task implements ScheduledFuture<Object> {

            private final Runnable command;
            private final long due;
            private boolean cancelled;
            private boolean done;

            private Task(Runnable command, long due) {
                this.command = command;
                this.due = due;
            }

            @Override
            public long getDelay(TimeUnit unit) {
                return unit.convert(due - now, TimeUnit.MILLISECONDS);
            }

            @Override
            public int compareTo(Delayed other) {
                return Long.compare(getDelay(TimeUnit.MILLISECONDS), other.getDelay(TimeUnit.MILLISECONDS));
            }

            @Override
            public boolean cancel(boolean mayInterruptIfRunning) {
                cancelled = true;
                return true;
            }

            @Override
            public boolean isCancelled() {
                return cancelled;
            }

            @Override
            public boolean isDone() {
                return done || cancelled;
            }

            @Override
            public Object get() {
                return null;
            }

            @Override
            public Object get(long timeout, TimeUnit unit) {
                return null;
            }
        }
    }
}
