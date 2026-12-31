package net.yudichev.jiotty.timeseriescache;

import com.google.common.collect.ImmutableMap;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;

final class TimeSeriesCacheUtil {
    /// Looks up each slot of the grid `[from, to]` at `step`, first in `hits` (the cached rows) and then in `computedValues` (the freshly resolved rows). A
    /// slot has no value if its [Optional] is empty, or if neither map holds the slot because the slot was never resolved.
    ///
    /// @param <T> the type of the values
    /// @return a map with one entry per slot that has a value, in chronological order:
    /// - the key is the start of the slot;
    /// - the value is the slot's value.
    public static <T> ImmutableMap<Instant, T> buildOrderedMap(Instant from,
                                                               Instant to,
                                                               Duration step,
                                                               Map<Instant, Optional<T>> hits,
                                                               Map<Instant, Optional<T>> computedValues) {
        var out = ImmutableMap.<Instant, T>builderWithExpectedSize(hits.size() + computedValues.size());
        for (Instant slot = from; !slot.isAfter(to); slot = slot.plus(step)) {
            // Neither map ever stores a null value (every entry is an Optional), so a null from get() unambiguously means "absent" — one lookup per map,
            // no containsKey probe. hits wins over computedValues for a slot present in both; defaulting the fallback to empty() keeps value non-null so it
            // is null-checked once.
            Optional<T> hit = hits.get(slot);
            Optional<T> value = hit != null ? hit : computedValues.getOrDefault(slot, Optional.empty());
            if (value.isPresent()) {
                out.put(slot, value.get());
            }
        }
        return out.build();
    }
}
