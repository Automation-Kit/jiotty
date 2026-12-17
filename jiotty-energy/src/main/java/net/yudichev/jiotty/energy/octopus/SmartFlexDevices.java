package net.yudichev.jiotty.energy.octopus;

import com.google.common.collect.ImmutableSet;
import net.yudichev.jiotty.connector.octopusenergy.SmartFlexDeviceStatus;

import java.util.List;

/// Static methods that derive [SupplierSmartCharging] from the smart-flex devices on an Octopus account.
public final class SmartFlexDevices {
    /// Octopus' type of a car or a charge point.
    public static final String ELECTRIC_VEHICLES_DEVICE_TYPE = "ELECTRIC_VEHICLES";
    /// Octopus' state of a device whose smart control the account holder has switched off.
    public static final String SMART_CONTROL_OFF_STATE = "SMART_CONTROL_OFF";
    /// The states in which Octopus cannot or will not control a device. The set excludes `LOST_CONNECTION` and `SMART_CONTROL_NOT_AVAILABLE`: in those two
    /// states Octopus take control back by themselves once the car reconnects or comes home.
    private static final ImmutableSet<String> UNCONTROLLED_STATES =
            ImmutableSet.of(SMART_CONTROL_OFF_STATE, "RETIRED", "PENDING_RETIREMENT", "AUTHENTICATION_PENDING", "AUTHENTICATION_FAILED");

    private SmartFlexDevices() {
    }

    /// Reduces the devices on an account to whether Octopus' smart charging is on. Octopus' smart charging is on when at least one device meets all of
    /// these conditions:
    /// - its type is {@value #ELECTRIC_VEHICLES_DEVICE_TYPE};
    /// - its [SmartFlexDeviceStatus#isSuspended()] is not true;
    /// - its state is none of {@value #SMART_CONTROL_OFF_STATE}, `RETIRED`, `PENDING_RETIREMENT`, `AUTHENTICATION_PENDING` and `AUTHENTICATION_FAILED`.
    ///   Any other state meets this condition, including a state that Octopus add to their schema after this code was written.
    ///
    /// @param devices the devices that Octopus control on an account
    /// @return [SupplierSmartCharging#ON] when a device meets the conditions, and [SupplierSmartCharging#OFF] otherwise
    public static SupplierSmartCharging supplierSmartCharging(List<SmartFlexDeviceStatus> devices) {
        for (SmartFlexDeviceStatus device : devices) {
            if (ELECTRIC_VEHICLES_DEVICE_TYPE.equals(device.deviceType())
                && !device.isSuspended().orElse(false)
                && device.currentState().filter(UNCONTROLLED_STATES::contains).isEmpty()) {
                return SupplierSmartCharging.ON;
            }
        }
        return SupplierSmartCharging.OFF;
    }
}
