package net.yudichev.jiotty.energy.octopus;

import com.google.common.reflect.TypeToken;
import net.yudichev.jiotty.timeseriescache.CodecRoundTrips;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.OptionalDouble;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.params.provider.Arguments.arguments;

class UnitPriceTest {
    static Stream<Arguments> roundTrip_preservesThePrice() {
        return Stream.of(arguments(new UnitPrice(OptionalDouble.of(26.554))), arguments(new UnitPrice(OptionalDouble.empty())));
    }

    @ParameterizedTest
    @MethodSource
    void roundTrip_preservesThePrice(UnitPrice unitPrice) {
        assertThat(CodecRoundTrips.roundTrip(unitPrice, TypeToken.of(UnitPrice.class))).containsOnly(unitPrice);
    }
}
