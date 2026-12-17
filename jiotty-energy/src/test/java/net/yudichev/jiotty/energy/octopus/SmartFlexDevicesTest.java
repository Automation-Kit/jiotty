package net.yudichev.jiotty.energy.octopus;

import net.yudichev.jiotty.connector.octopusenergy.SmartFlexDeviceStatus;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.stream.Stream;

import static net.yudichev.jiotty.energy.octopus.SmartFlexDevices.ELECTRIC_VEHICLES_DEVICE_TYPE;
import static net.yudichev.jiotty.energy.octopus.SmartFlexDevices.SMART_CONTROL_OFF_STATE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.params.provider.Arguments.arguments;

class SmartFlexDevicesTest {
    /// Every state of Octopus' `SmartFlexDeviceState`, read from their GraphQL schema, and one state missing from that schema.
    @ParameterizedTest
    @CsvSource(textBlock = """
                           AUTHENTICATION_PENDING,      OFF
                           AUTHENTICATION_FAILED,       OFF
                           AUTHENTICATION_COMPLETE,     ON
                           TEST_CHARGE_IN_PROGRESS,     ON
                           TEST_CHARGE_FAILED,          ON
                           TEST_CHARGE_NOT_AVAILABLE,   ON
                           SETUP_COMPLETE,              ON
                           SMART_CONTROL_CAPABLE,       ON
                           SMART_CONTROL_IN_PROGRESS,   ON
                           BOOSTING,                    ON
                           SMART_CONTROL_OFF,           OFF
                           SMART_CONTROL_NOT_AVAILABLE, ON
                           LOST_CONNECTION,             ON
                           PENDING_RETIREMENT,          OFF
                           RETIRED,                     OFF
                           A_STATE_OCTOPUS_ADD_LATER,   ON
                           """)
    void supplierSmartCharging_carThatIsNotSuspended_isOnUnlessItsStateRulesControlOut(String state, SupplierSmartCharging expected) {
        assertThat(SmartFlexDevices.supplierSmartCharging(List.of(device(ELECTRIC_VEHICLES_DEVICE_TYPE, false, state)))).isEqualTo(expected);
    }

    @ParameterizedTest
    @ValueSource(strings = {"SMART_CONTROL_CAPABLE", "SMART_CONTROL_IN_PROGRESS"})
    void supplierSmartCharging_suspendedCar_isOff(String state) {
        assertThat(SmartFlexDevices.supplierSmartCharging(List.of(device(ELECTRIC_VEHICLES_DEVICE_TYPE, true, state)))).isEqualTo(SupplierSmartCharging.OFF);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource
    void supplierSmartCharging_ofTheAccountsDevices(String scenario, List<SmartFlexDeviceStatus> devices, SupplierSmartCharging expected) {
        assertThat(SmartFlexDevices.supplierSmartCharging(devices)).isEqualTo(expected);
    }

    static Stream<Arguments> supplierSmartCharging_ofTheAccountsDevices() {
        return Stream.of(arguments("a car with neither a suspension nor a state is on",
                                   List.of(device(ELECTRIC_VEHICLES_DEVICE_TYPE, null, null)),
                                   SupplierSmartCharging.ON),
                         arguments("no devices is off", List.of(), SupplierSmartCharging.OFF),
                         arguments("only devices that are not cars is off",
                                   List.of(device("HEAT_PUMPS", false, "SMART_CONTROL_IN_PROGRESS"), device("BATTERIES", false, "SMART_CONTROL_CAPABLE")),
                                   SupplierSmartCharging.OFF),
                         arguments("one car on among cars off is on",
                                   List.of(device(ELECTRIC_VEHICLES_DEVICE_TYPE, true, SMART_CONTROL_OFF_STATE),
                                           device(ELECTRIC_VEHICLES_DEVICE_TYPE, false, "SMART_CONTROL_NOT_AVAILABLE")),
                                   SupplierSmartCharging.ON));
    }

    private static SmartFlexDeviceStatus device(String deviceType, @Nullable Boolean suspended, @Nullable String state) {
        return SmartFlexDeviceStatus.builder()
                                    .setDeviceType(deviceType)
                                    .setSuspended(suspended)
                                    .setCurrentState(state)
                                    .build();
    }
}
