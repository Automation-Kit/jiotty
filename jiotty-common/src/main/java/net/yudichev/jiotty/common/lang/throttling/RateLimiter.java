package net.yudichev.jiotty.common.lang.throttling;

import java.time.Instant;

import static com.google.common.base.Preconditions.checkArgument;
import static java.time.temporal.ChronoUnit.NANOS;

/// A continuous token bucket: permits refill at `permitsPerSecond`, and the bucket holds at most `maxBurst` permits. A caller may fire a burst of up to
/// `maxBurst` at once and then proceeds at the sustained rate. The burst absorbs a legitimate startup fan-out of many requests in a moment, and
/// `permitsPerSecond` caps the sustained load.
///
/// The caller supplies the time on each call and owns the clock, so behaviour is deterministic under test.
///
/// An instance is not thread-safe: the available permits are a shared counter, and the limiter holds no lock of its own. A caller must confine an instance
/// to one thread, such as a graph node's executor, or serialise [#tryAcquire] externally when several threads share one instance.
public final class RateLimiter {
    private final double permitsPerSecond;
    /// Ceiling on banked allowance — the burst size. Floored at one permit so a sub-one-per-second rate can still admit a request once enough time has passed;
    /// above that the rate alone decides how long a caller waits once its burst is spent.
    private final double maxPermits;
    private double availablePermits;
    private Instant lastRefill;

    public RateLimiter(double permitsPerSecond, double maxBurst, Instant now) {
        checkArgument(permitsPerSecond > 0, "permits per second must be positive: %s", permitsPerSecond);
        checkArgument(maxBurst > 0, "max burst must be positive: %s", maxBurst);
        this.permitsPerSecond = permitsPerSecond;
        maxPermits = Math.max(1.0, maxBurst);
        availablePermits = maxPermits;
        lastRefill = now;
    }

    /// Takes one permit as of `now`, returning whether one was available.
    public boolean tryAcquire(Instant now) {
        double elapsedSeconds = NANOS.between(lastRefill, now) / 1_000_000_000.0;
        if (elapsedSeconds > 0) {
            availablePermits = Math.min(maxPermits, availablePermits + elapsedSeconds * permitsPerSecond);
            lastRefill = now;
        }
        if (availablePermits < 1.0) {
            return false;
        }
        availablePermits -= 1.0;
        return true;
    }
}
