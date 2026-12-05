package net.yudichev.jiotty.connector.octopusenergy;

import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

class CostedReadingTest {
    @Test
    void toString_carriesTheNumberOfLinesAlone() {
        CostedReading reading = CostedReading.builder()
                                             .setStart(Instant.parse("2026-12-03T22:00:00Z"))
                                             .setEnd(Instant.parse("2026-12-03T22:30:00Z"))
                                             .setKWh(3.083)
                                             .addLines(CostLine.builder()
                                                               .setConsumer(CostLineConsumer.EV)
                                                               .setLabel("EV Low Rate")
                                                               .setKWh(1.97333)
                                                               .setUnitPricePence(9.9)
                                                               .build())
                                             .build();

        assertThat(reading.toString()).isEqualTo("CostedReading[1 lines]");
    }
}
