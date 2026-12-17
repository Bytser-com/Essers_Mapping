package be.pxl.services.runtime;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Thread-safe mutable UTC {@link Clock} for deterministic time progression in Runtime tests.
 */
public final class MutableTestClock extends Clock {

    private final AtomicReference<Instant> current;

    public MutableTestClock(Instant initial) {
        this.current = new AtomicReference<>(initial);
    }

    public void advance(Duration delta) {
        current.updateAndGet(now -> now.plus(delta));
    }

    @Override
    public ZoneId getZone() {
        return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
        return this;
    }

    @Override
    public Instant instant() {
        return current.get();
    }
}
