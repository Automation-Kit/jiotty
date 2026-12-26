package net.yudichev.jiotty.common.rest;

import com.google.common.collect.ImmutableSet;
import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.Tags;
import net.yudichev.jiotty.common.metrics.MetricsModule;
import org.jspecify.annotations.Nullable;

import java.util.HashSet;
import java.util.Set;

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Preconditions.checkNotNull;

/// The tags that one request adds to the {@value HttpClientFactory#REQUEST_TIMER_NAME} timer of the client that sends the request. A request carries an
/// instance as the request's OkHttp tag of this class: `requestBuilder.tag(HttpRequestMetricTags.class, tags)`.
///
/// Two instances are equal when they hold the same keys and values, so that each combination of tags is one series of the timer.
public final class HttpRequestMetricTags {
    /// The keys of the tags that the timer sets itself, and of the tag that every series of the registry carries.
    private static final ImmutableSet<String> RESERVED_KEYS = ImmutableSet.of(HttpClientFactory.SERVICE_TAG,
                                                                              HttpClientFactory.STATUS_TAG,
                                                                              MetricsModule.APPLICATION_TAG);

    private final Tags micrometerTags;

    private HttpRequestMetricTags(Tags micrometerTags) {
        this.micrometerTags = checkNotNull(micrometerTags);
    }

    /// Creates the tags of a request from enum constants.
    ///
    /// @param tags the tags. Each tag must be an enum constant, and no two tags may have the same key. No key may be {@value HttpClientFactory#SERVICE_TAG},
    ///             {@value HttpClientFactory#STATUS_TAG} or {@value MetricsModule#APPLICATION_TAG}
    /// @throws IllegalArgumentException if a tag is not an enum constant, if two tags have the same key, or if a tag has one of the three keys above
    public static HttpRequestMetricTags of(HttpRequestMetricTag... tags) {
        Set<String> keys = HashSet.newHashSet(tags.length);
        var micrometerTags = new Tag[tags.length];
        for (int i = 0; i < tags.length; i++) {
            HttpRequestMetricTag tag = tags[i];
            checkArgument(tag instanceof Enum<?>, "a request metric tag must be an enum constant, but is a %s", tag.getClass().getName());
            String key = tag.metricTagKey();
            checkArgument(!RESERVED_KEYS.contains(key), "the request metric tag key '%s' is reserved", key);
            checkArgument(keys.add(key), "the request metric tag key '%s' appears twice", key);
            micrometerTags[i] = Tag.of(key, tag.metricTagValue());
        }
        return new HttpRequestMetricTags(Tags.of(micrometerTags));
    }

    Tags micrometerTags() {
        return micrometerTags;
    }

    @Override
    public boolean equals(@Nullable Object obj) {
        return obj instanceof HttpRequestMetricTags other && micrometerTags.equals(other.micrometerTags);
    }

    @Override
    public int hashCode() {
        return micrometerTags.hashCode();
    }
}
