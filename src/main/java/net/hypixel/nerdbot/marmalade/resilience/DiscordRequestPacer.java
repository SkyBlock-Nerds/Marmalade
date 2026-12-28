package net.hypixel.nerdbot.marmalade.resilience;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * Shares a conservative Discord request budget between bulk jobs in one bot process.
 *
 * <p>It spaces starts rather than releasing a one-second burst, and retains an in-flight slot
 * until the submitted future completes. This means JDA retries of a 429 naturally apply
 * back-pressure while the request remains outstanding.
 */
public final class DiscordRequestPacer implements AutoCloseable {

    /** Discord permits 50 requests/second per bot; bulk work uses 20 so commands retain at least 30. */
    public static final int DEFAULT_MAX_STARTS_PER_SECOND = 20;
    /** A few slow JDA retries may wait, but must not let unbounded work enter JDA at once. */
    public static final int DEFAULT_MAX_IN_FLIGHT = 5;

    private final ScheduledExecutorService scheduler;
    private final Clock clock;
    private final int maxStartsPerSecond;
    private final int maxInFlight;
    private final long minimumStartGapMillis;
    private final DiscordRejectionCounter rejectionCounter;
    private final Deque<Pending<?>> pending = new ArrayDeque<>();

    private long nextStartAt;
    private int inFlight;
    private boolean drainScheduled;
    private boolean closed;

    private DiscordRequestPacer(Builder builder) {
        scheduler = Objects.requireNonNull(builder.scheduler, "scheduler");
        clock = builder.clock;
        maxStartsPerSecond = builder.maxStartsPerSecond;
        maxInFlight = builder.maxInFlight;
        minimumStartGapMillis = (long) Math.ceil(1_000.0 / maxStartsPerSecond);
        rejectionCounter = builder.rejectionCounter == null
            ? new DiscordRejectionCounter(clock)
            : builder.rejectionCounter;
        rejectionCounter.onStateChanged(this::scheduleDrain);
    }

    public static Builder builder() {
        return new Builder();
    }

    /** Adds work to the shared budget without invoking its supplier until a start slot is available. */
    public <T> CompletableFuture<T> submit(Supplier<CompletableFuture<T>> supplier) {
        Objects.requireNonNull(supplier, "supplier");
        Pending<T> request = new Pending<>(supplier);
        synchronized (this) {
            if (closed) {
                request.future.cancel(false);
                return request.future;
            }
            pending.addLast(request);
            scheduleDrainLocked();
        }
        return request.future;
    }

    /** The shared rejection counter that an HTTP interceptor should feed. */
    public DiscordRejectionCounter getRejectionCounter() {
        return rejectionCounter;
    }

    /** Stops queued work without starting it. Requests already in flight are allowed to settle. */
    @Override
    public void close() {
        Deque<Pending<?>> cancelled;
        synchronized (this) {
            if (closed) {
                return;
            }
            closed = true;
            cancelled = new ArrayDeque<>(pending);
            pending.clear();
        }
        cancelled.forEach(request -> request.future.cancel(false));
    }

    private void scheduleDrain() {
        synchronized (this) {
            scheduleDrainLocked();
        }
    }

    private void scheduleDrainLocked() {
        if (closed || drainScheduled || pending.isEmpty() || inFlight >= maxInFlight) {
            return;
        }

        long delayMillis;
        if (rejectionCounter.isPaused()) {
            delayMillis = rejectionCounter.timeUntilStateMayChange().toMillis();
        } else {
            delayMillis = Math.max(0, nextStartAt - clock.millis());
        }
        drainScheduled = true;
        try {
            scheduler.schedule(this::drain, delayMillis, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException shuttingDown) {
            drainScheduled = false;
            close();
        }
    }

    private void drain() {
        Pending<?> request;
        synchronized (this) {
            drainScheduled = false;
            if (closed || pending.isEmpty() || inFlight >= maxInFlight) {
                return;
            }
            if (rejectionCounter.isPaused()) {
                scheduleDrainLocked();
                return;
            }

            long now = clock.millis();
            if (nextStartAt > now) {
                scheduleDrainLocked();
                return;
            }
            request = pending.removeFirst();
            inFlight++;
            nextStartAt = now + minimumStartGapMillis;
            scheduleDrainLocked();
        }
        start(request);
    }

    @SuppressWarnings("unchecked")
    private <T> void start(Pending<T> request) {
        try {
            CompletableFuture<T> supplied = request.supplier.get();
            if (supplied == null) {
                throw new NullPointerException("supplier returned null");
            }
            supplied.whenComplete((value, error) -> complete(request, value, error));
        } catch (Throwable error) {
            complete(request, null, error);
        }
    }

    private <T> void complete(Pending<T> request, T value, Throwable error) {
        if (error == null) {
            request.future.complete(value);
        } else {
            request.future.completeExceptionally(error);
        }
        synchronized (this) {
            inFlight--;
            scheduleDrainLocked();
        }
    }

    private static final class Pending<T> {
        private final Supplier<CompletableFuture<T>> supplier;
        private final CompletableFuture<T> future = new CompletableFuture<>();

        private Pending(Supplier<CompletableFuture<T>> supplier) {
            this.supplier = supplier;
        }
    }

    /** Builder for a process-wide pacer. */
    public static final class Builder {

        private ScheduledExecutorService scheduler;
        private Clock clock = Clock.systemUTC();
        private int maxStartsPerSecond = DEFAULT_MAX_STARTS_PER_SECOND;
        private int maxInFlight = DEFAULT_MAX_IN_FLIGHT;
        private DiscordRejectionCounter rejectionCounter;

        public Builder scheduler(ScheduledExecutorService scheduler) {
            this.scheduler = scheduler;
            return this;
        }

        public Builder clock(Clock clock) {
            this.clock = Objects.requireNonNull(clock, "clock");
            return this;
        }

        public Builder maxStartsPerSecond(int maxStartsPerSecond) {
            if (maxStartsPerSecond <= 0) {
                throw new IllegalArgumentException("maxStartsPerSecond must be positive");
            }
            this.maxStartsPerSecond = maxStartsPerSecond;
            return this;
        }

        public Builder maxInFlight(int maxInFlight) {
            if (maxInFlight <= 0) {
                throw new IllegalArgumentException("maxInFlight must be positive");
            }
            this.maxInFlight = maxInFlight;
            return this;
        }

        public Builder rejectionCounter(DiscordRejectionCounter rejectionCounter) {
            this.rejectionCounter = rejectionCounter;
            return this;
        }

        public DiscordRequestPacer build() {
            return new DiscordRequestPacer(this);
        }
    }
}
