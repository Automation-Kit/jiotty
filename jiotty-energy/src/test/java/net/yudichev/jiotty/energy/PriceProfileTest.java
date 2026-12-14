package net.yudichev.jiotty.energy;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Named.named;
import static org.junit.jupiter.params.provider.Arguments.arguments;

class PriceProfileTest {
    private static final PriceProfile PROFILE = new PriceProfile(1800, 1, List.of(0.1, 0.2, 0.3));

    @ParameterizedTest
    @MethodSource
    void equalIgnoringPredictedStatusComparesTheIntervalLengthAndThePricesOnly(PriceProfile other, boolean equal) {
        assertThat(PROFILE.equalIgnoringPredictedStatus(other)).isEqualTo(equal);
    }

    static Stream<Arguments> equalIgnoringPredictedStatusComparesTheIntervalLengthAndThePricesOnly() {
        return Stream.of(arguments(named("the same profile", PROFILE), true),
                         // the same prices, actual and predicted split differently
                         arguments(named("all predicted, stored as -1", new PriceProfile(1800, -1, List.of(0.1, 0.2, 0.3))), true),
                         arguments(named("all actual", new PriceProfile(1800, 3, List.of(0.1, 0.2, 0.3))), true),
                         // a different interval length or price list
                         arguments(named("hourly intervals", new PriceProfile(3600, 1, List.of(0.1, 0.2, 0.3))), false),
                         arguments(named("a different last price", new PriceProfile(1800, 1, List.of(0.1, 0.2, 0.4))), false),
                         arguments(named("one interval fewer", new PriceProfile(1800, 1, List.of(0.1, 0.2))), false));
    }
}
