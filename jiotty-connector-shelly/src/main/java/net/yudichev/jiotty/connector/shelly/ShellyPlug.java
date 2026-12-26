package net.yudichev.jiotty.connector.shelly;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

/// A smart plug that measures the consumption of the connected appliance. A future that a method of the plug returns never completes if the plug is not
/// started.
public interface ShellyPlug {
    CompletableFuture<Boolean> powerOn();

    CompletableFuture<Boolean> powerOff();

    CompletableFuture<SwitchStatus> getStatus();

    ConsumptionMeasurement startMeasuringConsumption(Consumer<String> errorHandler);

    interface ConsumptionMeasurement {
        Optional<ConsumptionCurve> snap();

        Optional<ConsumptionCurve> stop();
    }

    record ConsumptionCurve(Instant firstMinuteTimestamp, List<Double> mWHoursPerMinute) {}
}
