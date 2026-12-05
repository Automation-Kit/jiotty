package net.yudichev.jiotty.connector.octopusenergy;

import net.yudichev.jiotty.common.lang.Append;
import net.yudichev.jiotty.common.lang.PublicImmutablesStyle;
import net.yudichev.jiotty.common.lang.StringFormattable;
import org.immutables.value.Value;

/// The part of a [CostedReading]'s energy that Octopus priced at one price per kWh, such as the car's energy at the low rate.
@Value.Immutable
@PublicImmutablesStyle
abstract class BaseCostLine implements StringFormattable {
    private static final String TYPE_NAME = "CostLine";

    public abstract CostLineConsumer consumer();

    /// Octopus' name for the line, such as "EV Low Rate", from which [#consumer()] is read; empty when Octopus gave none.
    public abstract String label();

    /// The energy that Octopus priced at [#unitPricePence()], in kWh.
    public abstract double kWh();

    /// The price of a kWh of this line, in pence including VAT.
    public abstract double unitPricePence();

    @Override
    public String toString() {
        return toString(TYPE_NAME.length() + 16);
    }

    /// Writes the name of the type and [#consumer()]. [#kWh()] is the customer's personal data, and a log line must not contain this value.
    @Override
    public void formatTo(Appendable appendable) {
        Append.to(appendable, TYPE_NAME);
        Append.to(appendable, '[');
        Append.to(appendable, consumer().name());
        Append.to(appendable, ']');
    }
}
