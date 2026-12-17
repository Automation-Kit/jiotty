package net.yudichev.jiotty.energy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Named.named;
import static org.junit.jupiter.params.provider.Arguments.arguments;

class PricesTest {
    @Test
    void limitTo() {
        var profile = new PriceProfile(60, 0, List.of(0.1, 0.2, 0.3)); // 3 min
        var prices = new Prices(Instant.EPOCH, profile);

        assertThat(prices.limitTo(Duration.ofMinutes(3).plusSeconds(1))).isSameAs(prices);

        var limitedPrices = prices.limitTo(Duration.ofMinutes(3).minusSeconds(1));
        assertThat(limitedPrices.profileStart()).isEqualTo(Instant.EPOCH);
        assertThat(limitedPrices.profile().intervalLengthSec()).isEqualTo(60);
        assertThat(limitedPrices.profile().pricePerInterval()).containsExactly(0.1, 0.2);

        limitedPrices = prices.limitTo(Duration.ofMinutes(1));
        assertThat(limitedPrices.profileStart()).isEqualTo(Instant.EPOCH);
        assertThat(limitedPrices.profile().intervalLengthSec()).isEqualTo(60);
        assertThat(limitedPrices.profile().pricePerInterval()).containsExactly(0.1);

        limitedPrices = prices.limitTo(Duration.ofSeconds(1));
        assertThat(limitedPrices.profileStart()).isEqualTo(Instant.EPOCH);
        assertThat(limitedPrices.profile().intervalLengthSec()).isEqualTo(60);
        assertThat(limitedPrices.profile().pricePerInterval()).isEmpty();
    }

    /// [Prices#startOfProfileIndex(int)] returns the profile's end for the index one past the last slot, also on a freshly built profile. The end is
    /// memoised, and a call for the end before any other call must still return the end.
    @Test
    void startOfProfileIndexAcceptsTheIndexPastTheLastSlotAndReturnsTheEnd() {
        var prices = new Prices(Instant.EPOCH, new PriceProfile(60, 0, List.of(0.1, 0.2, 0.3)));

        assertThat(prices.startOfProfileIndex(3)).isEqualTo(Instant.EPOCH.plus(Duration.ofMinutes(3)));
        assertThat(prices.startOfProfileIndex(0)).isEqualTo(Instant.EPOCH);
        assertThat(prices.startOfProfileIndex(2)).isEqualTo(Instant.EPOCH.plus(Duration.ofMinutes(2)));
    }

    /// Both ends are the point of it: a curve yet to open has none of its slots behind it, and one wholly behind reports all of them, where
    /// [Prices#profileIndexOf(Instant)] answers `-1` to both.
    @ParameterizedTest
    @CsvSource({"-1, 0", "0, 0", "59, 0", "60, 1", "61, 1", "119, 1", "179, 2", "180, 3", "6000, 3"})
    void firstUnendedProfileIndexCountsTheSlotsAlreadyBehindTheInstant(long offsetSec, int expectedIndex) {
        var prices = new Prices(Instant.EPOCH, new PriceProfile(60, 0, List.of(0.1, 0.2, 0.3)));

        assertThat(prices.firstUnendedProfileIndex(Instant.EPOCH.plusSeconds(offsetSec))).isEqualTo(expectedIndex);
    }

    /// The index one past the last slot is a legal argument to [Prices#startOfProfileIndex(int)], which is what lets a caller ask when an exhausted curve
    /// ended without a special case of its own.
    @Test
    void firstUnendedProfileIndexOfAnExhaustedCurveAddressesItsEnd() {
        var prices = new Prices(Instant.EPOCH, new PriceProfile(60, 0, List.of(0.1, 0.2, 0.3)));

        assertThat(prices.startOfProfileIndex(prices.firstUnendedProfileIndex(Instant.EPOCH.plusSeconds(6000)))).isEqualTo(prices.profileEnd());
    }

