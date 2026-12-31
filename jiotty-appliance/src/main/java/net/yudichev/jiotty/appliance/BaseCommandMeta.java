package net.yudichev.jiotty.appliance;

import com.google.common.collect.ImmutableMap;
import net.yudichev.jiotty.common.lang.PublicImmutablesStyle;
import org.immutables.value.Value;

import java.util.Map;
import java.util.function.Function;

import static org.immutables.value.Value.Immutable;

@Immutable
@PublicImmutablesStyle
abstract class BaseCommandMeta<T extends Command<T>> {
    public abstract String commandName();

    /// @return a map with one entry per parameter of the command, empty by default:
    /// - the key is the parameter's name;
    /// - the value is the type that decodes the parameter's text.
    @Value.Default
    public Map<String, CommandParamType> parameterTypes() {
        return ImmutableMap.of();
    }

    /// @return a factory that builds the command from a map with one entry per parameter in [#parameterTypes()]:
    /// - the key is the parameter's name;
    /// - the value is the parameter's decoded value, which [CommandParamType#decode(String)] returned.
    ///
    /// The factory must reject invalid parameters with [IllegalArgumentException], as a command's constructor validating its arguments does. The message of
    /// that exception must carry no internal detail, because a server may show the message to whoever sent the parameters. Any other exception means the
    /// factory itself is broken.
    public abstract Function<Map<String, Object>, T> commandFactory();

    public final T createCommand(Map<String, Object> parameters) {
        return commandFactory().apply(parameters);
    }
}
