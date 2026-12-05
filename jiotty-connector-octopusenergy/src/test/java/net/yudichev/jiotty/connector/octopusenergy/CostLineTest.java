package net.yudichev.jiotty.connector.octopusenergy;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class CostLineTest {
    @Test
    void toString_carriesTheConsumerAlone() {
        CostLine line = CostLine.builder().setConsumer(CostLineConsumer.EV).setLabel("EV Low Rate").setKWh(1.97333).setUnitPricePence(9.9).build();

        assertThat(line.toString()).isEqualTo("CostLine[EV]");
    }
}
