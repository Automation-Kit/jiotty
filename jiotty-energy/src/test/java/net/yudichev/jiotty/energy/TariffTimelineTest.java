package net.yudichev.jiotty.energy;

import com.google.common.collect.ImmutableList;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static com.google.common.collect.ImmutableList.toImmutableList;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.params.provider.Arguments.arguments;

class TariffTimelineTest {
    private static final Instant FROM = Instant.parse("2026-11-21T00:00:00Z");

    static Stream<Arguments> hasDynamicPricing_isTrueWhenAnyPeriodIsDynamic() {
        return Stream.of(arguments(List.of(), false),
                         arguments(List.of(TariffPricing.PUBLISHED), false),
                         arguments(List.of(TariffPricing.PUBLISHED, TariffPricing.DYNAMIC), true));
    }

    @ParameterizedTest
    @MethodSource
    void hasDynamicPricing_isTrueWhenAnyPeriodIsDynamic(List<TariffPricing> pricings, boolean expectedDynamicPricing) {
        var timeline = new TariffTimeline(pricings.stream().map(TariffTimelineTest::period).collect(toImmutableList()));

        assertThat(timeline.hasDynamicPricing()).isEqualTo(expectedDynamicPricing);
    }

    @Test
    void periodsCannotBeChanged() {
        List<TariffPeriod> periods = new ArrayList<>(List.of(period(TariffPricing.DYNAMIC)));
        var timeline = new TariffTimeline(periods);

        periods.clear();

        assertThat(timeline.periods()).hasSize(1).isInstanceOf(ImmutableList.class);
    }

    private static TariffPeriod period(TariffPricing pricing) {
        return TariffPeriod.builder()
                           .setFrom(FROM)
                           .setProductName("Octopus product")
                           .setPricing(pricing)
                           .setSupplierManagedCharging(false)
                           .build();
    }
}
