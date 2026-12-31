package net.yudichev.jiotty.timeseriescache;

import com.google.common.collect.ImmutableMap;
import net.yudichev.jiotty.timeseriescache.TimeSeriesCache.Scope;

import java.time.Instant;
import java.util.concurrent.CompletableFuture;

/// Typed per-stream handle onto a [TimeSeriesCache]. Obtain via [TimeSeriesCache#defineStream], which fixes the stream's identity, [Scope], [Resolution],
/// element type, and miss-fill `slotsComputation`. Reads through [#readRange] iterate cache hits and fall back to the `slotsComputation` argument passed to
/// [TimeSeriesCache#defineStream] for misses, writing successful computations back to cache.
public interface TimeSeriesStream<T> {
    /// Reads the slots in the range from the cache, and computes the missing slots with the `slotsComputation` argument passed to
    /// [TimeSeriesCache#defineStream]. A slot that `slotsComputation` omits from its result is absent from this method's result. The cache stores only the
    /// values that `slotsComputation` returned, so later calls compute the omitted slots again.
    ///
    /// @return a future of a map with one entry per slot in `[fromInclusive, toInclusive]` that has a value, in chronological order:
    /// - the key is the start of the slot;
    /// - the value is the slot's value.
    ///
    /// A slot has a value when the cache holds a value for the slot, or when `slotsComputation` returned a value for the slot.
    /// @throws IllegalArgumentException if `fromInclusive` or `toInclusive` is not on a multiple of the configured resolution's step (including sub-second
    /// precision), or if `fromInclusive` is after `toInclusive`
    /// @implSpec Implementations MUST enforce the slot-alignment precondition on every call so off-grain rows can never be written into the cache.
    CompletableFuture<ImmutableMap<Instant, T>> readRange(Instant fromInclusive, Instant toInclusive);

    /// Returns a future of whether the cache already holds a frame for `slot` — a stored value **or** a negative-cache tombstone both count as cached. Unlike
    /// [#readRange] this is a pure coverage probe: it never invokes the `slotsComputation`, never writes back, and never recomputes a miss. Callers use it to
    /// decide whether a slot is already settled (so an expensive miss-fill or upstream freshness probe can be skipped) without the side effect of filling it.
    ///
    /// @throws IllegalArgumentException if `slot` is not on a multiple of the configured resolution's step (including sub-second precision)
    CompletableFuture<Boolean> isCached(Instant slot);
}
