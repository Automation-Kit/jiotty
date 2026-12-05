package net.yudichev.jiotty.connector.octopusenergy;

import net.yudichev.jiotty.common.lang.Append;
import net.yudichev.jiotty.common.lang.PublicImmutablesStyle;
import net.yudichev.jiotty.common.lang.StringFormattable;
import org.immutables.value.Value;

import java.time.Instant;
import java.util.List;

/// A half-hourly electricity reading of one meter point, with the prices that Octopus charged for its energy.
@Value.Immutable
@PublicImmutablesStyle
abstract class BaseCostedReading implements StringFormattable {
    private static final String TYPE_NAME = "CostedReading";

    public abstract Instant start();

    public abstract Instant end();

    /// The energy that the meter point used, in kWh.
    public abstract double kWh();

    /// How Octopus priced [#kWh()]; empty when Octopus have not priced the reading, or when they give its cost with no price per kWh, as on Agile.
    public abstract List<CostLine> lines();

    @Override
    public String toString() {
        return toString(TYPE_NAME.length() + 16);
    }

    /// Writes the name of the type and the number of [#lines()]. [#kWh()], [#start()] and [#end()] are the customer's personal data, and a log line must not
    /// contain these values.
    @Override
    public void formatTo(Appendable appendable) {
        Append.to(appendable, TYPE_NAME);
        Append.to(appendable, '[');
        Append.to(appendable, lines().size());
        Append.to(appendable, " lines]");
    }
}
