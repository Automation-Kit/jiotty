package net.yudichev.jiotty.timeseriescache;

import java.time.Instant;
import java.util.AbstractSet;
import java.util.BitSet;
import java.util.Comparator;
import java.util.Iterator;
import java.util.NoSuchElementException;
import java.util.SortedSet;

import static com.google.common.base.Preconditions.checkArgument;

/// [SortedSet] view of a contiguous slot grid `slot(i) = base + i × stepSeconds` for `i ∈ [0, capacity)`. Membership is a [BitSet], so [#contains], [#clearAt],
/// [#setAll] are O(1) per slot and [#first] / [#last] are O(words). Iteration walks set bits in ascending order, which preserves the natural-order contract of
/// [SortedSet] since `stepSeconds > 0`.
///
/// A contiguous grid of slots is a perfect bitmap. A year of half-hour slots, 17 520 instants, takes about 2 KB of bits.
///
/// [#setAll] and [#clearAt] change the set. The set must not change after it is handed out as a [SortedSet].
///
/// `subSet` / `headSet` / `tailSet` throw [UnsupportedOperationException] — no caller uses them.
final class BitmapSlotSet extends AbstractSet<Instant> implements SortedSet<Instant> {
    private final long baseEpochSecond;
    private final long stepSeconds;
    private final int capacity;
    private final BitSet bits;

    /// @throws IllegalArgumentException if `stepSeconds` is not positive, or `capacity` is negative
    public BitmapSlotSet(Instant base, long stepSeconds, int capacity) {
        checkArgument(stepSeconds > 0, "stepSeconds must be positive: %s", stepSeconds);
        checkArgument(capacity >= 0, "capacity must not be negative: %s", capacity);
        baseEpochSecond = base.getEpochSecond();
        this.stepSeconds = stepSeconds;
        this.capacity = capacity;
        bits = new BitSet(capacity);
    }

    /// Marks every slot in `[0, capacity)` as present.
    public void setAll() {
        bits.set(0, capacity);
    }

    public void clearAt(int index) {
        bits.clear(index);
    }

    /// Returns the ordinal of `slot` in this grid, or `-1` if `slot` is off-grid (wrong nanos, out-of-range, or not aligned to `stepSeconds`).
    public int indexOf(Instant slot) {
        if (slot.getNano() != 0) {
            return -1;
        }
        long delta = slot.getEpochSecond() - baseEpochSecond;
        if (delta < 0 || delta % stepSeconds != 0) {
            return -1;
        }
        long index = delta / stepSeconds;
        if (index >= capacity) {
            return -1;
        }
        return (int) index;
    }

    private Instant slotAt(int index) {
        return Instant.ofEpochSecond(baseEpochSecond + index * stepSeconds);
    }

    @Override
    public boolean contains(Object o) {
        if (!(o instanceof Instant slot)) {
            return false;
        }
        int index = indexOf(slot);
        return index >= 0 && bits.get(index);
    }

    @Override
    public Instant first() {
        int next = bits.nextSetBit(0);
        if (next < 0) {
            throw new NoSuchElementException();
        }
        return slotAt(next);
    }

    @Override
    public Instant last() {
        if (capacity == 0) {
            throw new NoSuchElementException();
        }
        int prev = bits.previousSetBit(capacity - 1);
        if (prev < 0) {
            throw new NoSuchElementException();
        }
        return slotAt(prev);
    }

    @Override
    public int size() {
        return bits.cardinality();
    }

    @Override
    public boolean isEmpty() {
        return bits.isEmpty();
    }

    @Override
    public Iterator<Instant> iterator() {
        return new Iterator<>() {
            private int next = bits.nextSetBit(0);

            @Override
            public boolean hasNext() {
                return next >= 0;
            }

            @Override
            public Instant next() {
                if (next < 0) {
                    throw new NoSuchElementException();
                }
                Instant out = slotAt(next);
                next = bits.nextSetBit(next + 1);
                return out;
            }
        };
    }

    @Override
    public Comparator<? super Instant> comparator() {
        return null;
    }

    @Override
    public SortedSet<Instant> subSet(Instant fromElement, Instant toElement) {
        throw new UnsupportedOperationException();
    }

    @Override
    public SortedSet<Instant> headSet(Instant toElement) {
        throw new UnsupportedOperationException();
    }

    @Override
    public SortedSet<Instant> tailSet(Instant fromElement) {
        throw new UnsupportedOperationException();
    }
}