    @Test
    void viewCovering_endBeforeStart_isRejected() {
        var prices = new Prices(Instant.EPOCH, new PriceProfile(60, 2, List.of(0.1, 0.2)));

        assertThatThrownBy(() -> prices.viewCovering(Instant.EPOCH.plusSeconds(60), Instant.EPOCH)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void viewCovering_keepsTheIntervalsOverlappingTheRange() {
        var prices = new Prices(Instant.EPOCH, new PriceProfile(60, 2, List.of(0.1, 0.2, 0.3, 0.4)));

        Prices view = prices.viewCovering(Instant.EPOCH.plusSeconds(60), Instant.EPOCH.plusSeconds(150));

        assertThat(view.profileStart()).isEqualTo(Instant.EPOCH.plusSeconds(60));
        assertThat(view.profile().pricePerInterval()).containsExactly(0.2, 0.3);
        assertThat(view.profile().idxOfPredictedPriceStart()).isEqualTo(1);
    }

    @Test
    void viewCovering_theWholeProfile_returnsIt() {
        var prices = new Prices(Instant.EPOCH, new PriceProfile(60, 3, List.of(0.1, 0.2, 0.3)));

        assertThat(prices.viewCovering(Instant.EPOCH.minusSeconds(600), Instant.EPOCH.plusSeconds(600))).isSameAs(prices);
    }

    @Test
    void viewCovering_keepsEveryIntervalPredictedOrActualAsItWas() {
        var prices = new Prices(Instant.EPOCH, new PriceProfile(60, 1, List.of(0.1, 0.2, 0.3)));

        assertThat(prices.viewCovering(Instant.EPOCH.plusSeconds(120), Instant.EPOCH.plusSeconds(180)).profile().idxOfPredictedPriceStart()).isZero();
        assertThat(prices.viewCovering(Instant.EPOCH, Instant.EPOCH.plusSeconds(60)).profile().idxOfPredictedPriceStart()).isEqualTo(1);
    }

    @Test
    void viewCovering_outsideTheProfile_isEmpty() {
        var prices = new Prices(Instant.EPOCH, new PriceProfile(60, 3, List.of(0.1, 0.2, 0.3)));

        assertThat(prices.viewCovering(Instant.EPOCH.plusSeconds(600), Instant.EPOCH.plusSeconds(900)).profile().pricePerInterval()).isEmpty();
        assertThat(prices.viewCovering(Instant.EPOCH.minusSeconds(900), Instant.EPOCH.minusSeconds(600)).profile().pricePerInterval()).isEmpty();
    }

    /// A view of the whole profile is the profile itself, with its [PriceProfile#idxOfPredictedPriceStart()] as stored, while a view of part of it clamps
    /// that index to the view. The two compare equal here whatever their [PriceProfile#idxOfPredictedPriceStart()].
    @Test
    void equalIgnoringPredictedStatus_viewsOfTheSamePricesAreEqualWhereverTheirPredictedPricesStart() {
        var prices = new Prices(Instant.EPOCH, new PriceProfile(60, -1, List.of(0.1, 0.2, 0.3)));
        var longerPrices = new Prices(Instant.EPOCH, new PriceProfile(60, 1, List.of(0.1, 0.2, 0.3, 0.4)));

        assertThat(prices.viewCovering(Instant.EPOCH, prices.profileEnd())
                         .equalIgnoringPredictedStatus(longerPrices.viewCovering(Instant.EPOCH, prices.profileEnd()))).isTrue();
    }

    @ParameterizedTest
    @MethodSource
    void equalIgnoringPredictedStatus_pricesWithAnotherStartOrProfileDiffer(Prices other) {
        var prices = new Prices(Instant.EPOCH, new PriceProfile(60, 1, List.of(0.1, 0.2, 0.3)));

        assertThat(prices.equalIgnoringPredictedStatus(other)).isFalse();
    }

    static Stream<Arguments> equalIgnoringPredictedStatus_pricesWithAnotherStartOrProfileDiffer() {
        return Stream.of(arguments(named("starting a slot later",
                                         new Prices(Instant.EPOCH.plusSeconds(60), new PriceProfile(60, 1, List.of(0.1, 0.2, 0.3))))),
                         arguments(named("a different last price", new Prices(Instant.EPOCH, new PriceProfile(60, 1, List.of(0.1, 0.2, 0.4))))));
    }

    /// An empty curve has no slot to be in and none still to run, so the two answers differ by shape rather than by value.
    @Test
    void anEmptyCurveHasNoSlotInProgressAndNoneLeft() {
        var prices = new Prices(Instant.EPOCH, new PriceProfile(60, 0, List.of()));

        assertThat(prices.profileIndexOf(Instant.EPOCH)).isEqualTo(-1);
        assertThat(prices.firstUnendedProfileIndex(Instant.EPOCH)).isZero();
    }
}