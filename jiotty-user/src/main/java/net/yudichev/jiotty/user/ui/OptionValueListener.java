package net.yudichev.jiotty.user.ui;

import net.yudichev.jiotty.user.ui.options.Option;

/// A listener that an [OptionRegistry] invokes with an [Option] when the option is registered, and again each time the option reports a change. Before
/// each later call, the registry has saved the option's value if the value changed.
public interface OptionValueListener {
    OptionValueListener NO_OP = _ -> {};

    /// @param option the option, holding a current value that can differ from the value last saved
    /// @implSpec Implementations must return without blocking, because the registry invokes this on the thread that changed the option.
    void onValue(Option<?> option);
}
