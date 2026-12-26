package net.yudichev.jiotty.connector.octopusenergy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;

class RangeBucketTest {
    private static final Instant FROM = Instant.parse("2026-12-01T00:00:00Z");

    @ParameterizedTest
    @CsvSource({
            "PT30M, ONE_DAY",
            "P1D, ONE_DAY",
            "PT24H0.001S, THREE_DAYS",
            "P3D, THREE_DAYS",
            "PT72H1S, SEVEN_DAYS",
            "P7D, SEVEN_DAYS",
            "P14D, FOURTEEN_DAYS",
            "P15D, THIRTY_ONE_DAYS",
            "P31D, THIRTY_ONE_DAYS",
            "PT744H1S, LONGER",
            "P400D, LONGER"})
    void of_roundsTheLengthUpToTheShortestBucketThatHoldsIt(Duration length, RangeBucket expected) {
        assertThat(RangeBucket.of(FROM, FROM.plus(length))).isEqualTo(expected);
    }

    @Test
    void metricTagValues_areDistinct() {
        assertThat(Arrays.stream(RangeBucket.values()).map(RangeBucket::metricTagValue)).doesNotHaveDuplicates();
    }
}
