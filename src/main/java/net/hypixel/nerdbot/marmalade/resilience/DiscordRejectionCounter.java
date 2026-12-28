package net.hypixel.nerdbot.marmalade.resilience;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Objects;

/**
 * Counts Discord HTTP rejections in a rolling window and asks bulk work to pause before Discord
 * blocks the server IP.
 *
 * <p>The counter pauses above {@link #DEFAULT_PAUSE_THRESHOLD}, rather than near Discord's
 * 10,000-rejection IP block threshold, because rejections are shared by every bot on that IP.
 */
public final class DiscordRejectionCounter {

    /** Discord blocks an IP after 10,000 rejections in ten minutes; leave a large shared-bot margin. */
    public static final int DEFAULT_PAUSE_THRESHOLD = 500;
    /** Discord's IP rejection window. */
    public static final Duration DEFAULT_WINDOW = Duration.ofMinutes(10);

    private static final Logger LOG = LoggerFactory.getLogger(DiscordRejectionCounter.class);

    private final Clock clock;
    private final Duration window;
    private final int pauseThreshold;
    private final Deque<Long> rejections = new ArrayDeque<>();
    private Runnable stateChanged = () -> { };
    private boolean paused;

    public DiscordRejectionCounter(Clock clock) {
        this(clock, DEFAULT_WINDOW, DEFAULT_PAUSE_THRESHOLD);
    }

    public DiscordRejectionCounter(Clock clock, Duration window, int pauseThreshold) {
        this.clock = Objects.requireNonNull(clock, "clock");
        this.window = Objects.requireNonNull(window, "window");
        if (window.isNegative() || window.isZero()) {
            throw new IllegalArgumentException("window must be positive");
        }
        if (pauseThreshold < 0) {
            throw new IllegalArgumentException("pauseThreshold must not be negative");
        }
        this.pauseThreshold = pauseThreshold;
    }

    /** Records a response status. Only Discord's IP-blocking statuses affect the safety stop. */
    public void recordResponse(int statusCode) {
        if (statusCode != 401 && statusCode != 403 && statusCode != 429) {
            return;
        }

        Runnable listener;
        synchronized (this) {
            updatePaused(clock.millis());
            rejections.addLast(clock.millis());
            updatePaused(clock.millis());
            listener = stateChanged;
        }
        listener.run();
    }

    /** Returns whether bulk requests must remain paused, expiring old responses first. */
    public synchronized boolean isPaused() {
        updatePaused(clock.millis());
        return paused;
    }

    /** Returns the delay until the oldest rejection can change a paused state. */
    synchronized Duration timeUntilStateMayChange() {
        updatePaused(clock.millis());
        if (!paused || rejections.isEmpty()) {
            return Duration.ZERO;
        }
        long expiresAt = rejections.peekFirst() + window.toMillis();
        return Duration.ofMillis(Math.max(1, expiresAt - clock.millis() + 1));
    }

    synchronized int rejectionCount() {
        updatePaused(clock.millis());
        return rejections.size();
    }

    synchronized void onStateChanged(Runnable listener) {
        stateChanged = Objects.requireNonNull(listener, "listener");
    }

    private void updatePaused(long now) {
        long cutoff = now - window.toMillis();
        while (!rejections.isEmpty() && rejections.peekFirst() <= cutoff) {
            rejections.removeFirst();
        }

        boolean nowPaused = rejections.size() > pauseThreshold;
        if (nowPaused == paused) {
            return;
        }
        paused = nowPaused;
        if (paused) {
            LOG.warn("Pausing bulk Discord requests after {} HTTP rejections in the last {}", rejections.size(), window);
        } else {
            LOG.warn("Resuming bulk Discord requests; {} HTTP rejections remain in the last {}", rejections.size(), window);
        }
    }
}
