package net.yudichev.jiotty.connector.octopusenergy;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class SmartFlexDeviceStatusTest {
    @Test
    void toString_carriesTheDeviceTypeAlone() {
        SmartFlexDeviceStatus device = SmartFlexDeviceStatus.builder()
                                                            .setDeviceType("ELECTRIC_VEHICLES")
                                                            .setSuspended(true)
                                                            .setCurrentState("SMART_CONTROL_OFF")
                                                            .build();

        assertThat(device.toString()).isEqualTo("SmartFlexDeviceStatus[ELECTRIC_VEHICLES]");
    }
}
