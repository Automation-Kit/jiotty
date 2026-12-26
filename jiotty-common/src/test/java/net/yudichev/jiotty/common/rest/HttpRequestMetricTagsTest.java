package net.yudichev.jiotty.common.rest;

import io.micrometer.core.instrument.Tag;
import net.yudichev.jiotty.common.metrics.MetricsModule;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.Locale;

import static com.google.common.base.Preconditions.checkNotNull;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class HttpRequestMetricTagsTest {
    @Test
    void of_enumTags_givesTheirKeysAndValuesInOrder() {
        HttpRequestMetricTags tags = HttpRequestMetricTags.of(Colour.RED, Size.LARGE);

        assertThat(tags.micrometerTags()).containsExactly(Tag.of(Colour.KEY, "red"), Tag.of(Size.KEY, "large"));
    }

    // the comparison with a String checks that equals() accepts an object of any type
    @SuppressWarnings("AssertBetweenInconvertibleTypes")
    @Test
    void of_sameTags_areEqual() {
        assertThat(HttpRequestMetricTags.of(Colour.RED, Size.LARGE)).isEqualTo(HttpRequestMetricTags.of(Colour.RED, Size.LARGE))
                                                                    .hasSameHashCodeAs(HttpRequestMetricTags.of(Colour.RED, Size.LARGE))
                                                                    .isNotEqualTo(HttpRequestMetricTags.of(Colour.BLUE, Size.LARGE))
                                                                    .isNotEqualTo("an object of another type");
    }

    /// A tag that is not an enum constant could carry a value taken from the request's data, such as an account number.
    @Test
    void of_tagThatIsNotAnEnumConstant_isRejected() {
        assertThatThrownBy(() -> HttpRequestMetricTags.of(new FreeTextTag("ACC-123")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(FreeTextTag.class.getName());
    }

    @ParameterizedTest
    @EnumSource(ReservedKeyTag.class)
    void of_tagWithAReservedKey_isRejected(ReservedKeyTag tag) {
        assertThatThrownBy(() -> HttpRequestMetricTags.of(tag)).isInstanceOf(IllegalArgumentException.class).hasMessageContaining(tag.metricTagKey());
    }

    @Test
    void of_twoTagsWithTheSameKey_isRejected() {
        assertThatThrownBy(() -> HttpRequestMetricTags.of(Colour.RED, OtherColour.GREEN))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(Colour.KEY);
    }

    /// Both orders give one series of the timer.
    @Test
    void of_sameTagsInAnotherOrder_areEqual() {
        assertThat(HttpRequestMetricTags.of(Size.LARGE, Colour.RED)).isEqualTo(HttpRequestMetricTags.of(Colour.RED, Size.LARGE))
                                                                    .hasSameHashCodeAs(HttpRequestMetricTags.of(Colour.RED, Size.LARGE));
    }

    private enum Colour implements HttpRequestMetricTag {
        RED, BLUE;

        static final String KEY = "colour";

        @Override
        public String metricTagKey() {
            return KEY;
        }

        @Override
        public String metricTagValue() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    private enum OtherColour implements HttpRequestMetricTag {
        GREEN;

        @Override
        public String metricTagKey() {
            return Colour.KEY;
        }

        @Override
        public String metricTagValue() {
            return "green";
        }
    }

    private enum Size implements HttpRequestMetricTag {
        LARGE;

        static final String KEY = "size";

        @Override
        public String metricTagKey() {
            return KEY;
        }

        @Override
        public String metricTagValue() {
            return "large";
        }
    }

    enum ReservedKeyTag implements HttpRequestMetricTag {
        SERVICE(HttpClientFactory.SERVICE_TAG),
        STATUS(HttpClientFactory.STATUS_TAG),
        APPLICATION(MetricsModule.APPLICATION_TAG);

        private final String key;

        ReservedKeyTag(String key) {
            this.key = checkNotNull(key);
        }

        @Override
        public String metricTagKey() {
            return key;
        }

        @Override
        public String metricTagValue() {
            return "value";
        }
    }

    private record FreeTextTag(String metricTagValue) implements HttpRequestMetricTag {
        @Override
        public String metricTagKey() {
            return "account";
        }
    }
}
