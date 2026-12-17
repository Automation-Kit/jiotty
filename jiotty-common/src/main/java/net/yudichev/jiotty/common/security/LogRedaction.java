package net.yudichev.jiotty.common.security;

import net.yudichev.jiotty.common.geo.LatLon;
import net.yudichev.jiotty.common.geo.LatLonRectangle;
import net.yudichev.jiotty.common.lang.Append;
import net.yudichev.jiotty.common.lang.StringFormattable;
import org.jspecify.annotations.Nullable;

import java.util.Optional;

import static net.yudichev.jiotty.common.geo.CoordinatePrecision.ONE_DECIMAL_PLACE;

/// A utility for reducing secrets and PII to a short, non-reversible form. Apply it to a value before the value reaches any of these:
/// - a logger or an MDC field;
/// - a listener callback's description;
/// - an exception message.
///
/// The `appendRedacted` variants are the primary implementations. They append directly to the target [Appendable], which builds the redacted value once,
/// in the caller's buffer. Use them when the caller already holds a buffer.
///
/// The [StringFormattable]-returning `redacted` variants are designed to be used as logging arguments. They defer the redaction to the logging thread,
/// and write straight into the log line's buffer when the line renders.
///
/// The plain [String] variants materialise the result. Use them when a caller needs a [String], as for an exception message, an MDC field or a return
/// value.
public final class LogRedaction {
    private LogRedaction() {
    }

    /// Reduces `value` to a short non-reversible prefix suitable for log output. Use this method for any secret or personal identifier:
    /// - secrets: auth tokens, API keys, passwords, push tokens and session cookies;
    /// - personal identifiers: email addresses and phone numbers.
    ///
    /// @param value the value to redact; `null` when the caller's field is absent, which renders as `null` and needs no guard
    /// @return the first 3 characters of `value` followed by an ellipsis, or the ellipsis alone when `value` has 3 characters or fewer
    public static String redact(@Nullable String value) {
        return materialise(redacted(value));
    }

    /// [#redact(String)] as a deferred logging argument: the redaction is delegated to the logging thread.
    public static StringFormattable redacted(@Nullable String value) {
        return buffer -> appendRedacted(buffer, value);
    }

    /// [#redact(String)] but appending straight to `appendable`, with no intermediate string.
    public static void appendRedacted(Appendable appendable, @Nullable String value) {
        if (value == null) {
            Append.to(appendable, "null");
        } else {
            appendRedacted(appendable, value, 0, value.length());
        }
    }

    /// [#redacted(String)] applied to the `[startPos, endPos)` region of `value`, as a deferred logging argument.
    public static StringFormattable redacted(String value, int startPos, int endPos) {
        return buffer -> appendRedacted(buffer, value, startPos, endPos);
    }

    /// [#appendRedacted(Appendable, String)] applied to the `[startPos, endPos)` region of `value`, appending the kept prefix straight from that region. Lets
    /// callers redact a slice of a larger string without first allocating a substring (e.g. the VIN part of a prefixed car id).
    public static void appendRedacted(Appendable appendable, String value, int startPos, int endPos) {
        if (endPos - startPos > 3) {
            Append.to(appendable, value, startPos, startPos + 3);
        }
        Append.to(appendable, '…');
    }

    /// [#appendRedacted(Appendable, String)] for an optional value, rendering an absent one as `none`.
    public static void appendRedacted(Appendable appendable, Optional<String> value) {
        if (value.isPresent()) {
            appendRedacted(appendable, value.orElseThrow());
        } else {
            Append.to(appendable, "none");
        }
    }

    /// Returns a coarse, non-identifying rendering of `latLon` suitable for log output: each coordinate rounded to one decimal place (~11 km), prefixed
    /// with `~` to flag the loss of precision, e.g. `~{51.5,-0.1}`. This keeps a debuggable hint of the region while preventing a precise home/movement
    /// coordinate from reaching the logs. A `null` location renders as `null` (not PII, and it tells the reader which value was absent). For the strongest
    /// posture, mask the coordinate entirely instead of coarsening.
    public static String redact(@Nullable LatLon latLon) {
        return materialise(redacted(latLon));
    }

    /// [#redact(LatLon)] as a deferred logging argument: the redaction is delegated to the logging thread.
    public static StringFormattable redacted(@Nullable LatLon latLon) {
        return buffer -> appendRedacted(buffer, latLon);
    }

    /// [#redact(LatLon)] but appending straight to `appendable`, with no intermediate string.
    public static void appendRedacted(Appendable appendable, @Nullable LatLon latLon) {
        if (latLon == null) {
            Append.to(appendable, "null");
        } else {
            Append.to(appendable, "~{");
            appendCoarsePair(appendable, latLon.lat(), latLon.lon());
            Append.to(appendable, '}');
        }
    }

    /// Returns a coarse, non-identifying rendering of `rectangle` suitable for log output, e.g. `~[{51.5,-0.1}..{51.6,0.0}]`. Each bound is coarsened
    /// exactly as in [#redact(LatLon)]. A `null` rectangle renders as `null`.
    public static String redact(@Nullable LatLonRectangle rectangle) {
        return materialise(redacted(rectangle));
    }

    /// [#redact(LatLonRectangle)] as a deferred logging argument: the redaction is delegated to the logging thread.
    public static StringFormattable redacted(@Nullable LatLonRectangle rectangle) {
        return buffer -> appendRedacted(buffer, rectangle);
    }

    /// [#redact(LatLonRectangle)] but appending straight to `appendable`, with no intermediate string.
    public static void appendRedacted(Appendable appendable, @Nullable LatLonRectangle rectangle) {
        if (rectangle == null) {
            Append.to(appendable, "null");
        } else {
            Append.to(appendable, "~[{");
            appendCoarsePair(appendable, rectangle.minLat(), rectangle.minLon());
            Append.to(appendable, "}..{");
            appendCoarsePair(appendable, rectangle.maxLat(), rectangle.maxLon());
            Append.to(appendable, "}]");
        }
    }

    private static String materialise(StringFormattable formattable) {
        // 32 comfortably holds every redaction this class produces (longest is the rectangle form ~26 chars), avoiding the JDK default's first resize.
        var buffer = new StringBuilder(32);
        formattable.formatTo(buffer);
        return buffer.toString();
    }

    private static void appendCoarsePair(Appendable appendable, double lat, double lon) {
        Append.to(appendable, ONE_DECIMAL_PLACE.round(lat));
        Append.to(appendable, ',');
        Append.to(appendable, ONE_DECIMAL_PLACE.round(lon));
    }
}
