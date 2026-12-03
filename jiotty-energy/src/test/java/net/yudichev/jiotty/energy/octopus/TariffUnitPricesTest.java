package net.yudichev.jiotty.energy.octopus;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class TariffUnitPricesTest {
    @Test
    void published_keepsACopyOfThePrices() {
        Instant slot = Instant.parse("2026-11-20T10:00:00Z");
        Map<Instant, Double> pricesBySlot = new HashMap<>(Map.of(slot, 26.554));
        TariffUnitPrices.Published publishedPrices = new TariffUnitPrices.Published(pricesBySlot);

        pricesBySlot.clear();

        assertThat(publishedPrices.pricesBySlot()).containsExactly(Map.entry(slot, 26.554));
    }

    @Test
    void notPublished_toStringIsItsName() {
        assertThat(TariffUnitPrices.NotPublished.INSTANCE).hasToString("NotPublished");
    }
}
