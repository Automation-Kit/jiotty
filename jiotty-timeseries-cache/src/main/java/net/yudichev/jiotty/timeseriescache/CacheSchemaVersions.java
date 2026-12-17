package net.yudichev.jiotty.timeseriescache;

import com.google.common.reflect.TypeToken;

import static com.google.common.base.Preconditions.checkArgument;

/// Resolves the [CacheSchemaVersion] of a cached value type. This class is the single place that reads the annotation, and enforces two requirements:
/// - every cached type declares a version, with no implicit default;
/// - the version is in `[`{@value #MIN_VERSION}`, `{@value #MAX_VERSION}`]`, the range of the frame's unsigned 16-bit version field.
final class CacheSchemaVersions {
    public static final int MIN_VERSION = 1;
    public static final int MAX_VERSION = 0xFFFF;

    private CacheSchemaVersions() {
    }

    public static int resolve(TypeToken<?> type) {
        CacheSchemaVersion annotation = type.getRawType().getAnnotation(CacheSchemaVersion.class);
        checkArgument(annotation != null,
                      "%s must declare a @CacheSchemaVersion (no implicit default) — annotate it, or define the stream with the explicit-version overload",
                      type);
        return checkVersion(annotation.value());
    }

    public static int checkVersion(int version) {
        checkArgument(version >= MIN_VERSION && version <= MAX_VERSION, "schema version must be in [%s, %s], was %s", MIN_VERSION, MAX_VERSION, version);
        return version;
    }
}
