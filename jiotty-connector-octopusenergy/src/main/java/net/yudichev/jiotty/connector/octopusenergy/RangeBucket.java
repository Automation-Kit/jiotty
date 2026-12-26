package net.yudichev.jiotty.connector.octopusenergy;

import net.yudichev.jiotty.common.rest.HttpRequestMetricTag;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.time.Instant;

import static com.google.common.base.Preconditions.checkNotNull;

/// The length of the time range that an Octopus API call requests, rounded up to one of a few lengths, as the {@value OctopusApiMetrics#WINDOW_TAG} tag of
/// the connector's meters names it. Octopus take longer to answer a longer range. Rounding the length to these few values limits each call to a few
/// Prometheus time series.
enum RangeBucket implements HttpRequestMetricTag {
    ONE_DAY("1d", Duration.ofDays(1)),
    THREE_DAYS("3d", Duration.ofDays(3)),
    SEVEN_DAYS("7d", Duration.ofDays(7)),
    FOURTEEN_DAYS("14d", Duration.ofDays(14)),
    THIRTY_ONE_DAYS("31d", Duration.ofDays(31)),
    LONGER("longer", null),
    /// A call that requests no time range.
    NONE("none", null);

    /// Every bucket, in declaration order, which puts the buckets with a length first, shortest first.
    private static final RangeBucket[] BUCKETS = values();

    private final String metricTagValue;
    /// The longest range that this bucket holds; `null` for a bucket that holds no range of a fixed length.
    private final @Nullable Duration maxLength;

    RangeBucket(String metricTagValue, @Nullable Duration maxLength) {
        this.metricTagValue = checkNotNull(metricTagValue);
        this.maxLength = maxLength;
    }

    /// @return the shortest bucket that holds the range from `from` to `to`, or [#LONGER] when the range is longer than 31 days
    public static RangeBucket of(Instant from, Instant to) {
        Duration length = Duration.between(from, to);
        for (RangeBucket bucket : BUCKETS) {
            if (bucket.maxLength != null && length.compareTo(bucket.maxLength) <= 0) {
                return bucket;
            }
        }
        return LONGER;
    }

    @Override
    public String metricTagKey() {
        return OctopusApiMetrics.WINDOW_TAG;
    }

    @Override
    public String metricTagValue() {
        return metricTagValue;
    }
}
