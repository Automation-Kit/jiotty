package net.yudichev.jiotty.connector.octopusenergy;

import net.yudichev.jiotty.common.lang.Append;
import net.yudichev.jiotty.common.lang.PublicImmutablesStyle;
import net.yudichev.jiotty.common.lang.StringFormattable;
import org.immutables.value.Value;

import java.util.Optional;

/// The smart-control status of one device that Octopus control on the account, such as a car or a charge point. The values are the names that Octopus send.
/// A value added to Octopus' schema after this code was written is therefore still read.
@Value.Immutable
@PublicImmutablesStyle
abstract class BaseSmartFlexDeviceStatus implements StringFormattable {
    private static final String TYPE_NAME = "SmartFlexDeviceStatus";

    /// Octopus' type of the device, such as `ELECTRIC_VEHICLES`.
    public abstract String deviceType();

    /// Whether the account holder has suspended Octopus' smart control of the device; empty when Octopus did not say.
    public abstract Optional<Boolean> isSuspended();

    /// Octopus' state of the device, such as `SMART_CONTROL_OFF`; empty when Octopus did not say.
    public abstract Optional<String> currentState();

    @Override
    public String toString() {
        return toString(TYPE_NAME.length() + 32);
    }

    /// Writes the name of the type and [#deviceType()]. [#isSuspended()] and [#currentState()] describe the customer's use of the car, and a log line must
    /// not contain them.
    @Override
    public void formatTo(Appendable appendable) {
        Append.to(appendable, TYPE_NAME);
        Append.to(appendable, '[');
        Append.to(appendable, deviceType());
        Append.to(appendable, ']');
    }
}
