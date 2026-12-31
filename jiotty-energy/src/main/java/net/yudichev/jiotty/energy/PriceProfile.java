package net.yudichev.jiotty.energy;

import java.util.List;

/// @param idxOfPredictedPriceStart if negative, then all the prices are predicted; if >= `pricePerInterval.size()` then all prices are actual
public record PriceProfile(int intervalLengthSec, int idxOfPredictedPriceStart, List<Double> pricePerInterval) {
    /// @return `true` if `other` has the same interval length and the same price in each interval as this profile
    boolean equalIgnoringPredictedStatus(PriceProfile other) {
        return intervalLengthSec == other.intervalLengthSec && pricePerInterval.equals(other.pricePerInterval);
    }
}
