package net.yudichev.jiotty.timeseriescache;

import com.google.common.collect.ImmutableList;
import com.google.common.reflect.TypeToken;

import java.util.List;
import java.util.Optional;

/// A utility for tests that pin how a cached value type is stored.
public final class CodecRoundTrips {
    private static final ImmutableList<Codec> CODECS = ImmutableList.of(new SmileCodec(), new JsonUtf8Codec());

    private CodecRoundTrips() {
    }

    /// Encodes `value` with each codec that the cache can write with, stamped with the [CacheSchemaVersion] of `type`, and decodes it again.
    ///
    /// @param <T> the cached value type
    /// @return the decoded values, one per codec
    /// @throws AssertionError if a codec cannot decode what it encoded
    public static <T> List<T> roundTrip(T value, TypeToken<T> type) {
        int schemaVersion = CacheSchemaVersions.resolve(type);
        ImmutableList.Builder<T> decodedValues = ImmutableList.builderWithExpectedSize(CODECS.size());
        for (Codec codec : CODECS) {
            CodecRegistry registry = new CodecRegistry(codec, CODECS);
            DecodeOutcome<T> outcome = registry.decode(registry.encode(Optional.of(value), schemaVersion), type, schemaVersion);
            if (!(outcome instanceof DecodeOutcome.Present<T>(T decodedValue))) {
                throw new AssertionError("Codec " + codec.formatId() + " could not decode " + value + ": " + outcome);
            }
            decodedValues.add(decodedValue);
        }
        return decodedValues.build();
    }
}
