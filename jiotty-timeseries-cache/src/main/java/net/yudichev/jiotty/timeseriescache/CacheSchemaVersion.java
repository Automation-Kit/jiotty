package net.yudichev.jiotty.timeseriescache;

import java.lang.annotation.Retention;
import java.lang.annotation.Target;

import static java.lang.annotation.ElementType.TYPE;
import static java.lang.annotation.RetentionPolicy.RUNTIME;

/// Declares the schema version of a value type stored in a [TimeSeriesCache] stream. Each cached value carries the version under which the value was written.
/// A value read back under another current version is treated as absent and recomputed. A type whose stream takes its version from the type must carry this
/// annotation.
///
/// Bump [#value] whenever the type's serialised shape changes in a way that an older value cannot satisfy. A renamed, removed or retyped field is such a
/// change, as is any change that makes an old value deserialise to a wrong or incomplete result. This annotation is the single source of truth for the shape
/// that the current code expects. A bump makes existing cached values of the old shape recompute on the next read.
@Retention(RUNTIME)
@Target(TYPE)
public @interface CacheSchemaVersion {
    /// The current schema version of the annotated type. Must be in `[1, 65535]`.
    int value();
}
